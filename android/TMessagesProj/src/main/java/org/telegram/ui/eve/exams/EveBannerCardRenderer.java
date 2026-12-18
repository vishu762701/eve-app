package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RoundRectShape;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.eve.admin.EveAdminAvatarChrome;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shared Telegram-native banner card renderer supporting:
 * - Static images (JPEG/PNG/WebP) with preset aspect ratios & failure placeholder
 * - Animated GIFs (via FileLoader.IMAGE_TYPE_ANIMATION + centerCrop)
 * - Muted videos (>= 50% visibility playback, off-screen/background pause, Data Saver & Reduce Motion poster fallback)
 * - Telegram Sticker / Animated Emoji Festival Wishes (via EveAdminAvatarChrome)
 * - Live Countdown cards (Asia/Kolkata / targetAt UTC against authoritative server clock)
 * - 2 Link Display Modes (hidden full-card tap vs custom_name >= 48dp CTA button)
 * - Session-batched >= 1s @ >= 50% visibility impression & click tracking
 */
public final class EveBannerCardRenderer {

    private static final String BANNER_MEDIA_CACHE_DIR = "eve_banner_media";
    private static final long MAX_VIDEO_CACHE_BYTES = 40L * 1024L * 1024L;
    private static final long MAX_SINGLE_BANNER_BYTES = 24L * 1024L * 1024L;

    private static final ExecutorService VIDEO_FETCH_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ConcurrentHashMap<String, List<BannerDownloadListener>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, File> VERIFIED_VIDEO_CACHE = new ConcurrentHashMap<>();

    private interface BannerDownloadListener {
        void onComplete(@Nullable File cachedFile);
    }

    public static final class CardHandle {
        public final FrameLayout card;
        private final BackupImageView mediaImageView;
        private final TextureView videoTexture;
        private final LinearLayout wishContentBox;
        private final BackupImageView wishStickerView;
        private final TextView wishEmojiFallback;
        private final TextView wishTitleView;
        private final TextView wishSubtitleView;
        private final TextView countdownTimerView;
        private final TextView placeholderView;
        private final TextView ctaButton;
        @Nullable private final Theme.ResourcesProvider rp;
        private final boolean previewMode;

        @Nullable private VideoPlayer player;
        @Nullable private EveAdminModels.BannerItem boundBanner;
        private String boundKey = "";
        private String boundVideoPath = "";
        private float visibleRatio = 0f;
        private boolean isResumed = true;
        private boolean trackingEnabled = true;

        @Nullable private Runnable impressionRunnable;
        @Nullable private Runnable countdownTickRunnable;
        @Nullable private BaseFragment hostFragment;

        CardHandle(@NonNull Context context, @Nullable Theme.ResourcesProvider rp, boolean previewMode) {
            this.rp = rp;
            this.previewMode = previewMode;

            card = new FrameLayout(context);
            card.setClipToOutline(true);
            card.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(16));
                }
            });
            card.setBackgroundColor(Color.rgb(27, 36, 52));

            mediaImageView = new BackupImageView(context);
            mediaImageView.setAspectFit(false);
            mediaImageView.setRoundRadius(dp(16));
            card.addView(mediaImageView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            videoTexture = new TextureView(context);
            videoTexture.setVisibility(View.GONE);
            card.addView(videoTexture, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            wishContentBox = new LinearLayout(context);
            wishContentBox.setOrientation(LinearLayout.VERTICAL);
            wishContentBox.setGravity(Gravity.CENTER);
            wishContentBox.setPadding(dp(16), dp(12), dp(16), dp(12));
            wishContentBox.setVisibility(View.GONE);

            FrameLayout stickerFrame = new FrameLayout(context);
            wishStickerView = new BackupImageView(context);
            wishStickerView.setAspectFit(true);
            stickerFrame.addView(wishStickerView, LayoutHelper.createFrame(68, 68, Gravity.CENTER));
            wishEmojiFallback = EveAnimatedEmojiHelper.createEmojiTextView(context);
            wishEmojiFallback.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 44);
            wishEmojiFallback.setGravity(Gravity.CENTER);
            wishEmojiFallback.setVisibility(View.GONE);
            stickerFrame.addView(wishEmojiFallback, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
            wishContentBox.addView(stickerFrame, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            countdownTimerView = new TextView(context);
            countdownTimerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22);
            countdownTimerView.setTypeface(AndroidUtilities.bold());
            countdownTimerView.setTextColor(Color.WHITE);
            countdownTimerView.setGravity(Gravity.CENTER);
            countdownTimerView.setVisibility(View.GONE);
            wishContentBox.addView(countdownTimerView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 2, 0, 4));

            wishTitleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            wishTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            wishTitleView.setTypeface(AndroidUtilities.bold());
            wishTitleView.setTextColor(Color.WHITE);
            wishTitleView.setGravity(Gravity.CENTER);
            wishTitleView.setMaxLines(2);
            wishTitleView.setEllipsize(TextUtils.TruncateAt.END);
            wishContentBox.addView(wishTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 2));

            wishSubtitleView = EveAnimatedEmojiHelper.createEmojiTextView(context);
            wishSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            wishSubtitleView.setTextColor(ColorUtils.setAlphaComponent(Color.WHITE, 225));
            wishSubtitleView.setGravity(Gravity.CENTER);
            wishSubtitleView.setMaxLines(2);
            wishSubtitleView.setEllipsize(TextUtils.TruncateAt.END);
            wishContentBox.addView(wishSubtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 2, 0, 0));

            card.addView(wishContentBox, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            placeholderView = new TextView(context);
            placeholderView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            placeholderView.setTypeface(AndroidUtilities.bold());
            placeholderView.setTextColor(ColorUtils.setAlphaComponent(Color.WHITE, 215));
            placeholderView.setGravity(Gravity.CENTER);
            placeholderView.setPadding(dp(20), dp(12), dp(20), dp(12));
            placeholderView.setVisibility(View.GONE);
            card.addView(placeholderView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            ctaButton = new TextView(context);
            ctaButton.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            ctaButton.setTypeface(AndroidUtilities.bold());
            ctaButton.setTextColor(Color.WHITE);
            ctaButton.setSingleLine(true);
            ctaButton.setEllipsize(TextUtils.TruncateAt.END);
            ctaButton.setGravity(Gravity.CENTER);
            ctaButton.setMinHeight(dp(48));
            ctaButton.setMinimumHeight(dp(48));
            ctaButton.setPadding(dp(16), dp(8), dp(16), dp(8));
            ctaButton.setBackground(Theme.createRoundRectDrawable(dp(24), Color.argb(190, 0, 0, 0)));
            ctaButton.setVisibility(View.GONE);
            card.addView(ctaButton, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START,
                    12, 8, 12, 10));
        }

        public void setTrackingEnabled(boolean enabled) {
            this.trackingEnabled = enabled;
        }

        public void bind(
                @NonNull EveAdminModels.BannerItem banner,
                @Nullable BaseFragment hostFragment,
                @Nullable byte[] localMediaBytes,
                @Nullable Uri localMediaUri,
                @Nullable String localMediaMime,
                @Nullable byte[] localPosterBytes) {
            this.boundBanner = banner;
            this.hostFragment = hostFragment;
            cancelTimers();
            releaseVideo();

            String a11yDesc = !TextUtils.isEmpty(banner.contentDescription)
                    ? banner.contentDescription
                    : banner.getEffectiveTitle();
            card.setContentDescription(!TextUtils.isEmpty(a11yDesc) ? a11yDesc : "Promotional banner");

            if (banner.isStickerWish()) {
                bindStickerWish(banner);
            } else if (banner.isCountdown()) {
                bindCountdown(banner);
            } else {
                bindMedia(banner, localMediaBytes, localMediaUri, localMediaMime, localPosterBytes);
            }

            bindActionAndCta(banner);
            updatePlaybackAndImpressionState();
        }

        private void bindStickerWish(@NonNull EveAdminModels.BannerItem banner) {
            mediaImageView.setVisibility(View.GONE);
            videoTexture.setVisibility(View.GONE);
            placeholderView.setVisibility(View.GONE);
            wishContentBox.setVisibility(View.VISIBLE);
            countdownTimerView.setVisibility(View.GONE);
            card.setBackground(createGradientBackground(banner.wishBgColors, Color.rgb(34, 48, 86), Color.rgb(74, 42, 104)));

            int stickerSizeDp = banner.customHeightDp > 0
                    ? Math.min(140, Math.max(48, banner.customHeightDp - 44))
                    : 68;
            if (wishStickerView.getParent() instanceof FrameLayout) {
                wishStickerView.setLayoutParams(LayoutHelper.createFrame(stickerSizeDp, stickerSizeDp, Gravity.CENTER));
            }
            boolean boundAnim = !TextUtils.isEmpty(banner.stickerDescriptor) && EveAdminAvatarChrome.bindTransparentAnimatedVisual(
                    wishStickerView,
                    "wish_" + banner.id,
                    banner.stickerDescriptor,
                    stickerSizeDp,
                    rp,
                    null,
                    () -> AndroidUtilities.runOnUIThread(() -> {
                        wishStickerView.setVisibility(View.GONE);
                        wishEmojiFallback.setVisibility(View.VISIBLE);
                        EveAnimatedEmojiHelper.bindText(wishEmojiFallback, "\u2728");
                    }));
            if (boundAnim) {
                wishStickerView.setVisibility(View.VISIBLE);
                wishEmojiFallback.setVisibility(View.GONE);
            } else {
                wishStickerView.setVisibility(View.GONE);
                wishEmojiFallback.setVisibility(View.VISIBLE);
                String fallbackGlyph = !TextUtils.isEmpty(banner.stickerDescriptor)
                        && !banner.stickerDescriptor.startsWith("tg_anim")
                        ? banner.stickerDescriptor
                        : "\u2728";
                EveAnimatedEmojiHelper.bindText(wishEmojiFallback, fallbackGlyph);
            }

            if (!TextUtils.isEmpty(banner.wishTitle)) {
                wishTitleView.setVisibility(View.VISIBLE);
                EveAnimatedEmojiHelper.bindText(wishTitleView, banner.wishTitle);
            } else {
                wishTitleView.setVisibility(View.GONE);
            }

            if (!TextUtils.isEmpty(banner.wishSubtitle)) {
                wishSubtitleView.setVisibility(View.VISIBLE);
                EveAnimatedEmojiHelper.bindText(wishSubtitleView, banner.wishSubtitle);
            } else {
                wishSubtitleView.setVisibility(View.GONE);
            }

            int bottomPad = EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME.equals(banner.linkDisplayMode)
                    && !TextUtils.isEmpty(banner.linkLabel) ? dp(58) : dp(12);
            wishContentBox.setPadding(dp(16), dp(12), dp(16), bottomPad);
        }

        private void bindCountdown(@NonNull EveAdminModels.BannerItem banner) {
            mediaImageView.setVisibility(View.GONE);
            videoTexture.setVisibility(View.GONE);
            placeholderView.setVisibility(View.GONE);
            wishStickerView.setVisibility(View.GONE);
            wishEmojiFallback.setVisibility(View.GONE);
            wishContentBox.setVisibility(View.VISIBLE);
            countdownTimerView.setVisibility(View.VISIBLE);
            card.setBackground(createGradientBackground(banner.wishBgColors, Color.rgb(22, 54, 92), Color.rgb(18, 92, 118)));

            if (!TextUtils.isEmpty(banner.wishTitle)) {
                wishTitleView.setVisibility(View.VISIBLE);
                EveAnimatedEmojiHelper.bindText(wishTitleView, banner.wishTitle);
            } else {
                wishTitleView.setVisibility(View.GONE);
            }
            if (!TextUtils.isEmpty(banner.wishSubtitle)) {
                wishSubtitleView.setVisibility(View.VISIBLE);
                EveAnimatedEmojiHelper.bindText(wishSubtitleView, banner.wishSubtitle);
            } else {
                wishSubtitleView.setVisibility(View.GONE);
            }
            int bottomPad = EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME.equals(banner.linkDisplayMode)
                    && !TextUtils.isEmpty(banner.linkLabel) ? dp(58) : dp(12);
            wishContentBox.setPadding(dp(16), dp(12), dp(16), bottomPad);

            startCountdownTick(banner);
        }

        private void startCountdownTick(@NonNull EveAdminModels.BannerItem banner) {
            Runnable tick = new Runnable() {
                @Override
                public void run() {
                    if (boundBanner == null || !boundBanner.id.equals(banner.id)) return;
                    long nowMs = EveExamRepository.getInstance().getAuthoritativeNowMs();
                    String txt = EveBannerActionRouter.formatCountdownText(
                            banner.targetAt, nowMs, banner.countdownExpiredMode, banner.countdownExpiredText);
                    countdownTimerView.setText(txt.isEmpty() ? "00:00:00" : txt);
                    if (banner.targetAt > nowMs) {
                        countdownTickRunnable = this;
                        AndroidUtilities.runOnUIThread(this, 1000L);
                    }
                }
            };
            tick.run();
        }

        private void bindMedia(
                @NonNull EveAdminModels.BannerItem banner,
                @Nullable byte[] localMediaBytes,
                @Nullable Uri localMediaUri,
                @Nullable String localMediaMime,
                @Nullable byte[] localPosterBytes) {
            wishContentBox.setVisibility(View.GONE);
            card.setBackground(null);
            card.setBackgroundColor(Color.rgb(27, 36, 52));

            String resolvedUrl = EveBackendClient.resolveMediaUrl(banner.imageUrl);
            String resolvedPosterUrl = EveBackendClient.resolveMediaUrl(
                    !TextUtils.isEmpty(banner.posterUrl) ? banner.posterUrl : banner.fallbackMediaUrl);

            if (banner.isVideo()) {
                boolean dataSaverOrReducedMotion = isDataSaverOrReduceMotionEnabled(card.getContext());
                if (dataSaverOrReducedMotion) {
                    videoTexture.setVisibility(View.GONE);
                    bindStaticOrPosterPreview(resolvedPosterUrl, localPosterBytes,
                            !TextUtils.isEmpty(banner.getEffectiveTitle()) ? banner.getEffectiveTitle() : "Promotional Video");
                    return;
                }
                if (localMediaUri != null) {
                    startVideoUriSafely(localMediaUri);
                    return;
                }
                if (!resolvedUrl.isEmpty()) {
                    String cacheKey = safeBannerFileKey(banner, resolvedUrl);
                    boundKey = cacheKey;
                    bindStaticOrPosterPreview(resolvedPosterUrl, localPosterBytes,
                            !TextUtils.isEmpty(banner.getEffectiveTitle()) ? banner.getEffectiveTitle() : "Loading banner...");
                    fetchVideoToCacheOnce(card.getContext(), cacheKey, resolvedUrl, cachedFile -> {
                        if (!cacheKey.equals(boundKey)) return;
                        if (cachedFile == null || !cachedFile.exists() || cachedFile.length() <= 0L) {
                            bindStaticOrPosterPreview(resolvedPosterUrl, localPosterBytes,
                                    !TextUtils.isEmpty(banner.getEffectiveTitle()) ? banner.getEffectiveTitle() : "Promo Banner");
                            return;
                        }
                        startVideoUriSafely(Uri.fromFile(cachedFile));
                    });
                    return;
                }
            }

            // Image or animated GIF
            videoTexture.setVisibility(View.GONE);
            placeholderView.setVisibility(View.GONE);
            mediaImageView.setVisibility(View.VISIBLE);
            installImageFailureFallback(banner);

            boolean isGif = banner.isGif() || "image/gif".equalsIgnoreCase(localMediaMime);
            if (localMediaBytes != null && localMediaBytes.length > 0) {
                if (isGif) {
                    bindLocalGifBytes(localMediaBytes);
                } else {
                    bindLocalBitmapBytes(localMediaBytes);
                }
            } else if (localMediaUri != null) {
                ImageLocation loc = ImageLocation.getForPath(localMediaUri.toString());
                if (loc != null && isGif) {
                    loc.imageType = FileLoader.IMAGE_TYPE_ANIMATION;
                }
                mediaImageView.setImage(loc, null, (Drawable) null, null);
            } else if (!resolvedUrl.isEmpty()) {
                ImageLocation loc = ImageLocation.getForPath(resolvedUrl);
                if (loc != null && isGif) {
                    loc.imageType = FileLoader.IMAGE_TYPE_ANIMATION;
                }
                mediaImageView.setImage(loc, null, (Drawable) null, null);
            } else {
                showStablePlaceholder(!TextUtils.isEmpty(banner.getEffectiveTitle()) ? banner.getEffectiveTitle() : "Banner Preview");
            }
        }

        private void installImageFailureFallback(@NonNull EveAdminModels.BannerItem banner) {
            mediaImageView.getImageReceiver().setDelegate((ir, set, thumb, memCache) -> {
                if (thumb) return;
                if (!set) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (boundBanner == null || !boundBanner.id.equals(banner.id)) return;
                        String fallback = !TextUtils.isEmpty(banner.getEffectiveTitle())
                                ? banner.getEffectiveTitle()
                                : "Banner unavailable";
                        showStablePlaceholder(fallback);
                    });
                } else {
                    AndroidUtilities.runOnUIThread(() -> placeholderView.setVisibility(View.GONE));
                }
            });
        }

        private void bindStaticOrPosterPreview(
                @Nullable String posterUrl,
                @Nullable byte[] localPosterBytes,
                @NonNull String fallbackLabel) {
            placeholderView.setVisibility(View.GONE);
            mediaImageView.setVisibility(View.VISIBLE);
            if (localPosterBytes != null && localPosterBytes.length > 0) {
                bindLocalBitmapBytes(localPosterBytes);
            } else if (!TextUtils.isEmpty(posterUrl)) {
                mediaImageView.getImageReceiver().setDelegate((ir, set, thumb, memCache) -> {
                    if (!thumb && !set) {
                        AndroidUtilities.runOnUIThread(() -> showStablePlaceholder(fallbackLabel));
                    }
                });
                mediaImageView.setImage(ImageLocation.getForPath(posterUrl), null, (Drawable) null, null);
            } else {
                showStablePlaceholder(fallbackLabel);
            }
        }

        private void showStablePlaceholder(@NonNull String text) {
            videoTexture.setVisibility(View.GONE);
            mediaImageView.setVisibility(View.GONE);
            placeholderView.setText(text);
            placeholderView.setVisibility(View.VISIBLE);
        }

        private void bindLocalBitmapBytes(@NonNull byte[] bytes) {
            final String keySnapshot = boundBanner != null ? boundBanner.id : "";
            Utilities.globalQueue.postRunnable(() -> {
                android.graphics.Bitmap decoded = null;
                try {
                    android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                    android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                    int sample = 1;
                    while (bounds.outWidth / (sample * 2) >= 1080 || bounds.outHeight / (sample * 2) >= 1080) {
                        sample *= 2;
                    }
                    opts.inSampleSize = sample;
                    decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                } catch (Throwable ignored) {}
                final android.graphics.Bitmap bmp = decoded;
                AndroidUtilities.runOnUIThread(() -> {
                    if (boundBanner == null || !keySnapshot.equals(boundBanner.id)) {
                        if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                        return;
                    }
                    if (bmp != null) {
                        mediaImageView.setImageBitmap(bmp);
                    } else {
                        showStablePlaceholder("Unable to preview image");
                    }
                });
            });
        }

        private void bindLocalGifBytes(@NonNull byte[] bytes) {
            final Context ctx = card.getContext();
            final String keySnapshot = boundBanner != null ? boundBanner.id : "";
            Utilities.globalQueue.postRunnable(() -> {
                File outFile = null;
                try {
                    File dir = resolveBannerMediaCacheDir(ctx);
                    if (dir != null) {
                        outFile = new File(dir, "preview_" + Math.abs(java.util.Arrays.hashCode(bytes)) + ".gif");
                        try (FileOutputStream fos = new FileOutputStream(outFile, false)) {
                            fos.write(bytes);
                            fos.flush();
                        }
                    }
                } catch (Throwable ignored) {
                    outFile = null;
                }
                final File finalFile = outFile;
                AndroidUtilities.runOnUIThread(() -> {
                    if (boundBanner == null || !keySnapshot.equals(boundBanner.id)) return;
                    if (finalFile != null && finalFile.exists()) {
                        ImageLocation loc = ImageLocation.getForPath(finalFile.getAbsolutePath());
                        if (loc != null) {
                            loc.imageType = FileLoader.IMAGE_TYPE_ANIMATION;
                        }
                        mediaImageView.setImage(loc, null, (Drawable) null, null);
                    } else {
                        bindLocalBitmapBytes(bytes);
                    }
                });
            });
        }

        private void startVideoUriSafely(@NonNull Uri uri) {
            try {
                String path = uri.toString();
                if (!path.equals(boundVideoPath) || player == null) {
                    releaseVideo();
                    boundVideoPath = path;
                    player = new VideoPlayer(false, true);
                    player.setDelegate(new VideoPlayer.VideoPlayerDelegate() {
                        @Override
                        public void onStateChanged(boolean playWhenReady, int playbackState) {}

                        @Override
                        public void onError(VideoPlayer p, Exception e) {
                            FileLog.e("EveBannerCardRenderer video error", e);
                            AndroidUtilities.runOnUIThread(() -> {
                                releaseVideo();
                                String poster = boundBanner != null
                                        ? EveBackendClient.resolveMediaUrl(!TextUtils.isEmpty(boundBanner.posterUrl) ? boundBanner.posterUrl : boundBanner.fallbackMediaUrl)
                                        : "";
                                bindStaticOrPosterPreview(poster, null, "Video preview unavailable");
                            });
                        }

                        @Override
                        public void onVideoSizeChanged(int width, int height, int unappliedRotationDegrees, float pixelWidthHeightRatio) {}

                        @Override
                        public void onRenderedFirstFrame() {
                            AndroidUtilities.runOnUIThread(() -> {
                                placeholderView.setVisibility(View.GONE);
                                mediaImageView.setVisibility(View.GONE);
                                videoTexture.setVisibility(View.VISIBLE);
                            });
                        }

                        @Override
                        public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture surfaceTexture) {}

                        @Override
                        public boolean onSurfaceDestroyed(android.graphics.SurfaceTexture surfaceTexture) {
                            return false;
                        }
                    });
                    player.setTextureView(videoTexture);
                    player.setLooping(true);
                    player.setMute(true);
                    player.preparePlayer(uri, "other");
                }
                updatePlaybackAndImpressionState();
            } catch (Throwable err) {
                FileLog.e("EveBannerCardRenderer startVideoUriSafely guarded", err);
                releaseVideo();
                showStablePlaceholder("Video preview unavailable");
            }
        }

        private void bindActionAndCta(@NonNull EveAdminModels.BannerItem banner) {
            boolean customMode = EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME.equals(banner.linkDisplayMode)
                    && !TextUtils.isEmpty(banner.linkLabel);
            boolean hasAction = banner.hasAction();
            View.OnClickListener tapListener = v -> {
                if (!previewMode && trackingEnabled) {
                    EveBannerSessionTracker.getInstance().recordClickIfEligible(banner.id);
                }
                EveBannerActionRouter.openBannerAction(hostFragment, card.getContext(), banner);
            };

            if (customMode) {
                ctaButton.setText(banner.linkLabel);
                ctaButton.setVisibility(View.VISIBLE);
                ctaButton.setClickable(hasAction);
                ctaButton.setOnClickListener(hasAction ? tapListener : null);
                card.setClickable(false);
                card.setOnClickListener(null);
            } else {
                ctaButton.setVisibility(View.GONE);
                ctaButton.setOnClickListener(null);
                card.setClickable(hasAction);
                card.setOnClickListener(hasAction ? tapListener : null);
            }
        }

        public void setVisibleRatio(float ratio) {
            this.visibleRatio = Math.max(0f, Math.min(1f, ratio));
            updatePlaybackAndImpressionState();
        }

        public void pause() {
            this.isResumed = false;
            updatePlaybackAndImpressionState();
        }

        public void resume() {
            this.isResumed = true;
            updatePlaybackAndImpressionState();
        }

        private void updatePlaybackAndImpressionState() {
            boolean visibleEnough = isResumed && visibleRatio >= EveBannerSessionTracker.MIN_VISIBLE_RATIO;
            if (player != null) {
                try {
                    if (visibleEnough || previewMode) {
                        player.setMute(true);
                        player.play();
                    } else {
                        player.pause();
                    }
                } catch (Throwable ignored) {}
            }
            if (!previewMode && trackingEnabled && visibleEnough && boundBanner != null) {
                if (impressionRunnable == null) {
                    final String idSnap = boundBanner.id;
                    impressionRunnable = () -> {
                        if (isResumed && visibleRatio >= EveBannerSessionTracker.MIN_VISIBLE_RATIO
                                && boundBanner != null && idSnap.equals(boundBanner.id)) {
                            EveBannerSessionTracker.getInstance().recordImpressionIfEligible(idSnap);
                            EveBannerSessionTracker.markDeviceBannerShown(
                                    boundBanner,
                                    EveExamRepository.getInstance().getAuthoritativeNowMs(),
                                    null);
                        }
                    };
                    AndroidUtilities.runOnUIThread(impressionRunnable, EveBannerSessionTracker.IMPRESSION_DWELL_MS);
                }
            } else if (impressionRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(impressionRunnable);
                impressionRunnable = null;
            }
        }

        private void cancelTimers() {
            if (impressionRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(impressionRunnable);
                impressionRunnable = null;
            }
            if (countdownTickRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(countdownTickRunnable);
                countdownTickRunnable = null;
            }
        }

        public void release() {
            cancelTimers();
            releaseVideo();
            boundBanner = null;
            boundKey = "";
        }

        private void releaseVideo() {
            boundVideoPath = "";
            if (player != null) {
                try {
                    player.releasePlayer(true);
                } catch (Throwable ignored) {}
                player = null;
            }
        }
    }

    @NonNull
    public static CardHandle createCard(
            @NonNull Context context,
            @Nullable Theme.ResourcesProvider rp,
            boolean previewMode) {
        return new CardHandle(context, rp, previewMode);
    }

    @NonNull
    public static Drawable createGradientBackground(@Nullable String rawColors, int defaultStart, int defaultEnd) {
        int[] parsed = parseHexColors(rawColors);
        final int start = parsed.length >= 1 ? parsed[0] : defaultStart;
        final int end = parsed.length >= 2 ? parsed[1] : defaultEnd;
        float r = dp(16);
        float[] radii = new float[] { r, r, r, r, r, r, r, r };
        ShapeDrawable shape = new ShapeDrawable(new RoundRectShape(radii, null, null));
        shape.setShaderFactory(new ShapeDrawable.ShaderFactory() {
            @Override
            public Shader resize(int width, int height) {
                return new LinearGradient(
                        0f, 0f, Math.max(1f, width), Math.max(1f, height),
                        start, end, Shader.TileMode.CLAMP);
            }
        });
        return shape;
    }

    @NonNull
    public static int[] parseHexColors(@Nullable String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new int[0];
        }
        String[] parts = raw.split(",");
        List<Integer> list = new ArrayList<>(2);
        for (String p : parts) {
            if (list.size() >= 2) break;
            String clean = p != null ? p.trim().replace("#", "") : "";
            if (clean.isEmpty()) continue;
            try {
                long v = Long.parseLong(clean, 16);
                int c = clean.length() <= 6
                        ? ColorUtils.setAlphaComponent((int) v, 255)
                        : (int) v;
                list.add(c);
            } catch (Throwable ignored) {}
        }
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    public static boolean isDataSaverOrReduceMotionEnabled(@Nullable Context context) {
        if (context == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.getRestrictBackgroundStatus() == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        try {
            float animScale = Settings.Global.getFloat(
                    context.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f);
            if (animScale == 0f) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @Nullable
    private static File resolveBannerMediaCacheDir(@Nullable Context ctx) {
        try {
            Context appCtx = ctx != null ? ctx.getApplicationContext() : ApplicationLoader.applicationContext;
            if (appCtx == null) return null;
            File base = appCtx.getCacheDir();
            if (base == null) return null;
            File dir = new File(base, BANNER_MEDIA_CACHE_DIR);
            if (!dir.exists()) dir.mkdirs();
            return dir;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @NonNull
    private static String safeBannerFileKey(@NonNull EveAdminModels.BannerItem banner, @NonNull String url) {
        String id = !TextUtils.isEmpty(banner.id) ? banner.id.trim() : Integer.toHexString(url.hashCode());
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < id.length() && clean.length() < 48; i++) {
            char c = id.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
                clean.append(c);
            } else {
                clean.append('_');
            }
        }
        if (clean.length() == 0) clean.append("banner_").append(Math.abs(url.hashCode()));
        return clean.toString();
    }

    private static void fetchVideoToCacheOnce(
            @Nullable Context ctx,
            @NonNull String cacheKey,
            @NonNull String remoteUrl,
            @NonNull BannerDownloadListener listener) {
        File memCached = VERIFIED_VIDEO_CACHE.get(cacheKey);
        if (memCached != null && memCached.exists()) {
            AndroidUtilities.runOnUIThread(() -> listener.onComplete(memCached));
            return;
        }
        final Context appCtx = ctx != null ? ctx.getApplicationContext() : ApplicationLoader.applicationContext;

        boolean shouldStartDownload = false;
        synchronized (IN_FLIGHT) {
            List<BannerDownloadListener> listeners = IN_FLIGHT.get(cacheKey);
            if (listeners == null) {
                listeners = new ArrayList<>();
                listeners.add(listener);
                IN_FLIGHT.put(cacheKey, listeners);
                shouldStartDownload = true;
            } else {
                listeners.add(listener);
            }
        }
        if (!shouldStartDownload) return;

        VIDEO_FETCH_EXECUTOR.execute(() -> {
            File dir = resolveBannerMediaCacheDir(appCtx);
            File target = dir != null ? new File(dir, cacheKey + ".mp4") : null;
            File tmp = dir != null ? new File(dir, cacheKey + ".tmp") : null;
            File resultFile = null;
            HttpURLConnection conn = null;
            try {
                if (target != null && target.exists() && target.isFile() && target.length() > 0L) {
                    target.setLastModified(System.currentTimeMillis());
                    VERIFIED_VIDEO_CACHE.put(cacheKey, target);
                    resultFile = target;
                } else if (dir != null && target != null && tmp != null) {
                    conn = (HttpURLConnection) new URL(remoteUrl).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(25000);
                    conn.setInstanceFollowRedirects(true);
                    int code = conn.getResponseCode();
                    if (code >= 200 && code < 300) {
                        long totalWritten = 0L;
                        byte[] buffer = new byte[16384];
                        try (InputStream is = conn.getInputStream();
                             FileOutputStream fos = new FileOutputStream(tmp, false)) {
                            int read;
                            while ((read = is.read(buffer)) != -1) {
                                totalWritten += read;
                                if (totalWritten > MAX_SINGLE_BANNER_BYTES) {
                                    throw new IllegalStateException("Banner video exceeds cap");
                                }
                                fos.write(buffer, 0, read);
                            }
                            fos.flush();
                        }
                        if (totalWritten > 0L && (tmp.renameTo(target) || (!target.exists() || target.delete()) && tmp.renameTo(target))) {
                            target.setLastModified(System.currentTimeMillis());
                            VERIFIED_VIDEO_CACHE.put(cacheKey, target);
                            resultFile = target;
                        }
                    }
                    trimBannerVideoCacheLocked(dir, target);
                }
            } catch (Throwable err) {
                FileLog.e("EveBannerCardRenderer video fetch failed: " + remoteUrl, err);
            } finally {
                if (tmp != null && tmp.exists()) tmp.delete();
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }

            List<BannerDownloadListener> waiters;
            synchronized (IN_FLIGHT) {
                waiters = IN_FLIGHT.remove(cacheKey);
            }
            final File finalResult = resultFile;
            if (waiters != null) {
                AndroidUtilities.runOnUIThread(() -> {
                    for (BannerDownloadListener cb : waiters) {
                        if (cb != null) cb.onComplete(finalResult);
                    }
                });
            }
        });
    }

    private static void trimBannerVideoCacheLocked(@NonNull File dir, @Nullable File keepFile) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) return;
            List<File> videos = new ArrayList<>();
            long total = 0L;
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                if (f.getName().endsWith(".tmp")) {
                    if (System.currentTimeMillis() - f.lastModified() > 120_000L) f.delete();
                    continue;
                }
                if (f.getName().endsWith(".mp4")) {
                    videos.add(f);
                    total += Math.max(0L, f.length());
                }
            }
            if (total <= MAX_VIDEO_CACHE_BYTES) return;
            videos.sort(Comparator.comparingLong(File::lastModified));
            for (File f : videos) {
                if (total <= MAX_VIDEO_CACHE_BYTES) break;
                if (keepFile != null && keepFile.equals(f)) continue;
                long len = Math.max(0L, f.length());
                if (f.delete()) {
                    String name = f.getName();
                    if (name.endsWith(".mp4")) {
                        VERIFIED_VIDEO_CACHE.remove(name.substring(0, name.length() - 4));
                    }
                    total = Math.max(0L, total - len);
                }
            }
        } catch (Throwable ignored) {}
    }
}
