package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.RecyclerListView;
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
    private static final int SUB_AUTO_GEN = 11;
    private static final int SUB_REORDER = 12;

    private static final int ID_RETRY = 100;
    private static final int ID_ADD_TOPIC = 101;
    private static final int ID_AUTO_GEN_TOPICS = 102;
    private static final int ID_REORDER_TOGGLE = 103;
    private static final int BASE_TOPIC_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminExamItem exam;
    @Nullable private final Runnable onChanged;

    private UniversalRecyclerView listView;
    @Nullable private SimpleActionBarMenuItem moreItem;
    private List<EveAdminModels.ExamTopicItem> topics = Collections.emptyList();
    private boolean loading = true;
    private boolean busy = false;
    private boolean reorderMode = false;
    private String errorMessage = "";
    private boolean destroyed = false;

    public EveAdminExamTopicsFragment(
            @NonNull EveAdminModels.AdminExamItem exam,
            @Nullable Runnable onChanged) {
        this.exam = exam;
        this.onChanged = onChanged;
    }

    @NonNull
    public static String formatTopicSubtitle(@NonNull EveAdminModels.ExamTopicItem topic) {
        StringBuilder sb = new StringBuilder();
        if (!topic.unitName.isEmpty()) {
            sb.append(topic.unitName).append(" \u2022 ");
        }
        if (topic.syllabusWeight > 0) {
            sb.append(topic.syllabusWeight).append("% weight \u2022 ");
        }
        sb.append(topic.testCount).append(topic.testCount == 1 ? " test" : " tests");
        if (topic.questionCount > 0) {
            sb.append(" \u2022 ").append(topic.questionCount).append(" Qs");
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
                        } else if (id == SUB_AUTO_GEN) {
                            triggerAutoGenerateTopics();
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
            moreItem.addSubItem(SUB_AUTO_GEN, R.drawable.msg_bot, "Auto-Generate Topics");
            moreItem.addSubItem(SUB_REORDER, R.drawable.msg_list, "Reorder Topics");
        }

        fragmentView = chrome.rootView;
        loadTopics();
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private void loadTopics() {
        loading = topics.isEmpty();
        errorMessage = "";
        updateList();
        EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.ExamTopicItem> data) {
                        if (destroyed) return;
                        loading = false;
                        topics = data != null ? data : Collections.emptyList();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorMessage = message != null ? message : "Failed to load topics.";
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchExamTopics(token, exam.id)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        items.add(UItem.asHeader("Topic Actions"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_ADD_TOPIC,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_add,
                "Add Syllabus Topic",
                "Create a topic manually with unit & weight",
                null));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_AUTO_GEN_TOPICS,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_bot,
                busy ? "Auto-Generating Topics..." : "Auto-Generate Topics",
                "Uses AI Test Factory & exam syllabus to extract structured topics",
                busy ? "Wait" : "AI"));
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
            items.add(UItem.asShadow("No topics yet. Tap Auto-Generate Topics or Add Syllabus Topic above."));
            return;
        }
        if (reorderMode && adapter != null) {
            adapter.reorderSectionStart();
        }
        for (int i = 0; i < topics.size(); i++) {
            EveAdminModels.ExamTopicItem topic = topics.get(i);
            UItem topicCell = SettingsActivity.SettingCell.Factory.of(
                    BASE_TOPIC_ID + i,
                    IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                    R.drawable.msg_folders,
                    topic.title,
                    formatTopicSubtitle(topic),
                    "Generate");
            topicCell.object = topic;
            items.add(topicCell);
        }
        if (reorderMode && adapter != null) {
            adapter.reorderSectionEnd();
        }
        items.add(UItem.asShadow("Tap any topic for 1-tap Topic Test generation or to delete it."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || busy) return;
        if (item.id == ID_RETRY) {
            loadTopics();
        } else if (item.id == ID_ADD_TOPIC) {
            showAddTopicDialog();
        } else if (item.id == ID_AUTO_GEN_TOPICS) {
            triggerAutoGenerateTopics();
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
        ItemOptions options = ItemOptions.makeOptions(this, anchor);
        options.add(R.drawable.msg_bot, "Generate Topic Test", () -> generateTopicTest(topic));
        options.add(R.drawable.msg_delete, "Delete Topic", true, () -> confirmDeleteTopic(topic));
        options.show();
    }

    private void generateTopicTest(@NonNull EveAdminModels.ExamTopicItem topic) {
        if (busy) return;
        busy = true;
        updateList();
        BulletinFactory.of(this).createSimpleBulletin(
                R.raw.info, "Generating topic test for \"" + topic.title + "\"...").show();

        final int qCount = Math.max(5, Math.min(50, exam.questionCount > 0 ? Math.min(exam.questionCount, 25) : 20));
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject res) {
                if (destroyed) return;
                busy = false;
                repo.invalidateCache();
                BulletinFactory.of(EveAdminExamTopicsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Topic test generated for " + topic.title).show();
                if (onChanged != null) onChanged.run();
                loadTopics();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                busy = false;
                BulletinFactory.of(EveAdminExamTopicsFragment.this)
                        .createErrorBulletin(message != null ? message : "Topic test generation failed.").show();
                updateList();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.generateTopicTestNow(token, exam.id, topic.id, qCount, exam.testNumber, exam.aiLanguage, exam.aiDifficulty)));
    }

    private void triggerAutoGenerateTopics() {
        if (busy) return;
        busy = true;
        updateList();
        EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.ExamTopicItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.ExamTopicItem> data) {
                        if (destroyed) return;
                        busy = false;
                        topics = data != null ? data : Collections.emptyList();
                        BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, "Topics synced (" + topics.size() + ")").show();
                        if (onChanged != null) onChanged.run();
                        loadTopics();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        busy = false;
                        BulletinFactory.of(EveAdminExamTopicsFragment.this)
                                .createErrorBulletin(message != null ? message : "Auto-generate failed.").show();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.autoGenerateExamTopics(token, exam.id)));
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
}
