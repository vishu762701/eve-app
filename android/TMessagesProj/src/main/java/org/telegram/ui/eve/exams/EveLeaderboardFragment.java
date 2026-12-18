/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.os.PowerManager;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAdminStudentDetailFragment;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Edge-to-Edge Telegram list-style Leaderboard starting at Rank #1,
 * featuring Top-3 custom animated badge overlays on circular avatars,
 * All-Time / Weekly / Monthly filter tabs, toggleable Rank Delta indicators,
 * battery-saver aware visible-row animations, sticky Your Rank footer bar,
 * synthetic Admin Live Preview, and Admin-only profile inspection.
 */
public class EveLeaderboardFragment extends BaseFragment {

    private static final String PERIOD_ALL_TIME = "all_time";
    private static final String PERIOD_WEEKLY = "weekly";
    private static final String PERIOD_MONTHLY = "monthly";

    private static final int ID_RETRY = 100;
    private static final int ID_HERO_HEADER = 150;
    private static final int ID_PERIOD_TABS = 175;
    private static final int ID_RANK_SUMMARY = 200;
    private static final int BASE_ENTRY_ID = 1000;

    private final String examIdOrOverall;
    private final String titleText;
    private final boolean adminInspectionMode;
    private final boolean syntheticPreviewMode;
    private final EveExamModels.LeaderboardTheme previewThemeOverride;
    private final boolean previewShowRankDelta;

    private UniversalRecyclerView listView;
    private LinearLayout periodTabBar;
    private TextView[] periodTabPills;
    private LinearLayout stickyYourRankBar;
    private View stickyTopDivider;
    private TextView stickyRankTitle;
    private TextView stickyRankDeltaView;
    private TextView stickyScoreView;
    private TextView stickyGapView;

    private EveExamModels.LeaderboardBundle bundle;
    private String activePeriod = PERIOD_ALL_TIME;
    private boolean loading = true;
    private boolean openingStudent = false;
    private boolean destroyed = false;
    private String errorMessage = "";
    private String currentUid = "";
    private final EveAdminUiChrome.AutoSyncController autoSync = new EveAdminUiChrome.AutoSyncController(this::loadData);
    private final EveAdminUiChrome.TransitionRefreshGate initialRefreshGate =
            new EveAdminUiChrome.TransitionRefreshGate(this::loadData);

    public EveLeaderboardFragment(String examIdOrOverall, String titleText) {
        this(examIdOrOverall, titleText, false);
    }

    public EveLeaderboardFragment(String examIdOrOverall, String titleText, boolean adminInspectionMode) {
        this(examIdOrOverall, titleText, adminInspectionMode, false, null, true);
    }

    private EveLeaderboardFragment(
            String examIdOrOverall,
            String titleText,
            boolean adminInspectionMode,
            boolean syntheticPreviewMode,
            @Nullable EveExamModels.LeaderboardTheme previewThemeOverride,
            boolean previewShowRankDelta) {
        this.examIdOrOverall = examIdOrOverall != null && !examIdOrOverall.trim().isEmpty()
                ? examIdOrOverall.trim()
                : "overall";
        this.titleText = titleText != null && !titleText.trim().isEmpty()
                ? titleText.trim()
                : LocaleController.getString(R.string.EveLeaderboard);
        this.syntheticPreviewMode = syntheticPreviewMode;
        this.previewThemeOverride = previewThemeOverride;
        this.previewShowRankDelta = previewShowRankDelta;
        this.adminInspectionMode = !syntheticPreviewMode
                && isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable());
        try {
            String uid = org.telegram.ui.eve.auth.EveAuthManager.getInstance().getActiveUidSync();
            if (!uid.isEmpty()) {
                currentUid = uid;
            }
        } catch (Throwable ignored) {
        }
    }

    public static EveLeaderboardFragment createSyntheticPreview(
            @Nullable EveExamModels.LeaderboardTheme theme,
            boolean showRankDelta,
            @Nullable String titleText) {
        return new EveLeaderboardFragment(
                "preview",
                !TextUtils.isEmpty(titleText) ? titleText : "Leaderboard Preview",
                false,
                true,
                theme != null ? theme : EveExamModels.LeaderboardTheme.EMPTY,
                showRankDelta
        );
    }

    public static boolean isInspectionInteractive(boolean adminInspectionMode, boolean adminAvailable) {
        return adminInspectionMode && adminAvailable;
    }

    public static boolean areVisualCardsClickable() {
        return false;
    }

    public boolean isAdminInspectionMode() {
        return adminInspectionMode;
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

        if (syntheticPreviewMode) {
            bundle = buildSyntheticPreviewBundle(activePeriod);
            loading = false;
        } else {
            EveExamModels.LeaderboardBundle cached =
                    EveExamRepository.getInstance().getCachedLeaderboard(examIdOrOverall, activePeriod);
            if (cached != null) {
                bundle = cached;
                loading = false;
            }
        }

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                syntheticPreviewMode ? "Live Preview" : LocaleController.getString(R.string.EveLeaderboard),
                titleText,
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
                this::onThemeColorsUpdated
        );
        listView = chrome.listView;
        listView.setDisableHighlightState(!isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable()) && bundle != null);
        attachVisibleAnimationLifecycle(listView);

        periodTabBar = buildPeriodTabStrip(context, getResourceProvider());
        stickyYourRankBar = buildStickyYourRankBar(context, getResourceProvider());
        chrome.rootView.addView(
                stickyYourRankBar,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        updateStickyYourRankBar();
        fragmentView = chrome.rootView;
        if (!syntheticPreviewMode) {
            initialRefreshGate.scheduleAfterCreate(this);
        } else {
            updateList();
        }
        return chrome.rootView;
    }

    private void attachVisibleAnimationLifecycle(@Nullable UniversalRecyclerView rv) {
        if (rv == null) return;
        rv.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                updateChildRowAnimations(view, false);
            }

            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {
                updateChildRowAnimations(view, true);
            }
        });
    }

    private static void updateChildRowAnimations(@Nullable View child, boolean forcePause) {
        if (!(child instanceof FrameLayout)) return;
        FrameLayout root = (FrameLayout) child;
        if (root.getChildCount() == 0) return;
        Object tag = root.getChildAt(0).getTag();
        if (tag instanceof RowViews) {
            RowViews rv = (RowViews) tag;
            boolean pause = forcePause || isBatterySaverOrLowPerf(child.getContext());
            EveAdminAvatarChrome.pauseAnimatedVisual(rv.medalAnimView, pause);
        } else if (tag instanceof HeroHeaderViews) {
            HeroHeaderViews hv = (HeroHeaderViews) tag;
            boolean pause = forcePause || isBatterySaverOrLowPerf(child.getContext());
            EveAdminAvatarChrome.pauseAnimatedVisual(hv.heroAnimView, pause);
        }
    }

    private static boolean isBatterySaverOrLowPerf(@Nullable Context context) {
        if (SharedConfig.getDevicePerformanceClass() == SharedConfig.PERFORMANCE_CLASS_LOW) {
            return true;
        }
        if (context != null) {
            try {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                if (pm != null && pm.isPowerSaveMode()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    @Override
    public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
        super.onTransitionAnimationEnd(isOpen, backward);
        if (!syntheticPreviewMode) {
            initialRefreshGate.onTransitionAnimationEnd(isOpen, backward);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!syntheticPreviewMode) {
            autoSync.onResume();
        }
        setAllVisibleRowAnimationsPaused(false);
    }

    @Override
    public void onPause() {
        setAllVisibleRowAnimationsPaused(true);
        if (!syntheticPreviewMode) {
            autoSync.onPause();
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        initialRefreshGate.cancel();
        autoSync.destroy();
        setAllVisibleRowAnimationsPaused(true);
        EveAdminUiChrome.destroyEmojiFields(fragmentView);
        super.onFragmentDestroy();
    }

    private void setAllVisibleRowAnimationsPaused(boolean pause) {
        if (listView == null) return;
        for (int i = 0; i < listView.getChildCount(); i++) {
            updateChildRowAnimations(listView.getChildAt(i), pause);
        }
    }

    private void onThemeColorsUpdated() {
        refreshPeriodTabColors(getResourceProvider());
        updateStickyYourRankBar();
        if (listView != null && listView.adapter != null) {
            listView.adapter.notifyDataSetChanged();
        }
    }

    private void loadData() {
        loadData(false);
    }

    private void loadData(boolean forceRefresh) {
        if (syntheticPreviewMode) {
            bundle = buildSyntheticPreviewBundle(activePeriod);
            loading = false;
            errorMessage = "";
            updateList();
            return;
        }
        final String reqPeriod = activePeriod;
        loading = bundle == null;
        errorMessage = "";
        if (loading) {
            updateList();
        }
        EveExamRepository.getInstance().loadLeaderboard(examIdOrOverall, reqPeriod, forceRefresh, (loaded, err) -> {
            if (destroyed || !TextUtils.equals(reqPeriod, activePeriod)) return;
            boolean wasNull = bundle == null;
            loading = false;
            autoSync.markSynced();
            if (loaded != null) {
                boolean changed = wasNull || !leaderboardEquals(bundle, loaded);
                bundle = loaded;
                errorMessage = "";
                if (changed) {
                    updateList();
                }
            } else {
                errorMessage = err != null ? err : "Unable to load leaderboard.";
                if (wasNull) {
                    updateList();
                }
            }
        });
    }

    private EveExamModels.LeaderboardBundle buildSyntheticPreviewBundle(String period) {
        String[] names = new String[]{
                "Aarav Sharma", "Diya Nair", "Rohan Verma",
                "Ananya Iyer", "Kabir Patel", "Meera Kulkarni"
        };
        double boost = PERIOD_WEEKLY.equals(period) ? -12.0 : (PERIOD_MONTHLY.equals(period) ? -5.0 : 0.0);
        double[] baseScores = new double[]{ 194.0, 189.5, 185.0, 178.0, 172.5, 168.0 };
        int[] deltas = new int[]{ 2, -1, 4, 1, -2, 0 };
        List<EveExamModels.LeaderboardEntry> entries = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < names.length; i++) {
            double sc = Math.max(40.0, baseScores[i] + boost);
            entries.add(new EveExamModels.LeaderboardEntry(
                    "pub_demo_" + (i + 1),
                    "pub_demo_" + (i + 1),
                    examIdOrOverall,
                    titleText,
                    names[i],
                    sc,
                    200,
                    96 - i * 3,
                    now - (i + 1) * 3_600_000L,
                    2400 + i * 115,
                    previewShowRankDelta ? deltas[i] : null
            ));
        }
        double selfScore = entries.get(3).score;
        double aboveScore = entries.get(2).score;
        EveExamModels.LeaderboardStats stats = new EveExamModels.LeaderboardStats(
                148,
                entries.get(0).score,
                142.4,
                4,
                selfScore,
                2745,
                97.3,
                Collections.emptyMap(),
                "auto",
                false,
                previewShowRankDelta ? 1 : null,
                Math.round((aboveScore - selfScore) * 100.0) / 100.0,
                3,
                aboveScore,
                "pub_demo_4"
        );
        return new EveExamModels.LeaderboardBundle(
                entries,
                stats,
                previewThemeOverride != null ? previewThemeOverride : EveExamModels.LeaderboardTheme.EMPTY,
                period,
                previewShowRankDelta,
                "pub_demo_4"
        );
    }

    private static boolean leaderboardEquals(EveExamModels.LeaderboardBundle a, EveExamModels.LeaderboardBundle b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (!TextUtils.equals(a.period, b.period) || a.showRankDelta != b.showRankDelta) return false;
        if (a.entries.size() != b.entries.size()) return false;
        for (int i = 0; i < a.entries.size(); i++) {
            EveExamModels.LeaderboardEntry ea = a.entries.get(i);
            EveExamModels.LeaderboardEntry eb = b.entries.get(i);
            if (!TextUtils.equals(ea.publicId, eb.publicId)
                    || Double.compare(ea.score, eb.score) != 0
                    || !Objects.equals(ea.rankDelta, eb.rankDelta)
                    || ea.timeTakenSeconds != eb.timeTakenSeconds) {
                return false;
            }
        }
        if (!Objects.equals(a.theme, b.theme)) {
            return false;
        }
        if (a.stats == null && b.stats == null) return true;
        if (a.stats == null || b.stats == null) return false;
        return a.stats.participants == b.stats.participants
                && Objects.equals(a.stats.myRank, b.stats.myRank)
                && Objects.equals(a.stats.myScore, b.stats.myScore)
                && Objects.equals(a.stats.nextRankScoreGap, b.stats.nextRankScoreGap);
    }

    private LinearLayout buildPeriodTabStrip(Context context, Theme.ResourcesProvider rp) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(16), dp(6), dp(16), dp(8));
        periodTabPills = new TextView[3];
        String[] labels = new String[]{ "All-Time", "Weekly", "Monthly" };
        String[] keys = new String[]{ PERIOD_ALL_TIME, PERIOD_WEEKLY, PERIOD_MONTHLY };
        for (int i = 0; i < 3; i++) {
            final String periodKey = keys[i];
            TextView pill = new TextView(context);
            pill.setText(labels[i]);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            pill.setTypeface(AndroidUtilities.bold());
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(10), dp(8), dp(10), dp(8));
            pill.setOnClickListener(v -> switchPeriod(periodKey));
            row.addView(pill, LayoutHelper.createLinear(0, 36, 1f, i == 0 ? 0 : 4, 0, i == 2 ? 0 : 4, 0));
            periodTabPills[i] = pill;
        }
        refreshPeriodTabColors(rp);
        return row;
    }

    private void switchPeriod(@NonNull String nextPeriod) {
        if (TextUtils.equals(activePeriod, nextPeriod)) return;
        activePeriod = nextPeriod;
        refreshPeriodTabColors(getResourceProvider());
        if (syntheticPreviewMode) {
            bundle = buildSyntheticPreviewBundle(activePeriod);
            loading = false;
            updateList();
            return;
        }
        EveExamModels.LeaderboardBundle cached =
                EveExamRepository.getInstance().getCachedLeaderboard(examIdOrOverall, activePeriod);
        bundle = cached;
        loading = cached == null;
        updateList();
        loadData(false);
    }

    private void refreshPeriodTabColors(@Nullable Theme.ResourcesProvider rp) {
        if (periodTabPills == null) return;
        String[] keys = new String[]{ PERIOD_ALL_TIME, PERIOD_WEEKLY, PERIOD_MONTHLY };
        int blue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int selectedText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int normalText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int mutedBg = Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.10f);
        for (int i = 0; i < periodTabPills.length; i++) {
            TextView pill = periodTabPills[i];
            if (pill == null) continue;
            boolean sel = TextUtils.equals(activePeriod, keys[i]);
            pill.setTextColor(sel ? selectedText : normalText);
            pill.setBackground(Theme.createRoundRectDrawable(dp(18), sel ? blue : mutedBg));
        }
    }

    private LinearLayout buildStickyYourRankBar(Context context, Theme.ResourcesProvider rp) {
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setVisibility(View.GONE);

        stickyTopDivider = new View(context);
        container.addView(stickyTopDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout inner = new LinearLayout(context);
        inner.setOrientation(LinearLayout.HORIZONTAL);
        inner.setGravity(Gravity.CENTER_VERTICAL);
        inner.setPadding(dp(16), dp(10), dp(16), dp(12));

        LinearLayout leftCol = new LinearLayout(context);
        leftCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout rankLine = new LinearLayout(context);
        rankLine.setOrientation(LinearLayout.HORIZONTAL);
        rankLine.setGravity(Gravity.CENTER_VERTICAL);

        stickyRankTitle = new TextView(context);
        stickyRankTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        stickyRankTitle.setTypeface(AndroidUtilities.bold());
        rankLine.addView(stickyRankTitle, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        stickyRankDeltaView = new TextView(context);
        stickyRankDeltaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        stickyRankDeltaView.setTypeface(AndroidUtilities.bold());
        stickyRankDeltaView.setPadding(dp(6), dp(2), dp(6), dp(2));
        stickyRankDeltaView.setVisibility(View.GONE);
        rankLine.addView(stickyRankDeltaView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));

        leftCol.addView(rankLine, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        stickyGapView = new TextView(context);
        stickyGapView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        leftCol.addView(stickyGapView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        inner.addView(leftCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        stickyScoreView = new TextView(context);
        stickyScoreView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        stickyScoreView.setTypeface(AndroidUtilities.bold());
        stickyScoreView.setPadding(dp(10), dp(6), dp(10), dp(6));
        inner.addView(stickyScoreView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));

        container.addView(inner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        container.setOnClickListener(v -> scrollToSelfRow());
        return container;
    }

    private void scrollToSelfRow() {
        if (listView == null || listView.adapter == null || bundle == null) return;
        for (int i = 0; i < listView.adapter.getItemCount(); i++) {
            UItem item = listView.adapter.getItem(i);
            if (item != null && item.object instanceof RankRowPayload && ((RankRowPayload) item.object).isSelf) {
                listView.smoothScrollToPosition(i);
                return;
            }
        }
    }

    private void updateStickyYourRankBar() {
        if (stickyYourRankBar == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        EveExamModels.LeaderboardStats stats = bundle != null ? bundle.stats : null;
        if (adminInspectionMode || stats == null) {
            stickyYourRankBar.setVisibility(View.GONE);
            if (listView != null) listView.setPadding(0, 0, 0, 0);
            return;
        }
        stickyYourRankBar.setVisibility(View.VISIBLE);
        if (listView != null) listView.setPadding(0, 0, 0, dp(66));

        int bg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int dividerColor = Theme.getColor(Theme.key_divider, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);

        stickyYourRankBar.setBackgroundColor(bg);
        if (stickyTopDivider != null) stickyTopDivider.setBackgroundColor(dividerColor);

        String rankLabel = stats.myRank != null
                ? ("Your Rank: #" + stats.myRank + (stats.participants > 0 ? " of " + stats.participants : ""))
                : "Your Rank: Unranked";
        stickyRankTitle.setText(rankLabel);
        stickyRankTitle.setTextColor(black);

        boolean showDelta = bundle != null && bundle.showRankDelta;
        if (showDelta && stats.myRankDelta != null && stats.myRankDelta != 0) {
            boolean up = stats.myRankDelta > 0;
            int dColor = up ? green : red;
            stickyRankDeltaView.setVisibility(View.VISIBLE);
            stickyRankDeltaView.setText((up ? "\u25B2 +" : "\u25BC ") + Math.abs(stats.myRankDelta));
            stickyRankDeltaView.setTextColor(dColor);
            stickyRankDeltaView.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(dColor, 0.14f)));
        } else {
            stickyRankDeltaView.setVisibility(View.GONE);
        }

        if (stats.myRank != null && stats.myRank == 1) {
            stickyGapView.setText("Top #1 Leader" + (stats.myPercentile != null ? String.format(Locale.US, " • %.1f%%ile", stats.myPercentile) : ""));
        } else if (stats.nextRankScoreGap != null) {
            int nextTarget = stats.nextRankTargetRank != null ? stats.nextRankTargetRank : Math.max(1, (stats.myRank != null ? stats.myRank : 2) - 1);
            stickyGapView.setText(stats.nextRankScoreGap <= 0.001
                    ? ("Tied with Rank #" + nextTarget)
                    : ("+" + formatScore(stats.nextRankScoreGap) + " marks to Rank #" + nextTarget));
        } else if (stats.myRank == null) {
            stickyGapView.setText("Complete a mock test in this period to rank");
        } else {
            stickyGapView.setText(stats.participants + " ranked students");
        }
        stickyGapView.setTextColor(gray);

        stickyScoreView.setText(stats.myScore != null ? (formatScore(stats.myScore) + " pts") : "—");
        stickyScoreView.setTextColor(accent);
        stickyScoreView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.12f)));
    }

    private void updateList() {
        if (listView != null) {
            boolean canInspect = isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable());
            listView.setDisableHighlightState(!canInspect && bundle != null);
            if (listView.adapter != null) {
                listView.adapter.update(EveAdminUiChrome.shouldAnimateListUpdates(this));
            }
        }
        updateStickyYourRankBar();
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        EveExamModels.LeaderboardTheme activeTheme = bundle != null && bundle.theme != null
                ? bundle.theme
                : EveExamRepository.getInstance().getCachedGlobalLeaderboardTheme();
        items.add(HeroHeaderFactory.of(
                ID_HERO_HEADER,
                examIdOrOverall,
                titleText,
                activeTheme,
                bundle != null ? bundle.stats : null));

        if (periodTabBar != null) {
            refreshPeriodTabColors(getResourceProvider());
            items.add(UItem.asCustom(ID_PERIOD_TABS, periodTabBar));
        }

        if (loading && bundle == null) {
            for (int i = 0; i < 6; i++) {
                items.add(UItem.asFlicker(FlickerLoadingView.DIALOG_CELL_TYPE));
            }
            return;
        }
        if (!errorMessage.isEmpty() && bundle == null) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Retry Loading Leaderboard",
                    errorMessage,
                    "Retry"));
            return;
        }

        if (bundle != null && bundle.stats != null && (adminInspectionMode || (bundle.stats.dynamicCutoffs != null && !bundle.stats.dynamicCutoffs.isEmpty()))) {
            items.add(RankSummaryFactory.of(ID_RANK_SUMMARY, bundle.stats, adminInspectionMode));
        }

        List<EveExamModels.LeaderboardEntry> allEntries = bundle != null ? bundle.entries : Collections.emptyList();
        if (allEntries.isEmpty()) {
            items.add(UItem.asShadow(PERIOD_ALL_TIME.equals(activePeriod)
                    ? LocaleController.getString(R.string.EveNoLeaderboard)
                    : "No ranked mock-test attempts in this period yet."));
            return;
        }

        boolean canInspect = !syntheticPreviewMode && isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable());
        boolean showDelta = bundle != null && bundle.showRankDelta;
        String selfPublicId = bundle != null ? bundle.selfPublicId : "";
        boolean lowPerfOrSaver = isBatterySaverOrLowPerf(getContext());

        items.add(UItem.asHeader("Rankings (" + allEntries.size() + ")"));
        // Clean Telegram list starting strictly from Rank #1 (no bulky podium box)
        for (int i = 0; i < allEntries.size(); i++) {
            EveExamModels.LeaderboardEntry entry = allEntries.get(i);
            int rank = i + 1;
            boolean isSelf = !adminInspectionMode && (
                    (!TextUtils.isEmpty(selfPublicId) && TextUtils.equals(selfPublicId, entry.publicId))
                            || (!currentUid.isEmpty() && TextUtils.equals(currentUid, entry.userId)));
            String topIcon = resolveTopRankSlotIcon(rank, activeTheme);
            items.add(canInspect
                    ? InspectableRankRowFactory.of(BASE_ENTRY_ID + i, rank, entry, isSelf, topIcon, showDelta, lowPerfOrSaver)
                    : StaticRankRowFactory.of(BASE_ENTRY_ID + i, rank, entry, isSelf, topIcon, showDelta, lowPerfOrSaver));
        }
    }

    private static String resolveTopRankSlotIcon(int rank, @Nullable EveExamModels.LeaderboardTheme theme) {
        if (theme == null) return "";
        if (rank == 1) return theme.rank1Icon;
        if (rank == 2) return theme.rank2Icon;
        if (rank == 3) return theme.rank3Icon;
        return "";
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null) {
            return;
        }
        if (item.id == ID_RETRY) {
            loadData(true);
            return;
        }
        if (syntheticPreviewMode || !isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable())) {
            return;
        }
        int idx = item.id - BASE_ENTRY_ID;
        if (bundle != null && idx >= 0 && idx < bundle.entries.size()) {
            openAdminStudentProfile(bundle.entries.get(idx));
        }
    }

    private void openAdminStudentProfile(EveExamModels.LeaderboardEntry entry) {
        String lookupId = !TextUtils.isEmpty(entry.publicId) ? entry.publicId : entry.userId;
        if (openingStudent || destroyed || TextUtils.isEmpty(lookupId)) {
            return;
        }
        if (!EveAdminConfig.isAdminAvailable()) {
            return;
        }
        openingStudent = true;
        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.AdminStudentItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.AdminStudentItem student) {
                        openingStudent = false;
                        if (destroyed) return;
                        if (student == null) {
                            BulletinFactory.of(EveLeaderboardFragment.this)
                                    .createErrorBulletin("Student profile not found.").show();
                            return;
                        }
                        EveAdminUiChrome.safePresentFragment(EveLeaderboardFragment.this, new EveAdminStudentDetailFragment(student, EveLeaderboardFragment.this::loadData));
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        openingStudent = false;
                        if (!destroyed) {
                            BulletinFactory.of(EveLeaderboardFragment.this)
                                    .createErrorBulletin(message != null ? message : "Unable to load student profile.").show();
                        }
                    }
                };
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchStudentById(token, lookupId, entry.displayName)));
    }

    public static String formatScore(double score) {
        if (Math.abs(score - Math.rint(score)) < 0.001) {
            return String.valueOf((long) Math.rint(score));
        }
        return String.format(Locale.US, "%.1f", score);
    }

    public static String formatRankBadge(int rank) {
        if (rank == 1) return "1st";
        if (rank == 2) return "2nd";
        if (rank == 3) return "3rd";
        return "#" + Math.max(1, rank);
    }

    private static void disableTouchFeedback(View v) {
        if (v == null) return;
        v.setClickable(false);
        v.setFocusable(false);
        v.setLongClickable(false);
        v.setSoundEffectsEnabled(false);
    }

    private static int resolveMedalColor(int rankIndexZeroBased, Theme.ResourcesProvider rp) {
        int yellow = Theme.getColor(Theme.key_color_yellow, rp);
        int orange = Theme.getColor(Theme.key_color_orange, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int lightBlue = Theme.getColor(Theme.key_color_lightblue, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        if (rankIndexZeroBased == 0) {
            return ColorUtils.blendARGB(yellow, orange, 0.35f);
        }
        if (rankIndexZeroBased == 1) {
            return ColorUtils.blendARGB(gray, lightBlue, 0.25f);
        }
        return ColorUtils.blendARGB(orange, red, 0.30f);
    }

    private static final class HeroHeaderPayload {
        final String examId;
        final String titleText;
        final EveExamModels.LeaderboardTheme theme;
        final EveExamModels.LeaderboardStats stats;

        HeroHeaderPayload(
                String examId,
                String titleText,
                EveExamModels.LeaderboardTheme theme,
                EveExamModels.LeaderboardStats stats) {
            this.examId = examId != null ? examId : "overall";
            this.titleText = titleText != null ? titleText : "";
            this.theme = theme != null ? theme : EveExamModels.LeaderboardTheme.EMPTY;
            this.stats = stats;
        }
    }

    private static final class HeroHeaderViews {
        final Theme.ResourcesProvider rp;
        final BackupImageView heroAnimView;
        final AnimatedEmojiSpan.TextViewEmojis heroEmojiView;
        final AnimatedEmojiSpan.TextViewEmojis heroTitleView;
        final TextView heroSubtitleView;

        HeroHeaderViews(
                Theme.ResourcesProvider rp,
                BackupImageView heroAnimView,
                AnimatedEmojiSpan.TextViewEmojis heroEmojiView,
                AnimatedEmojiSpan.TextViewEmojis heroTitleView,
                TextView heroSubtitleView) {
            this.rp = rp;
            this.heroAnimView = heroAnimView;
            this.heroEmojiView = heroEmojiView;
            this.heroTitleView = heroTitleView;
            this.heroSubtitleView = heroSubtitleView;
        }
    }

    private static final class HeroHeaderFactory extends UItem.UItemFactory<LinearLayout> {
        static {
            setup(new HeroHeaderFactory());
        }

        @Override
        public boolean isClickable() {
            return areVisualCardsClickable();
        }

        @Override
        public LinearLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            LinearLayout root = new LinearLayout(context);
            root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setTag(RecyclerListView.TAG_NOT_SECTION);
            root.setOrientation(LinearLayout.HORIZONTAL);
            root.setGravity(Gravity.CENTER_VERTICAL);
            root.setPadding(dp(16), dp(12), dp(16), dp(8));
            disableTouchFeedback(root);

            FrameLayout heroBox = new FrameLayout(context);
            disableTouchFeedback(heroBox);
            BackupImageView heroAnimView = new BackupImageView(context);
            heroAnimView.setRoundRadius(0);
            heroAnimView.setClipToOutline(false);
            disableTouchFeedback(heroAnimView);
            heroBox.addView(heroAnimView, LayoutHelper.createFrame(54, 54, Gravity.CENTER));

            AnimatedEmojiSpan.TextViewEmojis heroEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            heroEmojiView.setGravity(Gravity.CENTER);
            disableTouchFeedback(heroEmojiView);
            heroBox.addView(heroEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            root.addView(heroBox, LayoutHelper.createLinear(56, 56, 0, 0, 12, 0));

            LinearLayout textCol = new LinearLayout(context);
            textCol.setOrientation(LinearLayout.VERTICAL);
            disableTouchFeedback(textCol);

            AnimatedEmojiSpan.TextViewEmojis heroTitleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            heroTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            heroTitleView.setTypeface(AndroidUtilities.bold());
            heroTitleView.setSingleLine(true);
            heroTitleView.setEllipsize(TextUtils.TruncateAt.END);
            disableTouchFeedback(heroTitleView);
            textCol.addView(heroTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView heroSubtitleView = new TextView(context);
            heroSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            disableTouchFeedback(heroSubtitleView);
            textCol.addView(heroSubtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            root.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            heroBox.setTag(new HeroHeaderViews(rp, heroAnimView, heroEmojiView, heroTitleView, heroSubtitleView));
            return root;
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (!(view instanceof LinearLayout) || !(item.object instanceof HeroHeaderPayload)) {
                return;
            }
            LinearLayout root = (LinearLayout) view;
            if (root.getChildCount() == 0 || !(root.getChildAt(0).getTag() instanceof HeroHeaderViews)) {
                return;
            }
            HeroHeaderViews views = (HeroHeaderViews) root.getChildAt(0).getTag();
            HeroHeaderPayload p = (HeroHeaderPayload) item.object;
            Theme.ResourcesProvider rp = views.rp;

            root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            views.heroTitleView.setTextColor(black);
            views.heroSubtitleView.setTextColor(gray);

            EveAnimatedEmojiHelper.bindText(views.heroTitleView, p.titleText);
            StringBuilder sub = new StringBuilder();
            if (p.stats != null && p.stats.participants > 0) {
                sub.append(p.stats.participants).append(p.stats.participants == 1 ? " participant" : " participants");
                sub.append(" \u2022 Top ").append(formatScore(p.stats.topperScore));
                if (p.stats.averageScore > 0) {
                    sub.append(" \u2022 Avg ").append(formatScore(p.stats.averageScore));
                }
            } else {
                sub.append("All-Time, Weekly & Monthly mock test rankings");
            }
            views.heroSubtitleView.setText(sub.toString());

            EveAdminAvatarChrome.bindLeaderboardSlotIcon(
                    views.heroAnimView,
                    views.heroEmojiView,
                    "lb_hero_" + p.examId,
                    p.theme.heroIcon,
                    "\uD83C\uDFC6",
                    54,
                    38,
                    rp
            );
            EveAdminAvatarChrome.pauseAnimatedVisual(views.heroAnimView, isBatterySaverOrLowPerf(root.getContext()));
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        static UItem of(
                int id,
                String examId,
                String titleText,
                EveExamModels.LeaderboardTheme theme,
                EveExamModels.LeaderboardStats stats) {
            UItem item = UItem.ofFactory(HeroHeaderFactory.class);
            item.id = id;
            item.enabled = false;
            item.object = new HeroHeaderPayload(examId, titleText, theme, stats);
            return item;
        }
    }

    private static final class SummaryViews {
        final Theme.ResourcesProvider rp;
        final LinearLayout card;
        final TextView eyebrow;
        final TextView rankTitle;
        final TextView rankDetail;
        final TextView rightMetric;

        SummaryViews(
                Theme.ResourcesProvider rp,
                LinearLayout card,
                TextView eyebrow,
                TextView rankTitle,
                TextView rankDetail,
                TextView rightMetric) {
            this.rp = rp;
            this.card = card;
            this.eyebrow = eyebrow;
            this.rankTitle = rankTitle;
            this.rankDetail = rankDetail;
            this.rightMetric = rightMetric;
        }
    }

    private static final class RankSummaryFactory extends UItem.UItemFactory<FrameLayout> {
        static {
            setup(new RankSummaryFactory());
        }

        @Override
        public boolean isClickable() {
            return areVisualCardsClickable();
        }

        @Override
        public FrameLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            FrameLayout root = new FrameLayout(context);
            root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setTag(RecyclerListView.TAG_NOT_SECTION);
            root.setPadding(dp(16), dp(4), dp(16), dp(8));
            disableTouchFeedback(root);

            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(14), dp(10), dp(14), dp(10));
            disableTouchFeedback(card);
            root.addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout col = new LinearLayout(context);
            col.setOrientation(LinearLayout.VERTICAL);
            disableTouchFeedback(col);

            TextView eyebrow = new TextView(context);
            eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            eyebrow.setTypeface(AndroidUtilities.bold());
            disableTouchFeedback(eyebrow);
            col.addView(eyebrow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 2));

            TextView rankTitle = new TextView(context);
            rankTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            rankTitle.setTypeface(AndroidUtilities.bold());
            disableTouchFeedback(rankTitle);
            col.addView(rankTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView rankDetail = new TextView(context);
            rankDetail.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            disableTouchFeedback(rankDetail);
            col.addView(rankDetail, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            card.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView rightMetric = new TextView(context);
            rightMetric.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            rightMetric.setTypeface(AndroidUtilities.bold());
            rightMetric.setPadding(dp(10), dp(5), dp(10), dp(5));
            disableTouchFeedback(rightMetric);
            card.addView(rightMetric, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

            card.setTag(new SummaryViews(rp, card, eyebrow, rankTitle, rankDetail, rightMetric));
            return root;
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (!(view instanceof FrameLayout) || !(item.object instanceof EveExamModels.LeaderboardStats)) {
                return;
            }
            FrameLayout root = (FrameLayout) view;
            if (root.getChildCount() == 0 || !(root.getChildAt(0).getTag() instanceof SummaryViews)) {
                return;
            }
            SummaryViews views = (SummaryViews) root.getChildAt(0).getTag();
            EveExamModels.LeaderboardStats stats = (EveExamModels.LeaderboardStats) item.object;
            boolean adminMode = item.checked;
            Theme.ResourcesProvider rp = views.rp;

            int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);

            views.card.setBackground(EveResultDetailFragment.createRoundedBorderDrawable(
                    dp(14),
                    Theme.multAlpha(accent, 0.08f),
                    Theme.multAlpha(accent, 0.22f),
                    Math.max(1, dp(1))));

            views.eyebrow.setTextColor(accent);
            views.rankTitle.setTextColor(black);
            views.rankDetail.setTextColor(gray);
            views.rightMetric.setTextColor(accent);
            views.rightMetric.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(accent, 0.14f)));

            if (adminMode) {
                views.eyebrow.setText("ADMIN OVERVIEW");
                views.rankTitle.setText(stats.participants + " Ranked Student" + (stats.participants == 1 ? "" : "s"));
                StringBuilder det = new StringBuilder();
                det.append("Topper: ").append(formatScore(stats.topperScore));
                if (stats.averageScore > 0) {
                    det.append(" \u2022 Avg: ").append(formatScore(stats.averageScore));
                }
                appendDynamicCutoffsSummary(det, stats);
                views.rankDetail.setText(det.toString());
                views.rightMetric.setVisibility(View.VISIBLE);
                views.rightMetric.setText("Tap row to inspect");
            } else {
                views.eyebrow.setText("EXAM BENCHMARKS");
                views.rankTitle.setText("Category Cutoffs");
                StringBuilder det = new StringBuilder();
                appendDynamicCutoffsSummary(det, stats);
                views.rankDetail.setText(det.length() > 0 ? det.toString().trim() : ("Topper: " + formatScore(stats.topperScore)));
                views.rightMetric.setVisibility(View.GONE);
            }
        }

        private static void appendDynamicCutoffsSummary(StringBuilder sb, EveExamModels.LeaderboardStats stats) {
            if (stats == null) return;
            if (stats.dynamicCutoffs == null || stats.dynamicCutoffs.isEmpty()) {
                if ("auto".equalsIgnoreCase(stats.cutoffMode) || "smart_auto".equalsIgnoreCase(stats.cutoffSource) || stats.calibrating) {
                    sb.append("\nSmart Auto Cutoff: Insufficient data (needs ")
                            .append(stats.autoCutoffMinSample).append("+ attempts)");
                }
                if (stats.officialCutoffs != null && !stats.officialCutoffs.isEmpty()) {
                    Double genOff = stats.getOfficialCutoffForCategory("General");
                    if (genOff != null) {
                        sb.append("\nOfficial PY").append(stats.officialCutoffYear > 0 ? " (" + stats.officialCutoffYear + ")" : "")
                                .append(": Gen ").append(formatScore(genOff));
                    }
                }
                return;
            }
            String[] cats = new String[] { "General", "EWS", "OBC (NCL)", "MBC (NCL)", "SC", "ST", "PwD" };
            String[] shortNames = new String[] { "Gen", "EWS", "OBC", "MBC", "SC", "ST", "PwD" };
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < cats.length; i++) {
                Double val = stats.getCutoffForCategory(cats[i]);
                if (val == null) continue;
                if (line.length() > 0) line.append(" \u2022 ");
                line.append(shortNames[i]).append(" ").append(formatScore(val));
            }
            if (line.length() > 0) {
                String label = "manual".equalsIgnoreCase(stats.cutoffSource)
                        ? "Manual Cutoff"
                        : (stats.estimated ? "Estimated Auto Cutoff" : "Auto Cutoff");
                if (sb.length() > 0) sb.append("\n");
                sb.append(label).append(": ").append(line);
            } else if (stats.dynamicCutoffs.containsKey("overall")) {
                if (sb.length() > 0) sb.append("\n");
                sb.append("Estimated Cutoff: Overall ").append(formatScore(stats.dynamicCutoffs.get("overall")));
            }
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id && a.checked == b.checked;
        }

        static UItem of(int id, EveExamModels.LeaderboardStats stats, boolean adminMode) {
            UItem item = UItem.ofFactory(RankSummaryFactory.class);
            item.id = id;
            item.object = stats;
            item.checked = adminMode;
            item.enabled = false;
            return item;
        }
    }

    private static final class RankRowPayload {
        final int rank;
        final EveExamModels.LeaderboardEntry entry;
        final boolean isSelf;
        final String topSlotIcon;
        final boolean showRankDelta;
        final boolean lowPerfOrBatterySaver;

        RankRowPayload(
                int rank,
                EveExamModels.LeaderboardEntry entry,
                boolean isSelf,
                String topSlotIcon,
                boolean showRankDelta,
                boolean lowPerfOrBatterySaver) {
            this.rank = rank;
            this.entry = entry;
            this.isSelf = isSelf;
            this.topSlotIcon = topSlotIcon != null ? topSlotIcon : "";
            this.showRankDelta = showRankDelta;
            this.lowPerfOrBatterySaver = lowPerfOrBatterySaver;
        }
    }

    private static final class RowViews {
        final Theme.ResourcesProvider rp;
        final TextView rankBadge;
        final BackupImageView dpImageView;
        final AvatarDrawable dpFallbackDrawable;
        final FrameLayout medalBadgeBox;
        final BackupImageView medalAnimView;
        final AnimatedEmojiSpan.TextViewEmojis medalEmojiView;
        final TextView nameView;
        final TextView selfChip;
        final TextView deltaBadge;
        final TextView subView;
        final TextView scorePill;

        RowViews(
                Theme.ResourcesProvider rp,
                TextView rankBadge,
                BackupImageView dpImageView,
                AvatarDrawable dpFallbackDrawable,
                FrameLayout medalBadgeBox,
                BackupImageView medalAnimView,
                AnimatedEmojiSpan.TextViewEmojis medalEmojiView,
                TextView nameView,
                TextView selfChip,
                TextView deltaBadge,
                TextView subView,
                TextView scorePill) {
            this.rp = rp;
            this.rankBadge = rankBadge;
            this.dpImageView = dpImageView;
            this.dpFallbackDrawable = dpFallbackDrawable;
            this.medalBadgeBox = medalBadgeBox;
            this.medalAnimView = medalAnimView;
            this.medalEmojiView = medalEmojiView;
            this.nameView = nameView;
            this.selfChip = selfChip;
            this.deltaBadge = deltaBadge;
            this.subView = subView;
            this.scorePill = scorePill;
        }
    }

    private static FrameLayout createRankRowView(Context context, Theme.ResourcesProvider rp, boolean inspectable) {
        FrameLayout root = new FrameLayout(context);
        root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.setMinimumHeight(dp(64));
        if (!inspectable) {
            disableTouchFeedback(root);
        }

        TextView rankBadge = new TextView(context);
        rankBadge.setGravity(Gravity.CENTER);
        rankBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        rankBadge.setTypeface(AndroidUtilities.bold());
        disableTouchFeedback(rankBadge);

        // Circular Student DP + fallback initials AvatarDrawable + Top-3 animated medal icon overlay
        FrameLayout avatarContainer = new FrameLayout(context);
        disableTouchFeedback(avatarContainer);
        BackupImageView dpImageView = new BackupImageView(context);
        dpImageView.setRoundRadius(dp(20));
        disableTouchFeedback(dpImageView);
        AvatarDrawable dpFallbackDrawable = new AvatarDrawable();
        avatarContainer.addView(dpImageView, LayoutHelper.createFrame(40, 40, Gravity.TOP | Gravity.LEFT));

        FrameLayout medalBadgeBox = new FrameLayout(context);
        medalBadgeBox.setVisibility(View.GONE);
        disableTouchFeedback(medalBadgeBox);
        BackupImageView medalAnimView = new BackupImageView(context);
        medalAnimView.setRoundRadius(0);
        medalAnimView.setClipToOutline(false);
        disableTouchFeedback(medalAnimView);
        medalBadgeBox.addView(medalAnimView, LayoutHelper.createFrame(22, 22, Gravity.CENTER));
        AnimatedEmojiSpan.TextViewEmojis medalEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        medalEmojiView.setGravity(Gravity.CENTER);
        disableTouchFeedback(medalEmojiView);
        medalBadgeBox.addView(medalEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        avatarContainer.addView(medalBadgeBox, LayoutHelper.createFrame(24, 24, Gravity.BOTTOM | Gravity.RIGHT));

        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        disableTouchFeedback(col);

        LinearLayout nameRow = new LinearLayout(context);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        disableTouchFeedback(nameRow);

        TextView nameView = new TextView(context);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        nameView.setTypeface(AndroidUtilities.bold());
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        disableTouchFeedback(nameView);
        nameRow.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView selfChip = new TextView(context);
        selfChip.setText("YOU");
        selfChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
        selfChip.setTypeface(AndroidUtilities.bold());
        selfChip.setPadding(dp(6), dp(2), dp(6), dp(2));
        selfChip.setVisibility(View.GONE);
        disableTouchFeedback(selfChip);
        nameRow.addView(selfChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

        TextView deltaBadge = new TextView(context);
        deltaBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        deltaBadge.setTypeface(AndroidUtilities.bold());
        deltaBadge.setPadding(dp(5), dp(1), dp(5), dp(1));
        deltaBadge.setVisibility(View.GONE);
        disableTouchFeedback(deltaBadge);
        nameRow.addView(deltaBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

        col.addView(nameRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AnimatedEmojiSpan.TextViewEmojis subView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        subView.setSingleLine(true);
        subView.setEllipsize(TextUtils.TruncateAt.END);
        disableTouchFeedback(subView);
        col.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        TextView scorePill = new TextView(context);
        scorePill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        scorePill.setTypeface(AndroidUtilities.bold());
        scorePill.setPadding(dp(10), dp(5), dp(10), dp(5));
        disableTouchFeedback(scorePill);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        disableTouchFeedback(row);
        row.addView(rankBadge, LayoutHelper.createLinear(34, 26, Gravity.CENTER_VERTICAL, 12, 0, 8, 0));
        row.addView(avatarContainer, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));
        row.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
        row.addView(scorePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));

        row.setTag(new RowViews(rp, rankBadge, dpImageView, dpFallbackDrawable, medalBadgeBox, medalAnimView,
                medalEmojiView, nameView, selfChip, deltaBadge, subView, scorePill));
        root.addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 9, 0, 9));
        return root;
    }

    private static void bindRankRowView(View view, UItem item) {
        if (!(view instanceof FrameLayout) || !(item.object instanceof RankRowPayload)) {
            return;
        }
        FrameLayout root = (FrameLayout) view;
        if (root.getChildCount() == 0 || !(root.getChildAt(0).getTag() instanceof RowViews)) {
            return;
        }
        RowViews views = (RowViews) root.getChildAt(0).getTag();
        RankRowPayload p = (RankRowPayload) item.object;
        EveExamModels.LeaderboardEntry entry = p.entry;
        int rank = p.rank;
        boolean isSelf = p.isSelf;
        Theme.ResourcesProvider rp = views.rp;

        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int medalColor = rank <= 3 ? resolveMedalColor(rank - 1, rp) : gray;

        views.rankBadge.setText(formatRankBadge(rank));
        views.nameView.setText(entry.displayName);

        // Deterministic circular fallback avatar when user DP is absent
        long avatarSeed = !TextUtils.isEmpty(entry.publicId) ? Math.abs((long) entry.publicId.hashCode()) : rank;
        views.dpFallbackDrawable.setInfo(avatarSeed, entry.displayName, null);
        views.dpImageView.setImage(null, null, views.dpFallbackDrawable, entry);

        // Overlay custom Top-3 animated icon cleanly on/beside circular DP
        if (rank <= 3) {
            views.medalBadgeBox.setVisibility(View.VISIBLE);
            views.medalBadgeBox.setBackground(Theme.createCircleDrawable(dp(24), Theme.getColor(Theme.key_windowBackgroundWhite, rp)));
            String fallbackMedal = rank == 1 ? "\uD83E\uDD47" : (rank == 2 ? "\uD83E\uDD48" : "\uD83E\uDD49");
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(
                    views.medalAnimView,
                    views.medalEmojiView,
                    "lb_row_r" + rank + "_" + entry.examId,
                    p.topSlotIcon,
                    fallbackMedal,
                    22,
                    16,
                    rp
            );
            EveAdminAvatarChrome.pauseAnimatedVisual(views.medalAnimView, p.lowPerfOrBatterySaver);
        } else {
            views.medalBadgeBox.setVisibility(View.GONE);
            EveAdminAvatarChrome.detachAnimatedVisual(views.medalAnimView);
        }

        if (p.showRankDelta && entry.rankDelta != null && entry.rankDelta != 0) {
            boolean gained = entry.rankDelta > 0;
            int dColor = gained ? green : red;
            views.deltaBadge.setVisibility(View.VISIBLE);
            views.deltaBadge.setText((gained ? "\u25B2 +" : "\u25BC ") + Math.abs(entry.rankDelta));
            views.deltaBadge.setTextColor(dColor);
            views.deltaBadge.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(dColor, 0.14f)));
        } else {
            views.deltaBadge.setVisibility(View.GONE);
        }

        SpannableStringBuilder sub = new SpannableStringBuilder();
        if (!TextUtils.isEmpty(entry.examName)) {
            sub.append(EveAnimatedEmojiHelper.decode(entry.examName, views.subView.getPaint().getFontMetricsInt()));
        }
        if (entry.accuracy >= 60) {
            if (sub.length() > 0) sub.append(" \u2022 ");
            sub.append(String.valueOf(entry.accuracy)).append("% accuracy");
        }
        if (entry.timeTakenSeconds > 0) {
            if (sub.length() > 0) sub.append(" \u2022 ");
            sub.append(String.valueOf(entry.timeTakenSeconds / 60)).append("m ").append(String.valueOf(entry.timeTakenSeconds % 60)).append("s");
        }
        views.subView.setText(sub);
        views.subView.setVisibility(sub.length() == 0 ? View.GONE : View.VISIBLE);
        views.scorePill.setText(entry.total > 0 ? (formatScore(entry.score) + " / " + entry.total) : (formatScore(entry.score) + " pts"));

        if (isSelf) {
            root.setBackgroundColor(Theme.multAlpha(accent, 0.08f));
            views.selfChip.setVisibility(View.VISIBLE);
            views.selfChip.setTextColor(accent);
            views.selfChip.setBackground(Theme.createRoundRectDrawable(dp(6), Theme.multAlpha(accent, 0.14f)));
        } else if (rank <= 3) {
            root.setBackgroundColor(Theme.multAlpha(medalColor, 0.05f));
            views.selfChip.setVisibility(View.GONE);
        } else {
            root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
            views.selfChip.setVisibility(View.GONE);
        }

        views.rankBadge.setTextColor(rank <= 3 ? medalColor : gray);
        views.rankBadge.setBackground(Theme.createRoundRectDrawable(dp(8), Theme.multAlpha(medalColor, rank <= 3 ? 0.18f : 0.08f)));

        views.nameView.setTextColor(black);
        views.subView.setTextColor(gray);
        int pillColor = rank == 1 ? medalColor : accent;
        views.scorePill.setTextColor(pillColor);
        views.scorePill.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(pillColor, 0.12f)));
    }

    private static boolean rankPayloadsEqual(UItem a, UItem b) {
        if (!(a.object instanceof RankRowPayload) || !(b.object instanceof RankRowPayload)) {
            return Objects.equals(a.object, b.object);
        }
        RankRowPayload pa = (RankRowPayload) a.object;
        RankRowPayload pb = (RankRowPayload) b.object;
        return pa.rank == pb.rank && pa.isSelf == pb.isSelf
                && pa.showRankDelta == pb.showRankDelta
                && pa.lowPerfOrBatterySaver == pb.lowPerfOrBatterySaver
                && TextUtils.equals(pa.topSlotIcon, pb.topSlotIcon)
                && TextUtils.equals(pa.entry.publicId, pb.entry.publicId)
                && Objects.equals(pa.entry.rankDelta, pb.entry.rankDelta)
                && pa.entry.score == pb.entry.score;
    }

    private static final class StaticRankRowFactory extends UItem.UItemFactory<FrameLayout> {
        static {
            setup(new StaticRankRowFactory());
        }

        @Override
        public boolean isClickable() {
            return false;
        }

        @Override
        public FrameLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            return createRankRowView(context, rp, false);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            bindRankRowView(view, item);
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            return rankPayloadsEqual(a, b);
        }

        static UItem of(
                int id,
                int rank,
                EveExamModels.LeaderboardEntry entry,
                boolean isSelf,
                String topSlotIcon,
                boolean showRankDelta,
                boolean lowPerfOrBatterySaver) {
            UItem item = UItem.ofFactory(StaticRankRowFactory.class);
            item.id = id;
            item.enabled = false;
            item.object = new RankRowPayload(rank, entry, isSelf, topSlotIcon, showRankDelta, lowPerfOrBatterySaver);
            return item;
        }
    }

    private static final class InspectableRankRowFactory extends UItem.UItemFactory<FrameLayout> {
        static {
            setup(new InspectableRankRowFactory());
        }

        @Override
        public boolean isClickable() {
            return true;
        }

        @Override
        public FrameLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            return createRankRowView(context, rp, true);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            bindRankRowView(view, item);
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            return rankPayloadsEqual(a, b);
        }

        static UItem of(
                int id,
                int rank,
                EveExamModels.LeaderboardEntry entry,
                boolean isSelf,
                String topSlotIcon,
                boolean showRankDelta,
                boolean lowPerfOrBatterySaver) {
            UItem item = UItem.ofFactory(InspectableRankRowFactory.class);
            item.id = id;
            item.enabled = true;
            item.object = new RankRowPayload(rank, entry, isSelf, topSlotIcon, showRankDelta, lowPerfOrBatterySaver);
            return item;
        }
    }
}
