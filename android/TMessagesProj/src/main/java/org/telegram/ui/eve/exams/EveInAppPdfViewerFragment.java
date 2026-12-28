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
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.auth.EveAuthManager;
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
    private static final int MENU_OFFLINE_OCR = 3;
    private boolean adminOcrEnabled;
    private boolean pendingOcrReview;
    private boolean autoOcrStarted;
    private int ocrAccount;
    private long ocrGeneration;
    private String ocrSha256 = "";
    private String ocrSourceUrl = "";
    private final AtomicBoolean ocrInFlight = new AtomicBoolean(false);
    @Nullable private SimpleActionBarMenuItem ocrItem;

    private static final float MIN_SCALE = 1.0f;
    private static final float MAX_SCALE = 4.0f;
    private static final float DOUBLE_TAP_SCALE = 2.2f;
    private static final int MAX_BASE_RENDER_WIDTH_PX = 2048;
    private static final int MAX_RENDER_WIDTH_PX = 2800;
    private static final long MAX_BITMAP_PIXELS = 5_500_000L;

    @Nullable private File localPdfFile;
    @Nullable private final String remoteExamId;
    @Nullable private final String remoteExamName;
    @Nullable private final String remoteSyllabusUrl;
    @Nullable private final String expectedSha256;
    @Nullable private final String ownerScope;
    private final String displayTitle;
    private final String suggestedFileName;

    private SizeNotifierFrameLayout rootLayout;
    private FrameLayout zoomContainer;
    private View headerScrimView;
    private View headerDividerView;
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
    private int lastZoomEdgePadPx = 0;
    private boolean hasAppliedInsets = false;

    @Nullable private PdfRenderer pdfRenderer;
    @Nullable private ParcelFileDescriptor fileDescriptor;
    private final Object rendererLock = new Object();
    private ExecutorService renderExecutor;
    private int pageCount = 0;
    private float[] pageAspectRatios = new float[0];
    private int targetRenderWidthPx = 1440;

    private LruCache<String, Bitmap> pageBitmapCache;
    private final java.util.Map<Integer, java.lang.ref.WeakReference<Bitmap>> lastDisplayedBitmapByPage = new java.util.HashMap<>();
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

    /** An admin-only, digest-bound review. OCR text is never uploaded or treated as verification. */
    public static EveInAppPdfViewerFragment forAdminReviewFile(
            @NonNull File file, @NonNull String title, @NonNull String sha256, boolean pending) {
        return forAdminReviewFile(file, title, sha256, pending, "");
    }

    public static EveInAppPdfViewerFragment forAdminReviewFile(
            @NonNull File file, @NonNull String title, @NonNull String sha256, boolean pending,
            @NonNull String sourceUrl) {
        EveInAppPdfViewerFragment fragment = forCachedFile(file, title, title);
        fragment.adminOcrEnabled = true;
        fragment.ocrSourceUrl = EvePdfHelper.isAllowlistedOfficialUrl(sourceUrl) ? sourceUrl : "";
        fragment.pendingOcrReview = pending;
        fragment.ocrSha256 = sha256;
        fragment.ocrAccount = UserConfig.selectedAccount;
        fragment.ocrGeneration = EveAuthManager.getInstance().getAccountGeneration(fragment.ocrAccount);
        return fragment;
    }

    public static EveInAppPdfViewerFragment forRemoteSyllabus(
            @Nullable String examId,
            @Nullable String examName,
            @Nullable String syllabusUrl,
            @Nullable String syllabusFileName) {
        return forRemoteSyllabus(examId, examName, syllabusUrl, syllabusFileName, null, null);
    }

    public static EveInAppPdfViewerFragment forRemoteSyllabus(
            @Nullable String examId,
            @Nullable String examName,
            @Nullable String syllabusUrl,
            @Nullable String syllabusFileName,
            @Nullable String expectedSha256,
            @Nullable String ownerScope) {
        String safeTitle = !TextUtils.isEmpty(examName) ? (examName.trim() + " Syllabus") : "Syllabus PDF";
        String safeName = EvePdfHelper.resolveSyllabusDownloadFileName(examName, syllabusFileName);
        return new EveInAppPdfViewerFragment(null, examId, examName, syllabusUrl, expectedSha256, ownerScope, safeTitle, safeName);
    }

    private EveInAppPdfViewerFragment(
            @Nullable File localPdfFile,
            @Nullable String remoteExamId,
            @Nullable String remoteExamName,
            @Nullable String remoteSyllabusUrl,
            @NonNull String displayTitle,
            @NonNull String suggestedFileName) {
        this(localPdfFile, remoteExamId, remoteExamName, remoteSyllabusUrl, null, null, displayTitle, suggestedFileName);
    }

    private EveInAppPdfViewerFragment(
            @Nullable File localPdfFile,
            @Nullable String remoteExamId,
            @Nullable String remoteExamName,
            @Nullable String remoteSyllabusUrl,
            @Nullable String expectedSha256,
            @Nullable String ownerScope,
            @NonNull String displayTitle,
            @NonNull String suggestedFileName) {
        this.localPdfFile = localPdfFile;
        this.remoteExamId = remoteExamId;
        this.remoteExamName = remoteExamName;
        this.remoteSyllabusUrl = remoteSyllabusUrl;
        this.expectedSha256 = expectedSha256;
        this.ownerScope = ownerScope;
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

    private int resolveHeaderBottomPx() {
        int effectiveTop = hasAppliedInsets
                ? Math.max(0, lastTopInsetPx)
                : Math.max(lastTopInsetPx, AndroidUtilities.statusBarHeight);
        int barH = lastMeasuredBarHeightPx > 0
                ? Math.max(ActionBar.getCurrentActionBarHeight(), lastMeasuredBarHeightPx - effectiveTop)
                : ActionBar.getCurrentActionBarHeight();
        return effectiveTop + barH;
    }

    private void syncHeaderFadeHeights() {
        int headerBottomPx = resolveHeaderBottomPx();
        if (headerScrimView != null) {
            ViewGroup.LayoutParams lp = headerScrimView.getLayoutParams();
            if (lp != null && lp.height != headerBottomPx) {
                lp.height = headerBottomPx;
                headerScrimView.setLayoutParams(lp);
            }
        }
        if (headerDividerView != null) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) headerDividerView.getLayoutParams();
            int targetTop = Math.max(0, headerBottomPx - 1);
            if (lp != null && lp.topMargin != targetTop) {
                lp.topMargin = targetTop;
                headerDividerView.setLayoutParams(lp);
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

    private void setViewTopMargin(@Nullable View v, int topMarginPx) {
        if (v == null || !(v.getLayoutParams() instanceof FrameLayout.LayoutParams)) {
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
        if (lp.topMargin != topMarginPx) {
            lp.topMargin = topMarginPx;
            v.setLayoutParams(lp);
        }
    }

    private void applyContentInsets() {
        int headerBottomPx = resolveHeaderBottomPx();
        int bottomContentPad = lastNavInsetPx + dp(24);
        // Hard clip PDF viewport & overlays below SimpleActionBar so zoomed pages/borders never bleed behind title
        setViewTopMargin(zoomContainer, headerBottomPx);
        setViewTopMargin(loadingContainer, headerBottomPx);
        setViewTopMargin(errorEmptyView, headerBottomPx);
        if (listView != null) {
            listView.setClipToPadding(false);
            int targetTopPad = dp(10) + lastZoomEdgePadPx;
            int targetBottomPad = bottomContentPad + lastZoomEdgePadPx;
            if (listView.getPaddingLeft() != 0
                    || listView.getPaddingRight() != 0
                    || listView.getPaddingTop() != targetTopPad
                    || listView.getPaddingBottom() != targetBottomPad) {
                listView.setPadding(0, targetTopPad, 0, targetBottomPad);
            }
        }
        if (loadingContainer != null) {
            loadingContainer.setPadding(dp(24), dp(24), dp(24), bottomContentPad);
        }
        if (errorEmptyView != null) {
            errorEmptyView.setPadding(0, dp(16), 0, lastNavInsetPx);
        }
        syncHeaderFadeHeights();
    }

    private void syncZoomEdgePaddingForScale(float scale) {
        if (listView == null || zoomContainer == null) {
            return;
        }
        int containerH = zoomContainer.getHeight();
        if (containerH <= 0) {
            return;
        }
        int nextEdgePad = scale <= 1.01f
                ? 0
                : Math.round((containerH * (1f - 1f / scale)) / 2f);
        if (nextEdgePad == lastZoomEdgePadPx) {
            return;
        }
        int deltaPad = nextEdgePad - lastZoomEdgePadPx;
        lastZoomEdgePadPx = nextEdgePad;
        int bottomContentPad = lastNavInsetPx + dp(24);
        listView.setPadding(0, dp(10) + nextEdgePad, 0, bottomContentPad + nextEdgePad);
        if (deltaPad != 0 && pageCount > 0) {
            listView.scrollBy(0, deltaPad);
        }
    }

    @Override
    public View createView(Context context) {
        destroyed.set(false);
        setHasOwnBackground(true);
        final Theme.ResourcesProvider rp = getResourceProvider();

        int maxMemBytes = (int) Math.min(40L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 6L);
        pageBitmapCache = new LruCache<String, Bitmap>(Math.max(8 * 1024 * 1024, maxMemBytes)) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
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
                if (headerScrimView != null) {
                    headerScrimView.setBackgroundColor(bg);
                }
                if (headerDividerView != null) {
                    headerDividerView.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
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
                    lastDisplayedBitmapByPage.clear();
                    if (listView.getAdapter() != null) {
                        listView.post(() -> {
                            if (!destroyed.get() && listView != null && listView.getAdapter() != null) {
                                listView.getAdapter().notifyDataSetChanged();
                            }
                        });
                    }
                }
            }
            if (newH > 0 && zoomScale > 1.01f) {
                syncZoomEdgePaddingForScale(zoomScale);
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

        // Solid theme-matched header backdrop + crisp hairline divider separating PDF pages from title/counter
        headerScrimView = new View(context);
        headerScrimView.setClickable(true);
        headerScrimView.setBackgroundColor(initialBg);
        rootLayout.addView(headerScrimView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.TOP));

        headerDividerView = new View(context);
        headerDividerView.setClickable(false);
        headerDividerView.setBackgroundColor(Theme.getColor(Theme.key_divider, rp));
        rootLayout.addView(headerDividerView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 1, Gravity.TOP));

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
            if (adminOcrEnabled) {
                ocrItem = menu.addItem(MENU_OFFLINE_OCR, org.telegram.messenger.R.drawable.msg_search, rp);
                ocrItem.setContentDescription("Read page text offline");
                ocrItem.setVisibility(View.GONE);
            }

            simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
                @Override
                public void onItemClick(int id) {
                    if (id == -1) {
                        finishFragment();
                    } else if (id == MENU_DOWNLOAD) {
                        triggerExplicitDownload();
                    } else if (id == MENU_SHARE) {
                        triggerShare();
                    } else if (id == MENU_OFFLINE_OCR) {
                        readOfflinePageText();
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
        return Math.max(1080, Math.min(MAX_BASE_RENDER_WIDTH_PX, Math.round(viewWidthPx * 1.8f)));
    }

    private int computeActiveRenderWidthPx() {
        int baseW = targetRenderWidthPx;
        if (zoomScale < 1.5f) {
            return baseW;
        }
        int viewW = lastListWidthPx > 0 ? lastListWidthPx : baseW;
        int zoomW = Math.round(viewW * Math.min(2.6f, zoomScale));
        // Round to 256px buckets so tiny pinch tweaks reuse cached bitmaps instead of thrashing renderer
        int bucketed = ((zoomW + 127) / 256) * 256;
        return Math.max(baseW, Math.min(MAX_RENDER_WIDTH_PX, bucketed));
    }

    private void upgradeVisiblePagesResolution() {
        if (destroyed.get() || listView == null || layoutManager == null || pageCount <= 0) {
            return;
        }
        int desiredW = computeActiveRenderWidthPx();
        int first = Math.max(0, layoutManager.findFirstVisibleItemPosition());
        int last = Math.min(pageCount - 1, layoutManager.findLastVisibleItemPosition());
        for (int pos = first; pos <= last; pos++) {
            RecyclerView.ViewHolder vh = listView.findViewHolderForAdapterPosition(pos);
            if (vh != null && vh.itemView.getTag() instanceof ImageView) {
                requestPageBitmap(pos, (ImageView) vh.itemView.getTag(), desiredW);
            }
        }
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
                syncZoomEdgePaddingForScale(zoomScale);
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
                    animateZoomTo(MIN_SCALE, 0f, zoomContainer != null ? zoomContainer.getHeight() / 2f : 0f);
                } else {
                    updatePageCounterSubtitle();
                    upgradeVisiblePagesResolution();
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
                    animateZoomTo(MIN_SCALE, 0f, zoomContainer.getHeight() / 2f);
                } else {
                    float centerX = zoomContainer.getWidth() / 2f;
                    float targetPanX = clampPanX((centerX - e.getX()) * (DOUBLE_TAP_SCALE - 1f), DOUBLE_TAP_SCALE);
                    animateZoomTo(DOUBLE_TAP_SCALE, targetPanX, e.getY());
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

    private void animateZoomTo(float targetScale, float targetPanX, float anchorY) {
        if (listView == null || zoomContainer == null) return;
        cancelZoomAnimation();
        final float startScale = zoomScale;
        final float startPanX = panX;
        final float endScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, targetScale));
        final float endPanX = clampPanX(targetPanX, endScale);
        final float centerY = zoomContainer.getHeight() / 2f;
        final float[] prevScaleRef = new float[] { startScale };

        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(220L);
        animator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        animator.addUpdateListener(anim -> {
            if (destroyed.get() || listView == null) return;
            float t = (float) anim.getAnimatedValue();
            float prevScale = prevScaleRef[0];
            zoomScale = startScale + (endScale - startScale) * t;
            panX = startPanX + (endPanX - startPanX) * t;
            syncZoomEdgePaddingForScale(zoomScale);
            if (prevScale > 0f && zoomScale > 0f && Math.abs(zoomScale - prevScale) > 0.0005f) {
                float ratio = zoomScale / prevScale;
                int scrollDy = Math.round(((anchorY - centerY) * (ratio - 1f)) / zoomScale);
                if (scrollDy != 0) {
                    listView.scrollBy(0, scrollDy);
                }
            }
            prevScaleRef[0] = zoomScale;
            applyZoomTransformImmediate();
        });
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (!destroyed.get()) {
                    zoomScale = endScale;
                    panX = endPanX;
                    syncZoomEdgePaddingForScale(zoomScale);
                    applyZoomTransformImmediate();
                    updatePageCounterSubtitle();
                    upgradeVisiblePagesResolution();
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
        EvePdfHelper.runOnPdfIoExecutor(() -> {
            File file = null;
            String error = null;
            try {
                file = EvePdfHelper.fetchAndValidateSyllabusToCache(
                        appCtx, remoteExamId, remoteExamName, remoteSyllabusUrl, suggestedFileName, expectedSha256, ownerScope);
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
        }, () -> {
            // R15: Guarantee terminal state if executor rejects submission so spinner never sticks forever.
            downloadInFlight.set(false);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed.get()) return;
                String msg = "PDF download queue is busy. Tap Retry in a moment.";
                showErrorState("Couldn't Open PDF", msg, this::downloadRemoteSyllabusToPrivateCache);
                if (BulletinFactory.canShowBulletin(EveInAppPdfViewerFragment.this)) {
                    BulletinFactory.of(EveInAppPdfViewerFragment.this).createErrorBulletin(msg).show();
                }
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
                String expSha = expectedSha256 != null ? expectedSha256.trim().toLowerCase(java.util.Locale.US) : "";
                if (expSha.length() == 64 && !EvePdfHelper.matchesFileSha256(file, expSha)) {
                    throw new IllegalStateException("Syllabus PDF integrity check failed (SHA-256 mismatch).");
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
        if (shareItem != null) shareItem.setVisibility(pendingOcrReview ? View.GONE : View.VISIBLE);
        if (downloadItem != null && pendingOcrReview) downloadItem.setVisibility(View.GONE);
        if (ocrItem != null) ocrItem.setVisibility(View.VISIBLE);
        applyContentInsets();
        if (listView != null && listView.getAdapter() != null) {
            listView.getAdapter().notifyDataSetChanged();
            if (layoutManager != null) {
                layoutManager.scrollToPositionWithOffset(0, 0);
            }
        }
        updatePageCounterSubtitle();
        if (pendingOcrReview && !autoOcrStarted) {
            autoOcrStarted = true;
            readOfflinePageText(true);
        }
    }

    private boolean ocrScopeIsCurrent() {
        return !destroyed.get() && ocrAccount == UserConfig.selectedAccount &&
                ocrGeneration == EveAuthManager.getInstance().getAccountGeneration(ocrAccount);
    }

    private void readOfflinePageText() { readOfflinePageText(false); }

    private void readOfflinePageText(boolean initialScan) {
        final File file = localPdfFile;
        if (!adminOcrEnabled || file == null || !ocrScopeIsCurrent() || !ocrInFlight.compareAndSet(false, true)) return;
        final int page = initialScan || layoutManager == null ? 1 : Math.max(1, layoutManager.findFirstVisibleItemPosition() + 1);
        final int available = pageCount;
        EvePdfHelper.runOnPdfIoExecutor(() -> {
            String message;
            try {
                EvePdfOcr.Progress progress = number -> AndroidUtilities.runOnUIThread(() -> {
                    if (ocrScopeIsCurrent() && simpleActionBar != null) simpleActionBar.setSubtitle("Reading page " + number + " offline…");
                });
                java.util.List<EvePdfOcr.Page> pages = new java.util.ArrayList<>(EvePdfOcr.read(file, ocrSha256, page,
                        initialScan ? Math.min(4, available) : 1, () -> !ocrScopeIsCurrent(), progress));
                if (initialScan && available > 4 && ocrScopeIsCurrent()) {
                    pages.addAll(EvePdfOcr.read(file, ocrSha256, 5, Math.min(4, available - 4),
                            () -> !ocrScopeIsCurrent(), progress));
                }
                // Prefer exam-pattern pages for an automatic scan; the user can
                // inspect other physical pages with the existing page viewer.
                java.util.List<EvePdfOcr.Page> patternPages = new java.util.ArrayList<>();
                if (initialScan) {
                    for (EvePdfOcr.Page p : pages) {
                        StringBuilder content = new StringBuilder();
                        for (EvePdfOcr.Block block : p.blocks) content.append(block.text).append(' ');
                        String lowered = content.toString().toLowerCase(java.util.Locale.ROOT);
                        if (lowered.contains("syllabus") || lowered.contains("पाठ्यक्रम") ||
                                lowered.contains("लिखित परीक्षा") || lowered.contains("written examination")) patternPages.add(p);
                    }
                }
                if (!patternPages.isEmpty()) pages = patternPages;
                StringBuilder text = new StringBuilder();
                for (EvePdfOcr.Page p : pages) {
                    text.append("Page ").append(p.physicalPage).append("\n");
                    for (EvePdfOcr.Block block : p.blocks) {
                        if (text.length() > 22000) break;
                        // Preserve coordinate evidence; never infer table columns solely from OCR reading order.
                        text.append('[').append(block.bounds.left).append(',').append(block.bounds.top)
                                .append("] ").append(block.text).append("\n");
                    }
                }
                message = text.length() > 10 ? text.toString() :
                        "No supported Latin or Devanagari text was recognized. Review the rendered page.";
            } catch (Exception | OutOfMemoryError e) {
                message = "Offline text recognition could not finish. Retry on this page.";
            }
            final String resultText = message;
            AndroidUtilities.runOnUIThread(() -> {
                ocrInFlight.set(false);
                if (!ocrScopeIsCurrent() || getParentActivity() == null) return;
                updatePageCounterSubtitle();
                AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
                builder.setTitle("Offline OCR — review only");
                builder.setMessage("Recognized text is not official verification. Review the original PDF, especially tables and figures.\n"
                        + (ocrSourceUrl.isEmpty() ? "" : "Source: " + ocrSourceUrl + "\n")
                        + "SHA-256: " + ocrSha256 + "\n\n" + resultText);
                builder.setPositiveButton("OK", null);
                showDialog(builder.create());
            });
        }, () -> AndroidUtilities.runOnUIThread(() -> {
            ocrInFlight.set(false);
            if (ocrScopeIsCurrent() && BulletinFactory.canShowBulletin(this)) {
                BulletinFactory.of(this).createErrorBulletin("OCR is busy. Tap the search icon to retry.").show();
            }
        }));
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
        requestPageBitmap(pageIndex, targetView, computeActiveRenderWidthPx());
    }

    private void requestPageBitmap(int pageIndex, @NonNull ImageView targetView, int requestedRenderW) {
        if (destroyed.get() || pageBitmapCache == null) {
            return;
        }
        final int clampedReqW = Math.max(640, Math.min(MAX_RENDER_WIDTH_PX, requestedRenderW));
        final String cacheKey = pageIndex + "@" + clampedReqW;
        targetView.setTag(Integer.valueOf(pageIndex));
        Bitmap cached = pageBitmapCache.get(cacheKey);
        if (cached != null && !cached.isRecycled()) {
            lastDisplayedBitmapByPage.put(pageIndex, new java.lang.ref.WeakReference<>(cached));
            targetView.setImageBitmap(cached);
            return;
        }
        // Keep previous crisp/base bitmap visible while higher-DPI zoom bitmap renders (zero flicker)
        java.lang.ref.WeakReference<Bitmap> fallbackRef = lastDisplayedBitmapByPage.get(pageIndex);
        Bitmap fallback = fallbackRef != null ? fallbackRef.get() : null;
        if (fallback != null && !fallback.isRecycled()) {
            targetView.setImageBitmap(fallback);
        } else {
            targetView.setImageDrawable(null);
        }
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
                    int renderW = clampedReqW;
                    int renderH = Math.max(1, Math.round((float) renderW * (float) pageH / (float) pageW));
                    long pixels = (long) renderW * (long) renderH;
                    if (pixels > MAX_BITMAP_PIXELS) {
                        double clamp = Math.sqrt((double) MAX_BITMAP_PIXELS / (double) pixels);
                        renderW = Math.max(1, (int) Math.floor(renderW * clamp));
                        renderH = Math.max(1, (int) Math.floor(renderH * clamp));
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
                pageBitmapCache.put(cacheKey, rendered);
            }
            final Bitmap finalBitmap = rendered;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed.get() || finalBitmap.isRecycled()) {
                    return;
                }
                lastDisplayedBitmapByPage.put(pageIndex, new java.lang.ref.WeakReference<>(finalBitmap));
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
        lastDisplayedBitmapByPage.clear();
        if (pendingOcrReview && localPdfFile != null) {
            final File temporary = localPdfFile;
            EvePdfHelper.runOnPdfIoExecutor(() -> temporary.delete());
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
