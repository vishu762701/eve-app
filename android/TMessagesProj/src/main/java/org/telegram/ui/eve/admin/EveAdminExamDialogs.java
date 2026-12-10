package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.LayoutHelper;

import java.util.List;
import java.util.Locale;

/**
 * Exam, Sub-Exam, and Generated Mock Test creation/editing/scheduling dialog workflows.
 */
public final class EveAdminExamDialogs {

    private EveAdminExamDialogs() {
    }

    public static void showCreateOrEditExamDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem existing,
            Runnable onSaved) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();

        EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(
                activity,
                existing == null ? "Create Exam" : "Edit Exam",
                rp);
        LinearLayout container = host.formColumn;
        EveAdminDialogUi.addFieldLabel(activity, container, "Exam Name (e.g. SSC CGL Tier 1)", rp);
        EditTextEmoji nameInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                activity,
                host.root,
                fragment,
                "Exam Name (e.g. SSC CGL Tier 1)",
                existing != null ? existing.examName : "",
                false,
                rp);
        container.addView(nameInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 10));
        EditText categoryInput = EveAdminDialogUi.addField(activity, container, "Category (SSC, UPSC, Banking, Railways)", existing != null ? existing.category : "SSC", InputType.TYPE_CLASS_TEXT, rp);
        EditText minutesInput = EveAdminDialogUi.addField(activity, container, "Time Limit (minutes 1-600)", String.valueOf(existing != null ? existing.timeLimitMinutes : 60), InputType.TYPE_CLASS_NUMBER, rp);
        EditText countInput = EveAdminDialogUi.addField(activity, container, "Questions Per Test (1-200)", String.valueOf(existing != null ? existing.questionCount : 25), InputType.TYPE_CLASS_NUMBER, rp);

        final String[] negPresets = new String[] { "0", "0.25", "1/3", "0.5", "Custom" };
        final String initialNeg = existing != null && !existing.negativeMarkingText.isEmpty() ? existing.negativeMarkingText : "0.25";
        final String[] selectedNeg = new String[] { initialNeg };
        EveAdminDialogUi.addFieldLabel(activity, container, "Negative Marking", rp);
        LinearLayout chipsRow = new LinearLayout(activity);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setPadding(0, AndroidUtilities.dp(4), 0, AndroidUtilities.dp(6));
        EditTextBoldCursor customNegInput = new EditTextBoldCursor(activity);
        customNegInput.setInputType(InputType.TYPE_CLASS_TEXT);
        customNegInput.setHint("Enter custom negative mark (e.g. 1/4)");
        customNegInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        customNegInput.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, rp));
        customNegInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        boolean isPresetInitial = "0".equals(initialNeg) || "0.25".equals(initialNeg) || "1/3".equals(initialNeg) || "0.5".equals(initialNeg);
        customNegInput.setText(isPresetInitial ? "" : initialNeg);
        customNegInput.setVisibility(isPresetInitial ? android.view.View.GONE : android.view.View.VISIBLE);

        final TextView[] chipViews = new TextView[negPresets.length];
        Runnable updateChipStyles = () -> {
            int black = Theme.getColor(Theme.key_dialogTextBlack, rp);
            int gray = Theme.getColor(Theme.key_dialogTextGray3, rp);
            int accent = Theme.getColor(Theme.key_dialogTextBlue2, rp);
            for (int i = 0; i < negPresets.length; i++) {
                String p = negPresets[i];
                boolean active = ("Custom".equals(p) && customNegInput.getVisibility() == android.view.View.VISIBLE)
                        || (!"Custom".equals(p) && customNegInput.getVisibility() != android.view.View.VISIBLE && p.equals(selectedNeg[0]));
                chipViews[i].setTextColor(active ? accent : black);
                chipViews[i].setBackground(Theme.createRoundRectDrawable(
                        AndroidUtilities.dp(8),
                        Theme.multAlpha(active ? accent : gray, active ? 0.16f : 0.10f)));
            }
        };
        for (int i = 0; i < negPresets.length; i++) {
            final String preset = negPresets[i];
            TextView chip = new TextView(activity);
            chip.setText(preset);
            chip.setTextSize(13);
            chip.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(6), AndroidUtilities.dp(10), AndroidUtilities.dp(6));
            chipViews[i] = chip;
            chip.setOnClickListener(v -> {
                if ("Custom".equals(preset)) {
                    customNegInput.setVisibility(android.view.View.VISIBLE);
                    customNegInput.requestFocus();
                } else {
                    customNegInput.setVisibility(android.view.View.GONE);
                    selectedNeg[0] = preset;
                }
                updateChipStyles.run();
            });
            chipsRow.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        }
        updateChipStyles.run();
        container.addView(chipsRow);
        container.addView(customNegInput);

        final String[] modeLabels = new String[] { "Inherit", "Live", "Paused", "Draft", "Archived" };
        final String[] modeValues = new String[] { "inherit", "live", "paused", "draft", "archived" };
        final String[] selectedMode = new String[] { EveAdminDialogUi.normalizePublishMode(existing != null ? existing.publishMode : "live") };
        EveAdminDialogUi.addFieldLabel(activity, container, "Publish Mode", rp);
        TextView publishPicker = new TextView(activity);
        publishPicker.setTextSize(15);
        publishPicker.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
        publishPicker.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        publishPicker.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(8),
                Theme.multAlpha(Theme.getColor(Theme.key_dialogTextGray3, rp), 0.10f)));
        publishPicker.setText(EveAdminDialogUi.formatPublishModeLabel(selectedMode[0]) + "  ▾");
        publishPicker.setOnClickListener(v -> {
            CharSequence[] displayLabels = new CharSequence[modeLabels.length];
            int[] icons = new int[] {
                    R.drawable.msg_folders,
                    R.drawable.msg_select,
                    R.drawable.msg_block,
                    R.drawable.msg_edit,
                    R.drawable.msg_archive
            };
            for (int i = 0; i < modeValues.length; i++) {
                displayLabels[i] = (modeValues[i].equals(selectedMode[0]) ? "\u2713 " : "") + modeLabels[i];
            }
            EveAdminDialogUi.showIconActionSheet(
                    fragment,
                    "Select Publish Mode",
                    displayLabels,
                    icons,
                    which -> {
                        selectedMode[0] = modeValues[which];
                        publishPicker.setText(modeLabels[which] + "  ▾");
                    });
        });
        container.addView(publishPicker, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 8));

        final String[] langLabels = new String[] {
                "Bilingual (EN + HI)",
                "English Only",
                "Hindi Only"
        };
        final String[] langValues = new String[] { "bilingual", "english", "hindi" };
        final String initialLang = existing != null && !TextUtils.isEmpty(existing.aiLanguage)
                ? existing.aiLanguage.trim().toLowerCase(Locale.US)
                : "bilingual";
        final String[] selectedLang = new String[] {
                ("english".equals(initialLang) || "hindi".equals(initialLang) || "bilingual".equals(initialLang))
                        ? initialLang
                        : "bilingual"
        };
        EveAdminDialogUi.addFieldLabel(activity, container, "Default Paper Language", rp);
        TextView langPicker = new TextView(activity);
        langPicker.setTextSize(15);
        langPicker.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
        langPicker.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        langPicker.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(8),
                Theme.multAlpha(Theme.getColor(Theme.key_dialogTextGray3, rp), 0.10f)));
        langPicker.setText(formatLanguagePickerLabel(selectedLang[0]) + "  ▾");
        langPicker.setOnClickListener(v -> {
            CharSequence[] displayLangs = new CharSequence[langLabels.length];
            int[] langIcons = new int[] {
                    R.drawable.msg_translate,
                    R.drawable.msg_info,
                    R.drawable.msg_edit
            };
            for (int i = 0; i < langValues.length; i++) {
                displayLangs[i] = (langValues[i].equals(selectedLang[0]) ? "\u2713 " : "") + langLabels[i];
            }
            EveAdminDialogUi.showIconActionSheet(
                    fragment,
                    "Default Paper Language",
                    displayLangs,
                    langIcons,
                    which -> {
                        selectedLang[0] = langValues[which];
                        langPicker.setText(formatLanguagePickerLabel(selectedLang[0]) + "  ▾");
                    });
        });
        container.addView(langPicker, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 8));

        EveAdminDialogUi.addFieldLabel(activity, container, "Cutoff Mode", rp);
        final boolean[] isManualCutoff = new boolean[] { existing != null && !existing.cutoffs.isEmpty() };
        TextView cutoffModePicker = new TextView(activity);
        cutoffModePicker.setTextSize(15);
        cutoffModePicker.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
        cutoffModePicker.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        cutoffModePicker.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(8),
                Theme.multAlpha(Theme.getColor(Theme.key_dialogTextGray3, rp), 0.10f)));
        cutoffModePicker.setText((isManualCutoff[0] ? "Manual Override" : "Auto (From Student Scores)") + "  ▾");

        final String[] cutoffCats = new String[] { "General", "OBC", "SC", "ST", "EWS" };
        final EditText[] cutoffInputs = new EditText[cutoffCats.length];
        LinearLayout manualCutoffsBox = new LinearLayout(activity);
        manualCutoffsBox.setOrientation(LinearLayout.VERTICAL);
        manualCutoffsBox.setVisibility(isManualCutoff[0] ? View.VISIBLE : View.GONE);
        for (int i = 0; i < cutoffCats.length; i++) {
            Double existingVal = existing != null ? existing.getCutoffForCategory(cutoffCats[i]) : null;
            String valStr = existingVal != null ? String.valueOf(existingVal) : "";
            cutoffInputs[i] = EveAdminDialogUi.addField(activity, manualCutoffsBox, cutoffCats[i] + " Override", valStr,
                    InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, rp);
        }

        cutoffModePicker.setOnClickListener(v -> {
            CharSequence[] cutoffModeLabels = new CharSequence[] {
                    (!isManualCutoff[0] ? "\u2713 " : "") + "Auto (From Student Scores)",
                    (isManualCutoff[0] ? "\u2713 " : "") + "Manual Override"
            };
            int[] cutoffModeIcons = new int[] { R.drawable.msg_stats, R.drawable.msg_edit };
            EveAdminDialogUi.showIconActionSheet(
                    fragment,
                    "Select Cutoff Mode",
                    cutoffModeLabels,
                    cutoffModeIcons,
                    which -> {
                        isManualCutoff[0] = which == 1;
                        cutoffModePicker.setText((isManualCutoff[0] ? "Manual Override" : "Auto (From Student Scores)") + "  ▾");
                        manualCutoffsBox.setVisibility(isManualCutoff[0] ? View.VISIBLE : View.GONE);
                    });
        });
        container.addView(cutoffModePicker, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 6));
        container.addView(manualCutoffsBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCheckCell autoGenCheck = new TextCheckCell(activity, rp);
        boolean initialAutoGen = existing != null && existing.autoGenerationEnabled;
        autoGenCheck.setTextAndCheck("Daily Auto-Generation", initialAutoGen, true);
        autoGenCheck.setOnClickListener(v -> autoGenCheck.setChecked(!autoGenCheck.isChecked()));
        container.addView(autoGenCheck);

        final String[] selectedTime = new String[] {
                existing != null && !TextUtils.isEmpty(existing.autoGenTime) ? existing.autoGenTime : "06:00"
        };
        TextView timePickerBtn = new TextView(activity);
        timePickerBtn.setTextSize(15);
        timePickerBtn.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
        timePickerBtn.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        timePickerBtn.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(8),
                Theme.multAlpha(Theme.getColor(Theme.key_dialogTextGray3, rp), 0.10f)));
        timePickerBtn.setText("Daily Generation Time: " + selectedTime[0] + " IST  ▾");
        timePickerBtn.setOnClickListener(v -> {
            int hour = 6;
            int min = 0;
            try {
                String[] parts = selectedTime[0].split(":");
                if (parts.length >= 2) {
                    hour = Math.max(0, Math.min(23, Integer.parseInt(parts[0].trim())));
                    min = Math.max(0, Math.min(59, Integer.parseInt(parts[1].trim())));
                }
            } catch (Throwable ignored) {
                // Malformed HH:mm value safely falls back to 06:00 default in TimePickerDialog.
            }
            new android.app.TimePickerDialog(activity, (view, h, m) -> {
                selectedTime[0] = String.format(Locale.US, "%02d:%02d", h, m);
                timePickerBtn.setText("Daily Generation Time: " + selectedTime[0] + " IST  ▾");
            }, hour, min, true).show();
        });
        container.addView(timePickerBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 8));

        EditText promptInput = existing == null
                ? EveAdminDialogUi.addField(activity, container, "AI Generation Prompt Notes (optional)", "", InputType.TYPE_CLASS_TEXT, rp)
                : null;

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setPadding(0, AndroidUtilities.dp(10), 0, 0);
        TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, "Cancel", false, rp);
        TextView saveBtn = EveAdminDialogUi.makeSheetButton(activity, existing == null ? "Create" : "Save Settings", true, rp);
        actionRow.addView(cancelBtn, LayoutHelper.createLinear(0, 48, 1f, 0, 0, 8, 0));
        actionRow.addView(saveBtn, LayoutHelper.createLinear(0, 48, 1f, 8, 0, 0, 0));
        container.addView(actionRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        cancelBtn.setOnClickListener(v -> host.sheet.dismiss());
        saveBtn.setOnClickListener(v -> {
            String name = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
            String category = EveAdminDialogUi.textOr(categoryInput, "General");
            int minutes = EveAdminDialogUi.parseIntBounded(minutesInput, 60, 1, 600);
            int qCount = EveAdminDialogUi.parseIntBounded(countInput, 25, 1, 200);
            String neg = customNegInput.getVisibility() == android.view.View.VISIBLE
                    ? EveAdminDialogUi.textOr(customNegInput, "0")
                    : selectedNeg[0];
            String mode = selectedMode[0];
            String prompt = promptInput != null ? EveAdminDialogUi.text(promptInput) : "";
            String[] rawCutoffStrings = new String[cutoffCats.length];
            for (int i = 0; i < cutoffCats.length; i++) {
                rawCutoffStrings[i] = EveAdminDialogUi.text(cutoffInputs[i]);
            }
            java.util.Map<String, Double> cutoffsMap = buildCutoffOverrideMap(
                    isManualCutoff[0], cutoffCats, rawCutoffStrings);
            String langVal = selectedLang[0];
            boolean autoGenOn = autoGenCheck.isChecked();
            String autoGenTimeVal = selectedTime[0];
            if (name.isEmpty()) {
                EveAdminDialogUi.showError(fragment, "Exam name cannot be empty.");
                return;
            }
            host.sheet.dismiss();
            EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, msg -> {
                EveAdminDialogUi.showInfo(fragment, msg);
                if (onSaved != null) onSaved.run();
            });
            repo.runWithAdminToken(cb, token -> {
                if (existing == null) {
                    String id = repo.createExam(token, name, category, minutes, qCount, "Mock 1", neg, mode, prompt, langVal);
                    if (!cutoffsMap.isEmpty() || !autoGenOn || !"00:00".equals(autoGenTimeVal)) {
                        repo.updateExamSettings(token, id, name, category, minutes, qCount, neg, mode, cutoffsMap, autoGenOn, autoGenTimeVal, langVal);
                    }
                    repo.postSuccess(cb, "Exam created (" + id + ").");
                } else {
                    repo.updateExamSettings(token, existing.id, name, category, minutes, qCount, neg, mode, cutoffsMap, autoGenOn, autoGenTimeVal, langVal);
                    repo.postSuccess(cb, "Exam settings saved.");
                }
            });
        });

        host.sheet.setOnShowListener(d -> nameInput.onResume());
        host.sheet.setOnDismissListener(d -> {
            nameInput.onPause();
            nameInput.onDestroy();
        });
        fragment.showDialog(host.sheet);
    }

    public static void showDuplicateExamDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem source,
            Runnable onSaved) {
        if (source == null) return;
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(activity, "Duplicate Exam", rp);
        LinearLayout container = host.formColumn;
        EveAdminDialogUi.addFieldLabel(activity, container, "New Exam Name", rp);
        EditTextEmoji nameInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                activity, host.root, fragment, "New Exam Name", source.examName + " (Copy)", false, rp);
        container.addView(nameInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 10));
        EditText categoryInput = EveAdminDialogUi.addField(activity, container, "Category", source.category, InputType.TYPE_CLASS_TEXT, rp);
        EditText publishInput = EveAdminDialogUi.addField(activity, container, "Publish Mode (paused | live | inherit)", "paused", InputType.TYPE_CLASS_TEXT, rp);

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setPadding(0, AndroidUtilities.dp(10), 0, 0);
        TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, "Cancel", false, rp);
        TextView copyBtn = EveAdminDialogUi.makeSheetButton(activity, "Create Copy", true, rp);
        actionRow.addView(cancelBtn, LayoutHelper.createLinear(0, 48, 1f, 0, 0, 8, 0));
        actionRow.addView(copyBtn, LayoutHelper.createLinear(0, 48, 1f, 8, 0, 0, 0));
        container.addView(actionRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        cancelBtn.setOnClickListener(v -> host.sheet.dismiss());
        copyBtn.setOnClickListener(v -> {
            String name = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
            if (name.isEmpty()) {
                EveAdminDialogUi.showError(fragment, "Exam name cannot be empty.");
                return;
            }
            host.sheet.dismiss();
            EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, msg -> {
                EveAdminDialogUi.showInfo(fragment, msg);
                if (onSaved != null) onSaved.run();
            });
            repo.runWithAdminToken(cb, token -> {
                String copyId = repo.createExam(token, name, EveAdminDialogUi.textOr(categoryInput, source.category),
                        source.timeLimitMinutes, source.questionCount, source.testNumber,
                        source.negativeMarkingText, EveAdminDialogUi.normalizePublishMode(EveAdminDialogUi.text(publishInput)), source.generationPrompt);
                repo.postSuccess(cb, "Duplicated exam (" + copyId + ").");
            });
        });
        host.sheet.setOnShowListener(d -> nameInput.onResume());
        host.sheet.setOnDismissListener(d -> {
            nameInput.onPause();
            nameInput.onDestroy();
        });
        fragment.showDialog(host.sheet);
    }

    public static void showGenerateTestDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.AdminExamItem> exams,
            Runnable onGenerated) {
        if (fragment == null) return;
        EveAdminUiChrome.safePresentFragment(fragment, new EveAdminExamPickerFragment(
                "Generate Mock Test",
                "Pick exam",
                EveAdminControlCenterActivity.KEY_LAST_PROMPT_EXAM_ID,
                exams,
                (pickerFragment, picked, allExams) -> EveAdminUiChrome.safePresentFragment(pickerFragment,
                        new EveAdminExamPromptFragment(picked, allExams, onGenerated), true)));
    }

    public static void showGeneratedTestsManager(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.AdminGeneratedTestItem> tests,
            Runnable onMutated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        if (tests == null || tests.isEmpty()) {
            EveAdminDialogUi.showInfo(fragment, "No mock tests found.");
            return;
        }
        String[] labels = new String[tests.size()];
        for (int i = 0; i < tests.size(); i++) {
            EveAdminModels.AdminGeneratedTestItem t = tests.get(i);
            labels[i] = EveAnimatedEmojiHelper.stripMarkupToPlainText(t.title)
                    + " • " + EveAnimatedEmojiHelper.stripMarkupToPlainText(t.examName)
                    + " [" + t.status.toUpperCase(Locale.US) + "] (" + t.questionCount + " Qs)";
        }
        EveAdminDialogUi.showIconActionSheet(
                fragment,
                "Mock Tests (" + tests.size() + ")",
                labels,
                EveAdminDialogUi.uniformIcons(labels.length, R.drawable.msg_list),
                which -> showGeneratedTestActions(fragment, repo, tests.get(which), onMutated));
    }

    private static void showGeneratedTestActions(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminGeneratedTestItem test,
            Runnable onMutated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        CharSequence[] actions = new CharSequence[] {
                "Preview & Validate Questions",
                "Publish (Set LIVE)",
                "Schedule Release (Hours From Now)",
                "Move to DRAFT / Paused",
                "Delete Test"
        };
        int[] icons = new int[] {
                R.drawable.msg_list,
                R.drawable.msg_folders,
                R.drawable.msg_calendar2,
                R.drawable.msg_archive,
                R.drawable.msg_delete
        };
        boolean[] destructive = new boolean[] { false, false, false, false, true };
        EveAdminDialogUi.showIconActionSheet(
                fragment,
                test.title,
                actions,
                icons,
                destructive,
                which -> {
                    if (which == 0) {
                        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>> pcb = EveAdminDialogUi.callback(fragment, qs -> {
                            StringBuilder sb = new StringBuilder();
                            sb.append("Status: ").append(test.status).append(" • ").append(qs.size()).append(" questions\n\n");
                            for (int i = 0; i < Math.min(qs.size(), 15); i++) {
                                EveAdminModels.AdminQuestionItem q = qs.get(i);
                                sb.append(i + 1).append(". ").append(q.questionText)
                                        .append("\n   [Ans: ").append(q.correctAnswer).append("]\n");
                            }
                            if (qs.size() > 15) {
                                sb.append("\n...and ").append(qs.size() - 15).append(" more questions.");
                            }
                            EveAdminDialogUi.showTextDialog(fragment, "Test Preview: " + test.title, sb.toString().trim());
                        });
                        repo.runWithAdminToken(pcb, token -> repo.postSuccess(pcb, repo.fetchGeneratedTestQuestions(token, test.id)));
                        return;
                    }
                    if (which == 2) {
                        Theme.ResourcesProvider rp = fragment.getResourceProvider();
                        LinearLayout box = EveAdminDialogUi.makeFormContainer(activity);
                        EditText hoursInput = EveAdminDialogUi.addField(activity, box, "Release in how many hours? (0 = immediate)", "0", InputType.TYPE_CLASS_NUMBER, rp);
                        AlertDialog scheduleDialog = new AlertDialog.Builder(activity, rp)
                                .setTitle("Schedule: " + test.title)
                                .setView(EveAdminDialogUi.wrapScroll(activity, box))
                                .setPositiveButton("Schedule", (d2, w2) -> {
                                    int hrs = EveAdminDialogUi.parseIntBounded(hoursInput, 0, 0, 720);
                                    long availableFrom = hrs == 0 ? 0L : System.currentTimeMillis() + hrs * 3_600_000L;
                                    EveAdminRepository.ResultCallback<String> scb = EveAdminDialogUi.callback(fragment, msg -> {
                                        EveAdminDialogUi.showInfo(fragment, msg);
                                        if (onMutated != null) onMutated.run();
                                    });
                                    repo.runWithAdminToken(scb, token -> {
                                        repo.scheduleGeneratedTest(token, test.id, availableFrom);
                                        repo.postSuccess(scb, hrs == 0 ? "Test scheduled for immediate availability." : "Test scheduled in " + hrs + "h.");
                                    });
                                })
                                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                                .create();
                        scheduleDialog.setOnDismissListener(d2 -> AndroidUtilities.hideKeyboard(hoursInput));
                        fragment.showDialog(scheduleDialog);
                        return;
                    }
                    EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, msg -> {
                        EveAdminDialogUi.showInfo(fragment, msg);
                        if (onMutated != null) onMutated.run();
                    });
                    repo.runWithAdminToken(cb, token -> {
                        if (which == 1) {
                            repo.updateGeneratedTestStatus(token, test.id, "live");
                            repo.postSuccess(cb, "Test published LIVE.");
                        } else if (which == 3) {
                            repo.updateGeneratedTestStatus(token, test.id, "paused");
                            repo.postSuccess(cb, "Test paused / moved out of live feed.");
                        } else {
                            repo.deleteGeneratedTest(token, test.id);
                            repo.postSuccess(cb, "Mock test deleted.");
                        }
                    });
                });
    }

    public static void showCreateSubExamDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem parentExam,
            Runnable onCreated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null || parentExam == null) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();

        EveAnimatedEmojiHelper.SheetHost host = new EveAnimatedEmojiHelper.SheetHost(
                activity,
                "Add Sub-Exam under " + EveAnimatedEmojiHelper.stripMarkupToPlainText(parentExam.examName),
                rp);
        LinearLayout container = host.formColumn;
        EveAdminDialogUi.addFieldLabel(activity, container, "Sub-Exam Name (e.g. Tier 1 Maths)", rp);
        EditTextEmoji nameInput = EveAnimatedEmojiHelper.createEditTextEmoji(
                activity, host.root, fragment, "Sub-Exam Name (e.g. Tier 1 Maths)", "", false, rp);
        container.addView(nameInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 10));
        EditText minutesInput = EveAdminDialogUi.addField(activity, container, "Time Limit (minutes 1-600)", String.valueOf(parentExam.timeLimitMinutes > 0 ? parentExam.timeLimitMinutes : 60), InputType.TYPE_CLASS_NUMBER, rp);
        EditText countInput = EveAdminDialogUi.addField(activity, container, "Questions Per Test (1-200)", String.valueOf(parentExam.questionCount > 0 ? parentExam.questionCount : 25), InputType.TYPE_CLASS_NUMBER, rp);
        EditText negInput = EveAdminDialogUi.addField(activity, container, "Negative Marking (0, 0.25, 1/3, 0.5)", parentExam.negativeMarkingText, InputType.TYPE_CLASS_TEXT, rp);
        EditText promptInput = EveAdminDialogUi.addField(activity, container, "AI Prompt Notes (optional)", "", InputType.TYPE_CLASS_TEXT, rp);

        final String[] modeLabels = new String[] { "Live", "Paused", "Inherit" };
        final String[] modeValues = new String[] { "live", "paused", "inherit" };
        final String[] selectedMode = new String[] { "live" };
        EveAdminDialogUi.addFieldLabel(activity, container, "Publish Mode", rp);
        TextView publishPicker = new TextView(activity);
        publishPicker.setTextSize(15);
        publishPicker.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
        publishPicker.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        publishPicker.setBackground(Theme.createRoundRectDrawable(
                AndroidUtilities.dp(8),
                Theme.multAlpha(Theme.getColor(Theme.key_dialogTextGray3, rp), 0.10f)));
        publishPicker.setText("Live  ▾");
        publishPicker.setOnClickListener(v -> EveAdminDialogUi.showIconActionSheet(
                fragment,
                "Publish Mode",
                modeLabels,
                new int[] { R.drawable.msg_select, R.drawable.msg_archive, R.drawable.msg_folders },
                which -> {
                    selectedMode[0] = modeValues[which];
                    publishPicker.setText(modeLabels[which] + "  ▾");
                }));
        container.addView(publishPicker, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 12));

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, "Cancel", false, rp);
        TextView createBtn = EveAdminDialogUi.makeSheetButton(activity, "Create Sub-Exam", true, rp);
        actionRow.addView(cancelBtn, LayoutHelper.createLinear(0, 48, 1f, 0, 0, 8, 0));
        actionRow.addView(createBtn, LayoutHelper.createLinear(0, 48, 1f, 8, 0, 0, 0));
        container.addView(actionRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        cancelBtn.setOnClickListener(v -> host.sheet.dismiss());
        createBtn.setOnClickListener(v -> {
            String name = EveAnimatedEmojiHelper.encode(nameInput.getText()).trim();
            if (name.isEmpty()) {
                EveAdminDialogUi.showError(fragment, "Sub-exam name cannot be empty.");
                return;
            }
            host.sheet.dismiss();
            int minutes = EveAdminDialogUi.parseIntBounded(minutesInput, 60, 1, 600);
            int qCount = EveAdminDialogUi.parseIntBounded(countInput, 25, 1, 200);
            String neg = EveAdminDialogUi.textOr(negInput, "0");
            String prompt = EveAdminDialogUi.text(promptInput);
            String mode = selectedMode[0];

            EveAdminRepository.ResultCallback<EveAdminModels.AdminExamItem> cb = EveAdminDialogUi.callback(fragment, createdItem -> {
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check,
                        "Sub-exam created! Tap its avatar to customize photo.").show();
                repo.invalidateCache();
                if (onCreated != null) onCreated.run();
                if (createdItem != null) {
                    EveAdminUiChrome.safePresentFragment(fragment, new EveAdminExamDetailFragment(createdItem, null, onCreated));
                }
            });
            repo.runWithAdminToken(cb, token -> {
                String subLang = !TextUtils.isEmpty(parentExam.aiLanguage) ? parentExam.aiLanguage : "bilingual";
                String newId = repo.createExamWithParent(
                        token, name, parentExam.category, minutes, qCount, "Test 1",
                        neg, mode, prompt, parentExam.id, subLang);
                EveAdminModels.AdminExamItem item = !newId.isEmpty()
                        ? new EveAdminModels.AdminExamItem(
                                newId, name, parentExam.category, minutes, qCount, "Test 1",
                                neg, mode, prompt, parentExam.id, "", "", "", "", "", -1)
                        : null;
                repo.postSuccess(cb, item);
            });
        });
        host.sheet.setOnShowListener(d -> nameInput.onResume());
        host.sheet.setOnDismissListener(d -> {
            nameInput.onPause();
            nameInput.onDestroy();
        });
        fragment.showDialog(host.sheet);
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

    public static java.util.Map<String, Double> buildCutoffOverrideMap(
            boolean manualOverrideEnabled,
            String[] categories,
            String[] rawValues) {
        java.util.Map<String, Double> map = new java.util.LinkedHashMap<>();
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
}
