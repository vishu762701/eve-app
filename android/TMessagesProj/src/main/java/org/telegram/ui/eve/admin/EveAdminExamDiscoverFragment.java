package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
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
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.OutlineTextContainerView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure Telegram Java 8 India Exam Auto-Discovery (AI) & 1-Tap Import screen.
 * Keeps Master AI Prompt strictly empty ("") and defaults language to "bilingual".
 */
public class EveAdminExamDiscoverFragment extends BaseFragment {

    private static final String[] BOARD_CHIPS = new String[] {
            "Rajasthan RPSC/RSSB", "SSC", "UPSC", "Railways",
            "Banking", "Teaching", "Defence", "Police"
    };

    private static final int MENU_IMPORT = 1;
    private static final int ID_SEARCH_BOX = 101;
    private static final int ID_DISCOVER_BTN = 102;
    private static final int ID_IMPORT_BTN = 103;
    private static final int BASE_BLUEPRINT_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable private final Runnable onImported;

    private UniversalRecyclerView listView;
    @Nullable private SearchControlsHolder controlsHolder;
    @Nullable private EveAdminUiChrome.DoneButtonHandle importDoneBtn;
    private List<EveAdminModels.DiscoveredExamBlueprint> blueprints = Collections.emptyList();
    private final Set<Integer> selectedIndices = new LinkedHashSet<>();

    private String selectedCategory = "Rajasthan RPSC/RSSB";
    private String searchQuery = "";
    private boolean discovering = false;
    private boolean importing = false;
    private String errorMessage = "";
    private boolean destroyed = false;

    public EveAdminExamDiscoverFragment(@Nullable Runnable onImported) {
        this.onImported = onImported;
    }

    @NonNull
    public static List<EveAdminModels.DiscoveredExamBlueprint> parseBlueprintArray(@Nullable JSONArray arr) {
        return EveAdminExamModels.parseDiscoveredBlueprints(arr);
    }

    @NonNull
    public static String formatBlueprintCardSubtitle(@NonNull EveAdminModels.DiscoveredExamBlueprint bp) {
        StringBuilder sb = new StringBuilder();
        sb.append(bp.category)
                .append(" \u2022 ").append(bp.timeLimitMinutes).append("m")
                .append(" \u2022 ").append(bp.questionCount).append(" Qs")
                .append(" \u2022 ").append(bp.negativeMarkingText);
        int topicCount = bp.topics.size();
        if (!bp.subExams.isEmpty()) {
            int subTopics = 0;
            for (EveAdminModels.DiscoveredSubExamItem sub : bp.subExams) {
                subTopics += sub.topics.size();
            }
            sb.append(" \u2022 ").append(bp.subExams.size()).append(" sub-exams");
            if (subTopics > 0) sb.append(" (").append(subTopics).append(" topics)");
        } else if (topicCount > 0) {
            sb.append(" \u2022 ").append(topicCount).append(" topics");
        }
        sb.append(" \u2022 Prompt: Empty (Owner Controlled)");
        return sb.toString();
    }

    @NonNull
    public static String formatCutoffsLine(@Nullable Map<String, Double> cutoffs) {
        if (cutoffs == null || cutoffs.isEmpty()) return "Cutoffs: Standard";
        StringBuilder sb = new StringBuilder("Cutoffs: ");
        boolean first = true;
        for (String key : new String[] { "General", "OBC", "SC", "ST", "EWS" }) {
            Double val = cutoffs.get(key);
            if (val == null) continue;
            if (!first) sb.append(" \u2022 ");
            first = false;
            String num = val == Math.rint(val)
                    ? String.valueOf(val.longValue())
                    : String.format(Locale.US, "%.1f", val);
            sb.append(key).append(" ").append(num).append("%");
        }
        return first ? "Cutoffs: Standard" : sb.toString();
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate();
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

        controlsHolder = new SearchControlsHolder(context, getResourceProvider(), selectedCategory, () -> {
            if (controlsHolder != null) {
                selectedCategory = controlsHolder.selectedChip;
                searchQuery = controlsHolder.getQuery();
            }
        });

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Auto-Discover Indian Exams",
                "AI Blueprints \u2022 Bilingual \u2022 Empty Prompt",
                true,
                true,
                this::fillItems,
                this::onClick,
                this::onLongClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_IMPORT) {
                            importSelected();
                        }
                    }
                },
                () -> {
                    if (controlsHolder != null) controlsHolder.updateColors();
                    if (importDoneBtn != null) importDoneBtn.updateColors(getResourceProvider());
                }
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            importDoneBtn = EveAdminUiChrome.attachDoneButton(
                    menu, MENU_IMPORT, context, getResourceProvider(), "Import Selected");
            syncImportButton();
        }

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private void syncImportButton() {
        if (importDoneBtn != null) {
            importDoneBtn.setLoading(importing);
            importDoneBtn.setReady(!discovering && !selectedIndices.isEmpty());
        }
    }

    private void updateList() {
        syncImportButton();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        items.add(UItem.asHeader("Board / State Focus"));
        if (controlsHolder != null) {
            items.add(UItem.asCustom(ID_SEARCH_BOX, controlsHolder.view));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_DISCOVER_BTN,
                IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                R.drawable.msg_bot,
                discovering ? "Discovering Indian Exams..." : "Discover with AI",
                "Fetches pattern, bilingual default, cutoffs, syllabus & topics (Prompt stays empty)",
                discovering ? "Wait" : "Search"));
        items.add(UItem.asShadow(null));

        if (discovering) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (!errorMessage.isEmpty()) {
            items.add(UItem.asShadow(errorMessage));
            return;
        }

        if (blueprints.isEmpty()) {
            items.add(UItem.asShadow("Pick a board chip or type an exam (e.g. \"RAS\", \"SSC CGL\", \"REET\") and tap Discover with AI."));
            return;
        }

        items.add(UItem.asHeader("Discovered Blueprints (" + selectedIndices.size() + " selected)"));
        for (int i = 0; i < blueprints.size(); i++) {
            EveAdminModels.DiscoveredExamBlueprint bp = blueprints.get(i);
            boolean checked = selectedIndices.contains(i);
            items.add(UItem.asButtonCheck(
                    BASE_BLUEPRINT_ID + i,
                    bp.examName,
                    formatBlueprintCardSubtitle(bp) + "\n" + formatCutoffsLine(bp.cutoffs))
                    .setChecked(checked));
        }
        if (!selectedIndices.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_IMPORT_BTN,
                    IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                    R.drawable.msg_add,
                    importing ? "Importing Selected..." : "Import Selected (" + selectedIndices.size() + ")",
                    "Creates exams, sub-exams & syllabus topics with Master AI Prompt empty",
                    importing ? "Wait" : "Import"));
        }
        items.add(UItem.asShadow("Long-press any blueprint to inspect full syllabus outline & topics before importing."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || discovering || importing) return;
        if (item.id == ID_DISCOVER_BTN) {
            runDiscovery();
        } else if (item.id == ID_IMPORT_BTN) {
            importSelected();
        } else if (item.id >= BASE_BLUEPRINT_ID) {
            int idx = item.id - BASE_BLUEPRINT_ID;
            if (idx >= 0 && idx < blueprints.size()) {
                if (selectedIndices.contains(idx)) {
                    selectedIndices.remove(idx);
                } else {
                    selectedIndices.add(idx);
                }
                updateList();
            }
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || item.id < BASE_BLUEPRINT_ID) return false;
        int idx = item.id - BASE_BLUEPRINT_ID;
        if (idx < 0 || idx >= blueprints.size()) return false;
        showBlueprintPreviewDialog(blueprints.get(idx));
        return true;
    }

    private void showBlueprintPreviewDialog(@NonNull EveAdminModels.DiscoveredExamBlueprint bp) {
        Activity act = getParentActivity();
        if (act == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("Category: ").append(bp.category).append("\n");
        sb.append("Pattern: ").append(bp.timeLimitMinutes).append(" min \u2022 ")
                .append(bp.questionCount).append(" Qs \u2022 Negative ").append(bp.negativeMarkingText).append("\n");
        sb.append("Language: Bilingual (English + Hindi)\n");
        sb.append("Master AI Prompt: Empty (Owner Controlled)\n");
        sb.append(formatCutoffsLine(bp.cutoffs)).append("\n\n");
        if (!bp.syllabusOutline.isEmpty()) {
            sb.append("Syllabus Outline:\n").append(bp.syllabusOutline).append("\n\n");
        }
        if (!bp.subExams.isEmpty()) {
            sb.append("Sub-Exams (").append(bp.subExams.size()).append("):\n");
            for (EveAdminModels.DiscoveredSubExamItem s : bp.subExams) {
                sb.append("\u2022 ").append(s.examName).append(" (").append(s.questionCount).append(" Qs, ")
                        .append(s.topics.size()).append(" topics)\n");
            }
        } else if (!bp.topics.isEmpty()) {
            sb.append("Topics (").append(bp.topics.size()).append("):\n");
            for (EveAdminModels.DiscoveredTopicItem t : bp.topics) {
                sb.append("\u2022 ").append(t.title);
                if (!t.unitName.isEmpty()) sb.append(" [").append(t.unitName).append("]");
                sb.append("\n");
            }
        }
        showDialog(new AlertDialog.Builder(act, getResourceProvider())
                .setTitle(bp.examName)
                .setMessage(sb.toString().trim())
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create());
    }

    private void runDiscovery() {
        if (discovering || importing) return;
        if (controlsHolder != null) {
            selectedCategory = controlsHolder.selectedChip;
            searchQuery = controlsHolder.getQuery();
        }
        discovering = true;
        errorMessage = "";
        blueprints = Collections.emptyList();
        selectedIndices.clear();
        updateList();

        EveAdminRepository.ResultCallback<List<EveAdminModels.DiscoveredExamBlueprint>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.DiscoveredExamBlueprint>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.DiscoveredExamBlueprint> data) {
                        if (destroyed) return;
                        discovering = false;
                        blueprints = data != null ? data : Collections.emptyList();
                        selectedIndices.clear();
                        for (int i = 0; i < blueprints.size(); i++) {
                            selectedIndices.add(i);
                        }
                        if (blueprints.isEmpty()) {
                            errorMessage = "No exam blueprints matched. Try a broader query or board chip.";
                        }
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        discovering = false;
                        errorMessage = message != null && !message.trim().isEmpty()
                                ? message
                                : "AI exam discovery failed.";
                        BulletinFactory.of(EveAdminExamDiscoverFragment.this).createErrorBulletin(errorMessage).show();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.discoverIndianExams(token, searchQuery, selectedCategory, 5)));
    }

    private void importSelected() {
        if (discovering || importing || selectedIndices.isEmpty()) return;
        List<EveAdminModels.DiscoveredExamBlueprint> picked = new ArrayList<>();
        for (int idx : selectedIndices) {
            if (idx >= 0 && idx < blueprints.size()) {
                picked.add(blueprints.get(idx));
            }
        }
        if (picked.isEmpty()) return;

        importing = true;
        updateList();
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                importing = false;
                repo.invalidateCache();
                int examCount = data != null && data.optJSONArray("importedExamIds") != null
                        ? data.optJSONArray("importedExamIds").length() : picked.size();
                int topicsCount = data != null ? data.optInt("importedTopicsCount", 0) : 0;
                BulletinFactory.of(EveAdminExamDiscoverFragment.this)
                        .createSimpleBulletin(R.raw.contact_check,
                                "Imported " + examCount + " exam(s) & " + topicsCount + " topics").show();
                if (onImported != null) onImported.run();
                finishFragment();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                importing = false;
                BulletinFactory.of(EveAdminExamDiscoverFragment.this)
                        .createErrorBulletin(message != null ? message : "Import failed.").show();
                updateList();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.importDiscoveredExams(token, picked)));
    }

    private static final class SearchControlsHolder {
        final LinearLayout view;
        private final Theme.ResourcesProvider rp;
        private final OutlineTextContainerView searchOutline;
        private final EditTextBoldCursor searchInput;
        private final TextView[] chipViews = new TextView[BOARD_CHIPS.length];
        String selectedChip;

        SearchControlsHolder(
                Context context,
                Theme.ResourcesProvider rp,
                String initialChip,
                @Nullable Runnable onChanged) {
            this.rp = rp;
            this.selectedChip = initialChip != null ? initialChip : BOARD_CHIPS[0];
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(16), dp(8), dp(16), dp(8));

            HorizontalScrollView scroll = new HorizontalScrollView(context);
            scroll.setHorizontalScrollBarEnabled(false);
            LinearLayout chipRow = new LinearLayout(context);
            chipRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < BOARD_CHIPS.length; i++) {
                final String chipVal = BOARD_CHIPS[i];
                TextView tv = new TextView(context);
                tv.setText(chipVal);
                tv.setSingleLine(true);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                tv.setTypeface(AndroidUtilities.bold());
                tv.setPadding(dp(12), dp(7), dp(12), dp(7));
                tv.setOnClickListener(v -> {
                    selectedChip = chipVal;
                    updateChipStyles();
                    if (onChanged != null) onChanged.run();
                });
                chipViews[i] = tv;
                chipRow.addView(tv, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                        0, 0, i == BOARD_CHIPS.length - 1 ? 0 : 8, 0));
            }
            scroll.addView(chipRow);
            view.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            searchOutline = new OutlineTextContainerView(context, rp);
            searchOutline.setText("Exam search (optional)");
            searchInput = new EditTextBoldCursor(context);
            searchInput.setHint("e.g. RAS, Patwari, SSC CGL, CTET...");
            searchInput.setSingleLine(true);
            searchInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            searchInput.setPadding(dp(14), dp(13), dp(14), dp(11));
            searchInput.setBackground(null);
            searchInput.setOnFocusChangeListener((v, hasFocus) -> searchOutline.animateSelection(hasFocus ? 1f : 0f));
            searchOutline.attachEditText(searchInput);
            searchOutline.addView(searchInput, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
            searchOutline.animateSelection(false, true, false);
            view.addView(searchOutline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        String getQuery() {
            return searchInput.getText() != null ? searchInput.getText().toString().trim() : "";
        }

        void updateColors() {
            view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            searchInput.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            searchInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
            searchInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, rp));
            searchOutline.updateColor();
            updateChipStyles();
        }

        private void updateChipStyles() {
            int blue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            for (int i = 0; i < BOARD_CHIPS.length; i++) {
                boolean active = BOARD_CHIPS[i].equals(selectedChip);
                chipViews[i].setTextColor(active ? blue : text);
                chipViews[i].setBackground(Theme.createRoundRectDrawable(
                        dp(8), active ? Theme.multAlpha(blue, 0.16f) : gray));
            }
        }
    }
}
