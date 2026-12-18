package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.eve.exams.EveBannerActionRouter;
import org.telegram.ui.eve.exams.EveBannerCardRenderer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Unified Create / Edit / Duplicate editor for EVE Banners, Promotions, Countdowns & Festival Wishes.
 */
public class EveAdminBannerEditorFragment extends BaseFragment {

    private static final int REQ_PICK_BANNER_MEDIA = 6102;
    private static final int REQ_PICK_POSTER_IMAGE = 6103;
    private static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_GIF_BYTES = 5 * 1024 * 1024;
    private static final int MAX_VIDEO_BYTES = 20 * 1024 * 1024;

    private static final int ID_PREVIEW = 200;
    private static final int ID_TARGET_EXAM = 201;
    private static final int ID_PICK_MEDIA = 202;
    private static final int ID_RECROP_MEDIA = 203;
    private static final int ID_PICK_POSTER = 204;
    private static final int ID_PICK_STICKER = 205;
    private static final int ID_WISH_TITLE = 206;
    private static final int ID_WISH_SUBTITLE = 207;
    private static final int ID_BG_THEME = 208;
    private static final int ID_SIZE_PRESET = 209;
    private static final int ID_TARGET_AT = 210;
    private static final int ID_TIMEZONE = 211;
    private static final int ID_EXPIRED_MODE = 212;
    private static final int ID_EXPIRED_TEXT = 213;
    private static final int ID_LINK_LABEL = 214;
    private static final int ID_ACTION_TYPE = 215;
    private static final int ID_ACTION_TARGET = 216;
    private static final int ID_HIDE_CLOSE = 217;
    private static final int ID_FREQ_CAP = 218;
    private static final int ID_STARTS_AT = 219;
    private static final int ID_ENDS_AT = 220;
    private static final int ID_CONTENT_DESC = 221;
    private static final int ID_SAVE_ACTIVE = 222;
    private static final int ID_SAVE_DRAFT = 223;
    private static final int ID_SAVE_PAUSED = 224;

    private static final String[] GRADIENT_NAMES = new String[] {
            "Festive Amber & Gold",
            "Royal Indigo & Blue",
            "Emerald Forest",
            "Sunset Coral & Rose",
            "Midnight Violet",
            "Dark Obsidian"
    };
    private static final String[] GRADIENT_HEX = new String[] {
            "#B45309,#F59E0B",
            "#1E3A8A,#2563EB",
            "#065F46,#10B981",
            "#9F1239,#F43F5E",
            "#4C1D95,#8B5CF6",
            "#0F172A,#1E293B"
    };

    private static final String[] CAP_LABELS = new String[] {
            "Unlimited",
            "1x per device (Lifetime)",
            "2x per device (Lifetime)",
            "3x per device (Lifetime)",
            "1x per day (Per Device)"
    };
    private static final int[] CAP_MAX = new int[] { 0, 1, 2, 3, 1 };
    private static final String[] CAP_WINDOW = new String[] { "lifetime", "lifetime", "lifetime", "lifetime", "daily" };

    @Nullable private final EveAdminModels.BannerItem editingBanner;
    private final boolean duplicateMode;
    @Nullable private final Runnable onSaved;

    private UniversalRecyclerView listView;
    private FrameLayout previewHost;
    private EveBannerCardRenderer.CardHandle previewCard;
    private EveTelegramAvatarPicker avatarPicker;

    private String placement;
    private String targetExamId;
    private String contentKind;
    private String mediaType;
    private String sizePreset;
    private int customHeightDp;
    private String linkDisplayMode;
    private String linkLabel;
    private String actionType;
    private String actionTarget;
    private String stickerDescriptor;
    private String wishTitle;
    private String wishSubtitle;
    private String wishBgColors;
    private boolean hideCloseButton;
    private int autoDismissSeconds;
    private long targetAt;
    private String timezone;
    private String countdownExpiredMode;
    private String countdownExpiredText;
    private int maxImpressionsPerDevice;
    private String frequencyWindow;
    private long startsAt;
    private long endsAt;
    private String contentDescription;

    @Nullable private Uri sourceMediaUri;
    @Nullable private byte[] pendingMediaBytes;
    @Nullable private String pendingMediaFileName;
    @Nullable private String pendingMediaMime;
    @Nullable private byte[] pendingPosterBytes;
    @Nullable private String pendingPosterMime;
    private boolean saving = false;
    private boolean destroyed = false;

    public EveAdminBannerEditorFragment(@Nullable Runnable onSaved) {
        this(null, false, EveAdminModels.BannerItem.PLACEMENT_HOME, EveAdminModels.BannerItem.KIND_MEDIA, onSaved);
    }

    public EveAdminBannerEditorFragment(
            @Nullable EveAdminModels.BannerItem existing,
            boolean duplicateMode,
            @Nullable String defaultPlacement,
            @Nullable String defaultKind,
            @Nullable Runnable onSaved) {
        this.editingBanner = existing;
        this.duplicateMode = duplicateMode;
        this.onSaved = onSaved;

        if (existing != null) {
            this.placement = existing.placement;
            this.targetExamId = existing.targetExamId;
            this.contentKind = existing.contentKind;
            this.mediaType = existing.mediaType;
            this.sizePreset = existing.sizePreset;
            this.customHeightDp = existing.customHeightDp > 0
                    ? existing.customHeightDp
                    : (existing.isStickerWish() ? 132 : (existing.isGif() ? 136 : 0));
            this.linkDisplayMode = existing.linkDisplayMode;
            this.linkLabel = existing.linkLabel;
            this.actionType = existing.actionType;
            this.actionTarget = existing.actionTarget;
            this.stickerDescriptor = existing.stickerDescriptor;
            this.wishTitle = existing.wishTitle;
            this.wishSubtitle = existing.wishSubtitle;
            this.wishBgColors = !TextUtils.isEmpty(existing.wishBgColors) ? existing.wishBgColors : GRADIENT_HEX[0];
            this.hideCloseButton = existing.hideCloseButton;
            this.autoDismissSeconds = existing.autoDismissSeconds > 0 ? existing.autoDismissSeconds : 5;
            this.targetAt = existing.targetAt;
            this.timezone = !TextUtils.isEmpty(existing.timezone) ? existing.timezone : "Asia/Kolkata";
            this.countdownExpiredMode = !TextUtils.isEmpty(existing.countdownExpiredMode) ? existing.countdownExpiredMode : "hide";
            this.countdownExpiredText = existing.countdownExpiredText;
            this.maxImpressionsPerDevice = existing.maxImpressionsPerDevice;
            this.frequencyWindow = existing.frequencyWindow;
            this.startsAt = existing.startsAt;
            this.endsAt = existing.endsAt;
            this.contentDescription = existing.contentDescription;
        } else {
            this.placement = !TextUtils.isEmpty(defaultPlacement)
                    ? defaultPlacement
                    : EveAdminModels.BannerItem.PLACEMENT_HOME;
            this.targetExamId = "";
            this.contentKind = !TextUtils.isEmpty(defaultKind)
                    ? defaultKind
                    : EveAdminModels.BannerItem.KIND_MEDIA;
            this.mediaType = "image";
            this.sizePreset = EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(this.placement)
                    ? EveAdminModels.BannerItem.PRESET_POPUP_STANDARD_4_3
                    : EveAdminModels.BannerItem.PRESET_STANDARD_28_1;
            this.customHeightDp = EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(this.contentKind) ? 132 : 136;
            this.linkDisplayMode = EveAdminModels.BannerItem.LINK_MODE_HIDDEN;
            this.linkLabel = "";
            this.actionType = EveAdminModels.BannerItem.ACTION_NONE;
            this.actionTarget = "";
            this.stickerDescriptor = "";
            this.wishTitle = "";
            this.wishSubtitle = "";
            this.wishBgColors = GRADIENT_HEX[0];
            this.hideCloseButton = false;
            this.autoDismissSeconds = 5;
            this.targetAt = System.currentTimeMillis() + 7L * 24L * 3600L * 1000L;
            this.timezone = "Asia/Kolkata";
            this.countdownExpiredMode = "hide";
            this.countdownExpiredText = "";
            this.maxImpressionsPerDevice = 0;
            this.frequencyWindow = "lifetime";
            this.startsAt = 0L;
            this.endsAt = 0L;
            this.contentDescription = "";
        }
    }

    public static boolean isValidHttpsOrEmpty(@Nullable String raw) {
        return EveBannerActionRouter.isValidHttpsOrEmpty(raw);
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected boolean useFadeDrawableForActionBar() {
        return false;
    }

    @Nullable
    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        avatarPicker = new EveTelegramAvatarPicker(this, true, new EveTelegramAvatarPicker.Delegate() {
            @Override
            public void onAvatarCaptured(@NonNull byte[] imageBytes, @NonNull String mimeType, @Nullable Bitmap previewBitmap) {
                if (getParentActivity() != null) {
                    BulletinFactory.of(EveAdminBannerEditorFragment.this)
                            .createSimpleBulletin(R.raw.info, "Select an animated Telegram emoji or sticker for Wishes")
                            .show();
                }
            }

            @Override
            public void onAnimatedEmojiAvatarCaptured(
                    long documentId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                stickerDescriptor = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(documentId, backgroundColors);
                if (TextUtils.isEmpty(wishBgColors) && backgroundColors.length >= 2) {
                    wishBgColors = formatColorPair(backgroundColors[0], backgroundColors[1]);
                }
                refreshForm();
            }

            @Override
            public void onAnimatedStickerAvatarCaptured(
                    long stickersetId,
                    long stickersetAccessHash,
                    @Nullable String stickersetShortName,
                    long stickerId,
                    @NonNull int[] backgroundColors,
                    @NonNull byte[] fallbackPngBytes,
                    @NonNull String mimeType,
                    @Nullable Bitmap previewBitmap) {
                stickerDescriptor = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                        stickersetId, stickersetAccessHash, stickersetShortName, stickerId, backgroundColors, null);
                if (TextUtils.isEmpty(wishBgColors) && backgroundColors.length >= 2) {
                    wishBgColors = formatColorPair(backgroundColors[0], backgroundColors[1]);
                }
                refreshForm();
            }

            @Override
            public void onAvatarRemoved() {
                stickerDescriptor = "";
                refreshForm();
            }
        });

        String title = editingBanner == null
                ? "New Promotion"
                : (duplicateMode ? "Duplicate Promotion" : "Edit Promotion");

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                title,
                buildSubtitle(),
                false,
                false,
                this::fillItems,
                this::onClick,
                null,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) finishFragment();
                    }
                },
                null
        );
        listView = chrome.listView;

        previewHost = new FrameLayout(context);
        previewHost.setPadding(dp(16), dp(8), dp(16), dp(8));
        previewCard = EveBannerCardRenderer.createCard(context, getResourceProvider(), true);
        previewCard.setTrackingEnabled(false);
        previewHost.addView(previewCard.card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        bindLivePreview();

        fragmentView = chrome.rootView;
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (avatarPicker != null) avatarPicker.onResume();
        if (previewCard != null) previewCard.resume();
    }

    @Override
    public void onPause() {
        super.onPause();
        if (avatarPicker != null) avatarPicker.onPause();
        if (previewCard != null) previewCard.pause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (avatarPicker != null) {
            avatarPicker.destroy();
            avatarPicker = null;
        }
        if (previewCard != null) {
            previewCard.release();
            previewCard = null;
        }
        super.onFragmentDestroy();
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_BANNER_MEDIA || requestCode == REQ_PICK_POSTER_IMAGE) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                if (requestCode == REQ_PICK_BANNER_MEDIA) {
                    handlePickedMediaUri(uri);
                } else {
                    handlePickedPosterUri(uri);
                }
            }
            return;
        }
        if (avatarPicker != null) {
            avatarPicker.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
        if (avatarPicker != null) {
            avatarPicker.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
    }

    private String buildSubtitle() {
        return EveAdminModels.BannerItem.getPresetLabel(sizePreset) + " \u2022 Live Preview";
    }

    private void refreshForm() {
        if (destroyed) return;
        if (simpleActionBar != null) {
            simpleActionBar.setSubtitle(buildSubtitle());
        }
        bindLivePreview();
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private EveAdminModels.BannerItem buildPreviewBannerItem() {
        boolean isPopup = EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement);
        String resolvedUrl = pendingMediaBytes == null && editingBanner != null ? editingBanner.imageUrl : "";
        String resolvedPosterUrl = pendingPosterBytes == null && editingBanner != null ? editingBanner.posterUrl : "";
        String resolvedStorage = editingBanner != null ? editingBanner.storagePath : "";
        return new EveAdminModels.BannerItem(
                editingBanner != null ? editingBanner.id : "preview",
                resolvedUrl,
                EveAdminModels.BannerItem.ACTION_URL.equals(actionType) ? actionTarget : "",
                linkLabel,
                editingBanner != null ? editingBanner.sortOrder : 0,
                EveAdminModels.BannerItem.KIND_MEDIA.equals(contentKind) ? mediaType : "",
                true,
                resolvedStorage,
                placement,
                targetExamId,
                contentKind,
                sizePreset,
                customHeightDp,
                linkDisplayMode,
                actionType,
                actionTarget,
                stickerDescriptor,
                wishTitle,
                wishSubtitle,
                wishBgColors,
                isPopup && EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind) && hideCloseButton,
                autoDismissSeconds,
                targetAt,
                timezone,
                countdownExpiredMode,
                countdownExpiredText,
                maxImpressionsPerDevice,
                frequencyWindow,
                editingBanner != null ? editingBanner.capVersion : 1,
                startsAt,
                endsAt,
                EveAdminModels.BannerItem.STATUS_ACTIVE,
                resolvedPosterUrl,
                "",
                contentDescription,
                0L,
                System.currentTimeMillis(),
                "all",
                EveAdminModels.BannerStats.EMPTY
        );
    }

    private void bindLivePreview() {
        if (previewCard == null || previewHost == null) return;
        EveAdminModels.BannerItem preview = buildPreviewBannerItem();
        int screenWidth = Math.max(dp(260), AndroidUtilities.displaySize.x - dp(32));
        int cardWidth = EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement)
                ? Math.min(screenWidth, dp(320))
                : screenWidth;
        int cardHeight = preview.computeHeightPx(cardWidth, AndroidUtilities.density);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) previewCard.card.getLayoutParams();
        if (lp == null) {
            lp = LayoutHelper.createFrame(cardWidth, cardHeight, Gravity.CENTER);
        } else {
            lp.width = cardWidth;
            lp.height = cardHeight;
            lp.gravity = Gravity.CENTER;
        }
        previewCard.card.setLayoutParams(lp);
        previewCard.bind(preview, this, pendingMediaBytes, sourceMediaUri, pendingMediaMime, pendingPosterBytes);
        previewCard.setVisibleRatio(1.0f);
        previewCard.resume();
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items, simpleActionBar);

        items.add(UItem.asHeader("Live Student Preview"));
        items.add(UItem.asCustom(ID_PREVIEW, previewHost));

        items.add(UItem.asHeader("Content Type"));
        int kindIndex = EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind) ? 1
                : (EveAdminModels.BannerItem.KIND_COUNTDOWN.equals(contentKind) ? 2 : 0);
        items.add(UItem.asSlideView(new String[] { "Media", "Wish", "Countdown" }, kindIndex, idx -> {
            if (idx == null) return;
            String nextKind = idx == 1
                    ? EveAdminModels.BannerItem.KIND_STICKER_WISH
                    : (idx == 2 ? EveAdminModels.BannerItem.KIND_COUNTDOWN : EveAdminModels.BannerItem.KIND_MEDIA);
            if (!nextKind.equals(contentKind)) {
                contentKind = nextKind;
                if (EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind)) {
                    if (customHeightDp < 64 || customHeightDp > 200) customHeightDp = 132;
                } else {
                    hideCloseButton = false;
                }
                refreshForm();
            }
        }));

        items.add(UItem.asHeader("Placement"));
        int placeIndex = EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement) ? 1
                : (EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(placement) ? 2 : 0);
        items.add(UItem.asSlideView(new String[] { "Home Carousel", "Startup Popup", "Inside Exams" }, placeIndex, idx -> {
            if (idx == null) return;
            String nextPlacement = idx == 1
                    ? EveAdminModels.BannerItem.PLACEMENT_POPUP
                    : (idx == 2 ? EveAdminModels.BannerItem.PLACEMENT_EXAM : EveAdminModels.BannerItem.PLACEMENT_HOME);
            if (!nextPlacement.equals(placement)) {
                placement = nextPlacement;
                ensureValidSizePresetForPlacement();
                if (!EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement)) {
                    hideCloseButton = false;
                }
                refreshForm();
            }
        }));

        if (EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(placement)) {
            items.add(UItem.asButton(
                    ID_TARGET_EXAM,
                    R.drawable.msg_list,
                    "Target Exam",
                    TextUtils.isEmpty(targetExamId) ? "All Exams" : targetExamId
            ));
        }

        boolean isGif = EveAdminModels.BannerItem.KIND_MEDIA.equals(contentKind) && "gif".equalsIgnoreCase(mediaType);
        boolean isVideo = EveAdminModels.BannerItem.KIND_MEDIA.equals(contentKind) && "video".equalsIgnoreCase(mediaType);
        boolean isWish = EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind);
        boolean isCountdown = EveAdminModels.BannerItem.KIND_COUNTDOWN.equals(contentKind);

        if (EveAdminModels.BannerItem.KIND_MEDIA.equals(contentKind)) {
            items.add(UItem.asHeader("Media File"));
            String pickVal = pendingMediaBytes != null
                    ? (isGif ? "Animated GIF (" + (pendingMediaBytes.length / 1024) + " KB)"
                    : (isVideo ? "Video (" + (pendingMediaBytes.length / 1024) + " KB)"
                    : "Cropped Image (" + (pendingMediaBytes.length / 1024) + " KB)"))
                    : (editingBanner != null && !TextUtils.isEmpty(editingBanner.imageUrl) ? "Existing Media Kept" : "Choose Image, GIF, or Video");
            items.add(UItem.asButton(ID_PICK_MEDIA, R.drawable.msg_photos, "Select Photo / GIF / Video", pickVal));
            if (sourceMediaUri != null && !isGif && !isVideo) {
                items.add(UItem.asButton(ID_RECROP_MEDIA, R.drawable.media_crop, "Re-crop Image to Selected Ratio"));
            }
            if (isVideo) {
                String posterStatus = pendingPosterBytes != null
                        ? "Ready (" + (pendingPosterBytes.length / 1024) + " KB)"
                        : (editingBanner != null && !TextUtils.isEmpty(editingBanner.posterUrl) ? "Existing Poster" : "Required (Auto or Pick)");
                items.add(UItem.asButton(ID_PICK_POSTER, R.drawable.msg_gallery, "Video Poster Frame", posterStatus));
            }
            items.add(UItem.asShadow(isGif
                    ? "Animated GIFs bypass the static cropper automatically to preserve motion and original aspect ratio."
                    : "Photos and Video poster frames use a locked aspect-ratio cropper matching the chosen size preset."));
        } else if (isWish) {
            items.add(UItem.asHeader("Telegram Sticker / Animated Emoji"));
            boolean hasSticker = !TextUtils.isEmpty(stickerDescriptor);
            items.add(UItem.asButton(
                    ID_PICK_STICKER,
                    R.drawable.msg_sticker,
                    "Sticker / Animated Emoji",
                    hasSticker ? "Selected" : "Tap to Pick"
            ));
            items.add(UItem.asButton(ID_WISH_TITLE, "Wish Headline", TextUtils.isEmpty(wishTitle) ? "Optional (e.g. Happy Diwali!)" : wishTitle));
            items.add(UItem.asButton(ID_WISH_SUBTITLE, "Wish Message", TextUtils.isEmpty(wishSubtitle) ? "Optional subtitle" : wishSubtitle));
            items.add(UItem.asButton(ID_BG_THEME, "Card Background Gradient", findGradientName(wishBgColors)));
        } else if (isCountdown) {
            items.add(UItem.asHeader("Countdown Configuration"));
            items.add(UItem.asButton(ID_WISH_TITLE, "Headline Title", TextUtils.isEmpty(wishTitle) ? "e.g. Scholarship Test Starts In" : wishTitle));
            items.add(UItem.asButton(ID_WISH_SUBTITLE, "Subtitle", TextUtils.isEmpty(wishSubtitle) ? "Optional details" : wishSubtitle));
            items.add(UItem.asButton(ID_TARGET_AT, R.drawable.msg_calendar2, "Target Date & Time", formatTimestamp(targetAt, timezone)));
            items.add(UItem.asButton(ID_TIMEZONE, "Timezone", timezone));
            items.add(UItem.asButton(
                    ID_EXPIRED_MODE,
                    "When Countdown Ends",
                    "show_expired".equalsIgnoreCase(countdownExpiredMode) ? "Show Ended Message" : "Auto-Hide Banner"
            ));
            if ("show_expired".equalsIgnoreCase(countdownExpiredMode)) {
                items.add(UItem.asButton(ID_EXPIRED_TEXT, "Ended Message", TextUtils.isEmpty(countdownExpiredText) ? "Offer Ended" : countdownExpiredText));
            }
            items.add(UItem.asButton(ID_BG_THEME, "Card Background Gradient", findGradientName(wishBgColors)));
        }

        items.add(UItem.asHeader("Size Controls"));
        if (isGif) {
            int clamped = Math.min(260, Math.max(72, customHeightDp > 0 ? customHeightDp : 136));
            items.add(UItem.asIntSlideView(0, 72, clamped, 260, v -> v + "dp", val -> {
                if (val != null && val != customHeightDp) {
                    customHeightDp = Math.min(260, Math.max(72, val));
                    sizePreset = EveAdminModels.BannerItem.PRESET_CUSTOM;
                    bindLivePreview();
                }
            }));
            items.add(UItem.asShadow("Free custom height for Animated GIFs (72dp to 260dp) — not locked to fixed crop ratios."));
        } else if (isWish) {
            int clamped = Math.min(200, Math.max(64, customHeightDp > 0 ? customHeightDp : 132));
            items.add(UItem.asIntSlideView(0, 64, clamped, 200, v -> v + "dp", val -> {
                if (val != null && val != customHeightDp) {
                    customHeightDp = Math.min(200, Math.max(64, val));
                    sizePreset = EveAdminModels.BannerItem.PRESET_CUSTOM;
                    bindLivePreview();
                }
            }));
            items.add(UItem.asShadow("Smooth sticker card height scaling (64dp to 200dp) with instant live preview."));
        } else {
            items.add(UItem.asButton(ID_SIZE_PRESET, R.drawable.msg_photo_cropfix, "Aspect Ratio Preset", EveAdminModels.BannerItem.getPresetLabel(sizePreset)));
            items.add(UItem.asShadow(EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement)
                    ? "Popup presets: Compact (16:9), Standard (4:3), Square (1:1), Portrait Card (4:5)."
                    : "Banner presets: Slim (4:1) through Featured (4:3). Static images re-crop cleanly to the chosen aspect ratio."));
        }

        if (EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement)) {
            items.add(UItem.asHeader("Popup Dismiss Behavior"));
            if (isWish) {
                items.add(UItem.asButtonCheck(
                        ID_HIDE_CLOSE,
                        "Hide Close (\u00D7) Button",
                        "Allowed only for Festival Wishes; Back & outside-tap still dismiss"
                ).setChecked(hideCloseButton));
                if (hideCloseButton) {
                    int clampedSec = Math.min(10, Math.max(2, autoDismissSeconds));
                    items.add(UItem.asIntSlideView(0, 2, clampedSec, 10, s -> s + "s auto-dismiss", sec -> {
                        if (sec != null) {
                            autoDismissSeconds = Math.min(10, Math.max(2, sec));
                            bindLivePreview();
                        }
                    }));
                }
            } else {
                items.add(UItem.asButtonCheck(
                        ID_HIDE_CLOSE,
                        "Hide Close (\u00D7) Button",
                        "Locked ON: Close (\u00D7) button is mandatory for Media & Countdown popups"
                ).setChecked(false));
            }
        }

        items.add(UItem.asHeader("Link & Click Action"));
        int linkModeIdx = EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME.equals(linkDisplayMode) ? 1 : 0;
        items.add(UItem.asSlideView(new String[] { "Hidden (Tap Card)", "Custom Name CTA" }, linkModeIdx, idx -> {
            if (idx == null) return;
            String nextMode = idx == 1
                    ? EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME
                    : EveAdminModels.BannerItem.LINK_MODE_HIDDEN;
            if (!nextMode.equals(linkDisplayMode)) {
                linkDisplayMode = nextMode;
                refreshForm();
            }
        }));
        if (EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME.equals(linkDisplayMode)) {
            items.add(UItem.asButton(ID_LINK_LABEL, "CTA Button Text", TextUtils.isEmpty(linkLabel) ? "e.g. Explore Now" : linkLabel));
        }
        items.add(UItem.asButton(ID_ACTION_TYPE, R.drawable.msg_link, "Tap Action", describeActionType(actionType)));
        if (EveAdminModels.BannerItem.ACTION_URL.equals(actionType)) {
            items.add(UItem.asButton(ID_ACTION_TARGET, "HTTPS Destination URL", TextUtils.isEmpty(actionTarget) ? "https://..." : actionTarget));
        } else if (EveAdminModels.BannerItem.ACTION_EXAM.equals(actionType)) {
            items.add(UItem.asButton(ID_ACTION_TARGET, "Destination Exam", TextUtils.isEmpty(actionTarget) ? "Select Exam" : actionTarget));
        }

        items.add(UItem.asHeader("Per-Device Cap, Schedule & Accessibility"));
        items.add(UItem.asButton(ID_FREQ_CAP, "Per Device Frequency Cap", describeFrequencyCap()));
        items.add(UItem.asButton(ID_STARTS_AT, "Starts At", startsAt > 0L ? formatTimestamp(startsAt, timezone) : "Immediately"));
        items.add(UItem.asButton(ID_ENDS_AT, "Ends At", endsAt > 0L ? formatTimestamp(endsAt, timezone) : "No Expiry"));
        items.add(UItem.asButton(ID_CONTENT_DESC, "Accessibility Description", TextUtils.isEmpty(contentDescription) ? "Optional screen-reader summary" : contentDescription));

        items.add(UItem.asHeader("Publish"));
        items.add(UItem.asButton(ID_SAVE_ACTIVE, R.drawable.msg_text_check, saving ? "Saving..." : (editingBanner != null && !duplicateMode ? "Save & Keep Active" : "Publish Active")));
        items.add(UItem.asButton(ID_SAVE_DRAFT, R.drawable.msg_archive, "Save as Draft (Preview Only)"));
        if (editingBanner != null && !duplicateMode) {
            items.add(UItem.asButton(ID_SAVE_PAUSED, R.drawable.msg_block, "Save as Paused"));
        }
        items.add(UItem.asShadow(editingBanner != null && !duplicateMode
                ? "Editing metadata does not reset student frequency caps. Use 'Reset Frequency Cap' from the list menu when needed."
                : "Drafts are hidden from students and edge caches, but can be previewed directly from the Promotions list."));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (item == null || saving) return;
        switch (item.id) {
            case ID_TARGET_EXAM:
                showExamPickerDialog(selected -> {
                    targetExamId = selected;
                    refreshForm();
                }, true);
                break;
            case ID_PICK_MEDIA:
                launchMediaPicker(REQ_PICK_BANNER_MEDIA, new String[] { "image/*", "video/*" }, "Select Banner Image, GIF, or Video");
                break;
            case ID_RECROP_MEDIA:
                if (sourceMediaUri != null) {
                    launchCropperForImage(sourceMediaUri, null);
                }
                break;
            case ID_PICK_POSTER:
                launchMediaPicker(REQ_PICK_POSTER_IMAGE, new String[] { "image/jpeg", "image/png", "image/webp" }, "Select Video Poster Image");
                break;
            case ID_PICK_STICKER:
                if (avatarPicker != null) {
                    avatarPicker.openEmojiStickerConstructor(stickerDescriptor);
                }
                break;
            case ID_WISH_TITLE:
                promptText("Headline Title", wishTitle, false, val -> {
                    wishTitle = val;
                    refreshForm();
                });
                break;
            case ID_WISH_SUBTITLE:
                promptText("Subtitle Message", wishSubtitle, true, val -> {
                    wishSubtitle = val;
                    refreshForm();
                });
                break;
            case ID_BG_THEME:
                showGradientPicker();
                break;
            case ID_SIZE_PRESET:
                showSizePresetPicker();
                break;
            case ID_TARGET_AT:
                pickDateTime(targetAt > 0L ? targetAt : System.currentTimeMillis(), ts -> {
                    targetAt = ts;
                    refreshForm();
                }, false);
                break;
            case ID_TIMEZONE:
                showTimezonePicker();
                break;
            case ID_EXPIRED_MODE:
                showExpiredModePicker();
                break;
            case ID_EXPIRED_TEXT:
                promptText("Ended Message", countdownExpiredText, false, val -> {
                    countdownExpiredText = val;
                    refreshForm();
                });
                break;
            case ID_HIDE_CLOSE:
                if (EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind)) {
                    hideCloseButton = !hideCloseButton;
                    if (hideCloseButton && (autoDismissSeconds < 2 || autoDismissSeconds > 10)) {
                        autoDismissSeconds = 5;
                    }
                    refreshForm();
                } else {
                    BulletinFactory.of(this)
                            .createSimpleBulletin(R.raw.info, "Close (\u00D7) button can only be hidden for Festival Wishes")
                            .show();
                }
                break;
            case ID_LINK_LABEL:
                promptText("CTA Button Label", linkLabel, false, val -> {
                    linkLabel = val;
                    refreshForm();
                });
                break;
            case ID_ACTION_TYPE:
                showActionTypePicker();
                break;
            case ID_ACTION_TARGET:
                if (EveAdminModels.BannerItem.ACTION_EXAM.equals(actionType)) {
                    showExamPickerDialog(selected -> {
                        actionTarget = selected;
                        refreshForm();
                    }, false);
                } else {
                    promptText("HTTPS Destination URL", actionTarget, false, val -> {
                        actionTarget = val;
                        refreshForm();
                    });
                }
                break;
            case ID_FREQ_CAP:
                showFrequencyCapPicker();
                break;
            case ID_STARTS_AT:
                pickDateTime(startsAt > 0L ? startsAt : System.currentTimeMillis(), ts -> {
                    startsAt = ts;
                    refreshForm();
                }, true);
                break;
            case ID_ENDS_AT:
                pickDateTime(endsAt > 0L ? endsAt : System.currentTimeMillis() + 86400_000L, ts -> {
                    endsAt = ts;
                    refreshForm();
                }, true);
                break;
            case ID_CONTENT_DESC:
                promptText("Accessibility Description", contentDescription, false, val -> {
                    contentDescription = val;
                    refreshForm();
                });
                break;
            case ID_SAVE_ACTIVE:
                submitBanner(EveAdminModels.BannerItem.STATUS_ACTIVE);
                break;
            case ID_SAVE_DRAFT:
                submitBanner(EveAdminModels.BannerItem.STATUS_DRAFT);
                break;
            case ID_SAVE_PAUSED:
                submitBanner(EveAdminModels.BannerItem.STATUS_PAUSED);
                break;
            default:
                break;
        }
    }

    private void ensureValidSizePresetForPlacement() {
        String[] allowed = EveAdminModels.BannerItem.getPresetsForPlacement(placement);
        for (String p : allowed) {
            if (p.equals(sizePreset)) return;
        }
        if (!EveAdminModels.BannerItem.PRESET_CUSTOM.equals(sizePreset)) {
            sizePreset = allowed[Math.min(allowed.length - 1, EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement) ? 1 : 2)];
        }
    }

    private void launchMediaPicker(int reqCode, String[] mimeTypes, String chooserTitle) {
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
            startActivityForResult(Intent.createChooser(intent, chooserTitle), reqCode);
        } catch (Throwable t) {
            FileLog.e(t);
            BulletinFactory.of(this).createErrorBulletin("Unable to open media picker").show();
        }
    }

    private void handlePickedMediaUri(Uri uri) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        String resolvedMime = ctx.getContentResolver().getType(uri);
        byte[] rawBytes = readUriBytes(ctx, uri, MAX_VIDEO_BYTES + 1);
        if (rawBytes == null || rawBytes.length == 0) {
            BulletinFactory.of(this).createErrorBulletin("Could not read selected file").show();
            return;
        }
        if (rawBytes.length > MAX_VIDEO_BYTES) {
            BulletinFactory.of(this).createErrorBulletin("Selected file exceeds 20 MB limit").show();
            return;
        }

        String detectedKind = detectMediaKindFromHeader(rawBytes, resolvedMime);
        if ("gif".equals(detectedKind)) {
            if (rawBytes.length > MAX_GIF_BYTES) {
                BulletinFactory.of(this).createErrorBulletin("GIF exceeds 5 MB limit").show();
                return;
            }
            // Animated GIF bypasses static cropper completely!
            sourceMediaUri = uri;
            mediaType = "gif";
            pendingMediaBytes = rawBytes;
            pendingMediaMime = "image/gif";
            pendingMediaFileName = "banner.gif";
            if (customHeightDp < 72 || customHeightDp > 260) {
                customHeightDp = 136;
            }
            sizePreset = EveAdminModels.BannerItem.PRESET_CUSTOM;
            pendingPosterBytes = null;
            pendingPosterMime = null;
            refreshForm();
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "GIF loaded without cropping to preserve animation").show();
        } else if ("video".equals(detectedKind)) {
            sourceMediaUri = uri;
            mediaType = "video";
            pendingMediaBytes = rawBytes;
            pendingMediaMime = resolvedMime != null && resolvedMime.startsWith("video/") ? resolvedMime : "video/mp4";
            pendingMediaFileName = pendingMediaMime.contains("webm") ? "banner.webm" : "banner.mp4";
            ensureValidSizePresetForPlacement();
            extractVideoPosterFrameAsync(ctx, uri);
            refreshForm();
        } else if ("image".equals(detectedKind)) {
            if (rawBytes.length > MAX_IMAGE_BYTES) {
                BulletinFactory.of(this).createErrorBulletin("Image exceeds 5 MB limit").show();
                return;
            }
            sourceMediaUri = uri;
            mediaType = "image";
            ensureValidSizePresetForPlacement();
            launchCropperForImage(uri, rawBytes);
        } else {
            BulletinFactory.of(this).createErrorBulletin("Unsupported media file. Choose JPEG, PNG, WebP, GIF, MP4, or WebM.").show();
        }
    }

    private void handlePickedPosterUri(Uri uri) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        byte[] raw = readUriBytes(ctx, uri, MAX_IMAGE_BYTES + 1);
        if (raw == null || raw.length == 0 || raw.length > MAX_IMAGE_BYTES) {
            BulletinFactory.of(this).createErrorBulletin("Poster image must be <= 5 MB").show();
            return;
        }
        String kind = detectMediaKindFromHeader(raw, ctx.getContentResolver().getType(uri));
        if (!"image".equals(kind)) {
            BulletinFactory.of(this).createErrorBulletin("Video poster must be a static JPEG, PNG, or WebP image").show();
            return;
        }
        float ratio = EveAdminModels.BannerItem.getPresetAspectRatio(sizePreset);
        EveBannerCropFragment cropper = new EveBannerCropFragment(uri, ratio, "Crop Video Poster Frame");
        cropper.setDelegate(croppedBitmap -> {
            byte[] jpeg = compressBitmapToJpegBytes(croppedBitmap);
            if (jpeg != null && jpeg.length > 0) {
                pendingPosterBytes = jpeg;
                pendingPosterMime = "image/jpeg";
                refreshForm();
            }
        });
        presentFragment(cropper);
    }

    private void launchCropperForImage(@Nullable Uri uri, @Nullable byte[] rawBytes) {
        ensureValidSizePresetForPlacement();
        float ratio = EveAdminModels.BannerItem.getPresetAspectRatio(sizePreset);
        EveBannerCropFragment cropper = new EveBannerCropFragment(uri, ratio, "Crop Banner Image");
        cropper.setDelegate(croppedBitmap -> {
            byte[] jpeg = compressBitmapToJpegBytes(croppedBitmap);
            if (jpeg != null && jpeg.length > 0) {
                mediaType = "image";
                pendingMediaBytes = jpeg;
                pendingMediaMime = "image/jpeg";
                pendingMediaFileName = "banner.jpg";
                pendingPosterBytes = null;
                pendingPosterMime = null;
                refreshForm();
            }
        });
        presentFragment(cropper);
    }

    @Nullable
    private static byte[] compressBitmapToJpegBytes(@Nullable Bitmap bitmap) {
        if (bitmap == null) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
            return out.toByteArray();
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    private void extractVideoPosterFrameAsync(Context appContext, Uri videoUri) {
        Context app = appContext.getApplicationContext();
        Utilities.globalQueue.postRunnable(() -> {
            byte[] extracted = null;
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(app, videoUri);
                Bitmap frame = retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (frame == null) {
                    frame = retriever.getFrameAtTime(0L);
                }
                if (frame != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    frame.compress(Bitmap.CompressFormat.JPEG, 88, out);
                    extracted = out.toByteArray();
                    frame.recycle();
                }
            } catch (Throwable t) {
                FileLog.e(t);
            } finally {
                try {
                    retriever.release();
                } catch (Throwable ignore) {}
            }
            final byte[] result = extracted;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                if (result != null && result.length > 0) {
                    pendingPosterBytes = result;
                    pendingPosterMime = "image/jpeg";
                    refreshForm();
                } else {
                    BulletinFactory.of(EveAdminBannerEditorFragment.this)
                            .createSimpleBulletin(R.raw.info, "Could not auto-extract video frame. Please pick a Video Poster Frame manually.")
                            .show();
                }
            });
        });
    }

    private void submitBanner(String targetStatus) {
        if (saving || destroyed) return;
        boolean isNewRecord = editingBanner == null || duplicateMode;
        boolean isPopup = EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement);

        if (EveAdminModels.BannerItem.KIND_MEDIA.equals(contentKind)) {
            if (isNewRecord && (pendingMediaBytes == null || pendingMediaBytes.length == 0)
                    && (editingBanner == null || TextUtils.isEmpty(editingBanner.imageUrl))) {
                BulletinFactory.of(this).createErrorBulletin("Select a Photo, GIF, or Video first").show();
                return;
            }
            if ("video".equalsIgnoreCase(mediaType) && (pendingPosterBytes == null || pendingPosterBytes.length == 0)
                    && (editingBanner == null || TextUtils.isEmpty(editingBanner.posterUrl))) {
                BulletinFactory.of(this).createErrorBulletin("Videos require a static poster frame").show();
                return;
            }
        } else if (EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind)) {
            if (TextUtils.isEmpty(stickerDescriptor)) {
                BulletinFactory.of(this).createErrorBulletin("Pick a Telegram sticker or animated emoji for the wish").show();
                return;
            }
        } else if (EveAdminModels.BannerItem.KIND_COUNTDOWN.equals(contentKind)) {
            if (TextUtils.isEmpty(wishTitle)) {
                BulletinFactory.of(this).createErrorBulletin("Enter a Countdown headline title").show();
                return;
            }
            if (targetAt <= 0L) {
                BulletinFactory.of(this).createErrorBulletin("Select a Countdown target date & time").show();
                return;
            }
        }

        if (EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME.equals(linkDisplayMode) && TextUtils.isEmpty(linkLabel)) {
            BulletinFactory.of(this).createErrorBulletin("Enter a CTA button label or switch Link Mode to Hidden").show();
            return;
        }
        if (!EveBannerActionRouter.isValidAction(actionType, actionTarget)) {
            BulletinFactory.of(this).createErrorBulletin("Please enter a valid target for the selected Tap Action").show();
            return;
        }
        if (startsAt > 0L && endsAt > 0L && endsAt <= startsAt) {
            BulletinFactory.of(this).createErrorBulletin("Ends At must be after Starts At").show();
            return;
        }

        JSONObject meta = new JSONObject();
        try {
            meta.put("placement", placement);
            meta.put("targetExamId", EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(placement) ? targetExamId : "");
            meta.put("contentKind", contentKind);
            boolean useCustomSize = EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind)
                    || ("gif".equalsIgnoreCase(mediaType) && EveAdminModels.BannerItem.KIND_MEDIA.equals(contentKind))
                    || EveAdminModels.BannerItem.PRESET_CUSTOM.equals(sizePreset);
            meta.put("sizePreset", useCustomSize ? EveAdminModels.BannerItem.PRESET_CUSTOM : sizePreset);
            meta.put("customHeightDp", useCustomSize ? customHeightDp : 0);
            meta.put("linkDisplayMode", linkDisplayMode);
            meta.put("linkLabel", EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME.equals(linkDisplayMode) ? linkLabel : "");
            meta.put("actionType", actionType);
            meta.put("actionTarget", actionTarget != null ? actionTarget : "");
            meta.put("linkUrl", EveAdminModels.BannerItem.ACTION_URL.equals(actionType) ? (actionTarget != null ? actionTarget : "") : "");
            meta.put("stickerDescriptor", EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind) ? stickerDescriptor : "");
            meta.put("wishTitle", wishTitle != null ? wishTitle : "");
            meta.put("wishSubtitle", wishSubtitle != null ? wishSubtitle : "");
            meta.put("wishBgColors", wishBgColors != null ? wishBgColors : "");
            boolean finalHideClose = isPopup && EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind) && hideCloseButton;
            meta.put("hideCloseButton", finalHideClose);
            meta.put("autoDismissSeconds", finalHideClose ? Math.min(10, Math.max(2, autoDismissSeconds)) : 0);
            meta.put("targetAt", EveAdminModels.BannerItem.KIND_COUNTDOWN.equals(contentKind) ? targetAt : 0L);
            meta.put("timezone", timezone);
            meta.put("countdownExpiredMode", countdownExpiredMode);
            meta.put("countdownExpiredText", countdownExpiredText != null ? countdownExpiredText : "");
            meta.put("maxImpressionsPerDevice", maxImpressionsPerDevice);
            meta.put("frequencyWindow", frequencyWindow);
            meta.put("startsAt", startsAt);
            meta.put("endsAt", endsAt);
            meta.put("status", targetStatus);
            meta.put("active", EveAdminModels.BannerItem.STATUS_ACTIVE.equals(targetStatus));
            meta.put("contentDescription", contentDescription != null ? contentDescription : "");
            if (isNewRecord && editingBanner != null && duplicateMode && EveAdminModels.BannerItem.KIND_MEDIA.equals(contentKind) && pendingMediaBytes == null) {
                meta.put("sourceBannerId", editingBanner.id);
            }
        } catch (Throwable e) {
            BulletinFactory.of(this).createErrorBulletin("Failed to prepare banner payload").show();
            return;
        }

        saving = true;
        refreshForm();

        EveAdminRepository repo = EveAdminRepository.getInstance();
        EveAdminRepository.ResultCallback<EveAdminModels.BannerItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.BannerItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.BannerItem data) {
                        saving = false;
                        if (destroyed) return;
                        if (onSaved != null) {
                            onSaved.run();
                        }
                        finishFragment();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        saving = false;
                        if (destroyed) return;
                        refreshForm();
                        BulletinFactory.of(EveAdminBannerEditorFragment.this)
                                .createErrorBulletin(message != null ? message : "Save failed")
                                .show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            EveAdminModels.BannerItem saved;
            if (isNewRecord) {
                saved = repo.createBanner(token, meta, pendingMediaBytes, pendingMediaFileName, pendingMediaMime, pendingPosterBytes, pendingPosterMime);
            } else {
                saved = repo.updateBanner(token, editingBanner.id, meta, pendingMediaBytes, pendingMediaFileName, pendingMediaMime, pendingPosterBytes, pendingPosterMime);
            }
            repo.postSuccess(cb, saved);
        });
    }

    private void showSizePresetPicker() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        String[] presets = EveAdminModels.BannerItem.getPresetsForPlacement(placement);
        String[] labels = new String[presets.length];
        for (int i = 0; i < presets.length; i++) {
            labels[i] = EveAdminModels.BannerItem.getPresetLabel(presets[i]);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Select Aspect Ratio Preset");
        b.setItems(labels, (d, which) -> {
            if (which >= 0 && which < presets.length) {
                String nextPreset = presets[which];
                boolean changed = !nextPreset.equals(sizePreset);
                sizePreset = nextPreset;
                refreshForm();
                if (changed && sourceMediaUri != null && "image".equalsIgnoreCase(mediaType)) {
                    launchCropperForImage(sourceMediaUri, null);
                }
            }
        });
        showDialog(b.create());
    }

    private void showGradientPicker() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Select Card Gradient");
        b.setItems(GRADIENT_NAMES, (d, which) -> {
            if (which >= 0 && which < GRADIENT_HEX.length) {
                wishBgColors = GRADIENT_HEX[which];
                refreshForm();
            }
        });
        showDialog(b.create());
    }

    private void showTimezonePicker() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        String deviceTz = TimeZone.getDefault().getID();
        List<String> zones = new ArrayList<>(Arrays.asList("Asia/Kolkata", "UTC"));
        if (!zones.contains(deviceTz)) {
            zones.add(deviceTz);
        }
        String[] arr = zones.toArray(new String[0]);
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Select Countdown Timezone");
        b.setItems(arr, (d, which) -> {
            if (which >= 0 && which < arr.length) {
                timezone = arr[which];
                refreshForm();
            }
        });
        showDialog(b.create());
    }

    private void showExpiredModePicker() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("When Countdown Ends");
        b.setItems(new String[] { "Auto-Hide Banner", "Show Ended Message" }, (d, which) -> {
            countdownExpiredMode = which == 1 ? "show_expired" : "hide";
            refreshForm();
        });
        showDialog(b.create());
    }

    private void showActionTypePicker() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        String[] labels = new String[] {
                "None (Not Clickable)",
                "Open External HTTPS URL",
                "Open Exam",
                "Open Premium Plans",
                "Open Announcements"
        };
        String[] types = new String[] {
                EveAdminModels.BannerItem.ACTION_NONE,
                EveAdminModels.BannerItem.ACTION_URL,
                EveAdminModels.BannerItem.ACTION_EXAM,
                EveAdminModels.BannerItem.ACTION_PREMIUM,
                EveAdminModels.BannerItem.ACTION_ANNOUNCEMENTS
        };
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Tap Action");
        b.setItems(labels, (d, which) -> {
            if (which >= 0 && which < types.length) {
                actionType = types[which];
                if (!EveAdminModels.BannerItem.ACTION_URL.equals(actionType)
                        && !EveAdminModels.BannerItem.ACTION_EXAM.equals(actionType)) {
                    actionTarget = "";
                }
                refreshForm();
            }
        });
        showDialog(b.create());
    }

    private void showFrequencyCapPicker() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Frequency Cap (Per Device)");
        b.setItems(CAP_LABELS, (d, which) -> {
            if (which >= 0 && which < CAP_MAX.length) {
                maxImpressionsPerDevice = CAP_MAX[which];
                frequencyWindow = CAP_WINDOW[which];
                refreshForm();
            }
        });
        showDialog(b.create());
    }

    private void showExamPickerDialog(Utilities.Callback<String> onSelected, boolean includeAllExams) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        org.telegram.ui.eve.exams.EveExamModels.ExamCatalogResult catalog =
                org.telegram.ui.eve.exams.EveExamRepository.getInstance().getCurrentResult();
        List<org.telegram.ui.eve.exams.EveExamModels.ExamSummary> exams =
                catalog != null && catalog.exams != null ? catalog.exams : new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        if (includeAllExams) {
            labels.add("All Exams");
            ids.add("");
        }
        for (org.telegram.ui.eve.exams.EveExamModels.ExamSummary ex : exams) {
            if (ex != null && !TextUtils.isEmpty(ex.id)) {
                String plain = EveAnimatedEmojiHelper.stripMarkupToPlainText(ex.examName);
                labels.add((!TextUtils.isEmpty(plain) ? plain : ex.id) + " (" + ex.id + ")");
                ids.add(ex.id);
            }
        }
        if (ids.isEmpty()) {
            promptText("Exam ID", actionTarget, false, onSelected);
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Choose Exam");
        b.setItems(labels.toArray(new String[0]), (d, which) -> {
            if (which >= 0 && which < ids.size()) {
                onSelected.run(ids.get(which));
            }
        });
        if (!includeAllExams) {
            b.setNeutralButton("Enter Exam ID", (d, w) -> promptText("Exam ID", actionTarget, false, onSelected));
        }
        showDialog(b.create());
    }

    private void promptText(String title, String initial, boolean multiline, Utilities.Callback<String> onDone) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        EditTextBoldCursor edit = new EditTextBoldCursor(ctx);
        edit.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, getResourceProvider()));
        edit.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, getResourceProvider()));
        edit.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField, getResourceProvider()),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, getResourceProvider()),
                Theme.getColor(Theme.key_text_RedRegular, getResourceProvider())
        );
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        edit.setText(initial != null ? initial : "");
        edit.setSelection(edit.length());
        edit.setSingleLine(!multiline);
        if (multiline) {
            edit.setMaxLines(4);
            edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        }

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        box.addView(edit, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle(title);
        b.setView(box);
        b.setPositiveButton("Apply", (d, w) -> onDone.run(edit.getText() != null ? edit.getText().toString().trim() : ""));
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }

    private void pickDateTime(long initialMs, Utilities.Callback<Long> onPicked, boolean allowClear) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        TimeZone tz = TimeZone.getTimeZone(!TextUtils.isEmpty(timezone) ? timezone : "Asia/Kolkata");
        Calendar cal = Calendar.getInstance(tz, Locale.US);
        cal.setTimeInMillis(initialMs > 0L ? initialMs : System.currentTimeMillis());

        DatePickerDialog dateDlg = new DatePickerDialog(ctx, (view, year, month, dayOfMonth) -> {
            Calendar chosen = Calendar.getInstance(tz, Locale.US);
            chosen.set(year, month, dayOfMonth, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), 0);
            chosen.set(Calendar.MILLISECOND, 0);
            TimePickerDialog timeDlg = new TimePickerDialog(ctx, (tView, hourOfDay, minute) -> {
                chosen.set(Calendar.HOUR_OF_DAY, hourOfDay);
                chosen.set(Calendar.MINUTE, minute);
                onPicked.run(chosen.getTimeInMillis());
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false);
            timeDlg.show();
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH));
        if (allowClear) {
            dateDlg.setButton(DatePickerDialog.BUTTON_NEUTRAL, "Clear", (d, w) -> onPicked.run(0L));
        }
        dateDlg.show();
    }

    private String describeActionType(String type) {
        if (EveAdminModels.BannerItem.ACTION_URL.equals(type)) return "External HTTPS URL";
        if (EveAdminModels.BannerItem.ACTION_EXAM.equals(type)) return "Open Exam";
        if (EveAdminModels.BannerItem.ACTION_PREMIUM.equals(type)) return "Open Premium";
        if (EveAdminModels.BannerItem.ACTION_ANNOUNCEMENTS.equals(type)) return "Open Announcements";
        return "None";
    }

    private String describeFrequencyCap() {
        if (maxImpressionsPerDevice <= 0) return "Unlimited";
        if ("daily".equals(frequencyWindow)) return maxImpressionsPerDevice + "x per day (Per Device)";
        return maxImpressionsPerDevice + "x per device (Lifetime)";
    }

    private static String findGradientName(@Nullable String raw) {
        if (!TextUtils.isEmpty(raw)) {
            for (int i = 0; i < GRADIENT_HEX.length; i++) {
                if (GRADIENT_HEX[i].equalsIgnoreCase(raw.trim())) {
                    return GRADIENT_NAMES[i];
                }
            }
        }
        return GRADIENT_NAMES[0];
    }

    private static String formatColorPair(int c1, int c2) {
        return String.format(Locale.US, "#%06X,#%06X", (0xFFFFFF & c1), (0xFFFFFF & c2));
    }

    private static String formatTimestamp(long ms, String tzId) {
        if (ms <= 0L) return "Not set";
        SimpleDateFormat fmt = new SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone(!TextUtils.isEmpty(tzId) ? tzId : "Asia/Kolkata"));
        return fmt.format(new Date(ms));
    }

    @Nullable
    private static byte[] readUriBytes(Context ctx, Uri uri, int maxCapBytes) {
        try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > maxCapBytes) {
                    return out.toByteArray();
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    @Nullable
    public static String detectMediaKindFromHeader(@Nullable byte[] b, @Nullable String mimeHint) {
        if (b == null || b.length < 4) return null;
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a') {
            return "gif";
        }
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) {
            return "image";
        }
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image";
        }
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            return "video";
        }
        if ((b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) {
            return "video";
        }
        if (mimeHint != null) {
            String low = mimeHint.toLowerCase(Locale.US);
            if ("image/gif".equals(low)) return "gif";
            if (low.startsWith("video/")) return "video";
            if (low.startsWith("image/")) return "image";
        }
        return null;
    }
}
