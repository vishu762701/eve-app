/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure Java Telegram-native in-app PDF viewer backed by {@link PdfRenderer}.
 * Reads strictly from private app cache ({@link Context#getCacheDir()}).
 * Writes to public Downloads only when the user explicitly taps the Download menu button.
 */
public class EveInAppPdfViewerFragment extends BaseFragment {

    private static final int MENU_SHARE = 1;
    private static final int MENU_DOWNLOAD = 2;

    private static final float MIN_SCALE = 1.0f;
    private static final float MAX_SCALE = 4.0f;
    private static final float DOUBLE_TAP_SCALE = 2.2f;
    private static final int MAX_RENDER_WIDTH_PX = 2200;

    @Nullable private File localPdfFile;
    @Nullable private final String remoteExamId;
    @Nullable private final String remoteExamName;
    @Nullable private final String remoteSyllabusUrl;
    private final String displayTitle;
    private final String suggestedFileName;

    private SizeNotifierFrameLayout rootLayout;
    private FrameLayout zoomContainer;
    private View actionBarFadeView;
    private View navigationBarFadeView;
    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private LinearLayout loadingContainer;
    private RadialProgressView loadingSpinner;
    private TextView loadingLabel;
    private StickerEmptyView errorEmptyView;
    @Nullable private SimpleActionBarMenuItem downloadItem;
    @Nullable private SimpleActionBarMenuItem shareItem;
    private int lastTopInsetPx = 0;
    private int lastNavInsetPx = 0;
    private int lastMeasuredBarHeightPx = 0;
    private int lastListWidthPx = 0;
    private boolean hasAppliedInsets = false;

    @Nullable private PdfRenderer pdfRenderer;
    @Nullable private ParcelFileDescriptor fileDescriptor;
    private final Object rendererLock = new Object();
    private ExecutorService renderExecutor;
    private int pageCount = 0;
    private float[] pageAspectRatios = new float[0];
    private int targetRenderWidthPx = 1080;

    private LruCache<Integer, Bitmap> pageBitmapCache;
    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private final AtomicBoolean downloadInFlight = new AtomicBoolean(false);
    private boolean savingToPublic = false;

    // Pinch-to-zoom & pan state
    private float zoomScale = MIN_SCALE;
    private float panX = 0f;
    private float lastTouchX = 0f;
    private float lastTouchY = 0f;
    private float downTouchX = 0f;
    private float downTouchY = 0f;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private boolean isDraggingZoomed = false;
    private boolean isPinching = false;
    private int touchSlopPx = 0;
    private String lastSubtitleText = "";
    private ScaleGestureDetector scaleGestureDetector;
    private GestureDetector doubleTapDetector;
    @Nullable private ValueAnimator zoomAnimator;

    public static EveInAppPdfViewerFragment forCachedFile(
            @NonNull File cachedFile,
            @Nullable String displayTitle,
            @Nullable String suggestedFileName) {
        String safeTitle = !TextUtils.isEmpty(displayTitle) ? displayTitle.trim() : "PDF Document";
        String safeName = EvePdfHelper.sanitizePublicDownloadFileName(
                !TextUtils.isEmpty(suggestedFileName) ? suggestedFileName : cachedFile.getName(),
                "document.pdf");
        return new EveInAppPdfViewerFragment(cachedFile, null, null, null, safeTitle, safeName);
    }

    public static EveInAppPdfViewerFragment forRemoteSyllabus(
            @Nullable String examId,
            @Nullable String examName,
            @Nullable String syllabusUrl,
            @Nullable String syllabusFileName) {
        String safeTitle = !TextUtils.isEmpty(examName) ? (examName.trim() + " Syllabus") : "Syllabus PDF";
        String safeName = EvePdfHelper.resolveSyllabusDownloadFileName(examName, syllabusFileName);
        return new EveInAppPdfViewerFragment(null, examId, examName, syllabusUrl, safeTitle, safeName);
    }

    private EveInAppPdfViewerFragment(
            @Nullable File localPdfFile,
            @Nullable String remoteExamId,
            @Nullable String remoteExamName,
            @Nullable String remoteSyllabusUrl,
            @NonNull String displayTitle,
            @NonNull String suggestedFileName) {
        this.localPdfFile = localPdfFile;
        this.remoteExamId = remoteExamId;
        this.remoteExamName = remoteExamName;
        this.remoteSyllabusUrl = remoteSyllabusUrl;
        this.displayTitle = displayTitle;
        this.suggestedFileName = suggestedFileName;
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected boolean useFadeDrawableForActionBar() {
        return false;
    }

    @Override
    protected boolean shouldApplyDefaultSimpleGlassListParams() {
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

    private void syncHeaderFadeHeights() {
        int effectiveTop = hasAppliedInsets
                ? Math.max(0, lastTopInsetPx)
                : Math.max(lastTopInsetPx, AndroidUtilities.statusBarHeight);
        int barH = lastMeasuredBarHeightPx > 0
                ? Math.max(ActionBar.getCurrentActionBarHeight(), lastMeasuredBarHeightPx - effectiveTop)
                : ActionBar.getCurrentActionBarHeight();
        if (actionBarFadeView != null) {
            int fadeH = effectiveTop + barH + dp(6);
            ViewGroup.LayoutParams lp = actionBarFadeView.getLayoutParams();
            if (lp != null && lp.height != fadeH) {
                lp.height = fadeH;
                actionBarFadeView.setLayoutParams(lp);
            }
        }
        if (navigationBarFadeView != null) {
            int navH = Math.max(0, lastNavInsetPx);
            ViewGroup.LayoutParams lp = navigationBarFadeView.getLayoutParams();
            if (lp != null && lp.height != navH) {
                lp.height = navH;
                navigationBarFadeView.setLayoutParams(lp);
            }
            navigationBarFadeView.setVisibility(navH >= dp(40) ? View.VISIBLE : View.GONE);
        }
    }

    private void applyContentInsets() {
        int effectiveTop = hasAppliedInsets
                ? Math.max(0, lastTopInsetPx)
                : Math.max(lastTopInsetPx, AndroidUtilities.statusBarHeight);
        int barH = lastMeasuredBarHeightPx > 0
                ? Math.max(ActionBar.getCurrentActionBarHeight(), lastMeasuredBarHeightPx - effectiveTop)
                : ActionBar.getCurrentActionBarHeight();
        int topContentPad = barH + dp(12);
        int bottomContentPad = dp(24);
        if (listView != null) {
            boolean atTop = layoutManager == null || layoutManager.findFirstVisibleItemPosition() <= 0;
            listView.setClipToPadding(false);
            BaseFragmentSimpleGlass.setListViewParams(
                    listView, effectiveTop, lastNavInsetPx, topContentPad, bottomContentPad);
            if (atTop && layoutManager != null && pageCount > 0) {
                layoutManager.scrollToPositionWithOffset(0, 0);
            }
        }
        int overlayTop = effectiveTop + topContentPad;
        int overlayBottom = lastNavInsetPx + bottomContentPad;
        if (loadingContainer != null) {
            loadingContainer.setPadding(dp(24), overlayTop, dp(24), overlayBottom);
        }
        if (errorEmptyView != null) {
            errorEmptyView.setPadding(0, overlayTop, 0, lastNavInsetPx);
        }
        syncHeaderFadeHeights();
    }

    @Override
    public View createView(Context context) {
        destroyed.set(false);
        setHasOwnBackground(true);
        final Theme.ResourcesProvider rp = getResourceProvider();

        int maxMemBytes = (int) Math.min(24L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 8L);
        pageBitmapCache = new LruCache<Integer, Bitmap>(Math.max(4 * 1024 * 1024, maxMemBytes)) {
            @Override
            protected int sizeOf(Integer key, Bitmap value) {
                return value != null && !value.isRecycled() ? value.getAllocationByteCount() : 0;
            }
        };
        renderExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "eve-pdf-renderer");
            t.setDaemon(true);
            return t;
        });

        int screenW = context.getResources().getDisplayMetrics().widthPixels;
        targetRenderWidthPx = computeTargetRenderWidth(screenW);
        touchSlopPx = ViewConfiguration.get(context).getScaledTouchSlop();

        final BaseFragmentSimpleGlass simpleGlass = getBaseSimpleGlass();
        final int initialBg = ColorUtils.setAlphaComponent(Theme.getColor(Theme.key_windowBackgroundGray, rp), 255);
        if (simpleGlass != null) {
            simpleGlass.setBackgroundColor(initialBg);
        }

        rootLayout = new SizeNotifierFrameLayout(context) {
            @Override
            public void updateColors() {
                super.updateColors();
                int bg = ColorUtils.setAlphaComponent(Theme.getColor(Theme.key_windowBackgroundGray, rp), 255);
                setBackgroundColor(bg);
                if (simpleGlass != null) {
                    simpleGlass.setBackgroundColor(bg);
                }
                if (actionBarFadeView != null) {
                    actionBarFadeView.invalidate();
                }
                if (navigationBarFadeView != null) {
                    navigationBarFadeView.invalidate();
                }
                if (simpleActionBar != null) {
                    simpleActionBar.updateColors();
                }
                if (loadingSpinner != null) {
                    loadingSpinner.setProgressColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
                }
                if (loadingLabel != null) {
                    loadingLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
                }
                if (errorEmptyView != null) {
                    errorEmptyView.title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
                    errorEmptyView.subtitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
                }
                if (listView != null) {
                    if (listView.getAdapter() != null && pageCount > 0) {
                        listView.getAdapter().notifyDataSetChanged();
                    }
                    listView.invalidate();
                }
            }
        };
        rootLayout.setClickable(true);
        rootLayout.setClipChildren(true);
        rootLayout.setClipToPadding(true);
        rootLayout.setBackgroundColor(initialBg);

        setupZoomDetectors(context);
        zoomContainer = new FrameLayout(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                if (zoomContainer.getVisibility() == View.VISIBLE && pageCount > 0) {
                    if (doubleTapDetector != null) {
                        doubleTapDetector.onTouchEvent(ev);
                    }
                    if (scaleGestureDetector != null) {
                        scaleGestureDetector.onTouchEvent(ev);
                    }
                }
                return super.dispatchTouchEvent(ev);
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (zoomContainer.getVisibility() != View.VISIBLE || pageCount <= 0) {
                    return false;
                }
                if (ev.getPointerCount() >= 2 || (scaleGestureDetector != null && scaleGestureDetector.isInProgress())) {
                    isPinching = true;
                    isDraggingZoomed = false;
                    if (listView != null) {
                        listView.stopScroll();
                    }
                    return true;
                }
                if (zoomScale <= 1.02f) {
                    isDraggingZoomed = false;
                    isPinching = false;
                    return false;
                }
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    activePointerId = ev.getPointerId(0);
                    downTouchX = ev.getX();
                    downTouchY = ev.getY();
                    lastTouchX = downTouchX;
                    lastTouchY = downTouchY;
                    isDraggingZoomed = false;
                    if (listView != null) {
                        listView.stopScroll();
                    }
                    return false;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    int idx = ev.findPointerIndex(activePointerId);
                    if (idx < 0) idx = 0;
                    float x = ev.getX(idx);
                    float y = ev.getY(idx);
                    if (Math.hypot(x - downTouchX, y - downTouchY) > touchSlopPx) {
                        lastTouchX = x;
                        lastTouchY = y;
                        isDraggingZoomed = true;
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    isDraggingZoomed = false;
                    isPinching = false;
                    activePointerId = MotionEvent.INVALID_POINTER_ID;
                }
                return false;
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                if (zoomContainer.getVisibility() != View.VISIBLE || pageCount <= 0) {
                    return false;
                }
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    activePointerId = ev.getPointerId(0);
                    lastTouchX = ev.getX();
                    lastTouchY = ev.getY();
                    return true;
                } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
                    isPinching = true;
                    isDraggingZoomed = false;
                    return true;
                } else if (action == MotionEvent.ACTION_POINTER_UP) {
                    int upIdx = ev.getActionIndex();
                    int upId = ev.getPointerId(upIdx);
                    if (ev.getPointerCount() <= 2) {
                        int remainingIdx = upIdx == 0 ? 1 : 0;
                        if (remainingIdx < ev.getPointerCount()) {
                            activePointerId = ev.getPointerId(remainingIdx);
                            lastTouchX = ev.getX(remainingIdx);
                            lastTouchY = ev.getY(remainingIdx);
                        }
                        isPinching = false;
                        isDraggingZoomed = zoomScale > 1.02f;
                    } else if (upId == activePointerId) {
                        activePointerId = ev.getPointerId(upIdx == 0 ? 1 : 0);
                    }
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    if (isPinching || (scaleGestureDetector != null && scaleGestureDetector.isInProgress())) {
                        return true;
                    }
                    if (zoomScale > 1.02f) {
                        int idx = ev.findPointerIndex(activePointerId);
                        if (idx < 0) idx = 0;
                        float x = ev.getX(idx);
                        float y = ev.getY(idx);
                        float dx = x - lastTouchX;
                        float dy = y - lastTouchY;
                        lastTouchX = x;
                        lastTouchY = y;
                        panX = clampPanX(panX + dx, zoomScale);
                        if (listView != null) {
                            listView.setTranslationX(panX);
                            int scrollDy = Math.round(-dy / zoomScale);
                            if (scrollDy != 0) {
                                listView.scrollBy(0, scrollDy);
                            }
                        }
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    isDraggingZoomed = false;
                    isPinching = false;
                    activePointerId = MotionEvent.INVALID_POINTER_ID;
                    return true;
                }
                return super.onTouchEvent(ev);
            }
        };
        zoomContainer.setClipChildren(true);
        zoomContainer.setClipToPadding(true);

        listView = new RecyclerListView(context, rp);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        listView.setLayoutManager(layoutManager);
        listView.setClipToPadding(false);
        listView.setAdapter(new PdfPagesAdapter());
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                updatePageCounterSubtitle();
            }
        });
        listView.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int newW = right - left;
            int newH = bottom - top;
            if (newW > 0 && newH > 0) {
                listView.setPivotX(newW / 2f);
                listView.setPivotY(newH / 2f);
            }
            if (newW > 0 && Math.abs(newW - lastListWidthPx) > dp(2)) {
                boolean hadWidth = lastListWidthPx > 0;
                lastListWidthPx = newW;
                targetRenderWidthPx = computeTargetRenderWidth(newW);
                panX = clampPanX(panX, zoomScale);
                listView.setTranslationX(panX);
                if (hadWidth && pageCount > 0) {
                    if (pageBitmapCache != null) {
                        pageBitmapCache.evictAll();
                    }
                    if (listView.getAdapter() != null) {
                        listView.post(() -> {
                            if (!destroyed.get() && listView != null && listView.getAdapter() != null) {
                                listView.getAdapter().notifyDataSetChanged();
                            }
                        });
                    }
                }
            }
        });

        zoomContainer.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        rootLayout.addView(zoomContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        loadingContainer = new LinearLayout(context);
        loadingContainer.setOrientation(LinearLayout.VERTICAL);
        loadingContainer.setGravity(Gravity.CENTER);
        loadingSpinner = new RadialProgressView(context, rp);
        loadingSpinner.setProgressColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
        loadingSpinner.setSize(dp(34));
        loadingContainer.addView(loadingSpinner, LayoutHelper.createLinear(42, 42, Gravity.CENTER_HORIZONTAL));

        loadingLabel = new TextView(context);
        loadingLabel.setText("Loading PDF...");
        loadingLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        loadingLabel.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp));
        loadingLabel.setGravity(Gravity.CENTER);
        loadingContainer.addView(loadingLabel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 12, 0, 0));
        rootLayout.addView(loadingContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        errorEmptyView = new StickerEmptyView(context, null, StickerEmptyView.STICKER_TYPE_NO_CONTACTS, rp);
        errorEmptyView.setVisibility(View.GONE);
        rootLayout.addView(errorEmptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        // Progressive Liquid Glass fade scrims (match EveAdminUiChrome Z-order)
        actionBarFadeView = new View(context);
        actionBarFadeView.setClickable(false);
        if (simpleGlass != null) {
            actionBarFadeView.setBackground(simpleGlass.createActionBarFadeDrawable(actionBarFadeView));
        }
        rootLayout.addView(actionBarFadeView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.TOP));

        navigationBarFadeView = new View(context);
        navigationBarFadeView.setClickable(false);
        if (simpleGlass != null) {
            navigationBarFadeView.setBackground(simpleGlass.createNavigationBarFadeDrawable(navigationBarFadeView));
        }
        rootLayout.addView(navigationBarFadeView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.BOTTOM));

        // Telegram 13.x Floating Liquid Glass Header (SimpleActionBar)
        if (simpleActionBar != null) {
            simpleActionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back);
            simpleActionBar.setTitle(displayTitle);
            simpleActionBar.setSubtitle("Loading...");
            simpleActionBar.setBackground(null);

            SimpleActionBarMenu menu = simpleActionBar.createMenu();
            shareItem = menu.addItem(MENU_SHARE, org.telegram.messenger.R.drawable.msg_share, rp);
            shareItem.setContentDescription("Share PDF");
            shareItem.setVisibility(View.GONE);
            downloadItem = menu.addItem(MENU_DOWNLOAD, org.telegram.messenger.R.drawable.msg_download, rp);
            downloadItem.setContentDescription("Download PDF to Phone");
            downloadItem.setVisibility(View.GONE);

            simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
                @Override
                public void onItemClick(int id) {
                    if (id == -1) {
                        finishFragment();
                    } else if (id == MENU_DOWNLOAD) {
                        triggerExplicitDownload();
                    } else if (id == MENU_SHARE) {
                        triggerShare();
                    }
                }
            });
            AndroidUtilities.removeFromParent(simpleActionBar);
            rootLayout.addView(
                    simpleActionBar,
                    LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP));
            simpleActionBar.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                int h = bottom - top;
                if (h > 0 && h != lastMeasuredBarHeightPx) {
                    lastMeasuredBarHeightPx = h;
                    applyContentInsets();
                }
            });
        }

        lastTopInsetPx = AndroidUtilities.statusBarHeight;
        applyContentInsets();
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout, (v, insets) -> {
            Insets sys = AndroidUtilities.getDefaultWindowInsets(insets, false);
            hasAppliedInsets = true;
            lastTopInsetPx = Math.max(0, sys.top);
            lastNavInsetPx = Math.max(0, sys.bottom);
            applyContentInsets();
            return WindowInsetsCompat.CONSUMED;
        });

        fragmentView = rootLayout;
        startLoadIfReady();
        return rootLayout;
    }

    private int computeTargetRenderWidth(int viewWidthPx) {
        return Math.max(640, Math.min(MAX_RENDER_WIDTH_PX, Math.round(viewWidthPx * 1.4f)));
    }

    private void setupZoomDetectors(@NonNull Context context) {
        scaleGestureDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(@NonNull ScaleGestureDetector detector) {
                cancelZoomAnimation();
                isPinching = true;
                isDraggingZoomed = false;
                if (listView != null) {
                    listView.stopScroll();
                }
                return true;
            }

            @Override
            public boolean onScale(@NonNull ScaleGestureDetector detector) {
                if (listView == null || zoomContainer == null) {
                    return false;
                }
                float factor = detector.getScaleFactor();
                if (Float.isNaN(factor) || Float.isInfinite(factor) || factor <= 0f) {
                    return false;
                }
                float oldScale = zoomScale;
                float nextScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, oldScale * factor));
                if (Math.abs(nextScale - oldScale) < 0.001f) {
                    return false;
                }
                float ratio = nextScale / oldScale;
                float centerX = zoomContainer.getWidth() / 2f;
                float centerY = zoomContainer.getHeight() / 2f;
                float focusX = detector.getFocusX();
                float focusY = detector.getFocusY();

                zoomScale = nextScale;
                if (zoomScale <= 1.01f) {
                    zoomScale = MIN_SCALE;
                    panX = 0f;
                } else {
                    panX = (focusX - centerX) - ((focusX - centerX) - panX) * ratio;
                    panX = clampPanX(panX, zoomScale);
                    int scrollDeltaY = Math.round(((focusY - centerY) * (ratio - 1f)) / zoomScale);
                    if (scrollDeltaY != 0) {
                        listView.scrollBy(0, scrollDeltaY);
                    }
                }
                applyZoomTransformImmediate();
                return true;
            }

            @Override
            public void onScaleEnd(@NonNull ScaleGestureDetector detector) {
                isPinching = false;
                if (zoomScale <= 1.02f && (zoomScale != MIN_SCALE || panX != 0f)) {
                    animateZoomTo(MIN_SCALE, 0f);
                } else {
                    updatePageCounterSubtitle();
                }
            }
        });

        doubleTapDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                if (listView == null || zoomContainer == null || pageCount <= 0) {
                    return false;
                }
                listView.stopScroll();
                if (zoomScale > 1.05f) {
                    animateZoomTo(MIN_SCALE, 0f);
                } else {
                    float centerX = zoomContainer.getWidth() / 2f;
                    float targetPanX = clampPanX((centerX - e.getX()) * (DOUBLE_TAP_SCALE - 1f), DOUBLE_TAP_SCALE);
                    animateZoomTo(DOUBLE_TAP_SCALE, targetPanX);
                }
                return true;
            }
        });
    }

    private float clampPanX(float candidatePanX, float scale) {
        if (listView == null || scale <= 1.01f) {
            return 0f;
        }
        float maxPanX = Math.max(0f, (listView.getWidth() * (scale - 1f)) / 2f);
        return Math.max(-maxPanX, Math.min(maxPanX, candidatePanX));
    }

    private void cancelZoomAnimation() {
        if (zoomAnimator != null) {
            zoomAnimator.cancel();
            zoomAnimator = null;
        }
    }

    private void applyZoomTransformImmediate() {
        if (listView == null) return;
        listView.setScaleX(zoomScale);
        listView.setScaleY(zoomScale);
        listView.setTranslationX(panX);
        listView.setTranslationY(0f);
    }

    private void animateZoomTo(float targetScale, float targetPanX) {
        if (listView == null) return;
        cancelZoomAnimation();
        final float startScale = zoomScale;
        final float startPanX = panX;
        final float endScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, targetScale));
        final float endPanX = clampPanX(targetPanX, endScale);

        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(220L);
        animator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        animator.addUpdateListener(anim -> {
            if (destroyed.get() || listView == null) return;
            float t = (float) anim.getAnimatedValue();
            zoomScale = startScale + (endScale - startScale) * t;
            panX = startPanX + (endPanX - startPanX) * t;
            applyZoomTransformImmediate();
        });
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (!destroyed.get()) {
                    zoomScale = endScale;
                    panX = endPanX;
                    applyZoomTransformImmediate();
                    updatePageCounterSubtitle();
                }
            }
        });
        zoomAnimator = animator;
        animator.start();
    }

    private void startLoadIfReady() {
        if (destroyed.get()) return;
        showLoadingState("Loading PDF...");
        if (localPdfFile != null && localPdfFile.exists()) {
            openPdfFileOnBackground(localPdfFile);
            return;
        }
        downloadRemoteSyllabusToPrivateCache();
    }

    private void downloadRemoteSyllabusToPrivateCache() {
        Context context = getParentActivity();
        if (context == null || !downloadInFlight.compareAndSet(false, true)) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        showLoadingState("Loading syllabus PDF...");
        Utilities.globalQueue.postRunnable(() -> {
            File file = null;
            String error = null;
            try {
                file = EvePdfHelper.fetchAndValidateSyllabusToCache(
                        appCtx, remoteExamId, remoteExamName, remoteSyllabusUrl, suggestedFileName);
            } catch (Throwable t) {
                error = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                        ? t.getMessage().trim()
                        : "Unable to load syllabus PDF.";
            } finally {
                downloadInFlight.set(false);
            }
            final File finalFile = file;
            final String finalError = error;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed.get()) return;
                if (finalFile == null || !finalFile.exists()) {
                    String msg = finalError != null ? finalError : "Unable to load syllabus PDF.";
                    showErrorState("Couldn't Open PDF", msg, this::downloadRemoteSyllabusToPrivateCache);
                    if (BulletinFactory.canShowBulletin(EveInAppPdfViewerFragment.this)) {
                        BulletinFactory.of(EveInAppPdfViewerFragment.this).createErrorBulletin(msg).show();
                    }
                    return;
                }
                localPdfFile = finalFile;
                openPdfFileOnBackground(finalFile);
            });
        });
    }

    private void openPdfFileOnBackground(@NonNull File file) {
        if (renderExecutor == null || renderExecutor.isShutdown()) {
            return;
        }
        renderExecutor.execute(() -> {
            ParcelFileDescriptor pfd = null;
            PdfRenderer renderer = null;
            float[] ratios = new float[0];
            int count = 0;
            String error = null;
            try {
                if (!EvePdfHelper.isValidPdfFile(file)) {
                    throw new IllegalStateException("This file is not a valid PDF document.");
                }
                pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
                renderer = new PdfRenderer(pfd);
                count = renderer.getPageCount();
                if (count <= 0) {
                    throw new IllegalStateException("PDF document contains no readable pages.");
                }
                ratios = new float[count];
                for (int i = 0; i < count; i++) {
                    PdfRenderer.Page page = null;
                    try {
                        page = renderer.openPage(i);
                        int w = Math.max(1, page.getWidth());
                        int h = Math.max(1, page.getHeight());
                        ratios[i] = (float) h / (float) w;
                    } finally {
                        if (page != null) {
                            page.close();
                        }
                    }
                }
            } catch (Throwable t) {
                error = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                        ? t.getMessage().trim()
                        : "Unable to render PDF document.";
                if (renderer != null) {
                    try {
                        renderer.close();
                    } catch (Throwable ignored) {
                    }
                    renderer = null;
                }
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (Throwable ignored) {
                    }
                    pfd = null;
                }
            }

            if (destroyed.get()) {
                if (renderer != null) {
                    try {
                        renderer.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (Throwable ignored) {
                    }
                }
                return;
            }

            final PdfRenderer finalRenderer = renderer;
            final ParcelFileDescriptor finalPfd = pfd;
            final int finalCount = count;
            final float[] finalRatios = ratios;
            final String finalError = error;

            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed.get()) {
                    closeRendererSafely(finalRenderer, finalPfd);
                    return;
                }
                if (finalRenderer == null || finalCount <= 0) {
                    String msg = finalError != null ? finalError : "Unable to display PDF.";
                    showErrorState("Cannot Display PDF", msg, remoteSyllabusUrl != null || remoteExamId != null
                            ? this::downloadRemoteSyllabusToPrivateCache
                            : null);
                    if (BulletinFactory.canShowBulletin(EveInAppPdfViewerFragment.this)) {
                        BulletinFactory.of(EveInAppPdfViewerFragment.this).createErrorBulletin(msg).show();
                    }
                    return;
                }
                synchronized (rendererLock) {
                    closeRendererSafely(pdfRenderer, fileDescriptor);
                    pdfRenderer = finalRenderer;
                    fileDescriptor = finalPfd;
                    pageCount = finalCount;
                    pageAspectRatios = finalRatios;
                }
                showPdfContent();
            });
        });
    }

    private void showLoadingState(@NonNull String message) {
        if (loadingContainer != null) loadingContainer.setVisibility(View.VISIBLE);
        if (loadingLabel != null) loadingLabel.setText(message);
        if (zoomContainer != null) zoomContainer.setVisibility(View.GONE);
        if (errorEmptyView != null) errorEmptyView.setVisibility(View.GONE);
        if (downloadItem != null) downloadItem.setVisibility(View.GONE);
        if (shareItem != null) shareItem.setVisibility(View.GONE);
        if (simpleActionBar != null) {
            lastSubtitleText = "Loading...";
            simpleActionBar.setSubtitle(lastSubtitleText);
        }
    }

    private void showErrorState(@NonNull String title, @NonNull String message, @Nullable Runnable onRetry) {
        if (loadingContainer != null) loadingContainer.setVisibility(View.GONE);
        if (zoomContainer != null) zoomContainer.setVisibility(View.GONE);
        if (downloadItem != null) downloadItem.setVisibility(View.GONE);
        if (shareItem != null) shareItem.setVisibility(View.GONE);
        if (simpleActionBar != null) {
            lastSubtitleText = "Unavailable";
            simpleActionBar.setSubtitle(lastSubtitleText);
        }
        if (errorEmptyView != null) {
            errorEmptyView.title.setText(title);
            errorEmptyView.subtitle.setText(message);
            if (onRetry != null) {
                errorEmptyView.button.setText("Retry", false);
                errorEmptyView.button.setVisibility(View.VISIBLE);
                errorEmptyView.button.setOnClickListener(v -> onRetry.run());
            } else {
                errorEmptyView.button.setVisibility(View.GONE);
                errorEmptyView.button.setOnClickListener(null);
            }
            errorEmptyView.showProgress(false, false);
            errorEmptyView.setVisibility(View.VISIBLE);
        }
    }

    private void showPdfContent() {
        if (loadingContainer != null) loadingContainer.setVisibility(View.GONE);
        if (errorEmptyView != null) errorEmptyView.setVisibility(View.GONE);
        if (zoomContainer != null) zoomContainer.setVisibility(View.VISIBLE);
        if (downloadItem != null) downloadItem.setVisibility(View.VISIBLE);
        if (shareItem != null) shareItem.setVisibility(View.VISIBLE);
        applyContentInsets();
        if (listView != null && listView.getAdapter() != null) {
            listView.getAdapter().notifyDataSetChanged();
            if (layoutManager != null) {
                layoutManager.scrollToPositionWithOffset(0, 0);
            }
        }
        updatePageCounterSubtitle();
    }

    private void updatePageCounterSubtitle() {
        if (simpleActionBar == null || pageCount <= 0 || layoutManager == null) {
            return;
        }
        int first = layoutManager.findFirstVisibleItemPosition();
        int current = first >= 0 ? Math.min(pageCount, first + 1) : 1;
        String base = current + " / " + pageCount;
        if (zoomScale > 1.05f) {
            base += String.format(java.util.Locale.US, " \u2022 %.1fx", zoomScale);
        }
        if (!base.equals(lastSubtitleText)) {
            lastSubtitleText = base;
            simpleActionBar.setSubtitle(base);
        }
    }

    private void triggerExplicitDownload() {
        if (savingToPublic || localPdfFile == null || !localPdfFile.exists()) {
            return;
        }
        savingToPublic = true;
        if (downloadItem != null) {
            downloadItem.setEnabled(false);
            downloadItem.setAlpha(0.55f);
        }
        EvePdfHelper.savePdfToPublicDownloadsAsync(
                this,
                localPdfFile,
                suggestedFileName,
                (ok, msg) -> {
                    savingToPublic = false;
                    if (destroyed.get()) return;
                    if (downloadItem != null) {
                        downloadItem.setEnabled(true);
                        downloadItem.setAlpha(1.0f);
                    }
                    if (!BulletinFactory.canShowBulletin(EveInAppPdfViewerFragment.this)) {
                        return;
                    }
                    if (ok) {
                        BulletinFactory.of(EveInAppPdfViewerFragment.this)
                                .createSuccessBulletin(msg != null ? msg : "Saved to Downloads/EVE")
                                .show();
                    } else {
                        BulletinFactory.of(EveInAppPdfViewerFragment.this)
                                .createErrorBulletin(msg != null ? msg : "Could not save PDF to Downloads.")
                                .show();
                    }
                });
    }

    private void triggerShare() {
        if (localPdfFile == null || !localPdfFile.exists()) {
            return;
        }
        EvePdfHelper.sharePdfFile(this, localPdfFile, displayTitle, suggestedFileName);
    }

    private void requestPageBitmap(int pageIndex, @NonNull ImageView targetView) {
        if (destroyed.get() || pageBitmapCache == null) {
            return;
        }
        targetView.setTag(Integer.valueOf(pageIndex));
        Bitmap cached = pageBitmapCache.get(pageIndex);
        if (cached != null && !cached.isRecycled()) {
            targetView.setImageBitmap(cached);
            return;
        }
        targetView.setImageDrawable(null);
        if (renderExecutor == null || renderExecutor.isShutdown()) {
            return;
        }
        renderExecutor.execute(() -> {
            if (destroyed.get()) return;
            Bitmap rendered = null;
            synchronized (rendererLock) {
                if (pdfRenderer == null || pageIndex < 0 || pageIndex >= pageCount) {
                    return;
                }
                PdfRenderer.Page page = null;
                try {
                    page = pdfRenderer.openPage(pageIndex);
                    int pageW = Math.max(1, page.getWidth());
                    int pageH = Math.max(1, page.getHeight());
                    int renderW = targetRenderWidthPx;
                    int renderH = Math.max(1, Math.round((float) renderW * (float) pageH / (float) pageW));
                    if (renderH > 3200) {
                        float clamp = 3200f / (float) renderH;
                        renderH = 3200;
                        renderW = Math.max(1, Math.round(renderW * clamp));
                    }
                    Bitmap bmp = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bmp);
                    canvas.drawColor(Color.WHITE);
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    rendered = bmp;
                } catch (Throwable ignored) {
                } finally {
                    if (page != null) {
                        try {
                            page.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            if (rendered == null) {
                return;
            }
            if (destroyed.get()) {
                rendered.recycle();
                return;
            }
            if (pageBitmapCache != null) {
                pageBitmapCache.put(pageIndex, rendered);
            }
            final Bitmap finalBitmap = rendered;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed.get() || finalBitmap.isRecycled()) {
                    return;
                }
                Object tag = targetView.getTag();
                if (tag instanceof Integer && ((Integer) tag).intValue() == pageIndex) {
                    targetView.setImageBitmap(finalBitmap);
                }
            });
        });
    }

    private void closeRendererSafely(@Nullable PdfRenderer renderer, @Nullable ParcelFileDescriptor pfd) {
        if (renderer != null) {
            try {
                renderer.close();
            } catch (Throwable ignored) {
            }
        }
        if (pfd != null) {
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onFragmentDestroy() {
        destroyed.set(true);
        cancelZoomAnimation();
        if (renderExecutor != null) {
            renderExecutor.shutdownNow();
            renderExecutor = null;
        }
        synchronized (rendererLock) {
            closeRendererSafely(pdfRenderer, fileDescriptor);
            pdfRenderer = null;
            fileDescriptor = null;
            pageCount = 0;
        }
        if (pageBitmapCache != null) {
            pageBitmapCache.evictAll();
            pageBitmapCache = null;
        }
        super.onFragmentDestroy();
    }

    private final class PdfPagesAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context ctx = parent.getContext();
            Theme.ResourcesProvider rp = getResourceProvider();

            FrameLayout card = new FrameLayout(ctx);
            RecyclerView.LayoutParams rootLp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rootLp.leftMargin = dp(8);
            rootLp.rightMargin = dp(8);
            rootLp.bottomMargin = dp(10);
            card.setLayoutParams(rootLp);
            card.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
            card.setPadding(dp(1), dp(1), dp(1), dp(1));

            ImageView pageView = new ImageView(ctx);
            pageView.setBackgroundColor(Color.WHITE);
            pageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            pageView.setAdjustViewBounds(true);
            card.addView(pageView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            card.setTag(pageView);
            return new RecyclerListView.Holder(card);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (!(holder.itemView.getTag() instanceof ImageView)) {
                return;
            }
            holder.itemView.setBackgroundColor(Theme.getColor(Theme.key_divider, getResourceProvider()));
            ImageView pageView = (ImageView) holder.itemView.getTag();
            float ratio = (position >= 0 && position < pageAspectRatios.length && pageAspectRatios[position] > 0f)
                    ? pageAspectRatios[position]
                    : 1.414f;
            int width = listView != null && listView.getWidth() > dp(18)
                    ? (listView.getWidth() - dp(18))
                    : targetRenderWidthPx;
            int expectedH = Math.max(dp(180), Math.round(width * ratio));
            ViewGroup.LayoutParams lp = pageView.getLayoutParams();
            if (lp != null && lp.height != expectedH) {
                lp.height = expectedH;
                pageView.setLayoutParams(lp);
            }
            requestPageBitmap(position, pageView);
        }

        @Override
        public int getItemCount() {
            return pageCount;
        }
    }
}
