package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Generated-Test Review Queue showing draft, paused, rejected, and validation-flagged
 * AI tests alongside exam last-generation status/errors with Approve, Reject,
 * Regenerate, and Question Preview actions.
 */
public class EveAdminGeneratedTestsReviewFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int ID_RETRY = 101;
    private static final int BASE_TEST_ID = 1000;
    private static final int BASE_EXAM_ERR_ID = 5000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;

    private List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> reviewTests = Collections.emptyList();
    private final List<EveAdminModels.AdminGeneratedTestItem> filteredTests = new ArrayList<>();
    private final List<EveAdminModels.AdminExamItem> failedExams = new ArrayList<>();
    private final Map<String, EveAdminModels.AdminExamItem> examMap = new HashMap<>();

    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);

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
    public boolean onBackPressed(boolean invoked) {
        if (simpleActionBar != null && simpleActionBar.isSearchFieldVisible()) {
            if (invoked) simpleActionBar.closeSearchField();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        EveAdminRepository.ExamsCatalogData cached = repo.getCachedExamsCatalog();
        if (cached != null) {
            ingestCatalog(cached);
            loading = false;
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Test Review Queue",
                loading ? "Loading..." : (filteredTests.size() + " pending review"),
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
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search test or exam", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
        }

        fragmentView = chrome.rootView;
        reload();
        return chrome.rootView;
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

    private void ingestCatalog(EveAdminRepository.ExamsCatalogData data) {
        exams = data.exams;
        examMap.clear();
        failedExams.clear();
        for (EveAdminModels.AdminExamItem ex : exams) {
            examMap.put(ex.id, ex);
            if ("failed".equalsIgnoreCase(ex.lastGenerationStatus) || !TextUtils.isEmpty(ex.lastGenerationError)) {
                failedExams.add(ex);
            }
        }
        List<EveAdminModels.AdminGeneratedTestItem> queue = new ArrayList<>();
        for (EveAdminModels.AdminGeneratedTestItem test : data.generatedTests) {
            if (!test.isLive() || !TextUtils.isEmpty(test.validationError)) {
                queue.add(test);
            }
        }
        reviewTests = queue;
    }

    private void reload() {
        if (destroyed) return;
        loading = reviewTests.isEmpty() && failedExams.isEmpty();
        errorText = "";
        if (loading) updateList();

        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed) return;
                loading = false;
                autoSync.markSynced();
                if (data != null) {
                    ingestCatalog(data);
                }
                applyFilter();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loading = false;
                autoSync.markSynced();
                errorText = message != null ? message : "Unable to load review queue.";
                EveErrorReporter.reportAsyncFailure("EveAdminGeneratedTestsReviewFragment", "reload", errorText, httpStatus);
                if (!reviewTests.isEmpty()) {
                    BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this).createErrorBulletin(errorText).show();
                }
                updateList();
            }
        });
    }

    private void applyFilter() {
        filteredTests.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AdminGeneratedTestItem t : reviewTests) {
            if (q.isEmpty()
                    || t.title.toLowerCase(Locale.US).contains(q)
                    || t.examName.toLowerCase(Locale.US).contains(q)
                    || t.status.toLowerCase(Locale.US).contains(q)) {
                filteredTests.add(t);
            }
        }
        if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(filteredTests.size() + " in queue • " + failedExams.size() + " gen errors");
        }
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
        if (chrome != null) {
            if (!loading && reviewTests.isEmpty() && failedExams.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Review Queue", errorText, this::reload);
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
                    "Retry Queue Sync",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && reviewTests.isEmpty() && failedExams.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        items.add(UItem.asHeader("Pending Review (" + filteredTests.size() + ")"));
        if (filteredTests.isEmpty()) {
            items.add(UItem.asShadow("All generated tests are reviewed and published."));
        } else {
            for (int i = 0; i < filteredTests.size(); i++) {
                EveAdminModels.AdminGeneratedTestItem t = filteredTests.get(i);
                EveAdminModels.AdminExamItem ex = examMap.get(t.examId);
                String statusBadge = !TextUtils.isEmpty(t.validationError)
                        ? "Flagged"
                        : ("rejected".equalsIgnoreCase(t.status) ? "Rejected" : "Draft");
                int badgeStyle = "rejected".equalsIgnoreCase(t.status) || !TextUtils.isEmpty(t.validationError)
                        ? EveAdminUiChrome.AvatarRowCell.BADGE_RED
                        : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE;
                StringBuilder sub = new StringBuilder();
                sub.append(!TextUtils.isEmpty(t.examName) ? t.examName : "Mock Test").append(" • ").append(t.questionCount).append(" Qs");
                if (!TextUtils.isEmpty(t.validationError)) {
                    sub.append(" • ").append(t.validationError);
                } else if (ex != null && !TextUtils.isEmpty(ex.lastGenerationStatus)) {
                    sub.append(" • Last gen: ").append(ex.lastGenerationStatus);
                    if (!TextUtils.isEmpty(ex.lastGenerationError)) {
                        sub.append(" (").append(ex.lastGenerationError).append(")");
                    }
                }
                items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                        BASE_TEST_ID + i,
                        t,
                        new EveAdminUiChrome.AvatarRowCell.Payload(
                                t.id, t.title, sub.toString(),
                                t.avatarUrl, t.avatarEmoji, t.avatarColor,
                                statusBadge, badgeStyle)));
            }
        }
        items.add(UItem.asShadow(null));

        if (!failedExams.isEmpty()) {
            items.add(UItem.asHeader("Recent Exam Generation Errors (" + failedExams.size() + ")"));
            for (int i = 0; i < failedExams.size(); i++) {
                EveAdminModels.AdminExamItem ex = failedExams.get(i);
                String err = !TextUtils.isEmpty(ex.lastGenerationError) ? ex.lastGenerationError : "Generation failed";
                items.add(SettingsActivity.SettingCell.Factory.of(
                        BASE_EXAM_ERR_ID + i,
                        IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                        R.drawable.msg_warning,
                        ex.examName,
                        "Status: " + ex.lastGenerationStatus + " • " + err,
                        "Studio"));
            }
            items.add(UItem.asShadow(null));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        if (item.id >= BASE_EXAM_ERR_ID) {
            int idx = item.id - BASE_EXAM_ERR_ID;
            if (idx >= 0 && idx < failedExams.size()) {
                presentFragment(new EveAdminExamPromptFragment(failedExams.get(idx), exams, this::reload));
            }
            return;
        }
        int idx = item.id - BASE_TEST_ID;
        if (idx >= 0 && idx < filteredTests.size()) {
            showReviewActions(filteredTests.get(idx), view);
        }
    }

    private boolean onLongClick(UItem item, View view, int position, float x, float y) {
        if (item == null || view == null) return false;
        int idx = item.id - BASE_TEST_ID;
        if (idx < 0 || idx >= filteredTests.size()) return false;
        showReviewActions(filteredTests.get(idx), view);
        return true;
    }

    private void showReviewActions(EveAdminModels.AdminGeneratedTestItem test, @Nullable View anchor) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        if (anchor != null) {
            ItemOptions options = ItemOptions.makeOptions(this, anchor);
            options.add(R.drawable.msg_view_file, "Preview Questions", () -> previewQuestions(test));
            options.add(R.drawable.ic_ab_done, "Approve (Publish Live)", () -> updateStatus(test, "approved"));
            options.add(R.drawable.msg_block, "Reject", true, () -> updateStatus(test, "rejected"));
            options.add(R.drawable.msg_retry, "Regenerate Test", () -> regenerateTest(test));
            options.show();
            return;
        }
        String[] actions = new String[] { "Preview Questions", "Approve (Publish Live)", "Reject", "Regenerate Test" };
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle(test.title)
                .setItems(actions, (d, which) -> {
                    if (which == 0) previewQuestions(test);
                    else if (which == 1) updateStatus(test, "approved");
                    else if (which == 2) updateStatus(test, "rejected");
                    else if (which == 3) regenerateTest(test);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create());
    }

    private void updateStatus(EveAdminModels.AdminGeneratedTestItem test, String nextStatus) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                        .createErrorBulletin(message != null ? message : "Status update failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateGeneratedTestStatus(token, test.id, nextStatus);
            repo.postSuccess(cb, "approved".equals(nextStatus) ? "Approved and published live" : "Test rejected");
        });
    }

    private void regenerateTest(EveAdminModels.AdminGeneratedTestItem test) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Regenerate Mock Test")
                .setMessage("Generate a fresh draft for \"" + test.title + "\" using the exam's AI Prompt settings?")
                .setPositiveButton("Regenerate", (d, w) -> {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Regenerating test...").show();
                    EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
                        @Override
                        public void onSuccess(JSONObject data) {
                            if (destroyed) return;
                            String newTitle = data != null ? data.optString("title", "New draft") : "New draft";
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, "Created " + newTitle).show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            if (destroyed) return;
                            BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                    .createErrorBulletin(message != null ? message : "Regeneration failed.").show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.regenerateGeneratedTest(token, test.id)));
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .show();
    }

    private void previewQuestions(EveAdminModels.AdminGeneratedTestItem test) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.AdminQuestionItem> qs) {
                        if (destroyed) return;
                        Activity act = getParentActivity();
                        if (act == null) return;
                        StringBuilder sb = new StringBuilder();
                        if (!TextUtils.isEmpty(test.validationError)) {
                            sb.append("Validation Issue: ").append(test.validationError).append("\n\n");
                        }
                        int max = qs != null ? Math.min(qs.size(), 10) : 0;
                        for (int i = 0; i < max; i++) {
                            EveAdminModels.AdminQuestionItem q = qs.get(i);
                            if (q == null) continue;
                            sb.append(i + 1).append(". ").append(q.questionText);
                            if (!TextUtils.isEmpty(q.correctAnswer)) {
                                sb.append(" [Ans: ").append(q.correctAnswer).append("]");
                            }
                            sb.append("\n\n");
                        }
                        if (qs != null && qs.size() > max) {
                            sb.append("...and ").append(qs.size() - max).append(" more question(s).");
                        }
                        if (sb.length() == 0) {
                            sb.append("No preview questions available for this test.");
                        }
                        new AlertDialog.Builder(act, getResourceProvider())
                                .setTitle(test.title)
                                .setMessage(sb.toString().trim())
                                .setPositiveButton("Approve Live", (d, w) -> updateStatus(test, "approved"))
                                .setNeutralButton("Regenerate", (d, w) -> regenerateTest(test))
                                .setNegativeButton(LocaleController.getString(R.string.Close), null)
                                .show();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        BulletinFactory.of(EveAdminGeneratedTestsReviewFragment.this)
                                .createErrorBulletin(message != null ? message : "Unable to load question preview.").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchGeneratedTestQuestions(token, test.id)));
    }
}
