package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.OvalShape;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DocumentObject;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.SvgHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.FireworksOverlay;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RLottieDrawable;
import org.telegram.ui.Components.SnowflakesEffect;
import org.telegram.ui.EmojiAnimationsOverlay;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.MainTabsActivity;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.storage.EveStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Manages the Startup Popup & transparent floating animated Sticker Wish overlay
 * with native Telegram FireworksOverlay / SnowflakesEffect and strict student safety guardrails.
 */
public final class EveBannerPopupController {

    private static final EveBannerPopupController INSTANCE = new EveBannerPopupController();

    private boolean shownThisSession = false;
    private boolean externalLaunchSession = false;
    @Nullable private Dialog activeDialog;
    @Nullable private EveBannerCardRenderer.CardHandle activeCard;
    @Nullable private BackupImageView activeWishStickerView;
    @Nullable private BackupImageView activeWishEffectView;
    @Nullable private FireworksOverlay activeFireworksOverlay;
    @Nullable private SnowOverlayView activeSnowOverlay;
    @Nullable private Runnable autoDismissRunnable;

    private static final class SnowOverlayView extends View {
        @Nullable private SnowflakesEffect snowflakesEffect;
        private boolean active = true;

        SnowOverlayView(@NonNull Context context) {
            super(context);
            try {
                snowflakesEffect = new SnowflakesEffect(1);
                snowflakesEffect.setForcedColor(Color.WHITE);
            } catch (Throwable ignored) {
                snowflakesEffect = null;
            }
            setClickable(false);
            setFocusable(false);
        }

        void stop() {
            active = false;
            snowflakesEffect = null;
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (active && snowflakesEffect != null) {
                snowflakesEffect.onDraw(this, canvas);
            }
        }
    }

    private EveBannerPopupController() {
    }

    public static EveBannerPopupController getInstance() {
        return INSTANCE;
    }

    public static boolean isExternalLaunchIntent(@Nullable Intent intent) {
        if (intent == null) {
            return false;
        }
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action)
                || Intent.ACTION_SEND.equals(action)
                || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            return true;
        }
        if (intent.getData() != null) {
            return true;
        }
        if (action != null && (action.startsWith("com.tmessages.openchat")
                || action.contains("push")
                || action.contains("notification"))) {
            return true;
        }
        Bundle extras = intent.getExtras();
        if (extras != null) {
            if (extras.containsKey("chatId")
                    || extras.containsKey("userId")
                    || extras.containsKey("encId")
                    || extras.containsKey("messageId")
                    || extras.containsKey("eve_notification")
                    || extras.containsKey("eve_deep_link")
                    || extras.containsKey("google.message_id")
                    || extras.containsKey("gcm.message_id")) {
                return true;
            }
        }
        return false;
    }

    public static boolean isHomeHostVisible(@Nullable BaseFragment top, @NonNull BaseFragment homeFragment) {
        if (top == null || top == homeFragment) {
            return true;
        }
        if (top instanceof MainTabsActivity) {
            BaseFragment visible = ((MainTabsActivity) top).getCurrentVisibleFragment();
            return visible == homeFragment;
        }
        return false;
    }

    public void markExternalLaunchSession() {
        this.externalLaunchSession = true;
    }

    public boolean isExternalLaunchSession() {
        return externalLaunchSession;
    }

    public boolean hasShownPopupThisSession() {
        return shownThisSession;
    }

    public void resetSessionForTest() {
        dismissIfActive();
        shownThisSession = false;
        externalLaunchSession = false;
    }

    @Nullable
    public static EveAdminModels.BannerItem selectHighestPriorityPopup(
            @Nullable List<EveAdminModels.BannerItem> candidates,
            long nowMs,
            @Nullable EveStorage storage) {
        return selectHighestPriorityPopup(candidates, nowMs, storage, getCachedStudentDob());
    }

    @Nullable
    public static EveAdminModels.BannerItem selectHighestPriorityPopup(
            @Nullable List<EveAdminModels.BannerItem> candidates,
            long nowMs,
            @Nullable EveStorage storage,
            @Nullable String studentDob) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        List<EveAdminModels.BannerItem> eligible = new ArrayList<>();
        for (EveAdminModels.BannerItem item : candidates) {
            if (item == null) continue;
            if (!EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(item.placement)) continue;
            if (item.isBirthdayWish()) {
                if (!EveBannerSessionTracker.isBirthdayWishEligibleForDevice(item, studentDob, nowMs, storage)) {
                    continue;
                }
            } else {
                if (!item.isEligibleNow(nowMs)) continue;
                if (!EveBannerSessionTracker.isBannerEligibleForDevice(item, nowMs, storage)) continue;
            }
            eligible.add(item);
        }
        if (eligible.isEmpty()) {
            return null;
        }
        Collections.sort(eligible, (a, b) -> {
            // Birthday wishes always take highest priority on the student's birthday.
            int bdayCmp = Boolean.compare(b.isBirthdayWish(), a.isBirthdayWish());
            if (bdayCmp != 0) return bdayCmp;
            int orderCmp = Integer.compare(a.sortOrder, b.sortOrder);
            if (orderCmp != 0) return orderCmp;
            String idA = a.id != null ? a.id : "";
            String idB = b.id != null ? b.id : "";
            return idA.compareTo(idB);
        });
        return eligible.get(0);
    }

    @Nullable
    private static EveUserProfile getCachedStudentProfile() {
        try {
            return EveAuthManager.getInstance().getCachedProfile();
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static String getCachedStudentDob() {
        EveUserProfile p = getCachedStudentProfile();
        return p != null ? p.dob : null;
    }

    public static boolean isAccessibilityScreenReaderActive(@Nullable Context context) {
        if (context == null) return false;
        try {
            AccessibilityManager am = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
            return am != null && am.isEnabled() && am.isTouchExplorationEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void maybeShowStartupPopup(
            @Nullable BaseFragment homeFragment,
            boolean homeLoaded,
            @Nullable List<EveAdminModels.BannerItem> candidates) {
        if (!homeLoaded || homeFragment == null || shownThisSession || externalLaunchSession) {
            return;
        }
        EveExamRepository repo = EveExamRepository.getInstance();
        if (repo.arePopupsDisabled()) {
            return;
        }
        if (EveTestPlayerFragment.hasActiveAttemptInProgress()) {
            return;
        }
        if (activeDialog != null && activeDialog.isShowing()) {
            return;
        }
        Activity activity = homeFragment.getParentActivity();
        if (activity == null || activity.isFinishing()) {
            return;
        }
        BaseFragment top = LaunchActivity.getSafeLastFragment();
        if (!isHomeHostVisible(top, homeFragment)) {
            return;
        }

        long nowMs = repo.getAuthoritativeNowMs();
        EveStorage storage = EveStorage.getInstance(UserConfig.selectedAccount);
        EveUserProfile profile = getCachedStudentProfile();
        EveAdminModels.BannerItem popup = selectHighestPriorityPopup(
                candidates,
                nowMs,
                storage,
                profile != null ? profile.dob : null);
        if (popup == null) {
            return;
        }

        shownThisSession = true;
        if (popup.isBirthdayWish()) {
            EveBannerSessionTracker.markBirthdayWishShown(popup, nowMs, storage);
        } else {
            EveBannerSessionTracker.markDeviceBannerShown(popup, nowMs, storage);
        }
        if (popup.isStickerWish()) {
            showFloatingWishDialog(homeFragment, activity, popup, profile);
        } else {
            showMediaPopupDialog(homeFragment, activity, popup);
        }
    }

    private void showFloatingWishDialog(
            @NonNull BaseFragment hostFragment,
            @NonNull Activity activity,
            @NonNull EveAdminModels.BannerItem popup,
            @Nullable EveUserProfile profile) {
        dismissIfActive();

        Theme.ResourcesProvider rp = hostFragment.getResourceProvider();
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        FrameLayout scrim = new FrameLayout(activity);
        scrim.setBackgroundColor(Color.argb(165, 0, 0, 0));
        scrim.setOnClickListener(v -> dismissIfActive());

        // Native Telegram celebration overlays behind/around the floating sticker
        String effect = popup.getWishEffect();
        FireworksOverlay fireworks = null;
        SnowOverlayView snowView = null;
        boolean reducedMotion = EveBannerCardRenderer.isDataSaverOrReduceMotionEnabled(activity);
        if (!reducedMotion) {
            if (EveAdminModels.BannerItem.WISH_EFFECT_FIREWORKS.equals(effect)) {
                fireworks = new FireworksOverlay(activity);
                fireworks.setClickable(false);
                fireworks.setFocusable(false);
                scrim.addView(fireworks, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            } else if (EveAdminModels.BannerItem.WISH_EFFECT_SNOW.equals(effect)) {
                snowView = new SnowOverlayView(activity);
                scrim.addView(snowView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            }
        }

        // Transparent floating vertical column (ZERO box, ZERO card gradient)
        LinearLayout contentColumn = new LinearLayout(activity);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        contentColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        contentColumn.setPadding(dp(24), dp(16), dp(24), dp(16));
        contentColumn.setClipChildren(false);
        contentColumn.setClipToPadding(false);
        contentColumn.setClickable(false);

        FrameLayout stickerStage = new FrameLayout(activity);
        stickerStage.setClipChildren(false);
        stickerStage.setClipToPadding(false);

        final int stickerSizeDp = 200;
        final int effectStageDp = 280;
        BackupImageView stickerView = new BackupImageView(activity);
        stickerView.setAspectFit(true);
        stickerStage.addView(stickerView, LayoutHelper.createFrame(stickerSizeDp, stickerSizeDp, Gravity.CENTER));

        TextView fallbackEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(activity);
        fallbackEmojiView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 88);
        fallbackEmojiView.setGravity(Gravity.CENTER);
        fallbackEmojiView.setVisibility(View.GONE);
        stickerStage.addView(fallbackEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        BackupImageView effectOverlayView = new BackupImageView(activity);
        effectOverlayView.setAspectFit(true);
        effectOverlayView.setClickable(false);
        effectOverlayView.setFocusable(false);
        effectOverlayView.setVisibility(View.GONE);
        stickerStage.addView(effectOverlayView, LayoutHelper.createFrame(effectStageDp, effectStageDp, Gravity.CENTER));

        contentColumn.addView(stickerStage, LayoutHelper.createLinear(effectStageDp, effectStageDp, Gravity.CENTER_HORIZONTAL));

        // Bind sticker/animated emoji + auto-play Telegram Premium secondary effect if present
        bindFloatingWishSticker(dialog, popup, stickerView, effectOverlayView, fallbackEmojiView, stickerSizeDp, rp);

        String displayName = profile != null ? profile.displayName : "";
        String titleText = EveBannerSessionTracker.formatPersonalizedWishText(popup.wishTitle, displayName);
        String subtitleText = EveBannerSessionTracker.formatPersonalizedWishText(popup.wishSubtitle, displayName);

        if (!TextUtils.isEmpty(titleText)) {
            TextView titleView = EveAnimatedEmojiHelper.createEmojiTextView(activity);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setTextColor(Color.WHITE);
            titleView.setGravity(Gravity.CENTER);
            titleView.setShadowLayer(dp(8), 0, dp(2), Color.argb(180, 0, 0, 0));
            EveAnimatedEmojiHelper.bindText(titleView, titleText);
            contentColumn.addView(titleView, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, -16, 0, 6));
        }

        if (!TextUtils.isEmpty(subtitleText)) {
            TextView subtitleView = EveAnimatedEmojiHelper.createEmojiTextView(activity);
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            subtitleView.setTextColor(ColorUtils.setAlphaComponent(Color.WHITE, 232));
            subtitleView.setGravity(Gravity.CENTER);
            subtitleView.setShadowLayer(dp(6), 0, dp(1.5f), Color.argb(165, 0, 0, 0));
            EveAnimatedEmojiHelper.bindText(subtitleView, subtitleText);
            contentColumn.addView(subtitleView, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 0));
        }

        if (popup.hasAction() && !TextUtils.isEmpty(popup.linkLabel)) {
            TextView ctaView = new TextView(activity);
            ctaView.setText(popup.linkLabel);
            ctaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            ctaView.setTypeface(AndroidUtilities.bold());
            ctaView.setTextColor(Color.WHITE);
            ctaView.setGravity(Gravity.CENTER);
            ctaView.setMinHeight(dp(44));
            ctaView.setPadding(dp(22), dp(10), dp(22), dp(10));
            ctaView.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                    dp(22), Color.argb(215, 36, 129, 204), Color.argb(255, 29, 108, 173)));
            ctaView.setOnClickListener(v -> {
                EveBannerSessionTracker.getInstance().recordClickIfEligible(popup.id);
                dismissIfActive();
                EveBannerActionRouter.openBannerAction(hostFragment, activity, popup);
            });
            contentColumn.addView(ctaView, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 18, 0, 0));
        } else if (popup.hasAction()) {
            stickerStage.setOnClickListener(v -> {
                EveBannerSessionTracker.getInstance().recordClickIfEligible(popup.id);
                dismissIfActive();
                EveBannerActionRouter.openBannerAction(hostFragment, activity, popup);
            });
        }

        scrim.addView(contentColumn, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        boolean hideClose = popup.hideCloseButton;
        if (!hideClose) {
            FrameLayout closeTouchTarget = new FrameLayout(activity);
            closeTouchTarget.setContentDescription("Close wish");
            closeTouchTarget.setOnClickListener(v -> dismissIfActive());

            ShapeDrawable circleBg = new ShapeDrawable(new OvalShape());
            circleBg.getPaint().setColor(Color.argb(120, 0, 0, 0));
            View badgeBg = new View(activity);
            badgeBg.setBackground(circleBg);
            closeTouchTarget.addView(badgeBg, LayoutHelper.createFrame(32, 32, Gravity.CENTER));

            ImageView closeIcon = new ImageView(activity);
            closeIcon.setImageResource(R.drawable.ic_close_white);
            closeIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            closeTouchTarget.addView(closeIcon, LayoutHelper.createFrame(18, 18, Gravity.CENTER));

            scrim.addView(closeTouchTarget, LayoutHelper.createFrame(48, 48, Gravity.TOP | Gravity.END, 0, 36, 12, 0));
        }

        dialog.addContentView(scrim, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
        ));

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }

        dialog.setOnDismissListener(d -> {
            cancelAutoDismiss();
            releaseWishViews();
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });

        this.activeDialog = dialog;
        this.activeWishStickerView = stickerView;
        this.activeWishEffectView = effectOverlayView;
        this.activeFireworksOverlay = fireworks;
        this.activeSnowOverlay = snowView;

        try {
            dialog.show();
        } catch (Throwable ignored) {
            releaseWishViews();
            this.activeDialog = null;
            return;
        }

        // Smooth Telegram-style spring scale-in animation
        contentColumn.setScaleX(0.68f);
        contentColumn.setScaleY(0.68f);
        contentColumn.setAlpha(0f);
        contentColumn.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(380)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT_BACK)
                .start();

        if (fireworks != null) {
            final FireworksOverlay fw = fireworks;
            fw.post(() -> {
                if (activeDialog == dialog && activeFireworksOverlay == fw) {
                    try {
                        fw.start(true);
                    } catch (Throwable ignored) {}
                }
            });
        }

        EveBannerSessionTracker.getInstance().recordImpressionIfEligible(popup.id);

        if ((popup.autoDismissSeconds > 0 || hideClose) && !isAccessibilityScreenReaderActive(activity)) {
            int sec = popup.autoDismissSeconds > 0
                    ? Math.min(10, Math.max(2, popup.autoDismissSeconds))
                    : 5;
            autoDismissRunnable = this::dismissIfActive;
            AndroidUtilities.runOnUIThread(autoDismissRunnable, sec * 1000L);
        }
    }

    private void bindFloatingWishSticker(
            @NonNull Dialog dialog,
            @NonNull EveAdminModels.BannerItem popup,
            @NonNull BackupImageView stickerView,
            @NonNull BackupImageView effectOverlayView,
            @NonNull TextView fallbackEmojiView,
            int stickerSizeDp,
            @Nullable Theme.ResourcesProvider rp) {
        String descriptor = popup.stickerDescriptor != null ? popup.stickerDescriptor.trim() : "";
        EveAnimatedEmojiHelper.AnimatedAvatarSpec spec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(descriptor);
        int account = UserConfig.selectedAccount;

        if (spec != null && spec.isSticker && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            TLRPC.Document cachedDoc = EveAdminAvatarChrome.findCachedStickerDocument(account, spec);
            if (cachedDoc != null) {
                bindDocumentWithAutoEffect(dialog, cachedDoc, stickerView, effectOverlayView);
                return;
            }
            boolean boundThumb = EveAdminAvatarChrome.bindTransparentAnimatedVisual(
                    stickerView,
                    "popup_wish_" + popup.id,
                    descriptor,
                    stickerSizeDp,
                    rp,
                    null,
                    () -> AndroidUtilities.runOnUIThread(() -> {
                        if (activeDialog != dialog) return;
                        stickerView.setVisibility(View.GONE);
                        fallbackEmojiView.setVisibility(View.VISIBLE);
                        EveAnimatedEmojiHelper.bindText(fallbackEmojiView, "\u2728");
                    }));
            if (!boundThumb) {
                stickerView.setVisibility(View.GONE);
                fallbackEmojiView.setVisibility(View.VISIBLE);
                EveAnimatedEmojiHelper.bindText(fallbackEmojiView, "\u2728");
            }
            EveAdminAvatarChrome.resolveStickerDocument(account, spec, doc -> AndroidUtilities.runOnUIThread(() -> {
                if (activeDialog != dialog || doc == null) {
                    return;
                }
                bindDocumentWithAutoEffect(dialog, doc, stickerView, effectOverlayView);
            }));
            return;
        }

        boolean boundAnim = !TextUtils.isEmpty(descriptor) && EveAdminAvatarChrome.bindTransparentAnimatedVisual(
                stickerView,
                "popup_wish_" + popup.id,
                descriptor,
                stickerSizeDp,
                rp,
                null,
                () -> AndroidUtilities.runOnUIThread(() -> {
                    if (activeDialog != dialog) return;
                    stickerView.setVisibility(View.GONE);
                    fallbackEmojiView.setVisibility(View.VISIBLE);
                    EveAnimatedEmojiHelper.bindText(fallbackEmojiView, "\u2728");
                }));
        if (boundAnim) {
            stickerView.setVisibility(View.VISIBLE);
            fallbackEmojiView.setVisibility(View.GONE);
            // Also check animated emoji document for any premium secondary effect
            if (spec != null && !spec.isSticker && spec.documentId != 0L && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
                try {
                    TLRPC.Document emojiDoc = AnimatedEmojiDrawable.findDocument(account, spec.documentId);
                    if (emojiDoc != null && MessageObject.isPremiumSticker(emojiDoc)) {
                        TLRPC.VideoSize premEffect = MessageObject.getPremiumStickerAnimation(emojiDoc);
                        if (premEffect != null) {
                            playSecondaryEffect(dialog, effectOverlayView, emojiDoc, ImageLocation.getForDocument(premEffect, emojiDoc));
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } else {
            stickerView.setVisibility(View.GONE);
            fallbackEmojiView.setVisibility(View.VISIBLE);
            String glyph = !TextUtils.isEmpty(descriptor) && !descriptor.startsWith("tg_anim")
                    ? descriptor
                    : "\u2728";
            EveAnimatedEmojiHelper.bindText(fallbackEmojiView, glyph);
        }
    }

    private void bindDocumentWithAutoEffect(
            @NonNull Dialog dialog,
            @NonNull TLRPC.Document doc,
            @NonNull BackupImageView stickerView,
            @NonNull BackupImageView effectOverlayView) {
        if (activeDialog != dialog) return;
        try {
            EveAdminAvatarChrome.detachAnimatedVisual(stickerView);
            stickerView.setVisibility(View.VISIBLE);
            ImageReceiver ir = stickerView.getImageReceiver();
            ir.setAllowStartAnimation(true);
            ir.setAllowStartLottieAnimation(true);
            ir.setAutoRepeat(1);
            ir.setAutoRepeatCount(-1);
            SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(doc, Theme.key_emptyListPlaceholder, 0.2f);
            stickerView.setImage(ImageLocation.getForDocument(doc), "200_200", svgThumb, doc);
            if (MessageObject.isPremiumSticker(doc)) {
                TLRPC.VideoSize premEffect = MessageObject.getPremiumStickerAnimation(doc);
                if (premEffect != null) {
                    ImageLocation effectLoc = ImageLocation.getForDocument(premEffect, doc);
                    playSecondaryEffect(dialog, effectOverlayView, doc, effectLoc);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void playSecondaryEffect(
            @NonNull Dialog dialog,
            @NonNull BackupImageView effectOverlayView,
            @NonNull TLRPC.Document doc,
            @Nullable ImageLocation effectLoc) {
        if (activeDialog != dialog || effectLoc == null) return;
        try {
            effectOverlayView.setVisibility(View.VISIBLE);
            ImageReceiver ir = effectOverlayView.getImageReceiver();
            ir.setAllowStartAnimation(true);
            ir.setAllowStartLottieAnimation(true);
            ir.setAutoRepeat(0);
            ir.setUniqKeyPrefix("eve_wish_effect_" + doc.id + "_");
            ir.setDelegate(new ImageReceiver.ImageReceiverDelegate() {
                @Override
                public void didSetImage(ImageReceiver imageReceiver, boolean set, boolean thumb, boolean memCache) {
                    if (activeDialog != dialog) return;
                    RLottieDrawable lottie = imageReceiver.getLottieAnimation();
                    if (lottie != null) {
                        lottie.setAutoRepeat(0);
                        lottie.setCurrentFrame(0, false, true);
                        lottie.start();
                    }
                    effectOverlayView.invalidate();
                }

                @Override
                public void onAnimationReady(ImageReceiver imageReceiver) {
                    if (activeDialog != dialog) return;
                    RLottieDrawable lottie = imageReceiver.getLottieAnimation();
                    if (lottie != null) {
                        lottie.setAutoRepeat(0);
                        lottie.setCurrentFrame(0, false, true);
                        lottie.start();
                    }
                    effectOverlayView.invalidate();
                }
            });
            int w = Math.max(140, EmojiAnimationsOverlay.getFilterWidth());
            ir.setImage(effectLoc, w + "_" + w, null, "tgs", doc, 1);
            effectOverlayView.invalidate();
        } catch (Throwable ignored) {
            effectOverlayView.setVisibility(View.GONE);
        }
    }

    private void showMediaPopupDialog(
            @NonNull BaseFragment hostFragment,
            @NonNull Activity activity,
            @NonNull EveAdminModels.BannerItem popup) {
        dismissIfActive();

        Theme.ResourcesProvider rp = hostFragment.getResourceProvider();
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        int maxWidth = Math.min(AndroidUtilities.displaySize.x - dp(40), dp(360));
        int cardWidth = Math.max(dp(220), maxWidth);
        int cardHeight = popup.computeHeightPx(cardWidth, AndroidUtilities.density);

        FrameLayout scrim = new FrameLayout(activity);
        scrim.setBackgroundColor(Color.argb(145, 0, 0, 0));
        scrim.setOnClickListener(v -> dismissIfActive());

        FrameLayout cardFrame = new FrameLayout(activity);
        cardFrame.setClickable(true);

        EveBannerCardRenderer.CardHandle handle = EveBannerCardRenderer.createCard(activity, rp, false);
        handle.setTrackingEnabled(true);
        handle.bind(popup, hostFragment, null, null, null, null);
        handle.setVisibleRatio(1.0f);
        handle.resume();
        cardFrame.addView(handle.card, LayoutHelper.createFrame(cardWidth, cardHeight, Gravity.CENTER));

        FrameLayout closeTouchTarget = new FrameLayout(activity);
        closeTouchTarget.setContentDescription("Close promotion");
        closeTouchTarget.setOnClickListener(v -> dismissIfActive());

        ShapeDrawable circleBg = new ShapeDrawable(new OvalShape());
        circleBg.getPaint().setColor(Color.argb(165, 15, 23, 42));
        View badgeBg = new View(activity);
        badgeBg.setBackground(circleBg);
        closeTouchTarget.addView(badgeBg, LayoutHelper.createFrame(30, 30, Gravity.CENTER));

        ImageView closeIcon = new ImageView(activity);
        closeIcon.setImageResource(R.drawable.ic_close_white);
        closeIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeTouchTarget.addView(closeIcon, LayoutHelper.createFrame(18, 18, Gravity.CENTER));

        cardFrame.addView(closeTouchTarget, LayoutHelper.createFrame(48, 48, Gravity.TOP | Gravity.END, 0, 4, 4, 0));

        scrim.addView(cardFrame, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        dialog.addContentView(scrim, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
        ));

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }

        dialog.setOnDismissListener(d -> {
            cancelAutoDismiss();
            if (activeCard != null) {
                activeCard.setVisibleRatio(0f);
                activeCard.release();
                activeCard = null;
            }
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });

        this.activeDialog = dialog;
        this.activeCard = handle;
        try {
            dialog.show();
        } catch (Throwable ignored) {
            handle.release();
            this.activeDialog = null;
            this.activeCard = null;
        }
    }

    public void onKillSwitchesUpdated(boolean bannersDisabled, boolean popupsDisabled) {
        if (popupsDisabled) {
            dismissIfActive();
        }
    }

    public void dismissIfActive() {
        cancelAutoDismiss();
        if (activeDialog != null) {
            try {
                if (activeDialog.isShowing()) {
                    activeDialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
            activeDialog = null;
        }
        if (activeCard != null) {
            activeCard.setVisibleRatio(0f);
            activeCard.release();
            activeCard = null;
        }
        releaseWishViews();
    }

    private void releaseWishViews() {
        if (activeWishStickerView != null) {
            try {
                EveAdminAvatarChrome.detachAnimatedVisual(activeWishStickerView);
            } catch (Throwable ignored) {}
            activeWishStickerView = null;
        }
        if (activeWishEffectView != null) {
            try {
                ImageReceiver ir = activeWishEffectView.getImageReceiver();
                if (ir != null) {
                    RLottieDrawable lottie = ir.getLottieAnimation();
                    if (lottie != null) {
                        lottie.stop();
                    }
                    ir.setDelegate(null);
                    ir.clearImage();
                    if (ir.isAttachedToWindow()) {
                        ir.onDetachedFromWindow();
                    }
                }
            } catch (Throwable ignored) {}
            activeWishEffectView = null;
        }
        if (activeFireworksOverlay != null) {
            try {
                if (activeFireworksOverlay.getParent() instanceof android.view.ViewGroup) {
                    ((android.view.ViewGroup) activeFireworksOverlay.getParent()).removeView(activeFireworksOverlay);
                }
            } catch (Throwable ignored) {}
            activeFireworksOverlay = null;
        }
        if (activeSnowOverlay != null) {
            try {
                activeSnowOverlay.stop();
                if (activeSnowOverlay.getParent() instanceof android.view.ViewGroup) {
                    ((android.view.ViewGroup) activeSnowOverlay.getParent()).removeView(activeSnowOverlay);
                }
            } catch (Throwable ignored) {}
            activeSnowOverlay = null;
        }
    }

    private void cancelAutoDismiss() {
        if (autoDismissRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(autoDismissRunnable);
            autoDismissRunnable = null;
        }
    }
}
