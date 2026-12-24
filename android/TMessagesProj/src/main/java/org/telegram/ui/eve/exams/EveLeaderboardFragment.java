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
import android.graphics.Canvas;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RLottieDrawable;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.EmojiAnimationsOverlay;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminRepository;
import org.telegram.ui.eve.admin.EveAdminStudentDetailFragment;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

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

    private static final int MENU_FILTER = 10;
    private static final int MENU_MORE = 11;
    private static final int SUB_OVERALL = 101;
    private static final int HERO_VISUAL_SIZE_DP = 172;
    private static final int HERO_EMOJI_SIZE_DP = 132;
    private static final int RANK_PILL_MAX_CONTENT_WIDTH_DP = 420;
    private static final long PREMIUM_EFFECT_SAFETY_TIMEOUT_MS = 6000L;

    private static final int ID_RETRY = 100;
    private static final int ID_HERO_HEADER = 150;
    private static final int ID_RANK_SUMMARY = 200;
    private static final int BASE_ENTRY_ID = 1000;

    private final String examIdOrOverall;
    private final String titleText;
    private final boolean adminInspectionMode;
    private final boolean syntheticPreviewMode;
    private final EveExamModels.LeaderboardTheme previewThemeOverride;
    private final boolean previewShowRankDelta;

    private EveAdminUiChrome.Chrome chrome;
    private UniversalRecyclerView listView;
    @Nullable private SimpleActionBarMenuItem filterMenuItem;
    private FrameLayout stickyYourRankWrapper;
    private LinearLayout stickyYourRankBar;
    @Nullable private BlurredBackgroundDrawable stickyPillBackground;
    private TextView stickyRankTitle;
    private TextView stickyRankDeltaView;
    private TextView stickyScoreView;
    private TextView stickyGapView;
    private int navigationBarHeight = 0;

    @Nullable private HeroHeaderViews activeHeroViews;
    @Nullable private String lastHeroVisualKey;
    private int heroBindNonce = 0;
    @Nullable private TLRPC.Document resolvedHeroStickerDoc;
    @Nullable private TLRPC.Document preloadedHeroEffectDoc;
    @Nullable private TLRPC.VideoSize preloadedHeroEffectVideoSize;
    @Nullable private View premiumEffectOverlay;
    @Nullable private ImageReceiver premiumEffectReceiver;
    @Nullable private ImageReceiver preloadEffectReceiver;
    private boolean effectWasPlayed = false;
    private int effectPlayNonce = 0;
    private final int[] heroWindowLoc = new int[2];
    private final int[] overlayWindowLoc = new int[2];
    private final Runnable effectSafetyTimeoutRunnable = this::stopPremiumStickerEffect;
    private final HeroInteractionBridge heroBridge = new HeroInteractionBridge() {
        @Override
        public void onHeroBound(@NonNull HeroHeaderViews views, @Nullable String descriptor, @NonNull String fallbackEmoji) {
            handleHeroBound(views, descriptor, fallbackEmoji);
        }

        @Override
        public void onHeroTap(@NonNull HeroHeaderViews views, @Nullable String descriptor, @NonNull String fallbackEmoji) {
            handleHeroTap(views, descriptor, fallbackEmoji);
        }
    };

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

    public static boolean shouldShowOverallOverflowMenu(@Nullable String examIdOrOverall, boolean syntheticPreviewMode) {
        return !syntheticPreviewMode
                && examIdOrOverall != null
                && !"overall".equalsIgnoreCase(examIdOrOverall.trim());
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
                        } else if (id == MENU_FILTER) {
                            showPeriodFilterPopup();
                        } else if (id == SUB_OVERALL) {
                            EveAdminUiChrome.safePresentFragment(
                                    EveLeaderboardFragment.this,
                                    new EveLeaderboardFragment("overall", "Overall"));
                        }
                    }
                },
                this::onThemeColorsUpdated
        );
        listView = chrome.listView;
        this.chrome = chrome;
        listView.setClipToPadding(false);
        listView.setDisableHighlightState(!isInspectionInteractive(adminInspectionMode, EveAdminConfig.isAdminAvailable()) && bundle != null);
        attachVisibleAnimationLifecycle(listView);

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            filterMenuItem = menu.addItem(MENU_FILTER, R.drawable.msg_calendar2, getResourceProvider());
            filterMenuItem.setContentDescription("Filter leaderboard period");
            if (shouldShowOverallOverflowMenu(examIdOrOverall, syntheticPreviewMode)) {
                SimpleActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other, getResourceProvider());
                moreItem.addSubItem(SUB_OVERALL, R.drawable.msg_stats, "Overall");
            }
        }
        updateHeaderSubtitle();

        premiumEffectOverlay = new View(context) {
            @Override
            protected void onDraw(@NonNull Canvas canvas) {
                super.onDraw(canvas);
                if (premiumEffectReceiver == null || activeHeroViews == null || activeHeroViews.heroBox == null) {
                    return;
                }
                FrameLayout box = activeHeroViews.heroBox;
                if (!box.isAttachedToWindow() || box.getWidth() <= 0 || box.getHeight() <= 0) {
                    return;
                }
                box.getLocationInWindow(heroWindowLoc);
                getLocationInWindow(overlayWindowLoc);
                float stickerCenterX = (heroWindowLoc[0] - overlayWindowLoc[0]) + box.getWidth() / 2f;
                float stickerCenterY = (heroWindowLoc[1] - overlayWindowLoc[1]) + box.getHeight() / 2f;
                float effectSize = dp(HERO_VISUAL_SIZE_DP) * 1.5f;
                float effectX = stickerCenterX - effectSize / 2f;
                float effectY = stickerCenterY - effectSize / 2f;
                if (getWidth() > 0 && effectSize <= getWidth()) {
                    effectX = Math.max(0f, Math.min(effectX, getWidth() - effectSize));
                }
                if (getHeight() > 0 && effectSize <= getHeight()) {
                    effectY = Math.max(0f, Math.min(effectY, getHeight() - effectSize));
                }
                premiumEffectReceiver.setImageCoords(effectX, effectY, effectSize, effectSize);
                premiumEffectReceiver.draw(canvas);

                RLottieDrawable lottie = premiumEffectReceiver.getLottieAnimation();
                if (lottie != null) {
                    if (lottie.isRunning()) {
                        effectWasPlayed = true;
                    }
                    if (effectWasPlayed && (!lottie.isRunning() || lottie.getCurrentFrame() >= lottie.getFramesCount() - 2)) {
                        AndroidUtilities.runOnUIThread(EveLeaderboardFragment.this::stopPremiumStickerEffect);
                    } else if (!effectWasPlayed && !lottie.isRunning()) {
                        lottie.setCurrentFrame(0, false, true);
                        lottie.start();
                        invalidate();
                    } else {
                        invalidate();
                    }
                } else if (getVisibility() == View.VISIBLE) {
                    invalidate();
                }
            }
        };
        premiumEffectOverlay.setClickable(false);
        premiumEffectOverlay.setFocusable(false);
        premiumEffectOverlay.setVisibility(View.GONE);
        premiumEffectReceiver = new ImageReceiver(premiumEffectOverlay);
        premiumEffectReceiver.setLayerNum(Integer.MAX_VALUE);
        premiumEffectReceiver.setAllowStartAnimation(true);
        premiumEffectReceiver.setAllowStartLottieAnimation(true);
        premiumEffectReceiver.setAutoRepeat(0);
        premiumEffectReceiver.setAllowDecodeSingleFrame(false);
        preloadEffectReceiver = new ImageReceiver(premiumEffectOverlay);
        preloadEffectReceiver.setLayerNum(Integer.MAX_VALUE);
        preloadEffectReceiver.setAllowStartAnimation(false);
        preloadEffectReceiver.setAllowStartLottieAnimation(false);
        preloadEffectReceiver.setAutoRepeat(0);
        preloadEffectReceiver.setAllowDecodeSingleFrame(true);
        int overlayInsertIdx = chrome.rootView.indexOfChild(listView) + 1;
        if (overlayInsertIdx <= 0 || overlayInsertIdx > chrome.rootView.getChildCount()) {
            overlayInsertIdx = chrome.rootView.getChildCount();
        }
        chrome.rootView.addView(
                premiumEffectOverlay,
                overlayInsertIdx,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        stickyYourRankWrapper = buildStickyYourRankBar(context, getResourceProvider());
        stickyYourRankBar.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((bottom - top) != (oldBottom - oldTop)) {
                applyLeaderboardBottomPadding();
            }
        });
        int pillInsertIdx = chrome.rootView.indexOfChild(chrome.navigationBarFadeView) + 1;
        if (pillInsertIdx <= 0 || pillInsertIdx > chrome.rootView.getChildCount()) {
            pillInsertIdx = chrome.rootView.getChildCount();
        }
        chrome.rootView.addView(
                stickyYourRankWrapper,
                pillInsertIdx,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));
        chrome.setOnInsetsChangedListener(() -> {
            navigationBarHeight = chrome.getNavigationBarHeight();
            applyLeaderboardBottomPadding();
        });
        navigationBarHeight = chrome.getNavigationBarHeight();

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

    private void updateChildRowAnimations(@Nullable View child, boolean forcePause) {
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
            if (forcePause && activeHeroViews == hv) {
                stopPremiumStickerEffect();
            }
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
        stopPremiumStickerEffect();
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
        stopPremiumStickerEffect();
        clearPreloadedHeroTapEffect();
        activeHeroViews = null;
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
                && Double.compare(a.stats.topperScore, b.stats.topperScore) == 0
                && Double.compare(a.stats.averageScore, b.stats.averageScore) == 0
                && Objects.equals(a.stats.myRank, b.stats.myRank)
                && Objects.equals(a.stats.myPercentile, b.stats.myPercentile)
                && Objects.equals(a.stats.myScore, b.stats.myScore)
                && Objects.equals(a.stats.nextRankScoreGap, b.stats.nextRankScoreGap)
                && Objects.equals(a.stats.dynamicCutoffs, b.stats.dynamicCutoffs);
    }

    private void updateHeaderSubtitle() {
        if (simpleActionBar == null) return;
        String suffix = "";
        if (PERIOD_WEEKLY.equals(activePeriod)) {
            suffix = " \u2022 Weekly";
        } else if (PERIOD_MONTHLY.equals(activePeriod)) {
            suffix = " \u2022 Monthly";
        }
        simpleActionBar.setSubtitle(titleText + suffix);
    }

    private void showPeriodFilterPopup() {
        if (destroyed || filterMenuItem == null) return;
        ItemOptions opts = ItemOptions.makeOptions(this, filterMenuItem);
        opts.add(
                PERIOD_ALL_TIME.equals(activePeriod) ? R.drawable.ic_ab_done : 0,
                "All-Time",
                () -> switchPeriod(PERIOD_ALL_TIME));
        opts.add(
                PERIOD_WEEKLY.equals(activePeriod) ? R.drawable.ic_ab_done : 0,
                "Weekly",
                () -> switchPeriod(PERIOD_WEEKLY));
        opts.add(
                PERIOD_MONTHLY.equals(activePeriod) ? R.drawable.ic_ab_done : 0,
                "Monthly",
                () -> switchPeriod(PERIOD_MONTHLY));
        opts.show();
    }

    private void switchPeriod(@NonNull String nextPeriod) {
        if (TextUtils.equals(activePeriod, nextPeriod)) return;
        activePeriod = nextPeriod;
        updateHeaderSubtitle();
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

    private FrameLayout buildStickyYourRankBar(Context context, Theme.ResourcesProvider rp) {
        FrameLayout wrapper = new FrameLayout(context);
        wrapper.setClipChildren(false);
        wrapper.setClipToPadding(false);
        wrapper.setVisibility(View.GONE);
        wrapper.setPadding(0, 0, 0, Math.max(0, navigationBarHeight));

        final int maxPillWidthPx = dp(RANK_PILL_MAX_CONTENT_WIDTH_DP + DialogsActivity.MAIN_TABS_MARGIN * 2);
        LinearLayout pill = new LinearLayout(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int w = MeasureSpec.getSize(widthMeasureSpec);
                int clamped = w > maxPillWidthPx ? maxPillWidthPx : w;
                int mode = MeasureSpec.getMode(widthMeasureSpec);
                int effectiveSpec = (mode != MeasureSpec.UNSPECIFIED && w > maxPillWidthPx)
                        ? MeasureSpec.makeMeasureSpec(clamped, MeasureSpec.EXACTLY)
                        : widthMeasureSpec;
                super.onMeasure(effectiveSpec, heightMeasureSpec);
            }
        };
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setMinimumHeight(dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS));
        pill.setClipChildren(false);
        pill.setClipToPadding(false);
        pill.setPadding(
                dp(DialogsActivity.MAIN_TABS_MARGIN),
                dp(DialogsActivity.MAIN_TABS_MARGIN),
                dp(DialogsActivity.MAIN_TABS_MARGIN),
                dp(DialogsActivity.MAIN_TABS_MARGIN));
        pill.setVisibility(View.GONE);

        // Reuse Telegram Home floating Liquid Glass bar styling (MainTabsActivity.java / BlurredBackgroundProviderImpl.mainTabs).
        BaseFragmentSimpleGlass simpleGlass = getBaseSimpleGlass();
        if (simpleGlass != null) {
            stickyPillBackground = simpleGlass.factory.create(
                    pill, BlurredBackgroundProviderImpl.mainTabs(rp));
            stickyPillBackground.setRadius(dp(DialogsActivity.MAIN_TABS_HEIGHT / 2f));
            stickyPillBackground.setPadding(dp(DialogsActivity.MAIN_TABS_MARGIN - 0.334f));
            pill.setBackground(stickyPillBackground);
        }

        LinearLayout inner = new LinearLayout(context);
        inner.setOrientation(LinearLayout.HORIZONTAL);
        inner.setGravity(Gravity.CENTER_VERTICAL);
        inner.setMinimumHeight(dp(DialogsActivity.MAIN_TABS_HEIGHT));
        inner.setPadding(dp(18), dp(8), dp(14), dp(8));

        LinearLayout leftCol = new LinearLayout(context);
        leftCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout rankLine = new LinearLayout(context);
        rankLine.setOrientation(LinearLayout.HORIZONTAL);
        rankLine.setGravity(Gravity.CENTER_VERTICAL);

        stickyRankTitle = new TextView(context);
        stickyRankTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        stickyRankTitle.setTypeface(AndroidUtilities.bold());
        stickyRankTitle.setSingleLine(true);
        stickyRankTitle.setEllipsize(TextUtils.TruncateAt.END);
        rankLine.addView(stickyRankTitle, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        stickyRankDeltaView = new TextView(context);
        stickyRankDeltaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        stickyRankDeltaView.setTypeface(AndroidUtilities.bold());
        stickyRankDeltaView.setPadding(dp(6), dp(1), dp(6), dp(1));
        stickyRankDeltaView.setVisibility(View.GONE);
        rankLine.addView(stickyRankDeltaView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));

        leftCol.addView(rankLine, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        stickyGapView = new TextView(context);
        stickyGapView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        stickyGapView.setSingleLine(true);
        stickyGapView.setEllipsize(TextUtils.TruncateAt.END);
        leftCol.addView(stickyGapView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

        inner.addView(leftCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        stickyScoreView = new TextView(context);
        stickyScoreView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        stickyScoreView.setTypeface(AndroidUtilities.bold());
        stickyScoreView.setPadding(dp(10), dp(5), dp(10), dp(5));
        inner.addView(stickyScoreView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));

        pill.addView(inner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        pill.setOnClickListener(v -> scrollToSelfRow());
        stickyYourRankBar = pill;
        wrapper.addView(
                pill,
                LayoutHelper.createFrame(
                        LayoutHelper.MATCH_PARENT,
                        LayoutHelper.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        return wrapper;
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

    public static int computeLeaderboardBottomPaddingPx(
            int stickyVisibility,
            int stickyHeightPx,
            int navBarHeightPx) {
        int safeNav = Math.max(0, navBarHeightPx);
        if (stickyVisibility == View.VISIBLE) {
            int effectiveSticky = stickyHeightPx > 0 ? stickyHeightPx : dp(84);
            return effectiveSticky + safeNav + dp(20);
        }
        return safeNav + dp(20);
    }

    private void applyLeaderboardBottomPadding() {
        int safeNav = Math.max(0, navigationBarHeight);
        if (stickyYourRankWrapper != null && stickyYourRankWrapper.getPaddingBottom() != safeNav) {
            stickyYourRankWrapper.setPadding(0, 0, 0, safeNav);
        }
        if (listView == null) {
            return;
        }
        listView.setClipToPadding(false);
        int vis = stickyYourRankBar != null ? stickyYourRankBar.getVisibility() : View.GONE;
        int pillH = stickyYourRankBar != null ? stickyYourRankBar.getHeight() : 0;
        if (chrome != null) {
            int effectivePillH = pillH > 0 ? pillH : dp(84);
            chrome.setExtraBottomPadPx(vis == View.VISIBLE ? effectivePillH + dp(20) : dp(20));
        } else {
            int bottomPad = computeLeaderboardBottomPaddingPx(vis, pillH, safeNav);
            if (listView.getPaddingBottom() != bottomPad) {
                listView.setPadding(listView.getPaddingLeft(), listView.getPaddingTop(), listView.getPaddingRight(), bottomPad);
            }
        }
    }

    private void updateStickyYourRankBar() {
        if (stickyYourRankBar == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        EveExamModels.LeaderboardStats stats = bundle != null ? bundle.stats : null;
        if (adminInspectionMode || stats == null) {
            stickyYourRankBar.setVisibility(View.GONE);
            if (stickyYourRankWrapper != null) {
                stickyYourRankWrapper.setVisibility(View.GONE);
            }
            if (chrome != null) {
                chrome.setHideNavigationBarFade(false);
            }
            applyLeaderboardBottomPadding();
            return;
        }
        stickyYourRankBar.setVisibility(View.VISIBLE);
        if (stickyYourRankWrapper != null) {
            stickyYourRankWrapper.setVisibility(View.VISIBLE);
        }
        if (chrome != null) {
            chrome.setHideNavigationBarFade(true);
        }
        applyLeaderboardBottomPadding();

        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int green = Theme.getColor(Theme.key_color_green, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);

        if (stickyPillBackground != null) {
            stickyPillBackground.updateColors();
            stickyYourRankBar.invalidate();
        }

        String rankLabel = stats.myRank != null
                ? ("Your Rank: " + stats.myRank + (stats.participants > 0 ? " of " + stats.participants : ""))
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
                bundle != null ? bundle.stats : null,
                heroBridge));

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
                    R.drawable.eve_ic_fluent_retake,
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
            items.add(EmptyStateRowFactory.of(
                    ID_RETRY + 1,
                    PERIOD_ALL_TIME.equals(activePeriod)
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

    /**
     * Borderless empty-state label (no {@code TextInfoPrivacyCell} or {@code greydivider_*} shadow bar).
     */
    private static final class EmptyStateRowFactory extends UItem.UItemFactory<TextView> {
        static {
            setup(new EmptyStateRowFactory());
        }

        @Override
        public boolean isClickable() {
            return false;
        }

        @Override
        public boolean isShadow() {
            return true;
        }

        @Override
        public TextView createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            TextView tv = new TextView(context);
            tv.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            tv.setTag(RecyclerListView.TAG_NOT_SECTION);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            tv.setPadding(dp(24), dp(16), dp(24), dp(24));
            tv.setBackground(null);
            return tv;
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (!(view instanceof TextView)) {
                return;
            }
            TextView tv = (TextView) view;
            tv.setBackground(null);
            tv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, null));
            tv.setText(item.text != null ? item.text : "");
        }

        static UItem of(int id, CharSequence text) {
            UItem item = UItem.ofFactory(EmptyStateRowFactory.class);
            item.id = id;
            item.text = text;
            item.enabled = false;
            item.hideDivider = true;
            return item;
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
        if (rank <= 3) return "";
        return String.valueOf(rank);
    }

    private static void disableTouchFeedback(View v) {
        if (v == null) return;
        v.setClickable(false);
        v.setFocusable(false);
        v.setLongClickable(false);
        v.setSoundEffectsEnabled(false);
    }

    public static boolean shouldTriggerHeroTapEffect(@Nullable TLRPC.Document effectDoc) {
        return effectDoc != null;
    }

    private interface HeroInteractionBridge {
        void onHeroBound(@NonNull HeroHeaderViews views, @Nullable String descriptor, @NonNull String fallbackEmoji);
        void onHeroTap(@NonNull HeroHeaderViews views, @Nullable String descriptor, @NonNull String fallbackEmoji);
    }

    private void handleHeroBound(@NonNull HeroHeaderViews views, @Nullable String descriptor, @NonNull String fallbackEmoji) {
        activeHeroViews = views;
        String raw = descriptor != null ? descriptor.trim() : "";
        String bindKey = examIdOrOverall + "|" + raw + "|" + fallbackEmoji;
        if (Objects.equals(bindKey, lastHeroVisualKey)) {
            return;
        }
        lastHeroVisualKey = bindKey;
        final int nonce = ++heroBindNonce;
        stopPremiumStickerEffect();
        clearPreloadedHeroTapEffect();
        resolvedHeroStickerDoc = null;

        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(raw);
        if (animSpec != null && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            if (animSpec.isSticker) {
                EveAdminAvatarChrome.resolveStickerDocument(currentAccount, animSpec, doc -> {
                    if (destroyed || nonce != heroBindNonce || doc == null) {
                        return;
                    }
                    resolvedHeroStickerDoc = doc;
                    preloadHeroTapEffectForDocument(doc);
                });
            } else {
                TLRPC.Document emojiDoc = null;
                try {
                    emojiDoc = AnimatedEmojiDrawable.findDocument(currentAccount, animSpec.documentId);
                } catch (Throwable ignored) {
                }
                if (emojiDoc != null) {
                    resolvedHeroStickerDoc = emojiDoc;
                    preloadHeroTapEffectForDocument(emojiDoc);
                }
            }
        } else {
            String displayEmoji = (!raw.isEmpty() && animSpec == null) ? raw : fallbackEmoji;
            preloadHeroTapEffectForEmoji(displayEmoji);
        }
    }

    private void preloadHeroTapEffectForDocument(@Nullable TLRPC.Document stickerDoc) {
        if (destroyed || stickerDoc == null) {
            return;
        }
        TLRPC.VideoSize premEffect = MessageObject.getPremiumStickerAnimation(stickerDoc);
        if (premEffect != null) {
            preloadHeroTapEffect(stickerDoc, premEffect);
            return;
        }
        String emoticon = MessageObject.findAnimatedEmojiEmoticon(stickerDoc, null);
        TLRPC.Document emojiEffect = EveAdminAvatarChrome.findInteractiveEmojiEffectDocument(currentAccount, emoticon);
        if (emojiEffect != null) {
            preloadHeroTapEffect(emojiEffect, null);
        }
    }

    private void preloadHeroTapEffectForEmoji(@Nullable String emoji) {
        if (destroyed || TextUtils.isEmpty(emoji)) {
            return;
        }
        TLRPC.Document emojiEffect = EveAdminAvatarChrome.findInteractiveEmojiEffectDocument(currentAccount, emoji);
        if (emojiEffect != null) {
            preloadHeroTapEffect(emojiEffect, null);
        }
    }

    private void preloadHeroTapEffect(@NonNull TLRPC.Document doc, @Nullable TLRPC.VideoSize effectVideoSize) {
        preloadedHeroEffectDoc = doc;
        preloadedHeroEffectVideoSize = effectVideoSize;
        if (destroyed || !EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            return;
        }
        try {
            ImageLocation location = effectVideoSize != null
                    ? ImageLocation.getForDocument(effectVideoSize, doc)
                    : ImageLocation.getForDocument(doc);
            if (location == null) {
                return;
            }
            MediaDataController.getInstance(currentAccount).preloadImage(location, FileLoader.PRIORITY_NORMAL_UP);
            if (preloadEffectReceiver != null) {
                if (!preloadEffectReceiver.isAttachedToWindow()) {
                    preloadEffectReceiver.onAttachedToWindow();
                }
                int w = Math.max(140, EmojiAnimationsOverlay.getFilterWidth());
                boolean pcache = SharedConfig.getDevicePerformanceClass() <= SharedConfig.PERFORMANCE_CLASS_AVERAGE || !BuildVars.DEBUG_VERSION;
                preloadEffectReceiver.setUniqKeyPrefix("preload_eve_lb_" + doc.id + "_");
                preloadEffectReceiver.setImage(
                        location,
                        w + "_" + w + (pcache ? "_pcache" : ""),
                        null,
                        "tgs",
                        doc,
                        1);
            }
        } catch (Throwable ignored) {
            // Preloading is best-effort and skipped cleanly if native RLottie/FileLoader is unavailable in JVM tests.
        }
    }

    private void clearPreloadedHeroTapEffect() {
        preloadedHeroEffectDoc = null;
        preloadedHeroEffectVideoSize = null;
        if (preloadEffectReceiver != null) {
            try {
                preloadEffectReceiver.clearImage();
                if (preloadEffectReceiver.isAttachedToWindow()) {
                    preloadEffectReceiver.onDetachedFromWindow();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleHeroTap(@NonNull HeroHeaderViews views, @Nullable String descriptor, @NonNull String fallbackEmoji) {
        if (destroyed || views.heroBox == null) {
            return;
        }
        activeHeroViews = views;
        TLRPC.Document effectDoc = preloadedHeroEffectDoc;
        TLRPC.VideoSize effectVideoSize = preloadedHeroEffectVideoSize;
        if (effectDoc == null) {
            String raw = descriptor != null ? descriptor.trim() : "";
            EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(raw);
            if (views.heroAnimView.getVisibility() == View.VISIBLE) {
                TLRPC.Document stickerDoc = resolvedHeroStickerDoc;
                if (stickerDoc == null && views.heroAnimView.getAnimatedEmojiDrawable() != null) {
                    stickerDoc = views.heroAnimView.getAnimatedEmojiDrawable().getDocument();
                }
                if (stickerDoc == null && animSpec != null && !animSpec.isSticker && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
                    try {
                        stickerDoc = AnimatedEmojiDrawable.findDocument(currentAccount, animSpec.documentId);
                    } catch (Throwable ignored) {
                    }
                }
                if (stickerDoc != null) {
                    TLRPC.VideoSize premEffect = MessageObject.getPremiumStickerAnimation(stickerDoc);
                    if (premEffect != null) {
                        effectDoc = stickerDoc;
                        effectVideoSize = premEffect;
                    } else {
                        String emoticon = MessageObject.findAnimatedEmojiEmoticon(stickerDoc, null);
                        TLRPC.Document emojiEffect = EveAdminAvatarChrome.findInteractiveEmojiEffectDocument(currentAccount, emoticon);
                        if (emojiEffect != null) {
                            effectDoc = emojiEffect;
                        }
                    }
                }
            } else if (views.heroEmojiView.getVisibility() == View.VISIBLE) {
                String displayEmoji = (!raw.isEmpty() && animSpec == null) ? raw : fallbackEmoji;
                effectDoc = EveAdminAvatarChrome.findInteractiveEmojiEffectDocument(currentAccount, displayEmoji);
            }
        }

        // Match EveMaintenanceFragment: only trigger bounce, haptics, and overlay when a separate premium/interactive effect exists.
        // Never restart or interrupt the base continuously looping animation on tap.
        if (!shouldTriggerHeroTapEffect(effectDoc)) {
            return;
        }

        try {
            views.heroBox.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
        } catch (Throwable ignored) {
        }
        views.heroBox.animate().cancel();
        views.heroBox.animate()
                .scaleX(0.91f)
                .scaleY(0.91f)
                .setDuration(85L)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT)
                .withEndAction(() -> {
                    if (!destroyed && views.heroBox != null) {
                        views.heroBox.animate()
                                .scaleX(1.0f)
                                .scaleY(1.0f)
                                .setDuration(260L)
                                .setInterpolator(CubicBezierInterpolator.EASE_OUT_BACK)
                                .start();
                    }
                })
                .start();

        playPremiumStickerEffect(effectDoc, effectVideoSize);
    }

    private void playPremiumStickerEffect(@NonNull TLRPC.Document doc, @Nullable TLRPC.VideoSize effectVideoSize) {
        if (destroyed || premiumEffectOverlay == null || premiumEffectReceiver == null) {
            return;
        }
        stopPremiumStickerEffect();
        effectWasPlayed = false;
        premiumEffectOverlay.setVisibility(View.VISIBLE);
        if (!premiumEffectReceiver.isAttachedToWindow()) {
            premiumEffectReceiver.onAttachedToWindow();
        }
        int w = Math.max(140, EmojiAnimationsOverlay.getFilterWidth());
        boolean pcache = SharedConfig.getDevicePerformanceClass() <= SharedConfig.PERFORMANCE_CLASS_AVERAGE || !BuildVars.DEBUG_VERSION;
        premiumEffectReceiver.setUniqKeyPrefix((++effectPlayNonce) + "_eve_lb_");
        premiumEffectReceiver.setDelegate(new ImageReceiver.ImageReceiverDelegate() {
            @Override
            public void didSetImage(ImageReceiver imageReceiver, boolean set, boolean thumb, boolean memCache) {
                RLottieDrawable lottie = imageReceiver.getLottieAnimation();
                if (lottie != null) {
                    lottie.setAutoRepeat(0);
                    lottie.setCurrentFrame(0, false, true);
                    lottie.start();
                }
                if (premiumEffectOverlay != null) {
                    premiumEffectOverlay.invalidate();
                }
            }

            @Override
            public void onAnimationReady(ImageReceiver imageReceiver) {
                RLottieDrawable lottie = imageReceiver.getLottieAnimation();
                if (lottie != null) {
                    lottie.setAutoRepeat(0);
                    lottie.setCurrentFrame(0, false, true);
                    lottie.start();
                }
                if (premiumEffectOverlay != null) {
                    premiumEffectOverlay.invalidate();
                }
            }
        });
        ImageLocation location = effectVideoSize != null
                ? ImageLocation.getForDocument(effectVideoSize, doc)
                : ImageLocation.getForDocument(doc);
        premiumEffectReceiver.setImage(
                location,
                w + "_" + w + (pcache ? "_pcache" : ""),
                null,
                "tgs",
                doc,
                1);
        premiumEffectOverlay.invalidate();
        AndroidUtilities.runOnUIThread(effectSafetyTimeoutRunnable, PREMIUM_EFFECT_SAFETY_TIMEOUT_MS);
    }

    private void stopPremiumStickerEffect() {
        AndroidUtilities.cancelRunOnUIThread(effectSafetyTimeoutRunnable);
        effectWasPlayed = false;
        if (premiumEffectReceiver != null) {
            RLottieDrawable lottie = premiumEffectReceiver.getLottieAnimation();
            if (lottie != null) {
                lottie.stop();
            }
            premiumEffectReceiver.setDelegate(null);
            premiumEffectReceiver.clearImage();
            if (premiumEffectReceiver.isAttachedToWindow()) {
                premiumEffectReceiver.onDetachedFromWindow();
            }
        }
        if (premiumEffectOverlay != null) {
            premiumEffectOverlay.setVisibility(View.GONE);
        }
    }

    private static final class HeroHeaderPayload {
        final String examId;
        final String titleText;
        final EveExamModels.LeaderboardTheme theme;
        final EveExamModels.LeaderboardStats stats;
        @Nullable final HeroInteractionBridge bridge;

        HeroHeaderPayload(
                String examId,
                String titleText,
                EveExamModels.LeaderboardTheme theme,
                EveExamModels.LeaderboardStats stats,
                @Nullable HeroInteractionBridge bridge) {
            this.examId = examId != null ? examId : "overall";
            this.titleText = titleText != null ? titleText : "";
            this.theme = theme != null ? theme : EveExamModels.LeaderboardTheme.EMPTY;
            this.stats = stats;
            this.bridge = bridge;
        }
    }

    private static final class HeroHeaderViews {
        final Theme.ResourcesProvider rp;
        final FrameLayout heroBox;
        final BackupImageView heroAnimView;
        final AnimatedEmojiSpan.TextViewEmojis heroEmojiView;
        @Nullable HeroInteractionBridge bridge;
        @Nullable String boundDescriptor;
        @NonNull String boundFallbackEmoji = "\uD83C\uDFC6";

        HeroHeaderViews(
                Theme.ResourcesProvider rp,
                FrameLayout heroBox,
                BackupImageView heroAnimView,
                AnimatedEmojiSpan.TextViewEmojis heroEmojiView) {
            this.rp = rp;
            this.heroBox = heroBox;
            this.heroAnimView = heroAnimView;
            this.heroEmojiView = heroEmojiView;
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
        public boolean isShadow() {
            // Prevent UniversalAdapter from adding R.drawable.greydivider_bottom directly below the hero sticker in empty state.
            return true;
        }

        @Override
        public LinearLayout createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider rp) {
            LinearLayout root = new LinearLayout(context);
            root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.setTag(RecyclerListView.TAG_NOT_SECTION);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER_HORIZONTAL);
            root.setPadding(dp(16), dp(12), dp(16), dp(16));

            FrameLayout heroBox = new FrameLayout(context);
            heroBox.setClickable(true);
            heroBox.setFocusable(true);
            heroBox.setSoundEffectsEnabled(false);
            BackupImageView heroAnimView = new BackupImageView(context);
            heroAnimView.setAspectFit(true);
            heroAnimView.setRoundRadius(0);
            heroAnimView.setClipToOutline(false);
            disableTouchFeedback(heroAnimView);
            heroBox.addView(heroAnimView, LayoutHelper.createFrame(HERO_VISUAL_SIZE_DP, HERO_VISUAL_SIZE_DP, Gravity.CENTER));

            AnimatedEmojiSpan.TextViewEmojis heroEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            heroEmojiView.setCacheType(org.telegram.ui.Components.AnimatedEmojiDrawable.CACHE_TYPE_EVE_VISUAL_HD);
            heroEmojiView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, HERO_EMOJI_SIZE_DP);
            heroEmojiView.setGravity(Gravity.CENTER);
            disableTouchFeedback(heroEmojiView);
            heroBox.addView(heroEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

            HeroHeaderViews views = new HeroHeaderViews(rp, heroBox, heroAnimView, heroEmojiView);
            heroBox.setOnClickListener(v -> {
                if (views.bridge != null) {
                    views.bridge.onHeroTap(views, views.boundDescriptor, views.boundFallbackEmoji);
                }
            });

            root.addView(heroBox, LayoutHelper.createLinear(HERO_VISUAL_SIZE_DP, HERO_VISUAL_SIZE_DP, Gravity.CENTER_HORIZONTAL));
            heroBox.setTag(views);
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

            views.bridge = p.bridge;
            views.boundDescriptor = p.theme.heroIcon;
            views.boundFallbackEmoji = "\uD83C\uDFC6";
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(
                    views.heroAnimView,
                    views.heroEmojiView,
                    "lb_hero_" + p.examId,
                    p.theme.heroIcon,
                    "\uD83C\uDFC6",
                    HERO_VISUAL_SIZE_DP,
                    HERO_EMOJI_SIZE_DP,
                    rp
            );
            EveAdminAvatarChrome.pauseAnimatedVisual(views.heroAnimView, isBatterySaverOrLowPerf(root.getContext()));
            if (p.bridge != null) {
                p.bridge.onHeroBound(views, p.theme.heroIcon, "\uD83C\uDFC6");
            }
        }

        @Override
        public boolean equals(UItem a, UItem b) {
            return a.id == b.id;
        }

        @Override
        public boolean contentsEquals(UItem a, UItem b) {
            if (!(a.object instanceof HeroHeaderPayload) || !(b.object instanceof HeroHeaderPayload)) {
                return Objects.equals(a.object, b.object);
            }
            HeroHeaderPayload pa = (HeroHeaderPayload) a.object;
            HeroHeaderPayload pb = (HeroHeaderPayload) b.object;
            return TextUtils.equals(pa.examId, pb.examId)
                    && TextUtils.equals(pa.titleText, pb.titleText)
                    && TextUtils.equals(pa.theme.heroIcon, pb.theme.heroIcon);
        }

        static UItem of(
                int id,
                String examId,
                String titleText,
                EveExamModels.LeaderboardTheme theme,
                EveExamModels.LeaderboardStats stats,
                @Nullable HeroInteractionBridge bridge) {
            UItem item = UItem.ofFactory(HeroHeaderFactory.class);
            item.id = id;
            item.enabled = false;
            item.object = new HeroHeaderPayload(examId, titleText, theme, stats, bridge);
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
        public boolean isShadow() {
            // Standalone bordered card; prevent UniversalAdapter from inserting a greydivider_bottom below it in empty state.
            return true;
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
        final int currentAccount;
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
        final View dividerView;

        RowViews(
                Theme.ResourcesProvider rp,
                int currentAccount,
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
                TextView scorePill,
                View dividerView) {
            this.rp = rp;
            this.currentAccount = currentAccount;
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
            this.dividerView = dividerView;
        }
    }

    private static FrameLayout createRankRowView(
            Context context,
            Theme.ResourcesProvider rp,
            boolean inspectable,
            int currentAccount) {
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

        // Clean full-size avatar slot:
        // - Ranks 1-3: ONLY full-size Admin-configured animated sticker/emoji/DP (no initials circle behind it)
        // - Ranks 4+: Student's profile DP (BackupImageView + AvatarDrawable)
        FrameLayout avatarContainer = new FrameLayout(context);
        disableTouchFeedback(avatarContainer);
        BackupImageView dpImageView = new BackupImageView(context);
        dpImageView.setRoundRadius(dp(22));
        disableTouchFeedback(dpImageView);
        AvatarDrawable dpFallbackDrawable = new AvatarDrawable();
        avatarContainer.addView(dpImageView, LayoutHelper.createFrame(44, 44, Gravity.CENTER));

        FrameLayout medalBadgeBox = new FrameLayout(context);
        medalBadgeBox.setVisibility(View.GONE);
        disableTouchFeedback(medalBadgeBox);
        BackupImageView medalAnimView = new BackupImageView(context);
        medalAnimView.setAspectFit(true);
        medalAnimView.setRoundRadius(0);
        medalAnimView.setClipToOutline(false);
        disableTouchFeedback(medalAnimView);
        medalBadgeBox.addView(medalAnimView, LayoutHelper.createFrame(44, 44, Gravity.CENTER));
        AnimatedEmojiSpan.TextViewEmojis medalEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        medalEmojiView.setGravity(Gravity.CENTER);
        disableTouchFeedback(medalEmojiView);
        medalBadgeBox.addView(medalEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        avatarContainer.addView(medalBadgeBox, LayoutHelper.createFrame(44, 44, Gravity.CENTER));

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

        View dividerView = new View(context);
        dividerView.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
        dividerView.setVisibility(View.GONE);

        row.setTag(new RowViews(rp, currentAccount, rankBadge, dpImageView, dpFallbackDrawable, medalBadgeBox, medalAnimView,
                medalEmojiView, nameView, selfChip, deltaBadge, subView, scorePill, dividerView));
        root.addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 9, 0, 9));
        FrameLayout.LayoutParams divLp = LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM, 108, 0, 0, 0);
        divLp.height = 1;
        root.addView(dividerView, divLp);
        return root;
    }

    private static long parsePositiveTelegramUserId(@Nullable String rawId) {
        if (TextUtils.isEmpty(rawId)) {
            return 0L;
        }
        String clean = rawId.trim();
        for (int i = 0; i < clean.length(); i++) {
            if (!Character.isDigit(clean.charAt(i))) {
                return 0L;
            }
        }
        try {
            long val = Long.parseLong(clean);
            return val > 0L ? val : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static void bindRankRowView(View view, UItem item, boolean divider) {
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
        int surface = Theme.getColor(Theme.key_windowBackgroundWhite, rp);

        // Zero-rainbow Telegram surface
        root.setBackgroundColor(surface);
        views.selfChip.setVisibility(View.GONE);

        // Current user renders cleanly as "You" directly
        views.nameView.setText(isSelf ? "You" : entry.displayName);
        views.nameView.setTextColor(black);

        if (rank <= 3) {
            // Top 3: NO left text/box badge, ONLY full-size admin-configured DP/animated sticker/emoji
            views.rankBadge.setText("");
            views.rankBadge.setVisibility(View.INVISIBLE);
            views.rankBadge.setBackground(null);

            views.dpImageView.setVisibility(View.GONE);
            views.medalBadgeBox.setVisibility(View.VISIBLE);
            views.medalBadgeBox.setBackground(null);
            String fallbackMedal = rank == 1 ? "\uD83E\uDD47" : (rank == 2 ? "\uD83E\uDD48" : "\uD83E\uDD49");
            EveAdminAvatarChrome.bindLeaderboardSlotIcon(
                    views.medalAnimView,
                    views.medalEmojiView,
                    "lb_row_r" + rank + "_" + entry.examId,
                    p.topSlotIcon,
                    fallbackMedal,
                    44,
                    32,
                    rp
            );
            EveAdminAvatarChrome.pauseAnimatedVisual(views.medalAnimView, p.lowPerfOrBatterySaver);
        } else {
            // Ranks 4+: plain number (no "#", no pill box) + student's profile DP
            views.rankBadge.setVisibility(View.VISIBLE);
            views.rankBadge.setText(formatRankBadge(rank));
            views.rankBadge.setTextColor(gray);
            views.rankBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            views.rankBadge.setBackground(null);

            views.medalBadgeBox.setVisibility(View.GONE);
            EveAdminAvatarChrome.detachAnimatedVisual(views.medalAnimView);
            views.dpImageView.setVisibility(View.VISIBLE);
            long avatarSeed = !TextUtils.isEmpty(entry.publicId) ? Math.abs((long) entry.publicId.hashCode()) : rank;
            String labelName = isSelf ? "You" : entry.displayName;
            boolean boundRealDp = false;

            if (isSelf) {
                try {
                    TLRPC.User selfUser = UserConfig.getInstance(views.currentAccount).getCurrentUser();
                    if (selfUser != null) {
                        ImageLocation selfLoc = ImageLocation.getForUserOrChat(selfUser, ImageLocation.TYPE_SMALL);
                        if (selfLoc != null) {
                            views.dpFallbackDrawable.setInfo(views.currentAccount, selfUser);
                            views.dpImageView.setImage(selfLoc, "50_50", views.dpFallbackDrawable, selfUser);
                            boundRealDp = true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            } else {
                long tgId = parsePositiveTelegramUserId(entry.userId);
                if (tgId > 0L) {
                    try {
                        TLRPC.User tgUser = MessagesController.getInstance(views.currentAccount).getUser(Long.valueOf(tgId));
                        if (tgUser != null) {
                            ImageLocation tgLoc = ImageLocation.getForUserOrChat(tgUser, ImageLocation.TYPE_SMALL);
                            if (tgLoc != null) {
                                views.dpFallbackDrawable.setInfo(views.currentAccount, tgUser);
                                views.dpImageView.setImage(tgLoc, "50_50", views.dpFallbackDrawable, tgUser);
                                boundRealDp = true;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (!boundRealDp) {
                String resolvedPhoto = !TextUtils.isEmpty(entry.photoUrl)
                        ? EveBackendClient.resolveMediaUrl(entry.photoUrl)
                        : "";
                if (!TextUtils.isEmpty(resolvedPhoto)
                        && (resolvedPhoto.startsWith("https://") || resolvedPhoto.startsWith("http://"))) {
                    EveAdminAvatarChrome.bindAvatar(
                            views.dpImageView,
                            views.dpFallbackDrawable,
                            entry.publicId,
                            labelName,
                            resolvedPhoto,
                            44);
                } else {
                    views.dpFallbackDrawable.setInfo(avatarSeed, labelName, null);
                    views.dpImageView.setImageDrawable(views.dpFallbackDrawable);
                }
            }
        }

        if (p.showRankDelta && entry.rankDelta != null && entry.rankDelta != 0) {
            boolean gained = entry.rankDelta > 0;
            int dColor = gained ? green : red;
            views.deltaBadge.setVisibility(View.VISIBLE);
            views.deltaBadge.setText((gained ? "\u25B2 +" : "\u25BC ") + Math.abs(entry.rankDelta));
            views.deltaBadge.setTextColor(dColor);
            views.deltaBadge.setBackground(null);
        } else {
            views.deltaBadge.setVisibility(View.GONE);
        }

        // Concise metrics only — no repeated exam/preview title prefix
        StringBuilder sub = new StringBuilder();
        if (entry.accuracy > 0) {
            sub.append(entry.accuracy).append("% accuracy");
        }
        if (entry.timeTakenSeconds > 0) {
            if (sub.length() > 0) sub.append(" \u2022 ");
            sub.append(entry.timeTakenSeconds / 60).append("m ").append(entry.timeTakenSeconds % 60).append("s");
        }
        views.subView.setText(sub.toString());
        views.subView.setTextColor(gray);
        views.subView.setVisibility(sub.length() == 0 ? View.GONE : View.VISIBLE);

        // Clean right-side score (no boxed rainbow pill)
        views.scorePill.setText(entry.total > 0 ? (formatScore(entry.score) + " / " + entry.total) : (formatScore(entry.score) + " pts"));
        views.scorePill.setTextColor(isSelf ? accent : black);
        views.scorePill.setBackground(null);
        views.scorePill.setPadding(0, 0, 0, 0);

        views.dividerView.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
        views.dividerView.setVisibility(divider ? View.VISIBLE : View.GONE);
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
                && TextUtils.equals(pa.entry.photoUrl, pb.entry.photoUrl)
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
            return createRankRowView(context, rp, false, currentAccount);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            bindRankRowView(view, item, divider);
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
            return createRankRowView(context, rp, true, currentAccount);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            bindRankRowView(view, item, divider);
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
