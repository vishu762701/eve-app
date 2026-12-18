package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.PagerSnapHelper;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.eve.admin.EveAdminModels;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Dynamic student banner carousel used on Home and Inside-Exams placements.
 */
public class EveHomeBannerCarouselView extends FrameLayout implements Theme.Colorable {

    private static final int BANNER_BASE_HEIGHT_DP = 120;
    private static final int BANNER_TOP_PADDING_DP = 6;
    private static final int BANNER_BOTTOM_PADDING_DP = 6;
    private static final int DOTS_ROW_HEIGHT_DP = 12;
    private static final int AUTO_ADVANCE_INTERVAL_MS = 6000;

    private final Theme.ResourcesProvider resourcesProvider;
    private final RecyclerView pager;
    private final LinearLayoutManager layoutManager;
    private final PagerSnapHelper snapHelper;
    private final BannerAdapter adapter;
    private final DotsIndicatorView dotsView;

    private final List<EveAdminModels.BannerItem> banners = new ArrayList<>();
    private final HashSet<EveBannerCardRenderer.CardHandle> boundHandles = new HashSet<>();
    private final Rect tmpRect = new Rect();

    @Nullable
    private BaseFragment hostFragment;
    private int currentPage = 0;
    private int currentCardHeightPx = dp(BANNER_BASE_HEIGHT_DP);
    private boolean paused = false;
    private boolean attached = false;

    private final Runnable autoAdvanceRunnable = new Runnable() {
        @Override
        public void run() {
            if (!attached || paused || banners.size() <= 1) {
                return;
            }
            int next = (currentPage + 1) % banners.size();
            currentPage = next;
            pager.smoothScrollToPosition(next);
            dotsView.setCurrentPage(next);
            refreshActiveVisibility();
            AndroidUtilities.runOnUIThread(this, AUTO_ADVANCE_INTERVAL_MS);
        }
    };

    private final Runnable visibilityCheckRunnable = this::refreshActiveVisibility;

    public static int computeBannerHeightPx() {
        return dp(BANNER_BASE_HEIGHT_DP);
    }

    public static int computeTotalHeightPx(int bannerCount) {
        if (bannerCount <= 0) return 0;
        int extraDots = bannerCount > 1 ? dp(DOTS_ROW_HEIGHT_DP) : 0;
        return computeBannerHeightPx() + dp(BANNER_TOP_PADDING_DP + BANNER_BOTTOM_PADDING_DP) + extraDots;
    }

    public static int computeBannerHeightPx(int containerWidthPx, @Nullable List<EveAdminModels.BannerItem> items) {
        if (items == null || items.isEmpty()) {
            return computeBannerHeightPx();
        }
        int widthPx = containerWidthPx > 0
                ? Math.max(dp(200), containerWidthPx - dp(24))
                : Math.max(dp(240), AndroidUtilities.displaySize.x - dp(24));
        int maxH = 0;
        for (EveAdminModels.BannerItem b : items) {
            if (b != null) {
                maxH = Math.max(maxH, b.computeHeightPx(widthPx, AndroidUtilities.density));
            }
        }
        return maxH > 0 ? maxH : computeBannerHeightPx();
    }

    public static int computeTotalHeightPx(int containerWidthPx, @Nullable List<EveAdminModels.BannerItem> items) {
        if (items == null || items.isEmpty()) return 0;
        int extraDots = items.size() > 1 ? dp(DOTS_ROW_HEIGHT_DP) : 0;
        return computeBannerHeightPx(containerWidthPx, items)
                + dp(BANNER_TOP_PADDING_DP + BANNER_BOTTOM_PADDING_DP)
                + extraDots;
    }

    public EveHomeBannerCarouselView(Context context, @Nullable Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.resourcesProvider = resourcesProvider;
        setClipChildren(true);
        setClipToPadding(true);

        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false);
        pager = new RecyclerView(context);
        pager.setLayoutManager(layoutManager);
        pager.setClipToPadding(false);
        pager.setOverScrollMode(OVER_SCROLL_NEVER);
        snapHelper = new PagerSnapHelper();
        snapHelper.attachToRecyclerView(pager);

        adapter = new BannerAdapter();
        pager.setAdapter(adapter);
        pager.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    View snapped = snapHelper.findSnapView(layoutManager);
                    if (snapped != null) {
                        int pos = layoutManager.getPosition(snapped);
                        if (pos >= 0 && pos < banners.size()) {
                            currentPage = pos;
                            dotsView.setCurrentPage(pos);
                            refreshActiveVisibility();
                        }
                    }
                    scheduleAutoAdvance();
                } else if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    cancelAutoAdvance();
                }
            }
        });

        dotsView = new DotsIndicatorView(context, resourcesProvider);
        addView(pager, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, BANNER_BASE_HEIGHT_DP, Gravity.TOP, 0, BANNER_TOP_PADDING_DP, 0, 0));
        addView(dotsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, DOTS_ROW_HEIGHT_DP, Gravity.BOTTOM, 0, 0, 0, BANNER_BOTTOM_PADDING_DP));
        updateColors();
    }

    public void setHostFragment(@Nullable BaseFragment fragment) {
        this.hostFragment = fragment;
    }

    public void setBanners(@Nullable List<EveAdminModels.BannerItem> incoming) {
        EveExamRepository repo = EveExamRepository.getInstance();
        long nowMs = repo.getAuthoritativeNowMs();
        boolean disabled = repo.areBannersDisabled();

        List<EveAdminModels.BannerItem> next = new ArrayList<>();
        if (!disabled && incoming != null) {
            for (EveAdminModels.BannerItem b : incoming) {
                if (b != null
                        && b.isEligibleNow(nowMs)
                        && EveBannerSessionTracker.isBannerEligibleForDevice(b, nowMs)) {
                    next.add(b);
                }
            }
        }

        if (sameBannerSnapshot(banners, next)) {
            refreshActiveVisibility();
            return;
        }

        banners.clear();
        banners.addAll(next);

        if (banners.isEmpty()) {
            cancelAutoAdvance();
            pauseAllHandles();
            setVisibility(GONE);
            adapter.notifyDataSetChanged();
            requestLayout();
            return;
        }

        setVisibility(VISIBLE);
        if (currentPage >= banners.size()) {
            currentPage = 0;
        }

        currentCardHeightPx = computeBannerHeightPx(getWidth(), banners);
        FrameLayout.LayoutParams pagerLp = (FrameLayout.LayoutParams) pager.getLayoutParams();
        if (pagerLp != null && pagerLp.height != currentCardHeightPx) {
            pagerLp.height = currentCardHeightPx;
            pager.setLayoutParams(pagerLp);
        }

        dotsView.setPageCount(banners.size());
        dotsView.setCurrentPage(currentPage);
        dotsView.setVisibility(banners.size() > 1 ? VISIBLE : GONE);

        adapter.notifyDataSetChanged();
        if (currentPage > 0 && currentPage < banners.size()) {
            pager.scrollToPosition(currentPage);
        }
        requestLayout();
        scheduleAutoAdvance();
        post(visibilityCheckRunnable);
    }

    public void onPauseCarousel() {
        paused = true;
        cancelAutoAdvance();
        pauseAllHandles();
    }

    public void onResumeCarousel() {
        paused = false;
        if (!banners.isEmpty()) {
            scheduleAutoAdvance();
            refreshActiveVisibility();
        }
    }

    public void releaseCarousel() {
        cancelAutoAdvance();
        AndroidUtilities.cancelRunOnUIThread(visibilityCheckRunnable);
        for (EveBannerCardRenderer.CardHandle handle : new ArrayList<>(boundHandles)) {
            handle.release();
        }
        boundHandles.clear();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        scheduleAutoAdvance();
        post(visibilityCheckRunnable);
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        cancelAutoAdvance();
        AndroidUtilities.cancelRunOnUIThread(visibilityCheckRunnable);
        pauseAllHandles();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && w != oldw && !banners.isEmpty()) {
            int nextHeight = computeBannerHeightPx(w, banners);
            if (nextHeight != currentCardHeightPx) {
                currentCardHeightPx = nextHeight;
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pager.getLayoutParams();
                if (lp != null) {
                    lp.height = currentCardHeightPx;
                    pager.setLayoutParams(lp);
                }
                adapter.notifyDataSetChanged();
            }
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (banners.isEmpty() || getVisibility() == GONE) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), 0);
            return;
        }
        int widthPx = MeasureSpec.getSize(widthMeasureSpec);
        currentCardHeightPx = computeBannerHeightPx(widthPx, banners);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pager.getLayoutParams();
        if (lp != null && lp.height != currentCardHeightPx) {
            lp.height = currentCardHeightPx;
        }
        int extraDots = banners.size() > 1 ? dp(DOTS_ROW_HEIGHT_DP) : 0;
        int totalPx = currentCardHeightPx + dp(BANNER_TOP_PADDING_DP + BANNER_BOTTOM_PADDING_DP) + extraDots;
        super.onMeasure(
                MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(totalPx, MeasureSpec.EXACTLY)
        );
    }

    @Override
    public void updateColors() {
        dotsView.updateColors();
    }

    @Override
    public void addColorKeys(HashSet<Integer> colors) {
        colors.add(Theme.key_windowBackgroundWhiteBlueText);
        colors.add(Theme.key_divider);
    }

    private void scheduleAutoAdvance() {
        cancelAutoAdvance();
        if (attached && !paused && banners.size() > 1) {
            AndroidUtilities.runOnUIThread(autoAdvanceRunnable, AUTO_ADVANCE_INTERVAL_MS);
        }
    }

    private void cancelAutoAdvance() {
        AndroidUtilities.cancelRunOnUIThread(autoAdvanceRunnable);
    }

    private void pauseAllHandles() {
        for (EveBannerCardRenderer.CardHandle handle : boundHandles) {
            handle.setVisibleRatio(0f);
            handle.pause();
        }
    }

    private void refreshActiveVisibility() {
        if (!attached || paused || getVisibility() != VISIBLE || banners.isEmpty()) {
            pauseAllHandles();
            return;
        }
        float ratio = computeSelfVisibleRatio();
        for (int i = 0; i < pager.getChildCount(); i++) {
            View child = pager.getChildAt(i);
            RecyclerView.ViewHolder vh = pager.getChildViewHolder(child);
            if (vh instanceof BannerCardHolder) {
                BannerCardHolder holder = (BannerCardHolder) vh;
                boolean isActivePage = holder.getAdapterPosition() == currentPage;
                holder.handle.setVisibleRatio(isActivePage ? ratio : 0f);
                if (isActivePage && ratio >= EveBannerSessionTracker.MIN_VISIBLE_RATIO) {
                    holder.handle.resume();
                } else {
                    holder.handle.pause();
                }
            }
        }
    }

    private float computeSelfVisibleRatio() {
        if (!isShown() || getHeight() <= 0 || getWidth() <= 0) {
            return 0f;
        }
        if (!getGlobalVisibleRect(tmpRect)) {
            return 0f;
        }
        long visibleArea = (long) Math.max(0, tmpRect.width()) * (long) Math.max(0, tmpRect.height());
        long totalArea = (long) getWidth() * (long) getHeight();
        if (totalArea <= 0L) return 0f;
        return Math.min(1.0f, Math.max(0f, (float) visibleArea / (float) totalArea));
    }

    private static boolean sameBannerSnapshot(
            List<EveAdminModels.BannerItem> a,
            List<EveAdminModels.BannerItem> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            EveAdminModels.BannerItem ba = a.get(i);
            EveAdminModels.BannerItem bb = b.get(i);
            if (!TextUtils.equals(ba.id, bb.id)
                    || !TextUtils.equals(ba.imageUrl, bb.imageUrl)
                    || !TextUtils.equals(ba.posterUrl, bb.posterUrl)
                    || !TextUtils.equals(ba.contentKind, bb.contentKind)
                    || !TextUtils.equals(ba.sizePreset, bb.sizePreset)
                    || ba.customHeightDp != bb.customHeightDp
                    || ba.updatedAt != bb.updatedAt
                    || ba.capVersion != bb.capVersion
                    || !TextUtils.equals(ba.status, bb.status)) {
                return false;
            }
        }
        return true;
    }

    private final class BannerAdapter extends RecyclerView.Adapter<BannerCardHolder> {
        @NonNull
        @Override
        public BannerCardHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context ctx = parent.getContext();
            FrameLayout slot = new FrameLayout(ctx);
            slot.setPadding(dp(12), 0, dp(12), 0);
            slot.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));

            EveBannerCardRenderer.CardHandle handle = EveBannerCardRenderer.createCard(ctx, resourcesProvider, false);
            boundHandles.add(handle);
            slot.addView(handle.card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, currentCardHeightPx, Gravity.CENTER));
            return new BannerCardHolder(slot, handle);
        }

        @Override
        public void onBindViewHolder(@NonNull BannerCardHolder holder, int position) {
            if (position < 0 || position >= banners.size()) return;
            EveAdminModels.BannerItem item = banners.get(position);
            int widthPx = Math.max(dp(200), (getWidth() > 0 ? getWidth() : AndroidUtilities.displaySize.x) - dp(24));
            int targetH = item.computeHeightPx(widthPx, AndroidUtilities.density);
            FrameLayout.LayoutParams cardLp = (FrameLayout.LayoutParams) holder.handle.card.getLayoutParams();
            if (cardLp != null && cardLp.height != targetH) {
                cardLp.height = targetH;
                holder.handle.card.setLayoutParams(cardLp);
            }
            holder.handle.setTrackingEnabled(true);
            holder.handle.bind(item, hostFragment, null, null, null, null);
            boolean active = attached && !paused && position == currentPage;
            holder.handle.setVisibleRatio(active ? computeSelfVisibleRatio() : 0f);
            if (active) {
                holder.handle.resume();
            } else {
                holder.handle.pause();
            }
        }

        @Override
        public void onViewRecycled(@NonNull BannerCardHolder holder) {
            holder.handle.setVisibleRatio(0f);
            holder.handle.pause();
        }

        @Override
        public int getItemCount() {
            return banners.size();
        }
    }

    private static final class BannerCardHolder extends RecyclerView.ViewHolder {
        final EveBannerCardRenderer.CardHandle handle;

        BannerCardHolder(@NonNull FrameLayout itemView, @NonNull EveBannerCardRenderer.CardHandle handle) {
            super(itemView);
            this.handle = handle;
        }
    }

    private static final class DotsIndicatorView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Nullable
        private final Theme.ResourcesProvider rp;
        private int count = 0;
        private int current = 0;
        private int activeColor;
        private int inactiveColor;

        DotsIndicatorView(Context context, @Nullable Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            updateColors();
        }

        void updateColors() {
            activeColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
            inactiveColor = Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.35f);
            invalidate();
        }

        void setPageCount(int count) {
            this.count = Math.max(0, count);
            invalidate();
        }

        void setCurrentPage(int current) {
            this.current = Math.max(0, current);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (count <= 1) return;
            float r = dp(3);
            float spacing = dp(8);
            float totalW = (count - 1) * spacing + count * r * 2;
            float startX = (getWidth() - totalW) / 2f + r;
            float cy = getHeight() / 2f;
            for (int i = 0; i < count; i++) {
                paint.setColor(i == current ? activeColor : inactiveColor);
                canvas.drawCircle(startX + i * (spacing + r * 2), cy, i == current ? r * 1.15f : r * 0.85f, paint);
            }
        }
    }
}
