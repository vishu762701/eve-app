package org.telegram.ui.Components;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;



import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DocumentObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SvgHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;
import java.util.HashSet;

public class VectorAvatarThumbDrawable extends Drawable implements AnimatedEmojiSpan.InvalidateHolder, AttachableDrawable, NotificationCenter.NotificationCenterDelegate {

    public static final int TYPE_SMALL = 1;
    public static final int TYPE_PROFILE = 2;
    public static final int TYPE_STATIC = 3;
    public final GradientTools gradientTools = new GradientTools();
    private final int type;
    float roundRadius;
    boolean isPremium;
    private final Path clipPath = new Path();
    private final RectF clipRect = new RectF();

    ImageReceiver currentParent;
    HashSet<ImageReceiver> parents = new HashSet<>();

    AnimatedEmojiDrawable animatedEmojiDrawable;
    ImageReceiver imageReceiver;
    ImageReceiver stickerPreloadImageReceiver = new ImageReceiver();
    final int currentAccount = org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.resolveActiveMtprotoAccount();
    boolean imageSeted;
    TLRPC.TL_videoSizeStickerMarkup sizeStickerMarkup;
    private String playbackMode = org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.PLAYBACK_LOOP;
    // EVE-SHIM: allow transparent, borderless rendering for Hero, Podium, and Maintenance visuals
    private boolean transparentBackground;
    private boolean highRes;
    private boolean stickerResolveInFlight;
    private boolean stickerResolveFailed;
    @Nullable
    private Runnable onLoadFailed;

    public VectorAvatarThumbDrawable(TLRPC.VideoSize vectorImageMarkup, boolean isPremiumUser, int type) {
        this.type = type;
        this.isPremium = isPremiumUser;
        this.highRes = (type == TYPE_PROFILE);
        int color1 = !vectorImageMarkup.background_colors.isEmpty() ? ColorUtils.setAlphaComponent(vectorImageMarkup.background_colors.get(0), 255) : 0;
        int color2 = vectorImageMarkup.background_colors.size() > 1 ? ColorUtils.setAlphaComponent(vectorImageMarkup.background_colors.get(1), 255) : 0;
        int color3 = vectorImageMarkup.background_colors.size() > 2 ? ColorUtils.setAlphaComponent(vectorImageMarkup.background_colors.get(2), 255) : 0;
        int color4 = vectorImageMarkup.background_colors.size() > 3 ? ColorUtils.setAlphaComponent(vectorImageMarkup.background_colors.get(3), 255) : 0;
        gradientTools.setColors(color1, color2, color3, color4);
        if (vectorImageMarkup instanceof TLRPC.TL_videoSizeEmojiMarkup) {
            TLRPC.TL_videoSizeEmojiMarkup emojiMarkup = (TLRPC.TL_videoSizeEmojiMarkup) vectorImageMarkup;
            int cacheType = AnimatedEmojiDrawable.CACHE_TYPE_AVATAR_CONSTRUCTOR_PREVIEW2;
            if (type == TYPE_SMALL && isPremiumUser) {
                cacheType = AnimatedEmojiDrawable.CACHE_TYPE_EMOJI_STATUS;
            } else if (type == TYPE_PROFILE || type == TYPE_STATIC) {
                cacheType = AnimatedEmojiDrawable.CACHE_TYPE_EVE_VISUAL_HD;
            }

            animatedEmojiDrawable = new AnimatedEmojiDrawable(cacheType, currentAccount, emojiMarkup.emoji_id);
            animatedEmojiDrawable.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));
        } else if (vectorImageMarkup instanceof TLRPC.TL_videoSizeStickerMarkup) {
            sizeStickerMarkup = (TLRPC.TL_videoSizeStickerMarkup) vectorImageMarkup;
            imageReceiver = new ImageReceiver() {
                @Override
                public void invalidate() {
                    VectorAvatarThumbDrawable.this.invalidate();
                }
            };
            imageReceiver.setCurrentAccount(currentAccount);
            imageReceiver.setInvalidateAll(true);
            imageReceiver.setAllowStartAnimation(true);
            imageReceiver.setAllowStartLottieAnimation(true);
            imageReceiver.setAutoRepeat(1);
            imageReceiver.setAllowDecodeSingleFrame(true);
            if (type == TYPE_SMALL) {
                imageReceiver.setAutoRepeatCount(2);
            }
            setImage();
        }
    }

    public void setHighRes(boolean highRes) {
        if (this.highRes != highRes) {
            this.highRes = highRes;
            if (sizeStickerMarkup != null && imageSeted) {
                imageSeted = false;
                setImage();
            }
        }
    }

    public void setOnLoadFailed(@Nullable Runnable onLoadFailed) {
        this.onLoadFailed = onLoadFailed;
        if (stickerResolveFailed && onLoadFailed != null) {
            AndroidUtilities.runOnUIThread(onLoadFailed);
        }
    }

    private void notifyLoadFailed() {
        stickerResolveInFlight = false;
        if (!imageSeted) {
            stickerResolveFailed = true;
            if (onLoadFailed != null) {
                AndroidUtilities.runOnUIThread(onLoadFailed);
            }
        }
    }

    private void setImage() {
        if (sizeStickerMarkup == null || imageReceiver == null) {
            return;
        }
        TLRPC.Document localMatch = findCachedStickerDocument(sizeStickerMarkup.sticker_id);
        if (localMatch != null) {
            applyStickerDocument(localMatch);
            return;
        }
        if (sizeStickerMarkup.stickerset != null && sizeStickerMarkup.stickerset.id != 0L) {
            stickerResolveInFlight = true;
            TLRPC.TL_messages_stickerSet set = MediaDataController.getInstance(currentAccount).getStickerSet(
                    sizeStickerMarkup.stickerset, null, false, loadedSet -> {
                        if (imageSeted) {
                            return;
                        }
                        TLRPC.Document match = findDocumentInSet(loadedSet, sizeStickerMarkup.sticker_id);
                        if (match != null) {
                            applyStickerDocument(match);
                        } else {
                            resolveStickerDocumentFallback(sizeStickerMarkup.sticker_id);
                        }
                    });
            if (set != null) {
                TLRPC.Document match = findDocumentInSet(set, sizeStickerMarkup.sticker_id);
                if (match != null) {
                    applyStickerDocument(match);
                    return;
                }
            }
        } else {
            resolveStickerDocumentFallback(sizeStickerMarkup.sticker_id);
        }
    }

    @Nullable
    private TLRPC.Document findDocumentInSet(@Nullable TLRPC.TL_messages_stickerSet set, long stickerId) {
        if (set == null || set.documents == null || stickerId == 0L) {
            return null;
        }
        for (int i = 0; i < set.documents.size(); i++) {
            TLRPC.Document doc = set.documents.get(i);
            if (doc != null && doc.id == stickerId) {
                return doc;
            }
        }
        return null;
    }

    @Nullable
    private TLRPC.Document findCachedStickerDocument(long stickerId) {
        if (stickerId == 0L) {
            return null;
        }
        try {
            MediaDataController mdc = MediaDataController.getInstance(currentAccount);
            if (sizeStickerMarkup != null && sizeStickerMarkup.stickerset != null && sizeStickerMarkup.stickerset.id != 0L) {
                TLRPC.TL_messages_stickerSet cachedSet = mdc.getStickerSet(sizeStickerMarkup.stickerset, true);
                TLRPC.Document inSet = findDocumentInSet(cachedSet, stickerId);
                if (inSet != null) {
                    return inSet;
                }
            }
            int[] types = new int[] { MediaDataController.TYPE_IMAGE, MediaDataController.TYPE_EMOJI };
            for (int t : types) {
                ArrayList<TLRPC.TL_messages_stickerSet> sets = mdc.getStickerSets(t);
                if (sets != null) {
                    for (int i = 0; i < sets.size(); i++) {
                        TLRPC.Document match = findDocumentInSet(sets.get(i), stickerId);
                        if (match != null) {
                            return match;
                        }
                    }
                }
            }
            ArrayList<TLRPC.Document> recents = mdc.getRecentStickers(MediaDataController.TYPE_IMAGE, true);
            if (recents != null) {
                for (int i = 0; i < recents.size(); i++) {
                    TLRPC.Document d = recents.get(i);
                    if (d != null && d.id == stickerId) return d;
                }
            }
            ArrayList<TLRPC.Document> faved = mdc.getRecentStickers(MediaDataController.TYPE_FAVE);
            if (faved != null) {
                for (int i = 0; i < faved.size(); i++) {
                    TLRPC.Document d = faved.get(i);
                    if (d != null && d.id == stickerId) return d;
                }
            }
            TLRPC.Document emojiDoc = AnimatedEmojiDrawable.findDocument(currentAccount, stickerId);
            if (emojiDoc != null) {
                return emojiDoc;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void resolveStickerDocumentFallback(long stickerId) {
        if (stickerId == 0L) {
            notifyLoadFailed();
            return;
        }
        TLRPC.Document cached = findCachedStickerDocument(stickerId);
        if (cached != null) {
            applyStickerDocument(cached);
            return;
        }
        stickerResolveInFlight = true;
        try {
            AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).fetchDocument(stickerId, doc -> {
                if (imageSeted) {
                    return;
                }
                if (doc != null) {
                    applyStickerDocument(doc);
                } else {
                    notifyLoadFailed();
                }
            });
        } catch (Throwable ignored) {
            notifyLoadFailed();
        }
    }

    private void applyStickerDocument(@NonNull TLRPC.Document document) {
        if (imageReceiver == null) {
            return;
        }
        imageSeted = true;
        stickerResolveInFlight = false;
        stickerResolveFailed = false;

        boolean isWebmSticker = MessageObject.isVideoStickerDocument(document) || "video/webm".equals(document.mime_type);
        boolean isAnimatedTgs = MessageObject.isAnimatedStickerDocument(document, true) || "application/x-tgsticker".equals(document.mime_type);
        boolean useHd = highRes || transparentBackground || type == TYPE_PROFILE;
        String sizePrefix = useHd ? "512_512" : ((isPremium && type == TYPE_SMALL) ? "100_100" : "256_256");

        String filter;
        String thumbFilter = null;
        TLRPC.Document thumbDoc = null;
        TLRPC.PhotoSize thumbSize = FileLoader.getClosestPhotoSizeWithSize(document.thumbs, 90);
        ImageLocation thumbLocation = null;

        if (type == TYPE_STATIC) {
            filter = (isWebmSticker || isAnimatedTgs) ? (sizePrefix + "_firstframe") : sizePrefix;
            if (thumbSize != null) {
                thumbLocation = ImageLocation.getForDocument(thumbSize, document);
            }
        } else {
            filter = isWebmSticker ? (sizePrefix + "_" + org.telegram.messenger.ImageLoader.AUTOPLAY_FILTER) : sizePrefix;
            if (thumbSize != null) {
                thumbLocation = ImageLocation.getForDocument(thumbSize, document);
            } else if (isWebmSticker || isAnimatedTgs) {
                thumbDoc = document;
                thumbLocation = ImageLocation.getForDocument(thumbDoc);
                thumbFilter = "100_100_firstframe";
            }
        }

        String ext = isWebmSticker ? "webm" : (isAnimatedTgs ? "tgs" : "webp");
        SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(document, Theme.key_windowBackgroundWhiteGrayIcon, 0.2f);
        imageReceiver.setAllowLoadingOnAttachedOnly(false);
        imageReceiver.setImage(ImageLocation.getForDocument(document), filter, thumbLocation, thumbFilter, null, null, svgThumb, 0, ext, document, 0);
        if (type == TYPE_STATIC) {
            String preloadFilter = isWebmSticker ? (sizePrefix + "_" + org.telegram.messenger.ImageLoader.AUTOPLAY_FILTER) : sizePrefix;
            stickerPreloadImageReceiver.setImage(ImageLocation.getForDocument(document), preloadFilter, null, null, null, 0, ext, document, 0);
        }
        applyPlaybackSettings(false);
        if (!parents.isEmpty() && !imageReceiver.isAttachedToWindow()) {
            imageReceiver.onAttachedToWindow();
        }
        invalidate();
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        android.graphics.Rect bounds = getBounds();
        if (bounds.isEmpty()) {
            return;
        }
        gradientTools.setBounds(bounds.left, bounds.top, bounds.right, bounds.bottom);

        if (currentParent != null && !transparentBackground) {
            int parentRadius = currentParent.getRoundRadius()[0];
            if (parentRadius > 0) {
                roundRadius = parentRadius;
            }
        }
        int saveCount = -1;
        if (!transparentBackground && roundRadius > 0) {
            clipRect.set(bounds);
            clipPath.rewind();
            clipPath.addRoundRect(clipRect, roundRadius, roundRadius, Path.Direction.CW);
            saveCount = canvas.save();
            canvas.clipPath(clipPath);
        }
        if (!transparentBackground) {
            if (roundRadius == 0) {
                canvas.drawRect(bounds, gradientTools.paint);
            } else {
                canvas.drawRoundRect(gradientTools.bounds, roundRadius, roundRadius, gradientTools.paint);
            }
        }
        int cx = bounds.centerX();
        int cy = bounds.centerY();
        int minDim = Math.min(bounds.width(), bounds.height());
        float stickerScale = transparentBackground ? 0.94f : AvatarConstructorFragment.STICKER_DEFAULT_SCALE;
        int size = (int) (minDim * stickerScale) >> 1;
        int innerRadius = transparentBackground ? 0 : (int) (size * 2 * AvatarConstructorFragment.STICKER_DEFAULT_ROUND_RADIUS);
        if (animatedEmojiDrawable != null) {
            if (animatedEmojiDrawable.getImageReceiver() != null) {
                animatedEmojiDrawable.getImageReceiver().setRoundRadius(innerRadius);
            }
            animatedEmojiDrawable.setBounds(cx - size, cy - size, cx + size, cy + size);
            animatedEmojiDrawable.draw(canvas);
        }
        if (imageReceiver != null) {
            imageReceiver.setRoundRadius(innerRadius);
            imageReceiver.setImageCoords(cx - size, cy - size, size * 2, size * 2);
            imageReceiver.draw(canvas);
        }
        if (saveCount >= 0) {
            canvas.restoreToCount(saveCount);
        }
    }

    @Override
    public void setAlpha(int alpha) {
        gradientTools.paint.setAlpha(alpha);
        if (animatedEmojiDrawable != null) {
            animatedEmojiDrawable.setAlpha(alpha);
        }
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {

    }

    @Override
    public int getOpacity() {
        return 0;
    }

    public void setRoundRadius(float roundRadius) {
        this.roundRadius = transparentBackground ? 0 : roundRadius;
    }

    // EVE-SHIM: disable circle gradient backdrop and clipping when rendering standalone visuals
    public void setTransparentBackground(boolean transparent, int adaptiveTextColor) {
        this.transparentBackground = transparent;
        if (transparent) {
            this.roundRadius = 0;
            if (animatedEmojiDrawable != null) {
                animatedEmojiDrawable.setColorFilter(
                        adaptiveTextColor != 0
                                ? new PorterDuffColorFilter(adaptiveTextColor, PorterDuff.Mode.SRC_IN)
                                : null);
            }
        }
    }

    public void setPlaybackMode(@Nullable String mode) {
        String normalized = org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.normalizePlaybackMode(mode);
        boolean changed = !java.util.Objects.equals(this.playbackMode, normalized);
        this.playbackMode = normalized;
        applyPlaybackSettings(changed && !parents.isEmpty());
    }

    private int resolveRepeatCount() {
        switch (playbackMode) {
            case org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.PLAYBACK_OFF:
                return 0;
            case org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.PLAYBACK_ONCE:
                return 1;
            case org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.PLAYBACK_TWICE:
                return 2;
            case org.telegram.ui.eve.admin.EveAnimatedEmojiHelper.PLAYBACK_THRICE:
                return 3;
            default:
                return -1;
        }
    }

    private void applyPlaybackSettings(boolean restart) {
        int repeat = resolveRepeatCount();
        if (animatedEmojiDrawable != null) {
            animatedEmojiDrawable.setCustomRepeatCount(repeat);
            if (restart && repeat != 0) {
                animatedEmojiDrawable.restartAnimation();
            }
        }
        if (imageReceiver != null) {
            if (repeat == 0) {
                imageReceiver.setAllowStartAnimation(false);
                imageReceiver.setAllowStartLottieAnimation(false);
                imageReceiver.setAutoRepeat(0);
                imageReceiver.setAutoRepeatCount(0);
                imageReceiver.stopAnimation();
            } else {
                int effectiveRepeat = repeat > 0 ? repeat : -1;
                imageReceiver.setAllowStartAnimation(true);
                imageReceiver.setAllowStartLottieAnimation(true);
                imageReceiver.setAutoRepeat(1);
                imageReceiver.setAutoRepeatCount(effectiveRepeat);
                RLottieDrawable lottie = imageReceiver.getLottieAnimation();
                if (lottie != null) {
                    lottie.setAutoRepeat(1);
                    lottie.setAutoRepeatCount(effectiveRepeat);
                    if (restart && repeat > 0) {
                        lottie.setCurrentFrame(0, false);
                    }
                    if (restart || !lottie.isRunning()) {
                        lottie.start();
                    }
                } else if (imageReceiver.getAnimation() != null) {
                    if (restart && repeat > 0) {
                        imageReceiver.getAnimation().repeatCount = 0;
                    }
                    if (restart || !imageReceiver.getAnimation().isRunning()) {
                        imageReceiver.getAnimation().start();
                    }
                } else if (restart) {
                    imageReceiver.startAnimation();
                }
            }
        }
    }

    static int attachedToWindowCount = 0;
    @Override
    public void onAttachedToWindow(ImageReceiver parent) {
        if (parent == null) {
            return;
        }
        roundRadius = transparentBackground ? 0 : parent.getRoundRadius()[0];
        boolean wasEmpty = parents.isEmpty();
        parents.add(parent);
        if (wasEmpty) {
            if (animatedEmojiDrawable != null) {
                animatedEmojiDrawable.addView(this);
            }
            if (imageReceiver != null) {
                imageReceiver.onAttachedToWindow();
            }
            if (stickerPreloadImageReceiver != null) {
                stickerPreloadImageReceiver.onAttachedToWindow();
            }
            applyPlaybackSettings(true);
        } else if (resolveRepeatCount() > 0) {
            applyPlaybackSettings(true);
        } else if (resolveRepeatCount() < 0) {
            applyPlaybackSettings(false);
        }
        if (sizeStickerMarkup != null) {
            NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.groupStickersDidLoad);
            NotificationCenter.getInstance(currentAccount).addWeakObserver(this, NotificationCenter.stickersDidLoad);
            if (!imageSeted && !stickerResolveInFlight) {
                setImage();
            }
        }
        invalidate();
    }

    @Override
    public void onDetachedFromWindow(ImageReceiver parent) {
        parents.remove(parent);
        if (parents.isEmpty()) {
            if (animatedEmojiDrawable != null) {
                animatedEmojiDrawable.removeView(this);
            }
            if (imageReceiver != null) {
                imageReceiver.onDetachedFromWindow();
            }
            if (stickerPreloadImageReceiver != null) {
                stickerPreloadImageReceiver.onDetachedFromWindow();
            }
        }
        if (sizeStickerMarkup != null) {
            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.groupStickersDidLoad);
            NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.stickersDidLoad);
        }
    }

    @Override
    public void invalidate() {
        for (ImageReceiver parent : parents) {
            parent.invalidate();
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        VectorAvatarThumbDrawable that = (VectorAvatarThumbDrawable) o;
        if (type == that.type && transparentBackground == that.transparentBackground && java.util.Objects.equals(playbackMode, that.playbackMode) && gradientTools.color1 == that.gradientTools.color1 && gradientTools.color2 == that.gradientTools.color2 && gradientTools.color3 == that.gradientTools.color3 && gradientTools.color4 == that.gradientTools.color4) {
            if (animatedEmojiDrawable != null && that.animatedEmojiDrawable != null) {
                return animatedEmojiDrawable.getDocumentId() == that.animatedEmojiDrawable.getDocumentId();
            }
            if (sizeStickerMarkup != null && that.sizeStickerMarkup != null) {
                long leftSetId = sizeStickerMarkup.stickerset != null ? sizeStickerMarkup.stickerset.id : 0L;
                long rightSetId = that.sizeStickerMarkup.stickerset != null ? that.sizeStickerMarkup.stickerset.id : 0L;
                return leftSetId == rightSetId && sizeStickerMarkup.sticker_id == that.sizeStickerMarkup.sticker_id;
            }
        }
        return false;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.groupStickersDidLoad || id == NotificationCenter.stickersDidLoad) {
            if (!imageSeted) {
                setImage();
                return;
            }
        }
    }

    public void setParent(ImageReceiver imageReceiver) {
        currentParent = imageReceiver;
    }

    public boolean isAttachedToParent(ImageReceiver parent) {
        return parent != null && parents.contains(parent);
    }
}
