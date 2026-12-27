/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.eve.exams.EvePdfHelper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/**
 * Telegram-native BottomSheet hosting an in-app Chromium WebView for capturing real official
 * Notification/Vigyapti/Syllabus PDFs directly on the admin's Indian IP with JS, DOM storage,
 * and portal cookies. Strictly cancels SSL errors (Play Store compliant).
 */
public class EveOfficialPortalWebViewSheet extends BottomSheet {

    public static final int MAX_CAPTURE_PDF_BYTES = 15 * 1024 * 1024;
    public static final String CAPTURE_METHOD_WEBVIEW = "webview_capture";
    private static final String CHROME_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 25_000;
    private static final int MAX_REDIRECTS = 5;
    private static final Pattern CONTENT_DISPOSITION_UTF8 = Pattern.compile(
            "filename\\*\\s*=\\s*UTF-8''([^;\\r\\n]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTENT_DISPOSITION_BASIC = Pattern.compile(
            "filename\\s*=\\s*\"?([^\";\\r\\n]+)\"?", Pattern.CASE_INSENSITIVE);

    public interface PdfCaptureListener {
        void onPdfCaptured(
                @NonNull byte[] pdfBytes,
                @NonNull String fileName,
                @NonNull String sourceUrl,
                @NonNull String captureMethod);

        void onCaptureError(@NonNull String failureReason, @NonNull String message);
    }

    private final PdfCaptureListener listener;
    private final Theme.ResourcesProvider rp;
    private final AtomicBoolean fetchingPdf = new AtomicBoolean(false);

    private WebView webView;
    private TextView hostView;
    private TextView urlView;
    private LinearLayout bannerLayout;
    private RadialProgressView bannerSpinner;
    private TextView bannerTextView;
    private TextView bannerChromeBtn;

    private String currentUrl;
    private String initialTitle;
    private boolean sheetDismissed = false;

    @SuppressLint("SetJavaScriptEnabled")
    public EveOfficialPortalWebViewSheet(
            @NonNull BaseFragment parentFragment,
            @NonNull String initialUrl,
            @Nullable String titleHint,
            @NonNull PdfCaptureListener listener) {
        super(parentFragment.getContext(), false, parentFragment.getResourceProvider());
        this.listener = listener;
        this.rp = parentFragment.getResourceProvider();
        this.currentUrl = initialUrl != null ? initialUrl.trim() : "";
        this.initialTitle = titleHint != null ? titleHint.trim() : "";

        setCanDismissWithSwipe(false);
        Context context = getContext();

        int bg = Theme.getColor(Theme.key_dialogBackground, rp);
        int black = Theme.getColor(Theme.key_dialogTextBlack, rp);
        int gray = Theme.getColor(Theme.key_dialogTextGray3, rp);
        int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp);
        int divider = Theme.getColor(Theme.key_divider, rp);
        int selector = Theme.getColor(Theme.key_listSelector, rp);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        int targetHeight = Math.max(dp(420), Math.round(AndroidUtilities.displaySize.y * 0.88f));
        root.setLayoutParams(new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, targetHeight));

        View dragHandle = new View(context);
        dragHandle.setBackground(Theme.createRoundRectDrawable(dp(2), Theme.multAlpha(gray, 0.35f)));
        root.addView(dragHandle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 8, 0, 4));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(4), dp(8), dp(6));

        ImageView backBtn = new ImageView(context);
        backBtn.setScaleType(ImageView.ScaleType.CENTER);
        backBtn.setImageResource(R.drawable.ic_ab_back);
        backBtn.setColorFilter(new PorterDuffColorFilter(black, PorterDuff.Mode.SRC_IN));
        backBtn.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
        backBtn.setContentDescription("Back");
        backBtn.setOnClickListener(v -> {
            if (webView != null && webView.canGoBack()) {
                webView.goBack();
            } else {
                dismiss();
            }
        });
        header.addView(backBtn, LayoutHelper.createLinear(38, 38, 0, 0, 4, 0));

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        hostView = new TextView(context);
        hostView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        hostView.setTypeface(AndroidUtilities.bold());
        hostView.setTextColor(black);
        hostView.setSingleLine(true);
        hostView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(hostView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        urlView = new TextView(context);
        urlView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        urlView.setTextColor(gray);
        urlView.setSingleLine(true);
        urlView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        titleCol.addView(urlView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        header.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 2, 0, 6, 0));

        ImageView reloadBtn = new ImageView(context);
        reloadBtn.setScaleType(ImageView.ScaleType.CENTER);
        reloadBtn.setImageResource(R.drawable.msg_retry);
        reloadBtn.setColorFilter(new PorterDuffColorFilter(black, PorterDuff.Mode.SRC_IN));
        reloadBtn.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
        reloadBtn.setContentDescription("Reload");
        reloadBtn.setOnClickListener(v -> {
            if (webView != null) {
                hideBanner();
                webView.reload();
            }
        });
        header.addView(reloadBtn, LayoutHelper.createLinear(36, 36, 0, 0, 4, 0));

        TextView chromeBtn = new TextView(context);
        chromeBtn.setText("Open in Chrome");
        chromeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        chromeBtn.setTypeface(AndroidUtilities.bold());
        chromeBtn.setTextColor(blue);
        chromeBtn.setPadding(dp(9), dp(6), dp(9), dp(6));
        chromeBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(
                dp(8), Theme.multAlpha(blue, 0.12f), Theme.multAlpha(blue, 0.22f)));
        chromeBtn.setOnClickListener(v -> openCurrentUrlInBrowser());
        header.addView(chromeBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 4, 0));

        ImageView closeBtn = new ImageView(context);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER);
        closeBtn.setImageResource(R.drawable.msg_close);
        closeBtn.setColorFilter(new PorterDuffColorFilter(gray, PorterDuff.Mode.SRC_IN));
        closeBtn.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_CIRCLE_20DP));
        closeBtn.setContentDescription("Close");
        closeBtn.setOnClickListener(v -> dismiss());
        header.addView(closeBtn, LayoutHelper.createLinear(34, 34));

        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        View dividerView = new View(context);
        dividerView.setBackgroundColor(divider);
        root.addView(dividerView, new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, Math.max(1, dp(0.6f))));

        bannerLayout = new LinearLayout(context);
        bannerLayout.setOrientation(LinearLayout.HORIZONTAL);
        bannerLayout.setGravity(Gravity.CENTER_VERTICAL);
        bannerLayout.setPadding(dp(12), dp(8), dp(12), dp(8));
        bannerLayout.setVisibility(View.GONE);

        bannerSpinner = new RadialProgressView(context);
        bannerSpinner.setSize(dp(18));
        bannerSpinner.setProgressColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        bannerLayout.addView(bannerSpinner, LayoutHelper.createLinear(20, 20, 0, 0, 8, 0));

        bannerTextView = new TextView(context);
        bannerTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        bannerTextView.setTextColor(black);
        bannerLayout.addView(bannerTextView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        bannerChromeBtn = new TextView(context);
        bannerChromeBtn.setText("Chrome");
        bannerChromeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        bannerChromeBtn.setTypeface(AndroidUtilities.bold());
        bannerChromeBtn.setTextColor(blue);
        bannerChromeBtn.setPadding(dp(8), dp(4), dp(4), dp(4));
        bannerChromeBtn.setVisibility(View.GONE);
        bannerChromeBtn.setOnClickListener(v -> openCurrentUrlInBrowser());
        bannerLayout.addView(bannerChromeBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        root.addView(bannerLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        FrameLayout webContainer = new FrameLayout(context);
        root.addView(webContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        updateHeaderUrl(currentUrl);
        initWebView(context, webContainer);
        setCustomView(root);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initWebView(@NonNull Context context, @NonNull FrameLayout webContainer) {
        try {
            webView = new WebView(context);
            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setLoadWithOverviewMode(true);
            settings.setUseWideViewPort(true);
            settings.setBuiltInZoomControls(true);
            settings.setDisplayZoomControls(false);
            settings.setSupportMultipleWindows(false);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setUserAgentString(CHROME_USER_AGENT);

            CookieManager cookieManager = CookieManager.getInstance();
            cookieManager.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cookieManager.setAcceptThirdPartyCookies(webView, true);
            }

            webView.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageStarted(WebView view, String url, Bitmap favicon) {
                    if (sheetDismissed) return;
                    currentUrl = url != null ? url : currentUrl;
                    updateHeaderUrl(currentUrl);
                    if (!fetchingPdf.get()) {
                        showLoadingBanner("Loading official portal...");
                    }
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    if (sheetDismissed) return;
                    if (url != null && !url.isEmpty()) {
                        currentUrl = url;
                    }
                    updateHeaderUrl(currentUrl);
                    if (!fetchingPdf.get()) {
                        hideBanner();
                    }
                }

                @Override
                public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                    // Play Store security rule: strictly cancel SSL errors and never bypass.
                    handler.cancel();
                    if (sheetDismissed) return;
                    showWarningBanner(
                            "Portal SSL certificate error \u2014 open in Chrome & upload manually.",
                            true);
                }

                @Override
                public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                    if (sheetDismissed || request == null || !request.isForMainFrame()) {
                        return;
                    }
                    showWarningBanner(
                            "Could not load this page inside app \u2014 tap Open in Chrome or reload.",
                            true);
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    if (request == null || request.getUrl() == null) {
                        return false;
                    }
                    return handleNavigationUrl(request.getUrl().toString());
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, String url) {
                    return handleNavigationUrl(url);
                }
            });

            webView.setDownloadListener(new DownloadListener() {
                @Override
                public void onDownloadStart(
                        String url,
                        String userAgent,
                        String contentDisposition,
                        String mimetype,
                        long contentLength) {
                    if (sheetDismissed) return;
                    if (url == null || url.trim().isEmpty()) {
                        showWarningBanner("Download link could not be read \u2014 tap Open in Chrome.", true);
                        return;
                    }
                    String trimmed = url.trim();
                    String lower = trimmed.toLowerCase(Locale.US);
                    if (lower.startsWith("blob:") || lower.startsWith("data:")) {
                        showWarningBanner(
                                "This portal used a browser-only blob download \u2014 tap Open in Chrome & pick the downloaded PDF.",
                                true);
                        return;
                    }
                    if (contentLength > MAX_CAPTURE_PDF_BYTES) {
                        String msg = "PDF exceeds 15 MB limit.";
                        showWarningBanner(msg, false);
                        listener.onCaptureError("too_large", msg);
                        return;
                    }
                    String ua = !TextUtils.isEmpty(userAgent) ? userAgent : CHROME_USER_AGENT;
                    startBackgroundPdfFetch(trimmed, currentUrl, ua, contentDisposition);
                }
            });

            webContainer.addView(webView, new FrameLayout.LayoutParams(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            if (isHttpOrHttps(currentUrl)) {
                webView.loadUrl(currentUrl);
            } else {
                showWarningBanner("No valid official portal URL available \u2014 paste URL or pick PDF manually.", false);
            }
        } catch (Throwable t) {
            showWarningBanner("Android WebView is unavailable on this device \u2014 tap Open in Chrome.", true);
        }
    }

    private boolean handleNavigationUrl(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return false;
        }
        String trimmed = rawUrl.trim();
        if (!isHttpOrHttps(trimmed)) {
            return true;
        }
        if (looksLikeDirectPdfUrl(trimmed)) {
            startBackgroundPdfFetch(trimmed, currentUrl, CHROME_USER_AGENT, null);
            return true;
        }
        return false;
    }

    private void startBackgroundPdfFetch(
            @NonNull String pdfUrl,
            @Nullable String refererUrl,
            @NonNull String userAgent,
            @Nullable String contentDisposition) {
        if (!fetchingPdf.compareAndSet(false, true)) {
            return;
        }
        showLoadingBanner("Capturing official PDF (max 15 MB)...");
        // R9/R10: Isolate up to 15 MB cookie-authenticated PDF downloads from Telegram's shared Utilities.globalQueue.
        EveAdminRepository.getInstance().runDownloadTask(() -> {
            FetchOutcome outcome = fetchPdfWithCookies(pdfUrl, refererUrl, userAgent, contentDisposition);
            AndroidUtilities.runOnUIThread(() -> {
                fetchingPdf.set(false);
                if (sheetDismissed) {
                    return;
                }
                if (outcome.ok && outcome.bytes != null) {
                    dismiss();
                    listener.onPdfCaptured(
                            outcome.bytes,
                            outcome.fileName,
                            outcome.finalUrl,
                            CAPTURE_METHOD_WEBVIEW);
                } else {
                    showWarningBanner(outcome.errorMessage, true);
                    listener.onCaptureError(outcome.failureReason, outcome.errorMessage);
                }
            });
        }, () -> {
            // R15: Guarantee terminal state if download executor rejects submission so retry stays unlocked.
            fetchingPdf.set(false);
            if (!sheetDismissed) {
                String msg = "Download queue is busy — tap the PDF link again to retry.";
                showWarningBanner(msg, true);
                listener.onCaptureError("queue_saturated", msg);
            }
        });
    }

    @NonNull
    private static FetchOutcome fetchPdfWithCookies(
            @NonNull String startUrl,
            @Nullable String refererUrl,
            @NonNull String userAgent,
            @Nullable String initialContentDisposition) {
        String activeUrl = startUrl;
        String activeReferer = refererUrl != null ? refererUrl : "";
        String disposition = initialContentDisposition;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (!isHttpOrHttps(activeUrl)) {
                return FetchOutcome.fail("non_pdf_html", "Portal redirected to an unsupported link \u2014 open in Chrome.");
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(activeUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Accept", "application/pdf,application/octet-stream;q=0.9,*/*;q=0.8");
                if (!activeReferer.isEmpty()) {
                    conn.setRequestProperty("Referer", activeReferer);
                }
                String cookies = null;
                try {
                    cookies = CookieManager.getInstance().getCookie(activeUrl);
                } catch (Throwable ignored) {
                }
                if (cookies != null && !cookies.trim().isEmpty()) {
                    conn.setRequestProperty("Cookie", cookies);
                }
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        return FetchOutcome.fail("network_error", "Portal returned an empty redirect.");
                    }
                    String nextUrl = new URL(new URL(activeUrl), loc.trim()).toString();
                    activeReferer = activeUrl;
                    activeUrl = nextUrl;
                    continue;
                }
                if (code == 401 || code == 403 || code == 406 || code == 429) {
                    return FetchOutcome.fail("http_403_waf",
                            "Official portal blocked fetch (" + code + ") \u2014 open in Chrome & pick PDF manually.");
                }
                if (code == 404 || code == 410) {
                    return FetchOutcome.fail("http_404",
                            "Official PDF link returned 404 \u2014 pick a valid link on the portal.");
                }
                if (code >= 500) {
                    return FetchOutcome.fail("http_5xx",
                            "Official portal returned server error HTTP " + code + " \u2014 retry or open in Chrome.");
                }
                if (code < 200 || code >= 300) {
                    return FetchOutcome.fail("network_error",
                            "Could not download PDF (HTTP " + code + ").");
                }
                long contentLen = parseContentLength(conn.getHeaderField("Content-Length"));
                if (contentLen > MAX_CAPTURE_PDF_BYTES) {
                    return FetchOutcome.fail("too_large", "PDF exceeds 15 MB limit.");
                }
                String headerDisp = conn.getHeaderField("Content-Disposition");
                if (headerDisp != null && !headerDisp.trim().isEmpty()) {
                    disposition = headerDisp;
                }
                String contentType = conn.getContentType() != null
                        ? conn.getContentType().toLowerCase(Locale.US)
                        : "";
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (InputStream is = conn.getInputStream()) {
                    byte[] buf = new byte[8192];
                    int read;
                    int total = 0;
                    while ((read = is.read(buf)) >= 0) {
                        total += read;
                        if (total > MAX_CAPTURE_PDF_BYTES) {
                            return FetchOutcome.fail("too_large", "PDF exceeds 15 MB limit.");
                        }
                        baos.write(buf, 0, read);
                    }
                }
                byte[] bytes = baos.toByteArray();
                if (!EvePdfHelper.hasPdfMagicBytes(bytes)) {
                    if (contentType.contains("html")) {
                        return FetchOutcome.fail("non_pdf_html",
                                "Link opened a web page instead of a PDF \u2014 tap Open in Chrome if needed.");
                    }
                    return FetchOutcome.fail("invalid_pdf_magic",
                            "Downloaded file is not a valid PDF (%PDF- header missing).");
                }
                String fileName = resolveSafePdfFileName(disposition, activeUrl);
                return FetchOutcome.success(bytes, fileName, activeUrl);
            } catch (SSLException e) {
                return FetchOutcome.fail("ssl_error",
                        "Portal SSL certificate error \u2014 open in Chrome & upload manually.");
            } catch (SocketTimeoutException e) {
                return FetchOutcome.fail("timeout",
                        "Portal timed out while fetching PDF \u2014 retry or open in Chrome.");
            } catch (IOException e) {
                return FetchOutcome.fail("network_error",
                        "Network error while downloading PDF \u2014 retry or open in Chrome.");
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return FetchOutcome.fail("network_error", "Too many redirects from official portal.");
    }

    private void updateHeaderUrl(@Nullable String rawUrl) {
        if (hostView == null || urlView == null) return;
        String url = rawUrl != null ? rawUrl.trim() : "";
        String host = "";
        if (!url.isEmpty()) {
            try {
                Uri uri = Uri.parse(url);
                host = uri.getHost() != null ? uri.getHost() : "";
            } catch (Throwable ignored) {
            }
        }
        if (!host.isEmpty()) {
            hostView.setText(host);
        } else if (!initialTitle.isEmpty()) {
            hostView.setText(initialTitle);
        } else {
            hostView.setText("Official Portal");
        }
        urlView.setText(url.isEmpty() ? "Tap a PDF link to capture automatically" : url);
    }

    private void showLoadingBanner(@NonNull String message) {
        if (bannerLayout == null || bannerTextView == null) return;
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        bannerLayout.setBackgroundColor(Theme.multAlpha(accent, 0.10f));
        if (bannerSpinner != null) bannerSpinner.setVisibility(View.VISIBLE);
        if (bannerChromeBtn != null) bannerChromeBtn.setVisibility(View.GONE);
        bannerTextView.setText(message);
        bannerTextView.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        bannerLayout.setVisibility(View.VISIBLE);
    }

    private void showWarningBanner(@NonNull String message, boolean showChromeButton) {
        if (bannerLayout == null || bannerTextView == null) return;
        int warn = Theme.getColor(Theme.key_color_orange, rp);
        bannerLayout.setBackgroundColor(Theme.multAlpha(warn, 0.14f));
        if (bannerSpinner != null) bannerSpinner.setVisibility(View.GONE);
        if (bannerChromeBtn != null) {
            bannerChromeBtn.setVisibility(showChromeButton ? View.VISIBLE : View.GONE);
        }
        bannerTextView.setText(message);
        bannerTextView.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        bannerLayout.setVisibility(View.VISIBLE);
    }

    private void hideBanner() {
        if (bannerLayout != null) {
            bannerLayout.setVisibility(View.GONE);
        }
    }

    private void openCurrentUrlInBrowser() {
        if (!isHttpOrHttps(currentUrl)) {
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(intent);
        } catch (ActivityNotFoundException ignored) {
            showWarningBanner("No external browser found on this device.", false);
        }
    }

    @Override
    public void dismiss() {
        sheetDismissed = true;
        destroyWebViewSafely();
        super.dismiss();
    }

    @Override
    public void onDetachedFromWindow() {
        sheetDismissed = true;
        destroyWebViewSafely();
        super.onDetachedFromWindow();
    }

    private void destroyWebViewSafely() {
        if (webView == null) {
            return;
        }
        try {
            webView.stopLoading();
            webView.setDownloadListener(null);
            webView.loadUrl("about:blank");
            webView.removeAllViews();
            webView.destroy();
        } catch (Throwable ignored) {
        }
        webView = null;
    }

    private static boolean isHttpOrHttps(@Nullable String rawUrl) {
        if (rawUrl == null) return false;
        String lower = rawUrl.trim().toLowerCase(Locale.US);
        return lower.startsWith("https://") || lower.startsWith("http://");
    }

    static boolean looksLikeDirectPdfUrl(@Nullable String rawUrl) {
        if (rawUrl == null) return false;
        String lower = rawUrl.trim().toLowerCase(Locale.US);
        int hash = lower.indexOf('#');
        if (hash >= 0) {
            lower = lower.substring(0, hash);
        }
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        if (path.endsWith(".pdf")) {
            return true;
        }
        return q >= 0 && lower.substring(q).contains(".pdf");
    }

    @NonNull
    static String resolveSafePdfFileName(@Nullable String contentDisposition, @Nullable String url) {
        String candidate = "";
        if (contentDisposition != null && !contentDisposition.trim().isEmpty()) {
            Matcher mUtf8 = CONTENT_DISPOSITION_UTF8.matcher(contentDisposition);
            if (mUtf8.find()) {
                try {
                    candidate = URLDecoder.decode(mUtf8.group(1), "UTF-8");
                } catch (Throwable ignored) {
                    candidate = mUtf8.group(1);
                }
            } else {
                Matcher mBasic = CONTENT_DISPOSITION_BASIC.matcher(contentDisposition);
                if (mBasic.find()) {
                    candidate = mBasic.group(1);
                }
            }
        }
        if ((candidate == null || candidate.trim().isEmpty()) && url != null) {
            String clean = url;
            int q = clean.indexOf('?');
            if (q >= 0) clean = clean.substring(0, q);
            int slash = clean.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < clean.length()) {
                try {
                    candidate = URLDecoder.decode(clean.substring(slash + 1), "UTF-8");
                } catch (Throwable ignored) {
                    candidate = clean.substring(slash + 1);
                }
            }
        }
        String sanitized = candidate != null
                ? candidate.trim().replaceAll("[^a-zA-Z0-9._-]", "_")
                : "official-syllabus.pdf";
        if (sanitized.isEmpty() || ".".equals(sanitized) || "..".equals(sanitized)) {
            sanitized = "official-syllabus.pdf";
        }
        if (!sanitized.toLowerCase(Locale.US).endsWith(".pdf")) {
            sanitized = sanitized + ".pdf";
        }
        return sanitized;
    }

    private static long parseContentLength(@Nullable String rawHeader) {
        if (rawHeader == null) {
            return -1L;
        }
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty()) {
            return -1L;
        }
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private int dp(float value) {
        return AndroidUtilities.dp(value);
    }

    private static final class FetchOutcome {
        final boolean ok;
        @Nullable final byte[] bytes;
        @NonNull final String fileName;
        @NonNull final String finalUrl;
        @NonNull final String failureReason;
        @NonNull final String errorMessage;

        private FetchOutcome(
                boolean ok,
                @Nullable byte[] bytes,
                @NonNull String fileName,
                @NonNull String finalUrl,
                @NonNull String failureReason,
                @NonNull String errorMessage) {
            this.ok = ok;
            this.bytes = bytes;
            this.fileName = fileName;
            this.finalUrl = finalUrl;
            this.failureReason = failureReason;
            this.errorMessage = errorMessage;
        }

        static FetchOutcome success(@NonNull byte[] bytes, @NonNull String fileName, @NonNull String finalUrl) {
            return new FetchOutcome(true, bytes, fileName, finalUrl, "", "");
        }

        static FetchOutcome fail(@NonNull String failureReason, @NonNull String errorMessage) {
            return new FetchOutcome(false, null, "", "", failureReason, errorMessage);
        }
    }
}
