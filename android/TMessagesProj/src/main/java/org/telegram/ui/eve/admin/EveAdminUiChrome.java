package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.ActionBar.Theme;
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
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.VectorAvatarThumbDrawable;
import org.telegram.ui.SettingsActivity;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.glass.GlassEngine;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
        private final Theme.ResourcesProvider resourcesProvider;
        private StickerEmptyView emptyView;
        private int topInset;
        private int navigationBarHeight;

        private Chrome(
                SizeNotifierFrameLayout rootView,
                UniversalRecyclerView listView,
                View actionBarFadeView,
                Theme.ResourcesProvider resourcesProvider) {
            this.rootView = rootView;
            this.listView = listView;
            this.actionBarFadeView = actionBarFadeView;
            this.resourcesProvider = resourcesProvider;
        }

        private StickerEmptyView ensureEmptyView(int stickerType) {
            if (emptyView == null) {
                emptyView = new StickerEmptyView(rootView.getContext(), null, stickerType, resourcesProvider);
                emptyView.setVisibility(View.GONE);
                emptyView.setPadding(0, topInset + ActionBar.getCurrentActionBarHeight(), 0, navigationBarHeight);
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
            view.showProgress(false, false);
            if (view.getVisibility() != View.VISIBLE) {
                view.setVisibility(View.VISIBLE, false);
            }
            if (listView.getVisibility() != View.GONE) {
                listView.setVisibility(View.GONE);
            }
        }

        public void hideEmptyState() {
            if (emptyView != null && emptyView.getVisibility() != View.GONE) {
                emptyView.setVisibility(View.GONE, false);
            }
            if (listView.getVisibility() != View.VISIBLE) {
                listView.setVisibility(View.VISIBLE);
            }
        }

        public void syncInsets(int top, int bottom) {
            this.topInset = top;
            this.navigationBarHeight = bottom;
            if (emptyView != null) {
                emptyView.setPadding(0, top + ActionBar.getCurrentActionBarHeight(), 0, bottom);
            }
        }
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

        final Chrome[] holder = new Chrome[1];
        final UniversalRecyclerView listView = new UniversalRecyclerView(fragment, fillItems, onClick, onLongClick);
        if (useSectionCards) {
            listView.setCaptureSectionsDecoratorAllowed(true);
            if (listView.adapter != null) {
                listView.adapter.setApplyBackground(false);
            }
            listView.setSections();
            listView.setSectionsDrawBackground(true);
            if (useCardInsetDividers) {
                listView.addItemDecoration(new CardInsetDividerDecoration(resourcesProvider));
            }
        } else {
            listView.setCaptureSectionsDecoratorAllowed(false);
            if (listView.adapter != null) {
                listView.adapter.setApplyBackground(true);
            }
            listView.addItemDecoration(new EdgeListDividerDecoration(resourcesProvider));
        }
        BaseFragmentSimpleGlass.setListViewParams(listView, 0, 0, horizontalPadTop, 0);
        listView.setClipToPadding(false);

        final View actionBarFadeView = new View(context);
        if (simpleGlass != null) {
            actionBarFadeView.setBackground(simpleGlass.createActionBarFadeDrawable(actionBarFadeView));
        }

        final EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout contentView = new EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout(context) {
            @Override
            protected boolean isActionBarChild(@NonNull View child) {
                return child == simpleActionBar || child == actionBarFadeView;
            }

            @Override
            protected void dispatchDraw(Canvas canvas) {
                super.dispatchDraw(canvas);
                if (glassEngine != null) {
                    glassEngine.invalidate();
                }
                if (holder[0] != null && holder[0].navigationBarHeight > 0) {
                    AndroidUtilities.drawNavigationBarProtection(
                            canvas, this,
                            Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider),
                            holder[0].navigationBarHeight);
                }
            }

            @Override
            public void updateColors() {
                try {
                    super.updateColors();
                    setBackgroundColor(Theme.getColor(bgColorKey, resourcesProvider));
                    if (simpleActionBar != null) {
                        simpleActionBar.updateColors();
                    }
                    listView.invalidate();
                    if (onUpdateColors != null) {
                        onUpdateColors.run();
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        };
        contentView.setBackgroundColor(Theme.getColor(bgColorKey, resourcesProvider));

        contentView.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.FILL));
        contentView.addView(actionBarFadeView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.TOP));

        if (simpleActionBar != null) {
            simpleActionBar.setBackButtonImage(R.drawable.ic_ab_back);
            if (title instanceof String) {
                simpleActionBar.setTitle(EveAnimatedEmojiHelper.decode((String) title, simpleActionBar.getTitleFontMetricsInt()));
            } else {
                simpleActionBar.setTitle(title);
            }
            if (subtitle instanceof String) {
                simpleActionBar.setSubtitle(EveAnimatedEmojiHelper.decode((String) subtitle, null));
            } else if (subtitle != null) {
                simpleActionBar.setSubtitle(subtitle);
            }
            simpleActionBar.setBackground(null);
            if (menuClick != null) {
                simpleActionBar.setActionBarMenuOnItemClick(menuClick);
            }
            AndroidUtilities.removeFromParent(simpleActionBar);
            contentView.addView(simpleActionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP));
        }

        final Chrome chrome = new Chrome(contentView, listView, actionBarFadeView, resourcesProvider);
        holder[0] = chrome;

        updateActionBarFadeHeight(actionBarFadeView, AndroidUtilities.statusBarHeight);
        ViewCompat.setOnApplyWindowInsetsListener(contentView, (v, insets) -> {
            final Insets systemInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);
            chrome.syncInsets(systemInsets.top, systemInsets.bottom);
            updateActionBarFadeHeight(actionBarFadeView, systemInsets.top);
            BaseFragmentSimpleGlass.setListViewParams(listView, systemInsets.top, systemInsets.bottom, horizontalPadTop, 0);
            return WindowInsetsCompat.CONSUMED;
        });

        return chrome;
    }

    public static void addTopSpace(ArrayList<UItem> items) {
        items.add(UItem.asSpace(ActionBar.getCurrentActionBarHeight()));
    }

    public static void updateActionBarFadeHeight(@Nullable View actionBarFadeView, int insetTop) {
        if (actionBarFadeView == null) {
            return;
        }
        int height = insetTop + ActionBar.getCurrentActionBarHeight();
        ViewGroup.LayoutParams params = actionBarFadeView.getLayoutParams();
        if (params != null && params.height != height) {
            params.height = height;
            actionBarFadeView.setLayoutParams(params);
        }
    }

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
            container.setBackground(Theme.createSelectorDrawable(
                    Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp), 0.12f), 2));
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
        container.setPadding(dp(6), dp(3), dp(8), dp(3));

        AvatarDrawable avatarDrawable = new AvatarDrawable();
        BackupImageView avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(dp(18));
        container.addView(avatarView, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleRow = new LinearLayout(context);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        AnimatedEmojiSpan.TextViewEmojis titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16.5f);
        titleView.setTypeface(AndroidUtilities.bold());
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

        textCol.addView(titleRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subtitleView = new TextView(context);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setVisibility(View.GONE);
        textCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

        container.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));
        simpleActionBar.addView(
                container,
                LayoutHelper.createFrame(
                        LayoutHelper.MATCH_PARENT,
                        44,
                        Gravity.LEFT | Gravity.TOP,
                        56, 0, Math.max(12, rightMarginDp), 0));

        AvatarHeaderHandle handle = new AvatarHeaderHandle(container, avatarView, avatarDrawable, titleView, verifiedBadgeView, subtitleView, rp);
        handle.updateColors();
        return handle;
    }

    public static View createVerifiedBadgeView(@NonNull Context context, @Nullable Theme.ResourcesProvider rp) {
        return new View(context) {
            private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

            {
                checkPaint.setStyle(Paint.Style.STROKE);
                checkPaint.setStrokeCap(Paint.Cap.ROUND);
                checkPaint.setStrokeJoin(Paint.Join.ROUND);
            }

            @Override
            protected void onDraw(@NonNull Canvas canvas) {
                int w = getWidth();
                int h = getHeight();
                if (w <= 0 || h <= 0) {
                    return;
                }
                if (Theme.dialogs_verifiedDrawable != null && Theme.dialogs_verifiedCheckDrawable != null) {
                    int dw = Theme.dialogs_verifiedDrawable.getIntrinsicWidth();
                    int dh = Theme.dialogs_verifiedDrawable.getIntrinsicHeight();
                    if (dw > 0 && dh > 0) {
                        int left = (w - dw) / 2;
                        int top = (h - dh) / 2;
                        Theme.dialogs_verifiedDrawable.setBounds(left, top, left + dw, top + dh);
                        Theme.dialogs_verifiedDrawable.draw(canvas);
                        Theme.dialogs_verifiedCheckDrawable.setBounds(left, top, left + dw, top + dh);
                        Theme.dialogs_verifiedCheckDrawable.draw(canvas);
                        return;
                    }
                }
                int badgeBg = Theme.getColor(Theme.key_chats_verifiedBackground, rp);
                int badgeFg = Theme.getColor(Theme.key_chats_verifiedCheck, rp);
                if (badgeBg == 0) badgeBg = 0xFF3390EC;
                if (badgeFg == 0) badgeFg = 0xFFFFFFFF;
                bgPaint.setColor(badgeBg);
                checkPaint.setColor(badgeFg);
                checkPaint.setStrokeWidth(dp(1.6f));
                float cx = w / 2f;
                float cy = h / 2f;
                float r = Math.min(cx, cy) - dp(0.5f);
                canvas.drawCircle(cx, cy, r, bgPaint);
                canvas.drawLine(cx - r * 0.40f, cy + r * 0.04f, cx - r * 0.08f, cy + r * 0.36f, checkPaint);
                canvas.drawLine(cx - r * 0.08f, cy + r * 0.36f, cx + r * 0.42f, cy - r * 0.28f, checkPaint);
            }
        };
    }

    private static final class EdgeListDividerDecoration extends RecyclerView.ItemDecoration {
        private final Theme.ResourcesProvider resourcesProvider;

        EdgeListDividerDecoration(@Nullable Theme.ResourcesProvider resourcesProvider) {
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

    private static final LruCache<String, Bitmap> AVATAR_CACHE = new LruCache<>(64);
    private static final ExecutorService AVATAR_EXECUTOR = Executors.newFixedThreadPool(2);

    public static void bindStudentAvatar(
            @NonNull BackupImageView avatarView,
            @NonNull AvatarDrawable avatarDrawable,
            @NonNull EveAdminModels.AdminStudentItem student,
            int sizeDp) {
        bindAvatar(avatarView, avatarDrawable, student.id, student.displayName, student.photoUrl, sizeDp);
    }

    private static final java.util.WeakHashMap<BackupImageView, View.OnAttachStateChangeListener> EXAM_AVATAR_ATTACH_LISTENERS =
            new java.util.WeakHashMap<>();

    private static boolean isLoadableAvatarUrl(@Nullable String url) {
        if (url == null || url.trim().isEmpty()) {
            return false;
        }
        String lower = url.trim().toLowerCase(java.util.Locale.US);
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return true;
        }
        try {
            java.io.File f = new java.io.File(url.trim());
            return f.exists() && f.length() > 0;
        } catch (Throwable ignored) {
            // Invalid local file URI syntax safely treats avatar path as unrenderable.
            return false;
        }
    }

    public static boolean isBlankWhiteBitmap(@Nullable Bitmap bmp) {
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() <= 1 || bmp.getHeight() <= 1) {
            return true;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int steps = 5;
        for (int yi = 0; yi < steps; yi++) {
            int y = Math.min(h - 1, Math.max(0, (h * (yi * 2 + 1)) / (steps * 2)));
            for (int xi = 0; xi < steps; xi++) {
                int x = Math.min(w - 1, Math.max(0, (w * (xi * 2 + 1)) / (steps * 2)));
                int px = bmp.getPixel(x, y);
                int a = (px >>> 24) & 0xFF;
                int r = (px >>> 16) & 0xFF;
                int g = (px >>> 8) & 0xFF;
                int b = px & 0xFF;
                if (a < 245 || r < 248 || g < 248 || b < 248) {
                    return false;
                }
            }
        }
        return true;
    }

    public static void installAvatarFallbackDelegate(
            @NonNull org.telegram.messenger.ImageReceiver imageReceiver,
            @NonNull AvatarDrawable fallbackDrawable,
            @NonNull java.util.function.BooleanSupplier stillValid) {
        imageReceiver.setDelegate((ir, set, thumb, memCache) -> {
            if (thumb) {
                return;
            }
            if (!stillValid.getAsBoolean()) {
                return;
            }
            Bitmap bmp = ir.getBitmap();
            boolean shouldFallback = !set || isBlankWhiteBitmap(bmp);
            if (shouldFallback) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!stillValid.getAsBoolean()) {
                        return;
                    }
                    ir.setDelegate(null);
                    fallbackDrawable.setAlpha(255);
                    ir.setImageBitmap(fallbackDrawable);
                    ir.invalidate();
                });
            }
        });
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
        String name = !TextUtils.isEmpty(examName) ? EveAnimatedEmojiHelper.stripMarkupToPlainText(examName.trim()) : "Exam";
        if (name.trim().isEmpty()) {
            name = "Exam";
        }
        String effectiveSeed = !TextUtils.isEmpty(examId) ? examId : name;
        long seedHash = effectiveSeed.hashCode();
        String emoji = avatarEmoji != null ? avatarEmoji.trim() : "";
        int roundRadiusPx = dp(sizeDp / 2f);
        avatarView.setRoundRadius(roundRadiusPx);
        avatarView.getImageReceiver().setInvalidateAll(true);
        avatarView.getImageReceiver().setUseRoundForThumbDrawable(true);
        avatarView.getImageReceiver().setDelegate(null);
        String resolvedUrl = EveBackendClient.resolveMediaUrl(avatarUrl);
        final String tag = effectiveSeed + "|" + resolvedUrl + "|" + emoji + "|" + avatarColor;
        avatarView.setTag(tag);

        View.OnAttachStateChangeListener prevListener = EXAM_AVATAR_ATTACH_LISTENERS.remove(avatarView);
        if (prevListener != null) {
            avatarView.removeOnAttachStateChangeListener(prevListener);
        }

        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(emoji);
        TLRPC.VideoSize animMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(animSpec);
        if (animMarkup != null && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            VectorAvatarThumbDrawable vectorDrawable = new VectorAvatarThumbDrawable(animMarkup, true, VectorAvatarThumbDrawable.TYPE_PROFILE);
            vectorDrawable.setRoundRadius(roundRadiusPx);
            avatarView.getImageReceiver().setAllowStartAnimation(true);
            avatarView.getImageReceiver().setAllowStartLottieAnimation(true);
            avatarView.getImageReceiver().setAutoRepeat(1);
            vectorDrawable.setParent(avatarView.getImageReceiver());
            avatarView.setImageDrawable(vectorDrawable);
            android.graphics.drawable.Drawable activeThumb = avatarView.getImageReceiver().getStaticThumb();
            VectorAvatarThumbDrawable activeVector = activeThumb instanceof VectorAvatarThumbDrawable
                    ? (VectorAvatarThumbDrawable) activeThumb
                    : vectorDrawable;
            activeVector.setParent(avatarView.getImageReceiver());
            View.OnAttachStateChangeListener attachListener = new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View v) {
                    activeVector.setParent(avatarView.getImageReceiver());
                    avatarView.getImageReceiver().onAttachedToWindow();
                    activeVector.onAttachedToWindow(avatarView.getImageReceiver());
                    avatarView.invalidate();
                }

                @Override
                public void onViewDetachedFromWindow(@NonNull View v) {
                    activeVector.onDetachedFromWindow(avatarView.getImageReceiver());
                }
            };
            EXAM_AVATAR_ATTACH_LISTENERS.put(avatarView, attachListener);
            avatarView.addOnAttachStateChangeListener(attachListener);
            if (avatarView.isAttachedToWindow()) {
                avatarView.getImageReceiver().onAttachedToWindow();
                activeVector.onAttachedToWindow(avatarView.getImageReceiver());
                avatarView.invalidate();
            }
            return;
        }

        avatarDrawable.setAlpha(255);
        if (!emoji.isEmpty() && animMarkup == null) {
            avatarDrawable.setInfo(seedHash, name, null, emoji);
        } else {
            String[] parts = name.split("\\s+", 2);
            String first = parts.length > 0 && !parts[0].isEmpty() ? parts[0] : "E";
            String last = parts.length > 1 ? parts[1] : "";
            avatarDrawable.setInfo(seedHash, first, last);
        }
        if (avatarColor >= 0 && avatarColor < Theme.keys_avatar_background.length) {
            avatarDrawable.setColor(
                    Theme.getColor(Theme.keys_avatar_background[avatarColor], resourcesProvider),
                    Theme.getColor(Theme.keys_avatar_background2[avatarColor], resourcesProvider)
            );
        }
        if (isLoadableAvatarUrl(resolvedUrl)) {
            installAvatarFallbackDelegate(avatarView.getImageReceiver(), avatarDrawable, () -> Objects.equals(avatarView.getTag(), tag));
            avatarView.setImage(ImageLocation.getForPath(resolvedUrl), "100_100", avatarDrawable, null);
        } else {
            avatarView.setImageDrawable(avatarDrawable);
        }
    }

    public static void bindAvatar(
            @NonNull BackupImageView avatarView,
            @NonNull AvatarDrawable avatarDrawable,
            @Nullable String seedKey,
            @Nullable String displayName,
            @Nullable String photoUrl,
            int sizeDp) {
        String name = !TextUtils.isEmpty(displayName) ? displayName : "User";
        String[] parts = name.trim().split("\\s+", 2);
        String first = parts.length > 0 ? parts[0] : "U";
        String last = parts.length > 1 ? parts[1] : "";
        String effectiveSeed = !TextUtils.isEmpty(seedKey) ? seedKey : name;
        long colorSeed = effectiveSeed.hashCode();
        avatarDrawable.setInfo(colorSeed, first, last);
        avatarView.setRoundRadius(dp(sizeDp / 2f));
        avatarView.setImageDrawable(avatarDrawable);

        String url = photoUrl != null ? photoUrl.trim() : "";
        String tag = effectiveSeed + "|" + url;
        avatarView.setTag(tag);

        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            return;
        }
        Bitmap cached = AVATAR_CACHE.get(url);
        if (cached != null && !cached.isRecycled()) {
            avatarView.setImageBitmap(cached);
            return;
        }
        AVATAR_EXECUTOR.execute(() -> {
            Bitmap loaded = fetchBitmap(url);
            if (loaded != null && !isBlankWhiteBitmap(loaded)) {
                AVATAR_CACHE.put(url, loaded);
                AndroidUtilities.runOnUIThread(() -> {
                    if (Objects.equals(avatarView.getTag(), tag)) {
                        avatarView.setImageBitmap(loaded);
                    }
                });
            }
        });
    }

    @Nullable
    private static Bitmap fetchBitmap(String rawUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(rawUrl).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                try (InputStream is = conn.getInputStream()) {
                    return BitmapFactory.decodeStream(is);
                }
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminUiChrome", "fetchBitmap avatar decode failed", t);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return null;
    }

    public static String formatDateTime(long epochMs) {
        if (epochMs <= 0L) {
            return "Never";
        }
        return new SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US).format(new Date(epochMs));
    }

    public static String formatDate(long epochMs) {
        if (epochMs <= 0L) {
            return "-";
        }
        return new SimpleDateFormat("dd MMM yyyy", Locale.US).format(new Date(epochMs));
    }

    public static String formatActionTitle(String rawType) {
        if (rawType == null || rawType.trim().isEmpty()) {
            return "Admin Action";
        }
        String[] parts = rawType.trim().toLowerCase(Locale.US).split("_+");
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
        }
        return out.length() > 0 ? out.toString() : "Admin Action";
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

        private final Theme.ResourcesProvider resourcesProvider;
        private final AvatarDrawable avatarDrawable;
        private final BackupImageView avatarView;
        private final AnimatedEmojiSpan.TextViewEmojis titleView;
        private final TextView subtitleView;
        private final TextView badgeView;
        private int badgeStyle = BADGE_NEUTRAL;

        public AvatarRowCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.resourcesProvider = resourcesProvider;

            avatarDrawable = new AvatarDrawable();
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(22));

            LinearLayout textColumn = new LinearLayout(context);
            textColumn.setOrientation(LinearLayout.VERTICAL);

            titleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            textColumn.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subtitleView = new TextView(context);
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            subtitleView.setSingleLine(true);
            subtitleView.setEllipsize(TextUtils.TruncateAt.END);
            textColumn.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            badgeView = new TextView(context);
            badgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            badgeView.setTypeface(AndroidUtilities.bold());
            badgeView.setSingleLine(true);
            badgeView.setPadding(dp(8), dp(3), dp(8), dp(3));

            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            if (LocaleController.isRTL) {
                row.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 14, 0, 8, 0));
                row.addView(textColumn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 12, 0, 12, 0));
                row.addView(avatarView, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));
            } else {
                row.addView(avatarView, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 16, 0, 12, 0));
                row.addView(textColumn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
                row.addView(badgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));
            }

            addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 10, 0, 10));
            updateColors();
        }

        public void bind(String seed, CharSequence title, CharSequence subtitle, String photoUrl, CharSequence badge, int style) {
            bind(seed, title, subtitle, photoUrl, "", -1, badge, style);
        }

        public void bind(String seed, CharSequence title, CharSequence subtitle, String photoUrl, String emoji, int avatarColor, CharSequence badge, int style) {
            this.badgeStyle = style;
            if (!TextUtils.isEmpty(emoji) || avatarColor >= 0) {
                bindExamAvatar(avatarView, avatarDrawable, seed, title != null ? title.toString() : "", photoUrl, emoji, avatarColor, 44, resourcesProvider);
            } else {
                bindAvatar(avatarView, avatarDrawable, seed, title != null ? title.toString() : "", photoUrl, 44);
            }
            EveAnimatedEmojiHelper.bindText(titleView, title != null ? title.toString() : "");
            subtitleView.setVisibility(TextUtils.isEmpty(subtitle) ? View.GONE : View.VISIBLE);
            subtitleView.setText(subtitle);
            badgeView.setVisibility(TextUtils.isEmpty(badge) ? View.GONE : View.VISIBLE);
            badgeView.setText(badge);
            updateColors();
        }

        @Override
        public void updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider));
            int badgeColor;
            if (badgeStyle == BADGE_RED) {
                badgeColor = Theme.getColor(Theme.key_text_RedRegular, resourcesProvider);
            } else if (badgeStyle == BADGE_GREEN) {
                badgeColor = 0xFF27B434;
            } else if (badgeStyle == BADGE_PURPLE) {
                badgeColor = 0xFF9F55DF;
            } else if (badgeStyle == BADGE_BLUE) {
                badgeColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, resourcesProvider);
            } else {
                badgeColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider);
            }
            badgeView.setTextColor(badgeColor);
            badgeView.setBackground(Theme.createRoundRectDrawable(dp(10), Theme.multAlpha(badgeColor, 0.12f)));
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_windowBackgroundWhiteBlackText);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
            colors.add(Theme.key_text_RedRegular);
            colors.add(Theme.key_windowBackgroundWhiteBlueText);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(
                    MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(dp(64), MeasureSpec.EXACTLY));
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

            public Payload(String seed, String title, String subtitle, String photoUrl, String badge, int badgeStyle) {
                this(seed, title, subtitle, photoUrl, "", -1, badge, badgeStyle);
            }

            public Payload(String seed, String title, String subtitle, String photoUrl, String emoji, int avatarColor, String badge, int badgeStyle) {
                this.seed = seed != null ? seed : "";
                this.title = title != null ? title : "";
                this.subtitle = subtitle != null ? subtitle : "";
                this.photoUrl = photoUrl != null ? photoUrl : "";
                this.emoji = emoji != null ? emoji : "";
                this.avatarColor = avatarColor;
                this.badge = badge != null ? badge : "";
                this.badgeStyle = badgeStyle;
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
                    ((AvatarRowCell) view).bind(p.seed, p.title, p.subtitle, p.photoUrl, p.emoji, p.avatarColor, p.badge, p.badgeStyle);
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
