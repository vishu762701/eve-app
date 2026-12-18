package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Clean Telegram Chat-List Sub-Exams screen with animated avatar header,
 * search, overflow menu, and edge-to-edge {@link EveExamChatRowCell} rows.
 */
public class EveSubExamsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int MENU_MORE = 2;
    private static final int SUB_LEADERBOARD = 101;
    private static final int SUB_HISTORY = 102;
    private static final int SUB_EXAM_INFO = 104;
    private static final int SUB_DOWNLOAD_SYLLABUS = 105;
    private static final int SUB_MANAGE_EXAM = 106;

    private static final int ID_EXAM_BANNER_SLOT = 999;
    private static final int BASE_SUB_ID = 1000;

    private final EveExamModels.ExamSummary parentExam;
    private UniversalRecyclerView listView;
    @Nullable
    private SizeNotifierFrameLayout chatRoot;
    @Nullable
    private EveAdminUiChrome.AvatarHeaderHandle avatarHeader;
    @Nullable
    private EveHomeBannerCarouselView examBannerCarousel;
    private List<org.telegram.ui.eve.admin.EveAdminModels.BannerItem> examBanners = Collections.emptyList();

    private List<EveExamModels.ExamSummary> allSubExams = Collections.emptyList();
    private final List<EveExamModels.ExamSummary> filtered = new ArrayList<>();
    private String searchQuery = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::refreshFromRepo);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadAdminSnapshotIfMissing);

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
                            EveAdminUiChrome.safePresentFragment(EveSubExamsFragment.this, new EveResultHistoryFragment());
                        } else if (id == SUB_EXAM_INFO) {
                            showExamInfoDialog();
                        } else if (id == SUB_DOWNLOAD_SYLLABUS) {
                            downloadParentSyllabus();
                        } else if (id == SUB_MANAGE_EXAM) {
                            openExamAdminDetail();
                        }
                    }
                },
                this::applyCleanTheme
        );
        listView = chrome.listView;
        chatRoot = chrome.rootView;
        examBannerCarousel = new EveHomeBannerCarouselView(context, getResourceProvider());
        examBannerCarousel.setHostFragment(this);
        examBannerCarousel.setLayoutParams(new androidx.recyclerview.widget.RecyclerView.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshExamBanners(false);

        if (simpleActionBar != null) {
            avatarHeader = EveAdminUiChrome.attachAvatarActionBarHeader(
                    context,
                    simpleActionBar,
                    92,
                    getResourceProvider());
            if (avatarHeader != null) {
                avatarHeader.setVerified(false);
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
            if (parentExam.enableLeaderboard) {
                moreItem.addSubItem(SUB_LEADERBOARD, R.drawable.msg_stats, LocaleController.getString(R.string.EveLeaderboard));
            }
            moreItem.addSubItem(SUB_HISTORY, R.drawable.msg_recent, LocaleController.getString(R.string.EveResultHistory));
            moreItem.addSubItem(SUB_EXAM_INFO, R.drawable.msg_info, "Exam Info");
            if (parentExam.hasSyllabus()) {
                moreItem.addSubItem(SUB_DOWNLOAD_SYLLABUS, R.drawable.msg_view_file, "Download Syllabus PDF");
            }
            if (EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_MANAGE_EXAMS)) {
                moreItem.addSubItem(SUB_MANAGE_EXAM, R.drawable.msg_settings, "Manage Exam");
            }
        }

        applyCleanTheme();

        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    private void loadAdminSnapshotIfMissing() {
        if (destroyed) {
            return;
        }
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
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    private void applyCleanTheme() {
        if (chatRoot == null && listView == null) {
            return;
        }
        int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite, getResourceProvider());
        if (chatRoot != null) {
            chatRoot.setBackgroundColor(bgColor);
        }
        if (listView != null) {
            listView.setBackgroundColor(bgColor);
        }
        if (avatarHeader != null) {
            avatarHeader.updateColors();
        }
        updateList();
    }

    private String buildParentMetaSubtitle() {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "%d min \u2022 %d Qs \u2022 %d sub-exams",
                Math.max(1, parentExam.timeLimitMinutes),
                Math.max(1, parentExam.questionCount),
                Math.max(allSubExams.size(), parentExam.subExamCount)));
        if (parentExam.liveTestCount > 0) {
            sb.append(" \u2022 ").append(parentExam.liveTestCount).append(" tests");
        }
        if (!TextUtils.isEmpty(parentExam.targetExamDate)) {
            sb.append(" \u2022 ").append(parentExam.targetExamDate);
        }
        return sb.toString();
    }

    private void openParentLeaderboard() {
        String target = !TextUtils.isEmpty(parentExam.id) ? parentExam.id : "overall";
        String lbTitle = !TextUtils.isEmpty(parentExam.examName)
                ? parentExam.examName
                : LocaleController.getString(R.string.EveLeaderboard);
        EveAdminUiChrome.safePresentFragment(this, new EveLeaderboardFragment(target, lbTitle));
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
            EveAdminUiChrome.safePresentFragment(this, new EveAdminExamDetailFragment(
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
            builder.setNegativeButton("Syllabus PDF", (d, w) -> downloadParentSyllabus());
        }
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        showDialog(builder.create());
    }

    @Override
    public void onResume() {
        super.onResume();
        applyCleanTheme();
        autoSync.onResume();
        if (examBannerCarousel != null) {
            refreshExamBanners(false);
            examBannerCarousel.onResumeCarousel();
        }
    }

    @Override
    public void onPause() {
        if (examBannerCarousel != null) {
            examBannerCarousel.onPauseCarousel();
        }
        autoSync.onPause();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        autoSync.destroy();
        if (examBannerCarousel != null) {
            examBannerCarousel.releaseCarousel();
        }
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void refreshExamBanners(boolean forceRefresh) {
        if (destroyed || parentExam == null) return;
        EveExamRepository repo = EveExamRepository.getInstance();
        examBanners = repo.getCachedBannersForPlacement(org.telegram.ui.eve.admin.EveAdminModels.BannerItem.PLACEMENT_EXAM, parentExam.id);
        if (examBannerCarousel != null) {
            examBannerCarousel.setBanners(examBanners);
        }
        repo.loadActiveBanners(forceRefresh, (ignored, err) -> {
            if (destroyed || parentExam == null) return;
            List<org.telegram.ui.eve.admin.EveAdminModels.BannerItem> latest =
                    repo.getCachedBannersForPlacement(org.telegram.ui.eve.admin.EveAdminModels.BannerItem.PLACEMENT_EXAM, parentExam.id);
            examBanners = latest;
            if (examBannerCarousel != null) {
                examBannerCarousel.setBanners(latest);
            }
            updateList();
        });
    }

    private void refreshFromRepo() {
        if (destroyed) return;
        EveExamRepository.getInstance().loadExams(true);
        allSubExams = EveExamRepository.getInstance().getSubExamsForParent(parentExam.id);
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
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        if (examBannerCarousel != null && !examBanners.isEmpty() && !EveExamRepository.getInstance().areBannersDisabled()) {
            items.add(UItem.asCustom(ID_EXAM_BANNER_SLOT, examBannerCarousel));
        }

        if (filtered.isEmpty()) {
            String plainParent = EveAnimatedEmojiHelper.stripMarkupToPlainText(parentExam.examName);
            items.add(UItem.asShadow(
                    searchQuery.isEmpty()
                            ? ("No active sub-exams under " + plainParent + ".")
                            : "No matching sub-exams found."));
            return;
        }

        for (int i = 0; i < filtered.size(); i++) {
            EveExamModels.ExamSummary sub = filtered.get(i);
            String subtitle = EveExamDialogsMapper.buildExamSubtitle(sub);
            String badge = sub.liveTestCount > 0
                    ? (sub.liveTestCount + (sub.liveTestCount == 1 ? " test" : " tests"))
                    : "";
            int badgeStyle = EveExamChatRowCell.BADGE_NEUTRAL;
            items.add(EveExamChatRowCell.Factory.of(
                    BASE_SUB_ID + i,
                    sub,
                    new EveExamChatRowCell.Payload(
                            sub.id,
                            sub.examName,
                            subtitle,
                            sub.avatarUrl,
                            sub.avatarEmoji,
                            sub.avatarColor,
                            badge,
                            badgeStyle)));
        }
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        int idx = item.id - BASE_SUB_ID;
        if (idx >= 0 && idx < filtered.size()) {
            EveAdminUiChrome.safePresentFragment(this, new EveExamTestsFragment(filtered.get(idx)));
        }
    }
}
