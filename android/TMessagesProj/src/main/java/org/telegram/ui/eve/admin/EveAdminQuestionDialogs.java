package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Question Bank picker, CSV/JSON bulk import parser & dialog, and question editor dialogs.
 */
public final class EveAdminQuestionDialogs {

    private EveAdminQuestionDialogs() {
    }

    public static void showQuestionBankPicker(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.AdminExamItem> exams) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        if (exams == null || exams.isEmpty()) {
            EveAdminDialogUi.showError(fragment, "No exams available for Question Bank.");
            return;
        }
        String[] labels = new String[exams.size()];
        for (int i = 0; i < exams.size(); i++) {
            labels[i] = exams.get(i).examName + " (" + exams.get(i).category + ")";
        }
        new AlertDialog.Builder(activity)
                .setTitle("Question Bank — Pick Exam")
                .setItems(labels, (d, which) -> loadAndShowExamQuestions(fragment, repo, exams.get(which)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void loadAndShowExamQuestions(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam) {
        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>> cb = EveAdminDialogUi.callback(fragment, questions -> {
            Activity activity = fragment.getParentActivity();
            if (activity == null) return;
            String[] items = new String[questions.size() + 2];
            items[0] = "+ Add New Question to " + exam.examName;
            items[1] = "+ Bulk Import Questions (JSON)";
            for (int i = 0; i < questions.size(); i++) {
                EveAdminModels.AdminQuestionItem q = questions.get(i);
                String snippet = q.questionText.length() > 64 ? q.questionText.substring(0, 64) + "..." : q.questionText;
                items[i + 2] = (i + 1) + ". [" + q.correctAnswer + "] " + snippet;
            }
            new AlertDialog.Builder(activity)
                    .setTitle(exam.examName + " Questions (" + questions.size() + ")")
                    .setItems(items, (d, which) -> {
                        if (which == 0) {
                            showEditQuestionDialog(fragment, repo, exam, null, () -> loadAndShowExamQuestions(fragment, repo, exam));
                        } else if (which == 1) {
                            showBulkImportQuestionsDialog(fragment, repo, exam, () -> loadAndShowExamQuestions(fragment, repo, exam));
                        } else {
                            showQuestionActions(fragment, repo, exam, questions.get(which - 2), () -> loadAndShowExamQuestions(fragment, repo, exam));
                        }
                    })
                    .setNegativeButton("Close", null)
                    .show();
        });
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchQuestions(token, exam.id)));
    }

    public static EveAdminDialogs.BulkImportParseResult parseBulkQuestionsInput(String rawInput, String examId) {
        String raw = rawInput != null ? rawInput.trim() : "";
        List<String> errors = new ArrayList<>();
        org.json.JSONArray out = new org.json.JSONArray();
        if (raw.isEmpty()) {
            errors.add("Input is empty.");
            return new EveAdminDialogs.BulkImportParseResult(out, errors, "empty");
        }
        if (raw.startsWith("[")) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject q = arr.optJSONObject(i);
                    if (q == null) {
                        errors.add("Item #" + (i + 1) + " is not an object.");
                        continue;
                    }
                    String qText = q.optString("questionText", "").trim();
                    String optA = q.optString("optionA", "").trim();
                    String optB = q.optString("optionB", "").trim();
                    String optC = q.optString("optionC", "").trim();
                    String optD = q.optString("optionD", "").trim();
                    String ans = q.optString("correctAnswer", "A").trim().toUpperCase(Locale.US);
                    if (qText.isEmpty() || optA.isEmpty() || optB.isEmpty() || optC.isEmpty() || optD.isEmpty()) {
                        errors.add("Item #" + (i + 1) + " missing questionText or options.");
                        continue;
                    }
                    if (!"A".equals(ans) && !"B".equals(ans) && !"C".equals(ans) && !"D".equals(ans)) {
                        errors.add("Item #" + (i + 1) + " invalid correctAnswer (" + ans + ").");
                        continue;
                    }
                    JSONObject copy = new JSONObject(q.toString());
                    if (!copy.has("examId") || copy.optString("examId").trim().isEmpty()) {
                        copy.put("examId", examId != null ? examId : "");
                    }
                    copy.put("correctAnswer", ans);
                    out.put(copy);
                }
                return new EveAdminDialogs.BulkImportParseResult(out, errors, "JSON");
            } catch (Exception e) {
                errors.add("Invalid JSON array: " + e.getMessage());
                return new EveAdminDialogs.BulkImportParseResult(out, errors, "JSON");
            }
        }

        List<List<String>> rows = parseCsvRows(raw);
        if (rows.isEmpty()) {
            errors.add("No CSV rows found.");
            return new EveAdminDialogs.BulkImportParseResult(out, errors, "CSV");
        }
        int startIdx = 0;
        List<String> first = rows.get(0);
        if (!first.isEmpty() && first.get(0).toLowerCase(Locale.US).contains("question")) {
            startIdx = 1;
        }
        for (int r = startIdx; r < rows.size(); r++) {
            List<String> cols = rows.get(r);
            if (cols.size() < 6) {
                errors.add("CSV row " + (r + 1) + " has fewer than 6 columns.");
                continue;
            }
            String qText = cols.get(0).trim();
            String optA = cols.get(1).trim();
            String optB = cols.get(2).trim();
            String optC = cols.get(3).trim();
            String optD = cols.get(4).trim();
            String ans = cols.get(5).trim().toUpperCase(Locale.US);
            String explanation = cols.size() > 6 ? cols.get(6).trim() : "";
            String topic = cols.size() > 7 ? cols.get(7).trim() : "";
            if (qText.isEmpty() || optA.isEmpty() || optB.isEmpty() || optC.isEmpty() || optD.isEmpty()) {
                errors.add("CSV row " + (r + 1) + " missing question or options.");
                continue;
            }
            if (!"A".equals(ans) && !"B".equals(ans) && !"C".equals(ans) && !"D".equals(ans)) {
                errors.add("CSV row " + (r + 1) + " invalid correctAnswer (" + ans + ").");
                continue;
            }
            try {
                JSONObject obj = new JSONObject();
                obj.put("examId", examId != null ? examId : "");
                obj.put("questionText", qText);
                obj.put("optionA", optA);
                obj.put("optionB", optB);
                obj.put("optionC", optC);
                obj.put("optionD", optD);
                obj.put("correctAnswer", ans);
                obj.put("explanation", explanation);
                obj.put("topic", topic);
                out.put(obj);
            } catch (Exception ignored) {
                // Literal JSON keys with trimmed String values cannot throw JSONException.
            }
        }
        return new EveAdminDialogs.BulkImportParseResult(out, errors, "CSV");
    }

    private static List<List<String>> parseCsvRows(String input) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < input.length() && input.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else if (ch == '"') {
                inQuotes = true;
            } else if (ch == ',') {
                currentRow.add(field.toString());
                field.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < input.length() && input.charAt(i + 1) == '\n') {
                    i++;
                }
                currentRow.add(field.toString());
                field.setLength(0);
                boolean anyNonEmpty = false;
                for (String c : currentRow) {
                    if (!c.trim().isEmpty()) {
                        anyNonEmpty = true;
                        break;
                    }
                }
                if (anyNonEmpty) {
                    rows.add(currentRow);
                }
                currentRow = new ArrayList<>();
            } else {
                field.append(ch);
            }
        }
        currentRow.add(field.toString());
        boolean anyNonEmpty = false;
        for (String c : currentRow) {
            if (!c.trim().isEmpty()) {
                anyNonEmpty = true;
                break;
            }
        }
        if (anyNonEmpty) {
            rows.add(currentRow);
        }
        return rows;
    }

    public static void showBulkImportQuestionsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            Runnable onImported) {
        showBulkImportQuestionsDialog(fragment, repo, exam, "", null, onImported);
    }

    public static void showBulkImportQuestionsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            String prefillText,
            Runnable onPickFile,
            Runnable onImported) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        LinearLayout container = EveAdminDialogUi.makeFormContainer(activity);
        TextView previewBanner = new TextView(activity);
        previewBanner.setTextSize(13);
        previewBanner.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        previewBanner.setPadding(0, AndroidUtilities.dp(4), 0, AndroidUtilities.dp(6));
        previewBanner.setText("Paste JSON array or CSV (questionText,optionA,optionB,optionC,optionD,correctAnswer,explanation,topic).");
        container.addView(previewBanner);

        EditText input = EveAdminDialogUi.addField(activity, container,
                "JSON array [...] or CSV rows",
                prefillText != null ? prefillText : "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                rp);

        Runnable refreshPreview = () -> {
            EveAdminDialogs.BulkImportParseResult res = parseBulkQuestionsInput(EveAdminDialogUi.text(input), exam.id);
            previewBanner.setText(String.format(Locale.US,
                    "%s Preview: %d valid question(s), %d warning(s)%s",
                    res.format,
                    res.validQuestions.length(),
                    res.errors.size(),
                    res.errors.isEmpty() ? "" : (" — " + res.errors.get(0))));
        };
        if (prefillText != null && !prefillText.trim().isEmpty()) {
            refreshPreview.run();
        }
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) { refreshPreview.run(); }
        });

        AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp)
                .setTitle("Bulk Import (JSON / CSV): " + exam.examName)
                .setView(EveAdminDialogUi.wrapScroll(activity, container))
                .setPositiveButton("Validate & Upload", (d, w) -> {
                    EveAdminDialogs.BulkImportParseResult parsedRes = parseBulkQuestionsInput(EveAdminDialogUi.text(input), exam.id);
                    if (parsedRes.validQuestions.length() == 0) {
                        EveAdminDialogUi.showError(fragment, parsedRes.errors.isEmpty() ? "No valid questions found." : parsedRes.errors.get(0));
                        return;
                    }
                    org.json.JSONArray parsed = parsedRes.validQuestions;
                    EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, msg -> {
                        EveAdminDialogUi.showInfo(fragment, msg);
                        if (onImported != null) onImported.run();
                    });
                    repo.runWithAdminToken(cb, token -> {
                        List<EveAdminModels.AdminQuestionItem> existing = repo.fetchQuestions(token, exam.id);
                        java.util.Set<String> seenTexts = new java.util.HashSet<>();
                        for (EveAdminModels.AdminQuestionItem ex : existing) {
                            seenTexts.add(ex.questionText.trim().toLowerCase(Locale.US));
                        }
                        org.json.JSONArray deduped = new org.json.JSONArray();
                        int skipped = 0;
                        for (int i = 0; i < parsed.length(); i++) {
                            JSONObject q = parsed.optJSONObject(i);
                            if (q == null) continue;
                            String qt = q.optString("questionText", "").trim().toLowerCase(Locale.US);
                            if (qt.isEmpty() || seenTexts.contains(qt)) {
                                skipped++;
                                continue;
                            }
                            seenTexts.add(qt);
                            deduped.put(q);
                        }
                        if (deduped.length() == 0) {
                            repo.postSuccess(cb, "All " + skipped + " questions were empty or duplicates.");
                            return;
                        }
                        int count = repo.batchImportQuestions(token, deduped);
                        repo.postSuccess(cb, "Uploaded " + count + " " + parsedRes.format + " questions" + (skipped > 0 ? " (" + skipped + " duplicates skipped)." : "."));
                    });
                })
                .setNegativeButton("Cancel", null);
        if (onPickFile != null) {
            builder.setNeutralButton("Pick .json / .csv", (d, w) -> onPickFile.run());
        }
        builder.show();
    }

    public static void showQuestionActions(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            EveAdminModels.AdminQuestionItem q,
            Runnable onMutated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        new AlertDialog.Builder(activity)
                .setTitle("Question (" + q.topic + ")")
                .setMessage(q.questionText + "\n\nA) " + q.optionA + "\nB) " + q.optionB + "\nC) " + q.optionC + "\nD) " + q.optionD + "\n\nAnswer: " + q.correctAnswer)
                .setPositiveButton("Edit", (d, w) -> showEditQuestionDialog(fragment, repo, exam, q, onMutated))
                .setNeutralButton("Delete", (d, w) -> {
                    EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, msg -> {
                        EveAdminDialogUi.showInfo(fragment, msg);
                        if (onMutated != null) onMutated.run();
                    });
                    repo.runWithAdminToken(cb, token -> {
                        repo.deleteQuestion(token, q.id);
                        repo.postSuccess(cb, "Question deleted.");
                    });
                })
                .setNegativeButton("Close", null)
                .show();
    }

    public static void showEditQuestionDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminExamItem exam,
            EveAdminModels.AdminQuestionItem existing,
            Runnable onSaved) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        LinearLayout container = EveAdminDialogUi.makeFormContainer(activity);
        EditText qInput = EveAdminDialogUi.addField(activity, container, "Question Text", existing != null ? existing.questionText : "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        EditText aInput = EveAdminDialogUi.addField(activity, container, "Option A", existing != null ? existing.optionA : "", InputType.TYPE_CLASS_TEXT);
        EditText bInput = EveAdminDialogUi.addField(activity, container, "Option B", existing != null ? existing.optionB : "", InputType.TYPE_CLASS_TEXT);
        EditText cInput = EveAdminDialogUi.addField(activity, container, "Option C", existing != null ? existing.optionC : "", InputType.TYPE_CLASS_TEXT);
        EditText dInput = EveAdminDialogUi.addField(activity, container, "Option D", existing != null ? existing.optionD : "", InputType.TYPE_CLASS_TEXT);
        EditText ansInput = EveAdminDialogUi.addField(activity, container, "Correct Answer (A, B, C or D)", existing != null ? existing.correctAnswer : "A", InputType.TYPE_CLASS_TEXT);
        EditText topicInput = EveAdminDialogUi.addField(activity, container, "Topic", existing != null ? existing.topic : exam.category, InputType.TYPE_CLASS_TEXT);
        EditText expInput = EveAdminDialogUi.addField(activity, container, "Explanation", existing != null ? existing.explanation : "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);

        new AlertDialog.Builder(activity)
                .setTitle(existing == null ? "Add Question" : "Edit Question")
                .setView(EveAdminDialogUi.wrapScroll(activity, container))
                .setPositiveButton("Save", (d, w) -> {
                    String qText = EveAdminDialogUi.text(qInput);
                    String a = EveAdminDialogUi.text(aInput);
                    String b = EveAdminDialogUi.text(bInput);
                    String c = EveAdminDialogUi.text(cInput);
                    String dOpt = EveAdminDialogUi.text(dInput);
                    String ans = EveAdminDialogUi.textOr(ansInput, "A").toUpperCase(Locale.US);
                    String topic = EveAdminDialogUi.text(topicInput);
                    String exp = EveAdminDialogUi.text(expInput);
                    if (qText.isEmpty() || a.isEmpty() || b.isEmpty() || c.isEmpty() || dOpt.isEmpty()) {
                        EveAdminDialogUi.showError(fragment, "Question and all four options are required.");
                        return;
                    }
                    EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, msg -> {
                        EveAdminDialogUi.showInfo(fragment, msg);
                        if (onSaved != null) onSaved.run();
                    });
                    repo.runWithAdminToken(cb, token -> {
                        if (existing == null) {
                            repo.createQuestion(token, exam.id, qText, a, b, c, dOpt, ans, exp, topic);
                            repo.postSuccess(cb, "Question added.");
                        } else {
                            repo.updateQuestion(token, existing.id, exam.id, qText, a, b, c, dOpt, ans, exp, topic);
                            repo.postSuccess(cb, "Question updated.");
                        }
                    });
                })
                .setNegativeButton("Cancel", null)
                .setNeutralButton("AI Format Explanation", (d, w) -> {
                    String qText = EveAdminDialogUi.text(qInput);
                    String exp = EveAdminDialogUi.text(expInput);
                    if (qText.isEmpty()) {
                        EveAdminDialogUi.showError(fragment, "Enter question text first.");
                        return;
                    }
                    EveAdminRepository.ResultCallback<String> cb = EveAdminDialogUi.callback(fragment, formatted ->
                            EveAdminDialogUi.showTextDialog(activity, "AI Formatted Explanation", formatted));
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.reformatExplanation(token, qText, exp)));
                })
                .show();
    }
}
