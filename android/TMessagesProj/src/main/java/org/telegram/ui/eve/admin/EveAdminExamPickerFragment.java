package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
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
 * Shared Telegram-style Exam Picker used across AI Prompt Studio, Question Bank,
 * and Generate Test flows with native header search, animated exam avatars,
 * decoded emoji names, category badges, and a sticky "Last used" top section.
 */
public class EveAdminExamPickerFragment extends BaseFragment {

    private static final int MENU_SEARCH = 1;
    private static final int ID_RETRY = 101;
    private static final int ID_LAST_USED_ITEM = 500;
    private static final int BASE_EXAM_ID = 1000;

    public interface PickDelegate {
        void onExamPicked(
                @NonNull BaseFragment pickerFragment,
                @NonNull EveAdminModels.AdminExamItem exam,
                @NonNull List<EveAdminModels.AdminExamItem> allExams);
    }

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final String title;
    private final String emptySubtitle;
    private final String lastUsedPrefKey;
    private final PickDelegate delegate;

    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private ActionBarMenuItem searchItem;

    private List<EveAdminModels.AdminExamItem> allExams = new ArrayList<>();
    @Nullable private EveAdminModels.AdminExamItem lastUsedExam;
    private final List<EveAdminModels.AdminExamItem> otherExams = new ArrayList<>();

    private boolean loading = false;
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::refreshExams);
    private String errorText = "";
    private String searchQuery = "";
    private String lastUsedExamId = "";

    public EveAdminExamPickerFragment(
            @NonNull String title,
            @Nullable String subtitle,
            @NonNull String lastUsedPrefKey,
            @Nullable List<EveAdminModels.AdminExamItem> initialExams,
            @NonNull PickDelegate delegate) {
        this.title = title;
        this.emptySubtitle = subtitle != null ? subtitle : "";
        this.lastUsedPrefKey = lastUsedPrefKey;
        this.delegate = delegate;
        if (initialExams != null && !initialExams.isEmpty()) {
            this.allExams.addAll(initialExams);
        } else {
            EveAdminRepository.ExamsCatalogData cached = repo.getCachedExamsCatalog();
            if (cached != null && !cached.exams.isEmpty()) {
                this.allExams.addAll(cached.exams);
            } else {
                EveAdminModels.DashboardSnapshot snap = repo.getCachedSnapshot();
                if (snap != null && !snap.exams.isEmpty()) {
                    this.allExams.addAll(snap.exams);
                }
            }
        }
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

        SharedPreferences prefs = context.getSharedPreferences(
                EveAdminControlCenterActivity.PREFS_ADMIN_UI, Context.MODE_PRIVATE);
        lastUsedExamId = prefs.getString(lastUsedPrefKey, "");
        loading = allExams.isEmpty();

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                title,
                buildHeaderSubtitle(),
                true,
                true,
                this::fillItems,
                this::onClick,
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
            searchItem = EveAdminUiChrome.attachSearchItem(
                    menu,
                    MENU_SEARCH,
                    "Search exam name or category",
                    getResourceProvider(),
                    q -> {
                        searchQuery = q;
                        applyFilter();
                    });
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
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private String buildHeaderSubtitle() {
        if (!emptySubtitle.isEmpty() && !allExams.isEmpty()) {
            return emptySubtitle + " (" + allExams.size() + ")";
        }
        if (!allExams.isEmpty()) {
            return allExams.size() + " exams";
        }
        return emptySubtitle.isEmpty() ? "Choose an exam" : emptySubtitle;
    }

    private void refreshExams() {
        if (destroyed) return;
        loading = allExams.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }
        repo.loadExamsCatalogAsync(new EveAdminRepository.ResultCallback<EveAdminRepository.ExamsCatalogData>() {
            @Override
            public void onSuccess(EveAdminRepository.ExamsCatalogData data) {
                if (destroyed) return;
                loading = false;
                if (data != null && data.exams != null) {
                    allExams = new ArrayList<>(data.exams);
                }
                applyFilter();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                loading = false;
                errorText = message != null ? message : "Unable to load exams.";
                EveErrorReporter.reportAsyncFailure("EveAdminExamPickerFragment", "refreshExams", errorText, httpStatus);
                updateList();
            }
        });
    }

    private void applyFilter() {
        lastUsedExam = null;
        otherExams.clear();
        String query = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.AdminExamItem item : allExams) {
            if (item == null) continue;
            if (!query.isEmpty()) {
                String plainName = EveAnimatedEmojiHelper.stripMarkupToPlainText(item.examName).toLowerCase(Locale.US);
                String cat = item.category.toLowerCase(Locale.US);
                if (!plainName.contains(query) && !cat.contains(query)) {
                    continue;
                }
            }
            if (!TextUtils.isEmpty(lastUsedExamId) && lastUsedExamId.equals(item.id) && lastUsedExam == null) {
                lastUsedExam = item;
            } else {
                otherExams.add(item);
            }
        }
        if (searchItem != null) {
            searchItem.setVisibility(allExams.isEmpty() ? View.GONE : View.VISIBLE);
        }
        EveAdminUiChrome.setHeaderTitleAndSubtitle(simpleActionBar, title, buildHeaderSubtitle());
        updateList();
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome == null) return;
        if (!loading && allExams.isEmpty() && !errorText.isEmpty()) {
            chrome.showErrorState("Couldn't Load Exams", errorText, this::refreshExams);
        } else if (!loading && allExams.isEmpty()) {
            chrome.showEmptyState(
                    "No Exams Yet",
                    "Create an exam first under Exams & Syllabus.",
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    "Open Exams",
                    () -> EveAdminUiChrome.safePresentFragment(this, new EveAdminExamsFragment(), true));
        } else if (!loading && lastUsedExam == null && otherExams.isEmpty() && !searchQuery.trim().isEmpty()) {
            chrome.showEmptyState(
                    "No Exams Found",
                    "No exams matched \"" + searchQuery.trim() + "\".",
                    StickerEmptyView.STICKER_TYPE_SEARCH,
                    null,
                    null);
        } else {
            chrome.hideEmptyState();
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty() && allExams.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Exams",
                    errorText,
                    "Retry"));
            return;
        }

        if (loading && allExams.isEmpty()) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (lastUsedExam != null) {
            items.add(UItem.asHeader("Last used"));
            items.add(buildExamRow(ID_LAST_USED_ITEM, lastUsedExam));
            items.add(UItem.asShadow(null));
        }

        if (!otherExams.isEmpty()) {
            items.add(UItem.asHeader(lastUsedExam != null
                    ? ("All Exams (" + otherExams.size() + ")")
                    : ("Exams (" + otherExams.size() + ")")));
            for (int i = 0; i < otherExams.size(); i++) {
                items.add(buildExamRow(BASE_EXAM_ID + i, otherExams.get(i)));
            }
            items.add(UItem.asShadow(null));
        }
    }

    private UItem buildExamRow(int itemId, @NonNull EveAdminModels.AdminExamItem exam) {
        String prefix = !exam.parentExamId.trim().isEmpty() ? "Sub-exam \u2022 " : "";
        String sub = String.format(Locale.US, "%s%d Qs \u2022 %d min",
                prefix, exam.questionCount, exam.timeLimitMinutes);
        int badgeStyle = exam.isArchived()
                ? EveAdminUiChrome.AvatarRowCell.BADGE_NEUTRAL
                : (exam.isPaused() ? EveAdminUiChrome.AvatarRowCell.BADGE_ORANGE : EveAdminUiChrome.AvatarRowCell.BADGE_BLUE);
        return EveAdminUiChrome.AvatarRowCell.Factory.of(
                itemId,
                exam,
                new EveAdminUiChrome.AvatarRowCell.Payload(
                        exam.id,
                        exam.examName,
                        sub,
                        exam.avatarUrl,
                        exam.avatarEmoji,
                        exam.avatarColor,
                        exam.category,
                        badgeStyle));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RETRY) {
            refreshExams();
            return;
        }
        EveAdminModels.AdminExamItem picked = null;
        if (item.id == ID_LAST_USED_ITEM) {
            picked = lastUsedExam;
        } else if (item.id >= BASE_EXAM_ID) {
            int idx = item.id - BASE_EXAM_ID;
            if (idx >= 0 && idx < otherExams.size()) {
                picked = otherExams.get(idx);
            }
        }
        if (picked != null) {
            Activity act = getParentActivity();
            if (act != null && !TextUtils.isEmpty(lastUsedPrefKey)) {
                act.getSharedPreferences(EveAdminControlCenterActivity.PREFS_ADMIN_UI, Context.MODE_PRIVATE)
                        .edit()
                        .putString(lastUsedPrefKey, picked.id)
                        .apply();
            }
            delegate.onExamPicked(this, picked, Collections.unmodifiableList(allExams));
        }
    }
}
