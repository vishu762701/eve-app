package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Edge-to-Edge Exam-scoped Question Bank list with Topic/PYQ/Flagged/Language filters,
 * ActionMode multi-select Bulk Delete + Bulk Topic Change, rich PYQ/Language/Flagged badges,
 * StickerEmptyView states, and 2-step Bulk Import entry.
 */
public class EveAdminQuestionsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 3;
    private static final int MENU_ADD = 2;
    private static final int MENU_IMPORT_JSON = 4;
    private static final int MENU_CLEAR_FILTERS = 5;

    private static final int ACTION_BULK_TOPIC = 9;
    private static final int ACTION_BULK_DELETE = 10;

    private static final int ID_RETRY = 101;
    private static final int ID_BULK_IMPORT_ROW = 102;
    private static final int ID_FILTER_TOPIC = 103;
    private static final int ID_FILTER_LANG = 104;
    private static final int ID_FILTER_CLEAR = 105;
    private static final int BASE_QUESTION_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminExamItem exam;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;

    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private String topicFilter = "";
    private boolean pyqOnly = false;
    private boolean flaggedOnly = false;
    private String langFilter = ""; // "", "EN", "HI", "EN+HI"

    private final List<EveAdminModels.AdminQuestionItem> allQuestions = new ArrayList<>();
    private final List<EveAdminModels.AdminQuestionItem> filteredQuestions = new ArrayList<>();
    private final List<String> distinctTopics = new ArrayList<>();
    private final HashSet<String> selectedIds = new HashSet<>();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminQuestionsFragment(EveAdminModels.AdminExamItem exam) {
        this.exam = exam;
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && exam != null && super.onFragmentCreate();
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
    public boolean onBackPressed(boolean invoked) {
        if (simpleActionBar != null && simpleActionBar.isActionModeShowed()) {
            if (invoked) clearMultiSelect();
            return false;
        }
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) {
                simpleActionBar.closeSearchField();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Question Bank",
                exam != null ? exam.examName : "",
                false,
                false,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (simpleActionBar != null && simpleActionBar.isActionModeShowed()) {
                                clearMultiSelect();
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_ADD) {
                            openQuestionEditor(null);
                        } else if (id == MENU_IMPORT_JSON) {
                            EveAdminUiChrome.safePresentFragment(
                                    EveAdminQuestionsFragment.this,
                                    new EveAdminBulkImportFragment(exam, "", EveAdminQuestionsFragment.this::reload));
                        } else if (id == MENU_CLEAR_FILTERS) {
                            clearAllFilters();
                        } else if (id == ACTION_BULK_TOPIC) {
                            promptBulkTopicChange();
                        } else if (id == ACTION_BULK_DELETE) {
                            confirmBulkDeleteQuestions();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
            actionMode.addItem(ACTION_BULK_TOPIC, R.drawable.msg_edit, getResourceProvider());
            actionMode.addItem(ACTION_BULK_DELETE, R.drawable.msg_delete, getResourceProvider());

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            searchItem = menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider())
                    .setIsSearchField(true)
                    .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                        @Override
                        public void onSearchExpand() {
                            searchQuery = "";
                            applyFilter();
                        }

                        @Override
                        public void onSearchCollapse() {
                            searchQuery = "";
                            applyFilter();
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            searchQuery = editText.getText() != null ? editText.getText().toString() : "";
                            applyFilter();
                        }
                    });
            searchItem.setSearchFieldHint("Search question, topic, or PYQ paper");
            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.addSubItem(MENU_ADD, R.drawable.msg_add, "Add Question");
            moreItem.addSubItem(MENU_IMPORT_JSON, R.drawable.msg_download, "Bulk Import (JSON / CSV)");
            moreItem.addSubItem(MENU_CLEAR_FILTERS, R.drawable.msg_retry, "Clear All Filters");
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

    private void openQuestionEditor(@Nullable EveAdminModels.AdminQuestionItem q) {
        EveAdminUiChrome.safePresentFragment(this, new EveAdminQuestionEditorFragment(exam, q, distinctTopics, this::reload));
    }

    @Override
    public void onResume() {
        super.onResume();
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        autoSync.destroy();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload() {
        if (destroyed) return;
        loading = allQuestions.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }
        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.AdminQuestionItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        allQuestions.clear();
                        distinctTopics.clear();
                        LinkedHashSet<String> topicSet = new LinkedHashSet<>();
                        if (data != null) {
                            allQuestions.addAll(data);
                            for (EveAdminModels.AdminQuestionItem q : data) {
                                if (!TextUtils.isEmpty(q.topic)) {
                                    topicSet.add(q.topic.trim());
                                }
                            }
                        }
                        distinctTopics.addAll(topicSet);
                        Collections.sort(distinctTopics, String::compareToIgnoreCase);
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load questions.";
                        EveErrorReporter.reportAsyncFailure("EveAdminQuestionsFragment", "loadQuestions", errorText, httpStatus);
                        if (!allQuestions.isEmpty()) {
                            BulletinFactory.of(EveAdminQuestionsFragment.this).createErrorBulletin(errorText).show();
                        }
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchQuestions(token, exam.id)));
    }

    private void clearAllFilters() {
        topicFilter = "";
        pyqOnly = false;
        flaggedOnly = false;
        langFilter = "";
        applyFilter();
    }

    private void cycleLanguageFilter() {
        if ("".equals(langFilter)) langFilter = "EN";
        else if ("EN".equals(langFilter)) langFilter = "HI";
        else if ("HI".equals(langFilter)) langFilter = "EN+HI";
        else langFilter = "";
        applyFilter();
    }

    private void showTopicFilterPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        List<String> options = new ArrayList<>();
        options.add("All Topics");
        options.add("(Untagged)");
        options.addAll(distinctTopics);
        int[] icons = EveAdminDialogUi.uniformIcons(options.size(), R.drawable.msg_folders);
        icons[0] = R.drawable.msg_list;
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter by Topic",
                options.toArray(new CharSequence[0]),
                icons,
                which -> {
                    if (which == 0) topicFilter = "";
                    else if (which == 1) topicFilter = "__UNTAGGED__";
                    else topicFilter = options.get(which);
                    applyFilter();
                });
    }

    private void applyFilter() {
        filteredQuestions.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AdminQuestionItem item : allQuestions) {
            if (!q.isEmpty()
                    && !item.questionText.toLowerCase(Locale.US).contains(q)
                    && !item.questionTextHi.toLowerCase(Locale.US).contains(q)
                    && !item.topic.toLowerCase(Locale.US).contains(q)
                    && !item.pyqPaper.toLowerCase(Locale.US).contains(q)) {
                continue;
            }
            if (!topicFilter.isEmpty()) {
                if ("__UNTAGGED__".equals(topicFilter)) {
                    if (!item.topic.trim().isEmpty()) continue;
                } else if (!topicFilter.equalsIgnoreCase(item.topic.trim())) {
                    continue;
                }
            }
            if (pyqOnly && !item.isPyq) continue;
            if (flaggedOnly && !item.isFlagged) continue;
            if (!langFilter.isEmpty() && !langFilter.equals(item.languageBadge())) continue;
            filteredQuestions.add(item);
        }
        if (searchItem != null) {
            searchItem.setVisibility(allQuestions.isEmpty() ? View.GONE : View.VISIBLE);
        }
        String countInfo = exam.questionCount > 0
                ? String.format(Locale.US, "%s \u2022 %d/%d Qs", exam.examName, filteredQuestions.size(), exam.questionCount)
                : String.format(Locale.US, "%s \u2022 %d Qs", exam.examName, filteredQuestions.size());
        EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, "Question Bank", countInfo);
        updateList();
    }

    private boolean hasActiveFilters() {
        return !searchQuery.trim().isEmpty()
                || !topicFilter.isEmpty()
                || pyqOnly
                || flaggedOnly
                || !langFilter.isEmpty();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && allQuestions.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Question Bank", errorText, this::reload);
            } else if (!loading && allQuestions.isEmpty()) {
                chrome.showEmptyState(
                        "No Questions Yet",
                        "Add questions manually or use Bulk Import (JSON / CSV).",
                        StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        "Add Question",
                        () -> openQuestionEditor(null));
            } else {
                chrome.hideEmptyState();
            }
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Questions",
                    errorText,
                    "Retry"));
        }

        if (loading && allQuestions.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_BULK_IMPORT_ROW,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_download,
                "Bulk Import (JSON / CSV)",
                "2-step preview & chunked upload • Bank: " + allQuestions.size() + " / " + (exam != null ? exam.questionCount : 0) + " Qs required per test",
                null));
        if (!allQuestions.isEmpty()) {
            String topicVal = TextUtils.isEmpty(topicFilter)
                    ? "All"
                    : ("__UNTAGGED__".equals(topicFilter) ? "Untagged" : topicFilter);
            String langVal = TextUtils.isEmpty(langFilter) ? "All" : langFilter;
            int modeIdx = flaggedOnly ? 2 : (pyqOnly ? 1 : 0);
            items.add(UItem.asSlideView(
                    new String[]{"All Questions", "PYQ Only", "Flagged Only"},
                    modeIdx,
                    idx -> {
                        if (idx == null || idx < 0 || idx > 2) return;
                        boolean nextPyq = idx == 1;
                        boolean nextFlagged = idx == 2;
                        if (pyqOnly != nextPyq || flaggedOnly != nextFlagged) {
                            pyqOnly = nextPyq;
                            flaggedOnly = nextFlagged;
                            applyFilter();
                        }
                    }));
            items.add(UItem.asButton(ID_FILTER_TOPIC, R.drawable.msg_folders, "Filter by Topic", topicVal));
            items.add(UItem.asButton(ID_FILTER_LANG, R.drawable.msg_translate, "Language Filter", langVal));
            if (hasActiveFilters()) {
                items.add(UItem.asButton(ID_FILTER_CLEAR, R.drawable.msg_retry, "Clear All Filters").red());
            }
        }
        items.add(UItem.asShadow(null));

        if (filteredQuestions.isEmpty()) {
            items.add(UItem.asShadow(hasActiveFilters()
                    ? "No questions match active search or filters."
                    : "No questions found for this exam. Tap Add Question or Bulk Import."));
            return;
        }

        items.add(UItem.asHeader("Questions (" + filteredQuestions.size() + ")"));
        for (int i = 0; i < filteredQuestions.size(); i++) {
            EveAdminModels.AdminQuestionItem q = filteredQuestions.get(i);
            boolean sel = selectedIds.contains(q.id);
            String rawQ = !TextUtils.isEmpty(q.questionText) ? q.questionText : q.questionTextHi;
            String title = "Q" + (i + 1) + ": " + rawQ;
            if (title.length() > 88) {
                title = title.substring(0, 85) + "...";
            }
            StringBuilder sub = new StringBuilder();
            sub.append(q.topic.isEmpty() ? "Untagged" : q.topic)
                    .append(" • ").append(q.languageBadge());
            if (q.isPyq) {
                sub.append(" • ").append(q.pyqYear > 0 ? ("PYQ " + q.pyqYear) : "PYQ");
            }
            if (q.isFlagged) {
                sub.append(" • ").append(q.flagCount > 1 ? ("Flagged (" + q.flagCount + ")") : "Flagged");
            }
            IconBackgroundColors iconBg = sel
                    ? IconBackgroundColors.BLUE
                    : (q.isFlagged ? IconBackgroundColors.RED : (q.isPyq ? IconBackgroundColors.ORANGE : IconBackgroundColors.GREEN));
            int iconRes = sel
                    ? R.drawable.ic_ab_done
                    : (q.isFlagged ? R.drawable.msg_warning : R.drawable.msg_list);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_QUESTION_ID + i,
                    iconBg.top, iconBg.bottom,
                    iconRes,
                    title,
                    sub.toString(),
                    sel ? "Selected" : (q.correctAnswer.isEmpty() ? "?" : q.correctAnswer)));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_BULK_IMPORT_ROW) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminBulkImportFragment(exam, "", this::reload));
        } else if (item.id == ID_FILTER_TOPIC) {
            showTopicFilterPicker();
        } else if (item.id == ID_FILTER_LANG) {
            cycleLanguageFilter();
        } else if (item.id == ID_FILTER_CLEAR) {
            clearAllFilters();
        } else if (item.id >= BASE_QUESTION_ID) {
            int idx = item.id - BASE_QUESTION_ID;
            if (idx >= 0 && idx < filteredQuestions.size()) {
                EveAdminModels.AdminQuestionItem q = filteredQuestions.get(idx);
                if (!selectedIds.isEmpty()) {
                    EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, q.id);
                    updateList();
                } else {
                    openQuestionEditor(q);
                }
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return false;
        int idx = item.id - BASE_QUESTION_ID;
        if (idx < 0 || idx >= filteredQuestions.size()) return false;
        EveAdminUiChrome.toggleMultiSelection(simpleActionBar, selectedIds, filteredQuestions.get(idx).id);
        updateList();
        return true;
    }

    private void clearMultiSelect() {
        selectedIds.clear();
        EveAdminUiChrome.syncActionModeCount(simpleActionBar, selectedIds);
        updateList();
    }

    private void promptBulkTopicChange() {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final List<String> ids = new ArrayList<>(selectedIds);

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(10), dp(22), dp(8));

        EditTextBoldCursor topicInput = new EditTextBoldCursor(act);
        topicInput.setHint("New Topic (e.g. Polity, Reasoning)");
        topicInput.setSingleLine(true);
        topicInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        topicInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        topicInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        box.addView(topicInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog topicDialog = new AlertDialog.Builder(act, rp)
                .setTitle("Change Topic for " + ids.size() + " Questions")
                .setView(box)
                .setPositiveButton("Apply Topic", (d, w) -> {
                    String newTopic = topicInput.getText() != null ? topicInput.getText().toString().trim() : "";
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminQuestionsFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Updated topic for " + count + " question(s)").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminQuestionsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Bulk topic change failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.bulkUpdateQuestionTopic(token, ids, newTopic)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        topicDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(topicInput));
        showDialog(topicDialog);
    }

    private void confirmBulkDeleteQuestions() {
        Activity act = getParentActivity();
        if (act == null || selectedIds.isEmpty()) return;
        final List<String> ids = new ArrayList<>(selectedIds);
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Delete " + ids.size() + " Questions?")
                .setMessage("Permanently remove selected questions from " + EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName) + "? This is audit logged.")
                .setPositiveButton("Delete All", (d, w) -> {
                    clearMultiSelect();
                    EveAdminRepository.ResultCallback<Integer> cb = new EveAdminRepository.ResultCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer count) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminQuestionsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Deleted " + count + " question(s)").show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminQuestionsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Bulk delete failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.bulkDeleteQuestions(token, ids)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }
}
