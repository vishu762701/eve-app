package org.telegram.ui.eve.auth;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.DocumentObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.SvgHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AnimatedTextView;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RLottieDrawable;
import org.telegram.ui.Components.RLottieImageView;
import org.telegram.ui.EmojiAnimationsOverlay;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.exams.EveExamRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Full-screen Telegram-native Maintenance Mode screen for students.
 * Non-dismissible while maintenance_mode is true and caller is not an Admin/Owner.
 * Automatically dismisses as soon as server /api/app-config returns maintenanceMode=false
 * or the user switches into an authorized Admin account.
 */
public class EveMaintenanceFragment extends BaseFragment {

    private static final int VISUAL_SIZE_DP = 172;
    private static final int VISUAL_EMOJI_SIZE_DP = 132;
    private static final long PREMIUM_EFFECT_SAFETY_TIMEOUT_MS = 6000L;
    static final long MAINTENANCE_POLL_INTERVAL_MS = 5000L;
    static final long EXPIRY_RECHECK_JITTER_MAX_MS = 10_000L;
    private static final String PREFS_MAINT_VISUAL = "eve_maintenance_visual_prefs";
    private static final String KEY_LAST_PICKED_VISUAL = "last_picked_visual";

    private String maintenanceMessage;
    private String maintenanceEta;
    private String maintenanceBannerType;
    private String maintenanceAvatarUrl;
    private String maintenanceAvatarEmoji;
    private List<String> maintenanceAvatarPool;
    private String activePoolVisual;
    private String lastBoundVisualKey;
    private int visualBindNonce = 0;
    @Nullable
    private TLRPC.Document resolvedStickerDocument;
    @Nullable
    private TLRPC.Document preloadedEffectDoc;
    @Nullable
    private TLRPC.VideoSize preloadedEffectVideoSize;
    private String maintenanceTimerStyle;
    private long maintenanceEndAt;
    private long serverTime;
    private long fetchedElapsedMs;
    private Runnable onResolved;
    private boolean checking = false;
    private boolean switchingAccount = false;
    private boolean destroyed = false;
    private boolean resumed = false;
    private boolean pollScheduled = false;
    private boolean expiryRecheckTriggered = false;
    private boolean countdownFirstBind = true;
    private boolean previewMode = false;

    private LinearLayout centerLayout;
    private FrameLayout visualContainer;
    private BackupImageView visualAvatarView;
    private AvatarDrawable visualAvatarDrawable;
    private AnimatedEmojiSpan.TextViewEmojis visualEmojiView;
    private RLottieImageView defaultLottieView;
    private View premiumEffectOverlay;
    private ImageReceiver premiumEffectReceiver;
    private ImageReceiver preloadEffectReceiver;
    private boolean effectWasPlayed = false;
    private int effectPlayNonce = 0;
    private TextView titleView;
    private TextView messageView;
    private LinearLayout etaPillContainer;
    private TextView etaPrefixView;
    private AnimatedTextView etaCountdownView;
    private LinearLayout splitTimerContainer;
    private AnimatedTextView splitHourView;
    private AnimatedTextView splitMinView;
    private AnimatedTextView splitSecView;
    private final TextView[] splitCaptions = new TextView[3];
    private TextView etaBadgeView;
    private TextView switchAccountButton;
    private TextView closePreviewButton;
    private final java.util.Random expiryJitterRandom = new java.security.SecureRandom();
    private final Runnable countdownTicker = this::tickCountdown;
    private final Runnable pollTicker = this::pollMaintenanceStatus;
    private final Runnable expiryRecheckRunnable = () -> {
        if (!destroyed && !previewMode) {
            recheckMaintenance();
        }
    };
    private final Runnable effectSafetyTimeoutRunnable = this::stopPremiumStickerEffect;
    private final EveAuthManager.DeviceAdminStateListener deviceAdminStateListener =
            hasAdmin -> updateSwitchAccountVisibility();
    private boolean deviceAdminListenerRegistered = false;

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
                cachedEndAt(), cachedServerTime(), cachedTimerStyle(), onResolved);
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
        this(maintenanceMessage, maintenanceEta, maintenanceBannerType,
                maintenanceAvatarUrl, maintenanceAvatarEmoji,
                maintenanceEndAt, serverTime, cachedTimerStyle(), onResolved);
    }

    public EveMaintenanceFragment(
            String maintenanceMessage,
            String maintenanceEta,
            String maintenanceBannerType,
            String maintenanceAvatarUrl,
            String maintenanceAvatarEmoji,
            long maintenanceEndAt,
            long serverTime,
            String maintenanceTimerStyle,
            Runnable onResolved) {
        this.maintenanceMessage = maintenanceMessage != null && !maintenanceMessage.trim().isEmpty()
                ? maintenanceMessage.trim()
                : "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";
        this.maintenanceEta = maintenanceEta != null ? etaTrim(maintenanceEta) : "";
        this.maintenanceBannerType = "warning".equalsIgnoreCase(maintenanceBannerType) ? "warning" : "info";
        this.maintenanceAvatarUrl = maintenanceAvatarUrl != null ? maintenanceAvatarUrl.trim() : "";
        this.maintenanceAvatarEmoji = maintenanceAvatarEmoji != null ? maintenanceAvatarEmoji.trim() : "";
        this.maintenanceAvatarPool = resolvePoolForUi(cachedAvatarPool(), this.maintenanceAvatarEmoji);
        this.activePoolVisual = selectVisualForSession(this.maintenanceAvatarPool, this.maintenanceAvatarEmoji, null);
        this.maintenanceEndAt = Math.max(0L, maintenanceEndAt);
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        if (cached != null && serverTime > 0L && cached.serverTime == serverTime) {
            this.serverTime = cached.serverTime;
            this.fetchedElapsedMs = cached.fetchedElapsedMs;
        } else {
            this.serverTime = serverTime > 0L ? serverTime : System.currentTimeMillis();
            this.fetchedElapsedMs = android.os.SystemClock.elapsedRealtime();
        }
        this.maintenanceTimerStyle = EveBackendClient.normalizeMaintenanceTimerStyle(maintenanceTimerStyle);
        this.onResolved = onResolved;
    }

    /**
     * Launches a safe local preview of the Maintenance screen from Admin Config using
     * unsaved draft values, without polling the backend or locking navigation.
     */
    public static EveMaintenanceFragment forAdminPreview(
            @Nullable String maintenanceMessage,
            @Nullable String maintenanceEta,
            @Nullable String maintenanceBannerType,
            @Nullable String maintenanceAvatarUrl,
            @Nullable String maintenanceAvatarEmoji,
            @Nullable List<String> maintenanceAvatarPool,
            long maintenanceEndAt,
            @Nullable String maintenanceTimerStyle) {
        EveMaintenanceFragment fragment = new EveMaintenanceFragment(
                maintenanceMessage,
                maintenanceEta,
                maintenanceBannerType,
                maintenanceAvatarUrl,
                maintenanceAvatarEmoji,
                maintenanceEndAt,
                System.currentTimeMillis(),
                maintenanceTimerStyle,
                null);
        fragment.previewMode = true;
        fragment.maintenanceAvatarPool = resolvePoolForUi(maintenanceAvatarPool, fragment.maintenanceAvatarEmoji);
        fragment.activePoolVisual = selectVisualForSession(fragment.maintenanceAvatarPool, fragment.maintenanceAvatarEmoji, null);
        return fragment;
    }

    private static List<String> cachedAvatarPool() {
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        return cached != null && cached.maintenanceAvatarPool != null
                ? cached.maintenanceAvatarPool
                : java.util.Collections.emptyList();
    }

    @NonNull
    private static List<String> resolvePoolForUi(@Nullable List<String> pool, @Nullable String singleFallback) {
        return EveBackendClient.AppConfigResult.normalizeMaintenanceAvatarPool(
                pool != null && !pool.isEmpty() ? pool : null, singleFallback);
    }

    @NonNull
    public static String pickRandomPoolVisual(
            @Nullable List<String> pool,
            @Nullable String fallbackSingle,
            @Nullable String lastVisual,
            @NonNull java.util.Random rng) {
        List<String> normalized = resolvePoolForUi(pool, fallbackSingle);
        if (normalized.isEmpty()) {
            return "";
        }
        if (normalized.size() == 1) {
            return normalized.get(0);
        }
        if (lastVisual != null && !lastVisual.isEmpty() && normalized.contains(lastVisual)) {
            List<String> candidates = new ArrayList<>(normalized.size() - 1);
            for (String item : normalized) {
                if (!item.equals(lastVisual)) {
                    candidates.add(item);
                }
            }
            if (!candidates.isEmpty()) {
                return candidates.get(rng.nextInt(candidates.size()));
            }
        }
        return normalized.get(rng.nextInt(normalized.size()));
    }

    @NonNull
    private static String selectVisualForSession(
            @Nullable List<String> pool,
            @Nullable String fallbackSingle,
            @Nullable String currentSessionChoice) {
        List<String> normalized = resolvePoolForUi(pool, fallbackSingle);
        if (normalized.isEmpty()) {
            return "";
        }
        if (currentSessionChoice != null && !currentSessionChoice.isEmpty() && normalized.contains(currentSessionChoice)) {
            return currentSessionChoice;
        }
        String lastVisual = readLastPickedVisual();
        String picked = pickRandomPoolVisual(normalized, fallbackSingle, lastVisual, new java.security.SecureRandom());
        if (!picked.isEmpty()) {
            saveLastPickedVisual(picked);
        }
        return picked;
    }

    @Nullable
    private static String readLastPickedVisual() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) return null;
            return ctx.getSharedPreferences(PREFS_MAINT_VISUAL, Context.MODE_PRIVATE)
                    .getString(KEY_LAST_PICKED_VISUAL, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void saveLastPickedVisual(@NonNull String visual) {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) return;
            ctx.getSharedPreferences(PREFS_MAINT_VISUAL, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_PICKED_VISUAL, visual)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private static String etaTrim(String s) {
        return s != null ? s.trim() : "";
    }

    private static String cachedTimerStyle() {
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        return cached != null && cached.maintenanceTimerStyle != null ? cached.maintenanceTimerStyle : "minimal_bold";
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

    /** Formats remaining countdown with unit suffixes ("01h  23m  32s" or "23m  32s"). */
    public static String formatDigitalUnits(long remainingMs) {
        long[] parts = splitCountdownParts(remainingMs);
        if (parts[0] >= 1L) {
            return String.format(java.util.Locale.US, "%02dh  %02dm  %02ds", parts[0], parts[1], parts[2]);
        }
        return String.format(java.util.Locale.US, "%02dm  %02ds", parts[1], parts[2]);
    }

    /** Returns [hours, minutes, seconds] for split-column countdown display. */
    public static long[] splitCountdownParts(long remainingMs) {
        long totalSeconds = remainingMs <= 0L ? 0L : (remainingMs + 999L) / 1000L;
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        return new long[] { hours, minutes, seconds };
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
        updateStatus(message, eta, bannerType, avatarUrl, avatarEmoji, maintenanceEndAt, serverTime, this.maintenanceTimerStyle);
    }

    public void updateStatus(
            String message,
            String eta,
            String bannerType,
            String avatarUrl,
            String avatarEmoji,
            long maintenanceEndAt,
            long serverTime,
            String maintenanceTimerStyle) {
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
        this.maintenanceAvatarPool = resolvePoolForUi(cachedAvatarPool(), this.maintenanceAvatarEmoji);
        this.activePoolVisual = selectVisualForSession(this.maintenanceAvatarPool, this.maintenanceAvatarEmoji, this.activePoolVisual);
        this.maintenanceEndAt = Math.max(0L, maintenanceEndAt);
        EveBackendClient.AppConfigResult cached = EveExamRepository.getInstance().getCachedAppConfig();
        if (cached != null && serverTime > 0L && cached.serverTime == serverTime) {
            this.serverTime = cached.serverTime;
            this.fetchedElapsedMs = cached.fetchedElapsedMs;
        } else {
            this.serverTime = serverTime > 0L ? serverTime : System.currentTimeMillis();
            this.fetchedElapsedMs = android.os.SystemClock.elapsedRealtime();
        }
        this.maintenanceTimerStyle = EveBackendClient.normalizeMaintenanceTimerStyle(maintenanceTimerStyle);
        this.expiryRecheckTriggered = false;
        this.countdownFirstBind = true;

        bindEtaDisplay();
        bindVisual();
        updateSwitchAccountVisibility();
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
        if (previewMode) {
            return super.onBackPressed(invoked);
        }
        // Non-dismissible while maintenance is active for non-admin users.
        return false;
    }

    @Override
    public boolean isSwipeBackEnabled(android.view.MotionEvent event) {
        return previewMode;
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
        centerLayout = center;

        visualContainer = new FrameLayout(context);
        visualContainer.setSoundEffectsEnabled(false);
        visualContainer.setOnClickListener(v -> handleVisualTap());

        visualAvatarDrawable = new AvatarDrawable();

        defaultLottieView = new RLottieImageView(context);
        defaultLottieView.setAutoRepeat(true);
        defaultLottieView.setVisibility(View.GONE);
        visualContainer.addView(defaultLottieView, LayoutHelper.createFrame(VISUAL_SIZE_DP, VISUAL_SIZE_DP, Gravity.CENTER));

        visualAvatarView = new BackupImageView(context);
        visualAvatarView.setAspectFit(true);
        visualAvatarView.setRoundRadius(0);
        visualAvatarView.setClipToOutline(false);
        visualContainer.addView(visualAvatarView, LayoutHelper.createFrame(VISUAL_SIZE_DP, VISUAL_SIZE_DP, Gravity.CENTER));

        visualEmojiView = EveAnimatedEmojiHelper.createEmojiTextView(context);
        visualEmojiView.setCacheType(org.telegram.ui.Components.AnimatedEmojiDrawable.CACHE_TYPE_EVE_VISUAL_HD);
        visualEmojiView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, VISUAL_EMOJI_SIZE_DP);
        visualEmojiView.setGravity(Gravity.CENTER);
        visualEmojiView.setVisibility(View.GONE);
        visualContainer.addView(visualEmojiView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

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

        etaPrefixView = new TextView(context);
        etaPrefixView.setText("Back in ");
        etaPrefixView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        etaPrefixView.setTypeface(AndroidUtilities.bold());
        etaPrefixView.setGravity(Gravity.CENTER_VERTICAL);
        etaPillContainer.addView(etaPrefixView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        etaCountdownView = createCountdownAnimatedTextView(context, 28);
        etaPillContainer.addView(etaCountdownView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 38));
        center.addView(etaPillContainer, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        splitTimerContainer = new LinearLayout(context);
        splitTimerContainer.setOrientation(LinearLayout.HORIZONTAL);
        splitTimerContainer.setGravity(Gravity.CENTER);
        splitTimerContainer.setVisibility(View.GONE);
        splitHourView = createCountdownAnimatedTextView(context, 26);
        splitMinView = createCountdownAnimatedTextView(context, 26);
        splitSecView = createCountdownAnimatedTextView(context, 26);
        splitTimerContainer.addView(buildSplitColumn(context, splitHourView, "HRS", 0), LayoutHelper.createLinear(60, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        splitTimerContainer.addView(buildSplitColumn(context, splitMinView, "MIN", 1), LayoutHelper.createLinear(60, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        splitTimerContainer.addView(buildSplitColumn(context, splitSecView, "SEC", 2), LayoutHelper.createLinear(60, LayoutHelper.WRAP_CONTENT));
        center.addView(splitTimerContainer, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 16));

        etaBadgeView = new TextView(context);
        etaBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        etaBadgeView.setTypeface(AndroidUtilities.bold());
        etaBadgeView.setGravity(Gravity.CENTER);
        etaBadgeView.setPadding(dp(12), dp(6), dp(12), dp(6));
        center.addView(etaBadgeView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 24));

        switchAccountButton = new TextView(context);
        switchAccountButton.setText("Switch Account");
        switchAccountButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        switchAccountButton.setTypeface(AndroidUtilities.bold());
        switchAccountButton.setGravity(Gravity.CENTER);
        switchAccountButton.setPadding(dp(24), 0, dp(24), 0);
        switchAccountButton.setOnClickListener(v -> handleSwitchAccount());
        switchAccountButton.setVisibility(!previewMode && shouldShowSwitchAccountButton() ? View.VISIBLE : View.GONE);
        if (!previewMode && !deviceAdminListenerRegistered) {
            EveAuthManager.getInstance().addDeviceAdminStateListener(deviceAdminStateListener);
            deviceAdminListenerRegistered = true;
        }
        center.addView(switchAccountButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 0, 8, 0, 0));

        closePreviewButton = new TextView(context);
        closePreviewButton.setText("Close Preview");
        closePreviewButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        closePreviewButton.setTypeface(AndroidUtilities.bold());
        closePreviewButton.setGravity(Gravity.CENTER);
        closePreviewButton.setPadding(dp(24), 0, dp(24), 0);
        closePreviewButton.setOnClickListener(v -> finishFragment());
        closePreviewButton.setVisibility(previewMode ? View.VISIBLE : View.GONE);
        center.addView(closePreviewButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 0, 10, 0, 0));

        root.addView(center, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        premiumEffectOverlay = new View(context) {
            @Override
            protected void onDraw(@NonNull Canvas canvas) {
                super.onDraw(canvas);
                if (premiumEffectReceiver == null || centerLayout == null || visualContainer == null) {
                    return;
                }
                float stickerW = dp(VISUAL_SIZE_DP);
                float stickerCenterX = centerLayout.getX() + visualContainer.getX() + visualContainer.getWidth() / 2f;
                float stickerCenterY = centerLayout.getY() + visualContainer.getY() + visualContainer.getHeight() / 2f;
                float effectSize = stickerW * 1.5f;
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
                        AndroidUtilities.runOnUIThread(EveMaintenanceFragment.this::stopPremiumStickerEffect);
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
        root.addView(premiumEffectOverlay, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        bindVisual();
        bindEtaDisplay();
        applyColors(rp);

        fragmentView = root;
        return root;
    }

    private static AnimatedTextView createCountdownAnimatedTextView(Context context, int sizeDp) {
        AnimatedTextView tv = new AnimatedTextView(context, false, true, true);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextSize(dp(sizeDp));
        tv.getPaint().setFontFeatureSettings("tnum");
        tv.setGravity(Gravity.CENTER);
        tv.setAnimationProperties(0.32f, 0, 260, CubicBezierInterpolator.EASE_OUT_QUINT);
        return tv;
    }

    private LinearLayout buildSplitColumn(Context context, AnimatedTextView numberView, String captionText, int index) {
        LinearLayout col = new LinearLayout(context);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.addView(numberView, LayoutHelper.createLinear(56, 34, Gravity.CENTER_HORIZONTAL));
        TextView cap = new TextView(context);
        cap.setText(captionText);
        cap.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        cap.setTypeface(AndroidUtilities.bold());
        cap.setLetterSpacing(0.08f);
        cap.setGravity(Gravity.CENTER);
        splitCaptions[index] = cap;
        col.addView(cap, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 2, 0, 0));
        return col;
    }

    private void bindEtaDisplay() {
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        AndroidUtilities.cancelRunOnUIThread(expiryRecheckRunnable);
        if (etaPillContainer == null || etaBadgeView == null || etaCountdownView == null) {
            return;
        }
        if (maintenanceEndAt > 0L) {
            etaBadgeView.setVisibility(View.GONE);
            applyTimerStyleLayoutAndColors(getResourceProvider());
            tickCountdown();
        } else {
            etaPillContainer.setVisibility(View.GONE);
            if (splitTimerContainer != null) {
                splitTimerContainer.setVisibility(View.GONE);
            }
            if (TextUtils.isEmpty(maintenanceEta)) {
                etaBadgeView.setVisibility(View.GONE);
            } else {
                etaBadgeView.setText("Estimated return: " + maintenanceEta);
                etaBadgeView.setVisibility(View.VISIBLE);
            }
        }
    }

    private void applyTimerStyleLayoutAndColors(Theme.ResourcesProvider rp) {
        if (etaPillContainer == null || etaCountdownView == null) {
            return;
        }
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        String style = EveBackendClient.normalizeMaintenanceTimerStyle(maintenanceTimerStyle);
        boolean activeCountdown = maintenanceEndAt > 0L;

        if (!activeCountdown) {
            etaPillContainer.setVisibility(View.GONE);
            if (splitTimerContainer != null) {
                splitTimerContainer.setVisibility(View.GONE);
            }
            return;
        }

        if ("split_columns".equals(style)) {
            etaPillContainer.setVisibility(View.GONE);
            if (splitTimerContainer != null) {
                splitTimerContainer.setVisibility(View.VISIBLE);
            }
            if (splitHourView != null) splitHourView.setTextColor(black);
            if (splitMinView != null) splitMinView.setTextColor(black);
            if (splitSecView != null) splitSecView.setTextColor(black);
            for (TextView cap : splitCaptions) {
                if (cap != null) cap.setTextColor(gray);
            }
            return;
        }

        if (splitTimerContainer != null) {
            splitTimerContainer.setVisibility(View.GONE);
        }
        etaPillContainer.setVisibility(View.VISIBLE);
        etaCountdownView.setTextColor(black);
        etaCountdownView.setGravity(Gravity.CENTER);

        LinearLayout.LayoutParams countdownLp = (LinearLayout.LayoutParams) etaCountdownView.getLayoutParams();
        if ("digital_units".equals(style)) {
            etaPillContainer.setBackground(null);
            etaPillContainer.setPadding(0, dp(4), 0, dp(4));
            if (etaPrefixView != null) etaPrefixView.setVisibility(View.GONE);
            etaCountdownView.setTextSize(dp(22));
            if (countdownLp != null) {
                countdownLp.width = dp(240);
                countdownLp.height = dp(34);
                etaCountdownView.setLayoutParams(countdownLp);
            }
        } else if ("compact_inline".equals(style)) {
            etaPillContainer.setBackground(null);
            etaPillContainer.setPadding(0, dp(4), 0, dp(4));
            if (etaPrefixView != null) {
                etaPrefixView.setVisibility(View.VISIBLE);
                etaPrefixView.setText("Back in ");
                etaPrefixView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
                etaPrefixView.setTextColor(black);
            }
            etaCountdownView.setTextSize(dp(17));
            if (countdownLp != null) {
                countdownLp.width = dp(92);
                countdownLp.height = dp(28);
                etaCountdownView.setLayoutParams(countdownLp);
            }
        } else if ("soft_pill".equals(style)) {
            etaPillContainer.setBackground(Theme.createRoundRectDrawable(dp(16), Theme.multAlpha(black, 0.06f)));
            etaPillContainer.setPadding(dp(16), dp(8), dp(16), dp(8));
            if (etaPrefixView != null) {
                etaPrefixView.setVisibility(View.VISIBLE);
                etaPrefixView.setText("Back in ");
                etaPrefixView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
                etaPrefixView.setTextColor(Theme.multAlpha(black, 0.78f));
            }
            etaCountdownView.setTextSize(dp(15));
            if (countdownLp != null) {
                countdownLp.width = dp(84);
                countdownLp.height = dp(24);
                etaCountdownView.setLayoutParams(countdownLp);
            }
        } else {
            // minimal_bold (Default): borderless bold primary numerals, centered, zero jitter
            etaPillContainer.setBackground(null);
            etaPillContainer.setPadding(0, dp(4), 0, dp(4));
            if (etaPrefixView != null) etaPrefixView.setVisibility(View.GONE);
            etaCountdownView.setTextSize(dp(28));
            if (countdownLp != null) {
                countdownLp.width = dp(180);
                countdownLp.height = dp(38);
                etaCountdownView.setLayoutParams(countdownLp);
            }
        }
    }

    private void tickCountdown() {
        if (destroyed || maintenanceEndAt <= 0L || etaCountdownView == null) {
            return;
        }
        long remainingMs = Math.max(0L, maintenanceEndAt - getAuthoritativeNowMs());
        boolean animate = !countdownFirstBind;
        String style = EveBackendClient.normalizeMaintenanceTimerStyle(maintenanceTimerStyle);

        if ("digital_units".equals(style)) {
            etaCountdownView.setText(formatDigitalUnits(remainingMs), animate, false);
        } else {
            etaCountdownView.setText(formatCountdown(remainingMs), animate, false);
        }
        if ("split_columns".equals(style) && splitHourView != null && splitMinView != null && splitSecView != null) {
            long[] parts = splitCountdownParts(remainingMs);
            splitHourView.setText(String.format(java.util.Locale.US, "%02d", parts[0]), animate, false);
            splitMinView.setText(String.format(java.util.Locale.US, "%02d", parts[1]), animate, false);
            splitSecView.setText(String.format(java.util.Locale.US, "%02d", parts[2]), animate, false);
        }
        countdownFirstBind = false;

        if (remainingMs <= 0L) {
            if (!previewMode && !expiryRecheckTriggered) {
                expiryRecheckTriggered = true;
                long jitterMs = computeExpiryRecheckJitterMs(expiryJitterRandom);
                AndroidUtilities.cancelRunOnUIThread(expiryRecheckRunnable);
                AndroidUtilities.runOnUIThread(expiryRecheckRunnable, jitterMs);
            }
            return;
        }
        long rem = remainingMs % 1000L;
        long delayMs = (rem > 0L ? rem : 1000L) + 25L;
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        AndroidUtilities.runOnUIThread(countdownTicker, delayMs);
    }

    private void bindVisual() {
        if (visualAvatarView == null || defaultLottieView == null) {
            return;
        }
        String effectiveVisual = !TextUtils.isEmpty(activePoolVisual) ? activePoolVisual : maintenanceAvatarEmoji;
        String bindKey = (maintenanceAvatarUrl != null ? maintenanceAvatarUrl : "") + "|" + (effectiveVisual != null ? effectiveVisual : "");
        if (Objects.equals(bindKey, lastBoundVisualKey)) {
            return;
        }
        lastBoundVisualKey = bindKey;
        final int nonce = ++visualBindNonce;
        stopPremiumStickerEffect();
        clearPreloadedTapEffect();
        resolvedStickerDocument = null;
        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(effectiveVisual);
        boolean isAnimDescriptor = animSpec != null;
        boolean hasUrl = !TextUtils.isEmpty(maintenanceAvatarUrl);
        boolean hasEmoji = !TextUtils.isEmpty(effectiveVisual);

        if (isAnimDescriptor && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            defaultLottieView.stopAnimation();
            defaultLottieView.setVisibility(View.GONE);
            if (visualEmojiView != null) {
                visualEmojiView.setVisibility(View.GONE);
            }
            visualAvatarView.setVisibility(View.VISIBLE);
            visualAvatarView.setRoundRadius(0);
            visualAvatarView.setClipToOutline(false);
            visualAvatarView.setOutlineProvider(null);
            visualAvatarView.setAspectFit(true);

            if (animSpec.isSticker) {
                visualAvatarView.setAnimatedEmojiDrawable(null);
                visualAvatarView.getImageReceiver().setDelegate(null);
                visualAvatarView.getImageReceiver().clearImage();
                EveAdminAvatarChrome.resolveStickerDocument(currentAccount, animSpec, doc -> {
                    if (destroyed || nonce != visualBindNonce) {
                        return;
                    }
                    if (doc == null) {
                        visualAvatarView.setVisibility(View.GONE);
                        bindFallbackVisual(hasUrl, effectiveVisual);
                        return;
                    }
                    resolvedStickerDocument = doc;
                    preloadTapEffectForDocument(doc);
                    bindChatGradeStickerDocument(doc, nonce, hasUrl, effectiveVisual);
                });
            } else {
                visualAvatarView.getImageReceiver().setDelegate(null);
                visualAvatarView.getImageReceiver().clearImage();
                int adaptiveColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, getResourceProvider());
                visualAvatarView.setEmojiColorFilter(new PorterDuffColorFilter(adaptiveColor, PorterDuff.Mode.SRC_IN));
                AnimatedEmojiDrawable emojiDrawable = new AnimatedEmojiDrawable(
                        AnimatedEmojiDrawable.CACHE_TYPE_EVE_VISUAL_HD, currentAccount, animSpec.documentId);
                visualAvatarView.setAnimatedEmojiDrawable(emojiDrawable);
                TLRPC.Document emojiDoc = emojiDrawable.getDocument();
                if (emojiDoc != null) {
                    preloadTapEffectForDocument(emojiDoc);
                }
            }
        } else if (hasEmoji && !isAnimDescriptor && visualEmojiView != null) {
            defaultLottieView.stopAnimation();
            defaultLottieView.setVisibility(View.GONE);
            visualAvatarView.setAnimatedEmojiDrawable(null);
            visualAvatarView.getImageReceiver().clearImage();
            visualAvatarView.setVisibility(View.GONE);
            visualEmojiView.setVisibility(View.VISIBLE);
            EveAnimatedEmojiHelper.bindText(visualEmojiView, effectiveVisual);
            preloadTapEffectForEmoji(effectiveVisual);
        } else {
            bindFallbackVisual(hasUrl, effectiveVisual);
        }
    }

    private void bindChatGradeStickerDocument(
            @NonNull TLRPC.Document doc,
            int nonce,
            boolean hasUrlFallback,
            @Nullable String effectiveVisual) {
        if (destroyed || visualAvatarView == null || nonce != visualBindNonce) {
            return;
        }
        boolean isWebm = MessageObject.isVideoStickerDocument(doc) || "video/webm".equals(doc.mime_type);
        boolean isTgs = MessageObject.isAnimatedStickerDocument(doc, true) || "application/x-tgsticker".equals(doc.mime_type);
        String ext = isWebm ? "webm" : (isTgs ? "tgs" : "webp");
        String filter = isWebm
                ? (VISUAL_SIZE_DP + "_" + VISUAL_SIZE_DP + "_" + ImageLoader.AUTOPLAY_FILTER)
                : (VISUAL_SIZE_DP + "_" + VISUAL_SIZE_DP);
        SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(doc, Theme.key_windowBackgroundWhiteGrayIcon, 0.2f);
        if (svgThumb != null) {
            svgThumb.overrideWidthAndHeight(512, 512);
        }
        ImageReceiver ir = visualAvatarView.getImageReceiver();
        ir.setAspectFit(true);
        ir.setInvalidateAll(true);
        ir.setAllowStartAnimation(true);
        ir.setAllowStartLottieAnimation(true);
        ir.setAutoRepeat(1);
        ir.setAutoRepeatCount(-1);
        ir.setAllowDecodeSingleFrame(true);
        ir.setRoundRadius(0);
        ir.setDelegate(new ImageReceiver.ImageReceiverDelegate() {
            @Override
            public void didSetImage(ImageReceiver imageReceiver, boolean set, boolean thumb, boolean memCache) {
                if (destroyed || nonce != visualBindNonce || thumb) {
                    return;
                }
                if (!set) {
                    visualAvatarView.setVisibility(View.GONE);
                    bindFallbackVisual(hasUrlFallback, effectiveVisual);
                }
            }
        });
        ir.setImage(ImageLocation.getForDocument(doc), filter, null, null, svgThumb, doc.size, ext, doc, 1);
    }

    private void startDefaultLottie() {
        if (defaultLottieView == null) {
            return;
        }
        defaultLottieView.setVisibility(View.VISIBLE);
        try {
            defaultLottieView.setAnimation(R.raw.utyan_empty, VISUAL_SIZE_DP, VISUAL_SIZE_DP);
            defaultLottieView.setAutoRepeat(true);
            defaultLottieView.playAnimation();
        } catch (Throwable ignored) {
            // Robolectric library unit tests omit assets/lottie_meta.bin.
        }
    }

    private void bindFallbackVisual(boolean allowImageFallback, @Nullable String effectiveVisual) {
        if (visualAvatarView == null || defaultLottieView == null) {
            return;
        }
        boolean hasUrl = !TextUtils.isEmpty(maintenanceAvatarUrl);
        boolean isAnimDescriptor = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(effectiveVisual) != null;
        boolean hasPlainEmoji = !TextUtils.isEmpty(effectiveVisual) && !isAnimDescriptor;
        if (allowImageFallback && (hasUrl || hasPlainEmoji)) {
            defaultLottieView.stopAnimation();
            defaultLottieView.setVisibility(View.GONE);
            if (visualEmojiView != null) {
                visualEmojiView.setVisibility(View.GONE);
            }
            visualAvatarView.setAnimatedEmojiDrawable(null);
            visualAvatarView.setVisibility(View.VISIBLE);
            EveAdminAvatarChrome.bindExamAvatar(
                    visualAvatarView,
                    visualAvatarDrawable,
                    "eve_maintenance_visual",
                    "Maintenance",
                    maintenanceAvatarUrl,
                    hasPlainEmoji ? effectiveVisual : "",
                    4,
                    VISUAL_SIZE_DP,
                    getResourceProvider());
            return;
        }
        visualAvatarView.setAnimatedEmojiDrawable(null);
        visualAvatarView.getImageReceiver().clearImage();
        visualAvatarView.setVisibility(View.GONE);
        if (visualEmojiView != null) {
            visualEmojiView.setVisibility(View.GONE);
        }
        startDefaultLottie();
    }

    private void preloadTapEffectForDocument(@Nullable TLRPC.Document stickerDoc) {
        if (destroyed || stickerDoc == null) {
            return;
        }
        TLRPC.VideoSize premEffect = MessageObject.getPremiumStickerAnimation(stickerDoc);
        if (premEffect != null) {
            preloadTapEffect(stickerDoc, premEffect);
            return;
        }
        String emoticon = MessageObject.findAnimatedEmojiEmoticon(stickerDoc, null);
        TLRPC.Document emojiEffect = EveAdminAvatarChrome.findInteractiveEmojiEffectDocument(currentAccount, emoticon);
        if (emojiEffect != null) {
            preloadTapEffect(emojiEffect, null);
        }
    }

    private void preloadTapEffectForEmoji(@Nullable String emoji) {
        if (destroyed || TextUtils.isEmpty(emoji)) {
            return;
        }
        TLRPC.Document emojiEffect = EveAdminAvatarChrome.findInteractiveEmojiEffectDocument(currentAccount, emoji);
        if (emojiEffect != null) {
            preloadTapEffect(emojiEffect, null);
        }
    }

    private void preloadTapEffect(@NonNull TLRPC.Document doc, @Nullable TLRPC.VideoSize effectVideoSize) {
        preloadedEffectDoc = doc;
        preloadedEffectVideoSize = effectVideoSize;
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
                preloadEffectReceiver.setUniqKeyPrefix("preload_eve_maint_" + doc.id + "_");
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

    private void clearPreloadedTapEffect() {
        preloadedEffectDoc = null;
        preloadedEffectVideoSize = null;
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

    private void handleVisualTap() {
        if (destroyed || visualContainer == null) {
            return;
        }
        TLRPC.Document effectDoc = preloadedEffectDoc;
        TLRPC.VideoSize effectVideoSize = preloadedEffectVideoSize;
        if (effectDoc == null) {
            if (visualAvatarView != null && visualAvatarView.getVisibility() == View.VISIBLE) {
                TLRPC.Document stickerDoc = resolvedStickerDocument;
                if (stickerDoc == null && visualAvatarView.getAnimatedEmojiDrawable() != null) {
                    stickerDoc = visualAvatarView.getAnimatedEmojiDrawable().getDocument();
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
            } else if (visualEmojiView != null && visualEmojiView.getVisibility() == View.VISIBLE) {
                String activeEmoji = !TextUtils.isEmpty(activePoolVisual) ? activePoolVisual : maintenanceAvatarEmoji;
                effectDoc = EveAdminAvatarChrome.findInteractiveEmojiEffectDocument(currentAccount, activeEmoji);
            }
        }

        // Only trigger bounce, haptics, and effect overlay when the visual actually has a hidden/interactive effect.
        if (effectDoc == null) {
            return;
        }

        try {
            visualContainer.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
        } catch (Throwable ignored) {
        }
        visualContainer.animate().cancel();
        visualContainer.animate()
                .scaleX(0.91f)
                .scaleY(0.91f)
                .setDuration(85)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT)
                .withEndAction(() -> {
                    if (!destroyed && visualContainer != null) {
                        visualContainer.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(260)
                                .setInterpolator(CubicBezierInterpolator.EASE_OUT_BACK)
                                .start();
                    }
                })
                .start();

        playTapEffect(effectDoc, effectVideoSize);
    }

    private void playTapEffect(@NonNull TLRPC.Document doc, @Nullable TLRPC.VideoSize effectVideoSize) {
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
        premiumEffectReceiver.setUniqKeyPrefix((++effectPlayNonce) + "_eve_maint_");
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

    private void applyColors(Theme.ResourcesProvider rp) {
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int secondaryBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
        int secondaryText = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);

        if (fragmentView != null) {
            fragmentView.setBackgroundColor(bg);
        }
        applyTimerStyleLayoutAndColors(rp);
        if (etaBadgeView != null) {
            etaBadgeView.setBackground(Theme.createRoundRectDrawable(dp(12), Theme.multAlpha(black, 0.06f)));
            etaBadgeView.setTextColor(black);
        }

        titleView.setTextColor(black);
        messageView.setTextColor(gray);

        if (switchAccountButton != null) {
            switchAccountButton.setTextColor(secondaryText);
            switchAccountButton.setBackground(Theme.AdaptiveRipple.filledRect(secondaryBg, 14));
        }
        if (closePreviewButton != null) {
            closePreviewButton.setTextColor(secondaryText);
            closePreviewButton.setBackground(Theme.AdaptiveRipple.filledRect(secondaryBg, 14));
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
        int freeSlot = EveTelegramSessionManager.getInstance().findAvailableAccountSlotForLogin();
        boolean canAddAccount = freeSlot >= 0 && activity instanceof LaunchActivity;
        if (activatedSlots.size() > 1 && activity instanceof LaunchActivity) {
            Theme.ResourcesProvider rp = getResourceProvider();
            int extra = canAddAccount ? 1 : 0;
            CharSequence[] labels = new CharSequence[activatedSlots.size() + extra];
            for (int idx = 0; idx < activatedSlots.size(); idx++) {
                int slot = activatedSlots.get(idx);
                labels[idx] = slot == currentAccount
                        ? ("Telegram Account " + (slot + 1) + " (Current)")
                        : ("Switch to Telegram Account " + (slot + 1));
            }
            if (canAddAccount) {
                labels[activatedSlots.size()] = "Add Telegram Account";
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(activity, rp);
            builder.setTitle("Switch Account");
            builder.setItems(labels, (d, which) -> {
                if (canAddAccount && which == activatedSlots.size()) {
                    EveTelegramSessionManager.getInstance().prepareFreeSlotForLogin(freeSlot);
                    org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(this, new org.telegram.ui.LoginActivity(freeSlot));
                } else {
                    int targetSlot = activatedSlots.get(which);
                    if (targetSlot != currentAccount && getParentActivity() instanceof LaunchActivity) {
                        ((LaunchActivity) getParentActivity()).switchToAccount(targetSlot, true);
                    }
                }
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
            showDialog(builder.create());
            return;
        }
        if (canAddAccount) {
            EveTelegramSessionManager.getInstance().prepareFreeSlotForLogin(freeSlot);
            org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(this, new org.telegram.ui.LoginActivity(freeSlot));
        } else if (getParentLayout() != null) {
            BulletinFactory.of(this)
                    .createSimpleBulletin(R.raw.info, "No other Telegram account available.")
                    .show();
        }
    }

    public static boolean shouldShowSwitchAccountButton() {
        if (EveAdminConfig.isAdminAvailable() || EveAdminConfig.isAdminPortalUnlocked()) {
            return true;
        }
        EveAuthManager auth = EveAuthManager.getInstance();
        return auth.isGoogleSignedInGloballyMemoryOnly() || auth.hasAnyVerifiedAdminProfileOnDevice();
    }

    private void updateSwitchAccountVisibility() {
        if (destroyed || switchAccountButton == null) {
            return;
        }
        switchAccountButton.setVisibility(!previewMode && shouldShowSwitchAccountButton() ? View.VISIBLE : View.GONE);
    }

    private void scheduleNextPoll() {
        if (previewMode || destroyed || !resumed) {
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(pollTicker);
        pollScheduled = true;
        AndroidUtilities.runOnUIThread(pollTicker, MAINTENANCE_POLL_INTERVAL_MS);
    }

    private void stopPolling() {
        pollScheduled = false;
        AndroidUtilities.cancelRunOnUIThread(pollTicker);
    }

    private void pollMaintenanceStatus() {
        pollScheduled = false;
        if (destroyed || !resumed) {
            return;
        }
        recheckMaintenanceInternal(true);
    }

    public void recheckMaintenance() {
        recheckMaintenanceInternal(false);
    }

    private void recheckMaintenanceInternal(boolean silentPoll) {
        if (previewMode || checking || switchingAccount || destroyed) {
            if (!previewMode && silentPoll && resumed && !destroyed) {
                scheduleNextPoll();
            }
            return;
        }
        checking = true;
        EveExamRepository.getInstance().fetchAppConfig(true, (cfg, err) -> {
            if (destroyed) return;
            checking = false;
            if (cfg == null) {
                if (!silentPoll && getParentLayout() != null) {
                    BulletinFactory.of(this).createErrorBulletin(
                            !TextUtils.isEmpty(err) ? err : "Could not reach server. Try again.").show();
                }
                if (resumed) {
                    scheduleNextPoll();
                }
                return;
            }
            long authoritativeNow = cfg.getAuthoritativeNowMs(android.os.SystemClock.elapsedRealtime());
            boolean expiredByEndAt = cfg.maintenanceEndAt > 0L && authoritativeNow >= cfg.maintenanceEndAt;
            if (!cfg.maintenanceMode || expiredByEndAt || EveAdminConfig.isAdminAvailable()) {
                stopPolling();
                AndroidUtilities.cancelRunOnUIThread(countdownTicker);
                if (onResolved != null) {
                    onResolved.run();
                }
                finishFragment();
            } else {
                if (hasDisplayedConfigChanged(cfg)) {
                    updateStatus(cfg.maintenanceMessage, cfg.maintenanceEta, cfg.maintenanceBannerType,
                            cfg.maintenanceAvatarUrl, cfg.maintenanceAvatarEmoji,
                            cfg.maintenanceEndAt, cfg.serverTime, cfg.maintenanceTimerStyle);
                }
                if (resumed) {
                    scheduleNextPoll();
                }
            }
        });
    }

    private boolean hasDisplayedConfigChanged(@NonNull EveBackendClient.AppConfigResult cfg) {
        String nextMsg = cfg.maintenanceMessage != null && !cfg.maintenanceMessage.trim().isEmpty()
                ? cfg.maintenanceMessage.trim()
                : maintenanceMessage;
        String nextEta = etaTrim(cfg.maintenanceEta);
        String nextType = "warning".equalsIgnoreCase(cfg.maintenanceBannerType) ? "warning" : "info";
        String nextUrl = cfg.maintenanceAvatarUrl != null ? cfg.maintenanceAvatarUrl.trim() : "";
        String nextEmoji = cfg.maintenanceAvatarEmoji != null ? cfg.maintenanceAvatarEmoji.trim() : "";
        String nextStyle = EveBackendClient.normalizeMaintenanceTimerStyle(cfg.maintenanceTimerStyle);
        return !TextUtils.equals(nextMsg, maintenanceMessage)
                || !TextUtils.equals(nextEta, maintenanceEta)
                || !TextUtils.equals(nextType, maintenanceBannerType)
                || !TextUtils.equals(nextUrl, maintenanceAvatarUrl)
                || !TextUtils.equals(nextEmoji, maintenanceAvatarEmoji)
                || Math.max(0L, cfg.maintenanceEndAt) != maintenanceEndAt
                || !TextUtils.equals(nextStyle, maintenanceTimerStyle);
    }

    public static long computeExpiryRecheckJitterMs(@Nullable java.util.Random rng) {
        if (rng == null) {
            return 0L;
        }
        return Math.max(0L, Math.min(EXPIRY_RECHECK_JITTER_MAX_MS, rng.nextInt((int) EXPIRY_RECHECK_JITTER_MAX_MS + 1)));
    }

    public static boolean isMaintenanceBlockedByActiveTest(@Nullable BaseFragment top) {
        if (top instanceof org.telegram.ui.eve.exams.EveTestPlayerFragment
                && ((org.telegram.ui.eve.exams.EveTestPlayerFragment) top).isAttemptActive()) {
            return true;
        }
        return org.telegram.ui.eve.exams.EveTestPlayerFragment.hasActiveAttemptInProgress();
    }

    public static boolean hasPendingAuthoritativeMaintenance() {
        if (EveAdminConfig.isAdminAvailable()) {
            return false;
        }
        EveBackendClient.AppConfigResult cfg = EveExamRepository.getInstance().getCachedAppConfig();
        if (cfg != null && cfg.maintenanceMode && !EveExamRepository.isCachedMaintenanceExpired(cfg)) {
            return true;
        }
        return EveBackendClient.getLastMaintenanceSignal() != null && (cfg == null || cfg.maintenanceMode);
    }

    public static void applyPendingMaintenanceIfNeeded(@Nullable org.telegram.ui.ActionBar.INavigationLayout layout) {
        if (layout == null || !hasPendingAuthoritativeMaintenance()) {
            return;
        }
        BaseFragment top = layout.getLastFragment();
        if (isMaintenanceBlockedByActiveTest(top) || top instanceof EveMaintenanceFragment) {
            return;
        }
        EveBackendClient.AppConfigResult cfg = EveExamRepository.getInstance().getCachedAppConfig();
        EveBackendClient.MaintenanceSignal signal = EveBackendClient.getLastMaintenanceSignal();
        String msg = (cfg != null && !TextUtils.isEmpty(cfg.maintenanceMessage))
                ? cfg.maintenanceMessage
                : (signal != null ? signal.message : "");
        String eta = cfg != null ? cfg.maintenanceEta : (signal != null ? signal.eta : "");
        String bannerType = cfg != null ? cfg.maintenanceBannerType : (signal != null ? signal.bannerType : "info");
        String avatarUrl = cfg != null ? cfg.maintenanceAvatarUrl : "";
        String avatarEmoji = cfg != null ? cfg.maintenanceAvatarEmoji : "";
        long endAt = cfg != null && cfg.maintenanceEndAt > 0L
                ? cfg.maintenanceEndAt
                : (signal != null ? signal.endAt : 0L);
        long serverNow = cfg != null && cfg.serverTime > 0L
                ? cfg.serverTime
                : (signal != null ? signal.serverNow : 0L);
        String timerStyle = cfg != null
                ? cfg.maintenanceTimerStyle
                : (signal != null ? signal.maintenanceTimerStyle : "minimal_bold");
        layout.presentFragment(new EveMaintenanceFragment(
                msg, eta, bannerType, avatarUrl, avatarEmoji, endAt, serverNow, timerStyle, null));
    }

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        updateSwitchAccountVisibility();
        if (defaultLottieView != null && defaultLottieView.getVisibility() == View.VISIBLE) {
            defaultLottieView.playAnimation();
        }
        if (maintenanceEndAt > 0L) {
            tickCountdown();
        }
        scheduleNextPoll();
    }

    @Override
    public void onPause() {
        resumed = false;
        stopPolling();
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        AndroidUtilities.cancelRunOnUIThread(expiryRecheckRunnable);
        stopPremiumStickerEffect();
        if (defaultLottieView != null) {
            defaultLottieView.stopAnimation();
        }
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        resumed = false;
        if (deviceAdminListenerRegistered) {
            EveAuthManager.getInstance().removeDeviceAdminStateListener(deviceAdminStateListener);
            deviceAdminListenerRegistered = false;
        }
        stopPolling();
        AndroidUtilities.cancelRunOnUIThread(countdownTicker);
        AndroidUtilities.cancelRunOnUIThread(expiryRecheckRunnable);
        stopPremiumStickerEffect();
        clearPreloadedTapEffect();
        if (defaultLottieView != null) {
            defaultLottieView.stopAnimation();
        }
        super.onFragmentDestroy();
    }
}
