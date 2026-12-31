package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Cells.DialogRadioCell;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.NotificationsCheckCell;
import org.telegram.ui.Cells.RadioButtonCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CircularProgressDrawable;
import org.telegram.ui.Components.CrossfadeDrawable;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.ViewPagerFixed;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.blur3.utils.Blur3Utils;
import org.telegram.ui.SettingsActivity;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.glass.GlassEngine;
import org.telegram.utils.glass.fade.GlassFadeBlurredDrawable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Shared Telegram Settings-style glass header + UniversalRecyclerView chrome
 * supporting two explicit layout modes:
 * <ul>
 *     <li>{@code useSectionCards = true}: Card / Hub / Settings mode ({@code windowBackgroundGray} + rounded cards)</li>
 *     <li>{@code useSectionCards = false}: Edge-to-Edge Directory / List mode ({@code windowBackgroundWhite} + hairline dividers)</li>
 * </ul>
 */
public final class EveAdminUiChrome {

    private EveAdminUiChrome() {
    }

    public static final class Chrome {
        public final SizeNotifierFrameLayout rootView;
        public final UniversalRecyclerView listView;
        public final View actionBarFadeView;
        public final View navigationBarFadeView;
        @Nullable private final BaseFragmentSimpleGlass simpleGlass;
        @Nullable private final GlassEngine glassEngine;
        private final Theme.ResourcesProvider resourcesProvider;
        private final int baseListTopPadPx;
        private int bgColorKey;
        private StickerEmptyView emptyView;
        private int topInset;
        private int extraTopInsetPx;
        private int extraBottomPadPx;
        private int barCompensationPx;
        private int measuredActionBarHeightPx;
        private int navigationBarHeight;
        private boolean clipListBelowHeader;
        private boolean manageFadeExternally;
        private boolean hideNavigationBarFade;
        private boolean hasAppliedInsets;
        @Nullable private PagerTabs attachedPagerTabs;
        @Nullable private SimpleActionBar attachedSimpleActionBar;
        @Nullable private Runnable onInsetsChangedListener;

        private int effectiveTopInset() {
            return hasAppliedInsets ? Math.max(0, topInset) : Math.max(topInset, AndroidUtilities.statusBarHeight);
        }

        private Chrome(
                SizeNotifierFrameLayout rootView,
                UniversalRecyclerView listView,
                View actionBarFadeView,
                View navigationBarFadeView,
                @Nullable BaseFragmentSimpleGlass simpleGlass,
                @Nullable GlassEngine glassEngine,
                Theme.ResourcesProvider resourcesProvider,
                int baseListTopPadPx,
                int bgColorKey) {
            this.rootView = rootView;
            this.listView = listView;
            this.actionBarFadeView = actionBarFadeView;
            this.navigationBarFadeView = navigationBarFadeView;
            this.simpleGlass = simpleGlass;
            this.glassEngine = glassEngine;
            this.resourcesProvider = resourcesProvider;
            this.baseListTopPadPx = Math.max(0, baseListTopPadPx);
            this.bgColorKey = bgColorKey;
            updateNavigationBarFadeVisibility();
        }

        public void setManageFadeExternally(boolean manageFadeExternally) {
            this.manageFadeExternally = manageFadeExternally;
        }

        public void setClipListBelowHeader(boolean clipListBelowHeader) {
            if (this.clipListBelowHeader == clipListBelowHeader) {
                return;
            }
            this.clipListBelowHeader = clipListBelowHeader;
            listView.setClipToPadding(clipListBelowHeader);
            syncHeaderBackdropAppearance();
            applyListTopInsets();
        }

        public void syncHeaderBackdropAppearance() {
            if (simpleGlass != null && !(actionBarFadeView.getBackground() instanceof GlassFadeBlurredDrawable)) {
                actionBarFadeView.setBackground(simpleGlass.createActionBarFadeDrawable(actionBarFadeView));
            }
            actionBarFadeView.invalidate();
        }

        public void setExtraTopInsetPx(int extraTopInsetPx) {
            this.extraTopInsetPx = Math.max(0, extraTopInsetPx);
            applyListTopInsets();
        }

        public void setExtraBottomPadPx(int extraBottomPadPx) {
            int next = Math.max(0, extraBottomPadPx);
            if (this.extraBottomPadPx != next) {
                this.extraBottomPadPx = next;
                applyListTopInsets();
            }
        }

        public void setHideNavigationBarFade(boolean hide) {
            this.hideNavigationBarFade = hide;
            updateNavigationBarFadeVisibility();
        }

        private void updateNavigationBarFadeVisibility() {
            updateNavigationBarFadeVisibility(navigationBarHeight);
        }

        private void updateNavigationBarFadeVisibility(int navHeightPx) {
            if (navigationBarFadeView != null) {
                final boolean visible = !hideNavigationBarFade && navHeightPx >= dp(40);
                navigationBarFadeView.setVisibility(visible ? View.VISIBLE : View.GONE);
            }
        }

        public void setOnInsetsChangedListener(@Nullable Runnable listener) {
            this.onInsetsChangedListener = listener;
        }

        public int getNavigationBarHeight() {
            return navigationBarHeight;
        }

        public void syncMeasuredActionBarHeight(int measuredBarHeightPx) {
            if (measuredBarHeightPx <= 0) {
                return;
            }
            int effectiveTop = effectiveTopInset();
            int baselineBarHeight = effectiveTop + ActionBar.getCurrentActionBarHeight() + dp(6);
            int nextComp = Math.max(0, measuredBarHeightPx - baselineBarHeight);
            if (this.barCompensationPx != nextComp || this.measuredActionBarHeightPx != measuredBarHeightPx) {
                this.barCompensationPx = nextComp;
                this.measuredActionBarHeightPx = measuredBarHeightPx;
                applyListTopInsets();
            }
        }

        private void applyListTopInsets() {
            int effectiveTop = effectiveTopInset();
            int barHeightPx = measuredActionBarHeightPx > 0
                    ? Math.max(ActionBar.getCurrentActionBarHeight(), measuredActionBarHeightPx - effectiveTop)
                    : ActionBar.getCurrentActionBarHeight();
            if (clipListBelowHeader) {
                int headerInsetPx = baseListTopPadPx + barHeightPx + extraTopInsetPx;
                BaseFragmentSimpleGlass.setListViewParams(
                        listView, effectiveTop, navigationBarHeight, headerInsetPx, extraBottomPadPx);
                setViewHeightSafe(actionBarFadeView, effectiveTop + barHeightPx + extraTopInsetPx);
            } else {
                BaseFragmentSimpleGlass.setListViewParams(
                        listView, effectiveTop, navigationBarHeight, baseListTopPadPx + barCompensationPx, extraBottomPadPx);
            }
            if (emptyView != null) {
                emptyView.setPadding(0, effectiveTop + barHeightPx + extraTopInsetPx, 0, navigationBarHeight + extraBottomPadPx);
            }
            setViewHeightSafe(navigationBarFadeView, Math.max(0, navigationBarHeight));
            updateNavigationBarFadeVisibility();
        }

        private StickerEmptyView ensureEmptyView(int stickerType) {
            if (emptyView == null) {
                emptyView = new StickerEmptyView(rootView.getContext(), null, stickerType, resourcesProvider);
                emptyView.setVisibility(View.GONE);
                emptyView.setPadding(0, topInset + ActionBar.getCurrentActionBarHeight() + extraTopInsetPx, 0, navigationBarHeight);
                int insertIdx = rootView.indexOfChild(listView) + 1;
                if (insertIdx < 0 || insertIdx > rootView.getChildCount()) {
                    insertIdx = rootView.getChildCount();
                }
                rootView.addView(emptyView, insertIdx, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));
            }
            return emptyView;
        }

        public void showErrorState(@NonNull String titleText, @Nullable String errorMessage, @Nullable Runnable onRetry) {
            String message = !TextUtils.isEmpty(errorMessage)
                    ? errorMessage
                    : "Unable to load data. Check your connection and try again.";
            showEmptyState(
                    titleText,
                    message,
                    StickerEmptyView.STICKER_TYPE_NO_CONTACTS,
                    onRetry != null ? "Retry" : null,
                    onRetry);
        }

        public void showEmptyState(
                @NonNull String titleText,
                @NonNull String subtitleText,
                int stickerType,
                @Nullable String buttonText,
                @Nullable Runnable onAction) {
            StickerEmptyView view = ensureEmptyView(stickerType);
            view.title.setText(titleText);
            view.subtitle.setText(subtitleText);
            if (!TextUtils.isEmpty(buttonText) && onAction != null) {
                view.button.setText(buttonText, false);
                view.button.setVisibility(View.VISIBLE);
                view.button.setOnClickListener(v -> onAction.run());
            } else {
                view.button.setVisibility(View.GONE);
                view.button.setOnClickListener(null);
            }
            boolean animated = view.isAttachedToWindow() && view.isLaidOut();
            view.showProgress(false, animated);
            if (view.getVisibility() != View.VISIBLE) {
                view.setVisibility(View.VISIBLE, animated);
            }
            listView.animate().setListener(null).cancel();
            if (animated && listView.getVisibility() == View.VISIBLE) {
                listView.animate()
                        .alpha(0f)
                        .setDuration(150L)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .setListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator animation) {
                                if (emptyView != null && emptyView.getVisibility() == View.VISIBLE) {
                                    listView.setVisibility(View.GONE);
                                }
                                listView.setAlpha(1f);
                            }
                        })
                        .start();
            } else if (listView.getVisibility() != View.GONE) {
                listView.setAlpha(1f);
                listView.setVisibility(View.GONE);
            }
        }

        public void hideEmptyState() {
            boolean animated = emptyView != null && emptyView.isAttachedToWindow() && emptyView.isLaidOut();
            if (emptyView != null && emptyView.getVisibility() != View.GONE) {
                emptyView.setVisibility(View.GONE, animated);
            }
            listView.animate().setListener(null).cancel();
            if (listView.getVisibility() != View.VISIBLE) {
                listView.setVisibility(View.VISIBLE);
                if (animated) {
                    listView.setAlpha(0f);
                    listView.animate()
                            .alpha(1f)
                            .setDuration(180L)
                            .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                            .start();
                } else {
                    listView.setAlpha(1f);
                }
            } else {
                listView.setAlpha(1f);
            }
        }

        public boolean isEmptyStateVisible() {
            return emptyView != null && emptyView.getVisibility() == View.VISIBLE;
        }

        public void syncInsets(int top, int bottom) {
            this.hasAppliedInsets = true;
            this.topInset = Math.max(0, top);
            this.navigationBarHeight = Math.max(0, bottom);
            applyListTopInsets();
            if (attachedPagerTabs != null) {
                attachedPagerTabs.applyInsets(
                        resolveTabbedActionBarBottomPx(attachedSimpleActionBar, this.topInset),
                        this.navigationBarHeight);
            }
            if (onInsetsChangedListener != null) {
                onInsetsChangedListener.run();
            }
        }

        public int getEffectiveListTopPadPx() {
            return baseListTopPadPx + barCompensationPx;
        }
    }

    private static void updateFadeDrawableColors(@Nullable View fadeView) {
        if (fadeView != null && fadeView.getBackground() instanceof GlassFadeBlurredDrawable) {
            ((GlassFadeBlurredDrawable) fadeView.getBackground()).updateColors();
            fadeView.invalidate();
        }
    }

    private static void syncGlassBackground(
            @Nullable BaseFragment fragment,
            @Nullable BaseFragmentSimpleGlass simpleGlass,
            int bgColorKey,
            @Nullable Theme.ResourcesProvider rp,
            @Nullable View actionBarFadeView,
            @Nullable View navigationBarFadeView) {
        if (fragment != null) {
            fragment.setSimpleGlassBackgroundColorKey(bgColorKey);
        }
        if (simpleGlass != null) {
            simpleGlass.setBackgroundColor(ColorUtils.setAlphaComponent(Theme.getColor(bgColorKey, rp), 255));
        }
        updateFadeDrawableColors(actionBarFadeView);
        updateFadeDrawableColors(navigationBarFadeView);
    }

    @NonNull
    public static Drawable resolvePopupScrimBackground(
            @Nullable RecyclerListView fallbackListView,
            @Nullable View anchor,
            @Nullable Theme.ResourcesProvider rp) {
        if (fallbackListView != null && anchor != null && fallbackListView.hasSections()) {
            Drawable clip = fallbackListView.getClipBackground(anchor, true);
            if (clip != null) {
                return clip;
            }
        }
        return Theme.createRoundRectDrawable(
                dp(16), Theme.getColor(Theme.key_windowBackgroundWhite, rp));
    }

    @NonNull
    public static ItemOptions applyRoundedPopupScrim(
            @NonNull ItemOptions options,
            @Nullable RecyclerListView fallbackListView,
            @Nullable View anchor,
            @Nullable Theme.ResourcesProvider rp) {
        options.setScrimViewBackground(resolvePopupScrimBackground(fallbackListView, anchor, rp));
        options.setRoundRadius(dp(16));
        if (fallbackListView != null && fallbackListView.hasSections()) {
            options.setViewAdditionalOffsets(-dp(12), 0, -dp(12), 0);
        }
        return options;
    }

    public static UniversalRecyclerView createCleanListView(
            @NonNull Context context,
            int currentAccount,
            int classGuid,
            @NonNull Utilities.Callback2<ArrayList<UItem>, UniversalAdapter> fillItems,
            @Nullable Utilities.Callback5<UItem, View, Integer, Float, Float> onClick,
            @Nullable Utilities.Callback5Return<UItem, View, Integer, Float, Float, Boolean> onLongClick,
            @Nullable Theme.ResourcesProvider resourcesProvider) {
        return new UniversalRecyclerView(
                context,
                currentAccount,
                classGuid,
                fillItems,
                onClick,
                onLongClick,
                resourcesProvider) {
            @Override
            protected boolean canHighlightChildAt(View child, float x, float y) {
                if (child instanceof org.telegram.ui.Cells.TextCheckCell
                        || child instanceof org.telegram.ui.Cells.NotificationsCheckCell) {
                    return false;
                }
                return super.canHighlightChildAt(child, x, y);
            }
        };
    }

    public static Chrome setup(
            @NonNull BaseFragment fragment,
            @NonNull Context context,
            @Nullable SimpleActionBar simpleActionBar,
            @Nullable BaseFragmentSimpleGlass simpleGlass,
            @Nullable GlassEngine glassEngine,
            @Nullable Theme.ResourcesProvider resourcesProvider,
            @NonNull CharSequence title,
            @Nullable CharSequence subtitle,
            boolean useSectionCards,
            @NonNull Utilities.Callback2<ArrayList<UItem>, UniversalAdapter> fillItems,
            @Nullable Utilities.Callback5<UItem, View, Integer, Float, Float> onClick,
            @Nullable ActionBar.ActionBarMenuOnItemClick menuClick,
            @Nullable Runnable onUpdateColors) {
        return setup(
                fragment, context, simpleActionBar, simpleGlass, glassEngine, resourcesProvider,
                title, subtitle, useSectionCards, false,
                fillItems, onClick, menuClick, onUpdateColors);
    }

    public static Chrome setup(
            @NonNull BaseFragment fragment,
            @NonNull Context context,
            @Nullable SimpleActionBar simpleActionBar,
            @Nullable BaseFragmentSimpleGlass simpleGlass,
            @Nullable GlassEngine glassEngine,
            @Nullable Theme.ResourcesProvider resourcesProvider,
            @NonNull CharSequence title,
            @Nullable CharSequence subtitle,
            boolean useSectionCards,
            boolean useCardInsetDividers,
            @NonNull Utilities.Callback2<ArrayList<UItem>, UniversalAdapter> fillItems,
            @Nullable Utilities.Callback5<UItem, View, Integer, Float, Float> onClick,
            @Nullable ActionBar.ActionBarMenuOnItemClick menuClick,
            @Nullable Runnable onUpdateColors) {
        return setup(
                fragment, context, simpleActionBar, simpleGlass, glassEngine, resourcesProvider,
                title, subtitle, useSectionCards, useCardInsetDividers,
                fillItems, onClick, null, menuClick, onUpdateColors);
    }

    public static Chrome setup(
            @NonNull BaseFragment fragment,
            @NonNull Context context,
            @Nullable SimpleActionBar simpleActionBar,
            @Nullable BaseFragmentSimpleGlass simpleGlass,
            @Nullable GlassEngine glassEngine,
            @Nullable Theme.ResourcesProvider resourcesProvider,
            @NonNull CharSequence title,
            @Nullable CharSequence subtitle,
            boolean useSectionCards,
            boolean useCardInsetDividers,
            @NonNull Utilities.Callback2<ArrayList<UItem>, UniversalAdapter> fillItems,
            @Nullable Utilities.Callback5<UItem, View, Integer, Float, Float> onClick,
            @Nullable Utilities.Callback5Return<UItem, View, Integer, Float, Float, Boolean> onLongClick,
            @Nullable ActionBar.ActionBarMenuOnItemClick menuClick,
            @Nullable Runnable onUpdateColors) {

        final int bgColorKey = useSectionCards ? Theme.key_windowBackgroundGray : Theme.key_windowBackgroundWhite;
        final int horizontalPadTop = useSectionCards ? dp(12) : 0;
        fragment.setHasOwnBackground(true);
        fragment.setEveChromeManagesListParams(true);
        fragment.setSimpleGlassBackgroundColorKey(bgColorKey);

        final Chrome[] holder = new Chrome[1];
        final Context listContext = fragment.getContext() != null ? fragment.getContext() : context;
        final UniversalRecyclerView listView = createCleanListView(
                listContext,
                fragment.getCurrentAccount(),
                fragment.getClassGuid(),
                fillItems,
                onClick,
                onLongClick,
                resourcesProvider);
        final boolean isAdminFragment = fragment.getClass().getName().startsWith("org.telegram.ui.eve.admin.");
        final boolean isMockTestsList = fragment instanceof EveAdminGeneratedTestsFragment;
        if (useSectionCards) {
            listView.setCaptureSectionsDecoratorAllowed(true);
            if (listView.adapter != null) {
                listView.adapter.setApplyBackground(false);
                listView.adapter.setHideAllDividers(isAdminFragment && !isMockTestsList);
            }
            listView.setSections();
            listView.setSectionsDrawBackground(true);
            if (!isAdminFragment && useCardInsetDividers) {
                listView.addItemDecoration(new CardInsetDividerDecoration(resourcesProvider));
            }
        } else {
            listView.setCaptureSectionsDecoratorAllowed(false);
            if (listView.adapter != null) {
                listView.adapter.setApplyBackground(true);
                listView.adapter.setHideAllDividers(isAdminFragment && !isMockTestsList);
            }
            if (!isAdminFragment || isMockTestsList) {
                listView.addItemDecoration(new EdgeListDividerDecoration(resourcesProvider));
            }
        }
        listView.setClipToPadding(false);
        configureSmoothItemAnimator(listView);

        final View actionBarFadeView = new View(context);
        actionBarFadeView.setClickable(false);
        if (simpleGlass != null) {
            actionBarFadeView.setBackground(simpleGlass.createActionBarFadeDrawable(actionBarFadeView));
        }

        final View navigationBarFadeView = new View(context);
        navigationBarFadeView.setClickable(false);
        if (simpleGlass != null) {
            navigationBarFadeView.setBackground(simpleGlass.createNavigationBarFadeDrawable(navigationBarFadeView));
        }
        syncGlassBackground(fragment, simpleGlass, bgColorKey, resourcesProvider, actionBarFadeView, navigationBarFadeView);

        final EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout contentView = new EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout(context) {
            @Override
            protected boolean isActionBarChild(@NonNull View child) {
                return child == simpleActionBar || child == actionBarFadeView || child == navigationBarFadeView;
            }

            @Override
            public void updateColors() {
                try {
                    super.updateColors();
                    int resolvedBgKey = holder[0] != null ? holder[0].bgColorKey : bgColorKey;
                    setBackgroundColor(ColorUtils.setAlphaComponent(Theme.getColor(resolvedBgKey, resourcesProvider), 255));
                    syncGlassBackground(fragment, simpleGlass, resolvedBgKey, resourcesProvider, actionBarFadeView, navigationBarFadeView);
                    if (simpleActionBar != null) {
                        simpleActionBar.updateColors();
                    }
                    listView.invalidate();
                    safeInvalidateGlass(fragment, glassEngine);
                    if (onUpdateColors != null) {
                        onUpdateColors.run();
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        };
        contentView.setClickable(true);
        contentView.setClipChildren(false);
        contentView.setClipToPadding(false);
        contentView.setBackgroundColor(ColorUtils.setAlphaComponent(Theme.getColor(bgColorKey, resourcesProvider), 255));
        contentView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                int resolvedBgKey = holder[0] != null ? holder[0].bgColorKey : bgColorKey;
                contentView.setBackgroundColor(ColorUtils.setAlphaComponent(Theme.getColor(resolvedBgKey, resourcesProvider), 255));
                syncGlassBackground(fragment, simpleGlass, resolvedBgKey, resourcesProvider, actionBarFadeView, navigationBarFadeView);
                int insetTop = holder[0] != null ? holder[0].effectiveTopInset() : AndroidUtilities.statusBarHeight;
                int barH = simpleActionBar != null ? simpleActionBar.getMeasuredHeight() : 0;
                int insetBottom = holder[0] != null ? holder[0].navigationBarHeight : 0;
                setViewHeightSafe(navigationBarFadeView, Math.max(0, insetBottom));
                if (holder[0] != null) {
                    holder[0].updateNavigationBarFadeVisibility(insetBottom);
                } else {
                    navigationBarFadeView.setVisibility(insetBottom >= dp(40) ? View.VISIBLE : View.GONE);
                }
                if (holder[0] != null && holder[0].clipListBelowHeader) {
                    holder[0].syncHeaderBackdropAppearance();
                    if (barH > 0) {
                        holder[0].measuredActionBarHeightPx = barH;
                    }
                    holder[0].applyListTopInsets();
                } else {
                    if (holder[0] == null || !holder[0].manageFadeExternally) {
                        updateActionBarFadeHeight(actionBarFadeView, insetTop, barH);
                    }
                    int extraPad = holder[0] != null ? holder[0].barCompensationPx : 0;
                    int extraBottom = holder[0] != null ? holder[0].extraBottomPadPx : 0;
                    BaseFragmentSimpleGlass.setListViewParams(listView, insetTop, insetBottom, horizontalPadTop + extraPad, extraBottom);
                }
                safeInvalidateGlass(fragment, glassEngine);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
            }
        });

        contentView.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));
        BaseFragmentSimpleGlass.setListViewParams(listView, AndroidUtilities.statusBarHeight, 0, horizontalPadTop, 0);
        contentView.addView(actionBarFadeView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.TOP));
        contentView.addView(navigationBarFadeView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.BOTTOM));

        if (simpleActionBar != null) {
            simpleActionBar.setBackButtonImage(R.drawable.ic_ab_back);
            setHeaderTitleAndSubtitle(simpleActionBar, title, subtitle);
            simpleActionBar.setBackground(null);
            if (menuClick != null) {
                simpleActionBar.setActionBarMenuOnItemClick(menuClick);
            }
            AndroidUtilities.removeFromParent(simpleActionBar);
            contentView.addView(simpleActionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP));
            simpleActionBar.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                if (bottom == oldBottom && top == oldTop) {
                    return;
                }
                int measuredH = bottom - top;
                int insetTop = holder[0] != null ? holder[0].effectiveTopInset() : AndroidUtilities.statusBarHeight;
                if (holder[0] != null) {
                    if (!holder[0].clipListBelowHeader && !holder[0].manageFadeExternally) {
                        updateActionBarFadeHeight(actionBarFadeView, insetTop, measuredH);
                    }
                    holder[0].syncMeasuredActionBarHeight(measuredH);
                } else {
                    updateActionBarFadeHeight(actionBarFadeView, insetTop, measuredH);
                }
            });
        }

        final Chrome chrome = new Chrome(contentView, listView, actionBarFadeView, navigationBarFadeView, simpleGlass, glassEngine, resourcesProvider, horizontalPadTop, bgColorKey);
        chrome.attachedSimpleActionBar = simpleActionBar;
        holder[0] = chrome;

        updateActionBarFadeHeight(actionBarFadeView, AndroidUtilities.statusBarHeight, simpleActionBar != null ? simpleActionBar.getMeasuredHeight() : 0);
        ViewCompat.setOnApplyWindowInsetsListener(contentView, (v, insets) -> {
            final Insets systemInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);
            int effectiveTop = Math.max(0, systemInsets.top);
            int effectiveBottom = Math.max(0, systemInsets.bottom);
            int measuredH = simpleActionBar != null ? simpleActionBar.getMeasuredHeight() : 0;
            chrome.syncInsets(effectiveTop, effectiveBottom);
            if (measuredH > 0) {
                chrome.syncMeasuredActionBarHeight(measuredH);
            }
            if (!chrome.clipListBelowHeader && !chrome.manageFadeExternally) {
                updateActionBarFadeHeight(actionBarFadeView, effectiveTop, measuredH);
            }
            return WindowInsetsCompat.CONSUMED;
        });

        return chrome;
    }

    public static boolean canInvalidateGlass(@Nullable BaseFragment fragment) {
        if (fragment == null || fragment.isFragmentFinishing()) {
            return false;
        }
        org.telegram.ui.ActionBar.INavigationLayout layout = fragment.getParentLayout();
        return layout != null && !layout.isTransitionAnimationInProgress() && !layout.isSwipeInProgress();
    }

    public static void safeInvalidateGlass(@Nullable BaseFragment fragment, @Nullable GlassEngine glassEngine) {
        if (glassEngine != null && canInvalidateGlass(fragment)) {
            glassEngine.invalidate();
        }
    }

    public static void destroyEmojiFields(@Nullable View rootView) {
        if (rootView instanceof EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) {
            ((EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout) rootView).destroyEmojiFields();
        }
    }

    public static boolean shouldAnimateListUpdates(@Nullable BaseFragment fragment) {
        if (fragment == null || fragment.isFragmentFinishing()) {
            return false;
        }
        org.telegram.ui.ActionBar.INavigationLayout layout = fragment.getParentLayout();
        if (layout == null || layout.isTransitionAnimationInProgress() || layout.isSwipeInProgress()) {
            return false;
        }
        View view = fragment.getFragmentView();
        return view != null && view.isAttachedToWindow();
    }

    public static int computeTopSpacePx(int actionBarHeightPx, boolean hasSubtitle) {
        return Math.max(0, actionBarHeightPx) + dp(hasSubtitle ? 18 : 12);
    }

    public static void addTopSpace(ArrayList<UItem> items) {
        items.add(UItem.asSpace(computeTopSpacePx(ActionBar.getCurrentActionBarHeight(), true)));
    }

    public static void addTopSpace(ArrayList<UItem> items, @Nullable SimpleActionBar simpleActionBar) {
        boolean hasSub = simpleActionBar != null && !TextUtils.isEmpty(simpleActionBar.getSubtitle());
        items.add(UItem.asSpace(computeTopSpacePx(ActionBar.getCurrentActionBarHeight(), hasSub)));
    }

    public static final class TransitionRefreshGate {
        private final Runnable refreshAction;
        private boolean pendingRefresh;
        private boolean transitionCompleted;
        @Nullable
        private Runnable fallbackRunnable;

        public TransitionRefreshGate(@NonNull Runnable refreshAction) {
            this.refreshAction = refreshAction;
        }

        public void scheduleAfterCreate(@Nullable BaseFragment fragment) {
            cancelFallback();
            pendingRefresh = true;
            transitionCompleted = false;
            fallbackRunnable = () -> {
                fallbackRunnable = null;
                if (!pendingRefresh || transitionCompleted) {
                    return;
                }
                if (fragment != null && fragment.isFragmentFinishing()) {
                    pendingRefresh = false;
                    return;
                }
                org.telegram.ui.ActionBar.INavigationLayout currentLayout = fragment != null ? fragment.getParentLayout() : null;
                if (currentLayout == null || !currentLayout.isTransitionAnimationInProgress()) {
                    flushIfPending();
                } else {
                    scheduleRetryFallback(fragment);
                }
            };
            AndroidUtilities.runOnUIThread(fallbackRunnable, 240L);
        }

        private void scheduleRetryFallback(@Nullable BaseFragment fragment) {
            cancelFallback();
            fallbackRunnable = () -> {
                fallbackRunnable = null;
                if (!pendingRefresh || transitionCompleted) {
                    return;
                }
                if (fragment != null && fragment.isFragmentFinishing()) {
                    pendingRefresh = false;
                    return;
                }
                flushIfPending();
            };
            AndroidUtilities.runOnUIThread(fallbackRunnable, 240L);
        }

        public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
            if (isOpen && !backward) {
                transitionCompleted = true;
                cancelFallback();
                flushIfPending();
            }
        }

        public boolean isWaitingForInitialTransition() {
            return pendingRefresh && !transitionCompleted;
        }

        public void cancel() {
            pendingRefresh = false;
            cancelFallback();
        }

        private void cancelFallback() {
            if (fallbackRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(fallbackRunnable);
                fallbackRunnable = null;
            }
        }

        private void flushIfPending() {
            if (!pendingRefresh) {
                return;
            }
            pendingRefresh = false;
            refreshAction.run();
        }
    }

    private static long lastFragmentNavUptimeMs;

    public static boolean safePresentFragment(@Nullable BaseFragment host, @Nullable BaseFragment target) {
        return safePresentFragment(host, target, false);
    }

    public static boolean safePresentFragment(@Nullable BaseFragment host, @Nullable BaseFragment target, boolean removeLast) {
        if (host == null || target == null || host.isFragmentFinishing()) {
            return false;
        }
        org.telegram.ui.ActionBar.INavigationLayout layout = host.getParentLayout();
        if (layout == null || layout.isTransitionAnimationInProgress() || layout.isSwipeInProgress()) {
            return false;
        }
        if (!removeLast) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastFragmentNavUptimeMs < 350L) {
                return false;
            }
            lastFragmentNavUptimeMs = now;
        }
        return host.presentFragment(target, removeLast);
    }

    public static boolean safeFinishFragment(@Nullable BaseFragment host) {
        return safeFinishFragment(host, true);
    }

    public static boolean safeFinishFragment(@Nullable BaseFragment host, boolean animated) {
        if (host == null || host.isFragmentFinishing()) {
            return false;
        }
        org.telegram.ui.ActionBar.INavigationLayout layout = host.getParentLayout();
        if (layout == null || layout.isTransitionAnimationInProgress() || layout.isSwipeInProgress()) {
            return false;
        }
        return host.finishFragment(animated);
    }

    public static void safeFinishWithBulletin(@Nullable BaseFragment host, @NonNull String message) {
        if (host == null || host.isFragmentFinishing()) {
            return;
        }
        org.telegram.ui.ActionBar.INavigationLayout layout = host.getParentLayout();
        if (layout == null || layout.isTransitionAnimationInProgress() || layout.isSwipeInProgress()) {
            return;
        }
        BaseFragment parentHost = null;
        if (layout.getFragmentStack() != null) {
            java.util.List<BaseFragment> stack = layout.getFragmentStack();
            int idx = stack.indexOf(host);
            if (idx > 0) {
                parentHost = stack.get(idx - 1);
            }
        }
        if (!host.finishFragment(true)) {
            return;
        }
        if (parentHost != null && !parentHost.isFragmentFinishing()) {
            final BaseFragment toastHost = parentHost;
            AndroidUtilities.runOnUIThread(() -> {
                if (!toastHost.isFragmentFinishing() && toastHost.getFragmentView() != null) {
                    BulletinFactory.of(toastHost).createSimpleBulletin(R.raw.contact_check, message).show();
                }
            }, 220);
        }
    }

    public static void showDiscardChangesDialog(@NonNull BaseFragment fragment, @NonNull Runnable onDiscard) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            onDiscard.run();
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        builder.setTitle("Discard changes?");
        builder.setMessage("You have unsaved changes. Are you sure you want to discard them?");
        builder.setPositiveButton("Discard", (d, w) -> onDiscard.run());
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.makeRed(AlertDialog.BUTTON_POSITIVE);
        fragment.showDialog(builder.create());
    }

    @Nullable
    public static ActionBarMenuItem attachSearchItem(
            @Nullable SimpleActionBarMenu menu,
            int menuId,
            @NonNull String hint,
            @Nullable Theme.ResourcesProvider rp,
            @NonNull Utilities.Callback<String> onQueryChanged) {
        if (menu == null) {
            return null;
        }
        ActionBarMenuItem item = menu.addItem(menuId, R.drawable.outline_header_search, rp)
                .setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                    @Override
                    public void onSearchExpand() {
                        onQueryChanged.run("");
                    }

                    @Override
                    public void onSearchCollapse() {
                        onQueryChanged.run("");
                    }

                    @Override
                    public void onTextChanged(EditText editText) {
                        onQueryChanged.run(editText.getText() != null ? editText.getText().toString() : "");
                    }
                });
        item.setSearchFieldHint(hint);
        return item;
    }

    public static void configureSmoothItemAnimator(@Nullable RecyclerListView listView) {
        if (listView == null) {
            return;
        }
        RecyclerView.ItemAnimator existing = listView.getItemAnimator();
        DefaultItemAnimator animator;
        if (existing instanceof DefaultItemAnimator) {
            animator = (DefaultItemAnimator) existing;
        } else {
            animator = new DefaultItemAnimator();
            listView.setItemAnimator(animator);
        }
        animator.setSupportsChangeAnimations(false);
        animator.setDelayAnimations(false);
        animator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        animator.setDurations(320);
    }

    public static final class DoneButtonHandle {
        public final SimpleActionBarMenuItem item;
        private final CrossfadeDrawable drawable;
        private final CircularProgressDrawable progressDrawable;
        @Nullable private ValueAnimator animator;
        private boolean loading;

        private DoneButtonHandle(
                SimpleActionBarMenuItem item,
                CrossfadeDrawable drawable,
                CircularProgressDrawable progressDrawable) {
            this.item = item;
            this.drawable = drawable;
            this.progressDrawable = progressDrawable;
        }

        public void setLoading(boolean isLoading) {
            if (this.loading == isLoading) {
                return;
            }
            this.loading = isLoading;
            item.setEnabled(!isLoading);
            if (!isLoading) {
                progressDrawable.reset();
            }
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
            float target = isLoading ? 1f : 0f;
            if (!item.isAttachedToWindow() || !item.isLaidOut()) {
                drawable.setProgress(target);
                drawable.invalidateSelf();
                item.invalidate();
                return;
            }
            animator = ValueAnimator.ofFloat(drawable.getProgress(), target);
            animator.addUpdateListener(a -> {
                drawable.setProgress((float) a.getAnimatedValue());
                drawable.invalidateSelf();
                item.invalidate();
            });
            animator.setDuration((long) Math.max(80L, 200f * Math.abs(drawable.getProgress() - target)));
            animator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
            animator.start();
        }

        public boolean isLoading() {
            return loading;
        }

        public void setReady(boolean ready) {
            if (!loading) {
                item.setAlpha(ready ? 1.0f : 0.55f);
            }
        }

        public void updateColors(@Nullable Theme.ResourcesProvider rp) {
            int color = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
            progressDrawable.setColor(color);
            item.setIconColor(color);
        }
    }

    @Nullable
    public static DoneButtonHandle attachDoneButton(
            @Nullable SimpleActionBarMenu menu,
            int menuId,
            @NonNull Context context,
            @Nullable Theme.ResourcesProvider rp,
            @NonNull CharSequence contentDescription) {
        if (menu == null) {
            return null;
        }
        int iconColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        Drawable raw = ContextCompat.getDrawable(context, R.drawable.ic_ab_done);
        Drawable checkmark = raw != null ? raw.mutate() : null;
        if (checkmark != null) {
            checkmark.setColorFilter(new PorterDuffColorFilter(iconColor, PorterDuff.Mode.MULTIPLY));
        }
        CircularProgressDrawable progress = new CircularProgressDrawable(dp(18), dp(2), iconColor);
        CrossfadeDrawable crossfade = new CrossfadeDrawable(checkmark, progress);
        SimpleActionBarMenuItem item = menu.addItemWithWidth(menuId, crossfade, dp(52), contentDescription);
        return new DoneButtonHandle(item, crossfade, progress);
    }

    public static void runWithUndo(
            @NonNull BaseFragment fragment,
            @NonNull CharSequence text,
            @NonNull Runnable onOptimisticRemove,
            @NonNull Runnable onUndoRestore,
            @NonNull Runnable onCommitRemote) {
        onOptimisticRemove.run();
        BulletinFactory.of(fragment)
                .createUndoBulletin(text, onUndoRestore, onCommitRemote)
                .show();
    }

    public static void appendConfigDiffLine(
            @NonNull StringBuilder sb,
            @NonNull String label,
            @Nullable Object beforeVal,
            @Nullable Object afterVal) {
        String beforeStr = beforeVal != null ? String.valueOf(beforeVal).trim() : "";
        String afterStr = afterVal != null ? String.valueOf(afterVal).trim() : "";
        if (TextUtils.equals(beforeStr, afterStr)) {
            return;
        }
        if (beforeStr.length() > 60) beforeStr = beforeStr.substring(0, 57) + "...";
        if (afterStr.length() > 60) afterStr = afterStr.substring(0, 57) + "...";
        if (beforeStr.isEmpty()) beforeStr = "(empty)";
        if (afterStr.isEmpty()) afterStr = "(empty)";
        if (sb.length() > 0) sb.append("\n");
        sb.append("• ").append(label).append(": ").append(beforeStr).append(" -> ").append(afterStr);
    }

    public static void showConfigSafetyConfirmDialog(
            @NonNull BaseFragment fragment,
            @NonNull String title,
            @NonNull String diffSummary,
            @NonNull String confirmLabel,
            @NonNull Runnable onConfirm) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        String body = TextUtils.isEmpty(diffSummary)
                ? "No setting values changed. Save configuration anyway?"
                : "Review before -> after changes (audit logged):\n\n" + diffSummary;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        builder.setTitle(title);
        builder.setMessage(body);
        builder.setPositiveButton(confirmLabel, (d, w) -> onConfirm.run());
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    @NonNull
    public static java.io.File getCsvExportDir(@NonNull Context context) {
        java.io.File cacheBase = new java.io.File(context.getFilesDir(), "cache");
        java.io.File dir = new java.io.File(cacheBase, "exports");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    @NonNull
    public static String resolveCsvAuthority(@NonNull Context context) {
        String appId = null;
        try {
            appId = ApplicationLoader.getApplicationId();
        } catch (Throwable ignored) {
            // ApplicationLoader may be uninitialized in isolated unit tests.
        }
        if (TextUtils.isEmpty(appId)) {
            appId = context.getPackageName();
        }
        if (TextUtils.isEmpty(appId)) {
            appId = "com.eve.app";
        }
        return appId.trim() + ".provider";
    }

    public static void shareCsvFile(
            @NonNull BaseFragment fragment,
            @NonNull String filename,
            @NonNull String csvContent,
            @NonNull String chooserTitle) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        final Context appContext = activity.getApplicationContext();
        final String safeNameBase = !TextUtils.isEmpty(filename) ? filename.replaceAll("[^A-Za-z0-9._-]", "_") : "eve_export.csv";
        final String safeName = safeNameBase.endsWith(".csv") ? safeNameBase : (safeNameBase + ".csv");
        final String safeCsv = csvContent != null ? csvContent : "";
        final String safeTitle = chooserTitle != null ? chooserTitle : "Share CSV";
        final java.lang.ref.WeakReference<BaseFragment> fragmentRef = new java.lang.ref.WeakReference<>(fragment);

        EveAdminRepository.getInstance().runDownloadTask(
                () -> {
                    try {
                        java.io.File dir = getCsvExportDir(appContext);
                        java.io.File outFile = new java.io.File(dir, safeName);
                        byte[] bytes = safeCsv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                            fos.write(bytes);
                            fos.flush();
                        }
                        Uri uri = FileProvider.getUriForFile(appContext, resolveCsvAuthority(appContext), outFile);
                        AndroidUtilities.runOnUIThread(() -> {
                            BaseFragment live = fragmentRef.get();
                            Activity liveAct = live != null ? live.getParentActivity() : null;
                            if (live == null || liveAct == null || liveAct.isFinishing() || liveAct.isDestroyed()) {
                                return;
                            }
                            try {
                                Intent send = new Intent(Intent.ACTION_SEND);
                                send.setType("text/csv");
                                send.putExtra(Intent.EXTRA_STREAM, uri);
                                send.putExtra(Intent.EXTRA_SUBJECT, safeName);
                                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                liveAct.startActivity(Intent.createChooser(send, safeTitle));
                                BulletinFactory.of(live).createSimpleBulletin(R.raw.contact_check, "Exported " + safeName).show();
                            } catch (Throwable uiErr) {
                                EveErrorReporter.report("EveAdminUiChrome", "shareCsvFile intent failed", uiErr);
                                AndroidUtilities.addToClipboard(safeCsv);
                                BulletinFactory.of(live).createCopyBulletin("CSV copied to clipboard (" + safeName + ")").show();
                            }
                        });
                    } catch (Throwable t) {
                        EveErrorReporter.report("EveAdminUiChrome", "shareCsvFile fallback clipboard", t);
                        AndroidUtilities.runOnUIThread(() -> {
                            BaseFragment live = fragmentRef.get();
                            if (live == null || live.getParentActivity() == null) return;
                            AndroidUtilities.addToClipboard(safeCsv);
                            BulletinFactory.of(live).createCopyBulletin("CSV copied to clipboard (" + safeName + ")").show();
                        });
                    }
                },
                () -> {
                    BaseFragment live = fragmentRef.get();
                    if (live != null && live.getParentActivity() != null) {
                        BulletinFactory.of(live).createErrorBulletin("Busy preparing another file. Please retry in a moment.").show();
                    }
                });
    }

    public static boolean toggleMultiSelection(
            @Nullable SimpleActionBar actionBar,
            @NonNull java.util.Set<String> selectedIds,
            @NonNull String itemId) {
        if (TextUtils.isEmpty(itemId)) {
            return false;
        }
        if (selectedIds.contains(itemId)) {
            selectedIds.remove(itemId);
        } else {
            selectedIds.add(itemId);
        }
        syncActionModeCount(actionBar, selectedIds);
        return !selectedIds.isEmpty();
    }

    public static void syncActionModeCount(
            @Nullable SimpleActionBar actionBar,
            @NonNull java.util.Set<String> selectedIds) {
        if (actionBar == null) {
            return;
        }
        if (selectedIds.isEmpty()) {
            if (actionBar.isActionModeShowed()) {
                actionBar.hideActionMode();
            }
        } else {
            actionBar.setActionModeCount(selectedIds.size(), true);
            actionBar.setActionModeSubtitle("Selected", false);
            if (!actionBar.isActionModeShowed()) {
                actionBar.showActionMode(true);
            }
        }
    }

    public static Paint.FontMetricsInt subtitleFontMetrics() {
        android.text.TextPaint tp = new android.text.TextPaint();
        tp.setTextSize(dp(13.5f));
        return tp.getFontMetricsInt();
    }

    public static void setHeaderTitleAndSubtitle(
            @Nullable SimpleActionBar simpleActionBar,
            @Nullable CharSequence title,
            @Nullable CharSequence subtitle) {
        if (simpleActionBar == null) {
            return;
        }
        if (title instanceof String) {
            simpleActionBar.setTitle(EveAnimatedEmojiHelper.decode((String) title, simpleActionBar.getTitleFontMetricsInt()));
        } else {
            simpleActionBar.setTitle(title);
        }
        if (subtitle instanceof String) {
            simpleActionBar.setSubtitle(EveAnimatedEmojiHelper.decode((String) subtitle, subtitleFontMetrics()));
        } else {
            simpleActionBar.setSubtitle(subtitle);
        }
    }

    public static void updateActionBarFadeHeight(@Nullable View actionBarFadeView, int insetTop) {
        updateActionBarFadeHeight(actionBarFadeView, insetTop, 0);
    }

    private static void setViewHeightSafe(@Nullable View view, int height) {
        if (view == null) {
            return;
        }
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params != null && params.height != height) {
            params.height = height;
            if (view.isInLayout()) {
                view.post(() -> {
                    ViewGroup.LayoutParams p = view.getLayoutParams();
                    if (p != null) {
                        p.height = height;
                        view.requestLayout();
                    }
                });
            } else {
                view.setLayoutParams(params);
            }
        }
    }

    public static void setTopMarginSafe(@Nullable View view, int topMarginPx) {
        if (view == null) {
            return;
        }
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (!(params instanceof ViewGroup.MarginLayoutParams)) {
            return;
        }
        ViewGroup.MarginLayoutParams marginLp = (ViewGroup.MarginLayoutParams) params;
        if (marginLp.topMargin != topMarginPx) {
            marginLp.topMargin = topMarginPx;
            if (view.isInLayout()) {
                view.post(() -> {
                    ViewGroup.LayoutParams p = view.getLayoutParams();
                    if (p instanceof ViewGroup.MarginLayoutParams && view.getParent() != null) {
                        ((ViewGroup.MarginLayoutParams) p).topMargin = topMarginPx;
                        view.requestLayout();
                    }
                });
            } else {
                view.setLayoutParams(marginLp);
            }
        }
    }

    public static void updateActionBarFadeHeight(@Nullable View actionBarFadeView, int insetTop, int measuredActionBarHeight) {
        if (actionBarFadeView == null) {
            return;
        }
        final int height = Math.max(Math.max(0, insetTop) + ActionBar.getCurrentActionBarHeight() + dp(12), measuredActionBarHeight + dp(10));
        setViewHeightSafe(actionBarFadeView, height);
    }

    public static void configureTransparentTabSelector(@Nullable ViewPagerFixed.TabsView tabsView) {
        if (tabsView == null) {
            return;
        }
        tabsView.setColors(
                Theme.key_windowBackgroundWhiteBlueText,
                Theme.key_windowBackgroundWhiteBlueText,
                Theme.key_windowBackgroundWhiteGrayText,
                0,
                Theme.key_windowBackgroundWhite);
        if (tabsView.listView != null) {
            tabsView.listView.setSelectorType(9);
            tabsView.listView.setSelectorDrawableColor(0);
            tabsView.listView.setPadding(dp(12), 0, dp(12), 0);
            tabsView.listView.setClipToPadding(false);
            tabsView.listView.setHorizontalFadingEdgeEnabled(true);
            tabsView.listView.setFadingEdgeLength(dp(16));
        }
    }

    public static int resolveTabbedActionBarBottomPx(@Nullable SimpleActionBar simpleActionBar, int insetTop) {
        int fallback = Math.max(0, insetTop) + ActionBar.getCurrentActionBarHeight();
        if (simpleActionBar != null) {
            int bottom = simpleActionBar.getBottom();
            if (bottom > 0) {
                return Math.max(fallback, bottom);
            }
            int measured = simpleActionBar.getMeasuredHeight();
            if (measured > 0) {
                return Math.max(fallback, measured);
            }
        }
        return fallback;
    }

    public static int computeTabbedPagerTopMarginPx(int barBottomPx, boolean tabsVisible) {
        int safeBarBottom = Math.max(AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight(), barBottomPx);
        return safeBarBottom + (tabsVisible ? dp(TABS_BAR_HEIGHT_DP) : 0);
    }

    public static int computeTabbedListTopPaddingPx(int barBottomPx, boolean tabsVisible) {
        // viewPager already starts cleanly below ActionBar + TabsView via topMargin, so keep only light breathing room.
        return dp(4);
    }

    public static void applyFloatingTabbedBackdrop(
            @Nullable View actionBarFadeView,
            @Nullable View tabsContainer,
            int fadeBgColorKey,
            @Nullable Theme.ResourcesProvider rp,
            int barBottomPx,
            boolean tabsVisible) {
        int safeBarBottom = Math.max(AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight(), barBottomPx);
        if (actionBarFadeView != null) {
            int fadeHeight = tabsVisible ? safeBarBottom : (safeBarBottom + dp(8));
            setViewHeightSafe(actionBarFadeView, fadeHeight);
            actionBarFadeView.invalidate();
        }
        if (tabsContainer != null) {
            tabsContainer.setBackgroundColor(Color.TRANSPARENT);
        }
    }

    public static void applyTabbedPageListInsets(
            @Nullable UniversalRecyclerView listView,
            int topPaddingPx,
            int bottomInsetPx) {
        if (listView == null) {
            return;
        }
        int safeTop = Math.max(0, topPaddingPx);
        int safeBottom = Math.max(0, bottomInsetPx);
        listView.setClipToPadding(false);
        if (listView.getPaddingTop() != safeTop || listView.getPaddingBottom() != safeBottom) {
            listView.setPadding(listView.getPaddingLeft(), safeTop, listView.getPaddingRight(), safeBottom);
        }
    }

    public static final int TABS_BAR_HEIGHT_DP = 44;

    public interface TabItemsFiller {
        void fillItems(int tabIndex, @NonNull ArrayList<UItem> items, @NonNull UniversalAdapter adapter);
    }

    public interface TabItemClickListener {
        void onClick(int tabIndex, @NonNull UItem item, @NonNull View view, int position, float x, float y);
    }

    public interface TabItemLongClickListener {
        boolean onLongClick(int tabIndex, @NonNull UItem item, @NonNull View view, int position, float x, float y);
    }

    /**
     * Unified upstream Telegram {@link ViewPagerFixed} + {@link ViewPagerFixed.TabsView}
     * ({@code selectorType = 3} sliding underline indicator) controller with:
     * - Dedicated per-tab {@link UniversalRecyclerView} pages for true horizontal swipe.
     * - Dedicated per-tab upstream {@link StickerEmptyView} placeholders.
     * - Opaque header + tab strip backdrop so scrolled rows never bleed behind the Back button.
     * - Deterministic frame-0 layout margins to eliminate transition flash/jump.
     */
    public static final class PagerTabs {
        public final ViewPagerFixed viewPager;
        public final FrameLayout tabsContainer;
        public final ViewPagerFixed.TabsView tabsView;
        public final FrameLayout[] pageContainers;
        public final UniversalRecyclerView[] listViews;
        @Nullable private final StickerEmptyView[] emptyViews;
        @Nullable private final Theme.ResourcesProvider rp;
        private final Chrome chrome;
        private String[] labels;
        private int activeTab;
        private int lastBarBottomPx;
        private int lastNavInsetPx;
        private final int pageBgColorKey;
        private final Utilities.Callback<Integer> onTabSelected;

        PagerTabs(
                @NonNull Chrome chrome,
                @NonNull ViewPagerFixed viewPager,
                @NonNull FrameLayout tabsContainer,
                @NonNull ViewPagerFixed.TabsView tabsView,
                @NonNull FrameLayout[] pageContainers,
                @NonNull UniversalRecyclerView[] listViews,
                @Nullable Theme.ResourcesProvider rp,
                int pageBgColorKey,
                @NonNull String[] labels,
                int initialTab,
                int initialBarBottomPx,
                @NonNull Utilities.Callback<Integer> onTabSelected) {
            this.chrome = chrome;
            this.viewPager = viewPager;
            this.tabsContainer = tabsContainer;
            this.tabsView = tabsView;
            this.pageContainers = pageContainers;
            this.listViews = listViews;
            this.emptyViews = new StickerEmptyView[listViews.length];
            this.rp = rp;
            this.pageBgColorKey = pageBgColorKey;
            this.labels = labels.clone();
            this.activeTab = Math.max(0, Math.min(Math.max(0, labels.length - 1), initialTab));
            this.lastBarBottomPx = initialBarBottomPx;
            this.onTabSelected = onTabSelected;
        }

        public int getTabCount() {
            return labels.length;
        }

        public int getActiveTab() {
            return activeTab;
        }

        public String[] getLabels() {
            return labels.clone();
        }

        @NonNull
        public UniversalRecyclerView getActiveListView() {
            if (activeTab >= 0 && activeTab < listViews.length && listViews[activeTab] != null) {
                return listViews[activeTab];
            }
            return listViews[0];
        }

        @Nullable
        public UniversalRecyclerView getListView(int tabIndex) {
            return (tabIndex >= 0 && tabIndex < listViews.length) ? listViews[tabIndex] : null;
        }

        void handlePageSelected(int position) {
            if (position < 0 || position >= labels.length) {
                return;
            }
            if (activeTab != position) {
                activeTab = position;
                onTabSelected.run(position);
            }
        }

        public void selectTab(int index, boolean animated) {
            if (index < 0 || index >= labels.length) {
                return;
            }
            if (animated) {
                viewPager.scrollToPosition(index);
            } else {
                viewPager.setPosition(index);
            }
            handlePageSelected(index);
        }

        public void setTabs(@NonNull String[] newLabels, int selectedIndex) {
            if (newLabels.length != labels.length) {
                return;
            }
            if (!java.util.Arrays.equals(labels, newLabels)) {
                labels = newLabels.clone();
                tabsView.tabMarginDp = labels.length >= 4 ? 10 : 12;
                tabsView.removeTabs();
                for (int i = 0; i < labels.length; i++) {
                    tabsView.addTab(i, labels[i]);
                }
                tabsView.finishAddingTabs();
                int clamped = Math.max(0, Math.min(labels.length - 1, selectedIndex));
                tabsView.selectTab(clamped, clamped, 0f);
            }
            if (selectedIndex >= 0 && selectedIndex < labels.length && selectedIndex != activeTab) {
                selectTab(selectedIndex, false);
            }
        }

        public void updateAll(boolean animated) {
            for (int i = 0; i < listViews.length; i++) {
                UniversalRecyclerView lv = listViews[i];
                if (lv != null && lv.adapter != null) {
                    lv.adapter.update(animated && i == activeTab);
                }
            }
        }

        public void updateTab(int tabIndex, boolean animated) {
            UniversalRecyclerView lv = getListView(tabIndex);
            if (lv != null && lv.adapter != null) {
                lv.adapter.update(animated && tabIndex == activeTab);
            }
        }

        public void showEmptyState(
                int tabIndex,
                @NonNull String titleText,
                @NonNull String subtitleText,
                int stickerType,
                @Nullable String buttonText,
                @Nullable Runnable onAction) {
            if (tabIndex < 0 || tabIndex >= pageContainers.length || emptyViews == null) {
                return;
            }
            StickerEmptyView emptyView = emptyViews[tabIndex];
            if (emptyView == null) {
                emptyView = new StickerEmptyView(pageContainers[tabIndex].getContext(), null, stickerType, rp);
                emptyView.setVisibility(View.GONE);
                emptyView.setPadding(0, lastBarBottomPx + dp(TABS_BAR_HEIGHT_DP), 0, lastNavInsetPx);
                pageContainers[tabIndex].addView(
                        emptyView,
                        LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));
                emptyViews[tabIndex] = emptyView;
            }
            emptyView.title.setText(titleText);
            emptyView.subtitle.setText(subtitleText);
            if (!TextUtils.isEmpty(buttonText) && onAction != null) {
                emptyView.button.setText(buttonText, false);
                emptyView.button.setVisibility(View.VISIBLE);
                emptyView.button.setOnClickListener(v -> onAction.run());
            } else {
                emptyView.button.setVisibility(View.GONE);
                emptyView.button.setOnClickListener(null);
            }
            emptyView.showProgress(false, false);
            emptyView.setVisibility(View.VISIBLE, false);
            if (listViews[tabIndex] != null) {
                listViews[tabIndex].setVisibility(View.GONE);
            }
        }

        public void hideEmptyState(int tabIndex) {
            if (tabIndex < 0 || tabIndex >= pageContainers.length || emptyViews == null) {
                return;
            }
            StickerEmptyView emptyView = emptyViews[tabIndex];
            if (emptyView != null && emptyView.getVisibility() != View.GONE) {
                emptyView.setVisibility(View.GONE, false);
            }
            if (listViews[tabIndex] != null && listViews[tabIndex].getVisibility() != View.VISIBLE) {
                listViews[tabIndex].setVisibility(View.VISIBLE);
            }
        }

        private void applyEdgeToEdgePageInsets(int barBottomPx, int navInsetPx) {
            int insetTop = chrome.effectiveTopInset();
            int safeTop = Math.max(insetTop + ActionBar.getCurrentActionBarHeight(), barBottomPx);
            int barHeightPx = Math.max(ActionBar.getCurrentActionBarHeight(), safeTop - insetTop);
            int headerAndTabsHeightPx = barHeightPx + dp(TABS_BAR_HEIGHT_DP);
            int safeBottom = Math.max(0, navInsetPx);
            setTopMarginSafe(tabsContainer, safeTop);
            setViewHeightSafe(chrome.actionBarFadeView, safeTop + dp(TABS_BAR_HEIGHT_DP));
            if (chrome.actionBarFadeView != null) {
                chrome.actionBarFadeView.invalidate();
            }
            setViewHeightSafe(chrome.navigationBarFadeView, safeBottom);
            chrome.updateNavigationBarFadeVisibility(safeBottom);
            int emptyTopPad = safeTop + dp(TABS_BAR_HEIGHT_DP);
            for (int i = 0; i < listViews.length; i++) {
                UniversalRecyclerView lv = listViews[i];
                if (lv != null) {
                    lv.setClipToPadding(false);
                    BaseFragmentSimpleGlass.setListViewParams(lv, insetTop, safeBottom, headerAndTabsHeightPx, 0);
                }
                if (emptyViews != null && emptyViews[i] != null) {
                    emptyViews[i].setPadding(0, emptyTopPad, 0, safeBottom);
                }
            }
        }

        public void applyInsets(int barBottomPx, int navInsetPx) {
            int insetTop = chrome.effectiveTopInset();
            lastBarBottomPx = Math.max(insetTop + ActionBar.getCurrentActionBarHeight(), barBottomPx);
            lastNavInsetPx = Math.max(0, navInsetPx);
            applyEdgeToEdgePageInsets(lastBarBottomPx, lastNavInsetPx);
        }

        public void applyTopMargin(int barBottomPx) {
            int insetTop = chrome.effectiveTopInset();
            int safeTop = Math.max(insetTop + ActionBar.getCurrentActionBarHeight(), barBottomPx);
            lastBarBottomPx = safeTop;
            applyEdgeToEdgePageInsets(safeTop, lastNavInsetPx);
        }

        public void applyBottomInset(int navInsetPx) {
            int safeBottom = Math.max(0, navInsetPx);
            if (safeBottom == lastNavInsetPx) {
                return;
            }
            lastNavInsetPx = safeBottom;
            applyEdgeToEdgePageInsets(lastBarBottomPx, safeBottom);
        }

        public void updateColors() {
            int pageBg = Theme.getColor(pageBgColorKey, rp);
            chrome.rootView.setBackgroundColor(ColorUtils.setAlphaComponent(pageBg, 255));
            syncGlassBackground(null, chrome.simpleGlass, pageBgColorKey, rp, chrome.actionBarFadeView, chrome.navigationBarFadeView);
            tabsContainer.setBackgroundColor(Color.TRANSPARENT);
            setViewHeightSafe(chrome.actionBarFadeView, lastBarBottomPx + dp(TABS_BAR_HEIGHT_DP));
            if (chrome.actionBarFadeView != null) {
                chrome.actionBarFadeView.invalidate();
            }
            chrome.navigationBarFadeView.invalidate();
            configureTransparentTabSelector(tabsView);
            tabsView.updateColors();
            for (int i = 0; i < listViews.length; i++) {
                if (listViews[i] != null) {
                    listViews[i].invalidate();
                }
                if (emptyViews != null && emptyViews[i] != null) {
                    emptyViews[i].title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                    emptyViews[i].subtitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
                }
            }
        }
    }

    public static PagerTabs attachViewPagerTabs(
            @NonNull BaseFragment fragment,
            @NonNull Context context,
            @NonNull Chrome chrome,
            @Nullable SimpleActionBar simpleActionBar,
            @Nullable Theme.ResourcesProvider rp,
            boolean useSections,
            int pageBgColorKey,
            @NonNull String[] labels,
            int initialTab,
            @NonNull TabItemsFiller fillItems,
            @Nullable TabItemClickListener onClick,
            @Nullable TabItemLongClickListener onLongClick,
            @NonNull Utilities.Callback<Integer> onTabSelected) {
        final int count = labels.length;
        final int safeInitial = Math.max(0, Math.min(Math.max(0, count - 1), initialTab));
        final int initialInsetTop = chrome.effectiveTopInset();
        final int initialBarBottom = resolveTabbedActionBarBottomPx(simpleActionBar, initialInsetTop);
        final int initialBarHeight = Math.max(ActionBar.getCurrentActionBarHeight(), initialBarBottom - initialInsetTop);

        // Edge-to-edge scroll-under-glass backdrop behind floating ActionBar + TabsView
        chrome.setManageFadeExternally(true);
        chrome.bgColorKey = pageBgColorKey;
        chrome.attachedSimpleActionBar = simpleActionBar;
        chrome.rootView.setClipChildren(false);
        chrome.rootView.setClipToPadding(false);
        chrome.listView.setVisibility(View.GONE);

        final int pageBg = Theme.getColor(pageBgColorKey, rp);
        chrome.rootView.setBackgroundColor(ColorUtils.setAlphaComponent(pageBg, 255));
        syncGlassBackground(fragment, chrome.simpleGlass, pageBgColorKey, rp, chrome.actionBarFadeView, chrome.navigationBarFadeView);
        final FrameLayout[] pageContainers = new FrameLayout[count];
        final UniversalRecyclerView[] listViews = new UniversalRecyclerView[count];

        for (int i = 0; i < count; i++) {
            final int tabIdx = i;
            FrameLayout page = new FrameLayout(context);
            page.setClipChildren(false);
            page.setClipToPadding(false);

            UniversalRecyclerView pageList = createCleanListView(
                    context,
                    fragment.getCurrentAccount(),
                    fragment.getClassGuid(),
                    (items, adapter) -> fillItems.fillItems(tabIdx, items, adapter),
                    onClick != null ? (item, view, pos, x, y) -> onClick.onClick(tabIdx, item, view, pos, x, y) : null,
                    onLongClick != null ? (item, view, pos, x, y) -> onLongClick.onLongClick(tabIdx, item, view, pos, x, y) : null,
                    rp);
            if (useSections) {
                pageList.setCaptureSectionsDecoratorAllowed(true);
                if (pageList.adapter != null) {
                    pageList.adapter.setApplyBackground(false);
                    pageList.adapter.setHideAllDividers(true);
                }
                pageList.setSections();
                pageList.setSectionsDrawBackground(true);
            } else {
                pageList.setCaptureSectionsDecoratorAllowed(false);
                if (pageList.adapter != null) {
                    pageList.adapter.setApplyBackground(true);
                    pageList.adapter.setHideAllDividers(false);
                }
                pageList.addItemDecoration(new EdgeListDividerDecoration(rp));
            }
            pageList.setClipToPadding(false);
            configureSmoothItemAnimator(pageList);

            page.addView(pageList, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));
            BaseFragmentSimpleGlass.setListViewParams(
                    pageList,
                    initialInsetTop,
                    Math.max(0, chrome.navigationBarHeight),
                    initialBarHeight + dp(TABS_BAR_HEIGHT_DP),
                    0);
            pageContainers[i] = page;
            listViews[i] = pageList;
        }

        final PagerTabs[] holder = new PagerTabs[1];
        ViewPagerFixed viewPager = new ViewPagerFixed(context, rp) {
            @Override
            protected void onTabPageSelected(int position) {
                if (holder[0] != null) {
                    holder[0].handlePageSelected(position);
                }
            }

            @Override
            protected void onTabScrollEnd(int position) {
                if (holder[0] != null) {
                    holder[0].handlePageSelected(position);
                }
            }
        };
        viewPager.setClipChildren(false);
        viewPager.setClipToPadding(false);
        viewPager.setAdapter(new ViewPagerFixed.Adapter() {
            @Override
            public int getItemCount() {
                return count;
            }

            @Override
            public int getItemId(int position) {
                return position;
            }

            @Override
            public int getItemViewType(int position) {
                return position;
            }

            @Override
            public boolean hasStableId() {
                return true;
            }

            @Override
            public CharSequence getItemTitle(int position) {
                if (holder[0] != null) {
                    String[] cur = holder[0].labels;
                    if (position >= 0 && position < cur.length) {
                        return cur[position];
                    }
                }
                return (position >= 0 && position < labels.length) ? labels[position] : "";
            }

            @Override
            public View createView(int viewType) {
                if (viewType >= 0 && viewType < pageContainers.length && pageContainers[viewType] != null) {
                    AndroidUtilities.removeFromParent(pageContainers[viewType]);
                    return pageContainers[viewType];
                }
                return pageContainers[0];
            }

            @Override
            public void bindView(View view, int position, int viewType) {
                if (position >= 0 && position < listViews.length && listViews[position] != null
                        && listViews[position].adapter != null) {
                    listViews[position].adapter.update(false);
                }
            }
        });

        FrameLayout tabsContainer = new FrameLayout(context);
        tabsContainer.setClickable(true);
        tabsContainer.setClipChildren(false);
        tabsContainer.setClipToPadding(false);
        tabsContainer.setBackgroundColor(Color.TRANSPARENT);

        // Floating glass pill matching StatisticActivity.java (mainTabs provider, 28dp radius, GlassEngine registration via factory)
        ViewPagerFixed.TabsView tabsView = viewPager.createTabsView(true, ViewPagerFixed.SELECTOR_TYPE_BUBBLE_STYLE);
        tabsView.tabMarginDp = count >= 4 ? 10 : 12;
        tabsView.setClipToPadding(false);
        configureTransparentTabSelector(tabsView);
        if (chrome.simpleGlass != null) {
            BlurredBackgroundDrawable tabsViewBackground = chrome.simpleGlass.factory
                    .create(tabsView, BlurredBackgroundProviderImpl.mainTabs(rp));
            tabsViewBackground.setRadius(dp(28.0f));
            tabsViewBackground.setPadding(dp(4));
            tabsView.setBlurredBackground(tabsViewBackground);
        }
        tabsContainer.addView(tabsView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL, 8, 0, 8, 0));

        int fadeIdx = chrome.rootView.indexOfChild(chrome.actionBarFadeView);
        if (fadeIdx < 0) {
            fadeIdx = simpleActionBar != null ? chrome.rootView.indexOfChild(simpleActionBar) : chrome.rootView.getChildCount();
        }
        if (fadeIdx < 0) {
            fadeIdx = chrome.rootView.getChildCount();
        }

        // Z-order (bottom to top): viewPager -> actionBarFadeView -> tabsContainer -> navigationBarFadeView -> simpleActionBar
        chrome.rootView.addView(viewPager, fadeIdx, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));

        setViewHeightSafe(chrome.actionBarFadeView, initialBarBottom + dp(TABS_BAR_HEIGHT_DP));
        if (chrome.actionBarFadeView != null) {
            chrome.actionBarFadeView.invalidate();
        }

        FrameLayout.LayoutParams tabsLp = LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, TABS_BAR_HEIGHT_DP, Gravity.TOP);
        tabsLp.topMargin = initialBarBottom;
        int tabsInsertIdx = chrome.rootView.indexOfChild(chrome.actionBarFadeView) + 1;
        if (tabsInsertIdx < 0 || tabsInsertIdx > chrome.rootView.getChildCount()) {
            tabsInsertIdx = chrome.rootView.getChildCount();
        }
        chrome.rootView.addView(tabsContainer, tabsInsertIdx, tabsLp);

        if (chrome.glassEngine != null) {
            for (UniversalRecyclerView lv : listViews) {
                chrome.glassEngine.addScrolledView(lv);
            }
        }
        if (chrome.simpleGlass != null) {
            chrome.simpleGlass.setViews(chrome.rootView, viewPager, simpleActionBar, rp);
            chrome.simpleGlass.setCapture((canvas, rectF) -> {
                final int rootW = chrome.rootView.getWidth();
                for (int i = 0; i < listViews.length; i++) {
                    UniversalRecyclerView lv = listViews[i];
                    FrameLayout page = pageContainers[i];
                    if (lv == null || page == null || page.getParent() != viewPager
                            || page.getVisibility() != View.VISIBLE
                            || lv.getVisibility() != View.VISIBLE
                            || !lv.isAttachedToWindow()) {
                        continue;
                    }
                    if (rootW > 0 && page.getWidth() > 0) {
                        float pageLeft = viewPager.getX() + page.getX();
                        float pageRight = pageLeft + page.getWidth();
                        if (pageRight <= 0f || pageLeft >= rootW) {
                            continue;
                        }
                        int save = canvas.save();
                        canvas.clipRect(Math.max(0f, pageLeft), rectF.top, Math.min(rootW, pageRight), rectF.bottom);
                        Blur3Utils.captureRelativeParent(lv, canvas, rectF, lv, chrome.rootView);
                        canvas.restoreToCount(save);
                    } else {
                        Blur3Utils.captureRelativeParent(lv, canvas, rectF, lv, chrome.rootView);
                    }
                }
            });
            chrome.simpleGlass.setClipView(null);
        }

        PagerTabs pagerTabs = new PagerTabs(
                chrome, viewPager, tabsContainer, tabsView,
                pageContainers, listViews, rp, pageBgColorKey, labels,
                safeInitial, initialBarBottom, onTabSelected);
        holder[0] = pagerTabs;
        chrome.attachedPagerTabs = pagerTabs;

        if (safeInitial > 0) {
            viewPager.setPosition(safeInitial);
        }
        pagerTabs.applyEdgeToEdgePageInsets(initialBarBottom, Math.max(0, chrome.navigationBarHeight));

        if (simpleActionBar != null) {
            simpleActionBar.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                if (bottom > 0 && bottom != oldBottom) {
                    pagerTabs.applyTopMargin(resolveTabbedActionBarBottomPx(simpleActionBar, chrome.effectiveTopInset()));
                }
            });
        }

        return pagerTabs;
    }

    // Legacy PinnedTabs / attachPinnedTabs retired in Pack 11 in favor of PagerTabs / attachViewPagerTabs.

    /**
     * Checks whether the current signed-in user has the given admin right based on cached snapshot
     * or owner/admin session state. Triggers a silent background dashboard sync if needed.
     */
    public static boolean hasCachedAdminRight(@Nullable String right) {
        if (!EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        EveAdminModels.DashboardSnapshot snapshot = EveAdminRepository.getInstance().getCachedSnapshot();
        if (snapshot != null && snapshot.adminProfile != null) {
            return EveAdminConfig.hasRight(snapshot.adminProfile, right);
        }
        // Server verified this account as an admin/owner in /api/users/sync; until detailed
        // admin_rights snapshot arrives, trigger a silent sync in callers and default to owner check.
        return EveAdminConfig.isOwner(org.telegram.ui.eve.auth.EveAuthManager.getInstance().getCachedProfile());
    }

    public static boolean hasAnyCachedAdminRight(@Nullable String... rights) {
        if (rights == null || rights.length == 0) {
            return false;
        }
        for (String right : rights) {
            if (hasCachedAdminRight(right)) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasAnyRight(@Nullable EveAdminModels.AdminProfile profile, @Nullable String... rights) {
        if (profile == null || rights == null || rights.length == 0) {
            return false;
        }
        for (String right : rights) {
            if (EveAdminConfig.hasRight(profile, right)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isPermissionDenied(int httpStatus, @Nullable String message) {
        if (httpStatus == 403) {
            return true;
        }
        if (message != null) {
            String lower = message.toLowerCase(Locale.US);
            return lower.contains("permission") || lower.contains("forbidden") || lower.contains("http 403");
        }
        return false;
    }

    @Nullable
    public static EveAdminModels.AdminExamItem resolveAdminExamItem(@Nullable org.telegram.ui.eve.exams.EveExamModels.ExamSummary exam) {
        if (exam == null || TextUtils.isEmpty(exam.id)) {
            return null;
        }
        EveAdminRepository.ExamsCatalogData catalog = EveAdminRepository.getInstance().getCachedExamsCatalog();
        if (catalog != null && catalog.exams != null) {
            for (EveAdminModels.AdminExamItem item : catalog.exams) {
                if (item != null && exam.id.equals(item.id)) {
                    return item;
                }
            }
        }
        EveAdminModels.DashboardSnapshot snapshot = EveAdminRepository.getInstance().getCachedSnapshot();
        if (snapshot != null && snapshot.exams != null) {
            for (EveAdminModels.AdminExamItem item : snapshot.exams) {
                if (item != null && exam.id.equals(item.id)) {
                    return item;
                }
            }
        }
        return new EveAdminModels.AdminExamItem(
                exam.id, exam.examName, exam.category,
                exam.timeLimitMinutes, exam.questionCount,
                exam.testNumber, exam.negativeMarkingText,
                exam.publishMode, "",
                exam.parentExamId, exam.syllabusFileName, exam.syllabusUrl,
                exam.avatarUrl, exam.avatarUrl, exam.avatarEmoji, exam.avatarColor);
    }

    public static final class AvatarHeaderHandle {
        public final LinearLayout container;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable;
        private final AnimatedEmojiSpan.TextViewEmojis titleView;
        private final View verifiedBadgeView;
        private final TextView subtitleView;
        private final Theme.ResourcesProvider rp;
        private boolean verified = false;

        private AvatarHeaderHandle(
                LinearLayout container,
                BackupImageView avatarView,
                AvatarDrawable avatarDrawable,
                AnimatedEmojiSpan.TextViewEmojis titleView,
                View verifiedBadgeView,
                TextView subtitleView,
                Theme.ResourcesProvider rp) {
            this.container = container;
            this.avatarView = avatarView;
            this.avatarDrawable = avatarDrawable;
            this.titleView = titleView;
            this.verifiedBadgeView = verifiedBadgeView;
            this.subtitleView = subtitleView;
            this.rp = rp;
        }

        public void setVerified(boolean verified) {
            this.verified = verified;
            if (verifiedBadgeView != null) {
                verifiedBadgeView.setVisibility(verified ? View.VISIBLE : View.GONE);
                verifiedBadgeView.invalidate();
            }
        }

        public void update(
                @Nullable String seed,
                @Nullable String title,
                @Nullable String subtitle,
                @Nullable String avatarUrl,
                @Nullable String avatarEmoji,
                int avatarColor) {
            bindExamAvatar(avatarView, avatarDrawable, seed, title, avatarUrl, avatarEmoji, avatarColor, 36, rp);
            EveAnimatedEmojiHelper.bindText(titleView, title != null ? title : "");
            if (!TextUtils.isEmpty(subtitle)) {
                subtitleView.setVisibility(View.VISIBLE);
                subtitleView.setText(subtitle);
            } else {
                subtitleView.setVisibility(View.GONE);
                subtitleView.setText("");
            }
            if (verifiedBadgeView != null) {
                verifiedBadgeView.setVisibility(verified ? View.VISIBLE : View.GONE);
            }
            updateColors();
        }

        public void updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
            if (verifiedBadgeView != null) {
                verifiedBadgeView.invalidate();
            }
            container.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    dp(23),
                    Color.TRANSPARENT,
                    Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.12f)));
        }

        public void setOnClickListener(@Nullable View.OnClickListener listener) {
            container.setOnClickListener(listener);
            container.setClickable(listener != null);
        }
    }

    /**
     * Attaches a Telegram Profile/Channel-style circular avatar + decoded title + optional subtitle
     * directly inside {@link SimpleActionBar} cleanly between the back button and right menu pills.
     */
    @Nullable
    public static AvatarHeaderHandle attachAvatarActionBarHeader(
            @NonNull Context context,
            @Nullable SimpleActionBar simpleActionBar,
            int rightMarginDp,
            @Nullable Theme.ResourcesProvider rp) {
        if (simpleActionBar == null) {
            return null;
        }
        simpleActionBar.setTitle(null);
        simpleActionBar.setSubtitle(null);

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);
        container.setClipChildren(false);
        container.setClipToPadding(false);
        container.setPadding(dp(5), dp(2), dp(14), dp(2));

        AvatarDrawable avatarDrawable = new AvatarDrawable();
        BackupImageView avatarView = new BackupImageView(context);
        EveAdminAvatarChrome.enforceCircularOutline(avatarView, 36);
        container.addView(avatarView, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setGravity(Gravity.CENTER_VERTICAL);
        textCol.setClipChildren(false);
        textCol.setClipToPadding(false);

        LinearLayout titleRow = new LinearLayout(context);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setClipChildren(false);
        titleRow.setClipToPadding(false);

        AnimatedEmojiSpan.TextViewEmojis titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setIncludeFontPadding(false);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(titleView, new LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0f) {
            {
                gravity = Gravity.CENTER_VERTICAL;
            }
        });

        View verifiedBadgeView = createVerifiedBadgeView(context, rp);
        verifiedBadgeView.setVisibility(View.GONE);
        titleRow.addView(verifiedBadgeView, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 5, 1, 0, 0));

        textCol.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView subtitleView = new TextView(context);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        subtitleView.setIncludeFontPadding(false);
        subtitleView.setPadding(0, 0, 0, dp(2));
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setVisibility(View.GONE);
        textCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 0));

        container.addView(textCol, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        simpleActionBar.addView(
                container,
                LayoutHelper.createFrame(
                        LayoutHelper.WRAP_CONTENT,
                        46,
                        Gravity.LEFT | Gravity.TOP,
                        58, 0, Math.max(12, rightMarginDp), 0));
        simpleActionBar.setCenterPillView(container);

        AvatarHeaderHandle handle = new AvatarHeaderHandle(container, avatarView, avatarDrawable, titleView, verifiedBadgeView, subtitleView, rp);
        handle.updateColors();
        return handle;
    }

    public static View createVerifiedBadgeView(@NonNull Context context, @Nullable Theme.ResourcesProvider rp) {
        return EveAdminAvatarChrome.createVerifiedBadgeView(context, rp);
    }

    public static final class EdgeListDividerDecoration extends RecyclerView.ItemDecoration {
        private final Theme.ResourcesProvider resourcesProvider;

        public EdgeListDividerDecoration(@Nullable Theme.ResourcesProvider resourcesProvider) {
            this.resourcesProvider = resourcesProvider;
        }

        @Override
        public void onDrawOver(@NonNull Canvas canvas, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
            Paint paint = resourcesProvider != null ? resourcesProvider.getPaint(Theme.key_paint_divider) : Theme.dividerPaint;
            if (paint == null) {
                paint = Theme.dividerPaint;
            }
            if (paint == null) {
                return;
            }
            int childCount = parent.getChildCount();
            int startX = dp(LocaleController.isRTL ? 0 : 18);
            int endX = parent.getWidth() - dp(LocaleController.isRTL ? 18 : 0);
            for (int i = 0; i < childCount - 1; i++) {
                View child = parent.getChildAt(i);
                View next = parent.getChildAt(i + 1);
                if (isNonRowDecorator(child) || isNonRowDecorator(next)) {
                    continue;
                }
                int y = Math.round(child.getBottom() + child.getTranslationY());
                canvas.drawLine(startX, y, endX, y, paint);
            }
        }

        private static boolean isNonRowDecorator(View view) {
            return view instanceof HeaderCell
                    || view instanceof ShadowSectionCell
                    || view instanceof TextInfoPrivacyCell
                    || view instanceof FlickerLoadingView
                    || view instanceof UniversalAdapter.SpaceView
                    || view instanceof org.telegram.ui.eve.exams.EveExamChatRowCell
                    || Integer.valueOf(RecyclerListView.TAG_NOT_SECTION).equals(view.getTag())
                    || view.getHeight() <= dp(20);
        }
    }

    private static final class CardInsetDividerDecoration extends RecyclerView.ItemDecoration {
        private final Theme.ResourcesProvider resourcesProvider;

        CardInsetDividerDecoration(@Nullable Theme.ResourcesProvider resourcesProvider) {
            this.resourcesProvider = resourcesProvider;
        }

        @Override
        public void onDrawOver(@NonNull Canvas canvas, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
            Paint paint = resourcesProvider != null ? resourcesProvider.getPaint(Theme.key_paint_divider) : Theme.dividerPaint;
            if (paint == null) {
                paint = Theme.dividerPaint;
            }
            if (paint == null) {
                return;
            }
            int childCount = parent.getChildCount();
            int cardEdgePad = dp(12);
            for (int i = 0; i < childCount - 1; i++) {
                View child = parent.getChildAt(i);
                View next = parent.getChildAt(i + 1);
                if (EdgeListDividerDecoration.isNonRowDecorator(child)
                        || EdgeListDividerDecoration.isNonRowDecorator(next)
                        || drawsOwnNativeDivider(child)) {
                    continue;
                }
                int leftInset = resolveLeftInset(child);
                int startX = LocaleController.isRTL ? cardEdgePad : (cardEdgePad + leftInset);
                int endX = parent.getWidth() - (LocaleController.isRTL ? (cardEdgePad + leftInset) : cardEdgePad);
                if (endX <= startX) {
                    continue;
                }
                int y = Math.round(child.getBottom() + child.getTranslationY());
                canvas.drawLine(startX, y, endX, y, paint);
            }
        }

        private static boolean drawsOwnNativeDivider(View view) {
            return view instanceof TextCheckCell
                    || view instanceof NotificationsCheckCell
                    || view instanceof TextSettingsCell
                    || view instanceof TextCell
                    || view instanceof TextDetailCell
                    || view instanceof DialogRadioCell
                    || view instanceof CheckBoxCell
                    || view instanceof RadioButtonCell;
        }

        private static int resolveLeftInset(View view) {
            if (view instanceof SettingsActivity.SettingCell) {
                return dp(58);
            }
            if (view instanceof AvatarRowCell) {
                return dp(66);
            }
            return dp(20);
        }
    }

    /**
     * Lightweight foreground auto-sync controller for Admin & Leaderboard screens.
     * Triggers silent refreshes on resume (when stale) and at a gentle foreground interval,
     * cancelling cleanly on pause/destroy without ever blocking loaded UI.
     */
    public static final class AutoSyncController {
        public static final long DEFAULT_MIN_RESUME_INTERVAL_MS = 60_000L;
        public static final long DEFAULT_PERIODIC_INTERVAL_MS = 120_000L;

        private final long minResumeIntervalMs;
        private final long periodicIntervalMs;
        private final Runnable syncAction;
        private boolean resumed;
        private boolean destroyed;
        private boolean hasSyncedOnce;
        private long lastSyncAtMs;

        private final Runnable periodicTask = new Runnable() {
            @Override
            public void run() {
                if (destroyed || !resumed) {
                    return;
                }
                lastSyncAtMs = System.currentTimeMillis();
                syncAction.run();
                scheduleNext();
            }
        };

        public AutoSyncController(@NonNull Runnable syncAction) {
            this(syncAction, DEFAULT_MIN_RESUME_INTERVAL_MS, DEFAULT_PERIODIC_INTERVAL_MS);
        }

        public AutoSyncController(@NonNull Runnable syncAction, long minResumeIntervalMs, long periodicIntervalMs) {
            this.syncAction = syncAction;
            this.minResumeIntervalMs = minResumeIntervalMs;
            this.periodicIntervalMs = periodicIntervalMs;
        }

        public void markSynced() {
            hasSyncedOnce = true;
            lastSyncAtMs = System.currentTimeMillis();
        }

        public void onResume() {
            if (destroyed) {
                return;
            }
            resumed = true;
            long now = System.currentTimeMillis();
            if (hasSyncedOnce && (now - lastSyncAtMs) >= minResumeIntervalMs) {
                lastSyncAtMs = now;
                syncAction.run();
            }
            scheduleNext();
        }

        public void onPause() {
            resumed = false;
            AndroidUtilities.cancelRunOnUIThread(periodicTask);
        }

        public void destroy() {
            destroyed = true;
            resumed = false;
            AndroidUtilities.cancelRunOnUIThread(periodicTask);
        }

        private void scheduleNext() {
            AndroidUtilities.cancelRunOnUIThread(periodicTask);
            if (!destroyed && resumed && periodicIntervalMs > 0) {
                AndroidUtilities.runOnUIThread(periodicTask, periodicIntervalMs);
            }
        }
    }

    public static void bindStudentAvatar(
            @NonNull BackupImageView avatarView,
            @NonNull AvatarDrawable avatarDrawable,
            @NonNull EveAdminModels.AdminStudentItem student,
            int sizeDp) {
        EveAdminAvatarChrome.bindStudentAvatar(avatarView, avatarDrawable, student, sizeDp);
    }

    public static boolean isBlankWhiteBitmap(@Nullable Bitmap bmp) {
        return EveAdminAvatarChrome.isBlankWhiteBitmap(bmp);
    }

    public static void installAvatarFallbackDelegate(
            @NonNull org.telegram.messenger.ImageReceiver imageReceiver,
            @NonNull AvatarDrawable fallbackDrawable,
            @NonNull BooleanSupplier stillValid) {
        EveAdminAvatarChrome.installAvatarFallbackDelegate(imageReceiver, fallbackDrawable, stillValid);
    }

    public static void bindExamAvatar(
            @NonNull BackupImageView avatarView,
            @NonNull AvatarDrawable avatarDrawable,
            @Nullable String examId,
            @Nullable String examName,
            @Nullable String avatarUrl,
            @Nullable String avatarEmoji,
            int avatarColor,
            int sizeDp,
            @Nullable Theme.ResourcesProvider resourcesProvider) {
        EveAdminAvatarChrome.bindExamAvatar(avatarView, avatarDrawable, examId, examName, avatarUrl, avatarEmoji, avatarColor, sizeDp, resourcesProvider);
    }

    public static void bindAvatar(
            @NonNull BackupImageView avatarView,
            @NonNull AvatarDrawable avatarDrawable,
            @Nullable String seedKey,
            @Nullable String displayName,
            @Nullable String photoUrl,
            int sizeDp) {
        EveAdminAvatarChrome.bindAvatar(avatarView, avatarDrawable, seedKey, displayName, photoUrl, sizeDp);
    }

    public static String formatDateTime(long epochMs) {
        return EveAdminFormatting.formatDateTime(epochMs);
    }

    public static String formatDate(long epochMs) {
        return EveAdminFormatting.formatDate(epochMs);
    }

    public static String formatActionTitle(String rawType) {
        return EveAdminFormatting.formatActionTitle(rawType);
    }

    /**
     * Reusable Telegram-native 44dp circular avatar list row for user/subscriber/admin directories.
     */
    public static final class AvatarRowCell extends FrameLayout implements Theme.Colorable {

        public static final int BADGE_NEUTRAL = 0;
        public static final int BADGE_RED = 1;
        public static final int BADGE_GREEN = 2;
        public static final int BADGE_PURPLE = 3;
        public static final int BADGE_BLUE = 4;
        public static final int BADGE_ORANGE = 5;

        private final Theme.ResourcesProvider resourcesProvider;
        private final AvatarDrawable avatarDrawable;
        private final BackupImageView avatarView;
        private final View onlineDotOuter;
        private final View onlineDotInner;
        private final AnimatedEmojiSpan.TextViewEmojis avatarEmojiView;
        private final AnimatedEmojiSpan.TextViewEmojis titleView;
        private final AnimatedEmojiSpan.TextViewEmojis subtitleView;
        private final TextView secondaryBadgeView;
        private final TextView badgeView;
        private int badgeStyle = BADGE_NEUTRAL;
        private int secondaryBadgeStyle = BADGE_NEUTRAL;
        private boolean selectedHighlight = false;

        public AvatarRowCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.resourcesProvider = resourcesProvider;
            setMinimumHeight(dp(64));

            avatarDrawable = new AvatarDrawable();
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(22));

            FrameLayout avatarFrame = new FrameLayout(context);
            avatarFrame.addView(avatarView, LayoutHelper.createFrame(44, 44, Gravity.CENTER));
            avatarEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            avatarEmojiView.setCacheType(org.telegram.ui.Components.AnimatedEmojiDrawable.CACHE_TYPE_AVATAR_CONSTRUCTOR_PREVIEW2);
            avatarEmojiView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24);
            avatarEmojiView.setGravity(Gravity.CENTER);
            avatarEmojiView.setVisibility(View.GONE);
            avatarFrame.addView(avatarEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

            onlineDotOuter = new View(context);
            onlineDotOuter.setVisibility(View.GONE);
            avatarFrame.addView(onlineDotOuter, LayoutHelper.createFrame(13, 13, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 0, 0));

            onlineDotInner = new View(context);
            onlineDotInner.setVisibility(View.GONE);
            avatarFrame.addView(onlineDotInner, LayoutHelper.createFrame(9, 9, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 2, 2));

            LinearLayout textColumn = new LinearLayout(context);
            textColumn.setOrientation(LinearLayout.VERTICAL);

            titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            textColumn.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subtitleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            subtitleView.setSingleLine(false);
            subtitleView.setMaxLines(3);
            subtitleView.setEllipsize(TextUtils.TruncateAt.END);
            subtitleView.setLineSpacing(dp(1.5f), 1f);
            textColumn.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            secondaryBadgeView = new TextView(context);
            secondaryBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            secondaryBadgeView.setTypeface(AndroidUtilities.bold());
            secondaryBadgeView.setSingleLine(true);
            secondaryBadgeView.setPadding(dp(7), dp(3), dp(7), dp(3));
            secondaryBadgeView.setVisibility(View.GONE);

            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            badgeView.setTypeface(AndroidUtilities.bold());
            badgeView.setSingleLine(true);
            badgeView.setPadding(dp(8), dp(3), dp(8), dp(3));

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            if (LocaleController.isRTL) {
                row.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 14, 0, 6, 0));
                row.addView(secondaryBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
                row.addView(textColumn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 12, 0, 12, 0));
                row.addView(avatarFrame, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));
            } else {
                row.addView(avatarFrame, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 16, 0, 12, 0));
                row.addView(textColumn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
                row.addView(secondaryBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
                row.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));
            }

            addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 10, 0, 10));
            updateColors();
        }

        public void bind(String seed, CharSequence title, CharSequence subtitle, String photoUrl, CharSequence badge, int style) {
            bind(seed, title, subtitle, photoUrl, "", -1, badge, style);
        }

        public void bind(String seed, CharSequence title, CharSequence subtitle, String photoUrl, String emoji, int avatarColor, CharSequence badge, int style) {
            bind(seed, title, subtitle, photoUrl, emoji, avatarColor, badge, style, false);
        }

        public void bind(String seed, CharSequence title, CharSequence subtitle, String photoUrl, String emoji, int avatarColor, CharSequence badge, int style, boolean transparentVisual) {
            bind(seed, title, subtitle, photoUrl, emoji, avatarColor, badge, style, transparentVisual, false, false);
        }

        public void bind(String seed, CharSequence title, CharSequence subtitle, String photoUrl, String emoji, int avatarColor, CharSequence badge, int style, boolean transparentVisual, boolean isOnline, boolean selected) {
            bind(seed, title, subtitle, photoUrl, emoji, avatarColor, badge, style, null, BADGE_NEUTRAL, transparentVisual, isOnline, selected);
        }

        public void bind(String seed, CharSequence title, CharSequence subtitle, String photoUrl, String emoji, int avatarColor, CharSequence badge, int style, CharSequence secondaryBadge, int secondaryStyle, boolean transparentVisual, boolean isOnline, boolean selected) {
            this.badgeStyle = style;
            this.secondaryBadgeStyle = secondaryStyle;
            this.selectedHighlight = selected;
            int vis = isOnline ? View.VISIBLE : View.GONE;
            onlineDotOuter.setVisibility(vis);
            onlineDotInner.setVisibility(vis);
            String cleanEmoji = emoji != null ? emoji.trim() : "";
            boolean isAnimDesc = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(cleanEmoji) != null;
            boolean isInlineEmojiIcon = TextUtils.isEmpty(photoUrl) && !isAnimDesc && !cleanEmoji.isEmpty()
                    && (EveAnimatedEmojiHelper.TAG_PATTERN.matcher(cleanEmoji).find()
                            || EveAnimatedEmojiHelper.countStandaloneEmojis(cleanEmoji) > 0);
            if (transparentVisual && TextUtils.isEmpty(photoUrl) && isAnimDesc) {
                avatarEmojiView.setVisibility(View.GONE);
                avatarEmojiView.setText("");
                if (!EveAdminAvatarChrome.bindTransparentAnimatedVisual(avatarView, seed, cleanEmoji, 44, resourcesProvider)) {
                    EveAdminAvatarChrome.detachAnimatedVisual(avatarView);
                    avatarView.setImageDrawable(null);
                    avatarEmojiView.setVisibility(View.VISIBLE);
                    EveAnimatedEmojiHelper.bindText(avatarEmojiView, cleanEmoji);
                }
            } else if (isInlineEmojiIcon) {
                EveAdminAvatarChrome.detachAnimatedVisual(avatarView);
                if (transparentVisual) {
                    avatarView.setRoundRadius(0);
                    avatarView.setClipToOutline(false);
                    avatarView.setImageDrawable(null);
                } else {
                    avatarDrawable.setAlpha(255);
                    avatarDrawable.setInfo(seed != null ? seed.hashCode() : 0L, "", "");
                    int circleBg = Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider), 0.12f);
                    avatarDrawable.setColor(circleBg, circleBg);
                    avatarView.setRoundRadius(dp(22));
                    avatarView.setImageDrawable(avatarDrawable);
                }
                avatarEmojiView.setVisibility(View.VISIBLE);
                EveAnimatedEmojiHelper.bindText(avatarEmojiView, cleanEmoji);
            } else {
                avatarEmojiView.setVisibility(View.GONE);
                avatarEmojiView.setText("");
                if (!cleanEmoji.isEmpty() || avatarColor >= 0) {
                    bindExamAvatar(avatarView, avatarDrawable, seed, title != null ? title.toString() : "", photoUrl, cleanEmoji, avatarColor, 44, resourcesProvider);
                } else {
                    bindAvatar(avatarView, avatarDrawable, seed, title != null ? title.toString() : "", photoUrl, 44);
                }
            }
            EveAnimatedEmojiHelper.bindText(titleView, title != null ? title.toString() : "");
            subtitleView.setVisibility(TextUtils.isEmpty(subtitle) ? View.GONE : View.VISIBLE);
            EveAnimatedEmojiHelper.bindText(subtitleView, subtitle != null ? subtitle.toString() : "");
            secondaryBadgeView.setVisibility(TextUtils.isEmpty(secondaryBadge) ? View.GONE : View.VISIBLE);
            secondaryBadgeView.setText(secondaryBadge);
            badgeView.setVisibility(TextUtils.isEmpty(badge) ? View.GONE : View.VISIBLE);
            badgeView.setText(badge);
            updateColors();
        }

        private int resolveBadgeColor(int style) {
            if (style == BADGE_RED) {
                return Theme.getColor(Theme.key_text_RedRegular, resourcesProvider);
            } else if (style == BADGE_GREEN) {
                return Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, resourcesProvider);
            } else if (style == BADGE_PURPLE) {
                return Theme.getColor(Theme.key_color_purple, resourcesProvider);
            } else if (style == BADGE_BLUE) {
                return Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider);
            } else if (style == BADGE_ORANGE) {
                return Theme.getColor(Theme.key_color_orange, resourcesProvider);
            }
            return Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider);
        }

        @Override
        public void updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider));
            int ringBg = Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider);
            int green = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText, resourcesProvider);
            onlineDotOuter.setBackground(Theme.createCircleDrawable(dp(13), ringBg));
            onlineDotInner.setBackground(Theme.createCircleDrawable(dp(9), green));
            if (selectedHighlight) {
                setBackgroundColor(Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider), 0.10f));
            } else {
                setBackgroundColor(ringBg);
            }
            int badgeColor = resolveBadgeColor(badgeStyle);
            badgeView.setTextColor(badgeColor);
            badgeView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(badgeColor, 0.12f)));
            int secColor = resolveBadgeColor(secondaryBadgeStyle);
            secondaryBadgeView.setTextColor(secColor);
            secondaryBadgeView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(secColor, 0.12f)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_text_RedRegular);
            colors.add(Theme.key_windowBackgroundWhiteGreenText);
            colors.add(Theme.key_color_purple);
            colors.add(Theme.key_windowBackgroundWhiteBlueText);
            colors.add(Theme.key_color_orange);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(
                    MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            if (getMeasuredHeight() < dp(64)) {
                setMeasuredDimension(getMeasuredWidth(), dp(64));
            }
        }

        public static final class Payload {
            public final String seed;
            public final String title;
            public final String subtitle;
            public final String photoUrl;
            public final String emoji;
            public final int avatarColor;
            public final String badge;
            public final int badgeStyle;
            public final String secondaryBadge;
            public final int secondaryBadgeStyle;
            public final boolean transparentVisual;
            public final boolean isOnline;
            public final boolean selected;

            public Payload(String seed, String title, String subtitle, String photoUrl, String badge, int badgeStyle) {
                this(seed, title, subtitle, photoUrl, "", -1, badge, badgeStyle, "", BADGE_NEUTRAL, false, false, false);
            }

            public Payload(String seed, String title, String subtitle, String photoUrl, String badge, int badgeStyle, boolean isOnline, boolean selected) {
                this(seed, title, subtitle, photoUrl, "", -1, badge, badgeStyle, "", BADGE_NEUTRAL, false, isOnline, selected);
            }

            public Payload(String seed, String title, String subtitle, String photoUrl, String emoji, int avatarColor, String badge, int badgeStyle) {
                this(seed, title, subtitle, photoUrl, emoji, avatarColor, badge, badgeStyle, "", BADGE_NEUTRAL, false, false, false);
            }

            public Payload(String seed, String title, String subtitle, String photoUrl, String emoji, int avatarColor, String badge, int badgeStyle, String secondaryBadge, int secondaryBadgeStyle) {
                this(seed, title, subtitle, photoUrl, emoji, avatarColor, badge, badgeStyle, secondaryBadge, secondaryBadgeStyle, false, false, false);
            }

            public Payload(String seed, String title, String subtitle, String photoUrl, String emoji, int avatarColor, String badge, int badgeStyle, boolean transparentVisual) {
                this(seed, title, subtitle, photoUrl, emoji, avatarColor, badge, badgeStyle, "", BADGE_NEUTRAL, transparentVisual, false, false);
            }

            public Payload(String seed, String title, String subtitle, String photoUrl, String emoji, int avatarColor, String badge, int badgeStyle, boolean transparentVisual, boolean isOnline, boolean selected) {
                this(seed, title, subtitle, photoUrl, emoji, avatarColor, badge, badgeStyle, "", BADGE_NEUTRAL, transparentVisual, isOnline, selected);
            }

            public Payload(String seed, String title, String subtitle, String photoUrl, String emoji, int avatarColor, String badge, int badgeStyle, String secondaryBadge, int secondaryBadgeStyle, boolean transparentVisual, boolean isOnline, boolean selected) {
                this.seed = seed != null ? seed : "";
                this.title = title != null ? title : "";
                this.subtitle = subtitle != null ? subtitle : "";
                this.photoUrl = photoUrl != null ? photoUrl : "";
                this.emoji = emoji != null ? emoji : "";
                this.avatarColor = avatarColor;
                this.badge = badge != null ? badge : "";
                this.badgeStyle = badgeStyle;
                this.secondaryBadge = secondaryBadge != null ? secondaryBadge : "";
                this.secondaryBadgeStyle = secondaryBadgeStyle;
                this.transparentVisual = transparentVisual;
                this.isOnline = isOnline;
                this.selected = selected;
            }
        }

        public static final class Factory extends UItem.UItemFactory<AvatarRowCell> {
            static {
                setup(new Factory());
            }

            @Override
            public AvatarRowCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new AvatarRowCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                if (item.object2 instanceof Payload) {
                    Payload p = (Payload) item.object2;
                    ((AvatarRowCell) view).bind(p.seed, p.title, p.subtitle, p.photoUrl, p.emoji, p.avatarColor, p.badge, p.badgeStyle, p.secondaryBadge, p.secondaryBadgeStyle, p.transparentVisual, p.isOnline, p.selected);
                }
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                if (a.object2 instanceof Payload && b.object2 instanceof Payload) {
                    return TextUtils.equals(((Payload) a.object2).seed, ((Payload) b.object2).seed) && a.id == b.id;
                }
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                if (a.object2 instanceof Payload && b.object2 instanceof Payload) {
                    Payload pa = (Payload) a.object2;
                    Payload pb = (Payload) b.object2;
                    return pa.badgeStyle == pb.badgeStyle
                            && pa.avatarColor == pb.avatarColor
                            && pa.transparentVisual == pb.transparentVisual
                            && pa.isOnline == pb.isOnline
                            && pa.selected == pb.selected
                            && TextUtils.equals(pa.title, pb.title)
                            && TextUtils.equals(pa.subtitle, pb.subtitle)
                            && TextUtils.equals(pa.photoUrl, pb.photoUrl)
                            && TextUtils.equals(pa.emoji, pb.emoji)
                            && TextUtils.equals(pa.badge, pb.badge);
                }
                return Objects.equals(a.object2, b.object2);
            }

            public static UItem of(int id, Object tagObject, Payload payload) {
                UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.object = tagObject;
                item.object2 = payload;
                return item;
            }
        }
    }
}
