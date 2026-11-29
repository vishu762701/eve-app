package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.text.InputType;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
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
            String[] displayLabels = new String[modeLabels.length];
            for (int i = 0; i < modeValues.length; i++) {
                displayLabels[i] = (modeValues[i].equals(selectedMode[0]) ? "✓ " : "    ") + modeLabels[i];
            }
            new AlertDialog.Builder(activity, rp)
                    .setTitle("Select Publish Mode")
                    .setItems(displayLabels, (dialog, which) -> {
                        selectedMode[0] = modeValues[which];
                        publishPicker.setText(modeLabels[which] + "  ▾");
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
        container.addView(publishPicker, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 8));

        EveAdminDialogUi.addFieldLabel(activity, container, "Category Cutoffs (optional)", rp);
        final String[] cutoffCats = new String[] { "General", "OBC", "SC", "ST", "EWS" };
        final EditText[] cutoffInputs = new EditText[cutoffCats.length];
        for (int i = 0; i < cutoffCats.length; i++) {
            Double existingVal = existing != null ? existing.getCutoffForCategory(cutoffCats[i]) : null;
            String valStr = existingVal != null ? String.valueOf(existingVal) : "";
            cutoffInputs[i] = EveAdminDialogUi.addField(activity, container, cutoffCats[i] + " Cutoff", valStr,
                    InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL, rp);
        }

        TextCheckCell autoGenCheck = new TextCheckCell(activity);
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
        actionRow.addView(cancelBtn, LayoutHelper.createLinear(0, 42, 1f, 0, 0, 8, 0));
        actionRow.addView(saveBtn, LayoutHelper.createLinear(0, 42, 1f, 8, 0, 0, 0));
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
            java.util.Map<String, Double> cutoffsMap = new java.util.LinkedHashMap<>();
            for (int i = 0; i < cutoffCats.length; i++) {
                String rawCut = EveAdminDialogUi.text(cutoffInputs[i]);
                if (!rawCut.isEmpty()) {
                    try {
                        double val = Double.parseDouble(rawCut);
                        if (!Double.isNaN(val) && !Double.isInfinite(val) && val >= 0.0) {
                            cutoffsMap.put(cutoffCats[i], val);
                        }
                    } catch (NumberFormatException ignored) {
                        // Non-numeric optional cutoff input is ignored cleanly.
                    }
                }
            }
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
                    String id = repo.createExam(token, name, category, minutes, qCount, "Mock 1", neg, mode, prompt);
                    if (!cutoffsMap.isEmpty() || !autoGenOn || !"00:00".equals(autoGenTimeVal)) {
                        repo.updateExamSettings(token, id, name, category, minutes, qCount, neg, mode, cutoffsMap, autoGenOn, autoGenTimeVal);
                    }
                    repo.postSuccess(cb, "Exam created (" + id + ").");
                } else {
                    repo.updateExamSettings(token, existing.id, name, category, minutes, qCount, neg, mode, cutoffsMap, autoGenOn, autoGenTimeVal);
                    repo.postSuccess(cb, "Exam settings & cutoffs saved.");
                }
            });
        });

        if (existing != null) {
            TextView dupPauseBtn = EveAdminDialogUi.makeSheetButton(activity, "Duplicate / Pause", false, rp);
            dupPauseBtn.setOnClickListener(v -> {
                host.sheet.dismiss();
                new AlertDialog.Builder(activity, rp)
                        .setTitle(EveAnimatedEmojiHelper.stripMarkupToPlainText(existing.examName))
                        .setItems(new String[] {
                                "Duplicate Exam as Copy",
                                "Pause Exam & Unpublish All Tests"
                        }, (d2, action) -> {
                            EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, msg -> {
                                EveAdminDialogUi.showInfo(fragment, msg);
                                if (onSaved != null) onSaved.run();
                            });
                            repo.runWithAdminToken(cb, token -> {
                                if (action == 0) {
                                    String copyId = repo.createExam(token, existing.examName + " (Copy)", existing.category,
                                            existing.timeLimitMinutes, existing.questionCount, existing.testNumber,
                                            existing.negativeMarkingText, "paused", existing.generationPrompt);
                                    repo.postSuccess(cb, "Duplicated as draft exam (" + copyId + ").");
                                } else {
                                    repo.updateExam(token, existing.id, existing.examName, existing.category,
                                            existing.timeLimitMinutes, existing.questionCount, existing.negativeMarkingText, "paused");
                                    repo.unpublishExamTests(token, existing.id);
                                    repo.postSuccess(cb, "Exam paused & tests unpublished.");
                                }
                            });
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
            });
            container.addView(dupPauseBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 40, 0, 8, 0, 0));
        }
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
        actionRow.addView(cancelBtn, LayoutHelper.createLinear(0, 42, 1f, 0, 0, 8, 0));
        actionRow.addView(copyBtn, LayoutHelper.createLinear(0, 42, 1f, 8, 0, 0, 0));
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
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        if (exams == null || exams.isEmpty()) {
            EveAdminDialogUi.showError(fragment, "Create an exam first before generating mock tests.");
            return;
        }
        String[] labels = new String[exams.size()];
        for (int i = 0; i < exams.size(); i++) {
            EveAdminModels.AdminExamItem ex = exams.get(i);
            labels[i] = ex.examName + " (" + ex.category + " • " + ex.questionCount + " Qs)";
        }
        new AlertDialog.Builder(activity)
                .setTitle("Select Exam to Generate Mock Test")
                .setItems(labels, (d, which) -> fragment.presentFragment(
                        new EveAdminExamPromptFragment(exams.get(which), exams, onGenerated)))
                .setNegativeButton("Cancel", null)
                .show();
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
            labels[i] = t.title + " • " + t.examName + " [" + t.status.toUpperCase(Locale.US) + "] (" + t.questionCount + " Qs)";
        }
        new AlertDialog.Builder(activity)
                .setTitle("Mock Tests (" + tests.size() + ")")
                .setItems(labels, (d, which) -> showGeneratedTestActions(fragment, repo, tests.get(which), onMutated))
                .setNegativeButton("Close", null)
                .show();
    }

    private static void showGeneratedTestActions(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminGeneratedTestItem test,
            Runnable onMutated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        String[] actions = new String[] {
                "Preview & Validate Questions",
                "Publish (Set LIVE)",
                "Schedule Release (Hours From Now)",
                "Move to DRAFT / Paused",
                "Delete Test"
        };
        new AlertDialog.Builder(activity)
                .setTitle(test.title)
                .setItems(actions, (d, which) -> {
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
                            EveAdminDialogUi.showTextDialog(activity, "Test Preview: " + test.title, sb.toString().trim());
                        });
                        repo.runWithAdminToken(pcb, token -> repo.postSuccess(pcb, repo.fetchGeneratedTestQuestions(token, test.id)));
                        return;
                    }
                    if (which == 2) {
                        LinearLayout box = EveAdminDialogUi.makeFormContainer(activity);
                        EditText hoursInput = EveAdminDialogUi.addField(activity, box, "Release in how many hours? (0 = immediate)", "0", InputType.TYPE_CLASS_NUMBER);
                        new AlertDialog.Builder(activity)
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
                                .setNegativeButton("Cancel", null)
                                .show();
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
                })
                .setNegativeButton("Cancel", null)
                .show();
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
        publishPicker.setOnClickListener(v -> new AlertDialog.Builder(activity, rp)
                .setTitle("Publish Mode")
                .setItems(modeLabels, (d, which) -> {
                    selectedMode[0] = modeValues[which];
                    publishPicker.setText(modeLabels[which] + "  ▾");
                })
                .setNegativeButton("Cancel", null)
                .show());
        container.addView(publishPicker, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 12));

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView cancelBtn = EveAdminDialogUi.makeSheetButton(activity, "Cancel", false, rp);
        TextView createBtn = EveAdminDialogUi.makeSheetButton(activity, "Create Sub-Exam", true, rp);
        actionRow.addView(cancelBtn, LayoutHelper.createLinear(0, 42, 1f, 0, 0, 8, 0));
        actionRow.addView(createBtn, LayoutHelper.createLinear(0, 42, 1f, 8, 0, 0, 0));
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
                    fragment.presentFragment(new EveAdminExamDetailFragment(createdItem, null, onCreated));
                }
            });
            repo.runWithAdminToken(cb, token -> {
                String newId = repo.createExamWithParent(
                        token, name, parentExam.category, minutes, qCount, "Test 1",
                        neg, mode, prompt, parentExam.id);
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
}
