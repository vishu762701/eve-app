package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.text.InputType;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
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
import org.telegram.ui.Cells.NotificationsCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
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
import java.util.List;
import java.util.Locale;

/**
 * Edge-to-Edge Exam-scoped Mock Tests manager for EVE Admin Control Center.
 */
public class EveAdminGeneratedTestsFragment extends BaseFragment {

    public static final int KIND_ALL = 0;
    public static final int KIND_FULL = 1;
    public static final int KIND_TOPIC = 2;
    public static final int KIND_PYQ = 3;

    private static final int MENU_SEARCH = 1;
    private static final int MENU_ADD = 2;
    private static final int MENU_MORE = 3;
    private static final int SUB_APPLY_DP_ALL = 4;
    private static final int SUB_BULK_DP_PLAYBACK = 5;
    private static final int SUB_FILTER_CATEGORY = 6;

    private static final int ID_RETRY = 101;
    private static final int ID_OPEN_REVIEW_QUEUE = 102;
    private static final int BASE_EXAM_ID = 500;
    private static final int BASE_TEST_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable
    private final EveAdminModels.AdminExamItem scopedExam;
    private int kindFilter;
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;
    private EveTelegramAvatarPicker testAvatarPicker;
    @Nullable
    private EveAdminModels.AdminGeneratedTestItem pendingAvatarTest;
    private boolean bulkApplyAllMode = false;

    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private String searchQuery = "";
    private List<EveAdminModels.AdminExamItem> exams = Collections.emptyList();
    private List<EveAdminModels.AdminGeneratedTestItem> allTests = Collections.emptyList();
    private final List<EveAdminModels.AdminExamItem> filteredDirectoryExams = new ArrayList<>();
    private final List<EveAdminModels.AdminGeneratedTestItem> filteredTests = new ArrayList<>();
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    public EveAdminGeneratedTestsFragment() {
        this(null, KIND_ALL);
    }

    public EveAdminGeneratedTestsFragment(@Nullable EveAdminModels.AdminExamItem scopedExam) {
        this(scopedExam, KIND_ALL);
    }

    public EveAdminGeneratedTestsFragment(@Nullable EveAdminModels.AdminExamItem scopedExam, int kindFilter) {
        this.scopedExam = scopedExam;
        this.kindFilter = kindFilter;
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
    public boolean onBackPressed(boolean invoked) {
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

        EveAdminRepository.ExamsCatalogData cachedCatalog = repo.getCachedExamsCatalog();
        if (cachedCatalog != null && !cachedCatalog.generatedTests.isEmpty()) {
            exams = cachedCatalog.exams;
            allTests = cachedCatalog.generatedTests;
            loading = false;
        } else {
            EveAdminModels.DashboardSnapshot cached = repo.getCachedSnapshot();
            if (cached != null) {
                exams = cached.exams;
                allTests = cached.generatedTests;
                loading = allTests.isEmpty();
            }
        }
        if (allTests.isEmpty() && scopedExam != null) {
            List<EveAdminModels.AdminGeneratedTestItem> cachedScoped = repo.getCachedGeneratedTests(scopedExam.id);
            if (cachedScoped != null && !cachedScoped.isEmpty()) {
                allTests = cachedScoped;
                loading = false;
            }
        }

        testAvatarPicker = new EveTelegramAvatarPicker(this, true, new EveTelegramAvatarPicker.Delegate() {
            @Override
            public void onAvatarCaptured(@NonNull byte[] imageBytes, @NonNull String mimeType, @Nullable Bitmap previewBitmap) {
                if (bulkApplyAllMode && scopedExam != null) {
                    bulkApplyAllMode = false;
                    applyCustomDpToAllScopedTests(imageBytes, mimeType, null);
                } else if (pendingAvatarTest != null) {
                    uploadTestAvatar(pendingAvatarTest, imageBytes, mimeType, null);
                }
            }

            @Override
            public void onAnimatedEmojiAvatarCaptured(
                    long documentId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                if (bulkApplyAllMode && scopedExam != null) {
                    bulkApplyAllMode = false;
                    applyCustomDpToAllScopedTests(fallbackPngBytes, mimeType, descriptor);
                } else if (pendingAvatarTest != null) {
                    uploadTestAvatar(pendingAvatarTest, fallbackPngBytes, mimeType, descriptor);
                }
            }

            @Override
            public void onAnimatedStickerAvatarCaptured(
                    long stickersetId,
                    long stickersetAccessHash,
                    @Nullable String stickersetShortName,
                    long stickerId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                String descriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                        stickersetId, stickersetAccessHash, stickersetShortName, stickerId, backgroundColors, null);
                if (bulkApplyAllMode && scopedExam != null) {
                    bulkApplyAllMode = false;
                    applyCustomDpToAllScopedTests(fallbackPngBytes, mimeType, descriptor);
                } else if (pendingAvatarTest != null) {
                    uploadTestAvatar(pendingAvatarTest, fallbackPngBytes, mimeType, descriptor);
                }
            }

            @Override
            public void onAvatarRemoved() {
                bulkApplyAllMode = false;
                if (pendingAvatarTest != null) {
                    removeTestAvatar(pendingAvatarTest);
                }
            }
        });

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Tests",
                EveAnimatedEmojiHelper.stripMarkupToPlainText(scopedExam != null ? scopedExam.examName : "All exams"),
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_ADD) {
                            if (scopedExam != null) {
                                EveAdminUiChrome.safePresentFragment(EveAdminGeneratedTestsFragment.this, new EveAdminExamPromptFragment(
                                        scopedExam, exams, EveAdminGeneratedTestsFragment.this::reload));
                            } else {
                                EveAdminExamPromptFragment.openPicker(
                                        EveAdminGeneratedTestsFragment.this,
                                        exams,
                                        EveAdminGeneratedTestsFragment.this::reload);
                            }
                        } else if (id == SUB_APPLY_DP_ALL && scopedExam != null) {
                            showApplyDpToAllScopedTestsDialog();
                        } else if (id == SUB_BULK_DP_PLAYBACK && scopedExam != null) {
                            showBulkDpPlaybackForScopedTestsDialog();
                        } else if (id == SUB_FILTER_CATEGORY && scopedExam != null) {
                            showFilterCategoryDialog();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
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
            searchItem.setSearchFieldHint(scopedExam != null ? "Search mock tests" : "Search exams");
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
            if (scopedExam != null) {
                SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
                moreItem.setContentDescription("More options");
                moreItem.addSubItem(SUB_FILTER_CATEGORY, R.drawable.msg_list, "Filter Category (All / Full / Topic / PYQ)");
                moreItem.addSubItem(SUB_APPLY_DP_ALL, R.drawable.msg_photos, "Apply DP to All Mock Tests");
                moreItem.addSubItem(SUB_BULK_DP_PLAYBACK, R.drawable.msg_emoji_activities, "DP Animation for All Tests");
            }
        }

        applyFilter();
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
    public void onResume() {
        super.onResume();
        if (testAvatarPicker != null) {
            testAvatarPicker.onResume();
        }
        autoSync.onResume();
    }

    @Override
    public void onPause() {
        if (testAvatarPicker != null) {
            testAvatarPicker.onPause();
        }
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        autoSync.destroy();
        if (chrome != null && chrome.rootView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) chrome.rootView).destroyEmojiFields();
        }
        if (testAvatarPicker != null) {
            testAvatarPicker.destroy();
            testAvatarPicker = null;
        }
        super.onFragmentDestroy();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (testAvatarPicker != null) {
            testAvatarPicker.onActivityResult(requestCode, resultCode, data);
        }
        super.onActivityResultFragment(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        if (testAvatarPicker != null) {
            testAvatarPicker.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
        super.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
    }

    private void reload() {
        if (destroyed) {
            return;
        }
        loading = scopedExam == null ? exams.isEmpty() : allTests.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed) {
                    return;
                }
                loading = false;
                autoSync.markSynced();
                if (data != null) {
                    exams = data.exams;
                    allTests = data.generatedTests;
                }
                applyFilter();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) {
                    return;
                }
                loading = false;
                autoSync.markSynced();
                errorText = message != null ? message : "Unable to load mock tests.";
                EveErrorReporter.reportAsyncFailure("EveAdminGeneratedTestsFragment", "loadGeneratedTests", errorText, httpStatus);
                if (!allTests.isEmpty()) {
                    BulletinFactory.of(EveAdminGeneratedTestsFragment.this).createErrorBulletin(errorText).show();
                }
                updateList();
            }
        });
    }

    private void applyFilter() {
        filteredDirectoryExams.clear();
        filteredTests.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        if (scopedExam == null) {
            for (EveAdminModels.AdminExamItem exam : exams) {
                if (exam == null) continue;
                String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).toLowerCase(Locale.US);
                String cat = exam.category != null ? exam.category.toLowerCase(Locale.US) : "";
                if (q.isEmpty() || plainName.contains(q) || cat.contains(q)) {
                    filteredDirectoryExams.add(exam);
                }
            }
    @NonNull
    public static List<EveAdminModels.AdminGeneratedTestItem> filterScopedTestsByKindAndQuery(
            @Nullable List<EveAdminModels.AdminGeneratedTestItem> source,
            @Nullable String examId,
            int kindFilter,
            @Nullable String query) {
        List<EveAdminModels.AdminGeneratedTestItem> out = new ArrayList<>();
        if (source == null || TextUtils.isEmpty(examId)) {
            return out;
        }
        String q = query != null ? query.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AdminGeneratedTestItem test : source) {
            if (test == null || !examId.equals(test.examId)) {
                continue;
            }
            if (kindFilter == KIND_FULL && (test.isTopicWise() || test.isPyq())) {
                continue;
            }
            if (kindFilter == KIND_TOPIC && !test.isTopicWise()) {
                continue;
            }
            if (kindFilter == KIND_PYQ && !test.isPyq()) {
                continue;
            }
            String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title).toLowerCase(Locale.US);
            String plainExamName = EveAnimatedEmojiHelper.stripMarkupToPlainText(test.examName).toLowerCase(Locale.US);
            if (q.isEmpty()
                    || plainTitle.contains(q)
                    || plainExamName.contains(q)
                    || test.testNumber.toLowerCase(Locale.US).contains(q)
                    || test.topicTitle.toLowerCase(Locale.US).contains(q)) {
                out.add(test);
            }
        }
        return out;
    }

    private void applyFilter() {
        String q = searchQuery.trim().toLowerCase(Locale.US);
        filteredDirectoryExams.clear();
        filteredTests.clear();
        if (scopedExam == null) {
            for (EveAdminModels.AdminExamItem exam : exams) {
                String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName).toLowerCase(Locale.US);
                if (q.isEmpty()
                        || plainName.contains(q)
                        || exam.category.toLowerCase(Locale.US).contains(q)) {
                    filteredDirectoryExams.add(exam);
                }
            }
            if (simpleActionBar != null) {
                simpleActionBar.setSubtitle(filteredDirectoryExams.size() + " exams \u2022 " + allTests.size() + " tests");
            }
            updateList();
            return;
        }
        filteredTests.addAll(filterScopedTestsByKindAndQuery(allTests, scopedExam.id, kindFilter, q));
        String scopedTitle = kindFilter == KIND_FULL
                ? "Full Mocks"
                : (kindFilter == KIND_TOPIC
                        ? "Topic-Wise Tests"
                        : (kindFilter == KIND_PYQ ? "PYQ Papers" : "Tests"));
        EveAdminUiChrome.setHeaderTitleAndSubtitle(
                simpleActionBar,
                scopedTitle,
                EveAnimatedEmojiHelper.stripMarkupToPlainText(scopedExam.examName) + " \u2022 " + filteredTests.size());
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            boolean isEmptyData = scopedExam == null ? exams.isEmpty() : allTests.isEmpty();
            if (!loading && isEmptyData && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Mock Tests", errorText, this::reload);
            } else if (scopedExam != null && !loading && filteredTests.isEmpty() && errorText.isEmpty()) {
                boolean searching = !searchQuery.trim().isEmpty();
                chrome.showEmptyState(
                        searching ? "No Mock Tests Found" : "No Mock Tests Yet",
                        searching ? ("No mock tests matched \"" + searchQuery.trim() + "\".")
                                : "Upload draft mock tests via EVE Remote MCP for this exam.",
                        searching ? StickerEmptyView.STICKER_TYPE_SEARCH : StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        searching ? null : "Exam Prompt & Setup",
                        searching ? null : () -> EveAdminUiChrome.safePresentFragment(
                                this, new EveAdminExamPromptFragment(scopedExam, exams, this::reload)));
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
                    "Retry Loading Tests",
                    errorText,
                    "Retry"));
        }

        if (scopedExam == null) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_OPEN_REVIEW_QUEUE,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_recent,
                    "Open Review Queue",
                    "Approve, reject & review draft mock tests",
                    null));

            if (loading && exams.isEmpty()) {
                for (int i = 0; i < 6; i++) {
                    items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
                }
                return;
            }

            items.add(UItem.asHeader("Select Exam (" + filteredDirectoryExams.size() + ")"));
            if (filteredDirectoryExams.isEmpty()) {
                items.add(UItem.asShadow(searchQuery.trim().isEmpty()
                        ? "No exams created yet. Create an exam first or tap + to generate a test."
                        : "No exams matched \"" + searchQuery.trim() + "\"."));
                return;
            }

            for (int i = 0; i < filteredDirectoryExams.size(); i++) {
                EveAdminModels.AdminExamItem exam = filteredDirectoryExams.get(i);
                int totalForExam = 0;
                int liveForExam = 0;
                for (EveAdminModels.AdminGeneratedTestItem test : allTests) {
                    if (test != null && exam.id.equals(test.examId)) {
                        totalForExam++;
                        if (test.isLive()) {
                            liveForExam++;
                        }
                    }
                }
                String categoryPart = !TextUtils.isEmpty(exam.category) ? exam.category + " \u2022 " : "";
                String subtitle = categoryPart + liveForExam + " live / " + totalForExam + " total";
                String badge = totalForExam == 1 ? "1 test" : (totalForExam + " tests");
                items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                        BASE_EXAM_ID + i,
                        exam,
                        new EveAdminUiChrome.AvatarRowCell.Payload(
                                exam.id,
                                exam.examName,
                                subtitle,
                                exam.avatarUrl,
                                exam.avatarEmoji,
                                exam.avatarColor,
                                badge,
                                liveForExam > 0
                                        ? EveAdminUiChrome.AvatarRowCell.BADGE_BLUE
                                        : EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL)));
            }
            return;
        }

        if (loading && allTests.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (filteredTests.isEmpty()) {
            items.add(UItem.asShadow(searchQuery.trim().isEmpty()
                    ? "No mock tests for this exam yet."
                    : "No mock tests matched \"" + searchQuery.trim() + "\"."));
            return;
        }

        for (int i = 0; i < filteredTests.size(); i++) {
            EveAdminModels.AdminGeneratedTestItem test = filteredTests.get(i);
            boolean live = test.isLive();
            String subtitle = test.getTestKindDisplayLabel() + " \u2022 " + test.questionCount + " Qs";
            String badge = live ? "Live" : "Draft";
            items.add(EveAdminUiChrome.AvatarRowCell.Factory.of(
                    BASE_TEST_ID + i,
                    test,
                    new EveAdminUiChrome.AvatarRowCell.Payload(
                            test.id,
                            test.title,
                            subtitle,
                            test.avatarUrl,
                            test.avatarEmoji,
                            test.avatarColor,
                            badge,
                            live
                                    ? EveAdminUiChrome.AvatarRowCell.BADGE_GREEN
                                    : EveAdminUiChrome.AvatarRowCell.BADGE_RED)));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_OPEN_REVIEW_QUEUE) {
            EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsReviewFragment());
        } else if (item.id >= BASE_EXAM_ID && item.id < BASE_TEST_ID) {
            int idx = item.id - BASE_EXAM_ID;
            if (idx >= 0 && idx < filteredDirectoryExams.size()) {
                EveAdminUiChrome.safePresentFragment(this, new EveAdminGeneratedTestsFragment(filteredDirectoryExams.get(idx)));
            }
        } else if (item.id >= BASE_TEST_ID) {
            int idx = item.id - BASE_TEST_ID;
            if (idx >= 0 && idx < filteredTests.size()) {
                showTestActions(filteredTests.get(idx));
            }
        }
    }

    private void showTestActions(EveAdminModels.AdminGeneratedTestItem test) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        boolean live = test.isLive();
        boolean hasAnimDp = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(test.avatarEmoji) != null;
        ArrayList<String> actionList = new ArrayList<>();
        ArrayList<Integer> iconList = new ArrayList<>();
        ArrayList<Boolean> destructiveList = new ArrayList<>();

        actionList.add(live ? "Move to Draft / Pause" : "Publish Live");
        iconList.add(live ? R.drawable.msg_archive : R.drawable.msg_folders);
        destructiveList.add(false);

        actionList.add("Category: " + test.getTestKindDisplayLabel());
        iconList.add(R.drawable.menu_tag_filter);
        destructiveList.add(false);

        actionList.add("Set Test Avatar");
        iconList.add(R.drawable.msg_photos);
        destructiveList.add(false);

        if (hasAnimDp) {
            actionList.add("DP Animation & Playback");
            iconList.add(R.drawable.msg_gif);
            destructiveList.add(false);
        }

        actionList.add("Schedule Release");
        iconList.add(R.drawable.msg_calendar2);
        destructiveList.add(false);

        actionList.add("View Questions");
        iconList.add(R.drawable.msg_list);
        destructiveList.add(false);

        actionList.add("Delete Test");
        iconList.add(R.drawable.msg_delete);
        destructiveList.add(true);

        CharSequence[] actions = actionList.toArray(new CharSequence[0]);
        int[] icons = new int[iconList.size()];
        boolean[] destructive = new boolean[destructiveList.size()];
        for (int i = 0; i < iconList.size(); i++) {
            icons[i] = iconList.get(i);
            destructive[i] = destructiveList.get(i);
        }
        EveAdminDialogUi.showIconActionSheet(
                this,
                EveAnimatedEmojiHelper.decode(test.title, null),
                actions,
                icons,
                destructive,
                which -> {
                    String picked = which >= 0 && which < actions.length ? actions[which].toString() : "";
                    if (picked.startsWith("Publish") || picked.startsWith("Move to Draft")) {
                        updateTestStatus(test, live ? "paused" : "live");
                    } else if (picked.startsWith("Category:")) {
                        showTestKindPicker(this, test, nextKind -> updateTestKind(test, nextKind));
                    } else if ("Set Test Avatar".equals(picked)) {
                        bulkApplyAllMode = false;
                        pendingAvatarTest = test;
                        if (testAvatarPicker != null) {
                            testAvatarPicker.open(!TextUtils.isEmpty(test.avatarUrl) || !TextUtils.isEmpty(test.avatarEmoji));
                        }
                    } else if ("DP Animation & Playback".equals(picked)) {
                        showTestAvatarAnimationDialog(test);
                    } else if ("Schedule Release".equals(picked)) {
                        showScheduleDialog(test);
                    } else if ("View Questions".equals(picked)) {
                        previewQuestions(test);
                    } else if ("Delete Test".equals(picked)) {
                        confirmDeleteTest(test);
                    }
                });
    }

    private void showTestAvatarAnimationDialog(EveAdminModels.AdminGeneratedTestItem initialTest) {
        Activity activity = getParentActivity();
        if (activity == null || initialTest == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        final String[] currentEmoji = new String[] { initialTest.avatarEmoji != null ? initialTest.avatarEmoji : "" };
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);

        NotificationsCheckCell animateCheck = new NotificationsCheckCell(activity, 21, 64, false, rp);
        animateCheck.setDrawLine(false);
        animateCheck.setAnimationsEnabled(true);
        TextSettingsCell playbackCell = new TextSettingsCell(activity, rp);

        Runnable syncUi = () -> {
            EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(currentEmoji[0]);
            boolean enabled = spec != null && spec.isAnimationEnabled();
            animateCheck.setTextAndValueAndCheck(
                    "Animate DP",
                    EveAdminDialogUi.formatAnimateDpRowSubtitle(spec),
                    enabled,
                    false);
            playbackCell.setVisibility(enabled ? View.VISIBLE : View.GONE);
            playbackCell.setTextAndValue(
                    "Animation Playback",
                    EveAnimatedEmojiHelper.getPlaybackModeLabel(spec != null ? spec.playbackMode : null),
                    false);
        };
        syncUi.run();

        final float[] lastTouchX = new float[] { -1f };
        animateCheck.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                    || event.getActionMasked() == MotionEvent.ACTION_UP) {
                lastTouchX[0] = event.getX();
            }
            return false;
        });
        animateCheck.setBackground(Theme.getSelectorDrawable(false));
        animateCheck.setOnClickListener(v -> EveAdminDialogUi.handleAnimateDpSplitRowClick(
                this,
                currentEmoji[0],
                v,
                lastTouchX[0],
                nextDescriptor -> {
                    currentEmoji[0] = nextDescriptor;
                    syncUi.run();
                    saveTestAvatarPlayback(initialTest, nextDescriptor);
                }));
        playbackCell.setBackground(Theme.getSelectorDrawable(false));
        playbackCell.setOnClickListener(v -> EveAdminDialogUi.showAvatarPlaybackPickerDialog(
                this,
                currentEmoji[0],
                nextDescriptor -> {
                    currentEmoji[0] = nextDescriptor;
                    syncUi.run();
                    saveTestAvatarPlayback(initialTest, nextDescriptor);
                }));

        container.addView(animateCheck, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        container.addView(playbackCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        showDialog(new AlertDialog.Builder(activity, rp)
                .setTitle("Test DP Animation")
                .setView(container)
                .setPositiveButton("Done", null)
                .create());
    }

    private void saveTestAvatarPlayback(EveAdminModels.AdminGeneratedTestItem test, @NonNull String nextDescriptor) {
        if (destroyed || test == null || TextUtils.isEmpty(nextDescriptor)) return;
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                String nextUrl = data != null ? data.optString("avatarUrl", test.avatarUrl) : test.avatarUrl;
                String nextEmoji = data != null ? data.optString("avatarEmoji", nextDescriptor) : nextDescriptor;
                int nextColor = data != null && !data.isNull("avatarColor")
                        ? data.optInt("avatarColor", test.avatarColor)
                        : test.avatarColor;
                applyOptimisticAvatar(test.id, nextUrl, nextEmoji, nextColor);
                repo.invalidateCache();
                EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(nextEmoji);
                String msg = spec != null && !spec.isAnimationEnabled()
                        ? "Test DP animation turned OFF"
                        : ("Test DP playback: " + EveAnimatedEmojiHelper.getPlaybackModeLabel(spec != null ? spec.playbackMode : null));
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to update test animation setting.").show();
            }
        };
        Integer colorArg = test.avatarColor >= 0 ? test.avatarColor : null;
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.setGeneratedTestAvatarEmoji(token, test.id, nextDescriptor, colorArg, true)));
    }

    private void uploadTestAvatar(EveAdminModels.AdminGeneratedTestItem test, byte[] bytes, String mimeType, @Nullable String avatarEmojiDescriptor) {
        boolean hasBytes = bytes != null && bytes.length > 0;
        boolean hasDescriptor = !TextUtils.isEmpty(avatarEmojiDescriptor);
        if (destroyed || test == null || (!hasBytes && !hasDescriptor)) return;
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                String nextUrl = data != null ? data.optString("avatarUrl", "") : "";
                String nextEmoji = data != null ? data.optString("avatarEmoji", avatarEmojiDescriptor != null ? avatarEmojiDescriptor : "")
                        : (avatarEmojiDescriptor != null ? avatarEmojiDescriptor : "");
                applyOptimisticAvatar(test.id, nextUrl, nextEmoji, -1);
                repo.invalidateCache();
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, "Mock test avatar updated").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to upload test avatar.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                hasBytes
                        ? repo.uploadGeneratedTestAvatarImage(token, test.id, bytes, mimeType, avatarEmojiDescriptor)
                        : repo.setGeneratedTestAvatarEmoji(token, test.id, avatarEmojiDescriptor, null, true)));
    }

    private void showApplyDpToAllScopedTestsDialog() {
        if (destroyed || scopedExam == null) return;
        int directCount = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (t != null && scopedExam.id.equals(t.examId)) {
                directCount++;
            }
        }
        EveAdminDialogUi.showBulkApplyDpChooserDialog(
                this,
                repo,
                scopedExam,
                directCount,
                () -> {
                    if (testAvatarPicker != null) {
                        pendingAvatarTest = null;
                        bulkApplyAllMode = true;
                        testAvatarPicker.open(false);
                    }
                },
                this::reload);
    }

    private void showBulkDpPlaybackForScopedTestsDialog() {
        if (destroyed || scopedExam == null) return;
        int animatedCount = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (t != null && scopedExam.id.equals(t.examId)
                    && EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(t.avatarEmoji) != null) {
                animatedCount++;
            }
        }
        EveAdminDialogUi.showBulkMockTestsPlaybackDialog(
                this,
                repo,
                scopedExam,
                animatedCount,
                this::reload);
    }

    private void applyCustomDpToAllScopedTests(byte[] bytes, String mimeType, @Nullable String avatarEmojiDescriptor) {
        boolean hasBytes = bytes != null && bytes.length > 0;
        boolean hasDescriptor = !TextUtils.isEmpty(avatarEmojiDescriptor);
        if (destroyed || scopedExam == null || (!hasBytes && !hasDescriptor)) return;
        int directCount = 0;
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            if (t != null && scopedExam.id.equals(t.examId)) {
                directCount++;
            }
        }
        EveAdminDialogUi.confirmAndUploadBulkMockTestDp(
                this,
                repo,
                scopedExam.id,
                directCount,
                bytes,
                mimeType,
                avatarEmojiDescriptor,
                this::reload);
    }

    private void removeTestAvatar(EveAdminModels.AdminGeneratedTestItem test) {
        if (destroyed || test == null) return;
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject data) {
                if (destroyed) return;
                applyOptimisticAvatar(test.id, "", "", -1);
                repo.invalidateCache();
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createSimpleBulletin(R.raw.ic_delete, "Test avatar removed").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to remove test avatar.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.deleteGeneratedTestAvatar(token, test.id)));
    }

    private void applyOptimisticAvatar(String testId, String url, String emoji, int color) {
        List<EveAdminModels.AdminGeneratedTestItem> updated = new ArrayList<>(allTests.size());
        for (EveAdminModels.AdminGeneratedTestItem t : allTests) {
            updated.add(t.id.equals(testId) ? t.withAvatar(url, emoji, color) : t);
        }
        allTests = updated;
        applyFilter();
    }

    private void updateTestStatus(EveAdminModels.AdminGeneratedTestItem test, String nextStatus) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                repo.invalidateCache();
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createErrorBulletin(message).show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.updateGeneratedTestStatus(token, test.id, nextStatus);
            repo.postSuccess(cb, "live".equals(nextStatus) ? "Test published live." : "Test moved to draft.");
        });
    }

    private void showFilterCategoryDialog() {
        CharSequence[] labels = new CharSequence[] {
                "All Tests",
                "Full Mocks",
                "Topic-Wise Tests",
                "PYQ Papers"
        };
        int[] icons = new int[] {
                R.drawable.msg_list,
                R.drawable.msg_list,
                R.drawable.msg_folders,
                R.drawable.msg_calendar2
        };
        boolean[] destructive = new boolean[] { false, false, false, false };
        EveAdminDialogUi.showIconActionSheet(
                this,
                "Filter Tests by Category",
                labels,
                icons,
                destructive,
                which -> {
                    int next = which == 1 ? KIND_FULL : (which == 2 ? KIND_TOPIC : (which == 3 ? KIND_PYQ : KIND_ALL));
                    if (kindFilter != next) {
                        kindFilter = next;
                        applyFilter();
                    }
                });
    }

    static void showTestKindPicker(
            @NonNull BaseFragment fragment,
            @NonNull EveAdminModels.AdminGeneratedTestItem test,
            @NonNull org.telegram.messenger.Utilities.Callback<String> onSelectedKind) {
        CharSequence[] labels = new CharSequence[] {
                "Full Mock" + (!test.isTopicWise() && !test.isPyq() ? " (Current)" : ""),
                "Topic-Wise" + (test.isTopicWise() ? " (Current)" : ""),
                "PYQ (Previous Year Questions)" + (test.isPyq() ? " (Current)" : "")
        };
        int[] icons = new int[] {
                R.drawable.msg_list,
                R.drawable.msg_folders,
                R.drawable.msg_calendar2
        };
        boolean[] destructive = new boolean[] { false, false, false };
        EveAdminDialogUi.showIconActionSheet(
                fragment,
                "Category: " + EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title),
                labels,
                icons,
                destructive,
                which -> {
                    String nextKind = which == 1 ? "topic" : (which == 2 ? "pyq" : "full");
                    onSelectedKind.run(nextKind);
                });
    }

    private void updateTestKind(EveAdminModels.AdminGeneratedTestItem test, String nextKind) {
        EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
            @Override
            public void onSuccess(String msg) {
                repo.invalidateCache();
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createSimpleBulletin(R.raw.contact_check, msg).show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                        .createErrorBulletin(message != null ? message : "Failed to update category.").show();
            }
        };
        String topicId = "topic".equals(nextKind) ? test.topicId : "";
        repo.runWithAdminToken(cb, token -> {
            repo.updateGeneratedTestKind(token, test.id, nextKind, topicId);
            String label = "pyq".equals(nextKind) ? "PYQ" : ("topic".equals(nextKind) ? "Topic-Wise" : "Full Mock");
            repo.postSuccess(cb, "Moved to " + label + ".");
        });
    }

    private void showScheduleDialog(EveAdminModels.AdminGeneratedTestItem test) {
        Activity activity = getParentActivity();
        if (activity == null) return;

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        container.setPadding(pad, dp(10), pad, dp(4));

        TextView label = new TextView(activity);
        label.setText("Release in how many hours? (0 = immediate)");
        label.setTextSize(13);
        label.setTextColor(Theme.getColor(Theme.key_dialogTextGray3, getResourceProvider()));
        container.addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        EditTextBoldCursor hoursInput = new EditTextBoldCursor(activity);
        hoursInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        hoursInput.setText("0");
        hoursInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider()));
        hoursInput.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, getResourceProvider()));
        hoursInput.setCursorColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, getResourceProvider()));
        container.addView(hoursInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog scheduleDialog = new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle("Schedule: " + EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title))
                .setView(container)
                .setPositiveButton("Schedule", (d, w) -> {
                    int hrs = 0;
                    try {
                        hrs = Math.max(0, Math.min(720, Integer.parseInt(hoursInput.getText().toString().trim())));
                    } catch (Throwable ignored) {
                        // Empty or non-numeric hours input safely defaults schedule delay to 0 hours.
                    }
                    final int finalHrs = hrs;
                    final long availableFrom = finalHrs == 0 ? 0L : System.currentTimeMillis() + finalHrs * 3_600_000L;
                    EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                        @Override
                        public void onSuccess(String msg) {
                            repo.invalidateCache();
                            BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                                    .createSimpleBulletin(R.raw.contact_check, msg).show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                                    .createErrorBulletin(message).show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.scheduleGeneratedTest(token, test.id, availableFrom);
                        repo.postSuccess(cb, finalHrs == 0
                                ? "Test scheduled for immediate availability."
                                : "Test scheduled in " + finalHrs + "h.");
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        scheduleDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(hoursInput));
        showDialog(scheduleDialog);
    }

    private void previewQuestions(EveAdminModels.AdminGeneratedTestItem test) {
        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.AdminQuestionItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.AdminQuestionItem> qs) {
                        Activity activity = getParentActivity();
                        if (activity == null) return;
                        StringBuilder sb = new StringBuilder();
                        sb.append(EveAnimatedEmojiHelper.stripMarkupToPlainText(test.examName.isEmpty() ? "Mock Test" : test.examName))
                                .append(" • ").append(qs.size()).append(" questions\n\n");
                        for (int i = 0; i < Math.min(qs.size(), 20); i++) {
                            EveAdminModels.AdminQuestionItem q = qs.get(i);
                            sb.append(i + 1).append(". ").append(q.questionText)
                                    .append("\n   Answer: ").append(q.correctAnswer).append("\n\n");
                        }
                        if (qs.size() > 20) {
                            sb.append("...and ").append(qs.size() - 20).append(" more questions.");
                        }
                        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                                .setTitle("Questions: " + EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title))
                                .setMessage(sb.toString().trim())
                                .setPositiveButton(LocaleController.getString(R.string.Close), null)
                                .create());
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                                .createErrorBulletin(message).show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchGeneratedTestQuestions(token, test.id)));
    }

    private void confirmDeleteTest(EveAdminModels.AdminGeneratedTestItem test) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        String safeTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(test.title);
        boolean live = test.isLive();
        String msg = (live ? "\u26A0 Warning: This mock test is currently LIVE for students.\n\n" : "")
                + "Delete \"" + safeTitle + "\" along with its sessions and student attempts permanently? This action cannot be undone.";
        showDialog(new AlertDialog.Builder(activity, getResourceProvider())
                .setTitle(live ? "Delete Live Mock Test?" : "Delete Mock Test?")
                .setMessage(msg)
                .setPositiveButton(LocaleController.getString(R.string.Delete), (d, w) -> {
                    EveAdminRepository.ResultCallback<String> cb = new EveAdminRepository.ResultCallback<String>() {
                        @Override
                        public void onSuccess(String msg) {
                            repo.invalidateCache();
                            BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                                    .createSimpleBulletin(R.raw.ic_delete, msg).show();
                            reload();
                        }

                        @Override
                        public void onError(String message, int httpStatus) {
                            BulletinFactory.of(EveAdminGeneratedTestsFragment.this)
                                    .createErrorBulletin(message).show();
                        }
                    };
                    repo.runWithAdminToken(cb, token -> {
                        repo.deleteGeneratedTest(token, test.id);
                        repo.postSuccess(cb, "Mock test deleted.");
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .makeRed(AlertDialog.BUTTON_POSITIVE)
                .create());
    }
}
