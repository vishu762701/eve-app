package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;

/**
 * Server-enforced Free vs Premium Gates editor with live preview summary.
 */
public class EveAdminPremiumGatesFragment extends BaseFragment {

    private static final int MENU_SAVE = 1;

    private static final int ID_RETRY = 100;
    private static final int ID_FREE_ATTEMPTS = 101;
    private static final int ID_LOCK_TOPIC = 102;
    private static final int ID_LOCK_PYQ = 103;
    private static final int ID_LOCK_EXPLANATIONS = 104;
    private static final int ID_LOCK_RANK = 105;
    private static final int ID_LOCK_CUTOFF = 106;
    private static final int ID_SUMMARY_PREVIEW = 107;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private UniversalRecyclerView listView;
    private EveAdminUiChrome.Chrome chrome;
    private boolean loading = true;
    private boolean saving = false;
    private boolean dirty = false;
    private boolean destroyed = false;
    private String errorText = "";

    private int freeAttemptsPerTest = 3;
    private boolean lockTopicTests = false;
    private boolean lockPyqTests = false;
    private boolean lockExplanations = false;
    private boolean lockRankAnalytics = false;
    private boolean lockCutoffAnalytics = false;

    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::reload);

    @Override public boolean onFragmentCreate() { return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate(); }
    @Override protected boolean useSimpleActionBar() { return true; }
    @Override protected boolean useFadeDrawableForActionBar() { return false; }
    @Nullable @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
    @Override public boolean isSupportEdgeToEdge() { return true; }
    @Override public boolean drawEdgeNavigationBar() { return false; }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (invoked && dirty) {
            EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);
        chrome = EveAdminUiChrome.setup(
                this, context, simpleActionBar, getBaseSimpleGlass(), glassEngine, getResourceProvider(),
                "Free vs Premium Gates", "Server-enforced locks", true,
                this::fillItems, this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (dirty) EveAdminUiChrome.showDiscardChangesDialog(EveAdminPremiumGatesFragment.this, EveAdminPremiumGatesFragment.this::finishFragment);
                            else finishFragment();
                        } else if (id == MENU_SAVE) {
                            saveGates();
                        }
                    }
                },
                null
        );
        listView = chrome.listView;
        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            menu.addItem(MENU_SAVE, R.drawable.ic_ab_done, getResourceProvider());
        }
        fragmentView = chrome.rootView;
        initialRefreshGate.scheduleAfterCreate(this);
        return chrome.rootView;
    }

    @Override public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
    }

    @Override public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void reload() {
        loading = true;
        errorText = "";
        updateList();
        EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminGatesModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminGatesModel>() {
                    @Override
                    public void onSuccess(EveAdminRevenueModels.AdminGatesModel data) {
                        if (destroyed || data == null) return;
                        loading = false;
                        dirty = false;
                        errorText = "";
                        freeAttemptsPerTest = data.freeAttemptsPerTest;
                        lockTopicTests = data.lockTopicTests;
                        lockPyqTests = data.lockPyqTests;
                        lockExplanations = data.lockExplanations;
                        lockRankAnalytics = data.lockRankAnalytics;
                        lockCutoffAnalytics = data.lockCutoffAnalytics;
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorText = !TextUtils.isEmpty(message) ? message : "Unable to load gates.";
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.revenue.fetchGates(token)));
    }

    private void saveGates() {
        if (saving) return;
        saving = true;
        EveAdminRevenueModels.AdminGatesModel payload = new EveAdminRevenueModels.AdminGatesModel(
                freeAttemptsPerTest, lockTopicTests, lockPyqTests,
                lockExplanations, lockRankAnalytics, lockCutoffAnalytics, 0L, ""
        );
        EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminGatesModel> cb =
                new EveAdminRepository.ResultCallback<EveAdminRevenueModels.AdminGatesModel>() {
                    @Override
                    public void onSuccess(EveAdminRevenueModels.AdminGatesModel data) {
                        if (destroyed) return;
                        saving = false;
                        dirty = false;
                        BulletinFactory.of(EveAdminPremiumGatesFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, "Premium gates saved").show();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        saving = false;
                        BulletinFactory.of(EveAdminPremiumGatesFragment.this)
                                .createErrorBulletin(message != null ? message : "Failed to save gates").show();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.revenue.updateGates(token, payload)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private String buildLiveSummary() {
        ArrayList<String> locked = new ArrayList<>();
        if (lockTopicTests) locked.add("Topic tests");
        if (lockPyqTests) locked.add("PYQ tests");
        if (lockExplanations) locked.add("Explanations");
        if (lockRankAnalytics) locked.add("Rank & percentile");
        if (lockCutoffAnalytics) locked.add("Cutoff analytics");
        String freeLine = "Free: " + freeAttemptsPerTest + " attempt(s)/test";
        String premLine = locked.isEmpty()
                ? "Premium: unlimited attempts only (no extra locks)"
                : "Premium unlocks: " + TextUtils.join(", ", locked);
        return freeLine + "\n" + premLine;
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        if (!errorText.isEmpty()) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY, IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry, "Retry Loading Gates", errorText, "Retry"));
        }

        if (loading) {
            for (int i = 0; i < 5; i++) items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            return;
        }

        items.add(UItem.asHeader("Global Attempt Limit"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_FREE_ATTEMPTS,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_recent,
                "Free Attempts per Test",
                "Tap to change default attempts allowed for free students",
                String.valueOf(freeAttemptsPerTest)
        ));
        items.add(UItem.asShadow("Active in-progress attempt sessions are never interrupted when gates change."));

        items.add(UItem.asHeader("Feature Locks"));
        items.add(UItem.asCheck(ID_LOCK_TOPIC, "Lock Topic Tests").setChecked(lockTopicTests));
        items.add(UItem.asCheck(ID_LOCK_PYQ, "Lock PYQ Tests").setChecked(lockPyqTests));
        items.add(UItem.asCheck(ID_LOCK_EXPLANATIONS, "Lock Detailed Explanations").setChecked(lockExplanations));
        items.add(UItem.asCheck(ID_LOCK_RANK, "Lock Rank & Percentile Analytics").setChecked(lockRankAnalytics));
        items.add(UItem.asCheck(ID_LOCK_CUTOFF, "Lock Cutoff Analytics").setChecked(lockCutoffAnalytics));
        items.add(UItem.asShadow("Explicit exam-level access rules and active grants override global defaults."));

        items.add(UItem.asHeader("What Free vs Premium Students Get"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SUMMARY_PREVIEW,
                IconBackgroundColors.GREEN.top, IconBackgroundColors.GREEN.bottom,
                R.drawable.msg_info,
                dirty ? "Unsaved Gate Preview" : "Live Gate Summary",
                buildLiveSummary(),
                dirty ? "Save" : "Live"
        ));
        items.add(UItem.asShadow("Tap the checkmark above to save and purge edge cache immediately."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) return;
        if (item.id == ID_RETRY) {
            reload();
        } else if (item.id == ID_FREE_ATTEMPTS) {
            showAttemptsPicker();
        } else if (item.id == ID_LOCK_TOPIC) {
            lockTopicTests = !lockTopicTests;
            dirty = true;
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(lockTopicTests);
            updateList();
        } else if (item.id == ID_LOCK_PYQ) {
            lockPyqTests = !lockPyqTests;
            dirty = true;
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(lockPyqTests);
            updateList();
        } else if (item.id == ID_LOCK_EXPLANATIONS) {
            lockExplanations = !lockExplanations;
            dirty = true;
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(lockExplanations);
            updateList();
        } else if (item.id == ID_LOCK_RANK) {
            lockRankAnalytics = !lockRankAnalytics;
            dirty = true;
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(lockRankAnalytics);
            updateList();
        } else if (item.id == ID_LOCK_CUTOFF) {
            lockCutoffAnalytics = !lockCutoffAnalytics;
            dirty = true;
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(lockCutoffAnalytics);
            updateList();
        } else if (item.id == ID_SUMMARY_PREVIEW && dirty) {
            saveGates();
        }
    }

    private void showAttemptsPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final CharSequence[] options = new CharSequence[]{"0 (Premium only)", "1", "2", "3 (Default)", "5", "10"};
        final int[] values = new int[]{0, 1, 2, 3, 5, 10};
        new AlertDialog.Builder(act, getResourceProvider())
                .setTitle("Free Attempts per Test")
                .setItems(options, (d, which) -> {
                    freeAttemptsPerTest = values[which];
                    dirty = true;
                    updateList();
                })
                .show();
    }
}
