/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Dynamic Telegram-native {@link BottomSheet} presenting exam identity, key pattern stats,
 * marking rules, optional OMR 5th-option rules, cutoffs, access policy, and quick actions
 * (View Syllabus PDF, Leaderboard, Close).
 */
public final class EveExamInfoBottomSheet {

    public static final class InfoRow {
        public final int iconRes;
        public final String label;
        public final String value;

        public InfoRow(int iconRes, @NonNull String label, @NonNull String value) {
            this.iconRes = iconRes;
            this.label = label;
            this.value = value;
        }
    }

    private EveExamInfoBottomSheet() {
    }

    @NonNull
    public static String formatLanguageLabel(@Nullable String aiLanguage) {
        String lang = aiLanguage != null ? aiLanguage.trim().toLowerCase(Locale.US) : "";
        if ("hindi".equals(lang)) {
            return "Hindi";
        }
        if ("english".equals(lang)) {
            return "English";
        }
        return "Bilingual (EN / HI)";
    }

    @NonNull
    public static String formatAccessLabel(@NonNull EveExamModels.ExamSummary exam) {
        if ("premium".equalsIgnoreCase(exam.accessRule)) {
            return "EVE Premium Required";
        }
        if ("first_n_free".equalsIgnoreCase(exam.accessRule)) {
            return "First " + Math.max(1, exam.freeMockLimit) + " Mock Test(s) Free";
        }
        return "Free for All";
    }

    @NonNull
    public static String formatNegativeMarkingLabel(@Nullable String rawNeg) {
        String trimmed = rawNeg != null ? rawNeg.trim() : "";
        if (trimmed.isEmpty() || "0".equals(trimmed) || "0.0".equals(trimmed) || "none".equalsIgnoreCase(trimmed)) {
            return "None";
        }
        return trimmed.startsWith("-") ? trimmed : ("-" + trimmed);
    }

    @NonNull
    public static String formatDurationLabel(@NonNull EveExamModels.ExamSummary exam) {
        int mins = Math.max(0, exam.timeLimitMinutes);
        String base = mins > 0 ? (mins + " min") : "Untimed";
        if (exam.omrFifthOptionEnabled && exam.extraMinutesForE > 0) {
            base += " (+" + exam.extraMinutesForE + "m E)";
        }
        return base;
    }

    @NonNull
    public static List<InfoRow> buildDetailRows(
            @NonNull EveExamModels.ExamSummary exam,
            int liveTestCount,
            int subExamCount,
            boolean isParentExam) {
        List<InfoRow> rows = new ArrayList<>();

        rows.add(new InfoRow(
                R.drawable.filled_verify_age,
                "Access",
                formatAccessLabel(exam)));

        if (!TextUtils.isEmpty(exam.targetExamDate)) {
            rows.add(new InfoRow(
                    R.drawable.filled_poll_deadline_24,
                    "Target Exam Date",
                    exam.targetExamDate.trim()));
        }

        if (isParentExam || subExamCount > 0) {
            rows.add(new InfoRow(
                    R.drawable.filled_poll_multiple_24,
                    "Sub-Exams",
                    String.valueOf(Math.max(0, subExamCount))));
        } else {
            rows.add(new InfoRow(
                    R.drawable.filled_poll_correct_24,
                    "Live Mock Tests",
                    String.valueOf(Math.max(0, liveTestCount))));
        }

        if (!TextUtils.isEmpty(exam.nextTestLabel)) {
            rows.add(new InfoRow(
                    R.drawable.filled_premium_hours,
                    "Latest Test",
                    exam.nextTestLabel.trim()));
        }

        String totalMarksText = EveAdminModels.MarkingRules.formatCompactNumber(exam.totalMarks);
        if (Math.abs(exam.marksPerQuestion - 1.0) > 0.001) {
            String perQ = EveAdminModels.MarkingRules.formatCompactNumber(exam.marksPerQuestion);
            rows.add(new InfoRow(
                    R.drawable.msg_filled_datausage,
                    "Marking Scheme",
                    "+" + perQ + " per question \u2022 " + totalMarksText + " total marks"));
        } else if (exam.questionCount > 0 && Math.abs(exam.totalMarks - exam.questionCount) > 0.001) {
            rows.add(new InfoRow(
                    R.drawable.msg_filled_datausage,
                    "Total Marks",
                    totalMarksText));
        }

        if (exam.omrFifthOptionEnabled) {
            StringBuilder omr = new StringBuilder("Option E active");
            if (!TextUtils.isEmpty(exam.blankPenaltyText) && !"0".equals(exam.blankPenaltyText.trim())) {
                omr.append(" \u2022 Blank penalty ").append(exam.blankPenaltyText.trim());
            }
            omr.append(" \u2022 >")
                    .append(EveAdminModels.MarkingRules.formatCompactNumber(exam.disqualifyBlankPct))
                    .append("% unmarked disqualifies");
            rows.add(new InfoRow(
                    R.drawable.filled_info,
                    "OMR 5th Option",
                    omr.toString()));
        }

        List<String> sections = new ArrayList<>(4);
        if (exam.enableFullTests) sections.add("Full Mocks");
        if (exam.enableTopicTests) sections.add("Topic-Wise");
        if (exam.enablePyqTests) sections.add("PYQ");
        if (exam.enableLeaderboard) sections.add("Leaderboard");
        if (!sections.isEmpty() && sections.size() < 4) {
            rows.add(new InfoRow(
                    R.drawable.filled_topic_new_24,
                    "Available Modes",
                    TextUtils.join(" \u2022 ", sections)));
        }

        rows.add(new InfoRow(
                R.drawable.msg_filled_data_files,
                "Syllabus PDF",
                exam.hasSyllabus() ? "Official syllabus attached" : "Not uploaded yet"));

        return rows;
    }

    @Nullable
    public static BottomSheet show(
            @NonNull BaseFragment fragment,
            @NonNull EveExamModels.ExamSummary exam,
            int liveTestCount,
            int subExamCount,
            boolean isParentExam,
            @Nullable Runnable onViewSyllabus,
            @Nullable Runnable onOpenLeaderboard) {
        Activity activity = fragment.getParentActivity();
        if (activity == null || activity.isFinishing()) {
            return null;
        }
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        BottomSheet sheet = create(
                activity, rp, exam, liveTestCount, subExamCount, isParentExam,
                onViewSyllabus, onOpenLeaderboard);
        fragment.showDialog(sheet);
        return sheet;
    }

    @NonNull
    public static BottomSheet create(
            @NonNull Context context,
            @Nullable Theme.ResourcesProvider rp,
            @NonNull EveExamModels.ExamSummary exam,
            int liveTestCount,
            int subExamCount,
            boolean isParentExam,
            @Nullable Runnable onViewSyllabus,
            @Nullable Runnable onOpenLeaderboard) {
        final int dialogBg = Theme.getColor(Theme.key_dialogBackground, rp);
        final int textBlack = Theme.getColor(Theme.key_dialogTextBlack, rp);
        final int textGray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        final int dividerColor = Theme.getColor(Theme.key_divider, rp);
        final int cardBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        final int accentBlue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        final int greenColor = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
        final int iconGray = Theme.getColor(Theme.key_dialogIcon, rp);

        LinearLayout outer = new LinearLayout(context);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(dialogBg);

        // Drag handle pill (matches Telegram sheets)
        View handle = new View(context);
        handle.setBackground(Theme.createRoundRectDrawable(dp(2), ColorUtils.setAlphaComponent(textGray, 90)));
        outer.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 10, 0, 8));

        // Scrollable dynamic body for small screens & rotation
        ScrollView scrollView = new ScrollView(context);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(2), 0, dp(8));

        // 1. Identity Header (Exam Avatar + Decoded Name + Category/Language)
        LinearLayout headerRow = new LinearLayout(context);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(dp(20), dp(6), dp(20), dp(12));

        AvatarDrawable avatarDrawable = new AvatarDrawable();
        BackupImageView avatarView = new BackupImageView(context);
        EveAdminAvatarChrome.bindExamAvatar(
                avatarView,
                avatarDrawable,
                exam.id,
                exam.examName,
                exam.avatarUrl,
                exam.avatarEmoji,
                exam.avatarColor,
                48,
                rp);
        headerRow.addView(avatarView, LayoutHelper.createLinear(48, 48, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleView = new TextView(context);
        titleView.setText(EveAnimatedEmojiHelper.decode(exam.examName, titleView.getPaint().getFontMetricsInt()));
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18.5f);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(textBlack);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        String subtitleMeta = exam.category + " \u2022 " + formatLanguageLabel(exam.aiLanguage);
        TextView subtitleView = new TextView(context);
        subtitleView.setText(subtitleMeta);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        subtitleView.setTextColor(textGray);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        body.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // 2. Key Pattern Strip (Time | Questions | Negative)
        LinearLayout statsStrip = new LinearLayout(context);
        statsStrip.setOrientation(LinearLayout.HORIZONTAL);
        statsStrip.setBackground(Theme.createRoundRectDrawable(dp(12), cardBg));
        statsStrip.setPadding(dp(8), dp(12), dp(8), dp(12));

        addStatColumn(statsStrip, "TIME LIMIT", formatDurationLabel(exam), textBlack, textGray);
        addStatVerticalDivider(statsStrip, dividerColor);
        String qValue = exam.questionCount > 0 ? (exam.questionCount + " Qs") : "\u2014";
        addStatColumn(statsStrip, "QUESTIONS", qValue, textBlack, textGray);
        addStatVerticalDivider(statsStrip, dividerColor);
        addStatColumn(statsStrip, "NEGATIVE", formatNegativeMarkingLabel(exam.negativeMarkingText), textBlack, textGray);

        body.addView(statsStrip, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 12));

        // 3. Dynamic Detail Rows
        List<InfoRow> rows = buildDetailRows(exam, liveTestCount, subExamCount, isParentExam);
        for (InfoRow row : rows) {
            body.addView(
                    buildIconDetailRow(context, row.iconRes, row.label, row.value, iconGray, textBlack, textGray),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        // 4. Optional Cutoffs Preview (only when populated)
        Map<String, Double> cutoffMap = !exam.officialCutoffs.isEmpty() ? exam.officialCutoffs : exam.cutoffs;
        if (cutoffMap != null && !cutoffMap.isEmpty()) {
            String cutoffTitle = !exam.officialCutoffs.isEmpty()
                    ? (exam.officialCutoffYear > 0
                            ? ("Official Cutoffs (" + exam.officialCutoffYear + ")")
                            : "Official Cutoffs")
                    : "Category Cutoffs";

            TextView cutoffHeader = new TextView(context);
            cutoffHeader.setText(cutoffTitle);
            cutoffHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            cutoffHeader.setTypeface(AndroidUtilities.bold());
            cutoffHeader.setTextColor(accentBlue);
            cutoffHeader.setPadding(dp(20), dp(12), dp(20), dp(6));
            body.addView(cutoffHeader, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout cutoffBox = new LinearLayout(context);
            cutoffBox.setOrientation(LinearLayout.VERTICAL);
            cutoffBox.setBackground(Theme.createRoundRectDrawable(dp(12), cardBg));
            cutoffBox.setPadding(dp(14), dp(8), dp(14), dp(8));

            int idx = 0;
            for (Map.Entry<String, Double> entry : cutoffMap.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null || idx >= 8) {
                    continue;
                }
                LinearLayout cRow = new LinearLayout(context);
                cRow.setOrientation(LinearLayout.HORIZONTAL);
                cRow.setPadding(0, dp(4), 0, dp(4));

                TextView kTv = new TextView(context);
                kTv.setText(entry.getKey());
                kTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                kTv.setTextColor(textBlack);
                cRow.addView(kTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                TextView vTv = new TextView(context);
                vTv.setText(EveAdminModels.MarkingRules.formatCompactNumber(entry.getValue()));
                vTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                vTv.setTypeface(AndroidUtilities.bold());
                vTv.setTextColor(greenColor);
                cRow.addView(vTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

                cutoffBox.addView(cRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                idx++;
            }
            if (idx > 0) {
                body.addView(cutoffBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 0, 16, 4));
            }
        }

        scrollView.addView(body, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        outer.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        // 5. Divider + Telegram Action Cells
        View divider = new View(context);
        divider.setBackgroundColor(dividerColor);
        outer.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 4, 0, 2));

        BottomSheet sheet = new BottomSheet.Builder(context, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(outer)
                .create();

        if (exam.hasSyllabus() && onViewSyllabus != null) {
            BottomSheet.BottomSheetCell syllabusCell = new BottomSheet.BottomSheetCell(context, 0, rp);
            syllabusCell.setTextAndIcon("View Syllabus PDF", R.drawable.msg_filled_data_files);
            syllabusCell.setTextColor(accentBlue);
            syllabusCell.setIconColor(accentBlue);
            syllabusCell.setOnClickListener(v -> {
                sheet.dismiss();
                onViewSyllabus.run();
            });
            outer.addView(syllabusCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }

        if (exam.enableLeaderboard && onOpenLeaderboard != null) {
            BottomSheet.BottomSheetCell lbCell = new BottomSheet.BottomSheetCell(context, 0, rp);
            lbCell.setTextAndIcon(LocaleController.getString(R.string.EveLeaderboard), R.drawable.filled_rating_crown);
            lbCell.setOnClickListener(v -> {
                sheet.dismiss();
                onOpenLeaderboard.run();
            });
            outer.addView(lbCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }

        BottomSheet.BottomSheetCell closeCell = new BottomSheet.BottomSheetCell(context, 0, rp);
        closeCell.setTextAndIcon("Close", R.drawable.msg_close);
        closeCell.setOnClickListener(v -> sheet.dismiss());
        outer.addView(closeCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        return sheet;
    }

    private static void addStatColumn(
            @NonNull LinearLayout strip,
            @NonNull String label,
            @NonNull String value,
            int textBlack,
            int textGray) {
        Context ctx = strip.getContext();
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView valueTv = new TextView(ctx);
        valueTv.setText(value);
        valueTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        valueTv.setTypeface(AndroidUtilities.bold());
        valueTv.setTextColor(textBlack);
        valueTv.setGravity(Gravity.CENTER);
        valueTv.setMaxLines(2);
        col.addView(valueTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView labelTv = new TextView(ctx);
        labelTv.setText(label);
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
        labelTv.setTypeface(AndroidUtilities.bold());
        labelTv.setTextColor(textGray);
        labelTv.setGravity(Gravity.CENTER);
        labelTv.setSingleLine(true);
        col.addView(labelTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

        strip.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));
    }

    private static void addStatVerticalDivider(@NonNull LinearLayout strip, int dividerColor) {
        View v = new View(strip.getContext());
        v.setBackgroundColor(dividerColor);
        strip.addView(v, LayoutHelper.createLinear(1, 28, Gravity.CENTER_VERTICAL));
    }

    @NonNull
    private static View buildIconDetailRow(
            @NonNull Context context,
            int iconRes,
            @NonNull String label,
            @NonNull String value,
            int iconColor,
            int textBlack,
            int textGray) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(8), dp(20), dp(8));

        ImageView icon = new ImageView(context);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageResource(iconRes);
        icon.setColorFilter(new PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN));
        row.addView(icon, LayoutHelper.createLinear(22, 22, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView labelTv = new TextView(context);
        labelTv.setText(label);
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        labelTv.setTextColor(textGray);
        textCol.addView(labelTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView valueTv = new TextView(context);
        valueTv.setText(value);
        valueTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        valueTv.setTextColor(textBlack);
        textCol.addView(valueTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

        row.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        return row;
    }
}
