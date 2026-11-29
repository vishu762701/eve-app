package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminExamDetailFragment;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Official Telegram Channel/Group-styled Sub-Exams feed matching {@code ChatActivity}
 * and {@link EveAnnouncementsFragment}: Telegram chat wallpaper surface, verified channel header,
 * pinned Exam Details + user progress card, Sub-Exam channel bubbles, and bottom channel bar.
 */
public class EveSubExamsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 2;
    private static final int SUB_LEADERBOARD = 101;
    private static final int SUB_HISTORY = 102;
    private static final int SUB_ANNOUNCEMENTS = 103;
    private static final int SUB_EXAM_INFO = 104;
    private static final int SUB_DOWNLOAD_SYLLABUS = 105;
    private static final int SUB_MANAGE_EXAM = 106;

    private static final int ID_PILL_OVERVIEW = 400;
    private static final int ID_PINNED_EXAM = 401;
    private static final int ID_PILL_SUBEXAMS = 402;
    private static final int ID_PILL_EMPTY = 403;
    private static final int BASE_SUB_ID = 1000;

    private final EveExamModels.ExamSummary parentExam;
    private UniversalRecyclerView listView;
    @Nullable
    private SizeNotifierFrameLayout chatRoot;
    @Nullable
    private View actionBarFadeViewRef;
    @Nullable
    private EveAdminUiChrome.AvatarHeaderHandle avatarHeader;
    @Nullable
    private EveExamChannelUi.ChannelBottomActionBar bottomBar;
    private int topInsetPx = 0;
    private int bottomInsetPx = 0;

    private List<EveExamModels.ExamSummary> allSubExams = Collections.emptyList();
    private final List<EveExamModels.ExamSummary> filtered = new ArrayList<>();
    private List<EveExamModels.AttemptResult> attemptHistory = Collections.emptyList();
    private String searchQuery = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::refreshFromRepo);

    public EveSubExamsFragment(@NonNull EveExamModels.ExamSummary parentExam) {
        this.parentExam = parentExam;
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

        allSubExams = EveExamRepository.getInstance().getSubExamsForParent(parentExam.id);
        attemptHistory = EveExamRepository.getInstance().getCachedAttemptHistory();
        applyFilter("");

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                parentExam.examName,
                buildParentMetaSubtitle(),
                false,
                false,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == SUB_LEADERBOARD) {
                            openParentLeaderboard();
                        } else if (id == SUB_HISTORY) {
                            presentFragment(new EveResultHistoryFragment());
                        } else if (id == SUB_ANNOUNCEMENTS) {
                            EveTelegramSessionManager.getInstance().openAnnouncementsDestination(EveSubExamsFragment.this);
                        } else if (id == SUB_EXAM_INFO) {
                            showExamInfoDialog();
                        } else if (id == SUB_DOWNLOAD_SYLLABUS) {
                            downloadParentSyllabus();
                        } else if (id == SUB_MANAGE_EXAM) {
                            openExamAdminDetail();
                        }
                    }
                },
                this::applyChatTheme
        );
        listView = chrome.listView;
        chatRoot = chrome.rootView;
        actionBarFadeViewRef = chrome.actionBarFadeView;
        EveExamChannelUi.configureChatSurface(chatRoot, listView, getResourceProvider());

        if (simpleActionBar != null) {
            avatarHeader = EveAdminUiChrome.attachAvatarActionBarHeader(
                    context,
                    simpleActionBar,
                    92,
                    getResourceProvider());
            if (avatarHeader != null) {
                avatarHeader.setVerified(true);
                avatarHeader.update(
                        parentExam.id,
                        parentExam.examName,
                        buildParentMetaSubtitle(),
                        parentExam.avatarUrl,
                        parentExam.avatarEmoji,
                        parentExam.avatarColor);
                avatarHeader.setOnClickListener(v -> onHeaderClicked());
            }

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SEARCH, R.drawable.outline_header_search, getResourceProvider())
                    .setIsSearchField(true)
                    .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                        @Override
                        public void onSearchExpand() {
                            applyFilter("");
                        }

                        @Override
                        public void onSearchCollapse() {
                            applyFilter("");
                        }

                        @Override
                        public void onTextChanged(EditText editText) {
                            applyFilter(editText.getText() != null ? editText.getText().toString() : "");
                        }
                    })
                    .setSearchFieldHint("Search sub-exams");

            SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
            moreItem.addSubItem(SUB_LEADERBOARD, R.drawable.msg_stats, LocaleController.getString(R.string.EveLeaderboard));
            moreItem.addSubItem(SUB_HISTORY, R.drawable.msg_recent, LocaleController.getString(R.string.EveResultHistory));
            moreItem.addSubItem(SUB_ANNOUNCEMENTS, R.drawable.msg_notifications, "Announcements & Polls");
            moreItem.addSubItem(SUB_EXAM_INFO, R.drawable.msg_info, "Exam Info");
            if (parentExam.hasSyllabus()) {
                moreItem.addSubItem(SUB_DOWNLOAD_SYLLABUS, R.drawable.msg_view_file, "Download Syllabus PDF");
            }
            if (EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS)) {
                moreItem.addSubItem(SUB_MANAGE_EXAM, R.drawable.msg_settings, "Manage Exam");
            }
        }

        attachBottomChannelBar(context);
        applyChatTheme();

        if (EveAdminConfig.isAdminAvailable() && EveAdminRepository.getInstance().getCachedSnapshot() == null) {
            EveAdminRepository.getInstance().loadDashboardAsync(new EveAdminRepository.ResultCallback<EveAdminModels.DashboardSnapshot>() {
                @Override
                public void onSuccess(EveAdminModels.DashboardSnapshot data) {
                }

                @Override
                public void onError(String message, int httpStatus) {
                }
            });
        }

        EveExamRepository.getInstance().loadAttemptHistory((list, err) -> {
            if (destroyed || list == null) return;
            attemptHistory = list;
            updateList();
        });

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    private void attachBottomChannelBar(@NonNull Context context) {
        if (chatRoot == null || bottomBar != null) {
            return;
        }
        bottomBar = new EveExamChannelUi.ChannelBottomActionBar(context, getResourceProvider());
        List<EveExamChannelUi.ChannelBottomActionBar.ActionSpec> actions = new ArrayList<>(Arrays.asList(
                new EveExamChannelUi.ChannelBottomActionBar.ActionSpec("\uD83C\uDFC6 Leaderboard", this::openParentLeaderboard),
                new EveExamChannelUi.ChannelBottomActionBar.ActionSpec("\uD83D\uDCCA History", () -> presentFragment(new EveResultHistoryFragment())),
                new EveExamChannelUi.ChannelBottomActionBar.ActionSpec("\uD83D\uDCE2 Channel", () ->
                        EveTelegramSessionManager.getInstance().openAnnouncementsDestination(EveSubExamsFragment.this))
        ));
        if (parentExam.hasSyllabus()) {
            actions.add(new EveExamChannelUi.ChannelBottomActionBar.ActionSpec("\uD83D\uDCC4 Syllabus", this::downloadParentSyllabus));
        }
        bottomBar.setActions(actions);
        chatRoot.addView(bottomBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        ViewCompat.setOnApplyWindowInsetsListener(chatRoot, (v, insets) -> {
            final Insets systemInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);
            topInsetPx = systemInsets.top;
            bottomInsetPx = systemInsets.bottom;
            EveAdminUiChrome.updateActionBarFadeHeight(actionBarFadeViewRef, topInsetPx);
            if (bottomBar != null) {
                bottomBar.setPadding(0, 0, 0, bottomInsetPx);
            }
            applyListPaddingForBottomBar();
            return WindowInsetsCompat.CONSUMED;
        });
        applyListPaddingForBottomBar();
    }

    private void applyListPaddingForBottomBar() {
        if (listView == null) return;
        int extraBottom = bottomBar != null ? dp(EveExamChannelUi.BOTTOM_BAR_HEIGHT_DP) : 0;
        BaseFragmentSimpleGlass.setListViewParams(listView, topInsetPx, bottomInsetPx + extraBottom, 0, 0);
    }

    private void applyChatTheme() {
        EveExamChannelUi.applyChatWallpaper(chatRoot, getResourceProvider());
        if (avatarHeader != null) {
            avatarHeader.updateColors();
        }
        if (bottomBar != null) {
            bottomBar.updateColors();
        }
        updateList();
    }

    private String buildParentMetaSubtitle() {
        return String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %d sub-exams",
                Math.max(1, parentExam.timeLimitMinutes),
                Math.max(1, parentExam.questionCount),
                allSubExams.size());
    }

    private void openParentLeaderboard() {
        String target = !TextUtils.isEmpty(parentExam.id) ? parentExam.id : "overall";
        String lbTitle = !TextUtils.isEmpty(parentExam.examName)
                ? parentExam.examName
                : LocaleController.getString(R.string.EveLeaderboard);
        presentFragment(new EveLeaderboardFragment(target, lbTitle));
    }

    private void downloadParentSyllabus() {
        if (parentExam.hasSyllabus()) {
            EvePdfHelper.downloadSyllabusPdf(
                    EveSubExamsFragment.this,
                    parentExam.id,
                    parentExam.examName,
                    parentExam.syllabusUrl,
                    parentExam.syllabusFileName);
        }
    }

    private void openExamAdminDetail() {
        EveAdminModels.AdminExamItem adminExam = EveAdminUiChrome.resolveAdminExamItem(parentExam);
        if (adminExam != null) {
            EveAdminRepository.ExamsCatalogData catalog = EveAdminRepository.getInstance().getCachedExamsCatalog();
            presentFragment(new EveAdminExamDetailFragment(
                    adminExam,
                    catalog != null ? catalog.generatedTests : null,
                    this::refreshFromRepo));
        }
    }

    private void onHeaderClicked() {
        if (EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS)) {
            openExamAdminDetail();
            return;
        }
        showExamInfoDialog();
    }

    private void showExamInfoDialog() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(LocaleController.getString(R.string.EveCategory)).append(": ").append(parentExam.category).append("\n");
        sb.append(LocaleController.getString(R.string.EveTimeLimit)).append(": ").append(parentExam.timeLimitMinutes).append(" min\n");
        sb.append(LocaleController.getString(R.string.EveQuestionsPerTest)).append(": ").append(parentExam.questionCount).append("\n");
        sb.append(LocaleController.getString(R.string.EveNegativeMarking)).append(": ").append(parentExam.negativeMarkingText).append("\n");
        sb.append("Sub-Exams: ").append(allSubExams.size());
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle(EveAnimatedEmojiHelper.decode(parentExam.examName, null));
        builder.setMessage(sb.toString());
        if (parentExam.hasSyllabus()) {
            builder.setNeutralButton("Syllabus PDF", (d, w) -> downloadParentSyllabus());
        }
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        showDialog(builder.create());
    }

    @Override
    public void onResume() {
        super.onResume();
        EveExamChannelUi.applyChatWallpaper(chatRoot, getResourceProvider());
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

    private void refreshFromRepo() {
        if (destroyed) return;
        EveExamRepository.getInstance().loadExams(true);
        allSubExams = EveExamRepository.getInstance().getSubExamsForParent(parentExam.id);
        EveExamRepository.getInstance().loadAttemptHistory((list, err) -> {
            if (destroyed || list == null) return;
            attemptHistory = list;
            updateList();
        });
        applyFilter(searchQuery);
    }

    private void applyFilter(String query) {
        searchQuery = query != null ? query.trim() : "";
        filtered.clear();
        String q = searchQuery.toLowerCase(Locale.US);
        for (EveExamModels.ExamSummary item : allSubExams) {
            if (item == null || item.isPaused()) continue;
            String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(item.examName).toLowerCase(Locale.US);
            if (q.isEmpty() || plainName.contains(q)
                    || item.category.toLowerCase(Locale.US).contains(q)) {
                filtered.add(item);
            }
        }
        if (avatarHeader != null) {
            String sub = q.isEmpty() ? buildParentMetaSubtitle() : (filtered.size() + " matching");
            avatarHeader.update(
                    parentExam.id, parentExam.examName, sub,
                    parentExam.avatarUrl, parentExam.avatarEmoji, parentExam.avatarColor);
        }
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (searchQuery.isEmpty()) {
            items.add(EveExamChannelUi.ChannelPillCell.Factory.of(ID_PILL_OVERVIEW, "Official Exam Channel"));
            EveExamChannelUi.UserExamOverview overview = EveExamChannelUi.computeUserExamOverview(
                    parentExam,
                    allSubExams,
                    null,
                    attemptHistory,
                    EveExamChannelUi.safeGetCachedProfile());
            items.add(EveExamChannelUi.PinnedExamInfoBubbleCell.Factory.of(
                    ID_PINNED_EXAM,
                    new EveExamChannelUi.PinnedExamInfoBubbleCell.Payload(
                            parentExam,
                            overview,
                            allSubExams.size(),
                            true,
                            new EveExamChannelUi.PinnedExamInfoBubbleCell.ActionListener() {
                                @Override
                                public void onLeaderboard() {
                                    openParentLeaderboard();
                                }

                                @Override
                                public void onHistory() {
                                    presentFragment(new EveResultHistoryFragment());
                                }

                                @Override
                                public void onAnnouncements() {
                                    EveTelegramSessionManager.getInstance().openAnnouncementsDestination(EveSubExamsFragment.this);
                                }

                                @Override
                                public void onSyllabus() {
                                    downloadParentSyllabus();
                                }
                            })));
        }

        if (filtered.isEmpty()) {
            String plainParent = EveAnimatedEmojiHelper.stripMarkupToPlainText(parentExam.examName);
            items.add(EveExamChannelUi.ChannelPillCell.Factory.of(
                    ID_PILL_EMPTY,
                    searchQuery.isEmpty()
                            ? ("No active sub-exams under " + plainParent)
                            : "No matching sub-exams found"));
            items.add(UItem.asSpace(dp(12)));
            return;
        }

        items.add(EveExamChannelUi.ChannelPillCell.Factory.of(
                ID_PILL_SUBEXAMS,
                searchQuery.isEmpty()
                        ? ("Sub-Exams \u2022 " + filtered.size())
                        : ("Matching Sub-Exams \u2022 " + filtered.size())));

        for (int i = 0; i < filtered.size(); i++) {
            EveExamModels.ExamSummary sub = filtered.get(i);
            EveExamChannelUi.SubExamProgress progress = EveExamChannelUi.computeSubExamProgress(sub.id, attemptHistory);
            items.add(EveExamChannelUi.SubExamChannelBubbleCell.Factory.of(
                    BASE_SUB_ID + i,
                    sub,
                    new EveExamChannelUi.SubExamChannelBubbleCell.Payload(parentExam, sub, progress)));
        }
        items.add(UItem.asSpace(dp(12)));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        int idx = item.id - BASE_SUB_ID;
        if (idx >= 0 && idx < filtered.size()) {
            presentFragment(new EveExamTestsFragment(filtered.get(idx)));
        }
    }
}
