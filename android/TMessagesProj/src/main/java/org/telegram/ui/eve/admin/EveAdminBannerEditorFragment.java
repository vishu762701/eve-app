package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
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
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Clean Telegram 13.x editor for Promotion Banners (Media) and transparent floating Celebration Wishes.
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
    private static final int ID_LINK_LABEL = 214;
    private static final int ID_ACTION_TYPE = 215;
    private static final int ID_ACTION_TARGET = 216;
    private static final int ID_AUTO_DISMISS = 217;
    private static final int ID_FREQ_CAP = 218;
    private static final int ID_STARTS_AT = 219;
    private static final int ID_ENDS_AT = 220;
    private static final int ID_SAVE_ACTIVE = 222;
    private static final int ID_SAVE_DRAFT = 223;
    private static final int ID_SAVE_PAUSED = 224;

    private static final String[] CAP_LABELS = new String[] {
            "1x per device",
            "1x per day",
            "Always"
    };
    private static final int[] CAP_MAX = new int[] { 1, 1, 0 };
    private static final String[] CAP_WINDOW = new String[] { "lifetime", "daily", "lifetime" };

    @Nullable private final EveAdminModels.BannerItem editingBanner;
    private final boolean duplicateMode;
    @Nullable private final Runnable onSaved;

    private UniversalRecyclerView listView;
    private FrameLayout previewHost;
    private EveBannerCardRenderer.CardHandle previewCard;
    private EveTelegramAvatarPicker avatarPicker;

    private String placement;
    private String targetExamId;
    private final String contentKind;
    private String mediaType;
    private String linkLabel;
    private String actionType;
    private String actionTarget;
    private String stickerDescriptor;
    private String wishTitle;
    private String wishSubtitle;
    private String wishTrigger;
    private String wishEffect;
    private boolean autoDismissEnabled;
    private int autoDismissSeconds;
    private int maxImpressionsPerDevice;
    private String frequencyWindow;
    private long startsAt;
    private long endsAt;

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

        boolean wishMode = existing != null
                ? existing.isStickerWish()
                : EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(defaultKind);
        this.contentKind = wishMode
                ? EveAdminModels.BannerItem.KIND_STICKER_WISH
                : EveAdminModels.BannerItem.KIND_MEDIA;

        if (existing != null) {
            this.placement = wishMode ? EveAdminModels.BannerItem.PLACEMENT_POPUP : existing.placement;
            this.targetExamId = existing.targetExamId;
            this.mediaType = wishMode ? "" : (TextUtils.isEmpty(existing.mediaType) ? "image" : existing.mediaType);
            this.linkLabel = existing.linkLabel;
            this.actionType = existing.actionType;
            this.actionTarget = existing.actionTarget;
            this.stickerDescriptor = existing.stickerDescriptor;
            this.wishTitle = existing.wishTitle;
            this.wishSubtitle = existing.wishSubtitle;
            this.wishTrigger = existing.getWishTrigger();
            this.wishEffect = existing.getWishEffect();
            this.autoDismissEnabled = wishMode && existing.autoDismissSeconds > 0;
            this.autoDismissSeconds = clampAutoDismiss(existing.autoDismissSeconds > 0 ? existing.autoDismissSeconds : 5);
            this.maxImpressionsPerDevice = existing.maxImpressionsPerDevice;
            this.frequencyWindow = existing.frequencyWindow;
            this.startsAt = existing.startsAt;
            this.endsAt = existing.endsAt;
        } else {
            this.placement = wishMode
                    ? EveAdminModels.BannerItem.PLACEMENT_POPUP
                    : (!TextUtils.isEmpty(defaultPlacement) ? defaultPlacement : EveAdminModels.BannerItem.PLACEMENT_HOME);
            this.targetExamId = "";
            this.mediaType = wishMode ? "" : "image";
            this.linkLabel = "";
            this.actionType = EveAdminModels.BannerItem.ACTION_NONE;
            this.actionTarget = "";
            this.stickerDescriptor = "";
            this.wishTitle = "";
            this.wishSubtitle = "";
            this.wishTrigger = EveAdminModels.BannerItem.WISH_TRIGGER_FESTIVAL;
            this.wishEffect = EveAdminModels.BannerItem.WISH_EFFECT_NONE;
            this.autoDismissEnabled = false;
            this.autoDismissSeconds = 5;
            // Default wishes to 1x per device to prevent spam
            this.maxImpressionsPerDevice = wishMode ? 1 : 0;
            this.frequencyWindow = "lifetime";
            this.startsAt = 0L;
            this.endsAt = 0L;
        }
    }

    public static boolean isValidHttpsOrEmpty(@Nullable String raw) {
        return EveBannerActionRouter.isValidHttpsOrEmpty(raw);
    }

    private boolean isWishMode() {
        return EveAdminModels.BannerItem.KIND_STICKER_WISH.equals(contentKind);
    }

    private boolean isBirthdayTrigger() {
        return isWishMode() && EveAdminModels.BannerItem.WISH_TRIGGER_BIRTHDAY.equals(wishTrigger);
    }

    private String resolveAutoSizePreset() {
        if (isWishMode()) {
            return EveAdminModels.BannerItem.PRESET_POPUP_PORTRAIT_4_5;
        }
        if ("gif".equalsIgnoreCase(mediaType)) {
            return EveAdminModels.BannerItem.PRESET_CUSTOM;
        }
        return EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement)
                ? EveAdminModels.BannerItem.PRESET_POPUP_PORTRAIT_4_5
                : EveAdminModels.BannerItem.PRESET_STANDARD_28_1;
    }

    private int resolveAutoCustomHeightDp() {
        if (isWishMode()) {
            return 220;
        }
        if ("gif".equalsIgnoreCase(mediaType)) {
            return 136;
        }
        return 0;
    }

    private static int clampAutoDismiss(int seconds) {
        return Math.min(8, Math.max(4, seconds));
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
                            .createSimpleBulletin(R.raw.info, "Select a Telegram sticker or animated emoji for Wishes")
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
                refreshForm();
            }

            @Override
            public void onAvatarRemoved() {
                stickerDescriptor = "";
                refreshForm();
            }
        });

        String title;
        if (isWishMode()) {
            title = editingBanner == null
                    ? "New Celebration Wish"
                    : (duplicateMode ? "Duplicate Wish" : "Edit Wish");
        } else {
            title = editingBanner == null
                    ? "New Promotion Banner"
                    : (duplicateMode ? "Duplicate Banner" : "Edit Banner");
        }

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
        if (isWishMode()) {
            return isBirthdayTrigger() ? "Auto Birthday Wish" : "Floating Sticker Wish";
        }
        return "Promotion Banner";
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
        String resolvedUrl = pendingMediaBytes == null && editingBanner != null ? editingBanner.imageUrl : "";
        String resolvedPosterUrl = pendingPosterBytes == null && editingBanner != null ? editingBanner.posterUrl : "";
        String resolvedStorage = editingBanner != null ? editingBanner.storagePath : "";
        boolean hasCta = !EveAdminModels.BannerItem.ACTION_NONE.equals(actionType) && !TextUtils.isEmpty(linkLabel);
        String resolvedLinkMode = hasCta
                ? EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME
                : EveAdminModels.BannerItem.LINK_MODE_HIDDEN;
        String resolvedWishMeta = isWishMode()
                ? EveAdminModels.BannerItem.encodeWishMeta(wishTrigger, wishEffect)
                : "";
        return new EveAdminModels.BannerItem(
                editingBanner != null ? editingBanner.id : "preview",
                resolvedUrl,
                EveAdminModels.BannerItem.ACTION_URL.equals(actionType) ? actionTarget : "",
                hasCta ? linkLabel : "",
                editingBanner != null ? editingBanner.sortOrder : 0,
                isWishMode() ? "" : mediaType,
                true,
                resolvedStorage,
                placement,
                targetExamId,
                contentKind,
                resolveAutoSizePreset(),
                resolveAutoCustomHeightDp(),
                resolvedLinkMode,
                actionType,
                actionTarget,
                stickerDescriptor,
                wishTitle,
                wishSubtitle,
                resolvedWishMeta,
                false,
                autoDismissEnabled ? clampAutoDismiss(autoDismissSeconds) : 0,
                0L,
                "Asia/Kolkata",
                "hide",
                "",
                isBirthdayTrigger() ? 0 : maxImpressionsPerDevice,
                isBirthdayTrigger() ? "lifetime" : frequencyWindow,
                editingBanner != null ? editingBanner.capVersion : 1,
                isBirthdayTrigger() ? 0L : startsAt,
                isBirthdayTrigger() ? 0L : endsAt,
                EveAdminModels.BannerItem.STATUS_ACTIVE,
                resolvedPosterUrl,
                "",
                "",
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
        int cardWidth;
        int cardHeight;

        if (isWishMode()) {
            // Transparent floating preview over refined dim backdrop (zero colored card box)
            previewHost.setPadding(dp(16), dp(12), dp(16), dp(12));
            previewHost.setBackground(Theme.createRoundRectDrawable(dp(16), Color.argb(165, 0, 0, 0)));
            cardWidth = Math.min(screenWidth, dp(320));
            cardHeight = dp(232);
        } else {
            previewHost.setPadding(dp(16), dp(8), dp(16), dp(8));
            previewHost.setBackground(null);
            cardWidth = EveAdminModels.BannerItem.PLACEMENT_POPUP.equals(placement)
                    ? Math.min(screenWidth, dp(320))
                    : screenWidth;
            cardHeight = preview.computeHeightPx(cardWidth, AndroidUtilities.density);
        }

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

        if (isWishMode()) {
            fillWishItems(items);
        } else {
            fillPromotionItems(items);
        }
    }

    private void fillPromotionItems(ArrayList<UItem> items) {
        boolean isGif = "gif".equalsIgnoreCase(mediaType);
        boolean isVideo = "video".equalsIgnoreCase(mediaType);

        // Section 1: Live Preview
        items.add(UItem.asHeader("Live Preview"));
        items.add(UItem.asCustom(ID_PREVIEW, previewHost));

        // Section 2: Media
        items.add(UItem.asHeader("Media"));
        String pickVal = pendingMediaBytes != null
                ? (isGif ? "Animated GIF (" + (pendingMediaBytes.length / 1024) + " KB)"
                : (isVideo ? "Video (" + (pendingMediaBytes.length / 1024) + " KB)"
                : "Image (" + (pendingMediaBytes.length / 1024) + " KB)"))
                : (editingBanner != null && !TextUtils.isEmpty(editingBanner.imageUrl) ? "Existing Media Kept" : "Choose Photo, GIF or Video");
        items.add(UItem.asButton(ID_PICK_MEDIA, R.drawable.msg_photos, "Photo / GIF / Video", pickVal));
        if (sourceMediaUri != null && !isGif && !isVideo) {
            items.add(UItem.asButton(ID_RECROP_MEDIA, R.drawable.media_crop, "Re-crop Image"));
        }
        if (isVideo) {
            String posterStatus = pendingPosterBytes != null
                    ? "Ready (" + (pendingPosterBytes.length / 1024) + " KB)"
                    : (editingBanner != null && !TextUtils.isEmpty(editingBanner.posterUrl) ? "Existing Poster" : "Auto or Pick");
            items.add(UItem.asButton(ID_PICK_POSTER, R.drawable.msg_gallery, "Video Poster", posterStatus));
        }

        // Section 3: Placement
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
                refreshForm();
            }
        }));
        if (EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(placement)) {
            items.add(UItem.asButton(
                    ID_TARGET_EXAM,
                    R.drawable.msg_list,
                    "Target Exam",
                    TextUtils.isEmpty(targetExamId) ? "All Exams" : targetExamId));
        }

        // Section 4: Tap Action, Schedule & Publish
        items.add(UItem.asHeader("Tap Action & Schedule"));
        items.add(UItem.asButton(ID_ACTION_TYPE, R.drawable.msg_link, "Tap Action", describeActionType(actionType)));
        if (EveAdminModels.BannerItem.ACTION_URL.equals(actionType)) {
            items.add(UItem.asButton(ID_ACTION_TARGET, "Destination URL", TextUtils.isEmpty(actionTarget) ? "https://..." : actionTarget));
        } else if (EveAdminModels.BannerItem.ACTION_EXAM.equals(actionType)) {
            items.add(UItem.asButton(ID_ACTION_TARGET, "Destination Exam", TextUtils.isEmpty(actionTarget) ? "Select Exam" : actionTarget));
        }
        if (!EveAdminModels.BannerItem.ACTION_NONE.equals(actionType)) {
            items.add(UItem.asButton(ID_LINK_LABEL, "Button Label", TextUtils.isEmpty(linkLabel) ? "Optional" : linkLabel));
        }
        items.add(UItem.asButton(ID_STARTS_AT, "Starts At", startsAt > 0L ? formatTimestamp(startsAt) : "Immediately"));
        items.add(UItem.asButton(ID_ENDS_AT, "Ends At", endsAt > 0L ? formatTimestamp(endsAt) : "No Expiry"));
        items.add(UItem.asButton(ID_FREQ_CAP, "Show Limit", describeShowLimit()));
        items.add(UItem.asButton(ID_SAVE_ACTIVE, R.drawable.msg_text_check,
                saving ? "Saving..." : (editingBanner != null && !duplicateMode ? "Save & Keep Active" : "Publish Active")));
        items.add(UItem.asButton(ID_SAVE_DRAFT, R.drawable.msg_archive, "Save as Draft"));
        if (editingBanner != null && !duplicateMode) {
            items.add(UItem.asButton(ID_SAVE_PAUSED, R.drawable.msg_block, "Save as Paused"));
        }
    }

    private void fillWishItems(ArrayList<UItem> items) {
        // Section 1: Live Floating Preview
        items.add(UItem.asHeader("Live Floating Preview"));
        items.add(UItem.asCustom(ID_PREVIEW, previewHost));

        // Section 2: Sticker & Message
        items.add(UItem.asHeader("Sticker & Message"));
        boolean hasSticker = !TextUtils.isEmpty(stickerDescriptor);
        items.add(UItem.asButton(
                ID_PICK_STICKER,
                R.drawable.msg_sticker,
                "Telegram Sticker / Animated Emoji",
                hasSticker ? "Selected" : "Tap to Pick"));
        items.add(UItem.asButton(
                ID_WISH_TITLE,
                "Wish Title",
                TextUtils.isEmpty(wishTitle) ? "e.g. Happy Birthday, {name}!" : wishTitle));
        items.add(UItem.asButton(
                ID_WISH_SUBTITLE,
                "Wish Subtitle",
                TextUtils.isEmpty(wishSubtitle) ? "Optional" : wishSubtitle));

        // Section 3: Celebration Style
        items.add(UItem.asHeader("Celebration Style"));
        int effectIdx = EveAdminModels.BannerItem.WISH_EFFECT_FIREWORKS.equals(wishEffect) ? 1
                : (EveAdminModels.BannerItem.WISH_EFFECT_SNOW.equals(wishEffect) ? 2 : 0);
        items.add(UItem.asSlideView(new String[] { "None", "Fireworks", "Snowfall" }, effectIdx, idx -> {
            if (idx == null) return;
            String nextEffect = idx == 1
                    ? EveAdminModels.BannerItem.WISH_EFFECT_FIREWORKS
                    : (idx == 2 ? EveAdminModels.BannerItem.WISH_EFFECT_SNOW : EveAdminModels.BannerItem.WISH_EFFECT_NONE);
            if (!nextEffect.equals(wishEffect)) {
                wishEffect = nextEffect;
                refreshForm();
            }
        }));

        // Section 4: Delivery Trigger
        items.add(UItem.asHeader("Delivery Trigger"));
        int triggerIdx = isBirthdayTrigger() ? 1 : 0;
        items.add(UItem.asSlideView(new String[] { "Festival / Event", "User Birthday" }, triggerIdx, idx -> {
            if (idx == null) return;
            String nextTrigger = idx == 1
                    ? EveAdminModels.BannerItem.WISH_TRIGGER_BIRTHDAY
                    : EveAdminModels.BannerItem.WISH_TRIGGER_FESTIVAL;
            if (!nextTrigger.equals(wishTrigger)) {
                wishTrigger = nextTrigger;
                if (EveAdminModels.BannerItem.WISH_TRIGGER_FESTIVAL.equals(wishTrigger) && maxImpressionsPerDevice <= 0) {
                    maxImpressionsPerDevice = 1;
                    frequencyWindow = "lifetime";
                }
                refreshForm();
            }
        }));
        if (isBirthdayTrigger()) {
            items.add(UItem.asShadow("Automatically shown once per calendar year on each student's saved Date of Birth (day & month)."));
        } else {
            items.add(UItem.asButton(ID_STARTS_AT, "Starts At", startsAt > 0L ? formatTimestamp(startsAt) : "Immediately"));
            items.add(UItem.asButton(ID_ENDS_AT, "Ends At", endsAt > 0L ? formatTimestamp(endsAt) : "No Expiry"));
            items.add(UItem.asButton(ID_FREQ_CAP, "Show Limit", describeShowLimit()));
        }

        items.add(UItem.asCheck(ID_AUTO_DISMISS, "Auto-Dismiss")
                .setChecked(autoDismissEnabled));
        if (autoDismissEnabled) {
            int clampedSec = clampAutoDismiss(autoDismissSeconds);
            items.add(UItem.asIntSlideView(0, 4, clampedSec, 8, s -> s + "s", sec -> {
                if (sec != null) {
                    autoDismissSeconds = clampAutoDismiss(sec);
                }
            }));
        }
        items.add(UItem.asShadow("Tapping outside or pressing Back always dismisses the wish. Auto-dismiss pauses under TalkBack."));

        // Section 5: Publish
        items.add(UItem.asHeader("Publish"));
        items.add(UItem.asButton(ID_SAVE_ACTIVE, R.drawable.msg_text_check,
                saving ? "Saving..." : (editingBanner != null && !duplicateMode ? "Save & Keep Active" : "Publish Active")));
        items.add(UItem.asButton(ID_SAVE_DRAFT, R.drawable.msg_archive, "Save as Draft"));
        if (editingBanner != null && !duplicateMode) {
            items.add(UItem.asButton(ID_SAVE_PAUSED, R.drawable.msg_block, "Save as Paused"));
        }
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
                launchMediaPicker(REQ_PICK_BANNER_MEDIA, new String[] { "image/*", "video/*" }, "Select Photo, GIF or Video");
                break;
            case ID_RECROP_MEDIA:
                if (sourceMediaUri != null) {
                    launchCropperForImage(sourceMediaUri);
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
                promptText("Wish Title", wishTitle, "e.g. Happy Birthday, {name}! or Happy Diwali!", false, val -> {
                    wishTitle = val;
                    refreshForm();
                });
                break;
            case ID_WISH_SUBTITLE:
                promptText("Wish Subtitle", wishSubtitle, "Optional message (supports {name})", true, val -> {
                    wishSubtitle = val;
                    refreshForm();
                });
                break;
            case ID_AUTO_DISMISS:
                autoDismissEnabled = !autoDismissEnabled;
                if (autoDismissEnabled) {
                    autoDismissSeconds = clampAutoDismiss(autoDismissSeconds);
                }
                refreshForm();
                break;
            case ID_LINK_LABEL:
                promptText("Button Label", linkLabel, "Optional (e.g. Explore Now)", false, val -> {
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
                    promptText("HTTPS Destination URL", actionTarget, "https://...", false, val -> {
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
                });
                break;
            case ID_ENDS_AT:
                pickDateTime(endsAt > 0L ? endsAt : System.currentTimeMillis() + 86400_000L, ts -> {
                    endsAt = ts;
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
            // Animated GIF bypasses cropper automatically to preserve motion and original aspect ratio
            sourceMediaUri = uri;
            mediaType = "gif";
            pendingMediaBytes = rawBytes;
            pendingMediaMime = "image/gif";
            pendingMediaFileName = "banner.gif";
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
            extractVideoPosterFrameAsync(ctx, uri);
            refreshForm();
        } else if ("image".equals(detectedKind)) {
            if (rawBytes.length > MAX_IMAGE_BYTES) {
                BulletinFactory.of(this).createErrorBulletin("Image exceeds 5 MB limit").show();
                return;
            }
            sourceMediaUri = uri;
            mediaType = "image";
            launchCropperForImage(uri);
        } else {
            BulletinFactory.of(this).createErrorBulletin("Unsupported file. Choose JPEG, PNG, WebP, GIF, MP4, or WebM.").show();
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
        float ratio = EveAdminModels.BannerItem.getPresetAspectRatio(resolveAutoSizePreset());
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

    private void launchCropperForImage(@Nullable Uri uri) {
        float ratio = EveAdminModels.BannerItem.getPresetAspectRatio(resolveAutoSizePreset());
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
        // R9/R10: Keep MediaMetadataRetriever codec decode off Telegram's shared Utilities.globalQueue.
        EveAdminRepository.getInstance().runDownloadTask(() -> {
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
                            .createSimpleBulletin(R.raw.info, "Could not auto-extract video frame. Pick a Video Poster manually.")
                            .show();
                }
            });
        });
    }

    private void submitBanner(String targetStatus) {
        if (saving || destroyed) return;
        boolean isNewRecord = editingBanner == null || duplicateMode;
        boolean wishMode = isWishMode();
        boolean isBirthday = isBirthdayTrigger();

        if (!wishMode) {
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
            if (!EveBannerActionRouter.isValidAction(actionType, actionTarget)) {
                BulletinFactory.of(this).createErrorBulletin("Enter a valid target for the selected Tap Action").show();
                return;
            }
        } else {
            if (TextUtils.isEmpty(stickerDescriptor)) {
                BulletinFactory.of(this).createErrorBulletin("Pick a Telegram sticker or animated emoji").show();
                return;
            }
        }

        if (!isBirthday && startsAt > 0L && endsAt > 0L && endsAt <= startsAt) {
            BulletinFactory.of(this).createErrorBulletin("Ends At must be after Starts At").show();
            return;
        }

        String finalPlacement = wishMode ? EveAdminModels.BannerItem.PLACEMENT_POPUP : placement;
        String finalPreset = resolveAutoSizePreset();
        int finalCustomHeightDp = resolveAutoCustomHeightDp();
        boolean hasCta = !wishMode && !EveAdminModels.BannerItem.ACTION_NONE.equals(actionType) && !TextUtils.isEmpty(linkLabel);
        String finalLinkMode = hasCta
                ? EveAdminModels.BannerItem.LINK_MODE_CUSTOM_NAME
                : EveAdminModels.BannerItem.LINK_MODE_HIDDEN;

        JSONObject meta = new JSONObject();
        try {
            meta.put("placement", finalPlacement);
            meta.put("targetExamId", EveAdminModels.BannerItem.PLACEMENT_EXAM.equals(finalPlacement) ? targetExamId : "");
            meta.put("contentKind", contentKind);
            meta.put("sizePreset", finalPreset);
            meta.put("customHeightDp", finalCustomHeightDp);
            meta.put("linkDisplayMode", finalLinkMode);
            meta.put("linkLabel", hasCta ? linkLabel : "");
            meta.put("actionType", wishMode ? EveAdminModels.BannerItem.ACTION_NONE : actionType);
            meta.put("actionTarget", wishMode ? "" : (actionTarget != null ? actionTarget : ""));
            meta.put("linkUrl", !wishMode && EveAdminModels.BannerItem.ACTION_URL.equals(actionType)
                    ? (actionTarget != null ? actionTarget : "") : "");
            meta.put("stickerDescriptor", wishMode ? stickerDescriptor : "");
            meta.put("wishTitle", wishMode && wishTitle != null ? wishTitle : "");
            meta.put("wishSubtitle", wishMode && wishSubtitle != null ? wishSubtitle : "");
            meta.put("wishBgColors", wishMode ? EveAdminModels.BannerItem.encodeWishMeta(wishTrigger, wishEffect) : "");
            meta.put("hideCloseButton", false);
            meta.put("autoDismissSeconds", wishMode && autoDismissEnabled ? clampAutoDismiss(autoDismissSeconds) : 0);
            meta.put("targetAt", 0L);
            meta.put("timezone", "Asia/Kolkata");
            meta.put("countdownExpiredMode", "hide");
            meta.put("countdownExpiredText", "");
            meta.put("maxImpressionsPerDevice", isBirthday ? 0 : maxImpressionsPerDevice);
            meta.put("frequencyWindow", isBirthday ? "lifetime" : frequencyWindow);
            meta.put("startsAt", isBirthday ? 0L : startsAt);
            meta.put("endsAt", isBirthday ? 0L : endsAt);
            meta.put("status", targetStatus);
            meta.put("active", EveAdminModels.BannerItem.STATUS_ACTIVE.equals(targetStatus));
            meta.put("contentDescription", "");
            if (isNewRecord && editingBanner != null && duplicateMode && !wishMode && pendingMediaBytes == null) {
                meta.put("sourceBannerId", editingBanner.id);
            }
        } catch (Throwable e) {
            BulletinFactory.of(this).createErrorBulletin("Failed to prepare payload").show();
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

    private void showActionTypePicker() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        String[] labels = new String[] { "None", "Open Exam", "Open Link" };
        String[] types = new String[] {
                EveAdminModels.BannerItem.ACTION_NONE,
                EveAdminModels.BannerItem.ACTION_EXAM,
                EveAdminModels.BannerItem.ACTION_URL
        };
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, getResourceProvider());
        b.setTitle("Tap Action");
        b.setItems(labels, (d, which) -> {
            if (which >= 0 && which < types.length) {
                actionType = types[which];
                if (EveAdminModels.BannerItem.ACTION_NONE.equals(actionType)) {
                    actionTarget = "";
                    linkLabel = "";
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
        b.setTitle("Show Limit");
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
            promptText("Exam ID", actionTarget, "e.g. ssc-cgl", false, onSelected);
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
            b.setNeutralButton("Enter Exam ID", (d, w) -> promptText("Exam ID", actionTarget, "e.g. ssc-cgl", false, onSelected));
        }
        showDialog(b.create());
    }

    private void promptText(String title, String initial, @Nullable String hint, boolean multiline, Utilities.Callback<String> onDone) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        EditTextBoldCursor edit = new EditTextBoldCursor(ctx);
        edit.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, getResourceProvider()));
        edit.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, getResourceProvider()));
        edit.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField, getResourceProvider()),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, getResourceProvider()),
                Theme.getColor(Theme.key_text_RedRegular, getResourceProvider()));
        edit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        if (!TextUtils.isEmpty(hint)) {
            edit.setHint(hint);
        }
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

    private void pickDateTime(long initialMs, Utilities.Callback<Long> onPicked) {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        TimeZone tz = TimeZone.getTimeZone("Asia/Kolkata");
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
        dateDlg.setButton(DatePickerDialog.BUTTON_NEUTRAL, "Clear", (d, w) -> onPicked.run(0L));
        dateDlg.show();
    }

    private String describeActionType(String type) {
        if (EveAdminModels.BannerItem.ACTION_URL.equals(type)) return "Open Link";
        if (EveAdminModels.BannerItem.ACTION_EXAM.equals(type)) return "Open Exam";
        if (EveAdminModels.BannerItem.ACTION_PREMIUM.equals(type)) return "Open Premium";
        if (EveAdminModels.BannerItem.ACTION_ANNOUNCEMENTS.equals(type)) return "Open Announcements";
        return "None";
    }

    private String describeShowLimit() {
        if (maxImpressionsPerDevice <= 0) return "Always";
        if ("daily".equals(frequencyWindow)) {
            return maxImpressionsPerDevice == 1 ? "1x per day" : (maxImpressionsPerDevice + "x per day");
        }
        return maxImpressionsPerDevice == 1 ? "1x per device" : (maxImpressionsPerDevice + "x per device");
    }

    private static String formatTimestamp(long ms) {
        if (ms <= 0L) return "Not set";
        SimpleDateFormat fmt = new SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Kolkata"));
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
