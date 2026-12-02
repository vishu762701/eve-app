package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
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
 * Full-screen Detail Preview for a Generated Mock Test inside Test Review Queue.
 * Shows AI provider, Prompt used, Syllabus used, validation diagnostics, and
 * full list of questions with options, keyed answers, and explanations, plus
 * Approve Live (explicit live confirmation), Reject (optional reason), and Regenerate.
 */
public class EveAdminGeneratedTestDetailFragment extends BaseFragment {

    private static final int ID_APPROVE = 101;
    private static final int ID_REJECT = 102;
    private static final int ID_REGENERATE = 103;
    private static final int ID_RETRY_LOAD = 104;
    private static final int BASE_QUESTION_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminGeneratedTestItem test;
    @Nullable private final EveAdminModels.AdminExamItem parentExam;
    @Nullable private final Runnable onMutated;

    private UniversalRecyclerView listView;
    private List<EveAdminModels.AdminQuestionItem> questions = Collections.emptyList();
    private boolean loading = true;
    private boolean busy = false;
    private boolean destroyed = false;
    private String errorText = "";

    public EveAdminGeneratedTestDetailFragment(
            @NonNull EveAdminModels.AdminGeneratedTestItem test,
            @Nullable EveAdminModels.AdminExamItem parentExam,
            @Nullable Runnable onMutated) {
        this.test = test;
        this.parentExam = parentExam;
        this.onMutated = onMutated;
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && test != null && super.onFragmentCreate();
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

        String sub = EveAnimatedEmojiHelper.stripMarkupToPlainText(test.examName)
                + " \u2022 " + test.questionCount + " Qs \u2022 " + test.providerDisplayLabel();

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title),
                sub,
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
        loadQuestions();
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private void loadQuestions() {
        if (destroyed) return;
        loading = true;
        errorText = "";
        updateList();
        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.AdminQuestionItem> data) {
                        if (destroyed) return;
                        loading = false;
                        questions = data != null ? data : Collections.emptyList();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = message != null ? message : "Unable to load test questions.";
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchGeneratedTestQuestions(token, test.id)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asHeader("Review Metadata"));
        String generatedTime = test.generatedAtMs > 0L
                ? EveAdminUiChrome.formatDateTime(test.generatedAtMs)
                : "Unknown";
        StringBuilder meta = new StringBuilder();
        meta.append("Exam: ").append(EveAnimatedEmojiHelper.stripMarkupToPlainText(test.examName));
        if (!TextUtils.isEmpty(test.testNumber)) {
            meta.append(" (").append(test.testNumber).append(")");
        }
        meta.append("\nStatus: ").append(test.status.toUpperCase(Locale.US));
        meta.append("\nQuestions: ").append(test.questionCount);
        meta.append("\nGenerated: ").append(generatedTime);
        meta.append("\nAI Provider: ").append(test.providerDisplayLabel());
        if (!TextUtils.isEmpty(test.validationError)) {
            meta.append("\nValidation Issue: ").append(test.validationError);
        }
        items.add(UItem.asShadow(meta.toString()));

        String promptUsed = !TextUtils.isEmpty(test.promptUsed)
                ? test.promptUsed
                : (parentExam != null ? (!TextUtils.isEmpty(parentExam.aiPrompt) ? parentExam.aiPrompt : parentExam.generationPrompt) : "");
        String syllabusUsed = !TextUtils.isEmpty(test.syllabusUsed)
                ? test.syllabusUsed
                : (parentExam != null && !TextUtils.isEmpty(parentExam.syllabusFileName) ? ("PDF: " + parentExam.syllabusFileName) : "");
        if (!TextUtils.isEmpty(promptUsed) || !TextUtils.isEmpty(syllabusUsed)) {
            items.add(UItem.asHeader("Prompt & Syllabus Used"));
            StringBuilder contextInfo = new StringBuilder();
            if (!TextUtils.isEmpty(promptUsed)) {
                contextInfo.append("Prompt: ").append(promptUsed);
            }
            if (!TextUtils.isEmpty(syllabusUsed)) {
                if (contextInfo.length() > 0) contextInfo.append("\n\n");
                contextInfo.append("Syllabus: ").append(syllabusUsed);
            }
            items.add(UItem.asShadow(contextInfo.toString()));
        }

        items.add(UItem.asHeader("Review Decision"));
        if (!test.isLive()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_APPROVE,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.ic_ab_done,
                    busy ? "Updating..." : "Approve & Publish Live",
                    "Moves test immediately to students' live catalog",
                    null));
        }
        if (!test.isRejected()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_REJECT,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_block,
                    "Reject Test",
                    "Move out of pending review queue with optional reason",
                    null));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_REGENERATE,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_retry,
                "Regenerate New Draft",
                "Generates a fresh replacement draft for this exam",
                null));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Questions (" + questions.size() + ")"));
        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY_LOAD,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Questions",
                    errorText,
                    "Retry"));
            return;
        }
        if (loading) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }
        if (questions.isEmpty()) {
            items.add(UItem.asShadow("No questions attached to this generated test."));
            return;
        }
        for (int i = 0; i < questions.size(); i++) {
            items.add(QuestionPreviewRow.Factory.of(BASE_QUESTION_ID + i, i + 1, questions.get(i)));
        }
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (busy) return;
        if (item.id == ID_RETRY_LOAD) {
            loadQuestions();
        } else if (item.id == ID_APPROVE) {
            confirmApproveLive();
        } else if (item.id == ID_REJECT) {
            promptRejectReason();
        } else if (item.id == ID_REGENERATE) {
            confirmRegenerate();
        }
    }

    private void confirmApproveLive() {
        Activity act = getParentActivity();
        if (act == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Approve & Publish Live?")
                .setMessage("\"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title)
                        + "\" will move LIVE immediately for students. Continue?")
                .setPositiveButton("Publish Live", (d, w) -> updateStatus("approved", ""))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void promptRejectReason() {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(10), dp(22), dp(8));

        EditTextBoldCursor reasonInput = new EditTextBoldCursor(act);
        reasonInput.setHint("Reason for rejection (optional)");
        reasonInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        reasonInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        reasonInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        reasonInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        box.addView(reasonInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(act, rp)
                .setTitle("Reject Mock Test?")
                .setView(box)
                .setPositiveButton("Reject", (d, w) -> {
                    String r = reasonInput.getText() != null ? reasonInput.getText().toString().trim() : "";
                    updateStatus("rejected", r);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(reasonInput));
        showDialog(dialog);
    }

    private void updateStatus(String status, String reason) {
        busy = true;
        updateList();
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                busy = false;
                BulletinFactory.of(EveAdminGeneratedTestDetailFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                if (onMutated != null) onMutated.run();
                finishFragment();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                busy = false;
                updateList();
                BulletinFactory.of(EveAdminGeneratedTestDetailFragment.this)
                        .createErrorBulletin(message != null ? message : "Update failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateGeneratedTestStatus(token, test.id, status);
            String note = "approved".equals(status)
                    ? "Published live!"
                    : (TextUtils.isEmpty(reason) ? "Test rejected" : ("Test rejected: " + reason));
            repo.postSuccess(cb, note);
        });
    }

    private void confirmRegenerate() {
        Activity act = getParentActivity();
        if (act == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Regenerate Mock Test?")
                .setMessage("Generate a fresh draft for \""
                        + EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title) + "\"?")
                .setPositiveButton("Regenerate", (d, w) -> {
                    busy = true;
                    updateList();
                    EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
                        @Override
                        public void onSuccess(JSONObject data) {
                            if (destroyed) return;
                            busy = false;
                            BulletinFactory.of(EveAdminGeneratedTestDetailFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Created new draft in Pending tab").show();
                            if (onMutated != null) onMutated.run();
                            finishFragment();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            busy = false;
                            updateList();
                            BulletinFactory.of(EveAdminGeneratedTestDetailFragment.this)
                                    .createErrorBulletin(message != null ? message : "Regeneration failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.regenerateGeneratedTest(token, test.id)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private static final class QuestionPreviewRow extends LinearLayout {
        private final Theme.ResourcesProvider rp;
        private final TextView qTitle, optionsText, answerText, expText;

        QuestionPreviewRow(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setOrientation(VERTICAL);
            setPadding(dp(16), dp(12), dp(16), dp(12));

            qTitle = new TextView(context);
            qTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            qTitle.setTypeface(AndroidUtilities.bold());
            addView(qTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            optionsText = new TextView(context);
            optionsText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            optionsText.setLineSpacing(dp(2), 1f);
            addView(optionsText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            answerText = new TextView(context);
            answerText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            answerText.setTypeface(AndroidUtilities.bold());
            addView(answerText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

            expText = new TextView(context);
            expText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            addView(expText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            updateColors();
        }

        void bind(int index, EveAdminModels.AdminQuestionItem q) {
            qTitle.setText(index + ". " + (!TextUtils.isEmpty(q.questionText) ? q.questionText : q.questionTextHi));
            optionsText.setText("A) " + q.optionA + "\nB) " + q.optionB + "\nC) " + q.optionC + "\nD) " + q.optionD);
            answerText.setText("Correct Answer: " + (TextUtils.isEmpty(q.correctAnswer) ? "?" : q.correctAnswer));
            if (!TextUtils.isEmpty(q.explanation)) {
                expText.setText("Explanation: " + q.explanation);
                expText.setVisibility(VISIBLE);
            } else {
                expText.setVisibility(GONE);
            }
            updateColors();
        }

        void updateColors() {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            qTitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            optionsText.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            answerText.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp));
            expText.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        }

        static final class Factory extends UItem.UItemFactory<QuestionPreviewRow> {
            static { setup(new Factory()); }

            @Override
            public QuestionPreviewRow createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new QuestionPreviewRow(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                if (item.object instanceof EveAdminModels.AdminQuestionItem) {
                    ((QuestionPreviewRow) view).bind(item.intValue, (EveAdminModels.AdminQuestionItem) item.object);
                }
            }

            static UItem of(int id, int number, EveAdminModels.AdminQuestionItem q) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.intValue = number;
                item.object = q;
                return item;
            }
        }
    }
}
