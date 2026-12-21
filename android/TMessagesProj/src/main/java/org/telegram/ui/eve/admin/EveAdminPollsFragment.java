package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.view.View;

import androidx.annotation.Nullable;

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
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.polls.EvePollModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen Telegram Admin Polls Manager using native Telegram SettingCell rows,
 * live results breakdown, status toggle, and confirmed deletion.
 */
public class EveAdminPollsFragment extends BaseFragment {

    private static final int MENU_SEARCH = 2;
    private static final int MENU_ADD = 1;

    private static final int ID_RETRY = 101;
    private static final int BASE_POLL_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private List<EveAdminModels.PollItem> polls = Collections.emptyList();
    private final List<EveAdminModels.PollItem> filteredPolls = new ArrayList<>();
    private String searchQuery = "";
    private boolean loading = true;
    private boolean destroyed = false;
    private String errorText = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::reload);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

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

        List<EveAdminModels.PollItem> cachedPolls = repo.getCachedPolls();
        if (cachedPolls != null && !cachedPolls.isEmpty()) {
            polls = cachedPolls;
            loading = false;
        }

        chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Student Quizzes",
                polls.isEmpty() ? "Loading..." : polls.size() + " quiz(zes)",
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            finishFragment();
                        } else if (id == MENU_ADD) {
                            EveAdminUiChrome.safePresentFragment(EveAdminPollsFragment.this, new EveAdminPollCreateFragment(EveAdminPollsFragment.this::reload));
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        applyFilter();

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            EveAdminUiChrome.attachSearchItem(menu, MENU_SEARCH, "Search quizzes", getResourceProvider(), q -> {
                searchQuery = q;
                applyFilter();
            });
            menu.addItem(MENU_ADD, R.drawable.msg_add, getResourceProvider());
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

    public void reload() {
        loading = polls.isEmpty();
        errorText = "";
        if (loading) {
            updateList();
        }

        EveAdminRepository.ResultCallback<List<EveAdminModels.PollItem>> cb =
                new EveAdminRepository.ResultCallback<List<EveAdminModels.PollItem>>() {
                    @Override
                    public void onSuccess(List<EveAdminModels.PollItem> data) {
                        if (destroyed) return;
                        loading = false;
                        errorText = "";
                        autoSync.markSynced();
                        polls = data != null ? data : Collections.emptyList();
                        applyFilter();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        autoSync.markSynced();
                        errorText = message != null ? message : "Unable to load polls.";
                        EveErrorReporter.reportAsyncFailure("EveAdminPollsFragment", "loadPolls", errorText, httpStatus);
                        if (!polls.isEmpty()) {
                            BulletinFactory.of(EveAdminPollsFragment.this).createErrorBulletin(errorText).show();
                        }
                        applyFilter();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchPolls(token)));
    }

    private void updateSubtitle() {
        if (simpleActionBar == null) return;
        if (!errorText.isEmpty() && polls.isEmpty()) {
            simpleActionBar.setSubtitle("Unable to load");
        } else {
            simpleActionBar.setSubtitle(polls.size() + " quiz(zes)");
        }
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
        if (chrome != null) {
            if (!loading && polls.isEmpty() && !errorText.isEmpty()) {
                chrome.showErrorState("Couldn't Load Student Quizzes", errorText, this::reload);
            } else if (!loading && filteredPolls.isEmpty() && errorText.isEmpty()) {
                boolean searching = !searchQuery.trim().isEmpty();
                chrome.showEmptyState(
                        searching ? "No Quizzes Found" : "No Student Quizzes Yet",
                        searching ? ("No quizzes matching \"" + searchQuery.trim() + "\".")
                                : "Create a Telegram Quiz or Poll to engage students in Announcements.",
                        searching ? StickerEmptyView.STICKER_TYPE_SEARCH : StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                        searching ? null : "Create Quiz",
                        searching ? null : () -> EveAdminUiChrome.safePresentFragment(
                                this, new EveAdminPollCreateFragment(this::reload)));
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
                    "Retry Loading Quizzes",
                    errorText,
                    "Retry"));
            items.add(UItem.asShadow(null));
        }

        if (loading && polls.isEmpty()) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (filteredPolls.isEmpty()) {
            items.add(UItem.asHeader("Student Quizzes"));
            items.add(UItem.asShadow(searchQuery.trim().isEmpty()
                    ? "No quizzes yet. Tap + in the top bar to create a Telegram Quiz."
                    : "No quizzes matching \"" + searchQuery.trim() + "\"."));
            return;
        }

        for (int i = 0; i < filteredPolls.size(); i++) {
            EveAdminModels.PollItem item = filteredPolls.get(i);
            if (item == null) continue;
            EvePollModel model = EvePollModel.fromAdminItem(item);
            CharSequence title = EveAnimatedEmojiHelper.decode(model.question, null);
            String kindLabel = model.isQuiz ? "Quiz" : "Poll";
            String statusLabel = model.active ? "Active" : "Closed";
            StringBuilder sub = new StringBuilder();
            sub.append(kindLabel).append(" • ").append(model.totalVotes).append(" vote(s)");
            if (model.isQuiz && model.accuracyPercent >= 0) {
                sub.append(" • ").append(model.accuracyPercent).append("% accuracy");
            }
            if (!"All Users".equalsIgnoreCase(model.targetCategory)) {
                sub.append(" • ").append(model.targetCategory);
            }
            if (model.isSilent) {
                sub.append(" • Silent");
            }
            if (model.isQuiz && !android.text.TextUtils.isEmpty(model.explanation)) {
                String cleanExp = EveAnimatedEmojiHelper.stripMarkupToPlainText(model.explanation);
                String snippet = cleanExp.length() > 180 ? (cleanExp.substring(0, 180).trim() + "... (Tap for full)") : cleanExp;
                sub.append("\n").append(snippet);
            }
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_POLL_ID + i,
                    model.active ? IconBackgroundColors.BLUE.top : IconBackgroundColors.GRAY.top,
                    model.active ? IconBackgroundColors.BLUE.bottom : IconBackgroundColors.GRAY.bottom,
                    model.isQuiz ? R.drawable.msg_list : R.drawable.msg_pollstop,
                    title,
                    sub.toString(),
                    statusLabel));
        }
        items.add(UItem.asShadow("Tap any quiz or poll to inspect live option counts, close/reopen, or delete."));
    }

    private void applyFilter() {
        filteredPolls.clear();
        String q = searchQuery != null ? searchQuery.trim().toLowerCase(Locale.US) : "";
        for (EveAdminModels.PollItem p : polls) {
            if (p == null) continue;
            String plainQ = EveAnimatedEmojiHelper.stripMarkupToPlainText(p.question).toLowerCase(Locale.US);
            if (q.isEmpty() || plainQ.contains(q)) {
                filteredPolls.add(p);
            }
        }
        updateSubtitle();
        updateList();
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            reload();
            return;
        }
        int idx = item.id - BASE_POLL_ID;
        if (idx < 0 || idx >= filteredPolls.size() || view == null) {
            return;
        }
        EvePollModel poll = EvePollModel.fromAdminItem(filteredPolls.get(idx));
        ItemOptions options = EveAdminUiChrome.applyRoundedPopupScrim(
                ItemOptions.makeOptions(this, view), listView, view, getResourceProvider());
        options.add(R.drawable.msg_stats, "View Results", () -> showPollResultsDialog(poll));
        options.add(
                poll.active ? R.drawable.msg_block : R.drawable.msg_text_check,
                poll.active ? "Close Poll" : "Reopen Poll",
                () -> togglePollStatus(poll));
        options.add(R.drawable.msg_delete, "Delete", true, () -> confirmDeletePoll(poll));
        options.show();
    }

    private void showPollResultsDialog(EvePollModel poll) {
        StringBuilder sb = new StringBuilder();
        sb.append(EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.question)).append("\n\n");
        for (int i = 0; i < poll.options.size(); i++) {
            int votes = poll.getOptionVotes(i);
            int pct = poll.totalVotes > 0 ? Math.round((votes * 100f) / poll.totalVotes) : 0;
            String opt = EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.options.get(i));
            boolean isCorrect = poll.isQuiz && poll.correctOptionIndex == i;
            sb.append(isCorrect ? "[Correct] " : "")
                    .append(opt)
                    .append(" — ")
                    .append(votes)
                    .append(" (")
                    .append(pct)
                    .append("%)\n");
        }
        if (poll.isQuiz && poll.accuracyPercent >= 0) {
            sb.append("\nOverall Accuracy: ").append(poll.accuracyPercent).append("%\n");
        }
        if (poll.isQuiz && !android.text.TextUtils.isEmpty(poll.explanation)) {
            sb.append("\nExplanation:\n").append(EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.explanation));
        }
        EveAdminDialogUi.showTextDialog(
                this,
                poll.isQuiz ? "Quiz Results (" + poll.totalVotes + " votes)" : "Poll Results (" + poll.totalVotes + " votes)",
                sb.toString().trim());
    }

    private void togglePollStatus(EvePollModel poll) {
        final boolean targetActive = !poll.active;
        final List<EveAdminModels.PollItem> previous = new ArrayList<>(polls);
        List<EveAdminModels.PollItem> optimistic = new ArrayList<>(polls.size());
        for (EveAdminModels.PollItem p : polls) {
            if (p.id.equals(poll.id)) {
                optimistic.add(new EveAdminModels.PollItem(
                        p.id, p.question, p.options, targetActive, p.totalVotes,
                        p.voteCounts, p.createdAt, p.endsAt, p.createdBy,
                        p.isQuiz, p.correctOptionIndex, p.explanation));
            } else {
                optimistic.add(p);
            }
        }
        polls = optimistic;
        applyFilter();

        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
            @Override
            public void onSuccess(Void data) {
                if (destroyed) return;
                BulletinFactory.of(EveAdminPollsFragment.this).createSimpleBulletin(
                        R.raw.contact_check, targetActive ? "Poll reopened" : "Poll closed").show();
                reload();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (destroyed) return;
                polls = previous;
                applyFilter();
                BulletinFactory.of(EveAdminPollsFragment.this).createErrorBulletin(
                        message != null ? message : "Status update failed.").show();
            }
        };
        repo.runWithAdminToken(cb, token -> {
            repo.setPollActive(token, poll.id, targetActive);
            repo.postSuccess(cb, null);
        });
    }

    private void confirmDeletePoll(EvePollModel poll) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, getResourceProvider());
        builder.setTitle("Delete Poll");
        builder.setMessage("Delete \"" + EveAnimatedEmojiHelper.stripMarkupToPlainText(poll.question) + "\" and all recorded votes?");
        builder.setPositiveButton("Delete", (d, w) -> {
            final List<EveAdminModels.PollItem> previous = new ArrayList<>(polls);
            List<EveAdminModels.PollItem> optimistic = new ArrayList<>(polls.size());
            for (EveAdminModels.PollItem p : polls) {
                if (!p.id.equals(poll.id)) {
                    optimistic.add(p);
                }
            }
            EveAdminUiChrome.runWithUndo(
                    this,
                    "Quiz deleted",
                    () -> {
                        polls = optimistic;
                        applyFilter();
                    },
                    () -> {
                        if (destroyed) return;
                        polls = previous;
                        applyFilter();
                    },
                    () -> {
                        EveAdminRepository.ResultCallback<Void> cb = new EveAdminRepository.ResultCallback<Void>() {
                            @Override
                            public void onSuccess(Void data) {
                                if (!destroyed) reload();
                            }

                            @Override
                            public void onError(String message, int httpStatus) {
                                if (destroyed) return;
                                polls = previous;
                                applyFilter();
                                BulletinFactory.of(EveAdminPollsFragment.this).createErrorBulletin(
                                        message != null ? message : "Delete failed.").show();
                            }
                        };
                        repo.runWithAdminToken(cb, token -> {
                            repo.deletePoll(token, poll.id);
                            repo.postSuccess(cb, null);
                        });
                    });
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        showDialog(builder.create());
    }
}
