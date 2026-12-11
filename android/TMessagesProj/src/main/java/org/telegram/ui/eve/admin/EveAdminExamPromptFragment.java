package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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
import org.telegram.ui.Components.LineProgressView;
import org.telegram.ui.Components.OutlineTextContainerView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-screen Telegram-native AI Exam Prompt Studio.
 * Single top-bar save for Prompt Settings (with Discard Changes guard),
 * dedicated "Generate now" section with progress & cancel, Review Queue deep link,
 * and Syllabus PDF metadata (filename, size, upload date).
 */
public class EveAdminExamPromptFragment extends BaseFragment {

    private static final int REQ_PICK_SYLLABUS_PDF = 6401;
    private static final int MAX_SYLLABUS_BYTES = 18 * 1024 * 1024;
    private static final int MAX_PROMPT_CHARS = 4000;

    private static final int MENU_SAVE = 1;

    private static final int ID_SELECT_EXAM = 101;
    private static final int ID_SYLLABUS_UPLOAD = 201;
    private static final int ID_SYLLABUS_REMOVE = 202;
    private static final int ID_LAST_GEN_STATUS = 250;
    private static final int ID_GENERATE_NOW = 302;
    private static final int ID_CANCEL_GENERATE = 303;
    private static final int ID_OPEN_REVIEW_QUEUE = 304;

    private static final String[] LANG_VALUES = new String[] { "bilingual", "hindi", "english" };
    private static final String[] LANG_LABELS = new String[] { "Bilingual", "Hindi", "English" };
    private static final String[] DIFF_VALUES = new String[] { "mixed", "easy", "medium", "hard", "adaptive" };
    private static final String[] DIFF_LABELS = new String[] { "Mixed", "Easy", "Medium", "Hard", "Adaptive" };

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final List<EveAdminModels.AdminExamItem> availableExams;
    @Nullable
    private final Runnable onChanged;

    private EveAdminModels.AdminExamItem exam;
    private UniversalRecyclerView listView;
    private PromptSettingsHolder promptForm;
    private GenerateNowHolder generateForm;
    @Nullable private EveAdminUiChrome.DoneButtonHandle saveMenuItem;

    private boolean savingPrompt = false;
    private boolean generatingNow = false;
    private boolean syllabusBusy = false;
    private boolean destroyed = false;
    @Nullable private AtomicBoolean activeGenCancelFlag;
    private String recentGenResultTitle = "";
    private String recentGenResultStatus = "";

    public static void openPicker(
            @Nullable BaseFragment fragment,
            @Nullable List<EveAdminModels.AdminExamItem> exams,
            @Nullable Runnable onGenerated) {
        if (fragment == null) return;
        EveAdminUiChrome.safePresentFragment(fragment, new EveAdminExamPickerFragment(
                "Generate Mock Test",
                "Pick exam",
                EveAdminControlCenterActivity.KEY_LAST_PROMPT_EXAM_ID,
                exams,
                (pickerFragment, picked, allExams) -> EveAdminUiChrome.safePresentFragment(pickerFragment,
                        new EveAdminExamPromptFragment(picked, allExams, onGenerated), true)));
    }

    public EveAdminExamPromptFragment(
            EveAdminModels.AdminExamItem exam,
            @Nullable List<EveAdminModels.AdminExamItem> allExams,
            @Nullable Runnable onChanged) {
        this.exam = exam;
        this.availableExams = allExams != null ? new ArrayList<>(allExams) : new ArrayList<>();
        if (this.availableExams.isEmpty() && exam != null) {
            this.availableExams.add(exam);
        }
        this.onChanged = onChanged;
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
        if (hasUnsavedPromptChanges()) {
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

        promptForm = new PromptSettingsHolder(context, getResourceProvider(), this::syncSaveIcon, () -> openCustomCycleDialog());
        promptForm.bindExam(exam);
        generateForm = new GenerateNowHolder(context, getResourceProvider());
        generateForm.bindExam(exam);

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "AI Prompt Studio",
                EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) + " \u2022 " + exam.questionCount + " Qs",
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (hasUnsavedPromptChanges()) {
                                EveAdminUiChrome.showDiscardChangesDialog(
                                        EveAdminExamPromptFragment.this,
                                        EveAdminExamPromptFragment.this::finishFragment);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_SAVE) {
                            savePromptSettingsOnly();
                        }
                    }
                },
                () -> {
                    if (promptForm != null) promptForm.updateColors();
                    if (generateForm != null) generateForm.updateColors();
                    if (saveMenuItem != null) saveMenuItem.updateColors(getResourceProvider());
                }
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            saveMenuItem = EveAdminUiChrome.attachDoneButton(
                    menu, MENU_SAVE, context, getResourceProvider(), "Save AI Prompt");
            syncSaveIcon();
        }

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (activeGenCancelFlag != null) {
            activeGenCancelFlag.set(true);
        }
        super.onFragmentDestroy();
    }

    private boolean isBusy() {
        return savingPrompt || syllabusBusy;
    }

    private boolean hasUnsavedPromptChanges() {
        if (promptForm == null || exam == null) {
            return false;
        }
        String savedPrompt = (!TextUtils.isEmpty(exam.aiPrompt) ? exam.aiPrompt : exam.generationPrompt).trim();
        String curPrompt = promptForm.getPromptText().trim();
        return !TextUtils.equals(savedPrompt, curPrompt)
                || !TextUtils.equals(exam.aiLanguage, promptForm.getSelectedLanguage())
                || !TextUtils.equals(exam.aiDifficulty, promptForm.getSelectedDifficulty())
                || exam.easyEveryNTests != promptForm.getSelectedEasyCycle();
    }

    private void syncSaveIcon() {
        if (saveMenuItem != null) {
            saveMenuItem.setLoading(savingPrompt);
            saveMenuItem.setReady(hasUnsavedPromptChanges());
        }
    }

    private void updateList() {
        if (exam != null) {
            EveAdminUiChrome.setHeaderTitleAndSubtitle(
                    simpleActionBar,
                    "AI Prompt Studio",
                    EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) + " \u2022 " + exam.questionCount + " Qs");
        }
        if (generateForm != null) {
            generateForm.setProgressVisible(generatingNow);
        }
        syncSaveIcon();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (availableExams.size() > 1) {
            items.add(UItem.asHeader("Target Exam"));
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    ID_SELECT_EXAM,
                    exam,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            exam.id,
                            exam.examName,
                            exam.category + " \u2022 " + exam.timeLimitMinutes + " min \u2022 " + exam.questionCount + " Qs",
                            exam.avatarUrl,
                            exam.avatarEmoji,
                            exam.avatarColor,
                            "Switch",
                            EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
            items.add(UItem.asShadow(null));
        }

        items.add(UItem.asHeader("Prompt Settings"));
        if (promptForm != null) {
            items.add(UItem.asCustom(promptForm.view));
        }
        items.add(UItem.asShadow(
                "Tap the top checkmark to save your prompt, language, and difficulty settings."));

        items.add(UItem.asHeader("Syllabus PDF Context"));
        String syllabusSub = buildSyllabusSubtitle(exam);
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SYLLABUS_UPLOAD,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_folders,
                TextUtils.isEmpty(exam.syllabusFileName) ? "Upload Syllabus PDF" : "Replace Syllabus PDF",
                syllabusSub,
                null));
        if (!TextUtils.isEmpty(exam.syllabusFileName)) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_SYLLABUS_REMOVE,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_delete,
                    "Remove Attached Syllabus",
                    exam.syllabusFileName,
                    null));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Generate now"));
        if (generateForm != null) {
            items.add(UItem.asCustom(generateForm.view));
        }
        if (!generatingNow) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_GENERATE_NOW,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_send,
                    "Generate AI Mock Test Now",
                    "Generates with the configured AI provider; new tests wait in Review Queue",
                    null));
        } else {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CANCEL_GENERATE,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_block,
                    "Cancel Generation Request",
                    "Generating test on EVE Cloud — tap to stop waiting",
                    "Running"));
        }

        String lastStatus = !TextUtils.isEmpty(exam.lastGenerationStatus) ? exam.lastGenerationStatus : "idle";
        String lastTimeText = exam.lastGenerationTimeMs > 0L
                ? EveAdminUiChrome.formatDateTime(exam.lastGenerationTimeMs)
                : exam.lastGeneratedDate;
        String lastSub;
        if ("failed".equalsIgnoreCase(lastStatus) && !TextUtils.isEmpty(exam.lastGenerationError)) {
            lastSub = exam.lastGenerationError + (!TextUtils.isEmpty(lastTimeText) ? (" \u2022 " + lastTimeText) : "");
        } else if (!TextUtils.isEmpty(lastTimeText)) {
            lastSub = "Recorded " + lastTimeText;
        } else {
            lastSub = "No generation run recorded yet for this exam";
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_LAST_GEN_STATUS,
                "failed".equalsIgnoreCase(lastStatus) ? IconBackgroundColors.RED.top : IconBackgroundColors.BLUE.top,
                "failed".equalsIgnoreCase(lastStatus) ? IconBackgroundColors.RED.bottom : IconBackgroundColors.BLUE.bottom,
                "failed".equalsIgnoreCase(lastStatus) ? R.drawable.msg_warning : R.drawable.msg_info,
                "Last Generation Result",
                lastSub,
                lastStatus.toUpperCase(Locale.US)));

        if (!TextUtils.isEmpty(recentGenResultTitle)) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_OPEN_REVIEW_QUEUE,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_list,
                    "Open Test Review Queue",
                    "Created \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(recentGenResultTitle)
                            + "\" (" + recentGenResultStatus + ") \u2022 pending approval",
                    "Review"));
        } else {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_OPEN_REVIEW_QUEUE,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_list,
                    "Open Test Review Queue",
                    "Generated tests stay pending in Review Queue until approved",
                    null));
        }
        items.add(UItem.asShadow(null));
    }

    private static String buildSyllabusSubtitle(@NonNull EveAdminModels.AdminExamItem exam) {
        if (TextUtils.isEmpty(exam.syllabusFileName)) {
            return "No PDF attached \u2014 attach syllabus for grounded AI questions";
        }
        StringBuilder sb = new StringBuilder(exam.syllabusFileName);
        if (exam.syllabusSizeBytes > 0L) {
            sb.append(" \u2022 ").append(AndroidUtilities.formatFileSize(exam.syllabusSizeBytes));
        }
        if (exam.syllabusUploadedAtMs > 0L) {
            sb.append(" \u2022 Uploaded ").append(EveAdminUiChrome.formatDateTime(exam.syllabusUploadedAtMs));
        }
        return sb.toString();
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_OPEN_REVIEW_QUEUE) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
            return;
        }
        if (item.id == ID_CANCEL_GENERATE) {
            cancelGenerationWait();
            return;
        }
        if (isBusy()) return;
        if (item.id == ID_SELECT_EXAM) {
            openSharedExamSwitcher();
        } else if (item.id == ID_SYLLABUS_UPLOAD) {
            launchSyllabusPdfPicker();
        } else if (item.id == ID_SYLLABUS_REMOVE) {
            confirmRemoveSyllabus();
        } else if (item.id == ID_GENERATE_NOW) {
            triggerGenerateNow();
        } else if (item.id == ID_LAST_GEN_STATUS && "failed".equalsIgnoreCase(exam.lastGenerationStatus)) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment(EveAdminGeneratedTestsReviewFragment.TAB_FAILED));
        }
    }

    private void openSharedExamSwitcher() {
        if (availableExams.size() < 2) return;
        Runnable proceed = () -> EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPickerFragment(
                "Switch Exam",
                "AI Prompt Studio",
                EveAdminControlCenterActivity.KEY_LAST_PROMPT_EXAM_ID,
                availableExams,
                (pickerFragment, picked, all) -> {
                    this.exam = picked;
                    this.recentGenResultTitle = "";
                    this.recentGenResultStatus = "";
                    if (promptForm != null) promptForm.bindExam(picked);
                    if (generateForm != null) generateForm.bindExam(picked);
                    updateList();
                    pickerFragment.finishFragment();
                }));
        if (hasUnsavedPromptChanges()) {
            EveAdminUiChrome.showDiscardChangesDialog(this, proceed);
        } else {
            proceed.run();
        }
    }

    private void launchSyllabusPdfPicker() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/pdf");
        startActivityForResult(Intent.createChooser(intent, "Select Syllabus PDF"), REQ_PICK_SYLLABUS_PDF);
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK_SYLLABUS_PDF && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            handlePickedPdf(data.getData());
            return;
        }
        super.onActivityResultFragment(requestCode, resultCode, data);
    }

    private void handlePickedPdf(Uri uri) {
        Activity activity = getParentActivity();
        if (activity == null || uri == null) return;
        syllabusBusy = true;
        updateList();

        final EveAdminRepository.ResultCallback<EveAdminModels.AdminExamItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AdminExamItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.AdminExamItem updated) {
                        if (destroyed) return;
                        syllabusBusy = false;
                        if (updated != null) {
                            replaceCurrentExam(updated);
                        }
                        repo.invalidateCache();
                        BulletinFactory.of(EveAdminExamPromptFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, "Syllabus attached: " + exam.syllabusFileName).show();
                        if (onChanged != null) onChanged.run();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        syllabusBusy = false;
                        updateList();
                        BulletinFactory.of(EveAdminExamPromptFragment.this)
                                .createErrorBulletin(message != null ? message : "Syllabus upload failed.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            final byte[] bytes;
            try {
                bytes = readUriBytes(activity, uri, MAX_SYLLABUS_BYTES);
            } catch (Exception ex) {
                repo.postError(cb, ex.getMessage() != null ? ex.getMessage() : "Could not read selected PDF.", 0, "readSyllabusPdf");
                return;
            }
            if (bytes == null || bytes.length == 0) {
                repo.postError(cb, "Could not read selected PDF or file exceeds 18MB.", 0, "readSyllabusPdf");
                return;
            }
            String fileName = resolveFileName(activity, uri);
            JSONObject data = repo.uploadExamSyllabusPdf(token, exam.id, fileName, bytes);
            String url = data != null ? data.optString("syllabusUrl", exam.syllabusUrl) : exam.syllabusUrl;
            String savedName = data != null ? data.optString("syllabusFileName", fileName) : fileName;
            long sizeBytes = data != null ? data.optLong("syllabusSizeBytes", bytes.length) : bytes.length;
            long uploadedAt = data != null ? data.optLong("syllabusUploadedAt", System.currentTimeMillis()) : System.currentTimeMillis();
            repo.postSuccess(cb, exam.withSyllabus(url, savedName, sizeBytes, uploadedAt));
        });
    }

    private void confirmRemoveSyllabus() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String safeName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle("Remove Syllabus PDF");
        builder.setMessage("Detach \"" + exam.syllabusFileName + "\" from " + safeName + "?");
        builder.setPositiveButton("Remove", (d, w) -> {
            syllabusBusy = true;
            updateList();
            EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                @Override
                public void onSuccess(Void data) {
                    if (destroyed) return;
                    syllabusBusy = false;
                    replaceCurrentExam(exam.withSyllabus("", "", 0L, 0L));
                    repo.invalidateCache();
                    BulletinFactory.of(EveAdminExamPromptFragment.this)
                            .createSimpleBulletin(R.raw.info, "Syllabus removed").show();
                    if (onChanged != null) onChanged.run();
                    updateList();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    syllabusBusy = false;
                    updateList();
                    BulletinFactory.of(EveAdminExamPromptFragment.this)
                            .createErrorBulletin(message != null ? message : "Remove failed.").show();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                repo.removeSyllabus(token, exam.id);
                repo.postSuccess(cb, null);
            });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }

    private void savePromptSettingsOnly() {
        if (savingPrompt || promptForm == null) return;
        final String prompt = promptForm.getPromptText();
        if (prompt.length() > MAX_PROMPT_CHARS) {
            BulletinFactory.of(this).createErrorBulletin("Master AI Prompt cannot exceed " + MAX_PROMPT_CHARS + " characters.").show();
            return;
        }
        final String lang = promptForm.getSelectedLanguage();
        final String diff = promptForm.getSelectedDifficulty();
        final int easyCycle = promptForm.getSelectedEasyCycle();
        String prevPrompt = !TextUtils.isEmpty(exam.aiPrompt) ? exam.aiPrompt : exam.generationPrompt;
        StringBuilder diffSummary = new StringBuilder();
        EveAdminUiChrome.appendConfigDiffLine(diffSummary, "AI Language", exam.aiLanguage, lang);
        EveAdminUiChrome.appendConfigDiffLine(diffSummary, "AI Difficulty", exam.aiDifficulty, diff);
        EveAdminUiChrome.appendConfigDiffLine(diffSummary, "Easy Booster Cycle",
                EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(exam.easyEveryNTests),
                EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(easyCycle));
        EveAdminUiChrome.appendConfigDiffLine(diffSummary, "Master AI Prompt", prevPrompt, prompt);

        EveAdminUiChrome.showConfigSafetyConfirmDialog(
                this,
                "Save AI Prompt Settings?",
                diffSummary.toString(),
                "Save Prompt",
                () -> {
                    savingPrompt = true;
                    updateList();
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            savingPrompt = false;
                            replaceCurrentExam(exam.withAiSettings(prompt, lang, diff, easyCycle));
                            repo.invalidateCache();
                            BulletinFactory.of(EveAdminExamPromptFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "AI prompt settings saved").show();
                            if (onChanged != null) onChanged.run();
                            updateList();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            savingPrompt = false;
                            updateList();
                            BulletinFactory.of(EveAdminExamPromptFragment.this)
                                    .createErrorBulletin(message != null ? message : "Save failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.saveExamAiSettings(token, exam.id, prompt, lang, diff, easyCycle);
                        repo.postSuccess(cb, null);
                    });
                });
    }

    private void triggerGenerateNow() {
        if (generatingNow || savingPrompt || promptForm == null || generateForm == null) {
            return;
        }
        final String prompt = promptForm.getPromptText();
        if (prompt.length() > MAX_PROMPT_CHARS) {
            BulletinFactory.of(this).createErrorBulletin("Master AI Prompt cannot exceed " + MAX_PROMPT_CHARS + " characters.").show();
            return;
        }
        final String lang = promptForm.getSelectedLanguage();
        final String diff = promptForm.getSelectedDifficulty();
        final String label = generateForm.getTestLabel();
        if (!generateForm.validateQuestionCount()) {
            BulletinFactory.of(this).createErrorBulletin("Question count must be between 1 and 200.").show();
            return;
        }
        final int count = generateForm.getQuestionCount(exam.questionCount);

        generatingNow = true;
        recentGenResultTitle = "";
        recentGenResultStatus = "";
        final AtomicBoolean cancelledFlag = new AtomicBoolean(false);
        activeGenCancelFlag = cancelledFlag;
        updateList();

        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject res) {
                if (destroyed || cancelledFlag.get()) return;
                generatingNow = false;
                JSONObject data = res != null ? res.optJSONObject("data") : null;
                String title = data != null ? data.optString("title", label) : label;
                String status = data != null ? data.optString("status", "draft") : "draft";
                recentGenResultTitle = title;
                recentGenResultStatus = status;
                if (hasUnsavedPromptChanges()) {
                    replaceCurrentExam(exam.withAiSettings(prompt, lang, diff, promptForm.getSelectedEasyCycle()));
                }
                repo.invalidateCache();
                BulletinFactory.of(EveAdminExamPromptFragment.this)
                        .createSimpleBulletin(
                                R.raw.contact_check,
                                "Generated \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(title)
                                        + "\" (pending in Review Queue)").show();
                if (onChanged != null) onChanged.run();
                updateList();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed || cancelledFlag.get()) return;
                generatingNow = false;
                updateList();
                BulletinFactory.of(EveAdminExamPromptFragment.this)
                        .createErrorBulletin(message != null ? message : "Generation failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            if (cancelledFlag.get()) return;
            JSONObject res = repo.generateTestNow(token, exam.id, count, label, prompt, lang, diff);
            if (!cancelledFlag.get()) {
                repo.postSuccess(cb, res);
            }
        });
    }

    private void cancelGenerationWait() {
        if (!generatingNow) return;
        if (activeGenCancelFlag != null) {
            activeGenCancelFlag.set(true);
        }
        generatingNow = false;
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info,
                "Stopped waiting. If the server job completes, it will appear in Review Queue.").show();
        updateList();
    }

    private void replaceCurrentExam(EveAdminModels.AdminExamItem updated) {
        this.exam = updated;
        for (int i = 0; i < availableExams.size(); i++) {
            if (availableExams.get(i).id.equals(updated.id)) {
                availableExams.set(i, updated);
                break;
            }
        }
    }

    static byte[] readUriBytes(Context context, Uri uri, int maxBytes) throws Exception {
        try (InputStream is = context.getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = is.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IllegalArgumentException("PDF exceeds 18MB limit.");
                }
                baos.write(buf, 0, read);
            }
            return baos.toByteArray();
        }
    }

    static String resolveFileName(Context context, Uri uri) {
        String name = "syllabus.pdf";
        try (Cursor cursor = context.getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String candidate = cursor.getString(idx);
                    if (candidate != null && !candidate.trim().isEmpty()) {
                        name = candidate.trim();
                    }
                }
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminExamPromptFragment", "resolveFileName failed", t);
        }
        return name;
    }

    private void openCustomCycleDialog() {
        Activity act = getParentActivity();
        if (act == null || promptForm == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(24), dp(8), dp(24), dp(4));
        EditTextBoldCursor input = new EditTextBoldCursor(act);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        int current = promptForm.getSelectedEasyCycle();
        input.setText(current >= 2 ? String.valueOf(current) : "3");
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        input.setHint("Enter 2 to 10");
        container.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        showDialog(new AlertDialog.Builder(act, rp)
                .setTitle("Custom Easy Booster Cycle (2–10)")
                .setView(container)
                .setPositiveButton("Apply", (d, w) -> {
                    String raw = input.getText() != null ? input.getText().toString().trim() : "";
                    try {
                        int val = Integer.parseInt(raw);
                        if (val >= 2 && val <= 10) {
                            promptForm.setSelectedEasyCycle(val);
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                    BulletinFactory.of(this).createErrorBulletin("Enter a number between 2 and 10.").show();
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private static final class PromptSettingsHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final OutlineTextContainerView promptOutline;
        private final EditTextBoldCursor promptInput;
        private final TextView charCounterView;
        private final TextView[] langChips = new TextView[LANG_VALUES.length];
        private final TextView[] diffChips = new TextView[DIFF_VALUES.length];
        private static final int[] CYCLE_PRESET_VALUES = new int[] { 0, 3, 4, 5, -1 };
        private static final String[] CYCLE_PRESET_LABELS = new String[] { "Off", "3rd", "4th", "5th", "Custom" };
        private final TextView[] cycleChips = new TextView[CYCLE_PRESET_VALUES.length];
        private final TextView cyclePreviewView;
        private final ArrayList<TextView> sectionHeaders = new ArrayList<>();
        private final Runnable onDirtyChanged;

        private String selectedLang = "bilingual";
        private String selectedDiff = "mixed";
        private int selectedEasyCycle = 0;
        private String currentTestNumber = "Test 1";
        private boolean binding = false;

        PromptSettingsHolder(Context context, Theme.ResourcesProvider rp, Runnable onDirtyChanged, @Nullable Runnable onCustomCycleTap) {
            this.rp = rp;
            this.onDirtyChanged = onDirtyChanged;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(12), dp(16), dp(14));

            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView promptLbl = new TextView(context);
            promptLbl.setText("Master AI Prompt");
            promptLbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            promptLbl.setTypeface(AndroidUtilities.bold());
            sectionHeaders.add(promptLbl);
            charCounterView = new TextView(context);
            charCounterView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            headerRow.addView(promptLbl, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            headerRow.addView(charCounterView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            view.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            promptOutline = new OutlineTextContainerView(context, rp);
            promptOutline.setText("Prompt Instructions");
            promptInput = new EditTextBoldCursor(context);
            promptInput.setHint("Write subject emphasis, question style, exam tier difficulty, or recent pattern focus...");
            promptInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            promptInput.setPadding(dp(16), dp(14), dp(16), dp(12));
            promptInput.setCursorSize(dp(20));
            promptInput.setCursorWidth(1.5f);
            promptInput.setFilters(new InputFilter[] { new InputFilter.LengthFilter(MAX_PROMPT_CHARS) });
            promptInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            promptInput.setSingleLine(false);
            promptInput.setMinLines(4);
            promptInput.setGravity(Gravity.TOP | Gravity.START);
            promptInput.setBackground(null);
            promptInput.setOnFocusChangeListener((v, hasFocus) -> promptOutline.animateSelection(hasFocus ? 1f : 0f));
            promptInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    updateCounter();
                    if (!binding && onDirtyChanged != null) onDirtyChanged.run();
                }
            });
            promptOutline.attachEditText(promptInput);
            promptOutline.addView(promptInput, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
            promptOutline.animateSelection(false, true, false);
            view.addView(promptOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            addLabel(context, "Question Language Mode");
            LinearLayout langRow = new LinearLayout(context);
            langRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < LANG_VALUES.length; i++) {
                final int idx = i;
                TextView chip = new TextView(context);
                chip.setText(LANG_LABELS[i]);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                chip.setTypeface(AndroidUtilities.bold());
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(8), dp(9), dp(8), dp(9));
                chip.setOnClickListener(v -> {
                    selectedLang = LANG_VALUES[idx];
                    updateChipStyles();
                    if (onDirtyChanged != null) onDirtyChanged.run();
                });
                langChips[i] = chip;
                langRow.addView(chip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 4, 0, i == LANG_VALUES.length - 1 ? 0 : 4, 0));
            }
            view.addView(langRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            addLabel(context, "Difficulty Calibration");
            LinearLayout diffRow = new LinearLayout(context);
            diffRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < DIFF_VALUES.length; i++) {
                final int idx = i;
                TextView chip = new TextView(context);
                chip.setText(DIFF_LABELS[i]);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
                chip.setTypeface(AndroidUtilities.bold());
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(6), dp(9), dp(6), dp(9));
                chip.setOnClickListener(v -> {
                    selectedDiff = DIFF_VALUES[idx];
                    updateChipStyles();
                    if (onDirtyChanged != null) onDirtyChanged.run();
                });
                diffChips[i] = chip;
                diffRow.addView(chip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 3, 0, i == DIFF_VALUES.length - 1 ? 0 : 3, 0));
            }
            view.addView(diffRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            addLabel(context, "Easy Booster Cycle");
            LinearLayout cycleRow = new LinearLayout(context);
            cycleRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < CYCLE_PRESET_VALUES.length; i++) {
                final int presetVal = CYCLE_PRESET_VALUES[i];
                TextView chip = new TextView(context);
                chip.setText(CYCLE_PRESET_LABELS[i]);
                chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                chip.setTypeface(AndroidUtilities.bold());
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(4), dp(8), dp(4), dp(8));
                chip.setOnClickListener(v -> {
                    if (presetVal == -1) {
                        if (onCustomCycleTap != null) onCustomCycleTap.run();
                    } else {
                        setSelectedEasyCycle(presetVal);
                    }
                });
                cycleChips[i] = chip;
                cycleRow.addView(chip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 3, 0, i == CYCLE_PRESET_VALUES.length - 1 ? 0 : 3, 0));
            }
            view.addView(cycleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            cyclePreviewView = new TextView(context);
            cyclePreviewView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            view.addView(cyclePreviewView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

            updateCounter();
            updateColors();
        }

        private TextView addLabel(Context context, String text) {
            TextView tv = new TextView(context);
            tv.setText(text);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            tv.setTypeface(AndroidUtilities.bold());
            view.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 6));
            sectionHeaders.add(tv);
            return tv;
        }

        void bindExam(EveAdminModels.AdminExamItem exam) {
            if (exam == null) return;
            binding = true;
            String bestPrompt = !TextUtils.isEmpty(exam.aiPrompt) ? exam.aiPrompt : exam.generationPrompt;
            promptInput.setText(bestPrompt != null ? bestPrompt : "");
            selectedLang = normalize(exam.aiLanguage, LANG_VALUES, "bilingual");
            selectedDiff = normalize(exam.aiDifficulty, DIFF_VALUES, "mixed");
            selectedEasyCycle = (exam.easyEveryNTests >= 2 && exam.easyEveryNTests <= 10) ? exam.easyEveryNTests : 0;
            currentTestNumber = exam.testNumber;
            binding = false;
            updateCounter();
            updateChipStyles();
        }

        void setSelectedEasyCycle(int val) {
            selectedEasyCycle = (val >= 2 && val <= 10) ? val : 0;
            updateChipStyles();
            if (!binding && onDirtyChanged != null) onDirtyChanged.run();
        }

        private void updateCounter() {
            int len = promptInput.getText() != null ? promptInput.getText().length() : 0;
            charCounterView.setText(len + " / " + MAX_PROMPT_CHARS);
            int color = len >= MAX_PROMPT_CHARS
                    ? Theme.getColor(Theme.key_text_RedRegular, rp)
                    : Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            charCounterView.setTextColor(color);
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int hint = Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp);
            int cursor = Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp);
            int fieldBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);

            for (TextView tv : sectionHeaders) {
                tv.setTextColor(blue);
            }
            promptInput.setTextColor(text);
            promptInput.setHintTextColor(hint);
            promptInput.setCursorColor(cursor);
            promptOutline.updateColor();
            updateCounter();
            updateChipStyles();
        }

        private void updateChipStyles() {
            int blue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            for (int i = 0; i < LANG_VALUES.length; i++) {
                boolean active = LANG_VALUES[i].equalsIgnoreCase(selectedLang);
                langChips[i].setTextColor(active ? blue : text);
                langChips[i].setBackground(Theme.createRoundRectDrawable(
                        dp(8), active ? Theme.multAlpha(blue, 0.16f) : gray));
            }
            for (int i = 0; i < DIFF_VALUES.length; i++) {
                boolean active = DIFF_VALUES[i].equalsIgnoreCase(selectedDiff);
                diffChips[i].setTextColor(active ? blue : text);
                diffChips[i].setBackground(Theme.createRoundRectDrawable(
                        dp(8), active ? Theme.multAlpha(blue, 0.16f) : gray));
            }
            boolean isCustomCycle = selectedEasyCycle >= 2 && selectedEasyCycle != 3 && selectedEasyCycle != 4 && selectedEasyCycle != 5;
            for (int i = 0; i < CYCLE_PRESET_VALUES.length; i++) {
                int pv = CYCLE_PRESET_VALUES[i];
                boolean active = (pv == -1 && isCustomCycle) || (pv >= 0 && pv == selectedEasyCycle);
                if (pv == -1) {
                    cycleChips[i].setText(isCustomCycle ? ("Every " + selectedEasyCycle) : "Custom");
                }
                cycleChips[i].setTextColor(active ? blue : text);
                cycleChips[i].setBackground(Theme.createRoundRectDrawable(
                        dp(8), active ? Theme.multAlpha(blue, 0.16f) : gray));
            }
            if (cyclePreviewView != null) {
                cyclePreviewView.setText(EveAdminExamDetailFragment.formatNextTestDifficultyPreview(
                        selectedDiff, selectedEasyCycle, currentTestNumber));
                cyclePreviewView.setTextColor(Theme.getColor(
                        selectedEasyCycle >= 2 ? Theme.key_windowBackgroundWhiteGreenText : Theme.key_windowBackgroundWhiteGrayText,
                        rp));
            }
        }

        int getSelectedEasyCycle() {
            return selectedEasyCycle;
        }

        String getPromptText() {
            return promptInput.getText() != null ? promptInput.getText().toString().trim() : "";
        }

        String getSelectedLanguage() {
            return selectedLang;
        }

        String getSelectedDifficulty() {
            return selectedDiff;
        }

        private static String normalize(String raw, String[] valid, String fallback) {
            String clean = raw != null ? raw.trim().toLowerCase(Locale.US) : "";
            for (String v : valid) {
                if (v.equals(clean)) return v;
            }
            return fallback;
        }
    }

    private static final class GenerateNowHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final OutlineTextContainerView testNameOutline;
        private final OutlineTextContainerView countOutline;
        private final EditTextBoldCursor testNameInput;
        private final EditTextBoldCursor countInput;
        private final LineProgressView progressView;

        GenerateNowHolder(Context context, Theme.ResourcesProvider rp) {
            this.rp = rp;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(12), dp(16), dp(14));

            LinearLayout genRow = new LinearLayout(context);
            genRow.setOrientation(LinearLayout.HORIZONTAL);

            testNameOutline = new OutlineTextContainerView(context, rp);
            testNameOutline.setText("Test name");
            testNameInput = new EditTextBoldCursor(context);
            testNameInput.setHint("e.g. Test 4");
            testNameInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            testNameInput.setPadding(dp(14), dp(14), dp(14), dp(12));
            testNameInput.setCursorSize(dp(20));
            testNameInput.setCursorWidth(1.5f);
            testNameInput.setSingleLine(true);
            testNameInput.setBackground(null);
            testNameInput.setOnFocusChangeListener((v, hasFocus) -> testNameOutline.animateSelection(hasFocus ? 1f : 0f));
            testNameOutline.attachEditText(testNameInput);
            testNameOutline.addView(testNameInput, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
            testNameOutline.animateSelection(false, true, false);

            countOutline = new OutlineTextContainerView(context, rp);
            countOutline.setText("Questions (1–200)");
            countInput = new EditTextBoldCursor(context);
            countInput.setHint("25");
            countInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            countInput.setPadding(dp(14), dp(14), dp(14), dp(12));
            countInput.setCursorSize(dp(20));
            countInput.setCursorWidth(1.5f);
            countInput.setSingleLine(true);
            countInput.setBackground(null);
            countInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            countInput.setOnFocusChangeListener((v, hasFocus) -> countOutline.animateSelection(hasFocus ? 1f : 0f));
            countInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    countOutline.animateError(0f);
                }
            });
            countOutline.attachEditText(countInput);
            countOutline.addView(countInput, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
            countOutline.animateSelection(false, true, false);

            genRow.addView(testNameOutline, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.7f, 0, 0, 8, 0));
            genRow.addView(countOutline, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.3f));
            view.addView(genRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            progressView = new LineProgressView(context);
            progressView.setVisibility(View.GONE);
            view.addView(progressView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 4, 0, 12, 0, 0));

            updateColors();
        }

        boolean validateQuestionCount() {
            String raw = countInput.getText() != null ? countInput.getText().toString().trim() : "";
            try {
                int val = Integer.parseInt(raw);
                boolean ok = val >= 1 && val <= 200;
                countOutline.animateError(ok ? 0f : 1f);
                return ok;
            } catch (Throwable ignored) {
                countOutline.animateError(1f);
                return false;
            }
        }

        void bindExam(EveAdminModels.AdminExamItem exam) {
            if (exam == null) return;
            testNameInput.setText(!TextUtils.isEmpty(exam.testNumber) ? exam.testNumber : "Test 1");
            int q = exam.questionCount > 0 ? Math.max(1, Math.min(200, exam.questionCount)) : 25;
            countInput.setText(String.valueOf(q));
        }

        void setProgressVisible(boolean visible) {
            progressView.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible) {
                progressView.setProgress(0.65f, true);
            } else {
                progressView.setProgress(0f, false);
            }
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int hint = Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp);
            int cursor = Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp);

            testNameOutline.updateColor();
            countOutline.updateColor();
            for (EditTextBoldCursor et : new EditTextBoldCursor[] { testNameInput, countInput }) {
                et.setTextColor(text);
                et.setHintTextColor(hint);
                et.setCursorColor(cursor);
            }
            progressView.setProgressColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        }

        String getTestLabel() {
            String v = testNameInput.getText() != null ? testNameInput.getText().toString().trim() : "";
            return v.isEmpty() ? "Test 1" : v;
        }

        int getQuestionCount(int fallback) {
            try {
                String raw = countInput.getText() != null ? countInput.getText().toString().trim() : "";
                int val = Integer.parseInt(raw);
                return Math.max(1, Math.min(200, val));
            } catch (Throwable ignored) {
                return Math.max(1, Math.min(200, fallback > 0 ? fallback : 25));
            }
        }
    }
}
