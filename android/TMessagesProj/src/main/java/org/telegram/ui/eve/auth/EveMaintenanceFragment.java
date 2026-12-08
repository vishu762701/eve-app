package org.telegram.ui.eve.auth;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Outline;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedTextView;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RLottieImageView;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.exams.EveExamRepository;

import java.util.ArrayList;
import java.util.List;

/**
 * Full-screen Telegram-native Maintenance Mode screen for students.
 * Non-dismissible while maintenance_mode is true and caller is not an Admin/Owner.
 * Automatically dismisses as soon as server /api/app-config returns maintenanceMode=false
 * or the user switches into an authorized Admin account.
 */
public class EveMaintenanceFragment extends BaseFragment {

    private static final int VISUAL_SIZE_DP = 112;

    private String maintenanceMessage;
    private String maintenanceEta;
    private String maintenanceBannerType;
    private String maintenanceAvatarUrl;
    private String maintenanceAvatarEmoji;
    private long maintenanceEndAt;
    private long serverTime;
    private long fetchedElapsedMs;
    private Runnable onResolved;
    private boolean checking = false;
    private boolean switchingAccount = false;
    private boolean destroyed = false;
    private boolean expiryRecheckTriggered = false;
    private boolean countdownFirstBind = true;

    private FrameLayout visualContainer;
    private BackupImageView visualAvatarView;
    private AvatarDrawable visualAvatarDrawable;
    private RLottieImageView defaultLottieView;
    private TextView titleView;
    private TextView messageView;
    private LinearLayout etaPillContainer;
    private TextView etaPrefixView;
    private AnimatedTextView etaCountdownView;
    private TextView etaBadgeView;
    private TextView checkButton;
    private TextView switchAccountButton;
    private RadialProgressView progressView;
    private final Runnable countdownTicker = this::tickCountdown;

    public EveMaintenanceFragment(String maintenanceMessage, Runnable onResolved) {
        this(maintenanceMessage, "", "info", onResolved);
    }

    public EveMaintenanceFragment(String maintenanceMessage, String maintenanceEta, String maintenanceBannerType, Runnable onResolved) {
        this(maintenanceMessage, maintenanceEta, maintenanceBannerType,
                cachedAvatarUrl(), cachedAvatarEmoji(), onResolved);
    }

    public EveMaintenanceFragment(
            String maintenanceMessage,
            String maintenanceEta,
            String maintenanceBannerType,
            String maintenanceAvatarUrl,
            String maintenanceAvatarEmoji,
            Runnable onResolved) {
        this(maintenanceMessage, maintenanceEta, maintenanceBannerType,
                maintenanceAvatarUrl, maintenanceAvatarEmoji,
                cachedEndAt(), cachedServerTime(), onResolved);
    }

    public EveMaintenanceFragment(
            String maintenanceMessage,
            String maintenanceEta,
            String maintenanceBannerType,
            String maintenanceAvatarUrl,
            String maintenanceAvatarEmoji,
            long maintenanceEndAt,
            long serverTime,
            Runnable onResolved) {
        this.maintenanceMessage = maintenanceMessage != null && !maintenanceMessage.trim().isEmpty()
                ? maintenanceMessage.trim()
                : "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";
        this.maintenanceEta = maintenanceEta != null ? maintenanceEta.trim() : "";
        this.maintenanceBannerType = "warning".equalsIgnoreCase(maintenanceBannerType) ? "warning" : "info";
        this.maintenanceAvatarUrl = maintenanceAvatarUrl != null ? maintenanceAvatarUrl.trim() : "";
        this.maintenanceAvatarEmoji = maintenanceAvatarEmoji != null ? maintenanceAvatarEmoji.trim() : "";
        this.maintenanceEndAt = Math.max(0L, maintenanceEndAt);
        this.serverTime = serverTime > 0L ? serverTime : System.currentTimeMillis();
        this.fetchedElapsedMs = android.os.SystemClock.elapsedRealtime();
        this.onResolved = onResolved;
    }

    private static String cachedAvatarUrl() {
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        return cached != null && cached.maintenanceAvatarUrl != null ? cached.maintenanceAvatarUrl : "";
    }

    private static String cachedAvatarEmoji() {
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        return cached != null && cached.maintenanceAvatarEmoji != null ? cached.maintenanceAvatarEmoji : "";
    }

    private static long cachedEndAt() {
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        return cached != null ? cached.maintenanceEndAt : 0L;
    }

    private static long cachedServerTime() {
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        return cached != null ? cached.serverTime : 0L;
    }

    /** Formats remaining countdown as HH:MM:SS when >= 1 hour remains, else MM:SS. */
    public static String formatCountdown(long remainingMs) {
        long totalSeconds = remainingMs <= 0L ? 0L : (remainingMs + 999L) / 1000L;
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours >= 1L) {
            return String.format(java.util.Locale.US, "%02d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds);
    }

    public long getAuthoritativeNowMs() {
        long elapsed = android.os.SystemClock.elapsedRealtime();
        long delta = Math.max(0L, elapsed - fetchedElapsedMs);
        return serverTime + delta;
    }

    public void updateMessage(String message) {
        updateStatus(message, this.maintenanceEta, this.maintenanceBannerType);
    }

    public void updateStatus(String message, String eta, String bannerType) {
        updateStatus(message, eta, bannerType, this.maintenanceAvatarUrl, this.maintenanceAvatarEmoji);
    }

    public void updateStatus(String message, String eta, String bannerType, String avatarUrl, String avatarEmoji) {
        updateStatus(message, eta, bannerType, avatarUrl, avatarEmoji, this.maintenanceEndAt, this.serverTime);
    }

    public void updateStatus(
            String message,
            String eta,
            String bannerType,
            String avatarUrl,
            String avatarEmoji,
            long maintenanceEndAt,
            long serverTime) {
        if (message != null && !message.trim().isEmpty()) {
            this.maintenanceMessage = message.trim();
            if (messageView != null) {
                messageView.setText(this.maintenanceMessage);
            }
        }
        this.maintenanceEta = eta != null ? eta.trim() : "";
        this.maintenanceBannerType = "warning".equalsIgnoreCase(bannerType) ? "warning" : "info";
        this.maintenanceAvatarUrl = avatarUrl != null ? avatarUrl.trim() : "";
        this.maintenanceAvatarEmoji = avatarEmoji != null ? avatarEmoji.trim() : "";
        this.maintenanceEndAt = Math.max(0L, maintenanceEndAt);
        this.serverTime = serverTime > 0L ? serverTime : System.currentTimeMillis();
        this.fetchedElapsedMs = android.os.SystemClock.elapsedRealtime();
        this.expiryRecheckTriggered = false;
        this.countdownFirstBind = true;

        bindEtaDisplay();
        bindVisual();
        if (fragmentView != null) {
            applyColors(getResourceProvider());
        }
    }

    @Override
    public boolean onFragmentCreate() {
        return super.onFragmentCreate();
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        // Non-dismissible while maintenance is active for non-admin users.
        return false;
    }

    @Override
    public boolean isSwipeBackEnabled(android.view.MotionEvent event) {
        return false;
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        if (actionBar != null) {
            actionBar.setAddToContainer(false);
            actionBar.setCastShadows(false);
            actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
                @Override
                public void onItemClick(int id) {
                    // Intentionally locked during maintenance mode.
                }
            });
        }

        Theme.ResourcesProvider rp = getResourceProvider();
        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));

        LinearLayout center = new LinearLayout(context);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        center.setPadding(dp(28), dp(24), dp(28), dp(24));

        visualContainer = new FrameLayout(context);
        visualContainer.setClipToOutline(true);
        visualContainer.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w <= 0 || h <= 0) {
                    int side = dp(VISUAL_SIZE_DP);
                    outline.setOval(0, 0, side, side);
                } else {
                    outline.setOval(0, 0, w, h);
                }
            }
        });

        visualAvatarDrawable = new AvatarDrawable();
        visualAvatarView = new BackupImageView(context);
        visualAvatarView.setRoundRadius(dp(VISUAL_SIZE_DP / 2f));
        visualContainer.addView(visualAvatarView, LayoutHelper.createFrame(VISUAL_SIZE_DP, VISUAL_SIZE_DP, Gravity.CENTER));

        defaultLottieView = new RLottieImageView(context);
        defaultLottieView.setAutoRepeat(true);
        visualContainer.addView(defaultLottieView, LayoutHelper.createFrame(VISUAL_SIZE_DP, VISUAL_SIZE_DP, Gravity.CENTER));

        center.addView(visualContainer, LayoutHelper.createLinear(VISUAL_SIZE_DP, VISUAL_SIZE_DP, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 22));

        titleView = new TextView(context);
        titleView.setText("Scheduled Maintenance");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setGravity(Gravity.CENTER);
        center.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        messageView = new TextView(context);
        messageView.setText(maintenanceMessage);
        messageView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        messageView.setLineSpacing(dp(3), 1f);
        messageView.setGravity(Gravity.CENTER);
        center.addView(messageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

        etaPillContainer = new LinearLayout(context);
        etaPillContainer.setOrientation(LinearLayout.HORIZONTAL);
        etaPillContainer.setGravity(Gravity.CENTER);
        etaPillContainer.setPadding(dp(14), dp(8), dp(14), dp(8));

        etaPrefixView = new TextView(context);
        etaPrefixView.setText("Back in ");
        etaPrefixView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        etaPrefixView.setTypeface(AndroidUtilities.bold());
        etaPrefixView.setGravity(Gravity.CENTER_VERTICAL);
        etaPillContainer.addView(etaPrefixView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        etaCountdownView = new AnimatedTextView(context, false, true, true);
        etaCountdownView.setTypeface(AndroidUtilities.bold());
        etaCountdownView.setTextSize(dp(15));
        etaCountdownView.getPaint().setFontFeatureSettings("tnum");
        etaCountdownView.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        etaCountdownView.setAnimationProperties(0.3f, 0, 220, org.telegram.ui.Components.CubicBezierInterpolator.EASE_OUT_QUINT);
        etaPillContainer.addView(etaCountdownView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 24));
        center.addView(etaPillContainer, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

        etaBadgeView = new TextView(context);
        etaBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        etaBadgeView.setTypeface(AndroidUtilities.bold());
        etaBadgeView.setGravity(Gravity.CENTER);
        etaBadgeView.setPadding(dp(12), dp(6), dp(12), dp(6));
        center.addView(etaBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 24));

        FrameLayout btnWrapper = new FrameLayout(context);
        checkButton = new TextView(context);
        checkButton.setText("Check Again");
        checkButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        checkButton.setTypeface(AndroidUtilities.bold());
        checkButton.setGravity(Gravity.CENTER);
        checkButton.setPadding(dp(24), 0, dp(24), 0);
        checkButton.setOnClickListener(v -> recheckMaintenance());
        btnWrapper.addView(checkButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48));

        progressView = new RadialProgressView(context, rp);
        progressView.setSize(dp(20));
        progressView.setProgressColor(Color.WHITE);
        progressView.setVisibility(View.GONE);
        btnWrapper.addView(progressView, LayoutHelper.createFrame(24, 24, Gravity.CENTER_VERTICAL | Gravity.RIGHT, 0, 0, 16, 0));

        center.addView(btnWrapper, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        switchAccountButton = new TextView(context);
        switchAccountButton.setText("Switch Account");
        switchAccountButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        switchAccountButton.setTypeface(AndroidUtilities.bold());
        switchAccountButton.setGravity(Gravity.CENTER);
        switchAccountButton.setPadding(dp(24), 0, dp(24), 0);
        switchAccountButton.setOnClickListener(v -> handleSwitchAccount());
        center.addView(switchAccountButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 0, 12, 0, 0));

        root.addView(center, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        bindVisual();
        bindEtaDisplay();
        applyColors(rp);

        fragmentView = root;
        return root;
    }

    private void bindEtaDisplay() {
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        if (etaPillContainer == null || etaBadgeView == null || etaCountdownView == null) {
            return;
        }
        if (maintenanceEndAt > 0L) {
            etaBadgeView.setVisibility(View.GONE);
            etaPillContainer.setVisibility(View.VISIBLE);
            tickCountdown();
        } else {
            etaPillContainer.setVisibility(View.GONE);
            if (TextUtils.isEmpty(maintenanceEta)) {
                etaBadgeView.setVisibility(View.GONE);
            } else {
                etaBadgeView.setText("Estimated return: " + maintenanceEta);
                etaBadgeView.setVisibility(View.VISIBLE);
            }
        }
    }

    private void tickCountdown() {
        if (destroyed || maintenanceEndAt <= 0L || etaCountdownView == null) {
            return;
        }
        long remainingMs = maintenanceEndAt - getAuthoritativeNowMs();
        if (remainingMs <= 0L) {
            etaCountdownView.setText("00:00", !countdownFirstBind, false);
            countdownFirstBind = false;
            if (!expiryRecheckTriggered) {
                expiryRecheckTriggered = true;
                recheckMaintenance();
            }
            return;
        }
        etaCountdownView.setText(formatCountdown(remainingMs), !countdownFirstBind, false);
        countdownFirstBind = false;
        long rem = remainingMs % 1000L;
        long delayMs = (rem > 0L ? rem : 1000L) + 25L;
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        AndroidUtilities.runOnUIThread(countdownTicker, delayMs);
    }

    private void bindVisual() {
        if (visualAvatarView == null || defaultLottieView == null) {
            return;
        }
        boolean hasCustomVisual = !TextUtils.isEmpty(maintenanceAvatarEmoji) || !TextUtils.isEmpty(maintenanceAvatarUrl);
        if (hasCustomVisual) {
            defaultLottieView.stopAnimation();
            defaultLottieView.setVisibility(View.GONE);
            visualAvatarView.setVisibility(View.VISIBLE);
            EveAdminAvatarChrome.bindExamAvatar(
                    visualAvatarView,
                    visualAvatarDrawable,
                    "eve_maintenance_visual",
                    "Maintenance",
                    maintenanceAvatarUrl,
                    maintenanceAvatarEmoji,
                    4,
                    VISUAL_SIZE_DP,
                    getResourceProvider());
        } else {
            visualAvatarView.setVisibility(View.GONE);
            defaultLottieView.setVisibility(View.VISIBLE);
            try {
                defaultLottieView.setAnimation(R.raw.utyan_empty, VISUAL_SIZE_DP, VISUAL_SIZE_DP);
                defaultLottieView.setAutoRepeat(true);
                defaultLottieView.playAnimation();
            } catch (Throwable ignored) {
                // Robolectric library unit tests omit assets/lottie_meta.bin.
            }
        }
    }

    private void applyColors(Theme.ResourcesProvider rp) {
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int blue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int blueText = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
        int secondaryBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int secondaryText = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
        int accent = "warning".equalsIgnoreCase(maintenanceBannerType)
                ? Theme.getColor(Theme.key_text_RedBold, rp)
                : blue;

        if (fragmentView != null) {
            fragmentView.setBackgroundColor(bg);
        }
        if (etaPillContainer != null) {
            etaPillContainer.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.multAlpha(accent, 0.12f)));
        }
        if (etaPrefixView != null) {
            etaPrefixView.setTextColor(Theme.multAlpha(accent, 0.85f));
        }
        if (etaCountdownView != null) {
            etaCountdownView.setTextColor(accent);
        }
        if (etaBadgeView != null) {
            etaBadgeView.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(accent, 0.12f)));
            etaBadgeView.setTextColor(accent);
        }

        titleView.setTextColor(black);
        messageView.setTextColor(gray);
        checkButton.setTextColor(blueText);
        checkButton.setBackground(Theme.AdaptiveRipple.filledRect(blue, 14));
        progressView.setProgressColor(blueText);

        if (switchAccountButton != null) {
            switchAccountButton.setTextColor(secondaryText);
            switchAccountButton.setBackground(Theme.AdaptiveRipple.filledRect(secondaryBg, 14));
        }
    }

    private void handleSwitchAccount() {
        if (checking || switchingAccount || destroyed) return;
        Activity activity = getParentActivity();
        if (activity == null) return;

        List<Integer> activatedSlots = new ArrayList<>();
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            if (UserConfig.getInstance(i).isClientActivated()) {
                activatedSlots.add(i);
            }
        }
        if (activatedSlots.size() > 1 && activity instanceof LaunchActivity) {
            Theme.ResourcesProvider rp = getResourceProvider();
            CharSequence[] labels = new CharSequence[1 + activatedSlots.size()];
            labels[0] = "Switch Google Account";
            for (int idx = 0; idx < activatedSlots.size(); idx++) {
                int slot = activatedSlots.get(idx);
                labels[1 + idx] = slot == currentAccount
                        ? ("Telegram Account " + (slot + 1) + " (Current)")
                        : ("Switch to Telegram Account " + (slot + 1));
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
            builder.setTitle("Switch Account");
            builder.setItems(labels, (d, which) -> {
                if (which == 0) {
                    launchGoogleAccountPicker();
                } else {
                    int targetSlot = activatedSlots.get(which - 1);
                    if (targetSlot != currentAccount && getParentActivity() instanceof LaunchActivity) {
                        ((LaunchActivity) getParentActivity()).switchToAccount(targetSlot, true);
                    }
                }
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
            showDialog(builder.create());
            return;
        }
        launchGoogleAccountPicker();
    }

    private void launchGoogleAccountPicker() {
        Activity activity = getParentActivity();
        if (activity == null || checking || switchingAccount || destroyed) {
            return;
        }
        switchingAccount = true;
        if (switchAccountButton != null) {
            switchAccountButton.setText("Switching Account...");
            switchAccountButton.setEnabled(false);
        }

        EveAuthManager.getInstance().signInWithGoogle(activity, new EveAuthManager.AuthCallback() {
            @Override
            public void onSuccess(@NonNull EveUserProfile profile, @NonNull EveAuthCoordinator.SyncOutcome syncOutcome) {
                if (destroyed) return;
                EveAuthManager.getInstance().ensureLocalUiUser(currentAccount);
                EveExamRepository.getInstance().fetchAppConfig((cfg, err) -> {
                    if (destroyed) return;
                    resetSwitchButton();
                    if (EveAdminConfig.isAdminAvailable() || (cfg != null && !cfg.maintenanceMode)) {
                        if (onResolved != null) {
                            onResolved.run();
                        }
                        finishFragment();
                    } else {
                        if (cfg != null) {
                            updateStatus(cfg.maintenanceMessage, cfg.maintenanceEta, cfg.maintenanceBannerType,
                                    cfg.maintenanceAvatarUrl, cfg.maintenanceAvatarEmoji,
                                    cfg.maintenanceEndAt, cfg.serverTime);
                        }
                        if (getParentLayout() != null) {
                            BulletinFactory.of(EveMaintenanceFragment.this)
                                    .createSimpleBulletin(R.raw.info, "Signed in as " + profile.email + ". Maintenance is still active.")
                                    .show();
                        }
                    }
                });
            }

            @Override
            public void onError(@NonNull String message, boolean accountDisabled) {
                if (destroyed) return;
                resetSwitchButton();
                if (!TextUtils.isEmpty(message) && getParentLayout() != null) {
                    BulletinFactory.of(EveMaintenanceFragment.this).createErrorBulletin(message).show();
                }
            }
        });
    }

    private void resetSwitchButton() {
        switchingAccount = false;
        if (switchAccountButton != null) {
            switchAccountButton.setText("Switch Account");
            switchAccountButton.setEnabled(true);
        }
    }

    public void recheckMaintenance() {
        if (checking || switchingAccount || destroyed) return;
        checking = true;
        if (checkButton != null) {
            checkButton.setText("Checking...");
            checkButton.setEnabled(false);
        }
        if (progressView != null) {
            progressView.setVisibility(View.VISIBLE);
        }
        EveExamRepository.getInstance().fetchAppConfig((cfg, err) -> {
            if (destroyed) return;
            checking = false;
            if (checkButton != null) {
                checkButton.setText("Check Again");
                checkButton.setEnabled(true);
            }
            if (progressView != null) {
                progressView.setVisibility(View.GONE);
            }
            if (cfg == null) {
                if (getParentLayout() != null) {
                    BulletinFactory.of(this).createErrorBulletin(
                            !TextUtils.isEmpty(err) ? err : "Could not reach server. Try again.").show();
                }
                return;
            }
            if (!cfg.maintenanceMode || EveAdminConfig.isAdminAvailable()) {
                AndroidUtilities.cancelRunOnUIThread(countdownTicker);
                if (onResolved != null) {
                    onResolved.run();
                }
                finishFragment();
            } else {
                updateStatus(cfg.maintenanceMessage, cfg.maintenanceEta, cfg.maintenanceBannerType,
                        cfg.maintenanceAvatarUrl, cfg.maintenanceAvatarEmoji,
                        cfg.maintenanceEndAt, cfg.serverTime);
                if (getParentLayout() != null) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Maintenance is still ongoing.").show();
                }
            }
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        if (defaultLottieView != null && defaultLottieView.getVisibility() == View.VISIBLE) {
            defaultLottieView.playAnimation();
        }
        if (maintenanceEndAt > 0L) {
            tickCountdown();
        }
    }

    @Override
    public void onPause() {
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        if (defaultLottieView != null) {
            defaultLottieView.stopAnimation();
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        if (defaultLottieView != null) {
            defaultLottieView.stopAnimation();
        }
        super.onFragmentDestroy();
    }
}
