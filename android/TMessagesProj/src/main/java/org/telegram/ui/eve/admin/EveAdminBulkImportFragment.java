package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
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
import org.telegram.messenger.UserConfig;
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
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Telegram-native 2-Step Bulk Question Importer (JSON / CSV).
 * - All provider metadata queries, bounded file reads (2 MiB cap), strict UTF-8 decoding,
 *   single leading BOM stripping, JSON/CSV parsing, hashing, duplicate analysis, and chunk plan
 *   persistence execute off the main thread on EveAdminRepository's bounded download executor.
 * - Bounded preview prevents rendering full 2 MiB raw text in EditText.
 * - Durable frozen chunk plan in EveStorage enables duplicate-free resume across network drops
 *   and app kills with stable batch_id + chunk_index.
 * - Preserves all 6 EVE-05 Telegram UI parity checkpoints via EveAdminUiChrome.
 */
public class EveAdminBulkImportFragment extends BaseFragment {

    private static final int REQ_PICK_IMPORT_FILE = 6412;

    private static final int ID_TARGET_EXAM = 101;
    private static final int ID_PICK_FILE = 102;
    private static final int ID_EXPORT_CSV_TEMPLATE = 103;
    private static final int ID_COPY_JSON_TEMPLATE = 104;
    private static final int ID_CLEAR_LOADED_FILE = 105;
    private static final int ID_STEP1_VALIDATE = 201;
    private static final int ID_COPY_ERROR_REPORT = 202;
    private static final int ID_STEP2_IMPORT = 301;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable private final Runnable onImported;

    private final AtomicInteger generation = new AtomicInteger(0);
    private final List<String> chunkFailures = Collections.synchronizedList(new ArrayList<>());

    private EveAdminModels.AdminExamItem targetExam;
    private String initialRawText;
    private int boundAccountSlot;
    private String boundActorUid = "";

    private UniversalRecyclerView listView;
    private InputCardHolder inputCard;
    @Nullable private ProgressCardHolder progressCard;

    private volatile boolean loadingFile = false;
    private volatile boolean validating = false;
    private volatile boolean importing = false;
    private volatile boolean destroyed = false;

    /** Full source text loaded from file (held off EditText when > MAX_PREVIEW_CHARS). */
    @Nullable private String loadedFullSource = null;
    private String loadedSourceName = "";
    private String loadedSourceFingerprint = "";
    private boolean showingBoundedFilePreview = false;
    private boolean suppressEditorWatcher = false;

    @Nullable private EveAdminQuestionDialogs.BulkImportAnalysis lastAnalysis;
    @Nullable private List<EveAdminQuestionImport.ImportChunk> lastChunks;
    @Nullable private EveAdminQuestionImport.ImportPlan activePlan;
    private boolean resumingFrozenPlan = false;
    private String finalImportSummary = "";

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
        boundAccountSlot = currentAccount;
        boundActorUid = resolveCurrentActorUid();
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

        String displayPrefill = EveAdminQuestionImport.buildBoundedPreview(
                initialRawText, EveAdminQuestionImport.MAX_PREVIEW_CHARS);
        if (initialRawText.length() > EveAdminQuestionImport.MAX_PREVIEW_CHARS) {
            loadedFullSource = initialRawText;
            showingBoundedFilePreview = true;
        }

        inputCard = new InputCardHolder(context, getResourceProvider(), displayPrefill, this::onManualEditorChange);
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
        generation.incrementAndGet();
        super.onFragmentDestroy();
    }

    private boolean isStale(int expectedGen, int expectedAccount, @NonNull String expectedActorUid) {
        if (destroyed || generation.get() != expectedGen) {
            return true;
        }
        if (currentAccount != expectedAccount || UserConfig.selectedAccount != expectedAccount) {
            return true;
        }
        String currentUid = resolveCurrentActorUid();
        return !expectedActorUid.equals(currentUid);
    }

    @NonNull
    private String resolveCurrentActorUid() {
        try {
            String uid = EveAuthManager.getInstance().getUidForAccountSync(currentAccount);
            if (!TextUtils.isEmpty(uid)) {
                return uid.trim();
            }
        } catch (Throwable ignored) {
        }
        return "acct:" + boundAccountSlot;
    }

    private void onManualEditorChange() {
        if (suppressEditorWatcher) {
            return;
        }
        boolean hadState = loadingFile || validating || lastAnalysis != null
                || lastChunks != null || activePlan != null
                || !finalImportSummary.isEmpty() || !chunkFailures.isEmpty()
                || showingBoundedFilePreview || !TextUtils.isEmpty(loadedSourceFingerprint);
        if (showingBoundedFilePreview) {
            loadedFullSource = null;
            loadedSourceName = "";
            loadedSourceFingerprint = "";
            showingBoundedFilePreview = false;
        } else {
            loadedFullSource = null;
            loadedSourceFingerprint = "";
        }
        generation.incrementAndGet();
        validating = false;
        loadingFile = false;
        lastAnalysis = null;
        lastChunks = null;
        activePlan = null;
        resumingFrozenPlan = false;
        finalImportSummary = "";
        chunkFailures.clear();
        if (hadState) {
            updateList();
        }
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
                loadingFile ? "Reading File..." : "Pick .json or .csv File",
                showingBoundedFilePreview && !TextUtils.isEmpty(loadedSourceName)
                        ? ("Loaded: " + loadedSourceName + " (preview capped at 4 KB)")
                        : "Load up to 2 MiB strict UTF-8 JSON array or CSV rows",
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
        if (showingBoundedFilePreview) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CLEAR_LOADED_FILE,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_delete,
                    "Clear Loaded File",
                    "Unlock editor to paste new JSON or CSV content",
                    null));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_STEP1_VALIDATE,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_view_file,
                validating ? "Validating & Checking Duplicates..." : "Step 1: Preview & Validate (Nothing Saved)",
                "Strict A-D answer, Hindi/PYQ bounds, duplicates & frozen resume check",
                null));
        items.add(UItem.asShadow(null));

        if (lastAnalysis != null) {
            items.add(UItem.asHeader("Step 1 Validation Summary (" + lastAnalysis.format + ")"));
            int dupeTotal = lastAnalysis.inFileDuplicates.size() + lastAnalysis.existingBankDuplicates.size();
            StringBuilder reportSummary = new StringBuilder(String.format(Locale.US,
                    "Total parsed: %d\nReady to import (unique valid): %d\nInvalid rows: %d\nDuplicates skipped: %d (%d in-file, %d already in exam)",
                    lastAnalysis.totalRows,
                    lastAnalysis.uniqueValidQuestions.length(),
                    lastAnalysis.invalidRows.size(),
                    dupeTotal,
                    lastAnalysis.inFileDuplicates.size(),
                    lastAnalysis.existingBankDuplicates.size()));
            if (activePlan != null && resumingFrozenPlan) {
                reportSummary.append(String.format(Locale.US,
                        "\nResuming frozen plan: %d/%d chunk(s) already confirmed (batch %s)",
                        activePlan.confirmedChunkCount(),
                        activePlan.chunks.size(),
                        activePlan.batchId));
            }
            if (!lastAnalysis.invalidRows.isEmpty()) {
                reportSummary.append("\n\nErrors (showing first ")
                        .append(Math.min(EveAdminQuestionImport.MAX_INLINE_ERRORS, lastAnalysis.invalidRows.size()))
                        .append(" of ").append(lastAnalysis.invalidRows.size()).append("):\n")
                        .append(EveAdminQuestionImport.formatBoundedErrors(
                                lastAnalysis.invalidRows, EveAdminQuestionImport.MAX_INLINE_ERRORS));
            }
            items.add(UItem.asShadow(reportSummary.toString()));

            if (!lastAnalysis.invalidRows.isEmpty() || dupeTotal > 0 || !chunkFailures.isEmpty()) {
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_COPY_ERROR_REPORT,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_copy,
                        "Copy Row Errors & Duplicate Report",
                        buildErrorPreviewLine(lastAnalysis),
                        (lastAnalysis.invalidRows.size() + dupeTotal) + " issues"));
            }

            if (lastChunks != null && !lastChunks.isEmpty()) {
                int remainingChunks = activePlan != null ? (activePlan.chunks.size() - activePlan.confirmedChunkCount()) : lastChunks.size();
                String actionTitle = importing
                        ? "Importing Chunks..."
                        : (resumingFrozenPlan && activePlan != null
                                ? ("Step 2: Resume " + remainingChunks + " Remaining Chunk(s)")
                                : ("Step 2: Import " + lastAnalysis.uniqueValidQuestions.length() + " Questions"));
                String actionSub = lastChunks.size() > 1
                        ? ("Byte-aware plan: " + lastChunks.size() + " chunk(s) (max 300 Qs / 1.5 MB each)")
                        : "Uploads in 1 durable idempotent batch to POST /api/questions/batch";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_STEP2_IMPORT,
                        IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                        R.drawable.msg_select,
                        actionTitle,
                        actionSub,
                        importing ? "Running" : (resumingFrozenPlan ? "Resume" : "Confirm")));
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
        if (importing || validating || loadingFile) return;
        if (item.id == ID_TARGET_EXAM) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminExamPickerFragment(
                    "Target Exam",
                    "Questions attach to selected exam or sub-exam",
                    EveAdminControlCenterActivity.KEY_LAST_QUESTIONS_EXAM_ID,
                    null,
                    (picker, picked, all) -> {
                        generation.incrementAndGet();
                        this.targetExam = picked;
                        this.lastAnalysis = null;
                        this.lastChunks = null;
                        this.activePlan = null;
                        this.resumingFrozenPlan = false;
                        this.finalImportSummary = "";
                        this.chunkFailures.clear();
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
        } else if (item.id == ID_CLEAR_LOADED_FILE) {
            generation.incrementAndGet();
            loadedFullSource = null;
            loadedSourceName = "";
            loadedSourceFingerprint = "";
            showingBoundedFilePreview = false;
            lastAnalysis = null;
            lastChunks = null;
            activePlan = null;
            resumingFrozenPlan = false;
            finalImportSummary = "";
            chunkFailures.clear();
            suppressEditorWatcher = true;
            try {
                if (inputCard != null) {
                    inputCard.setText("");
                    inputCard.setEditable(true);
                }
            } finally {
                suppressEditorWatcher = false;
            }
            updateList();
        } else if (item.id == ID_STEP1_VALIDATE) {
            runStep1PreviewAndValidate();
        } else if (item.id == ID_COPY_ERROR_REPORT && lastAnalysis != null) {
            List<String> snapshot;
            synchronized (chunkFailures) {
                snapshot = new ArrayList<>(chunkFailures);
            }
            String fullReport = buildFullErrorReport(lastAnalysis, snapshot);
            AndroidUtilities.addToClipboard(fullReport);
            BulletinFactory.of(this).createCopyBulletin("Error & duplicate report copied").show();
        } else if (item.id == ID_STEP2_IMPORT && lastAnalysis != null && lastChunks != null && !lastChunks.isEmpty()) {
            confirmStep2Import(lastAnalysis, lastChunks);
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
        if (requestCode != REQ_PICK_IMPORT_FILE || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Activity act = getParentActivity();
        if (act == null) return;

        final Uri uri = data.getData();
        final ContentResolver resolver = act.getApplicationContext().getContentResolver();
        final int expectedGen = generation.incrementAndGet();
        final int expectedAccount = currentAccount;
        final String expectedActorUid = resolveCurrentActorUid();
        boundAccountSlot = expectedAccount;
        boundActorUid = expectedActorUid;

        loadingFile = true;
        lastAnalysis = null;
        lastChunks = null;
        activePlan = null;
        resumingFrozenPlan = false;
        finalImportSummary = "";
        chunkFailures.clear();
        updateList();

        repo.runDownloadTask(
                () -> {
                    String displayName = "";
                    long declaredSize = -1L;
                    try {
                        try (Cursor cursor = resolver.query(
                                uri,
                                new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE },
                                null, null, null)) {
                            if (cursor != null && cursor.moveToFirst()) {
                                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                                    displayName = cursor.getString(nameIdx);
                                }
                                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                    declaredSize = cursor.getLong(sizeIdx);
                                }
                            }
                        } catch (Throwable ignored) {
                            // Some providers omit OpenableColumns metadata; bounded stream read below still enforces cap.
                        }

                        EveAdminQuestionImport.checkDeclaredSizeBounded(
                                declaredSize, EveAdminQuestionImport.MAX_IMPORT_BYTES);

                        byte[] rawBytes;
                        try (InputStream is = resolver.openInputStream(uri)) {
                            if (is == null) {
                                throw new IllegalStateException("Could not open selected file stream.");
                            }
                            rawBytes = EveAdminQuestionImport.readStreamBounded(
                                    is, EveAdminQuestionImport.MAX_IMPORT_BYTES);
                        }

                        String content = EveAdminQuestionImport.decodeStrictUtf8StripSingleBom(rawBytes);
                        String fingerprint = EveAdminQuestionImport.sha256Hex(rawBytes);
                        String preview = EveAdminQuestionImport.buildBoundedPreview(
                                content, EveAdminQuestionImport.MAX_PREVIEW_CHARS);
                        final String finalName = displayName != null ? displayName : "";
                        final int byteCount = rawBytes.length;
                        final boolean truncatedPreview = content.length() > EveAdminQuestionImport.MAX_PREVIEW_CHARS;

                        AndroidUtilities.runOnUIThread(() -> {
                            if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                            loadingFile = false;
                            loadedFullSource = content;
                            loadedSourceName = finalName;
                            loadedSourceFingerprint = fingerprint;
                            showingBoundedFilePreview = truncatedPreview;
                            suppressEditorWatcher = true;
                            try {
                                if (inputCard != null) {
                                    inputCard.setText(preview);
                                    inputCard.setEditable(!truncatedPreview);
                                }
                            } finally {
                                suppressEditorWatcher = false;
                            }
                            BulletinFactory.of(EveAdminBulkImportFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check,
                                            "Loaded " + Math.max(1, byteCount / 1024) + " KB. Run Step 1 Validate.")
                                    .show();
                            updateList();
                        });
                    } catch (EveAdminQuestionImport.ImportSizeLimitException sizeErr) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                            loadingFile = false;
                            updateList();
                            BulletinFactory.of(EveAdminBulkImportFragment.this)
                                    .createErrorBulletin(sizeErr.getMessage() != null ? sizeErr.getMessage() : "File exceeds 2 MiB limit.")
                                    .show();
                        });
                    } catch (CharacterCodingException encErr) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                            loadingFile = false;
                            updateList();
                            BulletinFactory.of(EveAdminBulkImportFragment.this)
                                    .createErrorBulletin("File is not valid UTF-8 text.")
                                    .show();
                        });
                    } catch (Throwable t) {
                        EveErrorReporter.report("EveAdminBulkImportFragment", "file read failed", t);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                            loadingFile = false;
                            updateList();
                            BulletinFactory.of(EveAdminBulkImportFragment.this)
                                    .createErrorBulletin("Could not read selected file.")
                                    .show();
                        });
                    }
                },
                () -> {
                    if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                    loadingFile = false;
                    updateList();
                    BulletinFactory.of(EveAdminBulkImportFragment.this)
                            .createErrorBulletin("Importer is busy. Please wait and retry.")
                            .show();
                });
    }

    private void runStep1PreviewAndValidate() {
        final String raw = loadedFullSource != null ? loadedFullSource : (inputCard != null ? inputCard.getText() : "");
        if (raw.trim().isEmpty()) {
            BulletinFactory.of(this).createErrorBulletin("Paste JSON/CSV content or pick a file first.").show();
            return;
        }
        final int expectedGen = generation.incrementAndGet();
        final int expectedAccount = currentAccount;
        final String expectedActorUid = resolveCurrentActorUid();
        final String examId = targetExam.id;
        final String knownFingerprint = loadedSourceFingerprint;
        boundAccountSlot = expectedAccount;
        boundActorUid = expectedActorUid;

        validating = true;
        lastAnalysis = null;
        lastChunks = null;
        activePlan = null;
        resumingFrozenPlan = false;
        finalImportSummary = "";
        chunkFailures.clear();
        updateList();

        repo.runDownloadTask(
                () -> {
                    try {
                        EveAdminQuestionImport.checkPasteSizeBounded(raw, EveAdminQuestionImport.MAX_IMPORT_BYTES);
                    } catch (EveAdminQuestionImport.ImportSizeLimitException sizeErr) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                            validating = false;
                            updateList();
                            BulletinFactory.of(EveAdminBulkImportFragment.this)
                                    .createErrorBulletin(sizeErr.getMessage())
                                    .show();
                        });
                        return;
                    }

                    final String sourceFingerprint = !knownFingerprint.isEmpty()
                            ? knownFingerprint
                            : EveAdminQuestionImport.sha256Hex(raw.getBytes(StandardCharsets.UTF_8));
                    final EveStorage storage = EveStorage.getInstance(expectedAccount);

                    // Check if a matching incomplete frozen plan already exists before touching network bank dedup.
                    EveAdminQuestionImport.ImportPlan existingPlan =
                            EveAdminQuestionImport.loadPlan(storage, expectedActorUid, examId, sourceFingerprint);
                    if (existingPlan != null && !existingPlan.allConfirmed()) {
                        try {
                            Set<Integer> frozenSkipped = new HashSet<>(existingPlan.skippedBankSourceRows);
                            EveAdminQuestionDialogs.BulkImportAnalysis resumedAnalysis =
                                    EveAdminQuestionImport.analyzeForFrozenPlan(raw, examId, frozenSkipped);
                            List<EveAdminQuestionImport.ImportChunk> resumedChunks =
                                    EveAdminQuestionImport.splitIntoByteAwareChunks(
                                            examId,
                                            resumedAnalysis.uniqueValidQuestions,
                                            resumedAnalysis.uniqueSourceRows,
                                            EveAdminQuestionImport.MAX_CHUNK_QUESTIONS,
                                            EveAdminQuestionImport.MAX_CHUNK_UTF8_BYTES);
                            if (EveAdminQuestionImport.doesPlanMatchChunks(existingPlan, resumedChunks)) {
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                                    validating = false;
                                    lastAnalysis = resumedAnalysis;
                                    lastChunks = resumedChunks;
                                    activePlan = existingPlan;
                                    resumingFrozenPlan = true;
                                    loadedSourceFingerprint = sourceFingerprint;
                                    BulletinFactory.of(EveAdminBulkImportFragment.this).createSimpleBulletin(
                                            R.raw.info,
                                            "Found saved import plan (" + existingPlan.confirmedChunkCount()
                                                    + "/" + existingPlan.chunks.size() + " chunks done)").show();
                                    updateList();
                                });
                                return;
                            }
                        } catch (Throwable ignored) {
                            // Fall through to normal validation if plan cannot be matched cleanly.
                        }
                    }

                    // Normal Step 1: fetch existing bank stems off main thread using admin token.
                    EveAdminRepository.ResultCallback<EveAdminQuestionDialogs.BulkImportAnalysis> cb =
                            new EveAdminRepository.ResultCallback<EveAdminQuestionDialogs.BulkImportAnalysis>() {
                                @Override
                                public void onSuccess(EveAdminQuestionDialogs.BulkImportAnalysis result) {
                                    if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                                    validating = false;
                                    lastAnalysis = result;
                                    loadedSourceFingerprint = sourceFingerprint;
                                    BulletinFactory.of(EveAdminBulkImportFragment.this).createSimpleBulletin(
                                            R.raw.info,
                                            result.uniqueValidQuestions.length() + " ready \u2022 " + result.invalidRows.size() + " invalid").show();
                                    updateList();
                                }

                                @Override
                                public void onError(String message, int httpStatus) {
                                    if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                                    validating = false;
                                    updateList();
                                    BulletinFactory.of(EveAdminBulkImportFragment.this)
                                            .createErrorBulletin(message != null ? message : "Validation failed.").show();
                                }
                            };

                    repo.runWithAdminToken(cb, token -> {
                        if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                        List<EveAdminModels.AdminQuestionItem> existing = repo.fetchQuestions(token, examId);
                        Set<String> stems = new HashSet<>();
                        for (EveAdminModels.AdminQuestionItem q : existing) {
                            String s = EveAdminQuestionDialogs.normalizeQuestionStem(q.questionText);
                            if (!s.isEmpty()) stems.add(s);
                        }
                        EveAdminQuestionDialogs.BulkImportAnalysis analysis =
                                EveAdminQuestionImport.analyzeWithDuplicates(raw, examId, stems);
                        List<EveAdminQuestionImport.ImportChunk> chunks;
                        try {
                            chunks = EveAdminQuestionImport.splitIntoByteAwareChunks(
                                    examId,
                                    analysis.uniqueValidQuestions,
                                    analysis.uniqueSourceRows,
                                    EveAdminQuestionImport.MAX_CHUNK_QUESTIONS,
                                    EveAdminQuestionImport.MAX_CHUNK_UTF8_BYTES);
                        } catch (IllegalArgumentException chunkErr) {
                            repo.postError(cb, chunkErr.getMessage(), 413);
                            return;
                        }
                        EveAdminQuestionImport.ImportPlan plan = null;
                        boolean isResume = false;
                        if (!chunks.isEmpty()) {
                            plan = EveAdminQuestionImport.resolveOrCreatePlan(
                                    storage,
                                    expectedAccount,
                                    expectedActorUid,
                                    examId,
                                    sourceFingerprint,
                                    analysis.totalRows,
                                    analysis.invalidRows.size(),
                                    analysis.inFileDuplicates.size(),
                                    analysis.existingBankDuplicates.size(),
                                    analysis.skippedBankSourceRows,
                                    chunks);
                            isResume = plan.confirmedChunkCount() > 0;
                        }
                        final List<EveAdminQuestionImport.ImportChunk> finalChunks = chunks;
                        final EveAdminQuestionImport.ImportPlan finalPlan = plan;
                        final boolean finalIsResume = isResume;
                        AndroidUtilities.runOnUIThread(() -> {
                            if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                            validating = false;
                            lastAnalysis = analysis;
                            lastChunks = finalChunks;
                            activePlan = finalPlan;
                            resumingFrozenPlan = finalIsResume;
                            loadedSourceFingerprint = sourceFingerprint;
                            BulletinFactory.of(EveAdminBulkImportFragment.this).createSimpleBulletin(
                                    R.raw.info,
                                    analysis.uniqueValidQuestions.length() + " ready \u2022 " + analysis.invalidRows.size() + " invalid").show();
                            updateList();
                        });
                    });
                },
                () -> {
                    if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                    validating = false;
                    updateList();
                    BulletinFactory.of(EveAdminBulkImportFragment.this)
                            .createErrorBulletin("Validator is busy. Please wait and retry.")
                            .show();
                });
    }

    private void confirmStep2Import(
            @NonNull EveAdminQuestionDialogs.BulkImportAnalysis analysis,
            @NonNull List<EveAdminQuestionImport.ImportChunk> chunks) {
        Activity act = getParentActivity();
        if (act == null || chunks.isEmpty()) return;
        int ready = analysis.uniqueValidQuestions.length();
        String safeExamName = EveAnimatedEmojiHelper.stripMarkupToPlainText(targetExam.examName);
        String msg = resumingFrozenPlan && activePlan != null
                ? ("Resume import for \"" + safeExamName + "\"? "
                        + activePlan.confirmedChunkCount() + "/" + activePlan.chunks.size()
                        + " chunk(s) already confirmed; remaining chunks reuse the same batch ID.")
                : ("Import " + ready + " unique question(s) into \"" + safeExamName + "\" in "
                        + chunks.size() + " byte-aware batch chunk(s)? All chunks are audit-logged.");
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(resumingFrozenPlan ? "Resume Bulk Import" : "Confirm Bulk Import")
                .setMessage(msg)
                .setPositiveButton(resumingFrozenPlan ? "Resume Now" : "Import Now",
                        (d, w) -> executeChunkedImport(chunks, analysis))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void executeChunkedImport(
            @NonNull List<EveAdminQuestionImport.ImportChunk> chunks,
            @NonNull EveAdminQuestionDialogs.BulkImportAnalysis analysis) {
        final int expectedGen = generation.incrementAndGet();
        final int expectedAccount = currentAccount;
        final String expectedActorUid = resolveCurrentActorUid();
        final String examId = targetExam.id;
        final EveStorage storage = EveStorage.getInstance(expectedAccount);

        EveAdminQuestionImport.ImportPlan planToUse = activePlan;
        if (planToUse == null || !EveAdminQuestionImport.doesPlanMatchChunks(planToUse, chunks)) {
            String fp;
            if (!loadedSourceFingerprint.isEmpty()) {
                fp = loadedSourceFingerprint;
            } else {
                StringBuilder fpBuilder = new StringBuilder(examId);
                for (EveAdminQuestionImport.ImportChunk c : chunks) {
                    fpBuilder.append('\0').append(c.payloadSha256);
                }
                fp = EveAdminQuestionImport.sha256Hex(fpBuilder.toString());
            }
            planToUse = EveAdminQuestionImport.resolveOrCreatePlan(
                    storage, expectedAccount, expectedActorUid, examId, fp,
                    analysis.totalRows, analysis.invalidRows.size(),
                    analysis.inFileDuplicates.size(), analysis.existingBankDuplicates.size(),
                    analysis.skippedBankSourceRows, chunks);
        }
        final EveAdminQuestionImport.ImportPlan plan = planToUse;
        activePlan = plan;

        importing = true;
        finalImportSummary = "";
        chunkFailures.clear();
        if (progressCard != null) {
            progressCard.setState("Starting durable chunked upload...", 0.05f);
        }
        updateList();

        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String summary) {
                if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                importing = false;
                finalImportSummary = summary;
                boolean allDone = plan.allConfirmed();
                if (progressCard != null) {
                    progressCard.setState(allDone ? "Import complete" : "Completed with pending/failed chunks", 1.0f);
                }
                if (allDone) {
                    resumingFrozenPlan = false;
                    BulletinFactory.of(EveAdminBulkImportFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, "Bulk import completed").show();
                    if (onImported != null) onImported.run();
                } else {
                    resumingFrozenPlan = true;
                    BulletinFactory.of(EveAdminBulkImportFragment.this)
                            .createErrorBulletin("Partial import: some chunks failed or are unconfirmed. Re-run Step 2 to safely resume.")
                            .show();
                }
                updateList();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (isStale(expectedGen, expectedAccount, expectedActorUid)) return;
                importing = false;
                updateList();
                BulletinFactory.of(EveAdminBulkImportFragment.this)
                        .createErrorBulletin(message != null ? message : "Bulk import error.").show();
            }
        };

        repo.runWithAdminToken(cb, token -> {
            int newlySucceeded = 0;
            int replayedTotal = 0;
            int failedCount = 0;
            int unknownCount = 0;

            for (int i = 0; i < chunks.size(); i++) {
                if (isStale(expectedGen, expectedAccount, expectedActorUid)) {
                    return;
                }
                final EveAdminQuestionImport.ImportChunk chunk = chunks.get(i);
                final EveAdminQuestionImport.ChunkPlanEntry entry = plan.chunks.get(i);
                final int displayIdx = i + 1;
                final float pct = (float) displayIdx / Math.max(1, chunks.size());

                if (entry.isDone()) {
                    if (EveAdminQuestionImport.CHUNK_REPLAYED.equals(entry.state)) {
                        replayedTotal += entry.committedCount;
                    }
                    continue;
                }

                AndroidUtilities.runOnUIThread(() -> {
                    if (!isStale(expectedGen, expectedAccount, expectedActorUid) && progressCard != null) {
                        progressCard.setState(
                                "Uploading chunk " + displayIdx + " of " + chunks.size()
                                        + " (" + chunk.questions.length() + " Qs)...",
                                pct);
                    }
                });

                try {
                    EveAdminExamsRepository.BatchImportResult res =
                            repo.batchImportQuestionsChunk(
                                    token, examId, plan.batchId, chunk.chunkIndex, chunk.questions);
                    entry.committedCount = res.count;
                    entry.lastError = "";
                    if (res.replayed) {
                        entry.state = EveAdminQuestionImport.CHUNK_REPLAYED;
                        replayedTotal += res.count;
                    } else {
                        entry.state = EveAdminQuestionImport.CHUNK_CONFIRMED;
                        newlySucceeded += res.count;
                    }
                    EveAdminQuestionImport.savePlan(storage, plan);
                } catch (EveBackendClient.BackendException ex) {
                    String err = ex.getMessage() != null ? ex.getMessage() : "Chunk upload failed";
                    entry.lastError = err;
                    if (isOutcomeUnknown(ex)) {
                        entry.state = EveAdminQuestionImport.CHUNK_UNKNOWN;
                        unknownCount++;
                        chunkFailures.add("Chunk " + displayIdx + " (" + chunk.questions.length() + " Qs) [outcome unknown — safe to retry]: " + err);
                    } else {
                        entry.state = EveAdminQuestionImport.CHUNK_FAILED;
                        failedCount++;
                        chunkFailures.add("Chunk " + displayIdx + " (" + chunk.questions.length() + " Qs): " + err);
                    }
                    EveAdminQuestionImport.savePlan(storage, plan);
                } catch (Exception ex) {
                    String err = ex.getMessage() != null ? ex.getMessage() : "Chunk upload failed";
                    entry.state = EveAdminQuestionImport.CHUNK_UNKNOWN;
                    entry.lastError = err;
                    unknownCount++;
                    chunkFailures.add("Chunk " + displayIdx + " (" + chunk.questions.length() + " Qs) [outcome unknown]: " + err);
                    EveAdminQuestionImport.savePlan(storage, plan);
                }
            }

            if (plan.allConfirmed()) {
                EveAdminQuestionImport.deletePlan(storage, plan.actorUid, plan.examId, plan.sourceFingerprint);
            }

            int dupes = analysis.inFileDuplicates.size() + analysis.existingBankDuplicates.size();
            StringBuilder summary = new StringBuilder();
            summary.append("Batch ID: ").append(plan.batchId).append('\n');
            summary.append("Succeeded (new): ").append(newlySucceeded).append(" questions\n");
            summary.append("Replayed (already committed): ").append(replayedTotal).append(" questions\n");
            summary.append("Total confirmed in plan: ")
                    .append(plan.confirmedQuestionCount() + plan.replayedQuestionCount())
                    .append(" (").append(plan.confirmedChunkCount()).append('/').append(plan.chunks.size()).append(" chunks)\n");
            summary.append("Skipped duplicates: ").append(dupes).append('\n');
            summary.append("Invalid rows (not sent): ").append(analysis.invalidRows.size()).append('\n');
            summary.append("Failed chunks: ").append(failedCount).append('\n');
            summary.append("Outcome-unknown chunks: ").append(unknownCount);
            List<String> failuresSnapshot;
            synchronized (chunkFailures) {
                failuresSnapshot = new ArrayList<>(chunkFailures);
            }
            for (String f : failuresSnapshot) {
                summary.append("\n\u2022 ").append(f);
            }
            repo.postSuccess(cb, summary.toString());
        });
    }

    private static boolean isOutcomeUnknown(EveBackendClient.BackendException ex) {
        if (ex.kind == EveBackendClient.ErrorKind.NETWORK_TIMEOUT
                || ex.kind == EveBackendClient.ErrorKind.NETWORK_OFFLINE
                || ex.kind == EveBackendClient.ErrorKind.INVALID_RESPONSE
                || ex.kind == EveBackendClient.ErrorKind.D1_OR_SERVER_ERROR) {
            return true;
        }
        return ex.httpStatus >= 500 || ex.httpStatus == 0;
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

        InputCardHolder(Context context, Theme.ResourcesProvider rp, String prefill, Runnable onManualEdit) {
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
            input.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {}

                @Override
                public void afterTextChanged(Editable s) {
                    if (onManualEdit != null) onManualEdit.run();
                }
            });
            view.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        void setText(String text) { input.setText(text != null ? text : ""); }
        void setEditable(boolean editable) {
            input.setFocusable(editable);
            input.setFocusableInTouchMode(editable);
            input.setCursorVisible(editable);
        }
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
