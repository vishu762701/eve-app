package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Pure Telegram Java 8 Question Freshness & Anti-Repetition Engine screen for Leaf Exams & Sub-Exams.
 */
public class EveAdminQuestionFreshnessFragment extends BaseFragment {

    private static final int ID_SUMMARY_CARD = 100;
    private static final int ID_SCAN_NOW = 101;
    private static final int ID_RETRY = 102;
    private static final int BASE_PAIR_ID = 1000;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final EveAdminModels.AdminExamItem exam;

    private UniversalRecyclerView listView;
    @Nullable private LinearLayout summaryCardView;
    private EveAdminModels.QuestionFreshnessSummary summary =
            new EveAdminModels.QuestionFreshnessSummary("", 0, 0, 100.0, 0, 0, 0, null);
    private boolean loading = true;
    private boolean busy = false;
    private String errorMessage = "";
    private boolean destroyed = false;
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadFreshness);

    public EveAdminQuestionFreshnessFragment(@NonNull EveAdminModels.AdminExamItem exam) {
        this.exam = exam;
    }

    @NonNull
    public static String formatFreshnessHeadline(@Nullable EveAdminModels.QuestionFreshnessSummary summary) {
        if (summary == null || summary.totalQuestions == 0) {
            return "100% Unique \u2022 0 questions scanned";
        }
        String pct = summary.uniquenessPct == Math.rint(summary.uniquenessPct)
                ? String.valueOf((long) summary.uniquenessPct)
                : String.format(Locale.US, "%.1f", summary.uniquenessPct);
        return pct + "% Unique \u2022 " + summary.duplicateCount
                + (summary.duplicateCount == 1 ? " duplicate" : " duplicates");
    }

    @NonNull
    public static String formatDuplicatePairSubtitle(@NonNull EveAdminModels.DuplicatePairItem pair) {
        int pct = (int) Math.round(pair.similarityScore * 100.0);
        String source = "generated_test".equalsIgnoreCase(pair.sourceType) ? "Mock Test" : "Question Bank";
        String matched = pair.matchedQuestionText.length() > 75
                ? pair.matchedQuestionText.substring(0, 72) + "..."
                : pair.matchedQuestionText;
        return pct + "% match (" + source + ") \u2022 Matches: " + matched;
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
        summaryCardView = new LinearLayout(context);
        summaryCardView.setOrientation(LinearLayout.VERTICAL);
        summaryCardView.setPadding(dp(16), dp(14), dp(16), dp(14));

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "Question Freshness",
                EveAnimatedEmojiHelper.stripMarkupToPlainText(exam.examName),
                false,
                false,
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
                this::updateList
        );
        listView = chrome.listView;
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

    private void loadFreshness() {
        loading = true;
        errorMessage = "";
        updateList();
        EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary>() {
                    @Override
                    public void onSuccess(EveAdminModels.QuestionFreshnessSummary data) {
                        if (destroyed) return;
                        loading = false;
                        if (data != null) summary = data;
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        loading = false;
                        errorMessage = message != null ? message : "Failed to load freshness metrics.";
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchExamFreshness(token, exam.id)));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
        }
    }

    private void bindSummaryCard() {
        if (summaryCardView == null) return;
        Context ctx = summaryCardView.getContext();
        Theme.ResourcesProvider rp = getResourceProvider();
        summaryCardView.removeAllViews();
        summaryCardView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));

        TextView headline = new TextView(ctx);
        headline.setText(formatFreshnessHeadline(summary));
        headline.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        headline.setTypeface(AndroidUtilities.bold());
        headline.setTextColor(Theme.getColor(
                summary.duplicateCount > 0 ? Theme.key_color_orange : Theme.key_windowBackgroundWhiteGreenText, rp));
        summaryCardView.addView(headline, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = new String[] { "Uniqueness", "Duplicates", "Twisted", "Deep" };
        String pctStr = summary.uniquenessPct == Math.rint(summary.uniquenessPct)
                ? ((long) summary.uniquenessPct + "%")
                : String.format(Locale.US, "%.1f%%", summary.uniquenessPct);
        String[] values = new String[] {
                pctStr,
                String.valueOf(summary.duplicateCount),
                String.valueOf(summary.twistedCount),
                String.valueOf(summary.deepCount)
        };
        int bg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int titleClr = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int valClr = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        for (int i = 0; i < labels.length; i++) {
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            box.setPadding(dp(8), dp(10), dp(8), dp(10));
            box.setBackground(Theme.createRoundRectDrawable(dp(8), bg));

            TextView vTv = new TextView(ctx);
            vTv.setText(values[i]);
            vTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            vTv.setTypeface(AndroidUtilities.bold());
            vTv.setTextColor(valClr);
            box.addView(vTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            TextView lTv = new TextView(ctx);
            lTv.setText(labels[i]);
            lTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            lTv.setTextColor(titleClr);
            box.addView(lTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            row.addView(box, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 6, 0, 0, 0));
        }
        summaryCardView.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);
        if (loading && summary.totalQuestions == 0) {
            for (int i = 0; i < 4; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }

        if (!errorMessage.isEmpty() && summary.totalQuestions == 0) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Freshness Check",
                    errorMessage,
                    "Retry"));
            return;
        }

        if (summaryCardView != null) {
            bindSummaryCard();
            items.add(UItem.asCustom(ID_SUMMARY_CARD, summaryCardView));
        }
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_SCAN_NOW,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_retry,
                busy ? "Scanning Exam Questions..." : "Scan Exam Now",
                "Recomputes fingerprints, concept keys & near-duplicate pairs across bank & mock tests",
                busy ? "Wait" : "Scan"));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Near-Duplicate Pairs (" + summary.duplicatePairs.size() + ")"));
        if (summary.duplicatePairs.isEmpty()) {
            items.add(UItem.asShadow("All scanned questions are unique or deliberately marked as twisted/deep variations."));
            return;
        }

        for (int i = 0; i < summary.duplicatePairs.size(); i++) {
            EveAdminModels.DuplicatePairItem pair = summary.duplicatePairs.get(i);
            int pct = (int) Math.round(pair.similarityScore * 100.0);
            items.add(SettingsActivity.SettingCell.Factory.of(
                    BASE_PAIR_ID + i,
                    IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                    R.drawable.msg_warning,
                    pair.questionText,
                    formatDuplicatePairSubtitle(pair),
                    pct + "%"));
        }
        items.add(UItem.asShadow("Tap any pair to compare both questions side-by-side and resolve."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || busy) return;
        if (item.id == ID_RETRY) {
            loadFreshness();
        } else if (item.id == ID_SCAN_NOW) {
            runScanNow();
        } else if (item.id >= BASE_PAIR_ID) {
            int idx = item.id - BASE_PAIR_ID;
            if (idx >= 0 && idx < summary.duplicatePairs.size()) {
                showResolvePairSheet(summary.duplicatePairs.get(idx));
            }
        }
    }

    private void runScanNow() {
        if (busy) return;
        busy = true;
        updateList();
        EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary>() {
                    @Override
                    public void onSuccess(EveAdminModels.QuestionFreshnessSummary data) {
                        if (destroyed) return;
                        busy = false;
                        if (data != null) summary = data;
                        BulletinFactory.of(EveAdminQuestionFreshnessFragment.this)
                                .createSimpleBulletin(R.raw.contact_check, formatFreshnessHeadline(summary)).show();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        busy = false;
                        BulletinFactory.of(EveAdminQuestionFreshnessFragment.this)
                                .createErrorBulletin(message != null ? message : "Freshness scan failed.").show();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.scanExamFreshness(token, exam.id)));
    }

    private void showResolvePairSheet(@NonNull EveAdminModels.DuplicatePairItem pair) {
        Activity act = getParentActivity();
        if (act == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();

        LinearLayout container = new LinearLayout(act);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(18), dp(20), dp(16));

        TextView titleTv = new TextView(act);
        int pct = (int) Math.round(pair.similarityScore * 100.0);
        titleTv.setText("Near-Duplicate Comparison (" + pct + "% Match)");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        container.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        addComparisonBox(act, container, "Candidate Question (Duplicate)", pair.questionText, rp);
        addComparisonBox(act, container, "Existing Canonical Match", pair.matchedQuestionText, rp);

        BottomSheet sheet = new BottomSheet.Builder(act, false, rp)
                .setApplyTopPadding(false)
                .setCustomView(wrapVerticalScroll(act, container))
                .create();

        TextView keepBtn = EveAdminDialogUi.makeSheetButton(act, "Keep as Twisted Variant", true, false, rp);
        keepBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
        keepBtn.setOnClickListener(v -> {
            sheet.dismiss();
            resolvePair(pair.questionId, "keep_twisted");
        });
        container.addView(keepBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 8));

        TextView delBtn = EveAdminDialogUi.makeSheetButton(act, "Delete Duplicate", false, true, rp);
        delBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
        delBtn.setOnClickListener(v -> {
            sheet.dismiss();
            resolvePair(pair.questionId, "delete_duplicate");
        });
        container.addView(delBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        showDialog(sheet);
    }

    private static ScrollView wrapVerticalScroll(Context ctx, LinearLayout inner) {
        ScrollView sv = new ScrollView(ctx);
        sv.addView(inner);
        return sv;
    }

    private static void addComparisonBox(
            Context ctx,
            LinearLayout parent,
            String header,
            String body,
            Theme.ResourcesProvider rp) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.getColor(Theme.key_windowBackgroundGray, rp)));

        TextView hTv = new TextView(ctx);
        hTv.setText(header);
        hTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        hTv.setTypeface(AndroidUtilities.bold());
        hTv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        box.addView(hTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        TextView bTv = new TextView(ctx);
        bTv.setText(!TextUtils.isEmpty(body) ? body : "(No text)");
        bTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        bTv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        box.addView(bTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        parent.addView(box, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
    }

    private void resolvePair(@NonNull String questionId, @NonNull String action) {
        if (busy) return;
        busy = true;
        updateList();
        EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.QuestionFreshnessSummary>() {
                    @Override
                    public void onSuccess(EveAdminModels.QuestionFreshnessSummary data) {
                        if (destroyed) return;
                        busy = false;
                        if (data != null) summary = data;
                        BulletinFactory.of(EveAdminQuestionFreshnessFragment.this)
                                .createSimpleBulletin(
                                        "delete_duplicate".equals(action) ? R.raw.ic_delete : R.raw.contact_check,
                                        "delete_duplicate".equals(action)
                                                ? "Duplicate deleted"
                                                : "Kept as twisted variant")
                                .show();
                        updateList();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        busy = false;
                        BulletinFactory.of(EveAdminQuestionFreshnessFragment.this)
                                .createErrorBulletin(message != null ? message : "Resolve failed.").show();
                        updateList();
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb,
                repo.resolveExamFreshness(token, exam.id, questionId, action)));
    }
}
