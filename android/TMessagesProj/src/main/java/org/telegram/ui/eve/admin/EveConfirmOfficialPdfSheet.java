/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;


import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.eve.exams.EvePdfHelper;

/**
 * Telegram-native BottomSheet confirming a manually picked syllabus PDF before a single
 * binary {@code multipart/form-data} upload (up to 15 MB) to {@code POST /api/admin/ai/syllabus-stage}.
 * Displays honest capture provenance (never spoofing Verified Official on client uploads),
 * reads top-level {@code syllabusOutline} / {@code syllabusOutlineStatus} / {@code syllabusOutlinePages}
 * from the stage response, and preserves full Notification/Vigyapti PDFs untouched.
 */
public class EveConfirmOfficialPdfSheet extends BottomSheet {

    public interface ConfirmListener {
        void onConfirmed(
                @NonNull EveAdminModels.StagedSyllabusResult staged,
                @NonNull byte[] pdfBytes,
                @NonNull String fileName,
                @NonNull String sourceUrl,
                @NonNull String captureMethod,
                @NonNull String boardName,
                @NonNull String examName,
                int officialYear,
                @NonNull String syllabusPageRange,
                @NonNull String extractedOutline);
    }

    private final EveAdminRepository repo;
    private final Theme.ResourcesProvider rp;
    private final byte[] pdfBytes;
    private final String fileName;
    private final String initialSourceUrl;
    private final String captureMethod;
    private final String examId;
    private final ConfirmListener listener;

    private EditTextBoldCursor boardInput;
    private EditTextBoldCursor examInput;
    private EditTextBoldCursor yearInput;
    private EditTextBoldCursor pageRangeInput;
    private LinearLayout pageRangeCard;
    private TextView pageRangeHintView;
    private TextView badgeTv;
    private LinearLayout gateInfoContainer;
    private TextView gateDocTypeView;
    private TextView gateHeadingView;
    private TextView mirrorProvenanceView;
    private LinearLayout outlineContainer;
    private TextView outlineTextView;
    private TextView errorView;
    private TextView confirmButton;
    private RadialProgressView confirmSpinner;

    private final EveAdminExamEditorHelper.CallbackSnapshot callbackSnapshot;
    @Nullable private EveAdminModels.SyllabusIdentityRequest canonicalIdentity;
    @Nullable private EveAdminModels.SyllabusIdentityRequest lastBoundIdentity;
    private String lastBoundExamName = "";
    private boolean examNameLocked = false;
    private boolean uploading = false;
    private volatile boolean sheetDismissed = false;

    public void setCanonicalIdentity(@Nullable EveAdminModels.SyllabusIdentityRequest identity) {
        this.canonicalIdentity = identity;
    }

    public void setExamNameLocked(boolean locked) {
        this.examNameLocked = locked;
        if (examInput != null) {
            examInput.setEnabled(!locked);
            examInput.setFocusable(!locked);
            examInput.setFocusableInTouchMode(!locked);
        }
    }

    @Nullable
    public EveAdminModels.SyllabusIdentityRequest getLastBoundIdentity() {
        return lastBoundIdentity;
    }

    @NonNull
    public String getLastBoundExamName() {
        return lastBoundExamName;
    }

    private EveAdminExamEditorHelper.CallbackSnapshot captureSnapshot() {
        int slot = org.telegram.messenger.UserConfig.selectedAccount;
        org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        org.telegram.ui.eve.auth.EveUserProfile profile = auth.getCachedProfile();
        String uid = profile != null && profile.uid != null ? profile.uid : "";
        return new EveAdminExamEditorHelper.CallbackSnapshot(uid, slot, auth.getAccountGeneration(slot), 0, 0);
    }

    private boolean isCallbackStale() {
        int slot = org.telegram.messenger.UserConfig.selectedAccount;
        org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        org.telegram.ui.eve.auth.EveUserProfile profile = auth.getCachedProfile();
        String uid = profile != null && profile.uid != null ? profile.uid : "";
        boolean adminOk = profile != null && profile.isAdmin;
        return !callbackSnapshot.matches(
                sheetDismissed,
                adminOk,
                uid,
                slot,
                auth.getAccountGeneration(slot),
                0,
                0);
    }

    public EveConfirmOfficialPdfSheet(
            @NonNull BaseFragment parentFragment,
            @NonNull EveAdminRepository repo,
            @NonNull byte[] pdfBytes,
            @NonNull String fileName,
            @Nullable String initialSourceUrl,
            @NonNull String captureMethod,
            @Nullable String initialBoardName,
            @Nullable String initialExamName,
            int initialOfficialYear,
            @Nullable String examId,
            @NonNull ConfirmListener listener) {
        super(parentFragment.getContext(), false, parentFragment.getResourceProvider());
        this.repo = repo;
        this.rp = parentFragment.getResourceProvider();
        this.pdfBytes = pdfBytes;
        this.fileName = fileName.trim().isEmpty() ? "official-syllabus.pdf" : fileName.trim();
        this.initialSourceUrl = initialSourceUrl != null ? initialSourceUrl.trim() : "";
        this.captureMethod = "admin_upload";
        this.examId = examId != null ? examId.trim() : "";
        this.listener = listener;
        this.callbackSnapshot = captureSnapshot();

        Context context = getContext();
        int bg = Theme.getColor(Theme.key_dialogBackground, rp);
        int black = Theme.getColor(Theme.key_dialogTextBlack, rp);
        int gray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);

        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), Theme.multAlpha(gray, 0.35f)));
        root.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 8, 0, 4));

        TextView titleTv = new TextView(context);
        titleTv.setText("Attach Syllabus PDF");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(black);
        titleTv.setPadding(dp(18), dp(6), dp(18), dp(2));
        root.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView fileMetaTv = new TextView(context);
        fileMetaTv.setText(this.fileName + " \u2022 " + EvePdfHelper.formatPdfFileSize(pdfBytes.length));
        fileMetaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        fileMetaTv.setTextColor(gray);
        fileMetaTv.setSingleLine(true);
        fileMetaTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        fileMetaTv.setPadding(dp(18), 0, dp(18), dp(8));
        root.addView(fileMetaTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Honest capture label — never spoofs Verified Official on client-uploaded bytes.
        badgeTv = new TextView(context);
        badgeTv.setText(EveAdminExamEditorHelper.formatVerificationBadgeLabel("admin_uploaded", this.captureMethod));
        badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        badgeTv.setTypeface(AndroidUtilities.bold());
        badgeTv.setTextColor(blue);
        badgeTv.setPadding(dp(10), dp(5), dp(10), dp(5));
        badgeTv.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(blue, 0.12f)));
        LinearLayout badgeWrap = new LinearLayout(context);
        badgeWrap.setPadding(dp(18), 0, dp(18), dp(8));
        badgeWrap.addView(badgeTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        root.addView(badgeWrap, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        View topDivider = new View(context);
        topDivider.setBackgroundColor(divider);
        root.addView(topDivider, new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, Math.max(1, dp(0.6f))));

        ScrollView scroll = new ScrollView(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int maxH = computeMaxScrollHeightPx(AndroidUtilities.displaySize.y, AndroidUtilities.density);
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                if (maxH > 0 && (mode == MeasureSpec.UNSPECIFIED || size > maxH)) {
                    heightMeasureSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        LinearLayout form = new LinearLayout(context);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(12), dp(18), dp(12));
        scroll.addView(form);

        TextView uploadHintTv = new TextView(context);
        uploadHintTv.setText("Single upload (max 15 MB) \u2014 readable syllabus outline is extracted automatically after upload without overwriting manual notes.");
        uploadHintTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        uploadHintTv.setTextColor(gray);
        uploadHintTv.setPadding(dp(10), dp(8), dp(10), dp(8));
        uploadHintTv.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.08f)));
        form.addView(uploadHintTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        boardInput = addLabeledField(
                form,
                "Conducting Board (Optional)",
                initialBoardName != null ? initialBoardName.trim() : "",
                "e.g. Rajasthan Police",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                false);
        examInput = addLabeledField(
                form,
                "Exam Name",
                initialExamName != null ? initialExamName.trim() : "",
                "e.g. Constable Recruitment 2025",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                false);
        if (examNameLocked) {
            examInput.setEnabled(false);
            examInput.setFocusable(false);
            examInput.setFocusableInTouchMode(false);
        }
        yearInput = addLabeledField(
                form,
                "Year (Optional)",
                initialOfficialYear >= 1990 ? String.valueOf(initialOfficialYear) : "",
                "e.g. 2025",
                InputType.TYPE_CLASS_NUMBER,
                false);

        pageRangeCard = new LinearLayout(context);
        pageRangeCard.setOrientation(LinearLayout.VERTICAL);
        pageRangeCard.setPadding(dp(10), dp(8), dp(10), dp(10));
        pageRangeCard.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(gray, 0.08f)));
        TextView prLabel = new TextView(context);
        prLabel.setText("Syllabus Page Range (keeps full PDF untouched)");
        prLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        prLabel.setTypeface(AndroidUtilities.bold());
        prLabel.setTextColor(black);
        pageRangeCard.addView(prLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
        pageRangeInput = buildInput(context, "", "e.g. Pages 11-15", InputType.TYPE_CLASS_TEXT);
        pageRangeCard.addView(pageRangeInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        pageRangeHintView = new TextView(context);
        pageRangeHintView.setText("Optional for standalone syllabus PDFs; recommended for multi-page Notification PDFs.");
        pageRangeHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        pageRangeHintView.setTextColor(gray);
        pageRangeHintView.setPadding(0, dp(4), 0, 0);
        pageRangeCard.addView(pageRangeHintView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        form.addView(pageRangeCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        gateInfoContainer = new LinearLayout(context);
        gateInfoContainer.setOrientation(LinearLayout.VERTICAL);
        gateInfoContainer.setPadding(dp(10), dp(8), dp(10), dp(8));
        gateInfoContainer.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(blue, 0.08f)));
        gateInfoContainer.setVisibility(View.GONE);
        gateDocTypeView = new TextView(context);
        gateDocTypeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        gateDocTypeView.setTypeface(AndroidUtilities.bold());
        gateDocTypeView.setTextColor(blue);
        gateInfoContainer.addView(gateDocTypeView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));
        gateHeadingView = new TextView(context);
        gateHeadingView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        gateHeadingView.setTextColor(black);
        gateHeadingView.setMaxLines(3);
        gateHeadingView.setEllipsize(TextUtils.TruncateAt.END);
        gateHeadingView.setVisibility(View.GONE);
        gateInfoContainer.addView(gateHeadingView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));
        mirrorProvenanceView = new TextView(context);
        mirrorProvenanceView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        mirrorProvenanceView.setTextColor(gray);
        mirrorProvenanceView.setVisibility(View.GONE);
        gateInfoContainer.addView(mirrorProvenanceView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        form.addView(gateInfoContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        outlineContainer = new LinearLayout(context);
        outlineContainer.setOrientation(LinearLayout.VERTICAL);
        outlineContainer.setPadding(dp(10), dp(8), dp(10), dp(8));
        outlineContainer.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(gray, 0.08f)));
        outlineContainer.setVisibility(View.GONE);
        TextView outlineLabel = new TextView(context);
        outlineLabel.setText("Extracted Syllabus Outline (from this PDF)");
        outlineLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        outlineLabel.setTypeface(AndroidUtilities.bold());
        outlineLabel.setTextColor(black);
        outlineContainer.addView(outlineLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
        outlineTextView = new TextView(context);
        outlineTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        outlineTextView.setTextColor(black);
        outlineTextView.setMaxLines(6);
        outlineTextView.setEllipsize(TextUtils.TruncateAt.END);
        outlineContainer.addView(outlineTextView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        form.addView(outlineContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        errorView = new TextView(context);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        errorView.setTextColor(red);
        errorView.setVisibility(View.GONE);
        form.addView(errorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        int maxScroll = computeMaxScrollHeightPx(AndroidUtilities.displaySize.y, AndroidUtilities.density);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LayoutHelper.MATCH_PARENT, maxScroll);
        scrollLp.weight = 1f;
        root.addView(scroll, scrollLp);

        View bottomDivider = new View(context);
        bottomDivider.setBackgroundColor(divider);
        root.addView(bottomDivider, new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, Math.max(1, dp(0.6f))));

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(dp(18), dp(10), dp(18), dp(14));

        TextView cancelBtn = new TextView(context);
        cancelBtn.setText("Cancel");
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        cancelBtn.setTypeface(AndroidUtilities.bold());
        cancelBtn.setTextColor(gray);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(dp(14), dp(10), dp(14), dp(10));
        cancelBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(10), 0, Theme.multAlpha(gray, 0.12f)));
        cancelBtn.setOnClickListener(v -> {
            if (!uploading) {
                dismiss();
            }
        });
        actions.addView(cancelBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 10, 0));

        FrameLayout confirmWrap = new FrameLayout(context);
        confirmButton = new TextView(context);
        confirmButton.setText("Confirm & Upload");
        confirmButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        confirmButton.setTypeface(AndroidUtilities.bold());
        confirmButton.setTextColor(btnText);
        confirmButton.setGravity(Gravity.CENTER);
        confirmButton.setPadding(dp(16), dp(11), dp(16), dp(11));
        confirmButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(10), accent, Theme.multAlpha(accent, 0.80f)));
        confirmButton.setOnClickListener(v -> performMultipartUpload());
        confirmWrap.addView(confirmButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        confirmSpinner = new RadialProgressView(context);
        confirmSpinner.setSize(dp(18));
        confirmSpinner.setProgressColor(btnText);
        confirmSpinner.setVisibility(View.GONE);
        confirmWrap.addView(confirmSpinner, LayoutHelper.createFrame(20, 20, Gravity.CENTER));
        actions.addView(confirmWrap, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        root.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        setCustomView(root);
    }

    private EditTextBoldCursor addLabeledField(
            @NonNull LinearLayout container,
            @NonNull String label,
            @NonNull String initialValue,
            @NonNull String hint,
            int inputType,
            boolean singleLineDisabled) {
        Context context = getContext();
        int gray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        TextView labelTv = new TextView(context);
        labelTv.setText(label);
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        labelTv.setTypeface(AndroidUtilities.bold());
        labelTv.setTextColor(gray);
        container.addView(labelTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
        EditTextBoldCursor et = buildInput(context, initialValue, hint, inputType);
        if (singleLineDisabled) {
            et.setSingleLine(false);
        }
        container.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        return et;
    }

    private EditTextBoldCursor buildInput(
            @NonNull Context context,
            @NonNull String initialValue,
            @NonNull String hint,
            int inputType) {
        int black = Theme.getColor(Theme.key_dialogTextBlack, rp);
        int gray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);
        EditTextBoldCursor et = new EditTextBoldCursor(context);
        et.setText(initialValue);
        et.setHint(hint);
        et.setHintTextColor(gray);
        et.setTextColor(black);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setCursorColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        et.setCursorSize(dp(18));
        et.setCursorWidth(1.5f);
        et.setPadding(dp(10), dp(8), dp(10), dp(8));
        et.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(divider, 0.25f)));
        return et;
    }

    private void performMultipartUpload() {
        if (uploading || sheetDismissed) return;
        String validationErr = EvePdfHelper.validateOfficialPdfBytes(pdfBytes);
        if (!validationErr.isEmpty()) {
            showError(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(validationErr));
            return;
        }
        final String sourceUrl = initialSourceUrl;
        final String boardName = readText(boardInput);
        final String examName = readText(examInput);
        final int officialYear = parseYear(readText(yearInput));
        final String pageRange = readText(pageRangeInput);
        final EveAdminModels.SyllabusIdentityRequest baseId = canonicalIdentity;
        final int boundYear = officialYear >= 1990 && officialYear <= 2100 ? officialYear : 0;
        final EveAdminModels.SyllabusIdentityRequest requestIdentity = new EveAdminModels.SyllabusIdentityRequest(
                boardName,
                baseId != null ? baseId.department : "",
                baseId != null ? baseId.post : "",
                baseId != null ? baseId.level : "",
                baseId != null ? baseId.stage : "",
                baseId != null ? baseId.paper : "",
                baseId != null ? baseId.paperRole : "",
                baseId != null ? baseId.subject : "",
                baseId != null ? baseId.sectionLabel : "",
                boundYear,
                pageRange,
                false,
                !examId.isEmpty() ? examId : (baseId != null ? baseId.examId : ""));
        this.lastBoundIdentity = requestIdentity;
        this.lastBoundExamName = examName;

        uploading = true;
        errorView.setVisibility(View.GONE);
        confirmButton.setText("");
        confirmButton.setEnabled(false);
        confirmSpinner.setVisibility(View.VISIBLE);

        EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.StagedSyllabusResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.StagedSyllabusResult result) {
                        if (isCallbackStale()) return;
                        uploading = false;
                        confirmSpinner.setVisibility(View.GONE);
                        confirmButton.setText("Confirm & Upload");
                        confirmButton.setEnabled(true);
                        if (result != null) {
                            renderGateInfo(result);
                        }
                        if (result != null && result.staged && !result.syllabusUrl.isEmpty()) {
                            String topOutline = "extracted".equalsIgnoreCase(result.getSyllabusOutlineStatus())
                                    ? result.getSyllabusOutline()
                                    : "";
                            if (!topOutline.isEmpty() && outlineTextView != null && outlineContainer != null) {
                                outlineTextView.setText(topOutline);
                                outlineContainer.setVisibility(View.VISIBLE);
                            }
                            dismiss();
                            listener.onConfirmed(
                                    result,
                                    pdfBytes,
                                    fileName,
                                    sourceUrl,
                                    captureMethod,
                                    boardName,
                                    examName,
                                    officialYear,
                                    pageRange,
                                    topOutline);
                            return;
                        }
                        String failCode = result != null ? result.failureReason : "";
                        String detail = result != null
                                ? (!result.gateRejectReason.isEmpty() ? result.gateRejectReason : result.reason)
                                : "";
                        String msg = !failCode.isEmpty()
                                ? EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(failCode, detail)
                                : (!detail.isEmpty()
                                        ? detail
                                        : "Failed to upload PDF to Media Vault.");
                        if (result != null && result.isPendingReview()) {
                            showError("PDF content still needs review. No attachment was saved.");
                            return;
                        }
                        showError(msg);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (isCallbackStale()) return;
                        uploading = false;
                        confirmSpinner.setVisibility(View.GONE);
                        confirmButton.setText("Confirm & Upload");
                        confirmButton.setEnabled(true);
                        if (httpStatus == 413) {
                            showError(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("too_large"));
                        } else {
                            showError(message != null && !message.trim().isEmpty()
                                    ? message
                                    : "Upload failed. Please retry.");
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.StagedSyllabusResult res = repo.exams.stageOfficialSyllabusPdfMultipart(
                    token, pdfBytes, fileName, sourceUrl, captureMethod, boardName, examName,
                    boundYear, pageRange, examId, requestIdentity);
            repo.postSuccess(cb, res);
        });
    }

    private void showError(@NonNull String message) {
        if (errorView != null) {
            errorView.setText(message);
            errorView.setVisibility(View.VISIBLE);
        }
    }

    private void renderGateInfo(@NonNull EveAdminModels.StagedSyllabusResult result) {
        if (badgeTv != null && !result.mirrorSourceUrl.isEmpty()) {
            badgeTv.setText(EveAdminExamEditorHelper.formatVerificationBadgeLabel(
                    result.verificationStatus, result.captureMethod, result.mirrorSourceUrl));
        }
        if (gateInfoContainer == null) {
            return;
        }
        boolean hasDocType = !result.docType.isEmpty();
        boolean hasHeading = !result.page1Heading.isEmpty();
        boolean hasMirror = !result.mirrorSourceUrl.isEmpty();
        boolean hasCredReview = result.extractedCredentials != null
                && (result.extractedCredentials.reviewRequired || !result.extractedCredentials.warnings.isEmpty());
        boolean hasThreeWay = !result.getExamIdentityStatus().isEmpty()
                || !result.getDocumentStatus().isEmpty()
                || !result.getMetadataStatus().isEmpty();
        if (!hasDocType && !hasHeading && !hasMirror && !hasCredReview && !hasThreeWay) {
            gateInfoContainer.setVisibility(View.GONE);
            return;
        }
        if (gateDocTypeView != null) {
            String threeWaySummary = "Identity: " + result.getExamIdentityStatus()
                    + " \u00b7 Doc: " + result.getDocumentStatus()
                    + " \u00b7 Metadata: " + result.getMetadataStatus();
            if (hasDocType) {
                gateDocTypeView.setText("Detected Document: " + EveAdminExamEditorHelper.formatDocTypeLabel(result.docType)
                        + "\n" + threeWaySummary);
                gateDocTypeView.setVisibility(View.VISIBLE);
            } else if (hasCredReview) {
                gateDocTypeView.setText("Evidence Review Required\n" + threeWaySummary);
                gateDocTypeView.setVisibility(View.VISIBLE);
            } else if (hasThreeWay) {
                gateDocTypeView.setText(threeWaySummary);
                gateDocTypeView.setVisibility(View.VISIBLE);
            } else {
                gateDocTypeView.setVisibility(View.GONE);
            }
        }
        if (gateHeadingView != null) {
            if (hasHeading) {
                gateHeadingView.setText(result.page1Heading);
                gateHeadingView.setVisibility(View.VISIBLE);
            } else {
                gateHeadingView.setVisibility(View.GONE);
            }
        }
        if (mirrorProvenanceView != null) {
            StringBuilder prov = new StringBuilder();
            if (hasMirror) {
                String hostLabel = !result.sourceMirrorHost.isEmpty() ? result.sourceMirrorHost : "trusted mirror";
                prov.append("Source: Official PDF via ").append(hostLabel).append(" \u2022 Review & Confirm");
            }
            if (hasCredReview && result.extractedCredentials != null) {
                if (prov.length() > 0) prov.append("\n");
                String firstWarn = !result.extractedCredentials.warnings.isEmpty()
                        ? result.extractedCredentials.warnings.get(0)
                        : "Extracted credentials need manual review.";
                prov.append("\u26A0 ").append(firstWarn);
            }
            if (prov.length() > 0) {
                mirrorProvenanceView.setText(prov.toString());
                mirrorProvenanceView.setVisibility(View.VISIBLE);
            } else {
                mirrorProvenanceView.setVisibility(View.GONE);
            }
        }
        gateInfoContainer.setVisibility(View.VISIBLE);
    }

    @Override
    public void dismiss() {
        sheetDismissed = true;
        super.dismiss();
    }

    private static String readText(@Nullable EditTextBoldCursor et) {
        if (et == null || et.getText() == null) {
            return "";
        }
        return et.getText().toString().trim();
    }

    private static int parseYear(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0;
        }
        try {
            int y = Integer.parseInt(raw.trim());
            return (y >= 1990 && y <= 2100) ? y : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static int computeMaxScrollHeightPx(int displayHeightPx, float density) {
        float safeDensity = density > 0f ? density : 1f;
        int minPx = Math.round(260f * safeDensity);
        if (displayHeightPx <= 0) {
            return minPx;
        }
        int capPx = Math.round(displayHeightPx * 0.56f);
        int maxAllowedPx = Math.max(0, displayHeightPx - Math.round(200f * safeDensity));
        int bounded = Math.max(minPx, capPx);
        return maxAllowedPx > 0 ? Math.min(bounded, maxAllowedPx) : capPx;
    }

    private int dp(float value) {
        return AndroidUtilities.dp(value);
    }
}
