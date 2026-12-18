package org.telegram.ui.eve.admin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

/**
 * Telegram-styled locked aspect-ratio cropper for static banner images and video poster frames.
 * Animated GIFs must bypass this cropper completely to preserve animation frames.
 */
public class EveBannerCropFragment extends BaseFragment {

    public interface Delegate {
        void onCropped(@NonNull Bitmap croppedBitmap);
    }

    private static final int MENU_DONE = 1;

    @Nullable private final Uri photoUri;
    private final float lockedAspectRatio;
    private final String presetLabel;
    @Nullable private Delegate delegate;
    @Nullable private Bitmap sourceBitmap;
    @Nullable private CropCanvasView cropView;
    private boolean donePressed = false;

    public EveBannerCropFragment(
            @Nullable Uri photoUri,
            float lockedAspectRatio,
            @Nullable String presetLabel) {
        this.photoUri = photoUri;
        this.lockedAspectRatio = Math.max(0.4f, Math.min(6.0f, lockedAspectRatio));
        this.presetLabel = presetLabel != null ? presetLabel : "Banner Crop";
    }

    public void setDelegate(@Nullable Delegate delegate) {
        this.delegate = delegate;
    }

    @Override
    public boolean onFragmentCreate() {
        if (photoUri == null) {
            return false;
        }
        int maxSize = AndroidUtilities.isTablet()
                ? AndroidUtilities.dp(720)
                : Math.max(1080, Math.max(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y));
        sourceBitmap = ImageLoader.loadBitmap(null, photoUri, maxSize, maxSize, true);
        if (sourceBitmap == null) {
            return false;
        }
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        if (sourceBitmap != null && !sourceBitmap.isRecycled()) {
            sourceBitmap.recycle();
        }
        sourceBitmap = null;
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        return false;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackgroundColor(Theme.ACTION_BAR_MEDIA_PICKER_COLOR);
        actionBar.setItemsBackgroundColor(Theme.ACTION_BAR_PICKER_SELECTOR_COLOR, false);
        actionBar.setTitleColor(Color.WHITE);
        actionBar.setItemsColor(Color.WHITE, false);
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Crop • " + presetLabel);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_DONE) {
                    if (!donePressed && cropView != null && delegate != null) {
                        Bitmap cropped = cropView.extractCroppedBitmap();
                        if (cropped != null) {
                            donePressed = true;
                            delegate.onCropped(cropped);
                        }
                    }
                    finishFragment();
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        menu.addItemWithWidth(MENU_DONE, R.drawable.ic_ab_done, AndroidUtilities.dp(56), LocaleController.getString(R.string.Done));

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Color.rgb(24, 24, 26));
        cropView = new CropCanvasView(context, sourceBitmap, lockedAspectRatio);
        root.addView(cropView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        fragmentView = root;
        return root;
    }

    private static final class CropCanvasView extends View {
        private static final int MODE_NONE = 0;
        private static final int MODE_DRAG_TL = 1;
        private static final int MODE_DRAG_TR = 2;
        private static final int MODE_DRAG_BL = 3;
        private static final int MODE_DRAG_BR = 4;
        private static final int MODE_MOVE = 5;

        @Nullable private final Bitmap bitmap;
        private final float aspectRatio;
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint scrimPaint = new Paint();
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bmpRect = new RectF();
        private final RectF cropRect = new RectF();

        private int dragMode = MODE_NONE;
        private float lastX;
        private float lastY;

        CropCanvasView(Context context, @Nullable Bitmap bitmap, float aspectRatio) {
            super(context);
            this.bitmap = bitmap;
            this.aspectRatio = aspectRatio;

            borderPaint.setColor(Color.WHITE);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(AndroidUtilities.dp(2));

            handlePaint.setColor(Color.WHITE);
            handlePaint.setStyle(Paint.Style.FILL);

            scrimPaint.setColor(Color.argb(185, 0, 0, 0));

            gridPaint.setColor(Color.argb(95, 255, 255, 255));
            gridPaint.setStrokeWidth(AndroidUtilities.dp(1));
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            layoutImageAndInitialCrop(w, h);
        }

        private void layoutImageAndInitialCrop(int viewW, int viewH) {
            if (bitmap == null || bitmap.isRecycled() || viewW <= 0 || viewH <= 0) return;
            int pad = AndroidUtilities.dp(18);
            float availW = Math.max(1f, viewW - pad * 2f);
            float availH = Math.max(1f, viewH - pad * 2f);
            float bw = bitmap.getWidth();
            float bh = bitmap.getHeight();
            float scale = Math.min(availW / bw, availH / bh);
            float drawW = bw * scale;
            float drawH = bh * scale;
            float left = (viewW - drawW) * 0.5f;
            float top = (viewH - drawH) * 0.5f;
            bmpRect.set(left, top, left + drawW, top + drawH);

            // Largest centered rectangle matching locked aspectRatio inside bmpRect
            float cropW;
            float cropH;
            if (drawW / drawH >= aspectRatio) {
                cropH = drawH;
                cropW = cropH * aspectRatio;
            } else {
                cropW = drawW;
                cropH = cropW / aspectRatio;
            }
            float cx = bmpRect.centerX();
            float cy = bmpRect.centerY();
            cropRect.set(cx - cropW * 0.5f, cy - cropH * 0.5f, cx + cropW * 0.5f, cy + cropH * 0.5f);
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (bitmap == null || bmpRect.isEmpty()) return false;
            float x = event.getX();
            float y = event.getY();
            float hit = AndroidUtilities.dp(22);

            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (near(x, y, cropRect.left, cropRect.top, hit)) dragMode = MODE_DRAG_TL;
                    else if (near(x, y, cropRect.right, cropRect.top, hit)) dragMode = MODE_DRAG_TR;
                    else if (near(x, y, cropRect.left, cropRect.bottom, hit)) dragMode = MODE_DRAG_BL;
                    else if (near(x, y, cropRect.right, cropRect.bottom, hit)) dragMode = MODE_DRAG_BR;
                    else if (cropRect.contains(x, y)) dragMode = MODE_MOVE;
                    else dragMode = MODE_NONE;
                    lastX = x;
                    lastY = y;
                    if (dragMode != MODE_NONE && getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (dragMode == MODE_NONE) return false;
                    float dx = x - lastX;
                    float dy = y - lastY;
                    applyDrag(dx, dy);
                    lastX = x;
                    lastY = y;
                    invalidate();
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragMode = MODE_NONE;
                    return true;
            }
            return super.onTouchEvent(event);
        }

        private void applyDrag(float dx, float dy) {
            float minW = Math.min(bmpRect.width(), Math.max(AndroidUtilities.dp(72), AndroidUtilities.dp(48) * aspectRatio));
            float minH = minW / aspectRatio;
            if (minH > bmpRect.height()) {
                minH = bmpRect.height();
                minW = minH * aspectRatio;
            }

            if (dragMode == MODE_MOVE) {
                float w = cropRect.width();
                float h = cropRect.height();
                float nextL = Math.max(bmpRect.left, Math.min(bmpRect.right - w, cropRect.left + dx));
                float nextT = Math.max(bmpRect.top, Math.min(bmpRect.bottom - h, cropRect.top + dy));
                cropRect.set(nextL, nextT, nextL + w, nextT + h);
                return;
            }

            // Resize keeping locked aspectRatio anchored on opposite corner
            float anchorX;
            float anchorY;
            float targetW;
            if (dragMode == MODE_DRAG_TL) {
                anchorX = cropRect.right;
                anchorY = cropRect.bottom;
                targetW = Math.max(cropRect.width() - dx, (cropRect.height() - dy) * aspectRatio);
                float maxW = Math.min(anchorX - bmpRect.left, (anchorY - bmpRect.top) * aspectRatio);
                targetW = Math.max(minW, Math.min(maxW, targetW));
                float targetH = targetW / aspectRatio;
                cropRect.set(anchorX - targetW, anchorY - targetH, anchorX, anchorY);
            } else if (dragMode == MODE_DRAG_TR) {
                anchorX = cropRect.left;
                anchorY = cropRect.bottom;
                targetW = Math.max(cropRect.width() + dx, (cropRect.height() - dy) * aspectRatio);
                float maxW = Math.min(bmpRect.right - anchorX, (anchorY - bmpRect.top) * aspectRatio);
                targetW = Math.max(minW, Math.min(maxW, targetW));
                float targetH = targetW / aspectRatio;
                cropRect.set(anchorX, anchorY - targetH, anchorX + targetW, anchorY);
            } else if (dragMode == MODE_DRAG_BL) {
                anchorX = cropRect.right;
                anchorY = cropRect.top;
                targetW = Math.max(cropRect.width() - dx, (cropRect.height() + dy) * aspectRatio);
                float maxW = Math.min(anchorX - bmpRect.left, (bmpRect.bottom - anchorY) * aspectRatio);
                targetW = Math.max(minW, Math.min(maxW, targetW));
                float targetH = targetW / aspectRatio;
                cropRect.set(anchorX - targetW, anchorY, anchorX, anchorY + targetH);
            } else if (dragMode == MODE_DRAG_BR) {
                anchorX = cropRect.left;
                anchorY = cropRect.top;
                targetW = Math.max(cropRect.width() + dx, (cropRect.height() + dy) * aspectRatio);
                float maxW = Math.min(bmpRect.right - anchorX, (bmpRect.bottom - anchorY) * aspectRatio);
                targetW = Math.max(minW, Math.min(maxW, targetW));
                float targetH = targetW / aspectRatio;
                cropRect.set(anchorX, anchorY, anchorX + targetW, anchorY + targetH);
            }
        }

        private static boolean near(float x, float y, float tx, float ty, float radius) {
            return Math.abs(x - tx) <= radius && Math.abs(y - ty) <= radius;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (bitmap == null || bitmap.isRecycled() || bmpRect.isEmpty()) return;
            canvas.drawBitmap(bitmap, null, bmpRect, null);

            // Scrim outside cropRect
            canvas.drawRect(bmpRect.left, bmpRect.top, bmpRect.right, cropRect.top, scrimPaint);
            canvas.drawRect(bmpRect.left, cropRect.top, cropRect.left, cropRect.bottom, scrimPaint);
            canvas.drawRect(cropRect.right, cropRect.top, bmpRect.right, cropRect.bottom, scrimPaint);
            canvas.drawRect(bmpRect.left, cropRect.bottom, bmpRect.right, bmpRect.bottom, scrimPaint);

            // Rule-of-thirds grid
            float thirdW = cropRect.width() / 3f;
            float thirdH = cropRect.height() / 3f;
            for (int i = 1; i <= 2; i++) {
                canvas.drawLine(cropRect.left + thirdW * i, cropRect.top, cropRect.left + thirdW * i, cropRect.bottom, gridPaint);
                canvas.drawLine(cropRect.left, cropRect.top + thirdH * i, cropRect.right, cropRect.top + thirdH * i, gridPaint);
            }

            canvas.drawRect(cropRect, borderPaint);

            float r = AndroidUtilities.dp(5);
            canvas.drawCircle(cropRect.left, cropRect.top, r, handlePaint);
            canvas.drawCircle(cropRect.right, cropRect.top, r, handlePaint);
            canvas.drawCircle(cropRect.left, cropRect.bottom, r, handlePaint);
            canvas.drawCircle(cropRect.right, cropRect.bottom, r, handlePaint);
        }

        @Nullable
        Bitmap extractCroppedBitmap() {
            if (bitmap == null || bitmap.isRecycled() || bmpRect.isEmpty() || cropRect.isEmpty()) {
                return null;
            }
            float scaleX = bitmap.getWidth() / bmpRect.width();
            float scaleY = bitmap.getHeight() / bmpRect.height();
            int x = Math.max(0, Math.round((cropRect.left - bmpRect.left) * scaleX));
            int y = Math.max(0, Math.round((cropRect.top - bmpRect.top) * scaleY));
            int w = Math.max(1, Math.min(bitmap.getWidth() - x, Math.round(cropRect.width() * scaleX)));
            int h = Math.max(1, Math.min(bitmap.getHeight() - y, Math.round(cropRect.height() * scaleY)));
            try {
                return Bitmap.createBitmap(bitmap, x, y, w, h, null, true);
            } catch (Throwable t) {
                FileLog.e("EveBannerCropFragment: extractCroppedBitmap failed", t);
                return null;
            }
        }
    }
}
