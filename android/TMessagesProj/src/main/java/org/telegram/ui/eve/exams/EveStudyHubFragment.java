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
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.rooms.EveVirtualPeerRegistry;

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
 *     <li>Accessible Study Groups & Channels opening directly in Telegram Chat</li>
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
    private static final int BASE_ROOM_ID = 4000;

    private UniversalRecyclerView listView;
    private SimpleActionBarMenuItem langMenuItem;

    @Nullable
    private EveExamModels.StudyHubSummary summary;
    private List<EveExamModels.BookmarkedQuestion> bookmarks = Collections.emptyList();
    private List<EveVirtualPeerRegistry.RoomDescriptor> rooms = Collections.emptyList();

    private boolean preferHindi = safeIsHindiSelected();
    private boolean loadingSummary = true;
    private boolean loadingBookmarks = true;
    private boolean loadingRooms = true;
    private String summaryError = "";
    private String bookmarksError = "";
    private String roomsError = "";
    private boolean destroyed = false;

    private static boolean safeIsHindiSelected() {
        try {
            return LocaleController.isHindiSelected();
        } catch (Throwable ignored) {
            return false;
        }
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
                            BulletinFactory.of(EveStudyHubFragment.this)
                                    .createSimpleBulletin(R.raw.info, preferHindi ? "Switched to हिन्दी" : "Switched to English")
                                    .show();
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
        reloadAll();
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private void reloadAll() {
        loadingSummary = true;
        loadingBookmarks = true;
        loadingRooms = true;
        summaryError = "";
        bookmarksError = "";
        roomsError = "";
        updateList();

        EveExamRepository repo = EveExamRepository.getInstance();
        repo.loadStudyHubSummary((loadedSummary, err) -> {
            if (destroyed) return;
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
            if (destroyed) return;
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

        repo.loadAccessibleRooms((loadedRooms, err) -> {
            if (destroyed) return;
            loadingRooms = false;
            if (loadedRooms != null) {
                rooms = loadedRooms;
                roomsError = "";
            } else {
                roomsError = !TextUtils.isEmpty(err) ? err : "Unable to load study rooms.";
            }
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
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        // 1. Daily Streak & Goal
        items.add(UItem.asHeader("Daily Study Streak & Goal"));
        if (loadingSummary && summary == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (summary == null) {
            items.add(UItem.asButton(ID_RETRY_ALL, R.drawable.msg_retry, "Retry Loading Study Hub"));
            if (!summaryError.isEmpty()) {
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
        if (loadingSummary && summary == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (summary == null || summary.weakTopics.isEmpty()) {
            items.add(UItem.asShadow("Complete a mock test to see topic-wise accuracy ranked weakest first."));
        } else {
            for (int i = 0; i < summary.weakTopics.size(); i++) {
                EveExamModels.StudyTopicStat t = summary.weakTopics.get(i);
                IconBackgroundColors color = t.accuracyPercent < 40
                        ? IconBackgroundColors.RED
                        : (t.accuracyPercent < 70 ? IconBackgroundColors.ORANGE : IconBackgroundColors.GREEN);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_WEAK_TOPIC_ID + i,
                        color.top, color.bottom,
                        R.drawable.msg_stats,
                        t.topic,
                        t.correctCount + " / " + t.attemptedCount + " correct • " + t.wrongCount + " wrong",
                        t.accuracyPercent + "%"));
            }
            items.add(UItem.asShadow("Sorted from lowest accuracy so you can focus revision where it counts most."));
        }

        // 3. Wrong-Answer Revision
        int wrongCount = summary != null ? summary.wrongRevisionQueue.size() : 0;
        items.add(UItem.asHeader("Wrong-Answer Revision (" + wrongCount + ")"));
        if (loadingSummary && summary == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (summary == null || summary.wrongRevisionQueue.isEmpty()) {
            items.add(UItem.asShadow("No recent wrong answers pending revision."));
        } else {
            for (int i = 0; i < summary.wrongRevisionQueue.size(); i++) {
                EveExamModels.StudyWrongQuestion q = summary.wrongRevisionQueue.get(i);
                String rawText = EveAnimatedEmojiHelper.stripMarkupToPlainText(q.getLocalizedQuestion(preferHindi));
                String title = rawText.isEmpty() ? "Submitted Question" : rawText;
                StringBuilder sub = new StringBuilder();
                if (!q.topic.isEmpty()) sub.append(q.topic).append(" • ");
                if (!q.examName.isEmpty()) sub.append(q.examName).append(" • ");
                sub.append("Picked ").append(q.selected.isEmpty() ? "-" : q.selected)
                        .append(" • Ans ").append(q.correct);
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
        items.add(UItem.asHeader("Bookmarks & Personal Notes (" + bookmarks.size() + ")"));
        if (loadingBookmarks && bookmarks.isEmpty()) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (!bookmarksError.isEmpty() && bookmarks.isEmpty()) {
            items.add(UItem.asShadow(bookmarksError));
        } else if (bookmarks.isEmpty()) {
            items.add(UItem.asShadow("Bookmark questions during practice or review to add personal revision notes."));
        } else {
            for (int i = 0; i < bookmarks.size(); i++) {
                EveExamModels.BookmarkedQuestion b = bookmarks.get(i);
                String qTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(b.getLocalizedQuestion(preferHindi));
                if (qTitle.isEmpty()) qTitle = "Question #" + b.questionNumber;
                String sub;
                if (!b.personalNote.trim().isEmpty()) {
                    sub = "Note: " + b.personalNote.trim();
                } else if (!b.topic.isEmpty()) {
                    sub = b.topic + (!b.examName.isEmpty() ? " • " + b.examName : "");
                } else {
                    sub = !b.examName.isEmpty() ? b.examName : "Tap to view or add personal note";
                }
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_BOOKMARK_ID + i,
                        IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                        R.drawable.msg_view_file,
                        qTitle,
                        sub,
                        b.personalNote.trim().isEmpty() ? null : "Note"));
            }
            items.add(UItem.asShadow("Tap any bookmarked question to view details, edit your note, or remove it."));
        }

        // 5. Study Groups & Channels
        items.add(UItem.asHeader("Study Groups & Channels (" + rooms.size() + ")"));
        if (loadingRooms && rooms.isEmpty()) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (!roomsError.isEmpty() && rooms.isEmpty()) {
            items.add(UItem.asShadow(roomsError));
        } else if (rooms.isEmpty()) {
            items.add(UItem.asShadow("No accessible channels or study groups found."));
        } else {
            for (int i = 0; i < rooms.size(); i++) {
                EveVirtualPeerRegistry.RoomDescriptor r = rooms.get(i);
                IconBackgroundColors bg = "channel".equals(r.roomType)
                        ? IconBackgroundColors.BLUE
                        : ("direct".equals(r.roomType) ? IconBackgroundColors.PURPLE : IconBackgroundColors.GREEN);
                int iconRes = "channel".equals(r.roomType)
                        ? R.drawable.msg_channel
                        : ("direct".equals(r.roomType) ? R.drawable.msg_secret : R.drawable.msg_groups);
                String typeLabel = "channel".equals(r.roomType) ? "Channel"
                        : ("direct".equals(r.roomType) ? "Direct" : "Study Group");
                String sub = typeLabel + " • " + r.memberCount + " members";
                String badge = r.slowModeSeconds > 0 ? (r.slowModeSeconds + "s") : null;
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_ROOM_ID + i,
                        bg.top, bg.bottom,
                        iconRes,
                        r.title,
                        sub,
                        badge));
            }
            items.add(UItem.asShadow("Tap any channel or study group to open its Telegram feed."));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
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
            if (summary != null && idx >= 0 && idx < summary.weakTopics.size()) {
                EveExamModels.StudyTopicStat t = summary.weakTopics.get(idx);
                BulletinFactory.of(this)
                        .createSimpleBulletin(R.raw.info, t.topic + ": " + t.accuracyPercent + "% (" + t.correctCount + "/" + t.attemptedCount + ")")
                        .show();
            }
            return;
        }
        if (item.id >= BASE_WRONG_ID && item.id < BASE_BOOKMARK_ID) {
            int idx = item.id - BASE_WRONG_ID;
            if (summary != null && idx >= 0 && idx < summary.wrongRevisionQueue.size()) {
                openWrongRevisionDialog(summary.wrongRevisionQueue.get(idx), preferHindi);
            }
            return;
        }
        if (item.id >= BASE_BOOKMARK_ID && item.id < BASE_ROOM_ID) {
            int idx = item.id - BASE_BOOKMARK_ID;
            if (idx >= 0 && idx < bookmarks.size()) {
                openBookmarkActions(bookmarks.get(idx), view);
            }
            return;
        }
        if (item.id >= BASE_ROOM_ID) {
            int idx = item.id - BASE_ROOM_ID;
            if (idx >= 0 && idx < rooms.size()) {
                openRoomInChat(rooms.get(idx));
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
                parsed = Integer.parseInt(input.getText().toString().trim());
            } catch (NumberFormatException ignored) {
            }
            if (parsed < 5 || parsed > 200) {
                BulletinFactory.of(this).createErrorBulletin("Enter a goal between 5 and 200.").show();
                return;
            }
            int finalGoal = parsed;
            dialog.dismiss();
            EveExamRepository.getInstance().updateDailyStudyGoal(finalGoal, (saved, err) -> {
                if (destroyed) return;
                if (saved == null) {
                    BulletinFactory.of(this).createErrorBulletin(!TextUtils.isEmpty(err) ? err : "Failed to save goal.").show();
                    return;
                }
                if (summary != null) {
                    summary = summary.withDailyGoal(saved);
                    updateList();
                }
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, "Daily goal set to " + saved + " questions").show();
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

        TextView body = new TextView(ctx);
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

        TextView body = new TextView(ctx);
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
            String noteText = input.getText().toString().trim();
            if (noteText.length() > 500) {
                BulletinFactory.of(this).createErrorBulletin("Note must be 500 characters or less.").show();
                return;
            }
            EveExamRepository.getInstance().updateBookmarkNote(b.questionId, noteText, (savedNote, err) -> {
                if (destroyed) return;
                if (savedNote == null) {
                    BulletinFactory.of(this).createErrorBulletin(!TextUtils.isEmpty(err) ? err : "Failed to save note.").show();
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
                BulletinFactory.of(this).createSimpleBulletin(R.raw.contact_check, savedNote.isEmpty() ? "Personal note cleared" : "Personal note saved").show();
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
                if (destroyed) return;
                if (ok == null || !ok) {
                    BulletinFactory.of(this).createErrorBulletin(!TextUtils.isEmpty(err) ? err : "Failed to remove bookmark.").show();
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
                BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Bookmark removed").show();
            });
        });
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }

    private void openRoomInChat(@NonNull EveVirtualPeerRegistry.RoomDescriptor room) {
        if (destroyed || getParentActivity() == null) return;
        EveVirtualPeerRegistry.registerVirtualRoom(currentAccount, room);
        presentFragment(new ChatActivity(EveVirtualPeerRegistry.buildVirtualRoomChatArgs(room)));
    }
}
