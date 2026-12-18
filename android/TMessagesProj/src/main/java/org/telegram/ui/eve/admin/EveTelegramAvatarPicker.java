package org.telegram.ui.eve.admin;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ImageUpdater;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;

/**
 * Reusable wrapper around Telegram's official ImageUpdater (Gallery Grid, Camera,
 * Circular PhotoCropActivity, and Avatar/Emoji Constructor) in local-capture mode
 * (setUploadAfterSelect(false)). Intercepts the cropped 800x800 image bytes locally
 * before MTProto upload so Exams, Sub-Exams, Mock Tests, and the Announcements
 * Channel can upload directly to EVE's Cloudflare Worker backend.
 */
public final class EveTelegramAvatarPicker {

    public interface Delegate {
        void onAvatarCaptured(@NonNull byte[] imageBytes, @NonNull String mimeType, @Nullable Bitmap previewBitmap);
        default void onAnimatedEmojiAvatarCaptured(
                long documentId,
                @NonNull int[] backgroundColors,
                @NonNull byte[] fallbackPngBytes,
                @NonNull String mimeType,
                @Nullable Bitmap previewBitmap) {
            onAvatarCaptured(fallbackPngBytes, mimeType, previewBitmap);
        }
        default void onAnimatedStickerAvatarCaptured(
                long stickersetId,
                long stickersetAccessHash,
                long stickerId,
                @NonNull int[] backgroundColors,
                @NonNull byte[] fallbackPngBytes,
                @NonNull String mimeType,
                @Nullable Bitmap previewBitmap) {
            onAvatarCaptured(fallbackPngBytes, mimeType, previewBitmap);
        }
        default void onAnimatedStickerAvatarCaptured(
                long stickersetId,
                long stickersetAccessHash,
                @Nullable String stickersetShortName,
                long stickerId,
                @NonNull int[] backgroundColors,
                @NonNull byte[] fallbackPngBytes,
                @NonNull String mimeType,
                @Nullable Bitmap previewBitmap) {
            onAnimatedStickerAvatarCaptured(
                    stickersetId, stickersetAccessHash, stickerId, backgroundColors, fallbackPngBytes, mimeType, previewBitmap);
        }
        default void onAvatarRemoved() {}
    }

    private static final int MAX_UPLOAD_BYTES = 5 * 1024 * 1024;

    private final BaseFragment parentFragment;
    private final Delegate delegate;
    private final ImageUpdater imageUpdater;
    private final int currentAccount;
    private boolean destroyed = false;

    public EveTelegramAvatarPicker(@NonNull BaseFragment parentFragment, boolean isChannel, @NonNull Delegate delegate) {
        this.parentFragment = parentFragment;
        this.delegate = delegate;
        this.currentAccount = UserConfig.selectedAccount;

        // Open Telegram's official ChatAttachAlert/PhotoCropActivity pipeline with local-only output.
        this.imageUpdater = new ImageUpdater(false, isChannel ? ImageUpdater.FOR_TYPE_CHANNEL : ImageUpdater.FOR_TYPE_GROUP, true);
        this.imageUpdater.parentFragment = parentFragment;
        this.imageUpdater.setEveLocalAvatarMode(true);
        this.imageUpdater.setSearchAvailable(false, true);
        this.imageUpdater.setUploadAfterSelect(false);
        this.imageUpdater.setDelegate(new ImageUpdater.ImageUpdaterDelegate() {
            @Override
            public void didUploadPhoto(
                    TLRPC.InputFile photo,
                    TLRPC.InputFile video,
                    double videoStartTimestamp,
                    String videoPath,
                    TLRPC.PhotoSize bigSize,
                    TLRPC.PhotoSize smallSize,
                    boolean isVideo,
                    TLRPC.VideoSize emojiMarkup) {
                extractCapturedBytes(bigSize, smallSize, emojiMarkup);
            }
        });
    }

    public void setHideBackgroundPicker(boolean hideBackgroundPicker) {
        this.imageUpdater.setEveHideBackgroundPicker(hideBackgroundPicker);
    }

    public static final class ExtraSheetAction {
        public final String label;
        public final int iconRes;
        public final Runnable onClick;

        public ExtraSheetAction(@NonNull String label, int iconRes, @NonNull Runnable onClick) {
            this.label = label;
            this.iconRes = iconRes;
            this.onClick = onClick;
        }
    }

    public void open(boolean hasExistingAvatar) {
        open(hasExistingAvatar, (String) null, 0, null);
    }

    public void open(
            boolean hasExistingAvatar,
            @Nullable String extraActionLabel,
            int extraActionIconRes,
            @Nullable Runnable onExtraAction) {
        java.util.ArrayList<ExtraSheetAction> extras = new java.util.ArrayList<>();
        if (extraActionLabel != null && !extraActionLabel.trim().isEmpty() && onExtraAction != null) {
            extras.add(new ExtraSheetAction(extraActionLabel, extraActionIconRes, onExtraAction));
        }
        open(hasExistingAvatar, extras, null);
    }

    public void open(
            boolean hasExistingAvatar,
            @Nullable java.util.List<ExtraSheetAction> extraActions,
            @Nullable String removeLabelOverride) {
        if (destroyed || parentFragment.getParentActivity() == null || parentFragment.getParentLayout() == null) {
            return;
        }
        boolean hasExtras = extraActions != null && !extraActions.isEmpty();
        if (!hasExistingAvatar && !hasExtras) {
            openImageUpdaterMenu();
            return;
        }
        BottomSheet.Builder builder = new BottomSheet.Builder(parentFragment.getParentActivity(), false, parentFragment.getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.ChoosePhoto), true);
        java.util.ArrayList<CharSequence> labelList = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> iconList = new java.util.ArrayList<>();
        java.util.ArrayList<Runnable> actionList = new java.util.ArrayList<>();
        labelList.add(LocaleController.getString(R.string.ChooseFromGallery) + " / Camera");
        iconList.add(R.drawable.msg_photos);
        actionList.add(this::openImageUpdaterMenu);
        if (hasExtras) {
            for (ExtraSheetAction extra : extraActions) {
                if (extra == null || extra.label.trim().isEmpty() || extra.onClick == null) continue;
                labelList.add(extra.label);
                iconList.add(extra.iconRes != 0 ? extra.iconRes : R.drawable.msg_photos);
                actionList.add(extra.onClick);
            }
        }
        int deleteIndex = -1;
        if (hasExistingAvatar) {
            deleteIndex = labelList.size();
            labelList.add(removeLabelOverride != null && !removeLabelOverride.trim().isEmpty()
                    ? removeLabelOverride
                    : LocaleController.getString(R.string.DeletePhoto));
            iconList.add(R.drawable.msg_delete);
            actionList.add(delegate::onAvatarRemoved);
        }
        CharSequence[] items = labelList.toArray(new CharSequence[0]);
        int[] icons = new int[iconList.size()];
        for (int i = 0; i < iconList.size(); i++) {
            icons[i] = iconList.get(i);
        }
        builder.setItems(items, icons, (dialog, which) -> {
            if (which >= 0 && which < actionList.size()) {
                actionList.get(which).run();
            }
        });
        BottomSheet sheet = builder.create();
        if (parentFragment.showDialog(sheet) == null) {
            return;
        }
        if (deleteIndex >= 0) {
            try {
                sheet.setItemColor(deleteIndex, Theme.getColor(Theme.key_text_RedBold, parentFragment.getResourceProvider()),
                        Theme.getColor(Theme.key_text_RedRegular, parentFragment.getResourceProvider()));
                if (sheet.getItemViews().size() > deleteIndex) {
                    BottomSheet.BottomSheetCell deleteCell = sheet.getItemViews().get(deleteIndex);
                    if (deleteCell != null && deleteCell.getTextView() != null && deleteCell.getImageView() != null) {
                        deleteCell.getTextView().setTextColor(Theme.getColor(Theme.key_text_RedBold, parentFragment.getResourceProvider()));
                        deleteCell.getImageView().setColorFilter(new android.graphics.PorterDuffColorFilter(
                                Theme.getColor(Theme.key_text_RedRegular, parentFragment.getResourceProvider()),
                                android.graphics.PorterDuff.Mode.MULTIPLY));
                    }
                }
            } catch (Throwable t) {
                FileLog.e("EveTelegramAvatarPicker: failed styling delete item", t);
            }
        }
    }

    public void openEmojiStickerConstructor(@Nullable String currentDescriptor) {
        if (destroyed || parentFragment.getParentActivity() == null) {
            return;
        }
        try {
            TLRPC.VideoSize markup = EveAnimatedEmojiHelper.toVideoSizeMarkup(
                    EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(currentDescriptor));
            imageUpdater.showAvatarConstructor(markup);
        } catch (Throwable t) {
            FileLog.e("EveTelegramAvatarPicker: showAvatarConstructor failed, falling back to menu", t);
            openImageUpdaterMenu();
        }
    }

    private void openImageUpdaterMenu() {
        if (destroyed || parentFragment.getParentActivity() == null) {
            return;
        }
        try {
            imageUpdater.openMenu(false, () -> {}, null, 0);
        } catch (Throwable t) {
            FileLog.e("EveTelegramAvatarPicker: openMenu failed, falling back to gallery", t);
            try {
                imageUpdater.openGallery();
            } catch (Throwable inner) {
                FileLog.e("EveTelegramAvatarPicker: openGallery fallback failed", inner);
            }
        }
    }

    private void extractCapturedBytes(
            @Nullable TLRPC.PhotoSize bigSize,
            @Nullable TLRPC.PhotoSize smallSize,
            @Nullable TLRPC.VideoSize emojiMarkup) {
        final long animDocId;
        final boolean isSticker;
        final long stickersetId;
        final long stickersetAccessHash;
        final String stickersetShortName;
        final long stickerId;
        final int[] animColors;
        if (emojiMarkup instanceof TLRPC.TL_videoSizeEmojiMarkup) {
            TLRPC.TL_videoSizeEmojiMarkup em = (TLRPC.TL_videoSizeEmojiMarkup) emojiMarkup;
            animDocId = em.emoji_id;
            isSticker = false;
            stickersetId = 0L;
            stickersetAccessHash = 0L;
            stickersetShortName = "";
            stickerId = 0L;
            animColors = extractColors(em.background_colors);
        } else if (emojiMarkup instanceof TLRPC.TL_videoSizeStickerMarkup) {
            TLRPC.TL_videoSizeStickerMarkup sm = (TLRPC.TL_videoSizeStickerMarkup) emojiMarkup;
            animDocId = 0L;
            isSticker = true;
            long resolvedSetId = sm.stickerset != null ? sm.stickerset.id : 0L;
            long resolvedAccessHash = sm.stickerset != null ? sm.stickerset.access_hash : 0L;
            String resolvedShortName = (sm.stickerset != null && !TextUtils.isEmpty(sm.stickerset.short_name))
                    ? sm.stickerset.short_name.trim()
                    : "";
            if (sm.stickerset != null && (resolvedSetId == 0L || resolvedShortName.isEmpty())) {
                try {
                    TLRPC.TL_messages_stickerSet cachedSet = MediaDataController.getInstance(currentAccount).getStickerSet(sm.stickerset, true);
                    if (cachedSet != null && cachedSet.set != null) {
                        if (resolvedSetId == 0L && cachedSet.set.id != 0L) {
                            resolvedSetId = cachedSet.set.id;
                            resolvedAccessHash = cachedSet.set.access_hash;
                        }
                        if (resolvedShortName.isEmpty() && !TextUtils.isEmpty(cachedSet.set.short_name)) {
                            resolvedShortName = cachedSet.set.short_name.trim();
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            stickersetId = resolvedSetId;
            stickersetAccessHash = resolvedAccessHash;
            stickersetShortName = resolvedShortName;
            stickerId = sm.sticker_id;
            animColors = extractColors(sm.background_colors);
        } else {
            animDocId = 0L;
            isSticker = false;
            stickersetId = 0L;
            stickersetAccessHash = 0L;
            stickersetShortName = "";
            stickerId = 0L;
            animColors = new int[0];
        }
        Utilities.globalQueue.postRunnable(() -> {
            byte[] bytes = null;
            String mime = "image/jpeg";
            Bitmap preview = imageUpdater.getPreviewBitmap();

            File targetFile = resolveCacheFile(bigSize);
            if (targetFile == null || !targetFile.exists() || targetFile.length() == 0) {
                targetFile = resolveCacheFile(smallSize);
            }
            if (targetFile != null && targetFile.exists() && targetFile.length() > 0) {
                bytes = readFileBytesBounded(targetFile);
                if (targetFile.getName().toLowerCase().endsWith(".png")) {
                    mime = "image/png";
                } else if (targetFile.getName().toLowerCase().endsWith(".webp")) {
                    mime = "image/webp";
                }
            }
            if ((bytes == null || bytes.length == 0) && preview != null && !preview.isRecycled()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                preview.compress(Bitmap.CompressFormat.JPEG, 92, bos);
                bytes = bos.toByteArray();
                mime = "image/jpeg";
            }
            if (preview == null && bytes != null && bytes.length > 0) {
                try {
                    preview = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                } catch (Throwable t) {
                    EveErrorReporter.report("EveTelegramAvatarPicker", "BitmapFactory decodeByteArray failed", t);
                }
            }

            final byte[] safeBytes = bytes != null ? bytes : new byte[0];
            final String finalMime = mime;
            final Bitmap finalPreview = preview;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                if (isSticker && stickerId != 0L) {
                    delegate.onAnimatedStickerAvatarCaptured(
                            stickersetId, stickersetAccessHash, stickersetShortName, stickerId,
                            animColors, safeBytes, finalMime, finalPreview);
                } else if (animDocId != 0L) {
                    delegate.onAnimatedEmojiAvatarCaptured(animDocId, animColors, safeBytes, finalMime, finalPreview);
                } else if (safeBytes.length > 0) {
                    delegate.onAvatarCaptured(safeBytes, finalMime, finalPreview);
                }
            });
        });
    }

    @NonNull
    private static int[] extractColors(@Nullable java.util.List<Integer> rawColors) {
        if (rawColors == null || rawColors.isEmpty()) {
            return new int[0];
        }
        int[] out = new int[rawColors.size()];
        for (int i = 0; i < rawColors.size(); i++) {
            out[i] = rawColors.get(i);
        }
        return out;
    }

    @Nullable
    private File resolveCacheFile(@Nullable TLRPC.PhotoSize size) {
        if (size == null || size.location == null) {
            return null;
        }
        try {
            File f = FileLoader.getInstance(currentAccount).getPathToAttach(size, true);
            if (f != null && f.exists()) {
                return f;
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveTelegramAvatarPicker", "getPathToAttach cache lookup failed", t);
        }
        try {
            File dir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE);
            if (dir != null) {
                return new File(dir, size.location.volume_id + "_" + size.location.local_id + ".jpg");
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveTelegramAvatarPicker", "MEDIA_DIR_CACHE fallback lookup failed", t);
        }
        return null;
    }

    @Nullable
    private static byte[] readFileBytesBounded(@NonNull File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > MAX_UPLOAD_BYTES) {
                    FileLog.e("EveTelegramAvatarPicker: captured avatar exceeds 5MB cap");
                    return null;
                }
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            FileLog.e("EveTelegramAvatarPicker: failed reading cropped image", t);
            return null;
        }
    }

    public void onResume() {
        imageUpdater.onResume();
    }

    public void onPause() {
        imageUpdater.onPause();
    }

    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        imageUpdater.onActivityResult(requestCode, resultCode, data);
    }

    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        imageUpdater.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
    }

    public void destroy() {
        destroyed = true;
        imageUpdater.clear();
    }
}
