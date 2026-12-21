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
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.RLottieDrawable;
import org.telegram.ui.Components.VectorAvatarThumbDrawable;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

/**
 * Domain-split avatar loading, animated emoji/sticker VectorAvatarThumbDrawable binding,
 * blank-white bitmap fallback guard, and verified badge rendering for EVE Admin screens.
 */
public final class EveAdminAvatarChrome {

    private static final String DISK_AVATAR_CACHE_DIR = "eve_avatar_thumbs";
    private static final LruCache<String, Bitmap> AVATAR_CACHE = new LruCache<>(64);
    private static final ExecutorService AVATAR_EXECUTOR = Executors.newFixedThreadPool(2);
    private static final WeakHashMap<BackupImageView, View.OnAttachStateChangeListener> EXAM_AVATAR_ATTACH_LISTENERS =
            new WeakHashMap<>();

    public static void enforceCircularOutline(@Nullable BackupImageView avatarView, int sizeDp) {
        if (avatarView == null) {
            return;
        }
        avatarView.setRoundRadius(dp(sizeDp / 2f));
        avatarView.setClipToOutline(true);
        avatarView.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w <= 0 || h <= 0) {
                    int side = dp(sizeDp);
                    outline.setOval(0, 0, side, side);
                } else {
                    outline.setOval(0, 0, w, h);
                }
            }
        });
    }

    private EveAdminAvatarChrome() {
    }

    public static void bindStudentAvatar(
            @NonNull BackupImageView avatarView,
            @NonNull AvatarDrawable avatarDrawable,
            @NonNull EveAdminModels.AdminStudentItem student,
            int sizeDp) {
        bindAvatar(avatarView, avatarDrawable, student.id, student.displayName, student.photoUrl, sizeDp);
    }

    private static boolean isLoadableAvatarUrl(@Nullable String url) {
        if (url == null || url.trim().isEmpty()) {
            return false;
        }
        String lower = url.trim().toLowerCase(Locale.US);
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            return true;
        }
        try {
            File f = new File(url.trim());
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
            @NonNull ImageReceiver imageReceiver,
            @NonNull AvatarDrawable fallbackDrawable,
            @NonNull BooleanSupplier stillValid) {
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

    public static void bindLeaderboardSlotIcon(
            @NonNull BackupImageView animView,
            @NonNull TextView emojiView,
            @NonNull String seed,
            @Nullable String descriptor,
            @NonNull String fallbackEmoji,
            int sizeDp,
            int emojiTextSizeDp) {
        bindLeaderboardSlotIcon(animView, emojiView, seed, descriptor, fallbackEmoji, sizeDp, emojiTextSizeDp, null);
    }

    public static void bindLeaderboardSlotIcon(
            @NonNull BackupImageView animView,
            @NonNull TextView emojiView,
            @NonNull String seed,
            @Nullable String descriptor,
            @NonNull String fallbackEmoji,
            int sizeDp,
            int emojiTextSizeDp,
            @Nullable Theme.ResourcesProvider resourcesProvider) {
        String raw = descriptor != null ? descriptor.trim() : "";
        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(raw);
        if (animSpec != null && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            animView.setVisibility(View.VISIBLE);
            emojiView.setVisibility(View.GONE);
            bindTransparentAnimatedVisual(animView, seed, raw, sizeDp, resourcesProvider);
            return;
        }
        animView.setVisibility(View.GONE);
        emojiView.setVisibility(View.VISIBLE);
        if (emojiView instanceof org.telegram.ui.Components.AnimatedEmojiSpan.TextViewEmojis) {
            ((org.telegram.ui.Components.AnimatedEmojiSpan.TextViewEmojis) emojiView).setCacheType(
                    org.telegram.ui.Components.AnimatedEmojiDrawable.CACHE_TYPE_AVATAR_CONSTRUCTOR_PREVIEW2);
        }
        emojiView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, Math.max(14, emojiTextSizeDp));
        String displayMarkup = (!raw.isEmpty() && animSpec == null) ? raw : fallbackEmoji;
        EveAnimatedEmojiHelper.bindText(emojiView, displayMarkup);
    }

    public static boolean bindTransparentAnimatedVisual(
            @NonNull BackupImageView visualView,
            @Nullable String seed,
            @Nullable String descriptor,
            int sizeDp,
            @Nullable Theme.ResourcesProvider resourcesProvider) {
        return bindTransparentAnimatedVisual(visualView, seed, descriptor, sizeDp, resourcesProvider, null);
    }

    public static boolean bindTransparentAnimatedVisual(
            @NonNull BackupImageView visualView,
            @Nullable String seed,
            @Nullable String descriptor,
            int sizeDp,
            @Nullable Theme.ResourcesProvider resourcesProvider,
            @Nullable Runnable onLoadFailed) {
        return bindTransparentAnimatedVisual(visualView, seed, descriptor, sizeDp, resourcesProvider, null, onLoadFailed);
    }

    public static boolean bindTransparentAnimatedVisual(
            @NonNull BackupImageView visualView,
            @Nullable String seed,
            @Nullable String descriptor,
            int sizeDp,
            @Nullable Theme.ResourcesProvider resourcesProvider,
            @Nullable Runnable onVisualReady,
            @Nullable Runnable onLoadFailed) {
        String raw = descriptor != null ? descriptor.trim() : "";
        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(raw);
        TLRPC.VideoSize animMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(animSpec);
        if (animSpec == null || animMarkup == null || !EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            return false;
        }
        visualView.setRoundRadius(0);
        visualView.setClipToOutline(false);
        visualView.setOutlineProvider(null);
        visualView.getImageReceiver().setInvalidateAll(true);
        visualView.getImageReceiver().setUseRoundForThumbDrawable(false);
        visualView.getImageReceiver().setDelegate(null);
        String effectiveSeed = !TextUtils.isEmpty(seed) ? seed : "eve_visual";
        String tag = effectiveSeed + "|transparent|" + raw;
        bindVectorDrawable(visualView, animSpec, animMarkup, sizeDp, 0, true, resourcesProvider, tag, null, null, onVisualReady, onLoadFailed);
        return true;
    }

    /**
     * Resolves the Telegram sticker {@link TLRPC.Document} for a sticker avatar descriptor
     * so callers (such as Maintenance Mode) can bind it directly onto a native {@link BackupImageView}
     * with {@code ChatMessageCell}-grade rendering sharpness.
     */
    public static void resolveStickerDocument(
            int account,
            @NonNull EveAnimatedEmojiHelper.AnimatedAvatarSpec spec,
            @NonNull Utilities.Callback<TLRPC.Document> callback) {
        if (!spec.isSticker || spec.stickerId == 0L || !EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            callback.run(null);
            return;
        }
        TLRPC.Document cached = findCachedStickerDocument(account, spec);
        if (cached != null) {
            callback.run(cached);
            return;
        }
        java.util.ArrayList<TLRPC.InputStickerSet> candidates = new java.util.ArrayList<>(2);
        if (spec.stickersetId != 0L) {
            TLRPC.TL_inputStickerSetID byId = new TLRPC.TL_inputStickerSetID();
            byId.id = spec.stickersetId;
            byId.access_hash = spec.stickersetAccessHash;
            candidates.add(byId);
        }
        if (!TextUtils.isEmpty(spec.stickersetShortName)) {
            TLRPC.TL_inputStickerSetShortName byShortName = new TLRPC.TL_inputStickerSetShortName();
            byShortName.short_name = spec.stickersetShortName;
            candidates.add(byShortName);
        }
        if (candidates.isEmpty()) {
            callback.run(null);
            return;
        }
        tryResolveStickerCandidate(account, spec.stickerId, candidates, 0, callback);
    }

    private static void tryResolveStickerCandidate(
            int account,
            long stickerId,
            @NonNull java.util.ArrayList<TLRPC.InputStickerSet> candidates,
            int index,
            @NonNull Utilities.Callback<TLRPC.Document> callback) {
        if (index >= candidates.size()) {
            callback.run(null);
            return;
        }
        try {
            MediaDataController.getInstance(account).getStickerSet(
                    candidates.get(index), null, false, loadedSet -> {
                        TLRPC.Document match = findDocumentInStickerSet(loadedSet, stickerId);
                        if (match != null) {
                            callback.run(match);
                        } else {
                            tryResolveStickerCandidate(account, stickerId, candidates, index + 1, callback);
                        }
                    });
        } catch (Throwable ignored) {
            tryResolveStickerCandidate(account, stickerId, candidates, index + 1, callback);
        }
    }

    @Nullable
    private static TLRPC.Document findDocumentInStickerSet(@Nullable TLRPC.TL_messages_stickerSet set, long stickerId) {
        if (set == null || set.documents == null || stickerId == 0L) {
            return null;
        }
        for (int i = 0; i < set.documents.size(); i++) {
            TLRPC.Document d = set.documents.get(i);
            if (d != null && d.id == stickerId) {
                return d;
            }
        }
        return null;
    }

    @Nullable
    public static TLRPC.Document findCachedStickerDocument(
            int account,
            @NonNull EveAnimatedEmojiHelper.AnimatedAvatarSpec spec) {
        if (spec.stickerId == 0L) {
            return null;
        }
        try {
            MediaDataController mdc = MediaDataController.getInstance(account);
            if (spec.stickersetId != 0L) {
                TLRPC.TL_inputStickerSetID byId = new TLRPC.TL_inputStickerSetID();
                byId.id = spec.stickersetId;
                byId.access_hash = spec.stickersetAccessHash;
                TLRPC.Document match = findDocumentInStickerSet(mdc.getStickerSet(byId, true), spec.stickerId);
                if (match != null) return match;
            }
            if (!TextUtils.isEmpty(spec.stickersetShortName)) {
                TLRPC.TL_inputStickerSetShortName byName = new TLRPC.TL_inputStickerSetShortName();
                byName.short_name = spec.stickersetShortName;
                TLRPC.Document match = findDocumentInStickerSet(mdc.getStickerSet(byName, true), spec.stickerId);
                if (match != null) return match;
            }
            int[] types = new int[] { MediaDataController.TYPE_IMAGE, MediaDataController.TYPE_EMOJI, MediaDataController.TYPE_MASK };
            for (int t : types) {
                java.util.ArrayList<TLRPC.TL_messages_stickerSet> sets = mdc.getStickerSets(t);
                if (sets != null) {
                    for (int i = 0; i < sets.size(); i++) {
                        TLRPC.Document match = findDocumentInStickerSet(sets.get(i), spec.stickerId);
                        if (match != null) return match;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Checks Telegram's official {@code EmojiAnimations} interaction pack to see if an emoji
     * has an interactive tap animation, returning a reaction-effect document if present.
     */
    @Nullable
    public static TLRPC.Document findInteractiveEmojiEffectDocument(int account, @Nullable String emojiRaw) {
        if (TextUtils.isEmpty(emojiRaw) || !EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            return null;
        }
        String unwrapped = emojiRaw.trim().replace("\uFE0F", "");
        if (unwrapped.isEmpty() || unwrapped.endsWith("\u20E3")) {
            return null;
        }
        try {
            MediaDataController mdc = MediaDataController.getInstance(account);
            TLRPC.TL_messages_stickerSet set = mdc.getStickerSetByName("EmojiAnimations");
            if (set == null) {
                set = mdc.getStickerSetByEmojiOrName("EmojiAnimations");
            }
            if (set == null || set.packs == null || set.documents == null) {
                return null;
            }
            String lookup = unwrapped;
            if ("\uD83E\uDDE1".equals(lookup) || "\uD83D\uDC9B".equals(lookup) || "\uD83D\uDC9A".equals(lookup)
                    || "\uD83D\uDC99".equals(lookup) || "\uD83D\uDC9C".equals(lookup) || "\uD83D\uDDA4".equals(lookup)
                    || "\uD83E\uDD0D".equals(lookup) || "\uD83E\uDD0E".equals(lookup)) {
                lookup = "\u2764";
            }
            java.util.ArrayList<Long> docIds = null;
            for (int i = 0; i < set.packs.size(); i++) {
                TLRPC.TL_stickerPack pack = set.packs.get(i);
                if (pack != null && pack.emoticon != null) {
                    String packEmoji = pack.emoticon.replace("\uFE0F", "");
                    if (packEmoji.equals(lookup) && pack.documents != null && !pack.documents.isEmpty()) {
                        docIds = pack.documents;
                        break;
                    }
                }
            }
            if (docIds == null || docIds.isEmpty()) {
                return null;
            }
            long targetDocId = docIds.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(docIds.size()));
            return findDocumentInStickerSet(set, targetDocId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void detachAnimatedVisual(@Nullable BackupImageView avatarView) {
        if (avatarView == null) {
            return;
        }
        View.OnAttachStateChangeListener prevListener = EXAM_AVATAR_ATTACH_LISTENERS.remove(avatarView);
        if (prevListener != null) {
            avatarView.removeOnAttachStateChangeListener(prevListener);
        }
        org.telegram.messenger.ImageReceiver ir = avatarView.getImageReceiver();
        if (ir != null) {
            android.graphics.drawable.Drawable thumb = ir.getStaticThumb();
            if (thumb instanceof VectorAvatarThumbDrawable) {
                VectorAvatarThumbDrawable vec = (VectorAvatarThumbDrawable) thumb;
                vec.setOnVisualReady(null);
                vec.setOnLoadFailed(null);
                vec.onDetachedFromWindow(ir);
            }
            ir.setDelegate(null);
            ir.onDetachedFromWindow();
            ir.clearImage();
        }
        avatarView.setTag(null);
    }

    public static void pauseAnimatedVisual(@Nullable BackupImageView avatarView, boolean paused) {
        if (avatarView == null) {
            return;
        }
        org.telegram.messenger.ImageReceiver ir = avatarView.getImageReceiver();
        if (ir == null) {
            return;
        }
        android.graphics.drawable.Drawable thumb = ir.getStaticThumb();
        if (thumb instanceof VectorAvatarThumbDrawable) {
            VectorAvatarThumbDrawable vec = (VectorAvatarThumbDrawable) thumb;
            if (paused) {
                vec.onDetachedFromWindow(ir);
            } else if (avatarView.isAttachedToWindow()) {
                vec.setParent(ir);
                ir.onAttachedToWindow();
                vec.onAttachedToWindow(ir);
                avatarView.invalidate();
            }
        }
    }

    public static void replayAnimatedVisual(@Nullable BackupImageView avatarView) {
        if (avatarView == null) {
            return;
        }
        org.telegram.messenger.ImageReceiver ir = avatarView.getImageReceiver();
        if (ir == null) {
            return;
        }
        android.graphics.drawable.Drawable thumb = ir.getStaticThumb();
        if (thumb instanceof VectorAvatarThumbDrawable) {
            VectorAvatarThumbDrawable vec = (VectorAvatarThumbDrawable) thumb;
            vec.setParent(ir);
            if (avatarView.isAttachedToWindow()) {
                ir.onAttachedToWindow();
                vec.onAttachedToWindow(ir);
            }
            vec.restartAnimation();
        }
        RLottieDrawable lottie = ir.getLottieAnimation();
        if (lottie != null) {
            lottie.setCurrentFrame(0, false, true);
            lottie.start();
        } else {
            ir.startAnimation(true);
        }
        avatarView.invalidate();
    }

    private static void bindVectorDrawable(
            @NonNull BackupImageView avatarView,
            @NonNull EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec,
            @NonNull TLRPC.VideoSize animMarkup,
            int sizeDp,
            int roundRadiusPx,
            boolean transparent,
            @Nullable Theme.ResourcesProvider resourcesProvider,
            @NonNull String tag,
            @Nullable android.graphics.drawable.Drawable fallbackDrawable,
            @Nullable String fallbackUrl,
            @Nullable Runnable onVisualReady,
            @Nullable Runnable onLoadFailed) {
        Object previousTag = avatarView.getTag();
        android.graphics.drawable.Drawable currentStaticThumb = avatarView.getImageReceiver().getStaticThumb();
        if (Objects.equals(previousTag, tag) && currentStaticThumb instanceof VectorAvatarThumbDrawable) {
            VectorAvatarThumbDrawable existingVector = (VectorAvatarThumbDrawable) currentStaticThumb;
            existingVector.setHighRes(sizeDp >= 96);
            existingVector.setOnVisualReady(onVisualReady != null
                    ? () -> {
                        if (Objects.equals(avatarView.getTag(), tag)) {
                            onVisualReady.run();
                        }
                    }
                    : null);
            existingVector.setOnLoadFailed(onLoadFailed != null
                    ? () -> {
                        if (Objects.equals(avatarView.getTag(), tag)) {
                            onLoadFailed.run();
                        }
                    }
                    : null);
            if (transparent) {
                existingVector.setTransparentBackground(true, Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
                existingVector.setFallbackVisual(null, null);
            } else {
                existingVector.setRoundRadius(roundRadiusPx);
                existingVector.setFallbackVisual(fallbackDrawable, fallbackUrl);
            }
            existingVector.setParent(avatarView.getImageReceiver());
            return;
        }
        detachAnimatedVisual(avatarView);
        avatarView.setTag(tag);
        boolean animateEnabled = animSpec.isAnimationEnabled();
        int repeatCount = animSpec.getRepeatCount();
        int effectiveRepeat = repeatCount < 0 ? -1 : repeatCount;
        VectorAvatarThumbDrawable vectorDrawable = new VectorAvatarThumbDrawable(
                animMarkup,
                true,
                animateEnabled ? VectorAvatarThumbDrawable.TYPE_PROFILE : VectorAvatarThumbDrawable.TYPE_STATIC);
        vectorDrawable.setHighRes(sizeDp >= 96);
        vectorDrawable.setPlaybackMode(animSpec.playbackMode);
        if (onVisualReady != null) {
            vectorDrawable.setOnVisualReady(() -> {
                if (Objects.equals(avatarView.getTag(), tag)) {
                    onVisualReady.run();
                }
            });
        }
        if (onLoadFailed != null) {
            vectorDrawable.setOnLoadFailed(() -> {
                if (Objects.equals(avatarView.getTag(), tag)) {
                    onLoadFailed.run();
                }
            });
        }
        if (transparent) {
            vectorDrawable.setTransparentBackground(true, Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider));
        } else {
            vectorDrawable.setRoundRadius(roundRadiusPx);
            vectorDrawable.setFallbackVisual(fallbackDrawable, fallbackUrl);
        }
        int avatarSizePx = dp(sizeDp);
        vectorDrawable.setBounds(0, 0, avatarSizePx, avatarSizePx);
        avatarView.getImageReceiver().setAllowStartAnimation(animateEnabled);
        avatarView.getImageReceiver().setAllowStartLottieAnimation(animateEnabled);
        avatarView.getImageReceiver().setAutoRepeat(animateEnabled ? 1 : 0);
        avatarView.getImageReceiver().setAutoRepeatCount(effectiveRepeat);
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
        enforceCircularOutline(avatarView, sizeDp);
        avatarView.getImageReceiver().setInvalidateAll(true);
        avatarView.getImageReceiver().setUseRoundForThumbDrawable(true);
        avatarView.getImageReceiver().setDelegate(null);
        String resolvedUrl = EveBackendClient.resolveMediaUrl(avatarUrl);
        final String tag = effectiveSeed + "|" + resolvedUrl + "|" + emoji + "|" + avatarColor;

        EveAnimatedEmojiHelper.AnimatedAvatarSpec animSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(emoji);
        TLRPC.VideoSize animMarkup = EveAnimatedEmojiHelper.toVideoSizeMarkup(animSpec);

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
        boolean hasLoadableUrl = isLoadableAvatarUrl(resolvedUrl);

        if (animSpec != null && animMarkup != null && EveAnimatedEmojiHelper.isMtprotoAvailable()) {
            bindVectorDrawable(
                    avatarView,
                    animSpec,
                    animMarkup,
                    sizeDp,
                    roundRadiusPx,
                    false,
                    resourcesProvider,
                    tag,
                    avatarDrawable,
                    hasLoadableUrl ? resolvedUrl : null,
                    null,
                    null);
            return;
        }

        if (Objects.equals(avatarView.getTag(), tag)
                && (hasLoadableUrl ? avatarView.getImageReceiver().hasImageSet()
                : avatarView.getImageReceiver().getStaticThumb() == avatarDrawable)) {
            return;
        }

        View.OnAttachStateChangeListener prevListener = EXAM_AVATAR_ATTACH_LISTENERS.remove(avatarView);
        if (prevListener != null) {
            avatarView.removeOnAttachStateChangeListener(prevListener);
        }
        android.graphics.drawable.Drawable prevThumb = avatarView.getImageReceiver().getStaticThumb();
        if (prevThumb instanceof VectorAvatarThumbDrawable) {
            VectorAvatarThumbDrawable prevVector = (VectorAvatarThumbDrawable) prevThumb;
            prevVector.setOnVisualReady(null);
            prevVector.setOnLoadFailed(null);
            prevVector.onDetachedFromWindow(avatarView.getImageReceiver());
        }
        avatarView.setTag(tag);

        if (hasLoadableUrl) {
            boolean isHttp = resolvedUrl.toLowerCase(Locale.US).startsWith("http://")
                    || resolvedUrl.toLowerCase(Locale.US).startsWith("https://");
            if (isHttp) {
                Bitmap memOrDisk = getCachedOrDiskBitmap(resolvedUrl);
                if (memOrDisk != null) {
                    avatarView.setImageBitmap(memOrDisk);
                    return;
                }
            }
            installAvatarFallbackDelegate(avatarView.getImageReceiver(), avatarDrawable, () -> Objects.equals(avatarView.getTag(), tag));
            avatarView.setImage(ImageLocation.getForPath(resolvedUrl), "100_100", avatarDrawable, null);
            if (isHttp) {
                AVATAR_EXECUTOR.execute(() -> fetchBitmap(resolvedUrl));
            }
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

        String url = photoUrl != null ? photoUrl.trim() : "";
        String tag = effectiveSeed + "|" + url;
        avatarView.setTag(tag);

        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            avatarView.setImageDrawable(avatarDrawable);
            return;
        }
        Bitmap cached = getCachedOrDiskBitmap(url);
        if (cached != null) {
            avatarView.setImageBitmap(cached);
            return;
        }
        avatarView.setImageDrawable(avatarDrawable);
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
    static File getDiskAvatarCacheFile(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return null;
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null || ctx.getCacheDir() == null) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(rawUrl.trim().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            File dir = new File(ctx.getCacheDir(), DISK_AVATAR_CACHE_DIR);
            return new File(dir, hex + ".png");
        } catch (Throwable t) {
            return null;
        }
    }

    @Nullable
    private static Bitmap getCachedOrDiskBitmap(@NonNull String url) {
        Bitmap mem = AVATAR_CACHE.get(url);
        if (mem != null && !mem.isRecycled()) {
            return mem;
        }
        return loadDiskCachedAvatar(url);
    }

    @Nullable
    private static Bitmap loadDiskCachedAvatar(@NonNull String rawUrl) {
        File file = getDiskAvatarCacheFile(rawUrl);
        if (file == null || !file.isFile() || file.length() <= 0L) {
            return null;
        }
        try {
            Bitmap bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
            if (bmp != null && !isBlankWhiteBitmap(bmp)) {
                AVATAR_CACHE.put(rawUrl, bmp);
                return bmp;
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminAvatarChrome", "loadDiskCachedAvatar decode failed", t);
        }
        return null;
    }

    private static void saveDiskCachedAvatar(@NonNull String rawUrl, @NonNull Bitmap bmp) {
        File target = getDiskAvatarCacheFile(rawUrl);
        if (target == null || bmp.isRecycled()) {
            return;
        }
        File dir = target.getParentFile();
        if (dir != null && !dir.exists()) {
            dir.mkdirs();
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            if (bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                fos.flush();
                if (!tmp.renameTo(target) && target.exists()) {
                    tmp.delete();
                }
            } else if (tmp.exists()) {
                tmp.delete();
            }
        } catch (Throwable t) {
            if (tmp.exists()) {
                tmp.delete();
            }
        }
    }

    @Nullable
    private static Bitmap fetchBitmap(String rawUrl) {
        Bitmap disk = loadDiskCachedAvatar(rawUrl);
        if (disk != null) {
            return disk;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(rawUrl).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                try (InputStream is = conn.getInputStream()) {
                    Bitmap decoded = BitmapFactory.decodeStream(is);
                    if (decoded != null && !isBlankWhiteBitmap(decoded)) {
                        AVATAR_CACHE.put(rawUrl, decoded);
                        saveDiskCachedAvatar(rawUrl, decoded);
                    }
                    return decoded;
                }
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminAvatarChrome", "fetchBitmap avatar decode failed", t);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return null;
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
                if (badgeBg == 0) badgeBg = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
                if (badgeFg == 0) badgeFg = Theme.getColor(Theme.key_featuredStickers_buttonText, rp);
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
}
