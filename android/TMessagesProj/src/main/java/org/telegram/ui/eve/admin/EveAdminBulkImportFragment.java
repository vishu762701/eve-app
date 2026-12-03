package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LineProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Telegram-native 2-Step Bulk Question Importer (JSON / CSV).
 * Questions attach at individual exam/sub-exam level (questions.exam_id = exams.id).
 * Step 1: Preview & Validate against schema + in-file + existing exam bank duplicates.
 * Step 2: Chunked Import (1..300 per POST /api/questions/batch call) preserving earlier chunks if a later chunk fails.
 */
public class EveAdminBulkImportFragment extends BaseFragment {

    private static final int REQ_PICK_IMPORT_FILE = 6412;

    private static final int ID_TARGET_EXAM = 101;
    private static final int ID_PICK_FILE = 102;
    private static final int ID_EXPORT_CSV_TEMPLATE = 103;
    private static final int ID_COPY_JSON_TEMPLATE = 104;
    private static final int ID_STEP1_VALIDATE = 201;
    private static final int ID_COPY_ERROR_REPORT = 202;
    private static final int ID_STEP2_IMPORT = 301;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable private final Runnable onImported;

    private EveAdminModels.AdminExamItem targetExam;
    private String initialRawText;
    private UniversalRecyclerView listView;
    private InputCardHolder inputCard;
    @Nullable private ProgressCardHolder progressCard;

    private boolean validating = false;
    private boolean importing = false;
    private boolean destroyed = false;

    @Nullable private EveAdminQuestionDialogs.BulkImportAnalysis lastAnalysis;
    private String finalImportSummary = "";
    private final List<String> chunkFailures = new ArrayList<>();

    public EveAdminBulkImportFragment(
            @NonNull EveAdminModels.AdminExamItem targetExam,
            @Nullable String prefillText,
            @Nullable Runnable onImported) {
        this.targetExam = targetExam;
        this.initialRawText = prefillText != null ? prefillText : "";
        this.onImported = onImported;
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && targetExam != null && super.onFragmentCreate();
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

        inputCard = new InputCardHolder(context, getResourceProvider(), initialRawText);
        progressCard = new ProgressCardHolder(context, getResourceProvider());

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Bulk Import Questions",
                EveAnimatedEmojiHelper.stripMarkupToPlainText(targetExam.examName),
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
                () -> {
                    if (inputCard != null) inputCard.updateColors();
                    if (progressCard != null) progressCard.updateColors();
                }
        );
        listView = chrome.listView;
        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private void updateList() {
        EveAdminUiChrome.setHeaderTitleAndSubtitle(
                simpleActionBar,
                "Bulk Import Questions",
                EveAnimatedEmojiHelper.stripMarkupToPlainText(targetExam.examName));
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asHeader("Target Exam or Sub-Exam"));
        boolean isSub = !TextUtils.isEmpty(targetExam.parentExamId.trim());
        items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                ID_TARGET_EXAM,
                targetExam,
                new EveAdminUiChrome.AvatarRowCell.Payload(
                        targetExam.id,
                        targetExam.examName,
                        (isSub ? "Sub-exam \u2022 " : "Main exam \u2022 ")
                                + targetExam.category + " \u2022 Questions attach to this exam ID",
                        targetExam.avatarUrl,
                        targetExam.avatarEmoji,
                        targetExam.avatarColor,
                        "Change",
                        EveAdminUiChrome.AvatarRowCell.BADGE_BLUE)));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Templates & File Source"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PICK_FILE,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_openin,
                "Pick .json or .csv File",
                "Load up to 2 MB JSON array or CSV rows into editor below",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_EXPORT_CSV_TEMPLATE,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_download,
                "Export CSV Template (Hindi + PYQ)",
                "Share or copy CSV template with all supported columns",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_COPY_JSON_TEMPLATE,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_copy,
                "Copy JSON Template",
                "Copies valid sample JSON array with Hindi & PYQ fields",
                null));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Paste JSON or CSV Content"));
        items.add(UItem.asCustom(inputCard.view));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_STEP1_VALIDATE,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_view_file,
                validating ? "Validating & Checking Duplicates..." : "Step 1: Preview & Validate (Nothing Saved)",
                "Checks schema, distinct options, in-file duplicates & exam bank duplicates",
                null));
        items.add(UItem.asShadow(null));

        if (lastAnalysis != null) {
            items.add(UItem.asHeader("Step 1 Validation Summary (" + lastAnalysis.format + ")"));
            int dupeTotal = lastAnalysis.inFileDuplicates.size() + lastAnalysis.existingBankDuplicates.size();
            String reportSummary = String.format(Locale.US,
                    "Total parsed: %d\nReady to import (unique valid): %d\nInvalid rows: %d\nDuplicates skipped: %d (%d in-file, %d already in exam)",
                    lastAnalysis.totalRows,
                    lastAnalysis.uniqueValidQuestions.length(),
                    lastAnalysis.invalidRows.size(),
                    dupeTotal,
                    lastAnalysis.inFileDuplicates.size(),
                    lastAnalysis.existingBankDuplicates.size());
            items.add(UItem.asShadow(reportSummary));

            if (!lastAnalysis.invalidRows.isEmpty() || dupeTotal > 0) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_COPY_ERROR_REPORT,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_copy,
                        "Copy Row Errors & Duplicate Report",
                        buildErrorPreviewLine(lastAnalysis),
                        (lastAnalysis.invalidRows.size() + dupeTotal) + " issues"));
            }

            if (lastAnalysis.uniqueValidQuestions.length() > 0) {
                int chunks = EveAdminQuestionDialogs.splitIntoChunks(
                        lastAnalysis.uniqueValidQuestions, EveAdminQuestionDialogs.BATCH_CHUNK_LIMIT).size();
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_STEP2_IMPORT,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_select,
                        importing
                                ? "Importing Chunks..."
                                : ("Step 2: Import " + lastAnalysis.uniqueValidQuestions.length() + " Questions"),
                        chunks > 1
                                ? ("Splits cleanly into " + chunks + " chunks of up to 300 questions")
                                : "Uploads in 1 batch to POST /api/questions/batch",
                        importing ? "Running" : "Confirm"));
            }
            items.add(UItem.asShadow(null));
        }

        if (importing || !finalImportSummary.isEmpty()) {
            items.add(UItem.asHeader("Step 2 Import Progress & Result"));
            if (progressCard != null) {
                items.add(UItem.asCustom(progressCard.view));
            }
            if (!finalImportSummary.isEmpty()) {
                items.add(UItem.asShadow(finalImportSummary));
            }
        }
    }

    private static String buildErrorPreviewLine(EveAdminQuestionDialogs.BulkImportAnalysis analysis) {
        if (!analysis.invalidRows.isEmpty()) return analysis.invalidRows.get(0);
        if (!analysis.existingBankDuplicates.isEmpty()) return analysis.existingBankDuplicates.get(0);
        if (!analysis.inFileDuplicates.isEmpty()) return analysis.inFileDuplicates.get(0);
        return "Tap to copy details";
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (importing || validating) return;
        if (item.id == ID_TARGET_EXAM) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPickerFragment(
                    "Target Exam",
                    "Questions attach to selected exam or sub-exam",
                    EveAdminControlCenterActivity.KEY_LAST_QUESTIONS_EXAM_ID,
                    null,
                    (picker, picked, all) -> {
                        this.targetExam = picked;
                        this.lastAnalysis = null;
                        this.finalImportSummary = "";
                        updateList();
                        picker.finishFragment();
                    }));
        } else if (item.id == ID_PICK_FILE) {
            launchFilePicker();
        } else if (item.id == ID_EXPORT_CSV_TEMPLATE) {
            EveAdminUiChrome.shareCsvFile(
                    this, "eve_questions_template.csv",
                    EveAdminQuestionDialogs.buildCsvTemplate(),
                    "Share Question Bank CSV Template");
        } else if (item.id == ID_COPY_JSON_TEMPLATE) {
            AndroidUtilities.addToClipboard(EveAdminQuestionDialogs.buildJsonTemplate());
            BulletinFactory.of(this).createCopyBulletin("JSON template copied to clipboard").show();
        } else if (item.id == ID_STEP1_VALIDATE) {
            runStep1PreviewAndValidate();
        } else if (item.id == ID_COPY_ERROR_REPORT && lastAnalysis != null) {
            String fullReport = buildFullErrorReport(lastAnalysis, chunkFailures);
            AndroidUtilities.addToClipboard(fullReport);
            BulletinFactory.of(this).createCopyBulletin("Error & duplicate report copied").show();
        } else if (item.id == ID_STEP2_IMPORT && lastAnalysis != null) {
            confirmStep2Import(lastAnalysis);
        }
    }

    private void launchFilePicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/json", "text/csv", "text/comma-separated-values", "text/plain" });
        startActivityForResult(Intent.createChooser(intent, "Select .json or .csv File"), REQ_PICK_IMPORT_FILE);
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_IMPORT_FILE && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Activity act = getParentActivity();
            if (act == null) return;
            try (InputStream is = act.getContentResolver().openInputStream(data.getData());
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                if (is == null) return;
                byte[] buf = new byte[4096];
                int n;
                int total = 0;
                while ((n = is.read(buf)) != -1 && total < 2 * 1024 * 1024) {
                    baos.write(buf, 0, n);
                    total += n;
                }
                String content = new String(baos.toByteArray(), StandardCharsets.UTF_8);
                if (inputCard != null) {
                    inputCard.setText(content);
                }
                lastAnalysis = null;
                finalImportSummary = "";
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Loaded file (" + (total / 1024) + " KB). Run Step 1 Validate.").show();
                updateList();
            } catch (Throwable t) {
                EveErrorReporter.report("EveAdminBulkImportFragment", "file read failed", t);
                BulletinFactory.of(this).createErrorBulletin("Could not read selected file.").show();
            }
        }
    }

    private void runStep1PreviewAndValidate() {
        String raw = inputCard != null ? inputCard.getText() : "";
        if (raw.trim().isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("Paste JSON/CSV content or pick a file first.").show();
            return;
        }
        validating = true;
        lastAnalysis = null;
        finalImportSummary = "";
        chunkFailures.clear();
        updateList();

        EveAdminRepository.ResultCallback<EveAdminQuestionDialogs.BulkImportAnalysis> cb =
                new EveAdminRepository.ResultCallback<EveAdminQuestionDialogs.BulkImportAnalysis>() {
                    @Override
                    public void onSuccess(EveAdminQuestionDialogs.BulkImportAnalysis result) {
                        if (destroyed) return;
                        validating = false;
                        lastAnalysis = result;
                        BulletinFactory.of(EveAdminBulkImportFragment.this).createSimpleBulletin(
                                R.raw.info,
                                result.uniqueValidQuestions.length() + " ready \u2022 " + result.invalidRows.size() + " invalid").show();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        validating = false;
                        updateList();
                        BulletinFactory.of(EveAdminBulkImportFragment.this)
                                .createErrorBulletin(message != null ? message : "Validation failed.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            List<EveAdminModels.AdminQuestionItem> existing = repo.fetchQuestions(token, targetExam.id);
            Set<String> stems = new HashSet<>();
            for (EveAdminModels.AdminQuestionItem q : existing) {
                String s = EveAdminQuestionDialogs.normalizeQuestionStem(q.questionText);
                if (!s.isEmpty()) stems.add(s);
            }
            EveAdminQuestionDialogs.BulkImportAnalysis analysis =
                    EveAdminQuestionDialogs.analyzeBulkImportWithDuplicates(raw, targetExam.id, stems);
            repo.postSuccess(cb, analysis);
        });
    }

    private void confirmStep2Import(@NonNull EveAdminQuestionDialogs.BulkImportAnalysis analysis) {
        Activity act = getParentActivity();
        if (act == null || analysis.uniqueValidQuestions.length() == 0) return;
        int ready = analysis.uniqueValidQuestions.length();
        List<JSONArray> chunks = EveAdminQuestionDialogs.splitIntoChunks(
                analysis.uniqueValidQuestions, EveAdminQuestionDialogs.BATCH_CHUNK_LIMIT);
        String safeExamName = EveAnimatedEmojiHelper.stripMarkupToPlainText(targetExam.examName);
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Confirm Bulk Import")
                .setMessage("Import " + ready + " unique question(s) into \"" + safeExamName + "\" in "
                        + chunks.size() + " batch chunk(s)? All chunks are audit-logged.")
                .setPositiveButton("Import Now", (d, w) -> executeChunkedImport(chunks, analysis))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void executeChunkedImport(List<JSONArray> chunks, EveAdminQuestionDialogs.BulkImportAnalysis analysis) {
        importing = true;
        finalImportSummary = "";
        chunkFailures.clear();
        if (progressCard != null) {
            progressCard.setState("Starting chunked upload...", 0.05f);
        }
        updateList();

        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String summary) {
                if (destroyed) return;
                importing = false;
                finalImportSummary = summary;
                if (progressCard != null) {
                    progressCard.setState(chunkFailures.isEmpty() ? "Import complete" : "Completed with chunk errors", 1.0f);
                }
                if (chunkFailures.isEmpty()) {
                    BulletinFactory.of(EveAdminBulkImportFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, "Bulk import completed").show();
                } else {
                    BulletinFactory.of(EveAdminBulkImportFragment.this)
                            .createErrorBulletin("Partial import completed with " + chunkFailures.size() + " failed chunk(s)").show();
                }
                if (onImported != null) onImported.run();
                updateList();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                importing = false;
                updateList();
                BulletinFactory.of(EveAdminBulkImportFragment.this)
                        .createErrorBulletin(message != null ? message : "Bulk import error.").show();
            }
        };

        repo.runWithAdminToken(cb, token -> {
            int imported = 0;
            for (int i = 0; i < chunks.size(); i++) {
                final int chunkIdx = i;
                final JSONArray chunk = chunks.get(i);
                final float pct = (float) (i + 1) / Math.max(1, chunks.size());
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed && progressCard != null) {
                        progressCard.setState("Uploading chunk " + (chunkIdx + 1) + " of " + chunks.size() + " (" + chunk.length() + " Qs)...", pct);
                    }
                });
                try {
                    imported += repo.batchImportQuestions(token, chunk);
                } catch (Exception ex) {
                    String err = ex.getMessage() != null ? ex.getMessage() : "Chunk upload failed";
                    chunkFailures.add("Chunk " + (i + 1) + " (" + chunk.length() + " Qs): " + err);
                }
            }
            int dupes = analysis.inFileDuplicates.size() + analysis.existingBankDuplicates.size();
            StringBuilder summary = new StringBuilder();
            summary.append("Imported: ").append(imported).append(" questions\n");
            summary.append("Skipped duplicates: ").append(dupes).append("\n");
            summary.append("Invalid rows (not sent): ").append(analysis.invalidRows.size()).append("\n");
            summary.append("Failed chunks: ").append(chunkFailures.size());
            for (String f : chunkFailures) {
                summary.append("\n\u2022 ").append(f);
            }
            repo.postSuccess(cb, summary.toString());
        });
    }

    private static String buildFullErrorReport(EveAdminQuestionDialogs.BulkImportAnalysis a, List<String> chunkErrs) {
        StringBuilder sb = new StringBuilder();
        sb.append("EVE Bulk Import Report (").append(a.format).append(")\n");
        sb.append("Ready: ").append(a.uniqueValidQuestions.length())
                .append(", Invalid: ").append(a.invalidRows.size())
                .append(", In-file dupes: ").append(a.inFileDuplicates.size())
                .append(", Bank dupes: ").append(a.existingBankDuplicates.size()).append("\n\n");
        if (!a.invalidRows.isEmpty()) {
            sb.append("INVALID ROWS:\n");
            for (String s : a.invalidRows) sb.append("- ").append(s).append("\n");
            sb.append("\n");
        }
        if (!a.inFileDuplicates.isEmpty()) {
            sb.append("IN-FILE DUPLICATES:\n");
            for (String s : a.inFileDuplicates) sb.append("- ").append(s).append("\n");
            sb.append("\n");
        }
        if (!a.existingBankDuplicates.isEmpty()) {
            sb.append("EXISTING EXAM DUPLICATES:\n");
            for (String s : a.existingBankDuplicates) sb.append("- ").append(s).append("\n");
            sb.append("\n");
        }
        if (chunkErrs != null && !chunkErrs.isEmpty()) {
            sb.append("CHUNK FAILURES:\n");
            for (String s : chunkErrs) sb.append("- ").append(s).append("\n");
        }
        return sb.toString().trim();
    }

    private static final class InputCardHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final EditTextBoldCursor input;

        InputCardHolder(Context context, Theme.ResourcesProvider rp, String prefill) {
            this.rp = rp;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(12), dp(16), dp(12));

            input = new EditTextBoldCursor(context);
            input.setHint("Paste JSON array [...] or CSV rows (questionText,optionA,optionB,optionC,optionD,correctAnswer,...)");
            input.setText(prefill != null ? prefill : "");
            input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            input.setPadding(dp(12), dp(10), dp(12), dp(10));
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            input.setSingleLine(false);
            input.setMinLines(6);
            input.setMaxLines(12);
            input.setGravity(Gravity.TOP | Gravity.START);
            view.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        void setText(String text) { input.setText(text != null ? text : ""); }
        String getText() { return input.getText() != null ? input.getText().toString() : ""; }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
            input.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp));
            input.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.getColor(Theme.key_windowBackgroundGray, rp)));
        }
    }

    private static final class ProgressCardHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final TextView statusLabel;
        private final LineProgressView progressView;

        ProgressCardHolder(Context context, Theme.ResourcesProvider rp) {
            this.rp = rp;
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(12), dp(16), dp(12));

            statusLabel = new TextView(context);
            statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            statusLabel.setTypeface(AndroidUtilities.bold());
            view.addView(statusLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            progressView = new LineProgressView(context);
            view.addView(progressView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 5));
            updateColors();
        }

        void setState(String msg, float pct) {
            statusLabel.setText(msg);
            progressView.setProgress(pct, true);
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            statusLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            progressView.setProgressColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        }
    }
}
