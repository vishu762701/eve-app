package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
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
import java.util.Objects;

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
    private static final int BASE_QUESTION_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminExamItem exam;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;
    private FilterBarView filterBar;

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

        filterBar = new FilterBarView(context, getResourceProvider(), new FilterBarView.Delegate() {
            @Override public void onTopicClicked() { showTopicFilterPicker(); }
            @Override public void onTogglePyq() { pyqOnly = !pyqOnly; applyFilter(); }
            @Override public void onToggleFlagged() { flaggedOnly = !flaggedOnly; applyFilter(); }
            @Override public void onLanguageClicked() { cycleLanguageFilter(); }
            @Override public void onClearFilters() { clearAllFilters(); }
        });

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Question Bank",
                exam.examName,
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
                            presentFragment(new EveAdminBulkImportFragment(exam, "", EveAdminQuestionsFragment.this::reload));
                        } else if (id == MENU_CLEAR_FILTERS) {
                            clearAllFilters();
                        } else if (id == ACTION_BULK_TOPIC) {
                            promptBulkTopicChange();
                        } else if (id == ACTION_BULK_DELETE) {
                            confirmBulkDeleteQuestions();
                        }
                    }
                },
                () -> {
                    if (filterBar != null) filterBar.updateColors();
                }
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
        reload();
        return chrome.rootView;
    }

    private void openQuestionEditor(@Nullable EveAdminModels.AdminQuestionItem q) {
        presentFragment(new EveAdminQuestionEditorFragment(exam, q, distinctTopics, this::reload));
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
        autoSync.destroy();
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
        if (filterBar != null) {
            filterBar.bindState(topicFilter, pyqOnly, flaggedOnly, langFilter);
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
            listView.adapter.update(true);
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
                "2-step preview & chunked upload • Bank: " + allQuestions.size() + " / " + exam.questionCount + " Qs required per test",
                null));
        if (!allQuestions.isEmpty()) {
            items.add(UItem.asCustom(filterBar));
        }
        items.add(UItem.asShadow(null));

        if (filteredQuestions.isEmpty()) {
            items.add(UItem.asShadow(hasActiveFilters()
                    ? "No questions match active search or filters."
                    : "No questions found for this exam. Tap Add Question or Bulk Import."));
            return;
        }

        for (int i = 0; i < filteredQuestions.size(); i++) {
            EveAdminModels.AdminQuestionItem q = filteredQuestions.get(i);
            items.add(QuestionRowCell.Factory.of(BASE_QUESTION_ID + i, i + 1, q, selectedIds.contains(q.id)));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_BULK_IMPORT_ROW) {
            presentFragment(new EveAdminBulkImportFragment(exam, "", this::reload));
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

    private static final class FilterBarView extends LinearLayout {
        interface Delegate {
            void onTopicClicked();
            void onTogglePyq();
            void onToggleFlagged();
            void onLanguageClicked();
            void onClearFilters();
        }

        private final Theme.ResourcesProvider rp;
        private final TextView topicChip, pyqChip, flaggedChip, langChip, clearChip;
        private boolean pyqActive, flaggedActive, topicActive, langActive;

        FilterBarView(Context context, Theme.ResourcesProvider rp, Delegate delegate) {
            super(context);
            this.rp = rp;
            setOrientation(HORIZONTAL);
            setPadding(dp(12), dp(8), dp(12), dp(8));

            HorizontalScrollView scroller = new HorizontalScrollView(context);
            scroller.setHorizontalScrollBarEnabled(false);

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            topicChip = makeChip(context, "Topic: All", v -> delegate.onTopicClicked());
            pyqChip = makeChip(context, "PYQ", v -> delegate.onTogglePyq());
            flaggedChip = makeChip(context, "Flagged", v -> delegate.onToggleFlagged());
            langChip = makeChip(context, "Lang: All", v -> delegate.onLanguageClicked());
            clearChip = makeChip(context, "Clear", v -> delegate.onClearFilters());
            clearChip.setVisibility(GONE);

            for (TextView c : new TextView[] { topicChip, pyqChip, flaggedChip, langChip, clearChip }) {
                row.addView(c, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
            }
            scroller.addView(row);
            addView(scroller, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        private static TextView makeChip(Context ctx, String txt, View.OnClickListener click) {
            TextView tv = new TextView(ctx);
            tv.setText(txt);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setPadding(dp(12), dp(6), dp(12), dp(6));
            tv.setOnClickListener(click);
            return tv;
        }

        void bindState(String topic, boolean pyq, boolean flagged, String lang) {
            topicActive = !TextUtils.isEmpty(topic);
            pyqActive = pyq;
            flaggedActive = flagged;
            langActive = !TextUtils.isEmpty(lang);

            topicChip.setText(topicActive ? ("Topic: " + ("__UNTAGGED__".equals(topic) ? "Untagged" : topic)) : "Topic: All");
            langChip.setText(langActive ? ("Lang: " + lang) : "Lang: All");
            clearChip.setVisibility((topicActive || pyqActive || flaggedActive || langActive) ? VISIBLE : GONE);
            updateColors();
        }

        void updateColors() {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);

            style(topicChip, topicActive, blue, text, grayBg);
            style(pyqChip, pyqActive, blue, text, grayBg);
            style(flaggedChip, flaggedActive, red, text, grayBg);
            style(langChip, langActive, blue, text, grayBg);
            clearChip.setTextColor(red);
            clearChip.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(red, 0.12f)));
        }

        private static void style(TextView tv, boolean active, int accent, int text, int grayBg) {
            tv.setTextColor(active ? accent : text);
            tv.setBackground(Theme.createRoundRectDrawable(dp(12), active ? Theme.multAlpha(accent, 0.16f) : grayBg));
        }
    }

    public static final class QuestionRowCell extends FrameLayout implements Theme.Colorable {

        private final Theme.ResourcesProvider resourcesProvider;
        private final TextView numberBadge;
        private final TextView questionView;
        private final TextView metaView;
        private final TextView ansBadge;
        private final TextView pyqBadge;
        private final TextView langBadge;
        private final TextView flaggedBadge;
        private boolean isFlagged;

        public QuestionRowCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.resourcesProvider = resourcesProvider;

            numberBadge = new TextView(context);
            numberBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            numberBadge.setTypeface(AndroidUtilities.bold());
            numberBadge.setGravity(Gravity.CENTER);

            LinearLayout center = new LinearLayout(context);
            center.setOrientation(LinearLayout.VERTICAL);

            questionView = new TextView(context);
            questionView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            questionView.setMaxLines(2);
            questionView.setEllipsize(TextUtils.TruncateAt.END);
            center.addView(questionView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout metaBadges = new LinearLayout(context);
            metaBadges.setOrientation(LinearLayout.HORIZONTAL);
            metaBadges.setGravity(Gravity.CENTER_VERTICAL);

            metaView = new TextView(context);
            metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            metaView.setSingleLine(true);
            metaView.setEllipsize(TextUtils.TruncateAt.END);
            metaBadges.addView(metaView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

            langBadge = makePill(context);
            pyqBadge = makePill(context);
            flaggedBadge = makePill(context);
            metaBadges.addView(langBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));
            metaBadges.addView(pyqBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));
            metaBadges.addView(flaggedBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            center.addView(metaBadges, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

            ansBadge = new TextView(context);
            ansBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            ansBadge.setTypeface(AndroidUtilities.bold());
            ansBadge.setSingleLine(true);
            ansBadge.setPadding(dp(8), dp(3), dp(8), dp(3));

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            if (LocaleController.isRTL) {
                row.addView(ansBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 16, 0, 8, 0));
                row.addView(center, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 8, 0, 12, 0));
                row.addView(numberBadge, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));
            } else {
                row.addView(numberBadge, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 16, 0, 12, 0));
                row.addView(center, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
                row.addView(ansBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));
            }
            addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 10, 0, 10));
            updateColors();
        }

        private static TextView makePill(Context ctx) {
            TextView tv = new TextView(ctx);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setPadding(dp(6), dp(2), dp(6), dp(2));
            return tv;
        }

        public void bind(int number, EveAdminModels.AdminQuestionItem q, boolean selected) {
            this.isFlagged = q.isFlagged;
            numberBadge.setText(selected ? "\u2713" : ("Q" + number));
            questionView.setText(!TextUtils.isEmpty(q.questionText) ? q.questionText : q.questionTextHi);
            metaView.setText(q.topic.isEmpty() ? "Untagged" : q.topic);
            ansBadge.setText(selected ? "Selected" : (q.correctAnswer.isEmpty() ? "?" : q.correctAnswer));

            langBadge.setText(q.languageBadge());
            langBadge.setVisibility(VISIBLE);

            if (q.isPyq) {
                pyqBadge.setText(q.pyqYear > 0 ? ("PYQ " + q.pyqYear) : "PYQ");
                pyqBadge.setVisibility(VISIBLE);
            } else {
                pyqBadge.setVisibility(GONE);
            }

            if (q.isFlagged) {
                flaggedBadge.setText(q.flagCount > 1 ? ("Flagged (" + q.flagCount + ")") : "Flagged");
                flaggedBadge.setVisibility(VISIBLE);
            } else {
                flaggedBadge.setVisibility(GONE);
            }

            updateColors();
            if (selected) {
                setBackgroundColor(Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider), 0.10f));
            } else {
                setBackground(null);
            }
        }

        @Override
        public void updateColors() {
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider);
            numberBadge.setTextColor(blue);
            numberBadge.setBackground(Theme.createRoundRectDrawable(dp(16), Theme.multAlpha(blue, 0.12f)));
            questionView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            metaView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider));

            int green = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, resourcesProvider);
            ansBadge.setTextColor(green);
            ansBadge.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(green, 0.12f)));

            langBadge.setTextColor(blue);
            langBadge.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(blue, 0.12f)));

            int orange = Theme.getColor(Theme.key_color_orange, resourcesProvider);
            pyqBadge.setTextColor(orange);
            pyqBadge.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(orange, 0.14f)));

            int red = Theme.getColor(Theme.key_text_RedRegular, resourcesProvider);
            flaggedBadge.setTextColor(isFlagged ? red : blue);
            flaggedBadge.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(red, 0.14f)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_windowBackgroundWhiteBlueText);
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_windowBackgroundWhiteGreenText);
            colors.add(Theme.key_color_orange);
            colors.add(Theme.key_text_RedRegular);
        }

        public static final class Factory extends UItem.UItemFactory<QuestionRowCell> {
            static { setup(new Factory()); }

            @Override
            public QuestionRowCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new QuestionRowCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                if (item.object instanceof EveAdminModels.AdminQuestionItem) {
                    ((QuestionRowCell) view).bind(item.intValue, (EveAdminModels.AdminQuestionItem) item.object, item.checked);
                }
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                if (a.object instanceof EveAdminModels.AdminQuestionItem && b.object instanceof EveAdminModels.AdminQuestionItem) {
                    return TextUtils.equals(((EveAdminModels.AdminQuestionItem) a.object).id,
                            ((EveAdminModels.AdminQuestionItem) b.object).id);
                }
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                if (a.object instanceof EveAdminModels.AdminQuestionItem && b.object instanceof EveAdminModels.AdminQuestionItem) {
                    EveAdminModels.AdminQuestionItem qa = (EveAdminModels.AdminQuestionItem) a.object;
                    EveAdminModels.AdminQuestionItem qb = (EveAdminModels.AdminQuestionItem) b.object;
                    return a.intValue == b.intValue
                            && a.checked == b.checked
                            && qa.isPyq == qb.isPyq
                            && qa.isFlagged == qb.isFlagged
                            && qa.flagCount == qb.flagCount
                            && TextUtils.equals(qa.questionText, qb.questionText)
                            && TextUtils.equals(qa.topic, qb.topic)
                            && TextUtils.equals(qa.correctAnswer, qb.correctAnswer)
                            && TextUtils.equals(qa.languageBadge(), qb.languageBadge());
                }
                return Objects.equals(a.object, b.object);
            }

            public static UItem of(int id, int number, EveAdminModels.AdminQuestionItem question, boolean selected) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.intValue = number;
                item.object = question;
                item.checked = selected;
                return item;
            }
        }
    }
}
