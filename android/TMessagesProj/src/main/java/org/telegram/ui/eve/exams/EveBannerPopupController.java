package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.OvalShape;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.storage.EveStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Manages the Startup Popup / Festival Wish overlay with strict student safety guardrails.
 */
public final class EveBannerPopupController {

    private static final EveBannerPopupController INSTANCE = new EveBannerPopupController();

    private boolean shownThisSession = false;
    private boolean externalLaunchSession = false;
    @Nullable private Dialog activeDialog;
    @Nullable private EveBannerCardRenderer.CardHandle activeCard;
    @Nullable private Runnable autoDismissRunnable;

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
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        List<EveAdminModels.BannerItem> eligible = new ArrayList<>();
        for (EveAdminModels.BannerItem item : candidates) {
            if (item == null) continue;
            if (!EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(item.placement)) continue;
            if (!item.isEligibleNow(nowMs)) continue;
            if (!EveBannerSessionTracker.isBannerEligibleForDevice(item, nowMs, storage)) continue;
            eligible.add(item);
        }
        if (eligible.isEmpty()) {
            return null;
        }
        Collections.sort(eligible, (a, b) -> {
            int orderCmp = Integer.compare(a.sortOrder, b.sortOrder);
            if (orderCmp != 0) return orderCmp;
            String idA = a.id != null ? a.id : "";
            String idB = b.id != null ? b.id : "";
            return idA.compareTo(idB);
        });
        return eligible.get(0);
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
        if (top != null && top != homeFragment) {
            return;
        }

        long nowMs = repo.getAuthoritativeNowMs();
        EveAdminModels.BannerItem popup = selectHighestPriorityPopup(
                candidates,
                nowMs,
                EveStorage.getInstance(org.telegram.messenger.UserConfig.selectedAccount));
        if (popup == null) {
            return;
        }

        shownThisSession = true;
        EveBannerSessionTracker.markDeviceBannerShown(popup, nowMs, null);
        showPopupDialog(homeFragment, activity, popup);
    }

    private void showPopupDialog(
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

        boolean hideClose = popup.isStickerWish() && popup.hideCloseButton;
        if (!hideClose) {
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
        }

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
            return;
        }

        if (hideClose && !isAccessibilityScreenReaderActive(activity)) {
            int sec = Math.min(10, Math.max(2, popup.autoDismissSeconds > 0 ? popup.autoDismissSeconds : 5));
            autoDismissRunnable = this::dismissIfActive;
            AndroidUtilities.runOnUIThread(autoDismissRunnable, sec * 1000L);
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
    }

    private void cancelAutoDismiss() {
        if (autoDismissRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(autoDismissRunnable);
            autoDismissRunnable = null;
        }
    }
}
