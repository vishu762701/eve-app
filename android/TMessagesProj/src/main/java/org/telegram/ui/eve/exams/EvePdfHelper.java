/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.exams;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Android PDF helper for downloading/validating exam syllabus PDFs into private app cache
 * ({@link Context#getCacheDir()}), generating multi-page Result & Solutions PDFs via
 * {@link PdfDocument}, opening PDFs inside {@link EveInAppPdfViewerFragment}, and saving to
 * public {@code Downloads/EVE} ONLY upon explicit user request.
 */
public final class EvePdfHelper {

    public interface DownloadCallback {
        void onComplete(boolean success, @Nullable String message);
    }

    private static final int PAGE_WIDTH = 595;
    private static final int PAGE_HEIGHT = 842;
    private static final int MARGIN = 36;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    public static final int OFFICIAL_MAX_PDF_BYTES = 15 * 1024 * 1024;
    private static final int FALLBACK_MAX_PDF_BYTES = OFFICIAL_MAX_PDF_BYTES;
    private static final int MAX_PDF_BYTES = 25 * 1024 * 1024;
    // R9/R10/R22: Dedicated bounded lane (2 daemon threads, max 16 queued tasks) for PDF generation,
    // download, and export IO so Telegram's shared Utilities.globalQueue is never blocked.
    private static final AtomicInteger PDF_IO_THREAD_SEQ = new AtomicInteger(1);
    private static final java.util.concurrent.atomic.AtomicLong PDF_IO_REJECTED_COUNT = new java.util.concurrent.atomic.AtomicLong(0L);
    public static final long DEVICE_FETCH_TOTAL_BUDGET_MS = 20_000L;
    private static final int DEVICE_FETCH_MIN_REQUEST_BUDGET_MS = 500;
    private static final ExecutorService PDF_IO_EXECUTOR = createBoundedPdfExecutor();

    private static ExecutorService createBoundedPdfExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(16),
                r -> {
                    Thread t = new Thread(r, "eve-pdf-io-" + PDF_IO_THREAD_SEQ.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    // R22: Never redirect rejected PDF tasks to Utilities.globalQueue or run inline on caller/UI threads.
                    PDF_IO_REJECTED_COUNT.incrementAndGet();
                    throw new java.util.concurrent.RejectedExecutionException(
                            "eve-pdf-io executor saturated (active=" + ex.getActiveCount()
                                    + ", queued=" + ex.getQueue().size() + ")");
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public static void runOnPdfIoExecutor(@NonNull Runnable task) {
        runOnPdfIoExecutor(task, null);
    }

    public static void runOnPdfIoExecutor(@NonNull Runnable task, @Nullable Runnable onOverload) {
        submitBoundedPdfTask(PDF_IO_EXECUTOR, task, onOverload);
    }

    /** R19/R21: Shared non-blocking bounded submission policy (never falls back to globalQueue or inline UI). */
    public static boolean submitBoundedPdfTask(
            @NonNull ExecutorService executor,
            @NonNull Runnable task,
            @Nullable Runnable onOverload) {
        try {
            executor.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            if (onOverload != null) {
                onOverload.run();
            }
            return false;
        }
    }

    public static long getPdfIoRejectedCount() {
        return PDF_IO_REJECTED_COUNT.get();
    }
    private static final String BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    // Canonical parity with backend/src/services/adminAiCopilot.ts (EVE-4B R3)
    private static final String[] OFFICIAL_DOMAIN_SUFFIXES = new String[] { "gov.in", "nic.in" };
    private static final String[] DISCOVERY_LEAD_SUFFIXES = new String[] { "ac.in", "edu.in" };
    private static final String[] OFFICIAL_EXACT_HOSTS = new String[] {
            "ibps.in", "sbi.bank.in", "sbi.co.in", "rbi.org.in", "nmc.org.in",
            "cbse.gov.in", "nta.ac.in", "jeeadv.ac.in", "iimcat.ac.in",
            "consortiumofnlus.ac.in", "aiimsexams.ac.in",
            "iitb.ac.in", "iitd.ac.in", "iitg.ac.in", "iitk.ac.in",
            "iitkgp.ac.in", "iitm.ac.in", "iitr.ac.in", "iisc.ac.in",
            "ignou.ac.in", "du.ac.in", "jnu.ac.in", "bhu.ac.in"
    };
    private static final Pattern ANCHOR_HREF_PATTERN = Pattern.compile(
            "<a\\b[^>]*\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))[^>]*>([\\s\\S]*?)</a>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DATA_URL_ATTR_PATTERN = Pattern.compile(
            "\\b(?:data-href|data-url|data-file|data-pdf)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EMBED_SRC_PATTERN = Pattern.compile(
            "<(?:iframe|embed|object)\\b[^>]*\\b(?:src|data)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))[^>]*>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_PDF_PATTERN = Pattern.compile(
            "[\"'(]((?:https?://[^\"'()\\s<>]+|/[^\"'()\\s<>]+|[A-Za-z0-9._/-]+)\\.pdf(?:\\?[^\"'()\\s<>]*)?)[\"')]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SYLLABUS_LINK_HINT_PATTERN = Pattern.compile(
            "(syllabus|syllabi|syallbus|curriculum|scheme|exam[\\s_-]*pattern|detailed[\\s_-]*syllabus)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SUBPAGE_LINK_HINT_PATTERN = Pattern.compile(
            "\\b(syllabus|syllabi|syallbus|curriculum|scheme|exam[\\s_-]*pattern|recruitment|notification|advt|advertisement|constable|vacancy|vacancies|download|downloads|circular|press[\\s_-]*note|exam)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NEGATIVE_PDF_LINK_PATTERN = Pattern.compile(
            "\\b(tender|rti|contact|feedback|gallery|privacy|terms|disclaimer|login|signin|register|logout)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern IGNORED_LINK_EXT_PATTERN = Pattern.compile(
            "\\.(png|jpe?g|gif|svg|webp|ico|css|js|woff2?|ttf|eot|zip|rar|7z|mp3|mp4|webm|avi|docx?|xlsx?|pptx?)(\\?|$|#)",
            Pattern.CASE_INSENSITIVE);

    private static final byte[] PDF_MAGIC = new byte[] { '%', 'P', 'D', 'F', '-' };

    public static final class ClientFetchedPdf {
        @NonNull public final byte[] bytes;
        @NonNull public final String finalUrl;

        public ClientFetchedPdf(@NonNull byte[] bytes, @NonNull String finalUrl) {
            this.bytes = bytes;
            this.finalUrl = finalUrl;
        }
    }

    private EvePdfHelper() {
    }

    /**
     * Private app cache directory for temporary PDF viewing (never public phone storage).
     */
    @NonNull
    public static File getPdfExportDir(@NonNull Context context) {
        File pdfDir = new File(context.getCacheDir(), "eve_pdfs");
        if (!pdfDir.exists()) {
            pdfDir.mkdirs();
        }
        return pdfDir;
    }

    /**
     * Private app cache directory exposed by {@code provider_paths.xml} ({@code cache_exports} -> {@code exports/})
     * for sharing PDFs via {@link FileProvider}.
     */
    @NonNull
    public static File getShareExportDir(@NonNull Context context) {
        File exportDir = new File(context.getCacheDir(), "exports");
        if (!exportDir.exists()) {
            exportDir.mkdirs();
        }
        return exportDir;
    }

    public static String sanitizeFileName(String raw, String fallback) {
        String base = raw != null && !raw.trim().isEmpty() ? raw.trim() : fallback;
        String cleaned = base.replaceAll("[^A-Za-z0-9._-]+", "_");
        if (!cleaned.toLowerCase(Locale.US).endsWith(".pdf")) {
            cleaned += ".pdf";
        }
        return cleaned;
    }

    /**
     * Sanitizes a human-readable PDF filename for sharing / {@code Downloads/EVE} while preserving spaces.
     */
    @NonNull
    public static String sanitizePublicDownloadFileName(@Nullable String raw, @NonNull String fallback) {
        String base = raw != null && !raw.trim().isEmpty() ? raw.trim() : fallback;
        String cleaned = base.replaceAll("[\\r\\n/\\\\:*?\"<>|]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.isEmpty()) {
            cleaned = fallback;
        }
        if (cleaned.length() > 110) {
            cleaned = cleaned.substring(0, 110).trim();
        }
        if (!cleaned.toLowerCase(Locale.US).endsWith(".pdf")) {
            cleaned += ".pdf";
        }
        return cleaned;
    }

    /**
     * Resolves exact readable download/share filename from exam title (never UUID when exam title is present).
     */
    @NonNull
    public static String resolveSyllabusDownloadFileName(
            @Nullable String examName,
            @Nullable String syllabusFileName) {
        if (examName != null && !examName.trim().isEmpty()) {
            return buildReadableExamSyllabusFileName(examName);
        }
        if (syllabusFileName != null && !syllabusFileName.trim().isEmpty()) {
            return sanitizePublicDownloadFileName(syllabusFileName, "Official Syllabus.pdf");
        }
        return "Official Syllabus.pdf";
    }

    /**
     * EVE-4B Batch 2.0 (R5): Detect opaque hash/UUID/numeric filenames (e.g., "B1994A82C3D4E5F6.pdf")
     * so they are never shown as primary document titles.
     */
    public static boolean isOpaqueHashFileName(@Nullable String raw) {
        if (raw == null) return true;
        String stem = raw.trim().replaceAll("(?i)\\.pdf$", "").trim();
        if (stem.isEmpty()) return true;
        String compact = stem.replaceAll("[-_]", "");
        if (compact.matches("(?i)^[0-9a-f]{10,}$")) return true;
        if (stem.matches("^[A-Za-z]{0,4}\\d{6,}[A-Za-z0-9_-]*$")) return true;
        if (stem.matches("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")) return true;
        if (stem.matches("^[A-Za-z0-9_-]{14,}$")) {
            int digits = 0;
            for (int i = 0; i < stem.length(); i++) {
                if (Character.isDigit(stem.charAt(i))) digits++;
            }
            if (digits >= 5) return true;
        }
        return stem.matches("(?i)^(untitled|document|download|viewpdf|file|notice|syllabus|click\\s*here|pdf)$");
    }

    /**
     * EVE-4B Batch 2.0 (R5): Derive a human-readable PDF title in priority order:
     * listing/heading -> clean filename -> canonical exam name + clean label.
     */
    @NonNull
    public static String deriveReadablePdfTitle(
            @Nullable String listingOrHeading,
            @Nullable String examName,
            @Nullable String fileName,
            boolean isPdf) {
        String h = listingOrHeading != null ? listingOrHeading.replaceAll("\\s+", " ").trim() : "";
        if (h.length() >= 4 && !h.startsWith("http://") && !h.startsWith("https://") && !isOpaqueHashFileName(h)) {
            return h.length() > 160 ? h.substring(0, 160).trim() : h;
        }
        String fn = fileName != null ? fileName.replaceAll("(?i)\\.pdf$", "").replaceAll("[_-]+", " ").replaceAll("\\s+", " ").trim() : "";
        if (fn.length() >= 4 && !isOpaqueHashFileName(fileName)) {
            return fn.length() > 160 ? fn.substring(0, 160).trim() : fn;
        }
        String ex = examName != null ? examName.replaceAll("\\s+", " ").trim() : "";
        if (ex.length() >= 2) {
            return ex + (isPdf ? " \u2014 Official Syllabus PDF" : " \u2014 Official Portal");
        }
        return isPdf ? "Official Syllabus PDF" : "Official Portal";
    }

    /**
     * Formats a clean exam-named syllabus PDF filename (e.g. "NEET UG Syllabus.pdf" or "NEET_UG_Syllabus.pdf").
     */
    @NonNull
    public static String buildReadableExamSyllabusFileName(@Nullable String examName) {
        String base = examName != null ? examName.trim() : "";
        base = base.replaceAll("(?i)\\.pdf$", "")
                .replaceAll("(?i)[_\\s-]+syllabus$", "")
                .replaceAll("[\\r\\n/\\\\:*?\"<>|]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (base.isEmpty()) {
            base = "Official Exam";
        }
        if (base.length() > 72) {
            base = base.substring(0, 72).trim();
        }
        return base + " Syllabus.pdf";
    }

    public static boolean isAllowlistedOfficialHost(@Nullable String rawHost) {
        if (rawHost == null) {
            return false;
        }
        String lower = rawHost.trim().toLowerCase(Locale.US);
        if (lower.isEmpty() || lower.endsWith(".") || lower.contains("..")) {
            return false;
        }
        if ("localhost".equals(lower) || lower.endsWith(".localhost") || lower.endsWith(".local")
                || lower.contains(":") || lower.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) {
            return false;
        }
        for (String exact : OFFICIAL_EXACT_HOSTS) {
            if (lower.equals(exact) || lower.endsWith("." + exact)) {
                return true;
            }
        }
        for (String suffix : OFFICIAL_DOMAIN_SUFFIXES) {
            if (lower.endsWith("." + suffix) && lower.length() > suffix.length() + 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * Academic hosts (.ac.in / .edu.in) not explicitly listed in OFFICIAL_EXACT_HOSTS
     * are discovery leads only and require verified issuer match before auto-approval.
     * Never blanket-allows arbitrary .org.in / .bank.in / .co.in domains.
     */
    public static boolean isDiscoveryLeadHost(@Nullable String rawHost) {
        if (rawHost == null) {
            return false;
        }
        String lower = rawHost.trim().toLowerCase(Locale.US);
        if (lower.isEmpty() || lower.endsWith(".") || lower.contains("..")) {
            return false;
        }
        if ("localhost".equals(lower) || lower.endsWith(".localhost") || lower.endsWith(".local")
                || lower.contains(":") || lower.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) {
            return false;
        }
        if (isAllowlistedOfficialHost(lower)) {
            return true;
        }
        for (String suffix : DISCOVERY_LEAD_SUFFIXES) {
            if (lower.endsWith("." + suffix) && lower.length() > suffix.length() + 1) {
                return true;
            }
        }
        return false;
    }

    public static boolean isDiscoveryLeadUrl(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
                return false;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return false;
            }
            return isDiscoveryLeadHost(uri.getHost());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Safely upgrades {@code http://} URLs to {@code https://} strictly when the host is in the official allowlist.
     */
    @NonNull
    public static String upgradeAllowlistedHttpToHttps(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String encoded = trimmed.replace(" ", "%20");
        try {
            URI uri = new URI(encoded);
            if ("http".equalsIgnoreCase(uri.getScheme()) && isAllowlistedOfficialHost(uri.getHost())) {
                String rest = encoded.substring(4);
                return "https" + rest;
            }
            return encoded;
        } catch (Throwable ignored) {
            return encoded;
        }
    }

    /**
     * Returns true when the URL is allowlisted official HTTPS and points to a non-bare path (e.g. syllabus/PDF page).
     */
    public static boolean isDeepAllowlistedOfficialUrl(@Nullable String rawUrl) {
        String upgraded = upgradeAllowlistedHttpToHttps(rawUrl);
        if (!isAllowlistedOfficialUrl(upgraded)) {
            return false;
        }
        try {
            URI uri = new URI(upgraded);
            String path = uri.getPath();
            return path != null && !path.isEmpty() && !"/".equals(path);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Strict allowlist matching backend official Indian exam domains (.gov.in, .nic.in, .ac.in, .edu.in,
     * ibps.in, sbi.co.in, rbi.org.in, cbse.gov.in, nta.ac.in).
     */
    public static boolean isAllowlistedOfficialUrl(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return false;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            if (!"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
                return false;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return false;
            }
            return isAllowlistedOfficialHost(uri.getHost());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String decodeBasicHtmlEntities(@NonNull String input) {
        return input
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&#x2f;", "/")
                .replace("&nbsp;", " ");
    }

    @Nullable
    private static URI resolveAllowlistedCandidateUri(@Nullable String rawHref, @NonNull URI baseUri) {
        if (rawHref == null) {
            return null;
        }
        String cleaned = decodeBasicHtmlEntities(rawHref).replace(" ", "%20").trim();
        if (cleaned.isEmpty() || cleaned.startsWith("#")) {
            return null;
        }
        String lowerHref = cleaned.toLowerCase(Locale.US);
        if (lowerHref.startsWith("javascript:") || lowerHref.startsWith("mailto:")
                || lowerHref.startsWith("tel:") || lowerHref.startsWith("data:")) {
            return null;
        }
        try {
            URI target = baseUri.resolve(cleaned);
            String full = target.toString();
            int hashIdx = full.indexOf('#');
            if (hashIdx >= 0) {
                full = full.substring(0, hashIdx);
            }
            String upgraded = upgradeAllowlistedHttpToHttps(full);
            if (!isAllowlistedOfficialUrl(upgraded)) {
                return null;
            }
            return new URI(upgraded);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void scorePdfCandidate(
            @Nullable String rawHref,
            @NonNull String labelText,
            @NonNull URI baseUri,
            @NonNull String[] hintTokens,
            @NonNull List<String> urls,
            @NonNull List<Integer> scores,
            @NonNull java.util.Map<String, Integer> bestIndex) {
        URI target = resolveAllowlistedCandidateUri(rawHref, baseUri);
        if (target == null) {
            return;
        }
        String p = target.getPath() != null ? target.getPath() : "";
        String q = target.getQuery() != null ? ("?" + target.getQuery()) : "";
        String pathAndQuery = (p + q).toLowerCase(Locale.US);
        if (IGNORED_LINK_EXT_PATTERN.matcher(pathAndQuery).find()) {
            return;
        }
        String resolved = target.toString();
        String cleanText = decodeBasicHtmlEntities(labelText.replaceAll("<[^>]+>", " "))
                .replaceAll("\\s+", " ").trim().toLowerCase(Locale.US);
        String combinedLocal = pathAndQuery + " " + cleanText;
        boolean isDirectPdf = pathAndQuery.contains(".pdf");
        boolean looksPdf = isDirectPdf
                || (cleanText.contains("pdf") && (SYLLABUS_LINK_HINT_PATTERN.matcher(combinedLocal).find() || combinedLocal.contains("download")));
        if (!looksPdf) {
            return;
        }
        int score = isDirectPdf ? 10 : 4;
        if (SYLLABUS_LINK_HINT_PATTERN.matcher(pathAndQuery).find()) {
            score += 6;
        }
        if (SYLLABUS_LINK_HINT_PATTERN.matcher(cleanText).find()) {
            score += 5;
        }
        if (target.getHost() != null && baseUri.getHost() != null
                && target.getHost().equalsIgnoreCase(baseUri.getHost())) {
            score += 1;
        }
        if (NEGATIVE_PDF_LINK_PATTERN.matcher(combinedLocal).find()
                && !SYLLABUS_LINK_HINT_PATTERN.matcher(combinedLocal).find()) {
            score -= 5;
        }
        for (String tok : hintTokens) {
            if (tok.length() >= 3 && combinedLocal.contains(tok)) {
                score += 2;
            }
        }
        Integer prevIdx = bestIndex.get(resolved);
        if (prevIdx == null) {
            bestIndex.put(resolved, urls.size());
            urls.add(resolved);
            scores.add(score);
        } else if (score > scores.get(prevIdx)) {
            scores.set(prevIdx, score);
        }
    }

    /**
     * Pure Java HTML scanner for official syllabus PDF links (allowlist-enforced).
     * Scans anchors, data-href/data-url/data-file/data-pdf attributes, iframe/embed/object tags,
     * and inline PDF URLs, upgrading allowlisted HTTP links to HTTPS and encoding spaces.
     */
    @NonNull
    public static List<String> extractCandidatePdfUrlsFromHtml(
            @Nullable String rawHtml,
            @Nullable String baseUrl,
            @Nullable String hint) {
        if (rawHtml == null || rawHtml.isEmpty() || baseUrl == null || baseUrl.trim().isEmpty()) {
            return Collections.emptyList();
        }
        URI baseUri;
        try {
            baseUri = new URI(upgradeAllowlistedHttpToHttps(baseUrl));
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
        String hintLower = hint != null ? hint.trim().toLowerCase(Locale.US) : "";
        String[] hintTokens = hintLower.split("[^a-z0-9]+");

        final List<String> urls = new ArrayList<>();
        final List<Integer> scores = new ArrayList<>();
        final java.util.Map<String, Integer> bestIndex = new java.util.HashMap<>();

        Matcher m = ANCHOR_HREF_PATTERN.matcher(rawHtml);
        while (m.find()) {
            String rawHref = m.group(1) != null ? m.group(1)
                    : (m.group(2) != null ? m.group(2) : (m.group(3) != null ? m.group(3) : ""));
            scorePdfCandidate(rawHref, m.group(4) != null ? m.group(4) : "", baseUri, hintTokens, urls, scores, bestIndex);
        }

        Matcher attrMatcher = DATA_URL_ATTR_PATTERN.matcher(rawHtml);
        while (attrMatcher.find()) {
            String rawHref = attrMatcher.group(1) != null ? attrMatcher.group(1)
                    : (attrMatcher.group(2) != null ? attrMatcher.group(2) : (attrMatcher.group(3) != null ? attrMatcher.group(3) : ""));
            scorePdfCandidate(rawHref, "download pdf", baseUri, hintTokens, urls, scores, bestIndex);
        }

        Matcher embedMatcher = EMBED_SRC_PATTERN.matcher(rawHtml);
        while (embedMatcher.find()) {
            String rawHref = embedMatcher.group(1) != null ? embedMatcher.group(1)
                    : (embedMatcher.group(2) != null ? embedMatcher.group(2) : (embedMatcher.group(3) != null ? embedMatcher.group(3) : ""));
            scorePdfCandidate(rawHref, "embedded pdf", baseUri, hintTokens, urls, scores, bestIndex);
        }

        Matcher inlineMatcher = INLINE_PDF_PATTERN.matcher(rawHtml);
        while (inlineMatcher.find()) {
            scorePdfCandidate(inlineMatcher.group(1), "inline pdf", baseUri, hintTokens, urls, scores, bestIndex);
        }

        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < urls.size(); i++) {
            order.add(i);
        }
        Collections.sort(order, (a, b) -> Integer.compare(scores.get(b), scores.get(a)));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < order.size() && out.size() < 8; i++) {
            out.add(urls.get(order.get(i)));
        }
        return out;
    }

    /**
     * Extracts ranked 1-hop same-host HTML sub-page URLs (syllabus, recruitment, notification, downloads)
     * from an official portal page for bounded fallback traversal.
     */
    @NonNull
    public static List<String> extractCandidateSubPageUrlsFromHtml(
            @Nullable String rawHtml,
            @Nullable String baseUrl,
            @Nullable String hint) {
        if (rawHtml == null || rawHtml.isEmpty() || baseUrl == null || baseUrl.trim().isEmpty()) {
            return Collections.emptyList();
        }
        URI baseUri;
        try {
            baseUri = new URI(upgradeAllowlistedHttpToHttps(baseUrl));
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
        String baseHost = baseUri.getHost() != null ? baseUri.getHost().toLowerCase(Locale.US) : "";
        String normBase = baseUri.toString();
        int baseHashIdx = normBase.indexOf('#');
        if (baseHashIdx >= 0) {
            normBase = normBase.substring(0, baseHashIdx);
        }
        String hintLower = hint != null ? hint.trim().toLowerCase(Locale.US) : "";
        String[] hintTokens = hintLower.split("[^a-z0-9]+");

        final List<String> urls = new ArrayList<>();
        final List<Integer> scores = new ArrayList<>();
        final java.util.Map<String, Integer> bestIndex = new java.util.HashMap<>();

        Matcher m = ANCHOR_HREF_PATTERN.matcher(rawHtml);
        while (m.find()) {
            String rawHref = m.group(1) != null ? m.group(1)
                    : (m.group(2) != null ? m.group(2) : (m.group(3) != null ? m.group(3) : ""));
            URI target = resolveAllowlistedCandidateUri(rawHref, baseUri);
            if (target == null) {
                continue;
            }
            if (target.getHost() == null || !target.getHost().equalsIgnoreCase(baseHost)) {
                continue;
            }
            String resolved = target.toString();
            if (resolved.equals(normBase)) {
                continue;
            }
            String p = target.getPath() != null ? target.getPath() : "";
            String q = target.getQuery() != null ? ("?" + target.getQuery()) : "";
            if (p.isEmpty() || "/".equals(p)) {
                continue;
            }
            String pathAndQuery = (p + q).toLowerCase(Locale.US);
            if (pathAndQuery.contains(".pdf") || IGNORED_LINK_EXT_PATTERN.matcher(pathAndQuery).find()) {
                continue;
            }
            String anchorText = decodeBasicHtmlEntities((m.group(4) != null ? m.group(4) : "").replaceAll("<[^>]+>", " "))
                    .replaceAll("\\s+", " ").trim().toLowerCase(Locale.US);
            String combined = pathAndQuery + " " + anchorText;
            if (NEGATIVE_PDF_LINK_PATTERN.matcher(combined).find()
                    && !SYLLABUS_LINK_HINT_PATTERN.matcher(combined).find()) {
                continue;
            }
            if (!SUBPAGE_LINK_HINT_PATTERN.matcher(combined).find()) {
                continue;
            }
            int score = 2;
            if (SYLLABUS_LINK_HINT_PATTERN.matcher(pathAndQuery).find()) {
                score += 6;
            }
            if (SYLLABUS_LINK_HINT_PATTERN.matcher(anchorText).find()) {
                score += 5;
            }
            if (combined.contains("recruitment") || combined.contains("notification")
                    || combined.contains("advt") || combined.contains("vacancy") || combined.contains("vacancies")) {
                score += 3;
            }
            if (combined.contains("download") || combined.contains("circular")) {
                score += 1;
            }
            for (String tok : hintTokens) {
                if (tok.length() >= 3 && combined.contains(tok)) {
                    score += 2;
                }
            }
            Integer prevIdx = bestIndex.get(resolved);
            if (prevIdx == null) {
                bestIndex.put(resolved, urls.size());
                urls.add(resolved);
                scores.add(score);
            } else if (score > scores.get(prevIdx)) {
                scores.set(prevIdx, score);
            }
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < urls.size(); i++) {
            order.add(i);
        }
        Collections.sort(order, (a, b) -> Integer.compare(scores.get(b), scores.get(a)));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < order.size() && out.size() < 4; i++) {
            out.add(urls.get(order.get(i)));
        }
        return out;
    }

    /**
     * Bounded device-side India-IP fallback fetch for allowlisted official portals when Worker times out.
     * Supports direct PDFs, HTML scraping (anchors, data-* attrs, iframe/embed/object, inline PDFs),
     * 1-hop same-host syllabus/recruitment sub-page traversal, safe HTTP->HTTPS upgrades on allowlisted hosts,
     * 5 MB cap, and strict {@code %PDF-} magic bytes validation.
     */
    /**
     * EVE-4B-1.5 R6: Strict direct-document device fetch (NO HTML parsing, NO nested page crawling).
     * Validates HTTPS, allowlisted official hosts, byte limits, and %PDF- magic bytes only.
     * Returned bytes keep admin_uploaded provenance unless independently verified server-side.
     */
    @Nullable
    public static ClientFetchedPdf fetchDirectOfficialPdfFromDevice(
            @NonNull List<String> candidateUrls,
            long totalBudgetMs,
            @Nullable StreamReadHandle handle) {
        if (totalBudgetMs <= 0L || (handle != null && handle.isCancelled())) {
            return null;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs);
        List<String> directOnly = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String u : candidateUrls) {
            if (u == null) continue;
            String upgraded = upgradeAllowlistedHttpToHttps(u.trim());
            if (isAllowlistedOfficialUrl(upgraded)
                    && seen.add(upgraded)) {
                directOnly.add(upgraded);
            }
        }
        int tried = 0;
        for (String candidate : directOnly) {
            if (tried >= 3 || !hasRemainingBudgetNanos(deadlineNanos) || (handle != null && handle.isCancelled())) {
                break;
            }
            tried++;
            try {
                RawHttpDoc doc = fetchAllowlistedDocBounded(candidate, deadlineNanos, handle);
                if (doc == null || (handle != null && handle.isCancelled())) {
                    continue;
                }
                if (doc.bytes.length <= OFFICIAL_MAX_PDF_BYTES && hasPdfMagicBytes(doc.bytes)) {
                    return new ClientFetchedPdf(doc.bytes, doc.finalUrl);
                }
                // Intentionally NEVER parse HTML or follow nested links on device.
            } catch (Throwable ignored) {
                if (handle != null && handle.isCancelled()) {
                    return null;
                }
            }
        }
        return null;
    }

    @Nullable
    public static ClientFetchedPdf fetchOfficialPdfFromDevice(
            @NonNull List<String> candidateUrls,
            @Nullable String hint) {
        return fetchOfficialPdfFromDevice(candidateUrls, hint, DEVICE_FETCH_TOTAL_BUDGET_MS, null);
    }

    @Nullable
    public static ClientFetchedPdf fetchOfficialPdfFromDevice(
            @NonNull List<String> candidateUrls,
            @Nullable String hint,
            long totalBudgetMs) {
        return fetchOfficialPdfFromDevice(candidateUrls, hint, totalBudgetMs, null);
    }

    @Nullable
    public static ClientFetchedPdf fetchOfficialPdfFromDevice(
            @NonNull List<String> candidateUrls,
            @Nullable String hint,
            long totalBudgetMs,
            @Nullable StreamReadHandle handle) {
        // R16/R15: An exhausted/non-positive budget or pre-cancelled handle aborts immediately.
        if (totalBudgetMs <= 0L || (handle != null && handle.isCancelled())) {
            return null;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs);
        List<String> ordered = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String u : candidateUrls) {
            String upgraded = upgradeAllowlistedHttpToHttps(u);
            if (isAllowlistedOfficialUrl(upgraded) && upgraded.toLowerCase(Locale.US).contains(".pdf") && seen.add(upgraded)) {
                ordered.add(upgraded);
            }
        }
        for (String u : candidateUrls) {
            String upgraded = upgradeAllowlistedHttpToHttps(u);
            if (isAllowlistedOfficialUrl(upgraded) && seen.add(upgraded)) {
                ordered.add(upgraded);
            }
        }
        int tried = 0;
        for (String candidate : ordered) {
            if (tried >= 6 || !hasRemainingBudgetNanos(deadlineNanos) || (handle != null && handle.isCancelled())) {
                break;
            }
            tried++;
            try {
                RawHttpDoc doc = fetchAllowlistedDocBounded(candidate, deadlineNanos, handle);
                if (doc == null || (handle != null && handle.isCancelled())) {
                    continue;
                }
                if (hasPdfMagicBytes(doc.bytes)) {
                    return new ClientFetchedPdf(doc.bytes, doc.finalUrl);
                }
                String html = new String(doc.bytes, "UTF-8");
                List<String> discovered = extractCandidatePdfUrlsFromHtml(html, doc.finalUrl, hint);
                int subTries = 0;
                for (String pdfUrl : discovered) {
                    if (subTries >= 4 || !hasRemainingBudgetNanos(deadlineNanos) || (handle != null && handle.isCancelled())) {
                        break;
                    }
                    subTries++;
                    RawHttpDoc pdfDoc = fetchAllowlistedDocBounded(pdfUrl, deadlineNanos, handle);
                    if (pdfDoc != null && (handle == null || !handle.isCancelled()) && hasPdfMagicBytes(pdfDoc.bytes)) {
                        return new ClientFetchedPdf(pdfDoc.bytes, pdfDoc.finalUrl);
                    }
                }
                List<String> subPages = extractCandidateSubPageUrlsFromHtml(html, doc.finalUrl, hint);
                int pageTries = 0;
                for (String subUrl : subPages) {
                    if (pageTries >= 2 || !hasRemainingBudgetNanos(deadlineNanos) || (handle != null && handle.isCancelled())) {
                        break;
                    }
                    pageTries++;
                    RawHttpDoc subDoc = fetchAllowlistedDocBounded(subUrl, deadlineNanos, handle);
                    if (subDoc == null || (handle != null && handle.isCancelled())) {
                        continue;
                    }
                    if (hasPdfMagicBytes(subDoc.bytes)) {
                        return new ClientFetchedPdf(subDoc.bytes, subDoc.finalUrl);
                    }
                    String subHtml = new String(subDoc.bytes, "UTF-8");
                    List<String> nestedPdfs = extractCandidatePdfUrlsFromHtml(subHtml, subDoc.finalUrl, hint);
                    int nestedTries = 0;
                    for (String pdfUrl : nestedPdfs) {
                        if (nestedTries >= 3 || !hasRemainingBudgetNanos(deadlineNanos) || (handle != null && handle.isCancelled())) {
                            break;
                        }
                        nestedTries++;
                        RawHttpDoc pdfDoc = fetchAllowlistedDocBounded(pdfUrl, deadlineNanos, handle);
                        if (pdfDoc != null && (handle == null || !handle.isCancelled()) && hasPdfMagicBytes(pdfDoc.bytes)) {
                            return new ClientFetchedPdf(pdfDoc.bytes, pdfDoc.finalUrl);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Bounded fallback continues to next candidate unless cancelled
                if (handle != null && handle.isCancelled()) {
                    return null;
                }
            }
        }
        return null;
    }

    private static boolean hasRemainingBudgetNanos(long deadlineNanos) {
        long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        return remMs >= DEVICE_FETCH_MIN_REQUEST_BUDGET_MS;
    }

    private static int remainingTimeoutMsNanos(long deadlineNanos, int capMs) {
        long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remMs < DEVICE_FETCH_MIN_REQUEST_BUDGET_MS) {
            return 0;
        }
        return (int) Math.min(capMs, remMs);
    }

    private static final java.util.concurrent.ScheduledExecutorService PDF_DEADLINE_WATCHER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "eve-pdf-deadline");
                t.setDaemon(true);
                return t;
            });

    private static final java.util.concurrent.ExecutorService PDF_CLEANUP_EXECUTOR = createCleanupExecutor();

    private static java.util.concurrent.ExecutorService createCleanupExecutor() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                2, 2, 30L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(16),
                r -> {
                    Thread t = new Thread(r, "eve-pdf-cleanup");
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    // Best-effort non-blocking cleanup; never block shared deadline watcher.
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * R0b: Compute lowercase SHA-256 hex digest off the UI thread (used for deduping large PDFs without
     * blocking the main thread or colliding on equal-size files).
     */
    @NonNull
    public static String sha256Hex(@Nullable byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * R0d: Prompt cancellation handle for {@link #readStreamBoundedWithDeadline}.
     * Calling {@link #cancel()} flips the cancellation flag, immediately interrupts the active reader
     * thread (unblocking interruptible streams well before the deadline), and offloads blocking
     * {@code close()}/{@code disconnect()} onto the bounded cleanup executor.
     */
    public static final class StreamReadHandle {
        private final Object lock = new Object();
        private final java.util.concurrent.atomic.AtomicBoolean cancelled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        @Nullable private Thread readerThread;
        @Nullable private InputStream activeStream;
        @Nullable private HttpURLConnection activeConn;
        private boolean readerInterruptedByHandle = false;
        private boolean cleanupSubmitted = false;

        public boolean isCancelled() {
            return cancelled.get();
        }

        public void cancel() {
            final Thread toInterrupt;
            final InputStream streamToClose;
            final HttpURLConnection connToClose;
            final boolean submitCleanup;
            synchronized (lock) {
                cancelled.set(true);
                toInterrupt = readerThread;
                if (toInterrupt != null) {
                    readerInterruptedByHandle = true;
                }
                streamToClose = activeStream;
                connToClose = activeConn;
                submitCleanup = !cleanupSubmitted && (streamToClose != null || connToClose != null);
                if (submitCleanup) {
                    cleanupSubmitted = true;
                }
            }
            if (toInterrupt != null) {
                toInterrupt.interrupt();
            }
            if (submitCleanup) {
                try {
                    PDF_CLEANUP_EXECUTOR.execute(() -> {
                        if (streamToClose != null) {
                            try {
                                streamToClose.close();
                            } catch (Throwable ignored) {
                            }
                        }
                        if (connToClose != null) {
                            try {
                                connToClose.disconnect();
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        }

        boolean attach(@NonNull Thread thread, @NonNull InputStream is, @Nullable HttpURLConnection conn) {
            synchronized (lock) {
                if (cancelled.get()) {
                    return false;
                }
                readerThread = thread;
                activeStream = is;
                activeConn = conn;
                return true;
            }
        }

        boolean detachAndConsumeInterrupt() {
            synchronized (lock) {
                readerThread = null;
                activeStream = null;
                activeConn = null;
                boolean was = readerInterruptedByHandle;
                readerInterruptedByHandle = false;
                return was;
            }
        }
    }

    /**
     * R6/R14: Read an InputStream up to {@code maxBytes} while enforcing a monotonic {@code deadlineNanos}
     * across blocking reads, delayed first byte, delayed EOF, slow chunks, and mid-read cancellation.
     * - Rejects late EOF, partial bytes, and mid-read cancellation (always returns null).
     * - Never blocks the shared deadline watcher on slow {@code close()}/{@code disconnect()}.
     * - Preserves unrelated pre-existing thread interruption status.
     */
    @Nullable
    public static byte[] readStreamBoundedWithDeadline(
            @NonNull InputStream is,
            long deadlineNanos,
            int maxBytes) throws Exception {
        return readStreamBoundedWithDeadline(is, deadlineNanos, maxBytes, null, null, null);
    }

    @Nullable
    public static byte[] readStreamBoundedWithDeadline(
            @NonNull InputStream is,
            long deadlineNanos,
            int maxBytes,
            @Nullable HttpURLConnection conn,
            @Nullable java.util.concurrent.atomic.AtomicBoolean cancelled) throws Exception {
        return readStreamBoundedWithDeadline(is, deadlineNanos, maxBytes, conn, cancelled, null);
    }

    @Nullable
    public static byte[] readStreamBoundedWithDeadline(
            @NonNull InputStream is,
            long deadlineNanos,
            int maxBytes,
            @Nullable HttpURLConnection conn,
            @Nullable java.util.concurrent.atomic.AtomicBoolean cancelled,
            @Nullable StreamReadHandle handle) throws Exception {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (maxBytes <= 0 || remainingNanos <= 0L
                || (cancelled != null && cancelled.get())
                || (handle != null && handle.isCancelled())) {
            return null;
        }
        final Thread readerThread = Thread.currentThread();
        final boolean wasAlreadyInterrupted = readerThread.isInterrupted();
        if (handle != null && !handle.attach(readerThread, is, conn)) {
            return null;
        }
        final Object stateLock = new Object();
        final java.util.concurrent.atomic.AtomicBoolean readerDone = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean watcherInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.ScheduledFuture<?> watcher = PDF_DEADLINE_WATCHER.schedule(() -> {
            synchronized (stateLock) {
                if (readerDone.get()) {
                    return;
                }
                timedOut.set(true);
                watcherInterrupted.set(true);
                readerThread.interrupt();
            }
            // Offload potentially blocking close()/disconnect() so the shared deadline watcher never stalls.
            try {
                PDF_CLEANUP_EXECUTOR.execute(() -> {
                    try {
                        is.close();
                    } catch (Throwable ignored) {
                    }
                    if (conn != null) {
                        try {
                            conn.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }, remainingNanos, java.util.concurrent.TimeUnit.NANOSECONDS);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            while (true) {
                if (timedOut.get()
                        || (cancelled != null && cancelled.get())
                        || (handle != null && handle.isCancelled())
                        || System.nanoTime() >= deadlineNanos) {
                    return null;
                }
                int n;
                try {
                    n = is.read(buf);
                } catch (java.io.IOException ioEx) {
                    if (timedOut.get()
                            || (cancelled != null && cancelled.get())
                            || (handle != null && handle.isCancelled())
                            || System.nanoTime() >= deadlineNanos) {
                        return null;
                    }
                    throw ioEx;
                }
                // R6: Check deadline/timeout/cancellation IMMEDIATELY after read() even when n == -1 (delayed EOF)!
                if (timedOut.get()
                        || (cancelled != null && cancelled.get())
                        || (handle != null && handle.isCancelled())
                        || System.nanoTime() >= deadlineNanos) {
                    return null;
                }
                if (n == -1) {
                    break;
                }
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                baos.write(buf, 0, n);
            }
            // Final monotonic guard before returning accumulated bytes.
            if (timedOut.get()
                    || (cancelled != null && cancelled.get())
                    || (handle != null && handle.isCancelled())
                    || System.nanoTime() >= deadlineNanos) {
                return null;
            }
            byte[] bytes = baos.toByteArray();
            return bytes.length > 0 ? bytes : null;
        } finally {
            boolean handleInterrupted = handle != null && handle.detachAndConsumeInterrupt();
            synchronized (stateLock) {
                readerDone.set(true);
                if (watcherInterrupted.get() || handleInterrupted) {
                    // Clear our watcher/handle interrupt before restoring any pre-existing caller interrupt.
                    Thread.interrupted();
                }
                if (wasAlreadyInterrupted) {
                    readerThread.interrupt();
                }
            }
            watcher.cancel(false);
        }
    }

    private static final class RawHttpDoc {
        final byte[] bytes;
        final String finalUrl;

        RawHttpDoc(byte[] bytes, String finalUrl) {
            this.bytes = bytes;
            this.finalUrl = finalUrl;
        }
    }

    @Nullable
    private static RawHttpDoc fetchAllowlistedDocBounded(@NonNull String startUrl, long deadlineNanos) throws Exception {
        return fetchAllowlistedDocBounded(startUrl, deadlineNanos, null);
    }

    private static boolean isPublicResolvableHttpsUri(@NonNull URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            return false;
        }
        int port = uri.getPort();
        if (port != -1 && port != 443) {
            return false;
        }
        String host = uri.getHost();
        if (host == null) {
            return false;
        }
        String cleanHost = host.trim().toLowerCase(Locale.US);
        while (cleanHost.endsWith(".")) {
            cleanHost = cleanHost.substring(0, cleanHost.length() - 1);
        }
        if (cleanHost.isEmpty() || !cleanHost.contains(".") || cleanHost.contains("..")) {
            return false;
        }
        if ("localhost".equals(cleanHost)
                || cleanHost.endsWith(".localhost")
                || cleanHost.endsWith(".local")
                || cleanHost.endsWith(".internal")
                || "metadata.google.internal".equals(cleanHost)
                || "metadata.goog".equals(cleanHost)) {
            return false;
        }
        // Reject raw IPv4/IPv6 literals.
        if (cleanHost.contains(":") || cleanHost.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            return false;
        }
        try {
            java.net.InetAddress[] addrs = java.net.InetAddress.getAllByName(cleanHost);
            if (addrs == null || addrs.length == 0) {
                return false;
            }
            for (java.net.InetAddress addr : addrs) {
                if (addr.isAnyLocalAddress()
                        || addr.isLoopbackAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress()
                        || addr.isMulticastAddress()) {
                    return false;
                }
                byte[] raw = addr.getAddress();
                if (raw.length == 4) {
                    int b0 = raw[0] & 0xFF;
                    int b1 = raw[1] & 0xFF;
                    if (b0 == 0 || b0 == 10 || b0 == 127
                            || (b0 == 169 && b1 == 254)
                            || (b0 == 172 && b1 >= 16 && b1 <= 31)
                            || (b0 == 192 && b1 == 168)
                            || (b0 == 100 && b1 >= 64 && b1 <= 127)) {
                        return false;
                    }
                }
            }
        } catch (Throwable ignored) {
            return false;
        }
        return true;
    }

    @Nullable
    private static RawHttpDoc fetchAllowlistedDocBounded(
            @NonNull String startUrl,
            long deadlineNanos,
            @Nullable StreamReadHandle handle) throws Exception {
        if (handle != null && handle.isCancelled()) {
            return null;
        }
        String current = upgradeAllowlistedHttpToHttps(startUrl);
        if (!isAllowlistedOfficialUrl(current)) {
            return null;
        }
        HttpURLConnection conn = null;
        for (int hop = 0; hop <= 3; hop++) {
            if (handle != null && handle.isCancelled()) {
                return null;
            }
            int connectTimeout = remainingTimeoutMsNanos(deadlineNanos, CONNECT_TIMEOUT_MS);
            int readTimeout = remainingTimeoutMsNanos(deadlineNanos, 15_000);
            if (connectTimeout <= 0 || readTimeout <= 0) {
                return null;
            }
            URI currentUri = new URI(current);
            if (!isPublicResolvableHttpsUri(currentUri)) {
                return null;
            }
            String origin = currentUri.getScheme() + "://" + currentUri.getHost() + "/";
            conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectTimeout);
            conn.setReadTimeout(readTimeout);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/pdf,application/octet-stream;q=0.9,*/*;q=0.5");
            conn.setRequestProperty("Accept-Language", "en-IN,en-US;q=0.9,en;q=0.8");
            conn.setRequestProperty("Referer", origin);
            conn.setRequestProperty("User-Agent", BROWSER_USER_AGENT);
            try {
                int code = conn.getResponseCode();
                if (handle != null && handle.isCancelled()) {
                    return null;
                }
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    if (hop >= 3) {
                        return null;
                    }
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        return null;
                    }
                    String nextRaw = currentUri.resolve(loc.trim().replace(" ", "%20")).toString();
                    String next = upgradeAllowlistedHttpToHttps(nextRaw);
                    if (!isAllowlistedOfficialUrl(next)) {
                        return null;
                    }
                    current = next;
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    return null;
                }
                int declaredLen = conn.getContentLength();
                if (declaredLen > FALLBACK_MAX_PDF_BYTES) {
                    return null;
                }
                try (InputStream is = conn.getInputStream()) {
                    // R15: Pass real conn & StreamReadHandle so caller cancellation promptly unblocks reads!
                    byte[] bytes = readStreamBoundedWithDeadline(
                            is, deadlineNanos, FALLBACK_MAX_PDF_BYTES, conn, null, handle);
                    return bytes != null ? new RawHttpDoc(bytes, current) : null;
                }
            } finally {
                conn.disconnect();
            }
        }
        return null;
    }

    /**
     * Canonicalize a syllabus storage reference matching backend rules:
     * supports raw and query-wrapped {@code tg:...}, {@code r2://syllabi/...}, and {@code syllabi/...}.
     * Rejects traversal, backslashes, control chars, double encoding, non-syllabi R2 keys,
     * and conflicting {@code k}/{@code ref} query params.
     */
    @NonNull
    public static String extractCanonicalSyllabusStorageRef(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String value = rawUrl.trim();
        if (value.isEmpty()) {
            return "";
        }
        String direct = normalizeRawStorageRefToken(value);
        if (!direct.isEmpty()) {
            return direct;
        }
        int qIdx = value.indexOf('?');
        String lower = value.toLowerCase(Locale.US);
        if (qIdx >= 0 && lower.contains("/syllabus")) {
            String query = value.substring(qIdx + 1);
            int hashIdx = query.indexOf('#');
            if (hashIdx >= 0) {
                query = query.substring(0, hashIdx);
            }
            String[] parts = query.split("&");
            String resolved = "";
            for (String part : parts) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                String k = part.substring(0, eq).toLowerCase(Locale.US);
                if (!"k".equals(k) && !"ref".equals(k)) continue;
                String rawVal = part.substring(eq + 1);
                String decoded;
                try {
                    decoded = java.net.URLDecoder.decode(rawVal, "UTF-8").trim();
                } catch (Throwable ignored) {
                    return "";
                }
                if (decoded.isEmpty()) continue;
                String dl = decoded.toLowerCase(Locale.US);
                if (dl.contains("%2e") || dl.contains("%2f") || dl.contains("%5c") || dl.contains("%25")) {
                    return "";
                }
                String norm = normalizeRawStorageRefToken(decoded);
                if (norm.isEmpty()) {
                    return "";
                }
                if (!resolved.isEmpty() && !resolved.equals(norm)) {
                    return "";
                }
                resolved = norm;
            }
            return resolved;
        }
        return "";
    }

    @NonNull
    private static String normalizeRawStorageRefToken(@Nullable String rawToken) {
        if (rawToken == null) return "";
        String value = rawToken.trim();
        if (value.isEmpty() || value.length() > 512) return "";
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x1F || c == 0x7F || Character.isWhitespace(c) || c == '\\') return "";
        }
        String lower = value.toLowerCase(Locale.US);
        if (value.contains("..") || lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c")) {
            return "";
        }
        if (lower.startsWith("tg:")) {
            String rest = value.substring(3);
            if (rest.isEmpty() || rest.contains("://") || rest.contains("?")) return "";
            return rest.matches("[A-Za-z0-9_.:-]+") ? value : "";
        }
        if (lower.startsWith("r2://")) {
            String key = value.substring("r2://".length());
            while (key.startsWith("/")) {
                key = key.substring(1);
            }
            return isSafeSyllabusR2Key(key) ? key : "";
        }
        if (lower.startsWith("syllabi/") && !value.contains("://")) {
            return isSafeSyllabusR2Key(value) ? value : "";
        }
        return "";
    }

    private static boolean isSafeSyllabusR2Key(@NonNull String key) {
        if (!key.startsWith("syllabi/") || key.contains("://") || key.contains("?") || key.contains("#")) {
            return false;
        }
        String[] segments = key.split("/", -1);
        if (segments.length < 2) return false;
        for (int i = 1; i < segments.length; i++) {
            String seg = segments[i];
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || !seg.matches("[A-Za-z0-9._-]+")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Pure Java check that a {@code syllabus_url} value points to a real stored PDF vault reference
     * ({@code tg:...}, {@code r2://syllabi/...}, {@code syllabi/...}, or a {@code /syllabus} proxy/preview URL
     * carrying a valid {@code k=}/{@code ref=} vault key). Strictly rejects bare HTML webpage URLs.
     */
    public static boolean isValidStoredSyllabusPdfRef(@Nullable String rawUrl) {
        return !extractCanonicalSyllabusStorageRef(rawUrl).isEmpty();
    }

    /**
     * Validates that the byte buffer begins with the standard PDF magic header {@code %PDF-}.
     */
    public static boolean hasPdfMagicBytes(@Nullable byte[] bytes) {
        if (bytes == null || bytes.length < PDF_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < PDF_MAGIC.length; i++) {
            if (bytes[i] != PDF_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates PDF bytes against the Pack 18.1 / 19 upload contract (15 MB cap + {@code %PDF-} header).
     * Returns {@code ""} when valid, or an exact failure code ({@code "too_large"} / {@code "invalid_pdf_magic"}).
     */
    @NonNull
    public static String validateOfficialPdfBytes(@Nullable byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "invalid_pdf_magic";
        }
        if (bytes.length > OFFICIAL_MAX_PDF_BYTES) {
            return "too_large";
        }
        return hasPdfMagicBytes(bytes) ? "" : "invalid_pdf_magic";
    }

    @NonNull
    public static String formatPdfFileSize(long sizeBytes) {
        if (sizeBytes <= 0L) {
            return "0 B";
        }
        if (sizeBytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0));
        }
        if (sizeBytes >= 1024L) {
            return String.format(Locale.US, "%d KB", Math.round(sizeBytes / 1024.0));
        }
        return sizeBytes + " B";
    }

    /**
     * Validates that the given file exists, is non-empty, and starts with {@code %PDF-}.
     */
    public static boolean isValidPdfFile(@Nullable File file) {
        if (file == null || !file.exists() || !file.isFile() || file.length() < PDF_MAGIC.length) {
            return false;
        }
        byte[] header = new byte[PDF_MAGIC.length];
        try (FileInputStream fis = new FileInputStream(file)) {
            int read = fis.read(header);
            return read == PDF_MAGIC.length && hasPdfMagicBytes(header);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Opens the exam syllabus PDF inside the native in-app {@link EveInAppPdfViewerFragment}.
     * Downloads strictly into private app cache; never writes to public phone storage.
     */
    public static void downloadSyllabusPdf(
            BaseFragment fragment,
            String examId,
            String examName,
            String syllabusUrl,
            String syllabusFileName) {
        openSyllabusInAppViewer(fragment, examId, examName, syllabusUrl, syllabusFileName, null, null);
    }

    public static void downloadSyllabusPdf(
            BaseFragment fragment,
            String examId,
            String examName,
            String syllabusUrl,
            String syllabusFileName,
            @Nullable String expectedSha256,
            @Nullable String ownerScope) {
        openSyllabusInAppViewer(fragment, examId, examName, syllabusUrl, syllabusFileName, expectedSha256, ownerScope);
    }

    /**
     * Opens the exam syllabus PDF inside the native in-app {@link EveInAppPdfViewerFragment}.
     * Downloads strictly into private app cache; never writes to public phone storage.
     */
    public static void openSyllabusPdfDirectly(
            BaseFragment fragment,
            String examId,
            String examName,
            String syllabusUrl,
            String syllabusFileName) {
        openSyllabusInAppViewer(fragment, examId, examName, syllabusUrl, syllabusFileName, null, null);
    }

    public static void openSyllabusPdfDirectly(
            BaseFragment fragment,
            String examId,
            String examName,
            String syllabusUrl,
            String syllabusFileName,
            @Nullable String expectedSha256,
            @Nullable String ownerScope) {
        openSyllabusInAppViewer(fragment, examId, examName, syllabusUrl, syllabusFileName, expectedSha256, ownerScope);
    }

    private static void openSyllabusInAppViewer(
            @Nullable BaseFragment fragment,
            @Nullable String examId,
            @Nullable String examName,
            @Nullable String syllabusUrl,
            @Nullable String syllabusFileName,
            @Nullable String expectedSha256,
            @Nullable String ownerScope) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        EveInAppPdfViewerFragment viewer = EveInAppPdfViewerFragment.forRemoteSyllabus(
                examId, examName, syllabusUrl, syllabusFileName, expectedSha256, ownerScope);
        EveAdminUiChrome.safePresentFragment(fragment, viewer);
    }

    /**
     * Downloads a remote syllabus PDF strictly into {@link Context#getCacheDir()} on a background thread.
     * Validates HTTP 200, safe redirects, non-empty body, {@code %PDF-} magic bytes, and optional
     * expected SHA-256 digest before storing in an account/document-isolated cache file.
     */
    @NonNull
    static File fetchAndValidateSyllabusToCache(
            @NonNull Context context,
            @Nullable String examId,
            @Nullable String examName,
            @Nullable String syllabusUrl,
            @Nullable String syllabusFileName) throws Exception {
        return fetchAndValidateSyllabusToCache(context, examId, examName, syllabusUrl, syllabusFileName, null, null);
    }

    @NonNull
    static File fetchAndValidateSyllabusToCache(
            @NonNull Context context,
            @Nullable String examId,
            @Nullable String examName,
            @Nullable String syllabusUrl,
            @Nullable String syllabusFileName,
            @Nullable String expectedSha256,
            @Nullable String ownerScope) throws Exception {
        if (!TextUtils.isEmpty(syllabusUrl) && !isValidStoredSyllabusPdfRef(syllabusUrl)) {
            throw new IllegalStateException("No valid syllabus PDF is attached to this exam.");
        }
        String pathOrUrl = !TextUtils.isEmpty(syllabusUrl)
                ? syllabusUrl.trim()
                : ("/api/exams/" + (examId != null ? examId.trim() : "") + "/syllabus");
        String resolvedUrl = EveBackendClient.resolveMediaUrl(pathOrUrl);
        if (TextUtils.isEmpty(resolvedUrl)) {
            throw new IllegalStateException("Syllabus PDF URL is unavailable.");
        }

        String safeName = sanitizeFileName(
                !TextUtils.isEmpty(syllabusFileName)
                        ? syllabusFileName
                        : ((!TextUtils.isEmpty(examName) ? examName.trim() : "exam") + "_syllabus"),
                "exam_syllabus");
        String expSha = expectedSha256 != null ? expectedSha256.trim().toLowerCase(Locale.US) : "";
        String identityKey = buildSyllabusCacheIdentityKey(ownerScope, examId, pathOrUrl, expSha);
        String identityPrefix = sha256HexLower(identityKey.getBytes("UTF-8")).substring(0, 12);
        File cacheDir = getPdfExportDir(context);
        File tempFile = new File(cacheDir, identityPrefix + "_" + safeName + ".tmp." + System.currentTimeMillis());
        File finalFile = new File(cacheDir, identityPrefix + "_" + safeName);

        HttpURLConnection conn = null;
        try {
            URL currentUrl = new URL(resolvedUrl);
            int status = 0;
            for (int hop = 0; hop <= 3; hop++) {
                String scheme = currentUrl.getProtocol() != null ? currentUrl.getProtocol().toLowerCase(Locale.US) : "";
                if (!"https".equals(scheme) && !"http".equals(scheme)) {
                    throw new IllegalStateException("Unsupported syllabus PDF URL scheme.");
                }
                conn = (HttpURLConnection) currentUrl.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("Accept", "application/pdf,*/*");
                conn.setRequestProperty(EveBackendClient.HEADER_EVE_CLIENT, EveBackendClient.EVE_CLIENT_VERSION);
                status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (TextUtils.isEmpty(loc) || hop == 3) {
                        throw new IllegalStateException("Syllabus PDF redirect could not be followed safely.");
                    }
                    URL nextUrl = new URL(currentUrl, loc.trim());
                    String nextScheme = nextUrl.getProtocol() != null ? nextUrl.getProtocol().toLowerCase(Locale.US) : "";
                    String nextHost = nextUrl.getHost() != null ? nextUrl.getHost().toLowerCase(Locale.US) : "";
                    if (!"https".equals(nextScheme) || nextHost.isEmpty()
                            || "localhost".equals(nextHost)
                            || nextHost.endsWith(".localhost")
                            || nextHost.endsWith(".local")
                            || nextHost.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) {
                        throw new IllegalStateException("Refusing unsafe redirect for syllabus PDF.");
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                break;
            }
            if (conn == null || status != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException(
                        status == HttpURLConnection.HTTP_NOT_FOUND
                                ? "Syllabus PDF was not found on the server (HTTP 404)."
                                : ("Server returned HTTP " + status));
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            try (InputStream is = conn.getInputStream()) {
                int n;
                while ((n = is.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_PDF_BYTES) {
                        throw new IllegalStateException("Syllabus PDF exceeds the 25 MB limit.");
                    }
                    baos.write(buf, 0, n);
                }
            }
            byte[] bytes = baos.toByteArray();
            if (bytes.length == 0) {
                throw new IllegalStateException("Server returned an empty PDF file.");
            }
            if (!hasPdfMagicBytes(bytes)) {
                throw new IllegalStateException("Server returned invalid or corrupt PDF data (not a valid PDF document).");
            }
            if (expSha.length() == 64) {
                String actualSha = sha256HexLower(bytes);
                if (!expSha.equals(actualSha)) {
                    throw new IllegalStateException("Syllabus PDF integrity check failed (SHA-256 mismatch).");
                }
            }

            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                fos.write(bytes);
                fos.flush();
            }
            if (finalFile.exists()) {
                finalFile.delete();
            }
            if (!tempFile.renameTo(finalFile)) {
                try (FileOutputStream fos = new FileOutputStream(finalFile)) {
                    fos.write(bytes);
                    fos.flush();
                }
                tempFile.delete();
            }
            return finalFile;
        } catch (Exception e) {
            if (tempFile.exists()) {
                tempFile.delete();
            }
            throw e;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * R4: Build account-, exam-, URL-, and digest-isolated cache key so same-filename /
     * same-URL replacement (A -> B) and account A/B/A switches never collide in cache.
     */
    @NonNull
    public static String buildSyllabusCacheIdentityKey(
            @Nullable String ownerScope,
            @Nullable String examId,
            @Nullable String pathOrUrl,
            @Nullable String expectedSha256) {
        String safeOwner = ownerScope != null ? ownerScope.trim() : "";
        String safeExam = examId != null ? examId.trim() : "";
        String safeUrl = pathOrUrl != null ? pathOrUrl.trim() : "";
        String safeSha = expectedSha256 != null ? expectedSha256.trim().toLowerCase(Locale.US) : "";
        return safeOwner + "|" + safeExam + "|" + safeUrl + "|" + safeSha;
    }

    public static boolean matchesFileSha256(@NonNull File file, @NonNull String expectedSha256Lower) {
        String exp = expectedSha256Lower.trim().toLowerCase(Locale.US);
        if (exp.length() != 64 || !file.isFile()) return false;
        try (InputStream is = new java.io.FileInputStream(file)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return exp.equals(sb.toString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    static String sha256HexLower(byte[] bytes) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    /**
     * Generates a Result & Solutions PDF strictly into private app cache and opens it inside
     * {@link EveInAppPdfViewerFragment}. Never writes to public Downloads automatically.
     */
    public static void generateAndExportResultPdf(
            BaseFragment fragment,
            EveExamModels.AttemptResult result,
            String studentName,
            String categoryLabel,
            String cutoffStatusText,
            boolean showHindi) {
        if (fragment == null || fragment.getParentActivity() == null || result == null) {
            return;
        }
        Context appCtx = fragment.getParentActivity().getApplicationContext();
        BulletinFactory.of(fragment).createSimpleBulletin(
                org.telegram.messenger.R.raw.info, "Preparing Result PDF...").show();

        runOnPdfIoExecutor(() -> {
            File outputFile = null;
            String safeName = sanitizeFileName(
                    (!TextUtils.isEmpty(result.examName) ? result.examName : "Result") + "_solutions_" + System.currentTimeMillis(),
                    "eve_result");
            String error = null;
            PdfDocument doc = null;
            try {
                doc = new PdfDocument();
                int pageNum = 1;
                PdfDocument.Page page = doc.startPage(new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNum).create());
                Canvas canvas = page.getCanvas();

                Paint headerBg = new Paint(Paint.ANTI_ALIAS_FLAG);
                headerBg.setColor(Color.rgb(240, 246, 255));
                Paint dividerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                dividerPaint.setColor(Color.rgb(218, 224, 232));
                dividerPaint.setStrokeWidth(1f);

                TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                titlePaint.setColor(Color.rgb(18, 32, 54));
                titlePaint.setTextSize(17f);
                titlePaint.setFakeBoldText(true);

                TextPaint subPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                subPaint.setColor(Color.rgb(66, 78, 96));
                subPaint.setTextSize(11f);

                TextPaint boldPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                boldPaint.setColor(Color.rgb(24, 28, 36));
                boldPaint.setTextSize(11.5f);
                boldPaint.setFakeBoldText(true);

                TextPaint bodyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                bodyPaint.setColor(Color.rgb(42, 46, 54));
                bodyPaint.setTextSize(10.5f);

                TextPaint greenPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                greenPaint.setColor(Color.rgb(22, 130, 72));
                greenPaint.setTextSize(10.5f);
                greenPaint.setFakeBoldText(true);

                TextPaint redPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                redPaint.setColor(Color.rgb(198, 48, 48));
                redPaint.setTextSize(10.5f);
                redPaint.setFakeBoldText(true);

                int contentWidth = PAGE_WIDTH - MARGIN * 2;
                float y = MARGIN;

                float headerH = TextUtils.isEmpty(cutoffStatusText) ? 104f : 122f;
                canvas.drawRoundRect(MARGIN, y, PAGE_WIDTH - MARGIN, y + headerH, 10f, 10f, headerBg);
                canvas.drawText(
                        !TextUtils.isEmpty(result.examName) ? result.examName : "Exam Result & Solutions",
                        MARGIN + 14, y + 26, titlePaint);
                String studentLine = "Student: " + (!TextUtils.isEmpty(studentName) ? studentName : "Student")
                        + "  |  Category: " + (!TextUtils.isEmpty(categoryLabel) ? categoryLabel : "General");
                canvas.drawText(studentLine, MARGIN + 14, y + 46, subPaint);
                String statsLine = String.format(Locale.US,
                        "Score: %s / %d   |   Accuracy: %d%%   |   Right: %d   Wrong: %d   Skipped: %d",
                        formatScore(result.score), result.total, result.getAccuracyPercent(),
                        result.correct, result.wrong, result.unattempted);
                canvas.drawText(statsLine, MARGIN + 14, y + 66, boldPaint);
                String timeDateLine = "Time Taken: " + formatDuration(result.timeTakenSeconds)
                        + "   |   Date: " + new SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.US)
                        .format(new Date(result.timestampMs > 0 ? result.timestampMs : System.currentTimeMillis()));
                canvas.drawText(timeDateLine, MARGIN + 14, y + 86, subPaint);
                if (!TextUtils.isEmpty(cutoffStatusText)) {
                    canvas.drawText("Cutoff Status: " + cutoffStatusText, MARGIN + 14, y + 106, boldPaint);
                }

                y += headerH + 18;
                List<EveExamModels.AttemptAnswerReview> answers = result.answers;
                for (int i = 0; i < answers.size(); i++) {
                    EveExamModels.AttemptAnswerReview ans = answers.get(i);
                    if (ans == null) {
                        continue;
                    }
                    int qNo = ans.number > 0 ? ans.number : (i + 1);
                    String qText = "Q" + qNo + ". " + ans.getLocalizedQuestion(showHindi);
                    StaticLayout qLayout = buildLayout(qText, boldPaint, contentWidth);

                    String yourAns = ans.isUnattempted()
                            ? "Your Answer: Skipped"
                            : "Your Answer: (" + ans.selected + ") " + ans.getLocalizedSelectedText(showHindi);
                    String corrAns = "Correct Answer: (" + ans.correct + ") " + ans.getLocalizedCorrectText(showHindi);
                    StaticLayout yourLayout = buildLayout(yourAns,
                            ans.isUnattempted() ? subPaint : (ans.isCorrect() ? greenPaint : redPaint), contentWidth);
                    StaticLayout corrLayout = buildLayout(corrAns, greenPaint, contentWidth);

                    String expText = ans.getLocalizedExplanation(showHindi);
                    StaticLayout expLayout = !TextUtils.isEmpty(expText)
                            ? buildLayout("Explanation: " + expText, bodyPaint, contentWidth)
                            : null;

                    float blockH = qLayout.getHeight() + yourLayout.getHeight() + corrLayout.getHeight()
                            + (expLayout != null ? expLayout.getHeight() + 4 : 0) + 22f;

                    if (y + blockH > PAGE_HEIGHT - MARGIN - 20) {
                        drawPageFooter(canvas, subPaint, pageNum);
                        doc.finishPage(page);
                        pageNum++;
                        page = doc.startPage(new PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNum).create());
                        canvas = page.getCanvas();
                        y = MARGIN;
                    }

                    canvas.save();
                    canvas.translate(MARGIN, y);
                    qLayout.draw(canvas);
                    canvas.translate(0, qLayout.getHeight() + 4);
                    yourLayout.draw(canvas);
                    canvas.translate(0, yourLayout.getHeight() + 2);
                    corrLayout.draw(canvas);
                    if (expLayout != null) {
                        canvas.translate(0, corrLayout.getHeight() + 4);
                        expLayout.draw(canvas);
                    }
                    canvas.restore();

                    y += blockH - 8f;
                    canvas.drawLine(MARGIN, y, PAGE_WIDTH - MARGIN, y, dividerPaint);
                    y += 10f;
                }

                drawPageFooter(canvas, subPaint, pageNum);
                doc.finishPage(page);

                outputFile = new File(getPdfExportDir(appCtx), safeName);
                try (FileOutputStream fos = new FileOutputStream(outputFile)) {
                    doc.writeTo(fos);
                    fos.flush();
                }
                if (!isValidPdfFile(outputFile)) {
                    outputFile.delete();
                    outputFile = null;
                    throw new IllegalStateException("Generated Result PDF is invalid.");
                }
            } catch (Throwable t) {
                if (outputFile != null && outputFile.exists()) {
                    outputFile.delete();
                }
                outputFile = null;
                error = t.getMessage() != null ? t.getMessage() : "Unable to generate Result PDF.";
            } finally {
                if (doc != null) {
                    try {
                        doc.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            final File finalFile = outputFile;
            final String finalError = error;
            final String finalTitle = !TextUtils.isEmpty(result.examName)
                    ? (result.examName + " Result")
                    : "Result & Solutions";
            AndroidUtilities.runOnUIThread(() -> {
                if (fragment.getParentActivity() == null) {
                    return;
                }
                if (finalFile == null || !finalFile.exists()) {
                    BulletinFactory.of(fragment).createErrorBulletin(
                            finalError != null ? finalError : "Failed to generate Result PDF.").show();
                    return;
                }
                EveInAppPdfViewerFragment viewer = EveInAppPdfViewerFragment.forCachedFile(
                        finalFile, finalTitle, safeName);
                EveAdminUiChrome.safePresentFragment(fragment, viewer);
            });
        }, () -> AndroidUtilities.runOnUIThread(() -> {
            if (fragment.getParentActivity() != null && BulletinFactory.canShowBulletin(fragment)) {
                BulletinFactory.of(fragment).createErrorBulletin("PDF queue is busy — please retry.").show();
            }
        }));
    }

    /**
     * Explicitly copies a validated private-cache PDF into public {@code Downloads/EVE}
     * on a background thread. Called ONLY when the user taps the Download button inside the viewer.
     */
    public static void savePdfToPublicDownloadsAsync(
            @NonNull BaseFragment fragment,
            @NonNull File sourceFile,
            @Nullable String suggestedFileName,
            @Nullable DownloadCallback callback) {
        if (fragment.getParentActivity() == null) {
            if (callback != null) callback.onComplete(false, "Unable to save PDF right now.");
            return;
        }
        final Context appCtx = fragment.getParentActivity().getApplicationContext();
        final String safeName = sanitizePublicDownloadFileName(
                !TextUtils.isEmpty(suggestedFileName) ? suggestedFileName : sourceFile.getName(),
                "EVE Document.pdf");
        runOnPdfIoExecutor(() -> {
            boolean ok = false;
            String msg;
            try {
                if (!isValidPdfFile(sourceFile)) {
                    throw new IllegalStateException("PDF file is corrupt or missing.");
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentResolver resolver = appCtx.getContentResolver();
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                    values.put(MediaStore.Downloads.MIME_TYPE, "application/pdf");
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/EVE");
                    Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) {
                        throw new IllegalStateException("Could not create file in Downloads/EVE.");
                    }
                    try (OutputStream out = resolver.openOutputStream(uri);
                         FileInputStream in = new FileInputStream(sourceFile)) {
                        if (out == null) {
                            throw new IllegalStateException("Could not open Downloads/EVE output stream.");
                        }
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                        }
                        out.flush();
                    }
                    ok = true;
                    msg = "Saved to Downloads/EVE/" + safeName;
                } else {
                    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File eveDir = new File(downloads, "EVE");
                    if (!eveDir.exists()) {
                        eveDir.mkdirs();
                    }
                    File dest = new File(eveDir, safeName);
                    try (FileInputStream in = new FileInputStream(sourceFile);
                         FileOutputStream out = new FileOutputStream(dest)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                        }
                        out.flush();
                    }
                    ok = true;
                    msg = "Saved to Downloads/EVE/" + safeName;
                }
            } catch (Throwable t) {
                msg = t.getMessage() != null && !t.getMessage().trim().isEmpty()
                        ? t.getMessage().trim()
                        : "Could not save PDF to Downloads.";
            }
            final boolean finalOk = ok;
            final String finalMsg = msg;
            AndroidUtilities.runOnUIThread(() -> {
                if (callback != null) {
                    callback.onComplete(finalOk, finalMsg);
                }
            });
        }, () -> AndroidUtilities.runOnUIThread(() -> {
            if (callback != null) {
                callback.onComplete(false, "PDF queue is busy — please retry.");
            }
        }));
    }

    public static void sharePdfFile(@NonNull BaseFragment fragment, @NonNull File file, @Nullable String chooserTitle) {
        sharePdfFile(fragment, file, chooserTitle, null);
    }

    public static void sharePdfFile(
            @NonNull BaseFragment fragment,
            @NonNull File file,
            @Nullable String chooserTitle,
            @Nullable String suggestedFileName) {
        Context context = fragment.getParentActivity();
        if (context == null || !file.exists()) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        final String rawDisplayName = !TextUtils.isEmpty(suggestedFileName)
                ? suggestedFileName
                : (!TextUtils.isEmpty(chooserTitle) ? chooserTitle : file.getName());
        final String safeExamPdfName = sanitizePublicDownloadFileName(rawDisplayName, "Syllabus.pdf");
        runOnPdfIoExecutor(() -> {
            File exportFile = null;
            try {
                if (!isValidPdfFile(file)) {
                    throw new IllegalStateException("Invalid PDF file.");
                }
                File exportDir = getShareExportDir(appCtx);
                File target = new File(exportDir, safeExamPdfName);
                if (!file.getAbsolutePath().equals(target.getAbsolutePath())) {
                    try (FileInputStream in = new FileInputStream(file);
                         FileOutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                        }
                        out.flush();
                    }
                }
                exportFile = target;
            } catch (Throwable ignored) {
                exportFile = null;
            }
            final File finalExportFile = exportFile;
            AndroidUtilities.runOnUIThread(() -> {
                Context act = fragment.getParentActivity();
                if (act == null) {
                    return;
                }
                if (finalExportFile == null || !finalExportFile.exists()) {
                    if (BulletinFactory.canShowBulletin(fragment)) {
                        BulletinFactory.of(fragment).createErrorBulletin("Unable to share PDF file.").show();
                    }
                    return;
                }
                try {
                    Uri uri = FileProvider.getUriForFile(
                            act, ApplicationLoader.getApplicationId() + ".provider", finalExportFile);
                    Intent shareIntent = new Intent(Intent.ACTION_SEND);
                    shareIntent.setType("application/pdf");
                    shareIntent.putExtra(Intent.EXTRA_STREAM, uri);
                    shareIntent.putExtra(Intent.EXTRA_SUBJECT, safeExamPdfName);
                    shareIntent.setClipData(ClipData.newRawUri(safeExamPdfName, uri));
                    shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent chooser = Intent.createChooser(
                            shareIntent, !TextUtils.isEmpty(chooserTitle) ? chooserTitle : "Share PDF");
                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    act.startActivity(chooser);
                } catch (Throwable t) {
                    if (BulletinFactory.canShowBulletin(fragment)) {
                        BulletinFactory.of(fragment).createErrorBulletin("Unable to share PDF file.").show();
                    }
                }
            });
        }, () -> AndroidUtilities.runOnUIThread(() -> {
            if (fragment.getParentActivity() != null && BulletinFactory.canShowBulletin(fragment)) {
                BulletinFactory.of(fragment).createErrorBulletin("PDF queue is busy — please retry.").show();
            }
        }));
    }

    private static void drawPageFooter(Canvas canvas, TextPaint paint, int pageNum) {
        canvas.drawText("EVE Exam Prep \u2022 Page " + pageNum, MARGIN, PAGE_HEIGHT - 16, paint);
    }

    @SuppressWarnings("deprecation")
    private static StaticLayout buildLayout(String text, TextPaint paint, int width) {
        String safe = text != null ? text : "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return StaticLayout.Builder.obtain(safe, 0, safe.length(), paint, Math.max(40, width))
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(2f, 1.05f)
                    .build();
        }
        return new StaticLayout(safe, paint, Math.max(40, width), Layout.Alignment.ALIGN_NORMAL, 1.05f, 2f, false);
    }

    private static String formatScore(double score) {
        if (Math.abs(score - Math.rint(score)) < 0.005) {
            return String.format(Locale.US, "%d", (long) Math.rint(score));
        }
        return String.format(Locale.US, "%.2f", score);
    }

    private static String formatDuration(int totalSeconds) {
        int sec = Math.max(0, totalSeconds);
        int mins = sec / 60;
        int rem = sec % 60;
        return String.format(Locale.US, "%dm %02ds", mins, rem);
    }
}
