/*
 * Copyright (C) 2026 Eve
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.InputFilter;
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

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Telegram Student Study Hub:
 * <ul>
 *     <li>Daily IST Study Streak & editable Daily Question Goal (5..200)</li>
 *     <li>Weak Topics sorted by lowest accuracy & attempt volume</li>
 *     <li>Wrong-Answer Revision queue with EN/HI toggle flashcard dialog</li>
 *     <li>Bookmarks with Personal Notes (edit up to 500 chars, remove)</li>
 * </ul>
 */
public class EveStudyHubFragment extends BaseFragment {

    private static final int MENU_TOGGLE_LANG = 1;
    private static final int MENU_SYNC_HUB = 2;

    private static final int ID_STREAK_STATUS = 101;
    private static final int ID_EDIT_GOAL = 102;
    private static final int ID_RETRY_ALL = 103;
    private static final int BASE_WEAK_TOPIC_ID = 1000;
    private static final int BASE_WRONG_ID = 2000;
    private static final int BASE_BOOKMARK_ID = 3000;

    private UniversalRecyclerView listView;
    private SimpleActionBarMenuItem langMenuItem;

    @Nullable
    private EveExamModels.StudyHubSummary summary;
    private List<EveExamModels.BookmarkedQuestion> bookmarks = Collections.emptyList();

    private boolean preferHindi = safeIsHindiSelected();
    private boolean loadingSummary = true;
    private boolean loadingBookmarks = true;
    private String summaryError = "";
    private String bookmarksError = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reloadAll);

    private static boolean safeIsHindiSelected() {
        try {
            return LocaleController.isHindiSelected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean onFragmentCreate() {
        return super.onFragmentCreate();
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

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Study Hub",
                "Streak, Weak Topics, Revision & Notes",
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_TOGGLE_LANG) {
                            preferHindi = !preferHindi;
                            updateList();
                            showSimpleBulletin(R.raw.info, preferHindi ? "Switched to हिन्दी" : "Switched to English");
                        } else if (id == MENU_SYNC_HUB) {
                            reloadAll();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            langMenuItem = menu.addItem(MENU_TOGGLE_LANG, R.drawable.msg_translate, getResourceProvider());
            langMenuItem.setVisibility(View.GONE);
            menu.addItem(MENU_SYNC_HUB, R.drawable.msg_retry, getResourceProvider());
        }

        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void showSimpleBulletin(int rawRes, String message) {
        if (destroyed || isFragmentFinishing() || getParentLayout() == null || TextUtils.isEmpty(message)) {
            return;
        }
        BulletinFactory.of(this).createSimpleBulletin(rawRes, message).show();
    }

    private void showErrorBulletin(String message) {
        if (destroyed || isFragmentFinishing() || getParentLayout() == null || TextUtils.isEmpty(message)) {
            return;
        }
        BulletinFactory.of(this).createErrorBulletin(message).show();
    }

    private void reloadAll() {
        if (destroyed) return;
        loadingSummary = true;
        loadingBookmarks = true;
        summaryError = "";
        bookmarksError = "";
        EveExamRepository repo = EveExamRepository.getInstance();
        List<EveExamModels.BookmarkedQuestion> cachedBms = repo.getCachedBookmarks();
        if (bookmarks.isEmpty() && cachedBms != null && !cachedBms.isEmpty()) {
            bookmarks = cachedBms;
            loadingBookmarks = false;
        }
        updateList();
        repo.loadStudyHubSummary((loadedSummary, err) -> {
            if (destroyed || isFragmentFinishing()) return;
            loadingSummary = false;
            if (loadedSummary != null) {
                summary = loadedSummary;
                summaryError = "";
            } else {
                summaryError = !TextUtils.isEmpty(err) ? err : "Unable to load study stats.";
            }
            refreshLangToggleVisibility();
            updateList();
        });

        repo.loadBookmarks((loadedBookmarks, err) -> {
            if (destroyed || isFragmentFinishing()) return;
            loadingBookmarks = false;
            if (loadedBookmarks != null) {
                bookmarks = loadedBookmarks;
                bookmarksError = "";
            } else {
                bookmarksError = !TextUtils.isEmpty(err) ? err : "Unable to load bookmarks.";
            }
            refreshLangToggleVisibility();
            updateList();
        });
    }

    private void refreshLangToggleVisibility() {
        if (langMenuItem == null) return;
        boolean hasHindi = false;
        if (summary != null) {
            for (EveExamModels.StudyWrongQuestion q : summary.wrongRevisionQueue) {
                if (q.hasHindiVariant()) {
                    hasHindi = true;
                    break;
                }
            }
        }
        if (!hasHindi) {
            for (EveExamModels.BookmarkedQuestion b : bookmarks) {
                if (b.hasHindiVariant()) {
                    hasHindi = true;
                    break;
                }
            }
        }
        langMenuItem.setVisibility(hasHindi ? View.VISIBLE : View.GONE);
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (items == null) return;
        EveAdminUiChrome.addTopSpace(items);

        // 1. Daily Streak & Goal
        items.add(UItem.asHeader("Daily Study Streak & Goal"));
        if (loadingSummary && summary == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (summary == null) {
            items.add(UItem.asButton(ID_RETRY_ALL, R.drawable.msg_retry, "Retry Loading Study Hub"));
            if (!TextUtils.isEmpty(summaryError)) {
                items.add(UItem.asShadow(summaryError));
            }
        } else {
            String streakTitle = summary.dailyStreak > 0
                    ? ("Streak: " + summary.dailyStreak + (summary.dailyStreak == 1 ? " day" : " days"))
                    : "Start Your Study Streak Today";
            String streakSub = String.format(
                    Locale.US,
                    "Today: %d / %d questions answered • Longest: %d %s",
                    summary.todayQuestionsAnswered,
                    summary.dailyQuestionGoal,
                    summary.longestStreak,
                    summary.longestStreak == 1 ? "day" : "days");
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_STREAK_STATUS,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_recent,
                    streakTitle,
                    streakSub,
                    summary.goalProgressPercent() + "%"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EDIT_GOAL,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_edit,
                    "Daily Question Goal",
                    "Tap to set daily target (5–200 questions)",
                    summary.dailyQuestionGoal + "/day"));
        }
        items.add(UItem.asShadow("Consecutive IST days with at least 1 submitted attempt grow your streak."));

        // 2. Weak Topics
        items.add(UItem.asHeader("Weak Topics"));
        List<EveExamModels.StudyTopicStat> weakTopics = summary != null && summary.weakTopics != null
                ? summary.weakTopics : Collections.emptyList();
        if (loadingSummary && summary == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (weakTopics.isEmpty()) {
            items.add(UItem.asShadow("Complete a mock test to see topic-wise accuracy ranked weakest first."));
        } else {
            for (int i = 0; i < weakTopics.size(); i++) {
                EveExamModels.StudyTopicStat t = weakTopics.get(i);
                if (t == null) continue;
                IconBackgroundColors color = t.accuracyPercent < 40
                        ? IconBackgroundColors.RED
                        : (t.accuracyPercent < 70 ? IconBackgroundColors.ORANGE : IconBackgroundColors.GREEN);
                String topicTitle = !TextUtils.isEmpty(t.topic) ? t.topic : "Topic";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_WEAK_TOPIC_ID + i,
                        color.top, color.bottom,
                        R.drawable.msg_stats,
                        topicTitle,
                        t.correctCount + " / " + t.attemptedCount + " correct • " + t.wrongCount + " wrong",
                        t.accuracyPercent + "%"));
            }
            items.add(UItem.asShadow("Sorted from lowest accuracy so you can focus revision where it counts most."));
        }

        // 3. Wrong-Answer Revision
        List<EveExamModels.StudyWrongQuestion> wrongQueue = summary != null && summary.wrongRevisionQueue != null
                ? summary.wrongRevisionQueue : Collections.emptyList();
        items.add(UItem.asHeader("Wrong-Answer Revision (" + wrongQueue.size() + ")"));
        if (loadingSummary && summary == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (wrongQueue.isEmpty()) {
            items.add(UItem.asShadow("No recent wrong answers pending revision."));
        } else {
            for (int i = 0; i < wrongQueue.size(); i++) {
                EveExamModels.StudyWrongQuestion q = wrongQueue.get(i);
                if (q == null) continue;
                String rawText = EveAnimatedEmojiHelper.stripMarkupToPlainText(q.getLocalizedQuestion(preferHindi));
                String title = TextUtils.isEmpty(rawText) ? "Submitted Question" : rawText;
                StringBuilder sub = new StringBuilder();
                if (!TextUtils.isEmpty(q.topic)) sub.append(q.topic).append(" • ");
                if (!TextUtils.isEmpty(q.examName)) sub.append(q.examName).append(" • ");
                sub.append("Picked ").append(TextUtils.isEmpty(q.selected) ? "-" : q.selected)
                        .append(" • Ans ").append(TextUtils.isEmpty(q.correct) ? "-" : q.correct);
                String badge = q.isPyq && q.pyqYear > 0 ? ("PYQ " + q.pyqYear) : "Revise";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_WRONG_ID + i,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_report,
                        title,
                        sub.toString(),
                        badge));
            }
            items.add(UItem.asShadow("Tap any item to review the question, correct answer & full explanation."));
        }

        // 4. Bookmarks & Personal Notes
        List<EveExamModels.BookmarkedQuestion> safeBookmarks = bookmarks != null ? bookmarks : Collections.emptyList();
        items.add(UItem.asHeader("Bookmarks & Personal Notes (" + safeBookmarks.size() + ")"));
        if (loadingBookmarks && safeBookmarks.isEmpty()) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (!TextUtils.isEmpty(bookmarksError) && safeBookmarks.isEmpty()) {
            items.add(UItem.asShadow(bookmarksError));
        } else if (safeBookmarks.isEmpty()) {
            items.add(UItem.asShadow("Bookmark questions during practice or review to add personal revision notes."));
        } else {
            for (int i = 0; i < safeBookmarks.size(); i++) {
                EveExamModels.BookmarkedQuestion b = safeBookmarks.get(i);
                if (b == null) continue;
                String qTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.getLocalizedQuestion(preferHindi));
                if (TextUtils.isEmpty(qTitle)) qTitle = "Question #" + b.questionNumber;
                String note = b.personalNote != null ? b.personalNote.trim() : "";
                String sub;
                if (!note.isEmpty()) {
                    sub = "Note: " + note;
                } else if (!TextUtils.isEmpty(b.topic)) {
                    sub = b.topic + (!TextUtils.isEmpty(b.examName) ? " • " + b.examName : "");
                } else {
                    sub = !TextUtils.isEmpty(b.examName) ? b.examName : "Tap to view or add personal note";
                }
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_BOOKMARK_ID + i,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_view_file,
                        qTitle,
                        sub,
                        note.isEmpty() ? null : "Note"));
            }
            items.add(UItem.asShadow("Tap any bookmarked question to view details, edit your note, or remove it."));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || destroyed || isFragmentFinishing()) {
            return;
        }
        if (item.id == ID_RETRY_ALL || item.id == ID_STREAK_STATUS) {
            reloadAll();
            return;
        }
        if (item.id == ID_EDIT_GOAL) {
            openEditDailyGoalDialog();
            return;
        }
        if (item.id >= BASE_WEAK_TOPIC_ID && item.id < BASE_WRONG_ID) {
            int idx = item.id - BASE_WEAK_TOPIC_ID;
            if (summary != null && summary.weakTopics != null && idx >= 0 && idx < summary.weakTopics.size()) {
                EveExamModels.StudyTopicStat t = summary.weakTopics.get(idx);
                if (t != null) {
                    showSimpleBulletin(R.raw.info, t.topic + ": " + t.accuracyPercent + "% (" + t.correctCount + "/" + t.attemptedCount + ")");
                }
            }
            return;
        }
        if (item.id >= BASE_WRONG_ID && item.id < BASE_BOOKMARK_ID) {
            int idx = item.id - BASE_WRONG_ID;
            if (summary != null && summary.wrongRevisionQueue != null && idx >= 0 && idx < summary.wrongRevisionQueue.size()) {
                EveExamModels.StudyWrongQuestion q = summary.wrongRevisionQueue.get(idx);
                if (q != null) {
                    openWrongRevisionDialog(q, preferHindi);
                }
            }
            return;
        }
        if (item.id >= BASE_BOOKMARK_ID) {
            int idx = item.id - BASE_BOOKMARK_ID;
            if (bookmarks != null && idx >= 0 && idx < bookmarks.size()) {
                EveExamModels.BookmarkedQuestion b = bookmarks.get(idx);
                if (b != null) {
                    openBookmarkActions(b, view);
                }
            }
        }
    }

    private void openEditDailyGoalDialog() {
        if (destroyed || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(12), dp(20), dp(8));

        EditTextBoldCursor input = new EditTextBoldCursor(ctx);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        input.setHint("5 to 200 questions per day");
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3)});
        if (summary != null) {
            input.setText(String.valueOf(summary.dailyQuestionGoal));
            input.setSelection(input.getText().length());
        }
        container.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42));

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx, rp);
        builder.setTitle("Daily Question Goal");
        builder.setMessage("Choose how many questions you aim to solve daily (5–200).");
        builder.setView(container);
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.setPositiveButton("Save", null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int parsed = -1;
            try {
                CharSequence cs = input.getText();
                parsed = Integer.parseInt(cs != null ? cs.toString().trim() : "");
            } catch (NumberFormatException ignored) {
            }
            if (parsed < 5 || parsed > 200) {
                showErrorBulletin("Enter a goal between 5 and 200.");
                return;
            }
            int finalGoal = parsed;
            dialog.dismiss();
            EveExamRepository.getInstance().updateDailyStudyGoal(finalGoal, (saved, err) -> {
                if (destroyed || isFragmentFinishing()) return;
                if (saved == null) {
                    showErrorBulletin(!TextUtils.isEmpty(err) ? err : "Failed to save goal.");
                    return;
                }
                if (summary != null) {
                    summary = summary.withDailyGoal(saved);
                    updateList();
                }
                showSimpleBulletin(R.raw.contact_check, "Daily goal set to " + saved + " questions");
            });
        }));
        showDialog(dialog);
    }

    private void openWrongRevisionDialog(@NonNull EveExamModels.StudyWrongQuestion q, boolean useHindi) {
        if (destroyed || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();

        ScrollView scroll = new ScrollView(ctx);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(8));
        scroll.addView(box);

        TextView body = EveAnimatedEmojiHelper.createEmojiTextView(ctx);
        body.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        body.setLineSpacing(dp(3), 1f);
        body.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));

        StringBuilder sb = new StringBuilder();
        if (!q.topic.isEmpty()) {
            sb.append(q.topic);
            if (q.isPyq && q.pyqYear > 0) sb.append(" • PYQ ").append(q.pyqYear);
            sb.append("\n\n");
        }
        sb.append(q.getLocalizedQuestion(useHindi)).append("\n\n");
        String pickedTxt = q.getLocalizedSelectedText(useHindi);
        String correctTxt = q.getLocalizedCorrectText(useHindi);
        sb.append("Your Answer: ").append(q.selected.isEmpty() ? "-" : q.selected);
        if (!pickedTxt.isEmpty()) sb.append(" — ").append(pickedTxt);
        sb.append("\nCorrect Answer: ").append(q.correct);
        if (!correctTxt.isEmpty()) sb.append(" — ").append(correctTxt);
        String exp = q.getLocalizedExplanation(useHindi);
        if (!exp.trim().isEmpty()) {
            sb.append("\n\nExplanation:\n").append(exp);
        }
        EveAnimatedEmojiHelper.bindText(body, sb.toString());
        box.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx, rp);
        builder.setTitle("Revision Flashcard");
        builder.setView(scroll);
        if (q.hasHindiVariant()) {
            builder.setNeutralButton(useHindi ? "English" : "हिन्दी", (d, w) -> openWrongRevisionDialog(q, !useHindi));
        }
        builder.setPositiveButton(LocaleController.getString(R.string.Close), null);
        showDialog(builder.create());
    }

    private void openBookmarkActions(@NonNull EveExamModels.BookmarkedQuestion b, @Nullable View anchor) {
        if (destroyed || getParentActivity() == null) return;
        if (anchor != null) {
            ItemOptions.makeOptions(this, anchor)
                    .add(R.drawable.msg_view_file, "View Question", () -> openBookmarkDetailDialog(b, preferHindi))
                    .add(R.drawable.msg_edit, b.personalNote.trim().isEmpty() ? "Add Personal Note" : "Edit Personal Note", () -> openEditBookmarkNoteDialog(b))
                    .add(R.drawable.msg_delete, "Remove Bookmark", true, () -> confirmRemoveBookmark(b))
                    .setDimAlpha(0x55)
                    .setGravity(Gravity.LEFT)
                    .show();
        } else {
            openBookmarkDetailDialog(b, preferHindi);
        }
    }

    private void openBookmarkDetailDialog(@NonNull EveExamModels.BookmarkedQuestion b, boolean useHindi) {
        if (destroyed || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();

        ScrollView scroll = new ScrollView(ctx);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(8));
        scroll.addView(box);

        TextView body = EveAnimatedEmojiHelper.createEmojiTextView(ctx);
        body.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        body.setLineSpacing(dp(3), 1f);
        body.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));

        StringBuilder sb = new StringBuilder();
        sb.append(b.getLocalizedQuestion(useHindi)).append("\n");
        if (!b.correctAnswer.trim().isEmpty()) {
            sb.append("\nCorrect Answer: ").append(b.correctAnswer.trim());
        }
        String exp = b.getLocalizedExplanation(useHindi);
        if (!exp.trim().isEmpty()) {
            sb.append("\n\nExplanation:\n").append(exp);
        }
        if (!b.personalNote.trim().isEmpty()) {
            sb.append("\n\nPersonal Note:\n").append(b.personalNote.trim());
        }
        EveAnimatedEmojiHelper.bindText(body, sb.toString());
        box.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx, rp);
        builder.setTitle("Bookmarked Question");
        builder.setView(scroll);
        if (b.hasHindiVariant()) {
            builder.setNeutralButton(useHindi ? "English" : "हिन्दी", (d, w) -> openBookmarkDetailDialog(b, !useHindi));
        }
        builder.setNegativeButton("Edit Note", (d, w) -> openEditBookmarkNoteDialog(b));
        builder.setPositiveButton(LocaleController.getString(R.string.Close), null);
        showDialog(builder.create());
    }

    private void openEditBookmarkNoteDialog(@NonNull EveExamModels.BookmarkedQuestion b) {
        if (destroyed || getParentActivity() == null) return;
        Context ctx = getParentActivity();
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(12), dp(20), dp(8));

        EditTextBoldCursor input = new EditTextBoldCursor(ctx);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setSingleLine(false);
        input.setMaxLines(5);
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        input.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        input.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        input.setHint("Personal revision note (up to 500 chars)");
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(500)});
        if (!b.personalNote.isEmpty()) {
            input.setText(b.personalNote);
            input.setSelection(input.getText().length());
        }
        container.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx, rp);
        builder.setTitle("Personal Note");
        builder.setMessage("Saved privately to your EVE cloud account.");
        builder.setView(container);
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.setPositiveButton("Save Note", (d, w) -> {
            CharSequence cs = input.getText();
            String noteText = cs != null ? cs.toString().trim() : "";
            if (noteText.length() > 500) {
                showErrorBulletin("Note must be 500 characters or less.");
                return;
            }
            EveExamRepository.getInstance().updateBookmarkNote(b.questionId, noteText, (savedNote, err) -> {
                if (destroyed || isFragmentFinishing()) return;
                if (savedNote == null) {
                    showErrorBulletin(!TextUtils.isEmpty(err) ? err : "Failed to save note.");
                    return;
                }
                List<EveExamModels.BookmarkedQuestion> next = new ArrayList<>(bookmarks.size());
                long now = System.currentTimeMillis();
                for (EveExamModels.BookmarkedQuestion cur : bookmarks) {
                    if (cur.questionId.equals(b.questionId)) {
                        next.add(cur.withPersonalNote(savedNote, now));
                    } else {
                        next.add(cur);
                    }
                }
                bookmarks = next;
                updateList();
                showSimpleBulletin(R.raw.contact_check, savedNote.isEmpty() ? "Personal note cleared" : "Personal note saved");
            });
        });
        showDialog(builder.create());
    }

    private void confirmRemoveBookmark(@NonNull EveExamModels.BookmarkedQuestion b) {
        if (destroyed || getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("Remove Bookmark");
        builder.setMessage("Remove this question and any personal note from your bookmarks?");
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.setPositiveButton("Remove", (d, w) -> {
            EveExamRepository.getInstance().removeBookmark(b.questionId, (ok, err) -> {
                if (destroyed || isFragmentFinishing()) return;
                if (ok == null || !ok) {
                    showErrorBulletin(!TextUtils.isEmpty(err) ? err : "Failed to remove bookmark.");
                    return;
                }
                List<EveExamModels.BookmarkedQuestion> next = new ArrayList<>(bookmarks.size());
                for (EveExamModels.BookmarkedQuestion cur : bookmarks) {
                    if (!cur.questionId.equals(b.questionId)) {
                        next.add(cur);
                    }
                }
                bookmarks = next;
                updateList();
                showSimpleBulletin(R.raw.info, "Bookmark removed");
            });
        });
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }
}
