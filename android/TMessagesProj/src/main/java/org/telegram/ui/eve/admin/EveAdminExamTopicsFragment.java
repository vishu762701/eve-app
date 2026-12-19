package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.Switch;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure Telegram Java 8 Topics & Topic-Wise Test Generation Hub for Leaf Exams & Sub-Exams.
 */
public class EveAdminExamTopicsFragment extends BaseFragment {

    private static final int MENU_ADD = 1;
    private static final int MENU_MORE = 2;
    private static final int SUB_REORDER = 12;

    private static final int ID_RETRY = 100;
    private static final int ID_ADD_TOPIC = 101;
    private static final int ID_REORDER_TOGGLE = 103;
    private static final int ID_AI_GENERATE_TOPICS = 104;
    private static final int BASE_TOPIC_ID = 1000;
    private boolean autoAiTopicsOnOpen = false;
    @Nullable private AlertDialog aiTopicsProgressDialog;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminExamItem exam;
    @Nullable private final Runnable onChanged;

    private UniversalRecyclerView listView;
    @Nullable private SimpleActionBarMenuItem moreItem;
    private List<EveAdminModels.ExamTopicItem> topics = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> examTests = Collections.emptyList();
    private boolean loading = true;
    private boolean busy = false;
    private boolean reorderMode = false;
    private String errorMessage = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadTopics);

    public EveAdminExamTopicsFragment(
            @NonNull EveAdminModels.AdminExamItem exam,
            @Nullable Runnable onChanged) {
        this(exam, null, onChanged);
    }

    public EveAdminExamTopicsFragment(
            @NonNull EveAdminModels.AdminExamItem exam,
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> initialTests,
            @Nullable Runnable onChanged) {
        this.exam = exam;
        this.examTests = initialTests != null ? new ArrayList<>(initialTests) : Collections.emptyList();
        this.onChanged = onChanged;
    }

    public void requestAutoAiTopicsOnOpen() {
        this.autoAiTopicsOnOpen = true;
    }

    @NonNull
    public static String formatTopicSubtitle(@NonNull EveAdminModels.ExamTopicItem topic) {
        StringBuilder sb = new StringBuilder();
        if (!topic.isActive) {
            sb.append("Paused \u2022 ");
        }
        if (!topic.unitName.isEmpty()) {
            sb.append(topic.unitName).append(" \u2022 ");
        }
        if (topic.syllabusWeight > 0) {
            sb.append(topic.syllabusWeight).append("% weight \u2022 ");
        }
        String srcLabel = topic.getWeightSourceLabel();
        if (!srcLabel.isEmpty()) {
            sb.append(srcLabel).append(" \u2022 ");
        }
        if (topic.recommendedQuestions > 0 && !topic.subtopics.isEmpty()) {
            sb.append(topic.recommendedQuestions).append(" Qs/test \u2022 ")
                    .append(topic.subtopics.size()).append(" subtopics \u2022 ");
        }
        sb.append(topic.testCount).append(topic.testCount == 1 ? " test" : " tests");
        if (topic.questionCount > 0) {
            sb.append(" \u2022 ").append(topic.questionCount).append(" Qs");
        }
        if (!topic.difficultyOverride.isEmpty()) {
            sb.append(" \u2022 ").append(topic.getDifficultyDisplayLabel());
        }
        return sb.toString();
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
                "Topics & Topic-Wise Tests",
                EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName),
                false,
                false,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (reorderMode) {
                                toggleReorderMode(false);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_ADD) {
                            showAddTopicDialog();
                        } else if (id == SUB_REORDER) {
                            toggleReorderMode(!reorderMode);
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        listView.setReorderLongPressEnabled(true);
        listView.listenReorder(this::handleTopicsReorder);

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
            moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.addSubItem(SUB_REORDER, R.drawable.msg_list, "Reorder Topics");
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
        dismissAiTopicsProgress();
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void loadTopics() {
        loading = topics.isEmpty();
        errorMessage = "";
        if (examTests.isEmpty()) {
            List<EveAdminModels.AdminGeneratedTestItem> cachedTests = repo.getCachedGeneratedTests(exam.id);
            if (cachedTests != null && !cachedTests.isEmpty()) {
                examTests = cachedTests;
            }
        }
        updateList();
        EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.ExamTopicItem> data) {
                        if (destroyed) return;
                        loading = false;
                        topics = data != null ? data : Collections.emptyList();
                        updateList();
                        if (autoAiTopicsOnOpen) {
                            autoAiTopicsOnOpen = false;
                            startAiWeightedTopicsPreview();
                        }
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorMessage = message != null ? message : "Failed to load topics.";
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            List<EveAdminModels.ExamTopicItem> loadedTopics = repo.fetchExamTopics(token, exam.id);
            try {
                List<EveAdminModels.AdminGeneratedTestItem> loadedTests = repo.fetchGeneratedTests(token, exam.id);
                if (loadedTests != null) {
                    examTests = loadedTests;
                }
            } catch (Throwable ignored) {
            }
            repo.postSuccess(cb, loadedTopics);
        });
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        items.add(UItem.asHeader("Topic Actions"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_AI_GENERATE_TOPICS,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_search,
                "Generate Weighted Topics (AI)",
                "Auto-cluster syllabus into 8–18 weighted topics (safe upsert)",
                "AI"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_ADD_TOPIC,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_add,
                "Add Syllabus Topic",
                "Create a topic manually with unit & weight",
                null));
        if (topics.size() > 1) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_REORDER_TOGGLE,
                    reorderMode ? IconBackgroundColors.BLUE.top : IconBackgroundColors.GRAY.top,
                    reorderMode ? IconBackgroundColors.BLUE.bottom : IconBackgroundColors.GRAY.bottom,
                    reorderMode ? R.drawable.ic_ab_done : R.drawable.msg_list,
                    reorderMode ? "Done Reordering" : "Reorder Topics",
                    reorderMode ? "Hold & drag topics below to reorder" : "Arrange syllabus topic order",
                    reorderMode ? "Done" : "Drag"));
        }
        items.add(UItem.asShadow(null));

        if (loading && topics.isEmpty()) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (!errorMessage.isEmpty() && topics.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Topics",
                    errorMessage,
                    "Retry"));
            return;
        }

        items.add(UItem.asHeader("Syllabus Topics (" + topics.size() + ")"));
        if (topics.isEmpty()) {
            items.add(UItem.asShadow("No topics yet. Tap Add Syllabus Topic above."));
            return;
        }
        if (reorderMode && adapter != null) {
            adapter.reorderSectionStart();
        }
        for (int i = 0; i < topics.size(); i++) {
            EveAdminModels.ExamTopicItem topic = topics.get(i);
            UItem topicCell = SettingsActivity.SettingCell.Factory.of(
                    BASE_TOPIC_ID + i,
                    topic.isActive ? IconBackgroundColors.BLUE.top : IconBackgroundColors.GRAY.top,
                    topic.isActive ? IconBackgroundColors.BLUE.bottom : IconBackgroundColors.GRAY.bottom,
                    R.drawable.msg_folders,
                    topic.title,
                    formatTopicSubtitle(topic),
                    topic.isActive ? (topic.difficultyOverride.isEmpty() ? "Manage" : topic.getDifficultyDisplayLabel()) : "Paused");
            topicCell.object = topic;
            items.add(topicCell);
        }
        if (reorderMode && adapter != null) {
            adapter.reorderSectionEnd();
        }
        items.add(UItem.asShadow("Tap any topic to view its tests, edit, or adjust difficulty."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || busy) return;
        if (item.id == ID_RETRY) {
            loadTopics();
        } else if (item.id == ID_AI_GENERATE_TOPICS) {
            startAiWeightedTopicsPreview();
        } else if (item.id == ID_ADD_TOPIC) {
            showAddTopicDialog();
        } else if (item.id == ID_REORDER_TOGGLE) {
            toggleReorderMode(!reorderMode);
        } else if (!reorderMode && item.id >= BASE_TOPIC_ID) {
            int idx = item.id - BASE_TOPIC_ID;
            if (idx >= 0 && idx < topics.size()) {
                showTopicOptions(topics.get(idx), view);
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (reorderMode || item == null || item.id < BASE_TOPIC_ID) return false;
        int idx = item.id - BASE_TOPIC_ID;
        if (idx >= 0 && idx < topics.size()) {
            showTopicOptions(topics.get(idx), view);
            return true;
        }
        return false;
    }

    private void showTopicOptions(@NonNull EveAdminModels.ExamTopicItem topic, @NonNull View anchor) {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        List<EveAdminModels.AdminGeneratedTestItem> matchingTests = new ArrayList<>();
        for (EveAdminModels.AdminGeneratedTestItem t : examTests) {
            if (t != null && exam.id.equals(t.examId) && topic.id.equals(t.topicId)) {
                matchingTests.add(t);
            }
        }

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(0, dp(14), 0, dp(8));

        TextView titleTv = new TextView(act);
        titleTv.setText(topic.title);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        titleTv.setPadding(dp(20), 0, dp(20), dp(4));
        container.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subTv = new TextView(act);
        subTv.setText(formatTopicSubtitle(topic));
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        subTv.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, rp));
        subTv.setPadding(dp(20), 0, dp(20), dp(10));
        container.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(act);
        scroll.addView(container);

        BottomSheet sheet = new BottomSheet.Builder(act, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(scroll)
                .create();

        if (!matchingTests.isEmpty()) {
            TextView testsHdr = new TextView(act);
            testsHdr.setText("Topic Tests (" + matchingTests.size() + ")");
            testsHdr.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            testsHdr.setTypeface(AndroidUtilities.bold());
            testsHdr.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
            testsHdr.setPadding(dp(20), dp(4), dp(20), dp(4));
            container.addView(testsHdr, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            for (EveAdminModels.AdminGeneratedTestItem t : matchingTests) {
                BottomSheet.BottomSheetCell tCell = new BottomSheet.BottomSheetCell(act, 0, rp);
                String statusTag = t.isLive() ? "Live" : (t.needsReview() ? "Needs Review" : "Draft");
                tCell.setTextAndIcon(
                        formatSheetTitleWithValue(t.title, t.questionCount + " Qs \u2022 " + statusTag, rp),
                        R.drawable.msg_list);
                tCell.setOnClickListener(v -> {
                    sheet.dismiss();
                    EveAdminUiChrome.safePresentFragment(
                            this,
                            new EveAdminGeneratedTestDetailFragment(t, exam, () -> {
                                if (onChanged != null) onChanged.run();
                                loadTopics();
                            }));
                });
                container.addView(tCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
            }
        }

        addTopicSheetRow(act, rp, container, sheet, "Per-Topic Difficulty", topic.getDifficultyDisplayLabel(),
                R.drawable.msg_settings, false, () -> showTopicDifficultyPicker(topic));
        addTopicSheetRow(act, rp, container, sheet, "Rename & Edit Topic", null,
                R.drawable.msg_edit, false, () -> showEditTopicDialog(topic));
        addTopicSheetRow(act, rp, container, sheet, topic.isActive ? "Pause Topic" : "Resume Topic", null,
                topic.isActive ? R.drawable.msg_block : R.drawable.msg_select, false,
                () -> toggleTopicActive(topic));
        addTopicSheetRow(act, rp, container, sheet, "Delete Topic", null,
                R.drawable.msg_delete, true, () -> confirmDeleteTopic(topic));

        showDialog(sheet);
    }

    private void addTopicSheetRow(
            Context ctx,
            Theme.ResourcesProvider rp,
            LinearLayout container,
            BottomSheet sheet,
            String title,
            @Nullable String value,
            int iconRes,
            boolean destructive,
            Runnable action) {
        BottomSheet.BottomSheetCell cell = new BottomSheet.BottomSheetCell(ctx, 0, rp);
        if (!TextUtils.isEmpty(value)) {
            cell.setTextAndIcon(formatSheetTitleWithValue(title, value, rp), iconRes);
        } else {
            cell.setTextAndIcon(title, iconRes);
        }
        if (destructive) {
            int red = Theme.getColor(Theme.key_text_RedRegular, rp);
            cell.setTextColor(red);
            cell.setIconColor(red);
        }
        cell.setOnClickListener(v -> {
            sheet.dismiss();
            if (action != null) action.run();
        });
        container.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
    }

    private static CharSequence formatSheetTitleWithValue(
            @NonNull String title, @NonNull String value, Theme.ResourcesProvider rp) {
        SpannableStringBuilder sb = new SpannableStringBuilder(title);
        int start = sb.length();
        sb.append("  \u2022  ").append(value);
        sb.setSpan(
                new ForegroundColorSpan(Theme.getColor(Theme.key_dialogTextGray3, rp)),
                start,
                sb.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    static final String[] TOPIC_DIFFICULTY_LABELS = new String[] {
            "Inherit (Progressive: Part 1 Easy \u2192 Medium \u2192 Hard)",
            "Easy",
            "Medium",
            "Hard",
            "Extreme",
            "Mixed",
            "Random",
            "Performance-Guided (from Student Scores)"
    };
    static final String[] TOPIC_DIFFICULTY_VALUES = new String[] {
            "", "easy", "medium", "hard", "extra_hard", "mixed", "random", "adaptive"
    };

    private void showTopicDifficultyPicker(@NonNull EveAdminModels.ExamTopicItem topic) {
        Activity act = getParentActivity();
        if (act == null) return;
        int[] icons = new int[] {
                R.drawable.msg_retry, R.drawable.msg_select, R.drawable.msg_list,
                R.drawable.msg_warning, R.drawable.msg_stats, R.drawable.msg_settings, R.drawable.msg_recent, R.drawable.msg_bot
        };
        EveAdminDialogUi.showIconActionSheet(this, "Difficulty: " + topic.title, TOPIC_DIFFICULTY_LABELS, icons, which -> {
            if (which < 0 || which >= TOPIC_DIFFICULTY_VALUES.length) return;
            String nextDiff = TOPIC_DIFFICULTY_VALUES[which];
            busy = true;
            updateList();
            EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                @Override
                public void onSuccess(Void data) {
                    if (destroyed) return;
                    busy = false;
                    BulletinFactory.of(EveAdminExamTopicsFragment.this)
                            .createSimpleBulletin(R.raw.contact_check, "Topic difficulty updated").show();
                    if (onChanged != null) onChanged.run();
                    loadTopics();
                }

                @Override
                public void onError(String message, int httpStatus) {
                    if (destroyed) return;
                    busy = false;
                    BulletinFactory.of(EveAdminExamTopicsFragment.this)
                            .createErrorBulletin(message != null ? message : "Failed to update difficulty.").show();
                    updateList();
                }
            };
            repo.runWithAdminToken(cb, token -> {
                repo.updateExamTopic(token, exam.id, topic.id, null, null, null, null, nextDiff);
                repo.postSuccess(cb, null);
            });
        });
    }

    private void showEditTopicDialog(@NonNull EveAdminModels.ExamTopicItem topic) {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);
        EditText titleEt = EveAdminDialogUi.addField(act, form, "Topic Title", topic.title,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, rp);
        EditText unitEt = EveAdminDialogUi.addField(act, form, "Unit / Subject (optional)", topic.unitName,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, rp);
        EditText weightEt = EveAdminDialogUi.addField(act, form, "Syllabus Weight % (0\u2013100)",
                String.valueOf(topic.syllabusWeight), InputType.TYPE_CLASS_NUMBER, rp);

        showDialog(new AlertDialog.Builder(act, rp)
                .setTitle("Edit Topic")
                .setView(EveAdminDialogUi.wrapScroll(act, form))
                .setPositiveButton("Save", (d, w) -> {
                    String nextTitle = EveAdminDialogUi.text(titleEt);
                    if (TextUtils.isEmpty(nextTitle)) {
                        BulletinFactory.of(this).createErrorBulletin("Topic title cannot be empty.").show();
                        return;
                    }
                    String nextUnit = EveAdminDialogUi.text(unitEt);
                    int nextWeight = EveAdminDialogUi.parseIntBounded(weightEt, topic.syllabusWeight, 0, 100);
                    busy = true;
                    updateList();
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            busy = false;
                            BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Topic updated").show();
                            if (onChanged != null) onChanged.run();
                            loadTopics();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            busy = false;
                            BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Update failed.").show();
                            updateList();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.updateExamTopic(token, exam.id, topic.id, nextTitle, nextUnit, nextWeight, null, null);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void toggleTopicActive(@NonNull EveAdminModels.ExamTopicItem topic) {
        boolean nextActive = !topic.isActive;
        busy = true;
        updateList();
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                busy = false;
                BulletinFactory.of(EveAdminExamTopicsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, nextActive ? "Topic resumed" : "Topic paused").show();
                if (onChanged != null) onChanged.run();
                loadTopics();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                busy = false;
                BulletinFactory.of(EveAdminExamTopicsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to update topic.").show();
                updateList();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateExamTopic(token, exam.id, topic.id, null, null, null, nextActive, null);
            repo.postSuccess(cb, null);
        });
    }

    private void showAddTopicDialog() {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        LinearLayout form = EveAdminDialogUi.makeFormContainer(act);
        EditText titleEt = EveAdminDialogUi.addField(act, form, "Topic Title", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, rp);
        EditText unitEt = EveAdminDialogUi.addField(act, form, "Unit / Subject (optional)", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, rp);
        EditText weightEt = EveAdminDialogUi.addField(act, form, "Syllabus Weight % (0–100)", "10", InputType.TYPE_CLASS_NUMBER, rp);

        showDialog(new AlertDialog.Builder(act, rp)
                .setTitle("Add Syllabus Topic")
                .setView(EveAdminDialogUi.wrapScroll(act, form))
                .setPositiveButton("Add", (d, w) -> {
                    String title = EveAdminDialogUi.text(titleEt);
                    if (TextUtils.isEmpty(title)) {
                        BulletinFactory.of(this).createErrorBulletin("Topic title cannot be empty.").show();
                        return;
                    }
                    String unit = EveAdminDialogUi.text(unitEt);
                    int weight = EveAdminDialogUi.parseIntBounded(weightEt, 0, 0, 100);
                    busy = true;
                    updateList();
                    EveAdminRepository.ResultCallback<EveAdminModels.ExamTopicItem> cb =
                            new EveAdminRepository.ResultCallback<EveAdminModels.ExamTopicItem>() {
                                @Override
                                public void onSuccess(EveAdminModels.ExamTopicItem created) {
                                    if (destroyed) return;
                                    busy = false;
                                    BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                            .createSimpleBulletin(R.raw.contact_check, "Topic added").show();
                                    if (onChanged != null) onChanged.run();
                                    loadTopics();
                                }

                                @Override
                                public void onError(String message, int httpStatus) {
                                    if (destroyed) return;
                                    busy = false;
                                    BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                            .createErrorBulletin(message != null ? message : "Failed to add topic.").show();
                                    updateList();
                                }
                            };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                            repo.createExamTopic(token, exam.id, title, unit, weight)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void confirmDeleteTopic(@NonNull EveAdminModels.ExamTopicItem topic) {
        Activity act = getParentActivity();
        if (act == null) return;
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Delete Topic?")
                .setMessage("Remove \"" + topic.title + "\" from syllabus topics?")
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                    busy = true;
                    updateList();
                    EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                        @Override
                        public void onSuccess(Void data) {
                            if (destroyed) return;
                            busy = false;
                            BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, "Topic deleted").show();
                            if (onChanged != null) onChanged.run();
                            loadTopics();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            busy = false;
                            BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                    .createErrorBulletin(message != null ? message : "Delete failed.").show();
                            updateList();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.deleteExamTopic(token, exam.id, topic.id);
                        repo.postSuccess(cb, null);
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }

    private void toggleReorderMode(boolean enable) {
        if (enable && topics.size() < 2) return;
        reorderMode = enable;
        if (listView != null) {
            listView.allowReorder(reorderMode);
        }
        updateList();
    }

    private void handleTopicsReorder(int sectionId, ArrayList<UItem> reorderedItems) {
        if (destroyed || !reorderMode || reorderedItems == null || reorderedItems.size() < 2) return;
        final List<EveAdminModels.ExamTopicItem> prev = new ArrayList<>(topics);
        List<EveAdminModels.ExamTopicItem> next = new ArrayList<>(reorderedItems.size());
        List<String> orderedIds = new ArrayList<>(reorderedItems.size());
        for (UItem u : reorderedItems) {
            if (u != null && u.object instanceof EveAdminModels.ExamTopicItem) {
                EveAdminModels.ExamTopicItem t = (EveAdminModels.ExamTopicItem) u.object;
                next.add(t);
                orderedIds.add(t.id);
            }
        }
        if (orderedIds.isEmpty()) return;
        topics = next;
        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminExamTopicsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Topics order saved").show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                topics = prev;
                updateList();
                BulletinFactory.of(EveAdminExamTopicsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to save order.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.reorderExamTopics(token, exam.id, orderedIds);
            repo.postSuccess(cb, null);
        });
    }

    // ---------- Pack 8B: Smart 8–18 Weighted Topic Clusters (AI) ----------

    private void dismissAiTopicsProgress() {
        if (aiTopicsProgressDialog != null) {
            try {
                aiTopicsProgressDialog.dismiss();
            } catch (Throwable ignored) {
            }
            aiTopicsProgressDialog = null;
        }
    }

    private void startAiWeightedTopicsPreview() {
        Activity act = getParentActivity();
        if (act == null || busy) return;
        busy = true;
        dismissAiTopicsProgress();
        aiTopicsProgressDialog = new AlertDialog(act, AlertDialog.ALERT_TYPE_SPINNER);
        aiTopicsProgressDialog.setMessage("Generating 8–18 weighted topic clusters...");
        aiTopicsProgressDialog.setCanCancel(false);
        aiTopicsProgressDialog.show();

        JSONObject payload = new JSONObject();
        try {
            payload.put("examId", exam.id);
            if (!TextUtils.isEmpty(exam.syllabusOutline)) {
                payload.put("syllabusOutline", exam.syllabusOutline);
            }
            if (!TextUtils.isEmpty(exam.officialSyllabusUrl)) {
                payload.put("officialUrl", exam.officialSyllabusUrl);
            }
        } catch (Exception ignored) {
        }

        EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusTopicsPreview> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusTopicsPreview>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiSyllabusTopicsPreview preview) {
                        busy = false;
                        dismissAiTopicsProgress();
                        if (destroyed || preview == null) return;
                        showAiTopicsPreviewDialog(preview);
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        busy = false;
                        dismissAiTopicsProgress();
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to generate topic clusters.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AiSyllabusTopicsPreview res = repo.exams.previewSyllabusTopicsWithAi(token, payload);
            repo.postSuccess(cb, res);
        });
    }

    private static final class EditableClusterRow {
        final EveAdminModels.AiTopicCluster source;
        boolean included = true;
        EditTextBoldCursor titleEt;
        EditTextBoldCursor weightEt;

        EditableClusterRow(EveAdminModels.AiTopicCluster source) {
            this.source = source;
        }
    }

    private void showAiTopicsPreviewDialog(@NonNull EveAdminModels.AiSyllabusTopicsPreview preview) {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2, rp);
        int grayBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int green = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);

        ScrollView scroll = new ScrollView(act);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(8));
        scroll.addView(body);

        TextView totalBanner = new TextView(act);
        totalBanner.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        totalBanner.setTypeface(AndroidUtilities.bold());
        totalBanner.setPadding(dp(10), dp(7), dp(10), dp(7));
        body.addView(totalBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        if (!preview.unmappedUnits.isEmpty()) {
            StringBuilder um = new StringBuilder("\u26a0 Unmapped official units (not assigned): ");
            for (int i = 0; i < preview.unmappedUnits.size(); i++) {
                if (i > 0) um.append(", ");
                um.append(preview.unmappedUnits.get(i).id);
            }
            TextView warn = new TextView(act);
            warn.setText(um.toString());
            warn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            warn.setTextColor(orange);
            warn.setPadding(dp(10), dp(7), dp(10), dp(7));
            warn.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(orange, 0.14f)));
            body.addView(warn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        if (preview.scannedOrGarbled) {
            TextView scanWarn = new TextView(act);
            scanWarn.setText("\u26a0 Source PDF flagged as scanned/garbled — check subtopics & weights carefully.");
            scanWarn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            scanWarn.setTextColor(orange);
            body.addView(scanWarn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        List<EditableClusterRow> rows = new ArrayList<>();
        Runnable refreshTotal = () -> {
            int sum = 0;
            int selected = 0;
            for (EditableClusterRow r : rows) {
                if (!r.included) continue;
                selected++;
                try {
                    String s = r.weightEt != null && r.weightEt.getText() != null ? r.weightEt.getText().toString().trim() : "0";
                    sum += Math.max(0, Math.min(100, Integer.parseInt(s.isEmpty() ? "0" : s)));
                } catch (NumberFormatException ignored) {
                }
            }
            boolean ok = sum == 100;
            totalBanner.setText((ok ? "\u2713 " : "\u26a0 ") + selected + " clusters selected \u00b7 Total weight: " + sum + "%"
                    + (ok ? " (normalized)" : " — adjust to 100%"));
            totalBanner.setTextColor(ok ? green : orange);
            totalBanner.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(ok ? green : orange, 0.14f)));
        };

        for (EveAdminModels.AiTopicCluster c : preview.clusters) {
            EditableClusterRow rowState = new EditableClusterRow(c);
            rows.add(rowState);

            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(10), dp(8), dp(10), dp(8));
            card.setBackground(Theme.createRoundRectDrawable(dp(10), grayBg));

            LinearLayout top = new LinearLayout(act);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            Switch sw = new Switch(act, rp);
            sw.setChecked(true, false);
            sw.setOnCheckedChangeListener((view, isChecked) -> {
                rowState.included = isChecked;
                card.setAlpha(isChecked ? 1f : 0.5f);
                refreshTotal.run();
            });
            top.addView(sw, LayoutHelper.createLinear(37, 20, 0, 0, 8, 0));

            EditTextBoldCursor titleEt = new EditTextBoldCursor(act);
            titleEt.setText(c.title);
            titleEt.setSingleLine(true);
            titleEt.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            titleEt.setTextColor(black);
            titleEt.setCursorColor(accent);
            rowState.titleEt = titleEt;
            top.addView(titleEt, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

            EditTextBoldCursor weightEt = new EditTextBoldCursor(act);
            weightEt.setText(String.valueOf(c.weight));
            weightEt.setInputType(InputType.TYPE_CLASS_NUMBER);
            weightEt.setGravity(Gravity.CENTER);
            weightEt.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            weightEt.setTextColor(black);
            weightEt.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.getColor(Theme.key_windowBackgroundWhite, rp)));
            weightEt.setPadding(dp(6), dp(4), dp(6), dp(4));
            weightEt.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) { refreshTotal.run(); }
            });
            rowState.weightEt = weightEt;
            top.addView(weightEt, LayoutHelper.createLinear(44, LayoutHelper.WRAP_CONTENT));
            TextView pctTv = new TextView(act);
            pctTv.setText("%");
            pctTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            pctTv.setTextColor(gray);
            top.addView(pctTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 3, 0, 0, 0));
            card.addView(top);

            String meta = c.getSourceBadgeLabel()
                    + " \u00b7 " + c.recommendedQuestions + " Qs"
                    + (c.wasAutoSplit ? " \u00b7 Split" : "")
                    + " \u00b7 " + c.subtopics.size() + " subtopics (tap)";
            TextView metaTv = new TextView(act);
            metaTv.setText(meta);
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            metaTv.setTextColor("pyq_trend".equalsIgnoreCase(c.weightSource) ? orange : accent);
            metaTv.setPadding(0, dp(4), 0, 0);
            metaTv.setOnClickListener(v -> {
                if (c.subtopics.isEmpty()) return;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < c.subtopics.size(); i++) {
                    if (i > 0) sb.append("\n");
                    sb.append("\u2022 ").append(c.subtopics.get(i));
                }
                new AlertDialog.Builder(act, rp)
                        .setTitle(c.title)
                        .setMessage(sb.toString())
                        .setPositiveButton("OK", null)
                        .show();
            });
            card.addView(metaTv);

            body.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        refreshTotal.run();

        new AlertDialog.Builder(act, rp)
                .setTitle("AI Topic Clusters Preview")
                .setView(scroll)
                .setNegativeButton("Close", null)
                .setPositiveButton("1-Tap Save Topics (Upsert)", (d, w) -> commitAiTopicsUpsert(rows))
                .show();
    }

    private void commitAiTopicsUpsert(@NonNull List<EditableClusterRow> rows) {
        JSONArray clustersArr = new JSONArray();
        for (EditableClusterRow r : rows) {
            if (!r.included) continue;
            String title = r.titleEt != null && r.titleEt.getText() != null
                    ? r.titleEt.getText().toString().trim()
                    : r.source.title;
            if (title.isEmpty()) continue;
            int weight = r.source.weight;
            try {
                String wRaw = r.weightEt != null && r.weightEt.getText() != null ? r.weightEt.getText().toString().trim() : "";
                if (!wRaw.isEmpty()) weight = Math.max(0, Math.min(100, Integer.parseInt(wRaw)));
            } catch (NumberFormatException ignored) {
            }
            JSONObject obj = new JSONObject();
            try {
                obj.put("title", title);
                obj.put("unitName", r.source.unitName);
                obj.put("weight", weight);
                obj.put("weightSource", r.source.weightSource);
                obj.put("pyqYearsUsed", r.source.pyqYearsUsed);
                obj.put("recommendedQuestions", r.source.recommendedQuestions);
                JSONArray subs = new JSONArray();
                for (String s : r.source.subtopics) subs.put(s);
                obj.put("subtopics", subs);
                obj.put("isActive", true);
                clustersArr.put(obj);
            } catch (Exception ignored) {
            }
        }
        if (clustersArr.length() == 0) {
            BulletinFactory.of(this).createErrorBulletin("Select at least one cluster to save.").show();
            return;
        }
        Activity act = getParentActivity();
        if (act == null || busy) return;
        busy = true;
        dismissAiTopicsProgress();
        aiTopicsProgressDialog = new AlertDialog(act, AlertDialog.ALERT_TYPE_SPINNER);
        aiTopicsProgressDialog.setMessage("Saving topic clusters safely...");
        aiTopicsProgressDialog.setCanCancel(false);
        aiTopicsProgressDialog.show();

        JSONObject payload = new JSONObject();
        try {
            payload.put("examId", exam.id);
            payload.put("clusters", clustersArr);
        } catch (Exception ignored) {
        }

        EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusTopicsApplyResult> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AiSyllabusTopicsApplyResult>() {
                    @Override
                    public void onSuccess(EveAdminModels.AiSyllabusTopicsApplyResult res) {
                        busy = false;
                        dismissAiTopicsProgress();
                        if (destroyed) return;
                        String msg = res != null
                                ? ("Saved " + res.createdCount + " new, " + res.updatedCount + " updated (" + res.totalWeight + "%)")
                                : "Topics saved!";
                        BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, msg).show();
                        if (onChanged != null) onChanged.run();
                        loadTopics();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        busy = false;
                        dismissAiTopicsProgress();
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                .createErrorBulletin(!TextUtils.isEmpty(message) ? message : "Failed to save topics.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.AiSyllabusTopicsApplyResult res = repo.exams.applySyllabusTopicsWithAi(token, exam.id, payload);
            repo.postSuccess(cb, res);
        });
    }
}
