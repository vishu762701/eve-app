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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

/**
 * Part 3 R15: Telegram-native BottomSheet for inspecting per-field official PDF evidence
 * (authenticity vs accuracy, physical source page, warnings/conflicts) and submitting
 * strictly scoped audited admin corrections via {@code POST /api/admin/ai/evidence/correct}.
 */
public class EveExamEvidenceReviewSheet extends BottomSheet {

    private final BaseFragment parentFragment;
    private final EveAdminRepository repo;
    private final String examId;
    private final String sourceSha256;
    private final String scopeKey;
    private final String pageRange;
    private boolean sheetDismissed = false;

    public EveExamEvidenceReviewSheet(
            @NonNull BaseFragment parentFragment,
            @NonNull EveAdminRepository repo,
            @NonNull String examId,
            @NonNull String sourceSha256,
            @Nullable String scopeKey,
            @Nullable String pageRange,
            @NonNull JSONObject evidenceBundle) {
        super(parentFragment.getContext(), false, parentFragment.getResourceProvider());
        this.parentFragment = parentFragment;
        this.repo = repo;
        this.examId = examId.trim();
        this.sourceSha256 = sourceSha256.trim().toLowerCase(java.util.Locale.US);
        this.scopeKey = scopeKey != null ? scopeKey.trim() : "";
        this.pageRange = pageRange != null ? pageRange.trim() : "";

        Context context = getContext();
        Theme.ResourcesProvider rp = parentFragment.getResourceProvider();
        int bg = Theme.getColor(Theme.key_dialogBackground, rp);
        int black = Theme.getColor(Theme.key_dialogTextBlack, rp);
        int gray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);

        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), Theme.multAlpha(gray, 0.35f)));
        root.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 8, 0, 6));

        TextView title = new TextView(context);
        title.setText("Evidence Review & Correction");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(black);
        title.setPadding(dp(18), dp(4), dp(18), dp(4));
        root.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        String authStatus = evidenceBundle.optString("authenticityStatus", "admin_uploaded_unverified");
        String accStatus = evidenceBundle.optString("accuracyStatus", "review_required");
        TextView statusTv = new TextView(context);
        statusTv.setText("Document: " + authStatus + " \u2022 Facts: " + accStatus);
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        statusTv.setTextColor(blue);
        statusTv.setPadding(dp(18), 0, dp(18), dp(10));
        root.addView(statusTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(context);
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(4), dp(18), dp(12));
        scroll.addView(body);

        JSONArray warnings = evidenceBundle.optJSONArray("warnings");
        if (warnings != null && warnings.length() > 0) {
            TextView warnBox = new TextView(context);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(4, warnings.length()); i++) {
                String w = warnings.optString(i, "").trim();
                if (!w.isEmpty()) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append("\u26A0 ").append(w);
                }
            }
            warnBox.setText(sb.toString());
            warnBox.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            warnBox.setTextColor(black);
            warnBox.setPadding(dp(10), dp(8), dp(10), dp(8));
            warnBox.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.14f)));
            body.addView(warnBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        JSONObject fields = evidenceBundle.optJSONObject("fields");
        addFieldSummary(body, context, black, gray, "Questions", fields != null ? fields.optJSONObject("questionCount") : null);
        addFieldSummary(body, context, black, gray, "Written Marks", fields != null ? fields.optJSONObject("writtenMarks") : null);
        addFieldSummary(body, context, black, gray, "Duration (min)", fields != null ? fields.optJSONObject("timeLimitMinutes") : null);
        addFieldSummary(body, context, black, gray, "Negative Mark", fields != null ? fields.optJSONObject("negativeMarking") : null);

        TextView corrLabel = new TextView(context);
        corrLabel.setText("Record Audited Correction (saved as admin_correction)");
        corrLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        corrLabel.setTypeface(AndroidUtilities.bold());
        corrLabel.setTextColor(black);
        corrLabel.setPadding(0, dp(10), 0, dp(6));
        body.addView(corrLabel);

        final EditTextBoldCursor fieldKeyInput = makeInput(context, black, gray, "questionCount", "Field key (e.g. questionCount)", InputType.TYPE_CLASS_TEXT);
        body.addView(fieldKeyInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 8));

        final EditTextBoldCursor valueInput = makeInput(context, black, gray, "", "Corrected value", InputType.TYPE_CLASS_TEXT);
        body.addView(valueInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 8));

        final EditTextBoldCursor pageInput = makeInput(context, black, gray, "", "Physical page number (optional)", InputType.TYPE_CLASS_NUMBER);
        body.addView(pageInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 8));

        final EditTextBoldCursor reasonInput = makeInput(context, black, gray, "", "Reason / reference note", InputType.TYPE_CLASS_TEXT);
        body.addView(reasonInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 12));

        final TextView saveBtn = new TextView(context);
        saveBtn.setText("Save Admin Correction");
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        saveBtn.setTypeface(AndroidUtilities.bold());
        saveBtn.setTextColor(btnText);
        saveBtn.setBackground(Theme.createRoundRectDrawable(dp(10), accent));
        saveBtn.setOnClickListener(v -> submitCorrection(fieldKeyInput, valueInput, pageInput, reasonInput, saveBtn));
        body.addView(saveBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));

        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 1f));
        setCustomView(root);
    }

    private void addFieldSummary(
            LinearLayout parent, Context ctx, int black, int gray, String label, @Nullable JSONObject field) {
        String val = field != null && !field.isNull("value") ? String.valueOf(field.opt("value")) : "Not confirmed";
        String src = field != null ? field.optString("source", "none") : "none";
        int page = field != null ? field.optInt("page", 0) : 0;
        TextView row = new TextView(ctx);
        row.setText(label + ": " + val + "  (" + src + (page > 0 ? (", p." + page) : "") + ")");
        row.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        row.setTextColor(field != null && !field.isNull("value") ? black : gray);
        row.setPadding(0, dp(3), 0, dp(3));
        parent.addView(row);
    }

    private EditTextBoldCursor makeInput(
            Context ctx, int black, int gray, String initial, String hint, int inputType) {
        EditTextBoldCursor et = new EditTextBoldCursor(ctx);
        et.setText(initial);
        et.setHint(hint);
        et.setHintTextColor(gray);
        et.setTextColor(black);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setPadding(dp(10), 0, dp(10), 0);
        et.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(gray, 0.12f)));
        return et;
    }

    private void submitCorrection(
            EditTextBoldCursor fieldKeyInput,
            EditTextBoldCursor valueInput,
            EditTextBoldCursor pageInput,
            EditTextBoldCursor reasonInput,
            TextView saveBtn) {
        String fKey = fieldKeyInput.getText() != null ? fieldKeyInput.getText().toString().trim() : "";
        String valRaw = valueInput.getText() != null ? valueInput.getText().toString().trim() : "";
        String pageRaw = pageInput.getText() != null ? pageInput.getText().toString().trim() : "";
        String reason = reasonInput.getText() != null ? reasonInput.getText().toString().trim() : "";
        if (fKey.isEmpty() || valRaw.isEmpty() || sourceSha256.length() != 64) {
            if (BulletinFactory.canShowBulletin(parentFragment)) {
                BulletinFactory.of(parentFragment).createErrorBulletin("Enter valid field key, value, and 64-hex PDF SHA.").show();
            }
            return;
        }
        Object parsedVal = valRaw;
        if ("questionCount".equals(fKey) || "timeLimitMinutes".equals(fKey)) {
            try {
                parsedVal = Integer.parseInt(valRaw);
            } catch (NumberFormatException ignored) {
                parsedVal = valRaw;
            }
        } else if ("writtenMarks".equals(fKey)) {
            try {
                parsedVal = Double.parseDouble(valRaw);
            } catch (NumberFormatException ignored) {
                parsedVal = valRaw;
            }
        }
        Integer sourcePage = null;
        if (!TextUtils.isEmpty(pageRaw)) {
            try {
                int p = Integer.parseInt(pageRaw);
                if (p > 0) sourcePage = p;
            } catch (NumberFormatException ignored) {
            }
        }
        final Object finalVal = parsedVal;
        final Integer finalPage = sourcePage;
        saveBtn.setEnabled(false);
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject result) {
                if (sheetDismissed) return;
                dismiss();
                if (BulletinFactory.canShowBulletin(parentFragment)) {
                    BulletinFactory.of(parentFragment).createSimpleBulletin(
                            org.telegram.messenger.R.raw.contact_check,
                            "Admin correction recorded (not official extraction).").show();
                }
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (sheetDismissed) return;
                saveBtn.setEnabled(true);
                if (BulletinFactory.canShowBulletin(parentFragment)) {
                    BulletinFactory.of(parentFragment).createErrorBulletin(
                            !TextUtils.isEmpty(message) ? message : "Could not save correction.").show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject res = repo.exams.recordAdminFieldCorrection(
                    token, examId, fKey, finalVal, sourceSha256, scopeKey, pageRange, finalPage, reason);
            repo.postSuccess(cb, res);
        });
    }

    @Override
    public void dismiss() {
        sheetDismissed = true;
        super.dismiss();
    }

    private int dp(float v) {
        return AndroidUtilities.dp(v);
    }
}
