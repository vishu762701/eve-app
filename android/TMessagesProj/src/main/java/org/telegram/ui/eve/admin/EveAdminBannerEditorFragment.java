package org.telegram.ui.eve.admin;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LineProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.VideoPlayer;
import org.telegram.ui.PhotoCropActivity;
import org.telegram.ui.SettingsActivity;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;

/**
 * Telegram-native Banner Upload & Editor with real 120dp Student Home mock preview,
 * PhotoCropActivity crop step for static images, https://-only link validation,
 * active/hidden toggle, inline upload progress + retry, and Discard Changes guard.
 */
public class EveAdminBannerEditorFragment extends BaseFragment {

    private static final int MENU_UPLOAD = 1;
    private static final int REQ_PICK_BANNER_MEDIA = 6405;
    private static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_VIDEO_BYTES = 20 * 1024 * 1024;

    private static final int ID_PICK_MEDIA = 101;
    private static final int ID_CROP_IMAGE = 102;
    private static final int ID_ACTIVE_SWITCH = 201;
    private static final int ID_RETRY_UPLOAD = 301;

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    @Nullable private final Runnable onUploaded;

    private UniversalRecyclerView listView;
    private HomeMockBannerPreview previewCard;
    private LinearLayout formCard;
    private EditTextBoldCursor linkUrlInput;
    private EditTextBoldCursor linkLabelInput;
    private TextView linkTitleLabel;
    private TextView linkErrorLabel;
    private TextView labelTitleLabel;
    private TextView optionalHintLabel;
    private LineProgressView uploadProgressBar;
    @Nullable private SimpleActionBarMenuItem saveMenuItem;

    @Nullable private Uri pickedUri;
    @Nullable private byte[] pickedBytes;
    private String pickedMime = "";
    private String pickedFileName = "";
    private boolean isVideo = false;
    private boolean canCrop = false;
    private boolean publishActive = true;
    private String linkUrl = "";
    private String linkLabel = "";
    private String lastUploadError = "";
    private boolean uploading = false;
    private boolean destroyed = false;

    public EveAdminBannerEditorFragment(@Nullable Runnable onUploaded) {
        this.onUploaded = onUploaded;
    }

    public static boolean isValidHttpsOrEmpty(@Nullable String raw) {
        String s = raw != null ? raw.trim() : "";
        if (s.isEmpty()) return true;
        if (s.length() > 2048 || !s.toLowerCase(Locale.US).startsWith("https://")) {
            return false;
        }
        String rest = s.substring(8);
        int slash = rest.indexOf('/');
        String host = slash >= 0 ? rest.substring(0, slash) : rest;
        return !host.isEmpty() && !host.contains("@") && host.contains(".");
    }

    @Override
    public boolean onFragmentCreate() {
        return EveAdminConfig.isAdminAvailable() && super.onFragmentCreate();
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
    public boolean onBackPressed(boolean invoked) {
        if (hasUnsavedDraft()) {
            if (invoked) {
                EveAdminUiChrome.showDiscardChangesDialog(this, this::finishFragment);
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private boolean hasUnsavedDraft() {
        return pickedBytes != null
                || !TextUtils.isEmpty(linkUrl)
                || !TextUtils.isEmpty(linkLabel);
    }

    @Override
    public View createView(Context context) {
        destroyed = false;
        setHasOwnBackground(true);

        previewCard = new HomeMockBannerPreview(context, getResourceProvider());
        buildFormCard(context);

        EveAdminUiChrome.Chrome chrome = EveAdminUiChrome.setup(
                this,
                context,
                simpleActionBar,
                getBaseSimpleGlass(),
                glassEngine,
                getResourceProvider(),
                "New Home Banner",
                "Image or Video",
                true,
                true,
                this::fillItems,
                this::onClick,
                new ActionBar.ActionBarMenuOnItemClick() {
                    @Override
                    public void onItemClick(int id) {
                        if (id == -1) {
                            if (hasUnsavedDraft()) {
                                EveAdminUiChrome.showDiscardChangesDialog(
                                        EveAdminBannerEditorFragment.this,
                                        EveAdminBannerEditorFragment.this::finishFragment);
                            } else {
                                finishFragment();
                            }
                        } else if (id == MENU_UPLOAD) {
                            uploadBanner();
                        }
                    }
                },
                () -> {
                    if (previewCard != null) previewCard.updateColors();
                    updateFormColors();
                }
        );
        listView = chrome.listView;

        if (simpleActionBar != null) {
            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            saveMenuItem = menu.addItem(MENU_UPLOAD, R.drawable.ic_ab_done, getResourceProvider());
        }

        fragmentView = chrome.rootView;
        return chrome.rootView;
    }

    @Override
    public void onPause() {
        if (previewCard != null) previewCard.pauseVideo();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (previewCard != null) previewCard.releaseVideo();
        super.onFragmentDestroy();
    }

    private void buildFormCard(Context context) {
        formCard = new LinearLayout(context);
        formCard.setOrientation(LinearLayout.VERTICAL);
        formCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        linkTitleLabel = new TextView(context);
        linkTitleLabel.setText("Click Link URL (Optional, https:// only)");
        linkTitleLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        linkTitleLabel.setTypeface(AndroidUtilities.bold());
        formCard.addView(linkTitleLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        linkUrlInput = new EditTextBoldCursor(context);
        linkUrlInput.setHint("https://example.com (leave empty for display-only banner)");
        linkUrlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        linkUrlInput.setSingleLine(true);
        linkUrlInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        linkUrlInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        linkUrlInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                linkUrl = s != null ? s.toString().trim() : "";
                validateLinkFieldInline();
            }
        });
        formCard.addView(linkUrlInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        linkErrorLabel = new TextView(context);
        linkErrorLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        linkErrorLabel.setVisibility(View.GONE);
        formCard.addView(linkErrorLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        labelTitleLabel = new TextView(context);
        labelTitleLabel.setText("Banner Caption Badge (Optional)");
        labelTitleLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        labelTitleLabel.setTypeface(AndroidUtilities.bold());
        formCard.addView(labelTitleLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 6));

        linkLabelInput = new EditTextBoldCursor(context);
        linkLabelInput.setHint("e.g. New SSC Test Series Live");
        linkLabelInput.setInputType(InputType.TYPE_CLASS_TEXT);
        linkLabelInput.setSingleLine(true);
        linkLabelInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        linkLabelInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        linkLabelInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                linkLabel = s != null ? s.toString().trim() : "";
                if (previewCard != null) {
                    previewCard.setCaption(linkLabel);
                }
            }
        });
        formCard.addView(linkLabelInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        optionalHintLabel = new TextView(context);
        optionalHintLabel.setText("Shown as a pill badge over the banner on Student Home. Leave Link empty for display-only announcements.");
        optionalHintLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        formCard.addView(optionalHintLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        uploadProgressBar = new LineProgressView(context);
        uploadProgressBar.setVisibility(View.GONE);
        formCard.addView(uploadProgressBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 4, 0, 12, 0, 0));

        updateFormColors();
    }

    private void validateLinkFieldInline() {
        if (linkErrorLabel == null) return;
        if (TextUtils.isEmpty(linkUrl) || isValidHttpsOrEmpty(linkUrl)) {
            linkErrorLabel.setVisibility(View.GONE);
        } else {
            linkErrorLabel.setText("URL must start with https:// and include a valid domain.");
            linkErrorLabel.setVisibility(View.VISIBLE);
        }
    }

    private void updateFormColors() {
        if (formCard == null) return;
        Theme.ResourcesProvider rp = getResourceProvider();
        int black = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
        int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
        int hint = Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp);
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
        int red = Theme.getColor(Theme.key_text_RedRegular, rp);
        int fieldBg = Theme.multAlpha(gray, 0.09f);

        linkTitleLabel.setTextColor(blue);
        labelTitleLabel.setTextColor(blue);
        optionalHintLabel.setTextColor(gray);
        linkErrorLabel.setTextColor(red);
        uploadProgressBar.setProgressColor(blue);

        for (EditTextBoldCursor et : new EditTextBoldCursor[] { linkUrlInput, linkLabelInput }) {
            et.setTextColor(black);
            et.setHintTextColor(hint);
            et.setCursorColor(blue);
            et.setBackground(Theme.createRoundRectDrawable(dp(10), fieldBg));
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        EveAdminUiChrome.addTopSpace(items);

        items.add(UItem.asHeader("Student Home Screen Preview (120dp)"));
        items.add(UItem.asCustom(previewCard));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Media File"));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ID_PICK_MEDIA,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_photos,
                pickedBytes == null ? "Select Image or Video" : "Change Selected Media",
                pickedBytes == null
                        ? "Photo, GIF, WebP (<= 5MB) or MP4/WebM Video (<= 20MB)"
                        : (pickedFileName + " \u2022 " + (pickedBytes.length / 1024) + " KB"),
                isVideo ? "Video" : (pickedBytes != null ? "Photo" : null)));
        if (canCrop && pickedUri != null && !isVideo) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_CROP_IMAGE,
                    IconBackgroundColors.PURPLE.top, IconBackgroundColors.PURPLE.bottom,
                    R.drawable.msg_photo_cropfix,
                    "Crop Selected Image",
                    "Adjust framing to fit the 120dp Home banner slot",
                    null));
        }
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Link, Caption & Visibility"));
        items.add(UItem.asCustom(formCard));
        items.add(UItem.asCheck(ID_ACTIVE_SWITCH, "Publish Active on Student Home").setChecked(publishActive));
        if (!lastUploadError.isEmpty() && !uploading) {
            items.add(SettingsActivity.SettingCell.Factory.of(
                    ID_RETRY_UPLOAD,
                    IconBackgroundColors.RED.top, IconBackgroundColors.RED.bottom,
                    R.drawable.msg_retry,
                    "Upload Failed \u2014 Tap to Retry",
                    lastUploadError,
                    "Retry"));
        }
        items.add(UItem.asShadow(null));
    }

    private void onClick(UItem item, View view, int position, float x, float y) {
        if (uploading) return;
        if (item.id == ID_PICK_MEDIA) {
            launchMediaPicker();
        } else if (item.id == ID_CROP_IMAGE) {
            openPhotoCropper();
        } else if (item.id == ID_ACTIVE_SWITCH) {
            publishActive = !publishActive;
            if (listView != null && listView.adapter != null) {
                listView.adapter.update(true);
            }
        } else if (item.id == ID_RETRY_UPLOAD) {
            uploadBanner();
        }
    }

    private void launchMediaPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                    "image/jpeg", "image/png", "image/webp", "image/gif", "video/mp4", "video/webm"
            });
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(intent, "Pick Banner Image or Video"), REQ_PICK_BANNER_MEDIA);
        } catch (Throwable t) {
            BulletinFactory.of(this).createErrorBulletin("Unable to open device media picker.").show();
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_BANNER_MEDIA || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Context ctx = getParentActivity();
        if (ctx == null) return;
        final Uri uri = data.getData();

        Utilities.globalQueue.postRunnable(() -> {
            try (InputStream is = ctx.getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                if (is == null) throw new IllegalStateException("Cannot read selected file.");
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > MAX_VIDEO_BYTES) {
                        throw new IllegalArgumentException("File exceeds maximum 20MB limit.");
                    }
                }
                byte[] bytes = bos.toByteArray();
                String mime = ctx.getContentResolver().getType(uri);
                String lower = uri.toString().toLowerCase(Locale.US);
                if (mime == null || mime.isEmpty() || "application/octet-stream".equals(mime)) {
                    if (lower.endsWith(".mp4")) mime = "video/mp4";
                    else if (lower.endsWith(".webm")) mime = "video/webm";
                    else if (lower.endsWith(".png")) mime = "image/png";
                    else if (lower.endsWith(".webp")) mime = "image/webp";
                    else if (lower.endsWith(".gif")) mime = "image/gif";
                    else mime = "image/jpeg";
                }
                boolean vid = mime.startsWith("video/");
                if (!vid && bytes.length > MAX_IMAGE_BYTES) {
                    throw new IllegalArgumentException("Images must be 5MB or smaller.");
                }
                String finalMime = mime;
                boolean staticImage = !vid && !"image/gif".equalsIgnoreCase(finalMime);
                String name = uri.getLastPathSegment() != null ? uri.getLastPathSegment() : (vid ? "banner.mp4" : "banner.jpg");
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) return;
                    pickedUri = uri;
                    pickedBytes = bytes;
                    pickedMime = finalMime;
                    pickedFileName = name;
                    isVideo = vid;
                    canCrop = staticImage;
                    lastUploadError = "";
                    previewCard.bindLocalMedia(uri, bytes, vid);
                    if (listView != null && listView.adapter != null) {
                        listView.adapter.update(true);
                    }
                    if (staticImage) {
                        openPhotoCropper();
                    }
                });
            } catch (Throwable t) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed) {
                        BulletinFactory.of(this).createErrorBulletin(
                                t.getMessage() != null ? t.getMessage() : "Could not read selected media.").show();
                    }
                });
            }
        });
    }

    private void openPhotoCropper() {
        if (pickedUri == null || isVideo) return;
        try {
            Bundle args = new Bundle();
            args.putParcelable("photoUri", pickedUri);
            args.putBoolean("freeform", true);
            PhotoCropActivity cropActivity = new PhotoCropActivity(args);
            cropActivity.setDelegate(bitmap -> {
                if (bitmap == null || destroyed) return;
                Utilities.globalQueue.postRunnable(() -> {
                    try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                        Bitmap.CompressFormat fmt = "image/png".equalsIgnoreCase(pickedMime)
                                ? Bitmap.CompressFormat.PNG
                                : Bitmap.CompressFormat.JPEG;
                        bitmap.compress(fmt, 92, out);
                        byte[] croppedBytes = out.toByteArray();
                        String nextMime = fmt == Bitmap.CompressFormat.PNG ? "image/png" : "image/jpeg";
                        AndroidUtilities.runOnUIThread(() -> {
                            if (destroyed) return;
                            pickedBytes = croppedBytes;
                            pickedMime = nextMime;
                            previewCard.bindLocalMedia(null, croppedBytes, false);
                            if (listView != null && listView.adapter != null) {
                                listView.adapter.update(true);
                            }
                        });
                    } catch (Throwable ignored) {}
                });
            });
            EveAdminUiChrome.safePresentFragment(this, cropActivity);
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminBannerEditorFragment", "openPhotoCropper failed", t);
        }
    }

    private void uploadBanner() {
        if (uploading) return;
        if (pickedBytes == null || pickedBytes.length == 0) {
            BulletinFactory.of(this).createErrorBulletin("Select an image or video first.").show();
            return;
        }
        String urlVal = linkUrlInput != null && linkUrlInput.getText() != null ? linkUrlInput.getText().toString().trim() : linkUrl;
        String labelVal = linkLabelInput != null && linkLabelInput.getText() != null ? linkLabelInput.getText().toString().trim() : linkLabel;
        if (!isValidHttpsOrEmpty(urlVal)) {
            validateLinkFieldInline();
            BulletinFactory.of(this).createErrorBulletin("Link URL must start with https:// (or leave empty).").show();
            return;
        }
        uploading = true;
        lastUploadError = "";
        if (saveMenuItem != null) saveMenuItem.setAlpha(0.45f);
        if (uploadProgressBar != null) {
            uploadProgressBar.setVisibility(View.VISIBLE);
            uploadProgressBar.setProgress(0.35f, true);
        }
        if (simpleActionBar != null) simpleActionBar.setSubtitle("Uploading...");
        if (listView != null && listView.adapter != null) listView.adapter.update(true);

        EveAdminRepository.ResultCallback<EveAdminModels.BannerItem> cb =
                new EveAdminRepository.ResultCallback<EveAdminModels.BannerItem>() {
                    @Override
                    public void onSuccess(EveAdminModels.BannerItem item) {
                        if (destroyed) return;
                        uploading = false;
                        if (uploadProgressBar != null) {
                            uploadProgressBar.setProgress(1.0f, true);
                        }
                        BulletinFactory.of(EveAdminBannerEditorFragment.this)
                                .createSimpleBulletin(R.raw.contact_check,
                                        publishActive ? "Banner published!" : "Saved as hidden banner!").show();
                        if (onUploaded != null) onUploaded.run();
                        finishFragment();
                    }

                    @Override
                    public void onError(String message, int httpStatus) {
                        if (destroyed) return;
                        uploading = false;
                        lastUploadError = message != null ? message : "Banner upload failed.";
                        if (saveMenuItem != null) saveMenuItem.setAlpha(1.0f);
                        if (uploadProgressBar != null) uploadProgressBar.setVisibility(View.GONE);
                        if (simpleActionBar != null) simpleActionBar.setSubtitle("Image or Video");
                        if (listView != null && listView.adapter != null) listView.adapter.update(true);
                        BulletinFactory.of(EveAdminBannerEditorFragment.this)
                                .createErrorBulletin(lastUploadError).show();
                    }
                };
        repo.runWithAdminToken(cb, token -> {
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && uploading && uploadProgressBar != null) {
                    uploadProgressBar.setProgress(0.7f, true);
                }
            });
            EveAdminModels.BannerItem item = repo.uploadBannerMedia(
                    token, pickedBytes, pickedMime, urlVal, labelVal, publishActive);
            repo.postSuccess(cb, item);
        });
    }

    private static final class HomeMockBannerPreview extends LinearLayout implements Theme.Colorable {

        private final Theme.ResourcesProvider rp;
        private final LinearLayout mockPhoneShell;
        private final TextView mockAppBarLabel;
        private final BackupImageView imageView;
        private final TextureView videoTexture;
        private final TextView emptyLabel;
        private final TextView captionPill;
        private final LinearLayout mockExamSkeleton;
        private final TextView mockExamTitle;
        @Nullable private VideoPlayer player;
        private int imageDecodeGen = 0;

        HomeMockBannerPreview(Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setOrientation(VERTICAL);
            setPadding(dp(12), dp(8), dp(12), dp(8));

            mockPhoneShell = new LinearLayout(context);
            mockPhoneShell.setOrientation(VERTICAL);
            mockPhoneShell.setPadding(dp(12), dp(10), dp(12), dp(12));

            mockAppBarLabel = new TextView(context);
            mockAppBarLabel.setText("Student Home \u2022 Live Banner Slot");
            mockAppBarLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            mockAppBarLabel.setTypeface(AndroidUtilities.bold());
            mockPhoneShell.addView(mockAppBarLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            FrameLayout card = new FrameLayout(context);
            card.setClipToOutline(true);
            card.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(14));
                }
            });

            imageView = new BackupImageView(context);
            imageView.setAspectFit(false);
            imageView.setRoundRadius(dp(14));
            card.addView(imageView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            videoTexture = new TextureView(context);
            videoTexture.setVisibility(GONE);
            card.addView(videoTexture, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            emptyLabel = new TextView(context);
            emptyLabel.setGravity(Gravity.CENTER);
            emptyLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            emptyLabel.setText("Banner Preview (Full width \u00d7 120dp)");
            card.addView(emptyLabel, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            captionPill = new TextView(context);
            captionPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            captionPill.setTypeface(AndroidUtilities.bold());
            captionPill.setTextColor(Color.WHITE);
            captionPill.setPadding(dp(10), dp(4), dp(10), dp(4));
            captionPill.setSingleLine(true);
            captionPill.setEllipsize(TextUtils.TruncateAt.END);
            captionPill.setVisibility(GONE);
            card.addView(captionPill, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START, 10, 0, 10, 8));

            mockPhoneShell.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 120));

            mockExamSkeleton = new LinearLayout(context);
            mockExamSkeleton.setOrientation(VERTICAL);
            mockExamSkeleton.setPadding(dp(10), dp(8), dp(10), dp(8));
            mockExamTitle = new TextView(context);
            mockExamTitle.setText("SSC CGL Mock Series  \u2022  Student exam cards below");
            mockExamTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            mockExamSkeleton.addView(mockExamTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            mockPhoneShell.addView(mockExamSkeleton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

            addView(mockPhoneShell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            updateColors();
        }

        void setCaption(@Nullable String caption) {
            if (TextUtils.isEmpty(caption)) {
                captionPill.setVisibility(GONE);
            } else {
                captionPill.setText(caption);
                captionPill.setVisibility(VISIBLE);
            }
        }

        void bindLocalMedia(@Nullable Uri uri, @Nullable byte[] bytes, boolean video) {
            releaseVideo();
            final int gen = imageDecodeGen;
            emptyLabel.setVisibility(GONE);
            if (video && uri != null) {
                imageView.setVisibility(GONE);
                videoTexture.setVisibility(VISIBLE);
                player = new VideoPlayer(false, true);
                player.setTextureView(videoTexture);
                player.setLooping(true);
                player.setMute(true);
                player.preparePlayer(uri, "other");
                player.play();
            } else if (bytes != null && bytes.length > 0) {
                videoTexture.setVisibility(GONE);
                imageView.setVisibility(VISIBLE);
                final byte[] bytesCopy = bytes;
                org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                    android.graphics.Bitmap decoded = null;
                    try {
                        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        BitmapFactory.decodeByteArray(bytesCopy, 0, bytesCopy.length, bounds);
                        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                        int sample = 1;
                        while (bounds.outWidth / (sample * 2) >= 1080 || bounds.outHeight / (sample * 2) >= 1080) {
                            sample *= 2;
                        }
                        opts.inSampleSize = sample;
                        decoded = BitmapFactory.decodeByteArray(bytesCopy, 0, bytesCopy.length, opts);
                    } catch (Throwable ignored) {
                    }
                    final android.graphics.Bitmap finalBitmap = decoded;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (gen != imageDecodeGen) {
                            if (finalBitmap != null && !finalBitmap.isRecycled()) {
                                finalBitmap.recycle();
                            }
                            return;
                        }
                        if (finalBitmap != null) {
                            imageView.setImageBitmap(finalBitmap);
                        }
                    });
                });
            } else if (uri != null) {
                videoTexture.setVisibility(GONE);
                imageView.setVisibility(VISIBLE);
                imageView.setImage(ImageLocation.getForPath(uri.toString()), null, (android.graphics.drawable.Drawable) null, null);
            }
        }

        void pauseVideo() {
            if (player != null) {
                player.pause();
            }
        }

        void releaseVideo() {
            imageDecodeGen++;
            if (player != null) {
                player.releasePlayer(true);
                player = null;
            }
        }

        @Override
        public void updateColors() {
            int bg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
            int subBg = Theme.getColor(Theme.key_windowBackgroundGray, rp);
            int gray = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
            setBackgroundColor(bg);
            mockPhoneShell.setBackground(Theme.createRoundRectDrawable(dp(16), Theme.multAlpha(gray, 0.08f)));
            mockAppBarLabel.setTextColor(gray);
            emptyLabel.setTextColor(gray);
            emptyLabel.setBackground(Theme.createRoundRectDrawable(dp(14), Theme.multAlpha(gray, 0.14f)));
            captionPill.setBackground(Theme.createRoundRectDrawable(dp(10), 0xB8000000));
            mockExamSkeleton.setBackground(Theme.createRoundRectDrawable(dp(10), subBg));
            mockExamTitle.setTextColor(gray);
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_windowBackgroundWhite);
            colors.add(Theme.key_windowBackgroundGray);
            colors.add(Theme.key_windowBackgroundWhiteGrayText);
        }
    }
}
