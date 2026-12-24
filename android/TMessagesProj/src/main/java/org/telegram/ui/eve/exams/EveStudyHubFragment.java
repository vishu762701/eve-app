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

import android.app.Activity;
import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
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
import org.telegram.ui.eve.notifications.EveStudentNotificationsFragment;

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
    private static final int MENU_INBOX = 3;

    private static final int TAB_MISTAKES = 0;
    private static final int TAB_BOOKMARKS = 1;
    private static final int TABS_BAR_HEIGHT_DP = EveAdminUiChrome.TABS_BAR_HEIGHT_DP;

    private static final int ID_STREAK_STATUS = 101;
    private static final int ID_EDIT_GOAL = 102;
    private static final int ID_RETRY_ALL = 103;
    private static final int ID_MISTAKE_PRACTICE_CTA = 110;
    private static final int ID_MISTAKE_FILTERS = 111;
    private static final int ID_MISTAKE_MASTERED_TOGGLE = 112;
    private static final int ID_MISTAKE_RETRY = 113;
    private static final int BASE_WEAK_TOPIC_ID = 1000;
    private static final int BASE_WRONG_ID = 2000;
    private static final int BASE_BOOKMARK_ID = 3000;
    private static final int BASE_MISTAKE_ID = 4000;

    private UniversalRecyclerView listView;
    @Nullable private EveAdminUiChrome.PagerTabs pagerTabs;
    private SimpleActionBarMenuItem langMenuItem;

    private int currentTab = TAB_MISTAKES;
    @Nullable
    private EveExamModels.MistakeNotebookData mistakeData;
    private String selectedMistakeExamId = "";
    private String selectedMistakeTopic = "";
    private boolean includeMastered = false;
    private boolean loadingMistakes = true;
    private String mistakesError = "";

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
        return null;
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
                "Mistake Notebook & Bookmarks",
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
                        } else if (id == MENU_INBOX) {
                            EveAdminUiChrome.safePresentFragment(EveStudyHubFragment.this, new EveStudentNotificationsFragment());
                        }
                    }
                },
                () -> {
                    if (pagerTabs != null) {
                        pagerTabs.updateColors();
                    }
                }
        );
        pagerTabs = EveAdminUiChrome.attachViewPagerTabs(
                this,
                context,
                chrome,
                simpleActionBar,
                getResourceProvider(),
                true,
                Theme.key_windowBackgroundGray,
                new String[] { "Mistake Notebook", "Bookmarks" },
                currentTab,
                this::fillTabItems,
                (tabIdx, item, view, pos, x, y) -> {
                    currentTab = tabIdx;
                    listView = pagerTabs.getActiveListView();
                    onClick(item, view, pos, x, y);
                },
                null,
                page -> {
                    if (page != null && (page == TAB_MISTAKES || page == TAB_BOOKMARKS)) {
                        currentTab = page;
                        listView = pagerTabs.getActiveListView();
                        updateEmptyStates();
                    }
                }
        );
        listView = pagerTabs.getActiveListView();

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            langMenuItem = menu.addItem(MENU_TOGGLE_LANG, R.drawable.msg_translate, getResourceProvider());
            langMenuItem.setVisibility(View.GONE);
            SimpleActionBarMenuItem inboxItem = menu.addItem(MENU_INBOX, R.drawable.msg_notifications, getResourceProvider());
            inboxItem.setContentDescription("Notifications Inbox");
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
        loadingMistakes = true;
        loadingSummary = true;
        loadingBookmarks = true;
        mistakesError = "";
        summaryError = "";
        bookmarksError = "";
        EveExamRepository repo = EveExamRepository.getInstance();
        List<EveExamModels.BookmarkedQuestion> cachedBms = repo.getCachedBookmarks();
        if (bookmarks.isEmpty() && cachedBms != null && !cachedBms.isEmpty()) {
            bookmarks = cachedBms;
            loadingBookmarks = false;
        }
        updateList();
        reloadMistakes();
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

    private void reloadMistakes() {
        if (destroyed) return;
        loadingMistakes = true;
        mistakesError = "";
        String examArg = TextUtils.isEmpty(selectedMistakeExamId) ? null : selectedMistakeExamId;
        String topicArg = TextUtils.isEmpty(selectedMistakeTopic) ? null : selectedMistakeTopic;
        EveExamRepository.getInstance().loadMistakeNotebook(examArg, topicArg, includeMastered, (data, err) -> {
            if (destroyed || isFragmentFinishing()) return;
            loadingMistakes = false;
            if (data != null) {
                mistakeData = data;
                mistakesError = "";
            } else {
                mistakesError = !TextUtils.isEmpty(err) ? err : "Unable to load mistakes.";
            }
            refreshLangToggleVisibility();
            updateList();
        });
    }

    private void refreshLangToggleVisibility() {
        if (langMenuItem == null) return;
        boolean hasHindi = false;
        if (mistakeData != null && mistakeData.items != null) {
            for (EveExamModels.MistakeItem m : mistakeData.items) {
                if (m != null && m.hasHindiVariant()) {
                    hasHindi = true;
                    break;
                }
            }
        }
        if (!hasHindi && summary != null) {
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
        if (pagerTabs != null) {
            listView = pagerTabs.getActiveListView();
            pagerTabs.updateAll(EveAdminUiChrome.shouldAnimateListUpdates(this));
            updateEmptyStates();
        }
    }

    private void updateEmptyStates() {
        if (pagerTabs == null) return;
        List<EveExamModels.MistakeItem> mItems = mistakeData != null && mistakeData.items != null
                ? mistakeData.items : Collections.emptyList();
        int masteredCnt = mistakeData != null ? mistakeData.masteredCount : 0;
        if (!loadingMistakes && TextUtils.isEmpty(mistakesError) && mItems.isEmpty() && masteredCnt == 0) {
            pagerTabs.showEmptyState(
                    TAB_MISTAKES,
                    "No Mistakes Yet",
                    "Wrong or skipped questions from mock tests appear here for focused revision.",
                    org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    null,
                    null);
        } else {
            pagerTabs.hideEmptyState(TAB_MISTAKES);
        }
        if (!loadingBookmarks && TextUtils.isEmpty(bookmarksError) && bookmarks.isEmpty()) {
            pagerTabs.showEmptyState(
                    TAB_BOOKMARKS,
                    "No Bookmarks Yet",
                    "Bookmark any tricky question during review to revise it here anytime.",
                    org.telegram.ui.Components.StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    null,
                    null);
        } else {
            pagerTabs.hideEmptyState(TAB_BOOKMARKS);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        fillTabItems(currentTab, items, adapter);
    }

    private void fillTabItems(int tabIndex, ArrayList<UItem> items, UniversalAdapter adapter) {
        if (items == null) return;
        items.add(UItem.asSpace(dp(8)));
        if (tabIndex == TAB_MISTAKES) {
            fillMistakeNotebookTab(items);
        } else {
            fillBookmarksTab(items);
        }
    }

    private void fillMistakeNotebookTab(ArrayList<UItem> items) {
        List<EveExamModels.MistakeItem> mItems = mistakeData != null && mistakeData.items != null
                ? mistakeData.items : Collections.emptyList();
        int totalUnmastered = mistakeData != null ? mistakeData.totalMistakes : mItems.size();
        int masteredCnt = mistakeData != null ? mistakeData.masteredCount : 0;

        items.add(UItem.asHeader("Mistake Notebook (" + totalUnmastered + ")"));

        // 1-Tap "Practice My Mistakes" CTA
        if (!mItems.isEmpty() || loadingMistakes) {
            int drillableCount = 0;
            for (EveExamModels.MistakeItem m : mItems) {
                if (m != null && m.hasOptions() && (!m.mastered || includeMastered)) {
                    drillableCount++;
                }
            }
            if (drillableCount > 0) {
                int cap = Math.min(25, drillableCount);
                items.add(SettingsActivity.SettingCell.Factory.of(
                        ID_MISTAKE_PRACTICE_CTA,
                        IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                        R.drawable.eve_ic_fluent_retake,
                        "Practice My Mistakes (" + cap + ")",
                        "Focused mini-drill \u2022 Auto-marks newly correct as mastered",
                        "Start"));
            }
        }

        // Exam & Topic filter chips
        if (mistakeData != null && (!mistakeData.exams.isEmpty() || !mistakeData.topics.isEmpty())) {
            final EveExamModels.MistakeNotebookData snap = mistakeData;
            final String curExam = selectedMistakeExamId;
            final String curTopic = selectedMistakeTopic;
            View filterStrip = buildMistakeFilterStrip(snap, curExam, curTopic);
            if (filterStrip != null) {
                items.add(UItem.asCustom(ID_MISTAKE_FILTERS, filterStrip));
            }
        }

        if (masteredCnt > 0 || includeMastered) {
            items.add(UItem.asButton(
                    ID_MISTAKE_MASTERED_TOGGLE,
                    includeMastered ? R.drawable.msg_list : R.drawable.msg_select,
                    includeMastered
                            ? ("Showing Mastered (" + masteredCnt + ") \u2022 Tap to Hide")
                            : ("Mastered: " + masteredCnt + " \u2022 Tap to Show")));
        }

        if (loadingMistakes && mistakeData == null) {
            items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
        } else if (!TextUtils.isEmpty(mistakesError) && mItems.isEmpty()) {
            items.add(UItem.asButton(ID_MISTAKE_RETRY, R.drawable.msg_retry, "Retry Loading Mistakes"));
            items.add(UItem.asShadow(mistakesError));
        } else if (mItems.isEmpty()) {
            items.add(UItem.asShadow(
                    masteredCnt > 0 && !includeMastered
                            ? "All mistakes mastered! Great work \u2014 tap above to review mastered items."
                            : "Wrong or skipped questions from mock tests automatically appear here for focused revision."));
        } else {
            for (int i = 0; i < mItems.size(); i++) {
                EveExamModels.MistakeItem m = mItems.get(i);
                if (m == null) continue;
                String rawQ = preferHindi && !m.questionTextHi.trim().isEmpty() ? m.questionTextHi : m.questionText;
                String title = EveAnimatedEmojiHelper.stripMarkupToPlainText(rawQ);
                if (TextUtils.isEmpty(title)) title = "Question";
                StringBuilder sub = new StringBuilder();
                if (!TextUtils.isEmpty(m.topic)) sub.append(m.topic).append(" \u2022 ");
                String shortExam = m.examName.split("\u2022")[0].trim();
                if (!TextUtils.isEmpty(shortExam)) sub.append(shortExam).append(" \u2022 ");
                sub.append(m.isSkipped() ? "Skipped" : ("Missed " + m.timesMissed + "x"));
                IconBackgroundColors color = m.mastered
                        ? IconBackgroundColors.GREEN
                        : (m.isSkipped() ? IconBackgroundColors.ORANGE : IconBackgroundColors.RED);
                String badge = m.mastered ? "Mastered" : (m.timesMissed > 1 ? (m.timesMissed + "x") : "Revise");
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_MISTAKE_ID + i,
                        color.top, color.bottom,
                        m.mastered ? R.drawable.eve_ic_fluent_review : R.drawable.eve_ic_fluent_flag,
                        title,
                        sub.toString(),
                        badge));
            }
            items.add(UItem.asShadow("Tap any mistake to inspect explanation or mark it mastered."));
        }
    }

    @Nullable
    private View buildMistakeFilterStrip(
            EveExamModels.MistakeNotebookData data,
            String curExam,
            String curTopic) {
        Context ctx = getParentActivity();
        if (ctx == null) return null;
        Theme.ResourcesProvider rp = getResourceProvider();
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int btnText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int cardBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);

        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(cardBg);
        wrap.setPadding(dp(12), dp(8), dp(12), dp(8));

        if (!data.exams.isEmpty()) {
            HorizontalScrollView examScroll = new HorizontalScrollView(ctx);
            examScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout examRow = new LinearLayout(ctx);
            examRow.setOrientation(LinearLayout.HORIZONTAL);
            examScroll.addView(examRow);

            addFilterChip(examRow, "All Exams", TextUtils.isEmpty(curExam), accent, btnText, grayBg, black, () -> {
                selectedMistakeExamId = "";
                selectedMistakeTopic = "";
                reloadMistakes();
            });
            for (EveExamModels.MistakeFacetExam e : data.exams) {
                boolean active = e.examId.equals(curExam);
                addFilterChip(examRow, e.examName + " (" + e.count + ")", active, accent, btnText, grayBg, black, () -> {
                    selectedMistakeExamId = active ? "" : e.examId;
                    selectedMistakeTopic = "";
                    reloadMistakes();
                });
            }
            wrap.addView(examScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        if (!TextUtils.isEmpty(curExam) && !data.topics.isEmpty()) {
            HorizontalScrollView topicScroll = new HorizontalScrollView(ctx);
            topicScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout topicRow = new LinearLayout(ctx);
            topicRow.setOrientation(LinearLayout.HORIZONTAL);
            topicScroll.addView(topicRow);

            addFilterChip(topicRow, "All Topics", TextUtils.isEmpty(curTopic), accent, btnText, grayBg, black, () -> {
                selectedMistakeTopic = "";
                reloadMistakes();
            });
            for (EveExamModels.MistakeFacetTopic t : data.topics) {
                boolean active = t.topic.equalsIgnoreCase(curTopic);
                addFilterChip(topicRow, t.topic + " (" + t.count + ")", active, accent, btnText, grayBg, black, () -> {
                    selectedMistakeTopic = active ? "" : t.topic;
                    reloadMistakes();
                });
            }
            wrap.addView(topicScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }
        return wrap;
    }

    private static void addFilterChip(
            LinearLayout row,
            String label,
            boolean active,
            int accent,
            int btnText,
            int grayBg,
            int black,
            Runnable onClick) {
        Context ctx = row.getContext();
        TextView chip = new TextView(ctx);
        chip.setText(label);
        chip.setSingleLine(true);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        chip.setTypeface(AndroidUtilities.bold());
        chip.setPadding(dp(12), dp(7), dp(12), dp(7));
        chip.setBackground(Theme.createRoundRectDrawable(dp(8), active ? accent : grayBg));
        chip.setTextColor(active ? btnText : black);
        chip.setOnClickListener(v -> onClick.run());
        row.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
    }

    private void startFilteredMistakeDrill() {
        if (destroyed || mistakeData == null || mistakeData.items == null) return;
        List<EveExamModels.MistakeDrillItem> drillList = new ArrayList<>();
        int num = 1;
        for (EveExamModels.MistakeItem m : mistakeData.items) {
            if (m != null && m.hasOptions() && (!m.mastered || includeMastered)) {
                drillList.add(m.toDrillItem(num++));
                if (drillList.size() >= 25) break;
            }
        }
        if (drillList.isEmpty()) {
            showErrorBulletin("No drillable mistakes found for this filter.");
            return;
        }
        String title = !TextUtils.isEmpty(selectedMistakeTopic)
                ? selectedMistakeTopic
                : (!TextUtils.isEmpty(selectedMistakeExamId) ? "Filtered Mistakes" : "My Mistakes");
        EveAdminUiChrome.safePresentFragment(this, EveTestPlayerFragment.forMistakeDrill(drillList, title, preferHindi));
    }

    private void openMistakeDetailDialog(@NonNull EveExamModels.MistakeItem m) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        String qText = preferHindi && !m.questionTextHi.trim().isEmpty() ? m.questionTextHi : m.questionText;
        String pickedText = preferHindi && !m.selectedTextHi.trim().isEmpty() ? m.selectedTextHi : m.selectedText;
        String corrText = preferHindi && !m.correctTextHi.trim().isEmpty() ? m.correctTextHi : m.correctText;
        String expText = preferHindi && !m.explanationHi.trim().isEmpty() ? m.explanationHi : m.explanation;

        StringBuilder msg = new StringBuilder();
        msg.append(qText).append("\n\n");
        msg.append("Your answer: ").append(m.isSkipped() ? "Skipped" : (m.selected + (TextUtils.isEmpty(pickedText) ? "" : " \u2014 " + pickedText))).append("\n");
        msg.append("Correct answer: ").append(m.correct).append(TextUtils.isEmpty(corrText) ? "" : " \u2014 " + corrText).append("\n\n");
        if (m.explanationsLocked) {
            msg.append("Explanation: Locked (EVE Premium)");
        } else if (!TextUtils.isEmpty(expText)) {
            msg.append("Explanation:\n").append(expText);
        } else {
            msg.append("No explanation recorded.");
        }

        boolean nextMastered = !m.mastered;
        AlertDialog.Builder b = new AlertDialog.Builder(act, rp);
        b.setTitle(!TextUtils.isEmpty(m.topic) ? m.topic : "Mistake Review");
        b.setMessage(msg.toString());
        b.setPositiveButton(nextMastered ? "Mark Mastered" : "Move to Mistakes", (d, w) -> {
            EveExamRepository.getInstance().setMistakesMastered(
                    Collections.singletonList(m.questionId), nextMastered, "manual", (ok, err) -> {
                        if (destroyed || isFragmentFinishing()) return;
                        if (Boolean.TRUE.equals(ok)) {
                            showSimpleBulletin(R.raw.contact_check, nextMastered ? "Marked as mastered" : "Moved back to mistakes");
                            reloadMistakes();
                        } else {
                            showErrorBulletin(!TextUtils.isEmpty(err) ? err : "Could not update mastery.");
                        }
                    });
        });
        b.setNegativeButton(LocaleController.getString(R.string.Close), null);
        showDialog(b.create());
    }

    private void fillBookmarksTab(ArrayList<UItem> items) {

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
                    R.drawable.filled_fire,
                    streakTitle,
                    streakSub,
                    summary.goalProgressPercent() + "%"));
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_EDIT_GOAL,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.eve_ic_fluent_target,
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
                        R.drawable.eve_ic_fluent_overview,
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
                        R.drawable.eve_ic_fluent_flag,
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
                        R.drawable.eve_ic_fluent_bookmark,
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
        if (item.id == ID_MISTAKE_PRACTICE_CTA) {
            startFilteredMistakeDrill();
            return;
        }
        if (item.id == ID_MISTAKE_MASTERED_TOGGLE) {
            includeMastered = !includeMastered;
            reloadMistakes();
            return;
        }
        if (item.id == ID_MISTAKE_RETRY) {
            reloadMistakes();
            return;
        }
        if (item.id >= BASE_MISTAKE_ID) {
            int idx = item.id - BASE_MISTAKE_ID;
            if (mistakeData != null && mistakeData.items != null && idx >= 0 && idx < mistakeData.items.size()) {
                EveExamModels.MistakeItem m = mistakeData.items.get(idx);
                if (m != null) {
                    openMistakeDetailDialog(m);
                }
            }
            return;
        }
        if (item.id >= BASE_BOOKMARK_ID && item.id < BASE_MISTAKE_ID) {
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
            EveAdminUiChrome.applyRoundedPopupScrim(
                    ItemOptions.makeOptions(this, anchor), listView, anchor, getResourceProvider())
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
