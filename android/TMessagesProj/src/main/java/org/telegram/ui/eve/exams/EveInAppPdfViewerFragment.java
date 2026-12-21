/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import static org.telegram.messenger.AndroidUtilities.dp;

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
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StickerEmptyView;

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
    private static final float MAX_SCALE = 3.5f;
    private static final float DOUBLE_TAP_SCALE = 2.2f;
    private static final int MAX_RENDER_WIDTH_PX = 1800;

    @Nullable private File localPdfFile;
    @Nullable private final String remoteExamId;
    @Nullable private final String remoteExamName;
    @Nullable private final String remoteSyllabusUrl;
    private final String displayTitle;
    private final String suggestedFileName;

    private SizeNotifierFrameLayout rootLayout;
    private FrameLayout zoomContainer;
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
    private float panY = 0f;
    private float lastTouchX = 0f;
    private float lastTouchY = 0f;
    private boolean isDraggingZoomed = false;
    private ScaleGestureDetector scaleGestureDetector;
    private GestureDetector doubleTapDetector;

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

    private void applyContentInsets() {
        int effectiveTop = Math.max(lastTopInsetPx, AndroidUtilities.statusBarHeight);
        int barH = lastMeasuredBarHeightPx > 0
                ? lastMeasuredBarHeightPx
                : (effectiveTop + ActionBar.getCurrentActionBarHeight());
        int topContentPad = Math.max(effectiveTop + ActionBar.getCurrentActionBarHeight() + dp(12), barH + dp(10));
        if (listView != null) {
            boolean atTop = layoutManager == null || layoutManager.findFirstVisibleItemPosition() <= 0;
            listView.setClipToPadding(false);
            if (listView.getPaddingTop() != topContentPad || listView.getPaddingBottom() != lastNavInsetPx + dp(24)) {
                listView.setPadding(dp(8), topContentPad, dp(8), lastNavInsetPx + dp(24));
                if (atTop && layoutManager != null && pageCount > 0) {
                    layoutManager.scrollToPositionWithOffset(0, 0);
                }
            }
        }
        if (loadingContainer != null) {
            loadingContainer.setPadding(dp(24), topContentPad, dp(24), lastNavInsetPx + dp(24));
        }
        if (errorEmptyView != null) {
            errorEmptyView.setPadding(0, topContentPad, 0, lastNavInsetPx);
        }
    }

    @Override
    public View createView(Context context) {
        destroyed.set(false);
        setHasOwnBackground(true);
        final Theme.ResourcesProvider rp = getResourceProvider();

        int maxMemBytes = (int) Math.min(20L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 8L);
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
        targetRenderWidthPx = Math.max(480, Math.min(MAX_RENDER_WIDTH_PX, screenW - dp(24)));

        rootLayout = new SizeNotifierFrameLayout(context) {
            @Override
            public void updateColors() {
                super.updateColors();
                setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, rp));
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
                    listView.invalidate();
                }
            }
        };
        rootLayout.setClickable(true);
        rootLayout.setClipChildren(true);
        rootLayout.setClipToPadding(true);
        rootLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, rp));

        zoomContainer = new FrameLayout(context);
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

        zoomContainer.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        rootLayout.addView(zoomContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        setupZoomTouchHandling(context);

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
            lastTopInsetPx = Math.max(sys.top, AndroidUtilities.statusBarHeight);
            lastNavInsetPx = Math.max(0, sys.bottom);
            applyContentInsets();
            return WindowInsetsCompat.CONSUMED;
        });

        fragmentView = rootLayout;
        startLoadIfReady();
        return rootLayout;
    }

    private void setupZoomTouchHandling(@NonNull Context context) {
        scaleGestureDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(@NonNull ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                if (Float.isNaN(factor) || Float.isInfinite(factor)) {
                    return false;
                }
                float next = Math.max(MIN_SCALE, Math.min(MAX_SCALE, zoomScale * factor));
                if (next != zoomScale) {
                    zoomScale = next;
                    if (zoomScale <= 1.01f) {
                        zoomScale = MIN_SCALE;
                        panX = 0f;
                        panY = 0f;
                    }
                    applyZoomTransform();
                }
                return true;
            }
        });

        doubleTapDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                if (zoomScale > 1.05f) {
                    zoomScale = MIN_SCALE;
                    panX = 0f;
                    panY = 0f;
                } else {
                    zoomScale = DOUBLE_TAP_SCALE;
                }
                applyZoomTransform(true);
                return true;
            }
        });

        listView.setOnTouchListener((v, event) -> {
            doubleTapDetector.onTouchEvent(event);
            scaleGestureDetector.onTouchEvent(event);
            if (scaleGestureDetector.isInProgress()) {
                isDraggingZoomed = false;
                return true;
            }
            if (zoomScale <= 1.02f) {
                isDraggingZoomed = false;
                return false;
            }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                lastTouchX = event.getRawX();
                lastTouchY = event.getRawY();
                isDraggingZoomed = true;
            } else if (action == MotionEvent.ACTION_MOVE && isDraggingZoomed) {
                float dx = event.getRawX() - lastTouchX;
                float dy = event.getRawY() - lastTouchY;
                lastTouchX = event.getRawX();
                lastTouchY = event.getRawY();
                panX += dx;
                panY += dy;
                clampPan();
                applyZoomTransform();
                return false;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                isDraggingZoomed = false;
            }
            return false;
        });
    }

    private void clampPan() {
        if (listView == null) return;
        float maxPanX = Math.max(0f, (listView.getWidth() * (zoomScale - 1f)) / 2f);
        float maxPanY = Math.max(0f, (listView.getHeight() * (zoomScale - 1f)) / 2f);
        panX = Math.max(-maxPanX, Math.min(maxPanX, panX));
        panY = Math.max(-maxPanY, Math.min(maxPanY, panY));
    }

    private void applyZoomTransform() {
        applyZoomTransform(false);
    }

    private void applyZoomTransform(boolean animate) {
        if (listView == null) return;
        clampPan();
        if (animate) {
            listView.animate()
                    .scaleX(zoomScale)
                    .scaleY(zoomScale)
                    .translationX(panX)
                    .translationY(panY)
                    .setDuration(180L)
                    .start();
        } else {
            listView.animate().cancel();
            listView.setScaleX(zoomScale);
            listView.setScaleY(zoomScale);
            listView.setTranslationX(panX);
            listView.setTranslationY(panY);
        }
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
        if (simpleActionBar != null) simpleActionBar.setSubtitle("Loading...");
    }

    private void showErrorState(@NonNull String title, @NonNull String message, @Nullable Runnable onRetry) {
        if (loadingContainer != null) loadingContainer.setVisibility(View.GONE);
        if (zoomContainer != null) zoomContainer.setVisibility(View.GONE);
        if (downloadItem != null) downloadItem.setVisibility(View.GONE);
        if (shareItem != null) shareItem.setVisibility(View.GONE);
        if (simpleActionBar != null) simpleActionBar.setSubtitle("Unavailable");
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
        simpleActionBar.setSubtitle(current + " / " + pageCount);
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
