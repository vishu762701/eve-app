package org.telegram.ui.eve.admin;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure Java 8 coordinator for EVE Phase 3 exam search, decoupled official discovery,
 * honest actionable error classification, and save-during-discovery safety.
 * Zero Android UI/network/storage dependencies (100% JVM unit-testable).
 */
public final class EveExamDiscoveryCoordinator {

    public static final String STATE_SEARCHING_OFFICIAL = "SEARCHING_OFFICIAL";
    public static final String STATE_EXAM_SELECTION_REQUIRED = "EXAM_SELECTION_REQUIRED";
    public static final String STATE_PAPER_SELECTION_REQUIRED = "PAPER_SELECTION_REQUIRED";
    public static final String STATE_FETCHING_DOCUMENT = "FETCHING_DOCUMENT";
    public static final String STATE_VERIFYING_SCAN = "VERIFYING_SCAN";
    public static final String STATE_VERIFIED_ATTACHED = "VERIFIED_ATTACHED";
    public static final String STATE_METADATA_REVIEW_REQUIRED = "METADATA_REVIEW_REQUIRED";
    public static final String STATE_SCAN_REVIEW_REQUIRED = "SCAN_REVIEW_REQUIRED";
    public static final String STATE_PORTAL_INTERACTION_REQUIRED = "PORTAL_INTERACTION_REQUIRED";
    public static final String STATE_HTML_ONLY = "HTML_ONLY";
    public static final String STATE_OFFICIAL_SOURCE_UNAVAILABLE = "OFFICIAL_SOURCE_UNAVAILABLE";
    public static final String STATE_PROVIDER_LIMIT_REACHED = "PROVIDER_LIMIT_REACHED";
    public static final String STATE_AUTH_REQUIRED = "AUTH_REQUIRED";
    public static final String STATE_PERMISSION_DENIED = "PERMISSION_DENIED";
    public static final String STATE_DOCUMENT_REJECTED = "DOCUMENT_REJECTED";
    public static final String STATE_DOCUMENT_SUPERSEDED = "DOCUMENT_SUPERSEDED";

    public static final long SUGGEST_CACHE_TTL_MS = 30_000L;
    public static final long CATALOG_AUTO_SEARCH_DEBOUNCE_MS = 400L;
    public static final long OFFICIAL_AUTO_SEARCH_DEBOUNCE_MS = 1_500L;
    public static final long IME_COMPOSE_SETTLE_MS = 450L;

    /**
     * EVE-4B Batch 2.0 (R1): IME-safe suggest scheduling decision.
     * Single-word composing spans on Gboard/Samsung (e.g., "Jee", "Neet") MUST NEVER
     * silently drop suggestions forever — schedule bounded idle runs while composing,
     * and reschedule immediately when composition commits.
     */
    public static final class SuggestScheduleDecision {
        public final boolean shouldScheduleCatalog;
        public final long catalogDelayMs;
        public final boolean shouldScheduleIdentity;
        public final long identityDelayMs;
        public final boolean deferredForComposing;

        public SuggestScheduleDecision(
                boolean shouldScheduleCatalog,
                long catalogDelayMs,
                boolean shouldScheduleIdentity,
                long identityDelayMs,
                boolean deferredForComposing) {
            this.shouldScheduleCatalog = shouldScheduleCatalog;
            this.catalogDelayMs = Math.max(0L, catalogDelayMs);
            this.shouldScheduleIdentity = shouldScheduleIdentity;
            this.identityDelayMs = Math.max(0L, identityDelayMs);
            this.deferredForComposing = deferredForComposing;
        }
    }

    @NonNull
    public static SuggestScheduleDecision decideSuggestSchedule(
            @Nullable String rawQuery,
            boolean isComposing,
            boolean hasMatchingCachedCatalog,
            boolean adminAvailable,
            int minChars) {
        String clean = rawQuery != null ? rawQuery.replaceAll("\\s+", " ").trim() : "";
        if (clean.length() < Math.max(1, minChars)) {
            return new SuggestScheduleDecision(false, 0L, false, 0L, false);
        }
        long catDelay = isComposing
                ? Math.max(CATALOG_AUTO_SEARCH_DEBOUNCE_MS, IME_COMPOSE_SETTLE_MS)
                : CATALOG_AUTO_SEARCH_DEBOUNCE_MS;
        boolean scheduleCatalog = !hasMatchingCachedCatalog;
        boolean scheduleIdentity = adminAvailable && isEligibleForAutoOnlineSearch(clean);
        long idDelay = OFFICIAL_AUTO_SEARCH_DEBOUNCE_MS;
        return new SuggestScheduleDecision(scheduleCatalog, catDelay, scheduleIdentity, idDelay, isComposing);
    }

    /**
     * EVE-4B Batch 2.0 (R1): Never let an empty, 429, or error online response wipe out
     * already-rendered valid Exam Identity Cards for the same query.
     */
    public static boolean shouldPreserveCardsOnOnlineFailure(
            int renderedCardCount,
            @Nullable String currentNormalizedQuery,
            @Nullable String responseNormalizedQuery) {
        if (renderedCardCount <= 0) return false;
        String cur = normalizeQuery(currentNormalizedQuery);
        String resp = normalizeQuery(responseNormalizedQuery);
        if (cur.isEmpty() || resp.isEmpty()) return renderedCardCount > 0;
        return cur.equals(resp);
    }

    /**
     * Sanitized diagnostic line (zero raw queries, secrets, cookies, or signed URLs).
     */
    @NonNull
    public static String formatSafeSuggestDiagnostics(
            boolean eligible,
            boolean composing,
            int catalogCount,
            int identityCount,
            int httpStatus,
            @Nullable String outcome) {
        String safeOutcome = outcome != null ? outcome.replaceAll("[^a-zA-Z0-9_\\-]", "") : "unknown";
        if (safeOutcome.length() > 32) safeOutcome = safeOutcome.substring(0, 32);
        return "elig=" + (eligible ? 1 : 0)
                + " comp=" + (composing ? 1 : 0)
                + " cat=" + Math.max(0, catalogCount)
                + " id=" + Math.max(0, identityCount)
                + " http=" + httpStatus
                + " out=" + safeOutcome;
    }

    /**
     * EVE-4B-BATCH-1.7 R12: Stage 2 auto online search accepts 3+ meaningful Unicode letters/digits
     * with at least one Unicode letter, case-insensitively (e.g., Jee, jee, SAT, Sat, Cat, Ras, JLPT N3,
     * Hindi/Japanese/Tamil scripts). Rejects numeric-only, punctuation-only, and invisible-character noise.
     */
    public static boolean isEligibleForAutoOnlineSearch(@Nullable String rawQuery) {
        if (rawQuery == null) return false;
        String cleaned = rawQuery.replaceAll("[\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF]", "").trim();
        if (cleaned.isEmpty()) return false;
        int meaningfulCount = 0;
        boolean hasLetter = false;
        for (int i = 0; i < cleaned.length(); ) {
            int cp = cleaned.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetter(cp)) {
                hasLetter = true;
                meaningfulCount++;
            } else if (Character.isDigit(cp)) {
                meaningfulCount++;
            } else if (Character.getType(cp) == Character.NON_SPACING_MARK
                    || Character.getType(cp) == Character.COMBINING_SPACING_MARK) {
                // Combining marks attach to base letters; do not inflate length independently.
                continue;
            }
        }
        return hasLetter && meaningfulCount >= 3;
    }

    /**
     * EVE-4B-1.6 R8: Only allowlisted trusted official portals open inside EveOfficialPortalWebViewSheet.
     * General public-web pages MUST open in VERBATIM Telegram Browser.java (zero EVE cookies/tokens).
     */
    public static boolean shouldOpenInOfficialPortalWebView(@Nullable String rawUrl) {
        return org.telegram.ui.eve.exams.EvePdfHelper.isAllowlistedOfficialUrl(rawUrl);
    }

    public enum SaveDiscoveryDecision {
        PROCEED,
        WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT
    }

    public enum SuggestCacheDecision {
        FETCH,
        RETURN_CACHED,
        SKIP_IN_FLIGHT
    }

    public enum OfficialUrlKind {
        EMPTY,
        HOMEPAGE,
        LISTING_PAGE,
        DIRECT_DOCUMENT,
        CANDIDATE_URL
    }

    public interface ChoiceSelectedListener {
        void onSelected(@NonNull String choice);
    }

    private EveExamDiscoveryCoordinator() {
    }

    /**
     * Normalize English/Hindi exam search queries: trim, collapse spaces, convert
     * Devanagari digits (०-९ -> 0-9), and normalize Roman paper numerals (Paper II -> paper 2).
     * Reuses {@link EveAdminExamEditorHelper#normalizeDevanagariDigits(String)}.
     */
    @NonNull
    public static String normalizeQuery(@Nullable String raw) {
        String s = EveAdminExamEditorHelper.normalizeDevanagariDigits(raw)
                .replaceAll("[\\u200B-\\u200D\\uFEFF]", "")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.US);
        if (s.isEmpty()) return "";
        s = s.replaceAll("\\bpaper\\s+iv\\b", "paper 4");
        s = s.replaceAll("\\bpaper\\s+iii\\b", "paper 3");
        s = s.replaceAll("\\bpaper\\s+ii\\b", "paper 2");
        s = s.replaceAll("\\bpaper\\s+i\\b", "paper 1");
        s = s.replaceAll("\\bpaper\\s+v\\b", "paper 5");
        return s.replaceAll("\\s+", " ").trim();
    }

    /**
     * R2: Evaluate autocomplete cache/in-flight state so a skipped request always
     * has an accountable delivery path (either re-rendering cached results or awaiting
     * the active matching in-flight request).
     */
    @NonNull
    public static SuggestCacheDecision evaluateSuggestCache(
            @Nullable String rawQuery,
            @Nullable String inFlightNormalizedQuery,
            @Nullable String lastCompletedNormalizedQuery,
            boolean hasCachedResult,
            long nowMs,
            long lastCompletedAtMs,
            long ttlMs) {
        String norm = normalizeQuery(rawQuery);
        if (norm.isEmpty()) {
            return SuggestCacheDecision.SKIP_IN_FLIGHT;
        }
        if (inFlightNormalizedQuery != null && norm.equals(inFlightNormalizedQuery)) {
            return SuggestCacheDecision.SKIP_IN_FLIGHT;
        }
        if (hasCachedResult
                && lastCompletedNormalizedQuery != null
                && norm.equals(lastCompletedNormalizedQuery)
                && lastCompletedAtMs > 0L
                && (nowMs - lastCompletedAtMs) >= 0L
                && (nowMs - lastCompletedAtMs) < Math.max(0L, ttlMs)) {
            return SuggestCacheDecision.RETURN_CACHED;
        }
        return SuggestCacheDecision.FETCH;
    }

    /**
     * R1: Honest banner status when showing deterministic fallback suggestions
     * returned alongside HTTP 429/503 or degraded AI enrichment.
     */
    @NonNull
    public static String honestFallbackBannerStatus(
            int count,
            int httpStatus,
            @Nullable String aiEnrichmentStatus,
            long retryAfterMs) {
        String baseCount = count + (count == 1 ? " fallback suggestion" : " fallback suggestions");
        String st = aiEnrichmentStatus != null ? aiEnrichmentStatus.trim().toLowerCase(Locale.US) : "";
        if (httpStatus == 429 || "rate_limited".equals(st)) {
            long sec = retryAfterMs > 0L ? Math.max(1L, (retryAfterMs + 999L) / 1000L) : 0L;
            return sec > 0L
                    ? baseCount + " (rate limited, retry in " + sec + "s) \u00b7 Verify after selection"
                    : baseCount + " (rate limited) \u00b7 Verify after selection";
        }
        if ("timeout".equals(st)) {
            return baseCount + " (AI delayed) \u00b7 Verify after selection";
        }
        return baseCount + " (AI unavailable) \u00b7 Verify after selection";
    }

    /**
     * R8: Decouple official PDF discovery from Gemini lookup enrichment.
     * Whenever a valid selected exam identity exists and discovery is not already
     * staged/in-flight for that identity, start independent official discovery even
     * if Gemini timed out, errored, or returned groundingUnavailable/empty output.
     */
    public static boolean shouldStartIndependentDiscovery(
            @Nullable String selectedOfficialName,
            boolean alreadyStagedOrInFlight,
            boolean lookupReturnedEnrichment) {
        if (selectedOfficialName == null || selectedOfficialName.trim().isEmpty()) {
            return false;
        }
        if (alreadyStagedOrInFlight) {
            return false;
        }
        return !lookupReturnedEnrichment;
    }

    /**
     * R13: Prevent silent attachment omission when the admin taps Save while
     * AI lookup or official PDF staging is actively running.
     */
    @NonNull
    public static SaveDiscoveryDecision evaluateSaveDuringDiscovery(
            boolean stagingBusy,
            boolean lookupInFlight,
            boolean hasStagedPdf,
            boolean hasExistingPdf) {
        if (stagingBusy || lookupInFlight) {
            return SaveDiscoveryDecision.WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT;
        }
        return SaveDiscoveryDecision.PROCEED;
    }

    /**
     * R7: Honest, actionable, user-safe error messages without exposing raw
     * provider exceptions, API keys, or internal URLs.
     */
    @NonNull
    public static String classifyHonestError(int httpStatus, @Nullable String serverMessage) {
        return classifyHonestErrorWithDiagnostics(httpStatus, serverMessage, "", "", "", -1);
    }

    /**
     * EVE-4B Batch 2.2 (R3): Surface sanitized runtime diagnostics (endpoint, safe errorCode,
     * requestId, configuredKeyCount — never secrets, JWTs, or raw queries) so real HTTP 503
     * causes are transparent and never masked behind generic text.
     */
    @NonNull
    public static String classifyHonestErrorWithDiagnostics(
            int httpStatus,
            @Nullable String serverMessage,
            @Nullable String endpoint,
            @Nullable String errorCode,
            @Nullable String requestId,
            int configuredKeyCount) {
        String safeCode = sanitizeDiagToken(errorCode);
        String safeEndpoint = sanitizeDiagToken(endpoint);
        String safeReqId = sanitizeDiagToken(requestId);
        StringBuilder diagSuffix = new StringBuilder();
        if (!safeCode.isEmpty() || !safeEndpoint.isEmpty() || configuredKeyCount >= 0 || !safeReqId.isEmpty()) {
            diagSuffix.append(" [");
            boolean needSep = false;
            if (!safeCode.isEmpty()) {
                diagSuffix.append(safeCode);
                needSep = true;
            }
            if (!safeEndpoint.isEmpty()) {
                if (needSep) diagSuffix.append(" \u00b7 ");
                diagSuffix.append(safeEndpoint);
                needSep = true;
            }
            if (configuredKeyCount >= 0) {
                if (needSep) diagSuffix.append(" \u00b7 ");
                diagSuffix.append("keys=").append(configuredKeyCount);
                needSep = true;
            }
            if (!safeReqId.isEmpty()) {
                if (needSep) diagSuffix.append(" \u00b7 ");
                diagSuffix.append("id=").append(safeReqId.length() > 12 ? safeReqId.substring(0, 12) : safeReqId);
            }
            diagSuffix.append(']');
        }
        if (httpStatus == 0) {
            return "Network unavailable \u2014 check connection and tap Retry." + diagSuffix;
        }
        if (httpStatus == 401) {
            return "Authentication expired \u2014 please sign in again." + diagSuffix;
        }
        if (httpStatus == 403) {
            return "Permission denied \u2014 manage_exams access is required." + diagSuffix;
        }
        if (httpStatus == 404) {
            return "Official document unavailable at the listed address." + diagSuffix;
        }
        if (httpStatus == 413) {
            return "Official PDF exceeds the 15 MB upload limit." + diagSuffix;
        }
        if (httpStatus == 429) {
            return "Rate limit reached \u2014 wait briefly or continue with official discovery." + diagSuffix;
        }
        if (httpStatus == 504) {
            return "Examination lookup delayed \u2014 retry or continue with official discovery." + diagSuffix;
        }
        if (httpStatus == 200 && !safeCode.isEmpty()) {
            String upperCode = safeCode.toUpperCase(Locale.US);
            String base;
            if ("AI_NOT_CONFIGURED".equals(upperCode)) {
                base = "AI enrichment not configured \u2014 showing official matches.";
            } else if (upperCode.contains("TIMEOUT")) {
                base = "AI enrichment timed out \u2014 showing official matches.";
            } else if (upperCode.contains("RATE_LIMIT")) {
                base = "AI rate limit reached \u2014 showing official matches.";
            } else {
                base = "Showing official matches (AI fallback).";
            }
            return base + diagSuffix;
        }
        if (httpStatus == 502 || httpStatus == 503) {
            String base;
            if ("AI_NOT_CONFIGURED".equalsIgnoreCase(safeCode)) {
                base = "AI enrichment not configured (503) \u2014 official discovery remains active.";
            } else if ("RATE_LIMIT_EXCEEDED".equalsIgnoreCase(safeCode) || safeCode.toUpperCase(Locale.US).contains("RATE_LIMIT")) {
                base = "Service rate limit temporarily unavailable (503) \u2014 retry shortly.";
            } else if (safeCode.toUpperCase(Locale.US).contains("AUTH")) {
                base = "Authentication service temporarily unavailable (503) \u2014 retry shortly.";
            } else {
                base = "Official authority or enrichment service temporarily unavailable \u2014 retry available.";
            }
            return base + diagSuffix;
        }
        String clean = sanitizeServerErrorMessage(serverMessage);
        if (!clean.isEmpty()) {
            return clean + diagSuffix;
        }
        return "Request could not complete \u2014 retry available." + diagSuffix;
    }

    @NonNull
    private static String sanitizeDiagToken(@Nullable String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 64) return "";
        if (s.contains("AIza") || s.contains("Bearer ") || s.contains("eyJ")
                || s.contains("http://") || s.contains("https://")
                || s.contains("?query=") || s.contains("\n") || s.contains("\r")) {
            return "";
        }
        return s.replaceAll("[^A-Za-z0-9_./:-]", "");
    }

    @NonNull
    private static String sanitizeServerErrorMessage(@Nullable String serverMessage) {
        String clean = serverMessage != null ? serverMessage.trim() : "";
        if (!clean.isEmpty() && clean.length() <= 160
                && !clean.contains("AIza")
                && !clean.contains("Bearer ")
                && !clean.contains("eyJ")
                && !clean.contains("http://")
                && !clean.contains("https://")) {
            return clean;
        }
        return "";
    }

    /**
     * R31: Returns true for bare website homepages (e.g. "https://police.rajasthan.gov.in/"
     * or "/index.html") that may seed discovery but MUST NEVER masquerade as a syllabus URL.
     */
    public static boolean isBareHomepageUrl(@Nullable String rawUrl) {
        if (rawUrl == null) return false;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return false;
        try {
            java.net.URI uri = new java.net.URI(trimmed);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.US) : "";
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return false;
            }
            String path = uri.getPath() != null ? uri.getPath().trim().toLowerCase(Locale.US) : "";
            String query = uri.getQuery() != null ? uri.getQuery().trim() : "";
            if (!query.isEmpty()) {
                return false;
            }
            if (path.isEmpty() || "/".equals(path)) {
                return true;
            }
            return "/index.html".equals(path)
                    || "/index.htm".equals(path)
                    || "/index.php".equals(path)
                    || "/index.aspx".equals(path)
                    || "/default.aspx".equals(path)
                    || "/home".equals(path)
                    || "/home.aspx".equals(path)
                    || "/home.html".equals(path);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * R6: Classify an official URL into EMPTY, HOMEPAGE, LISTING_PAGE, DIRECT_DOCUMENT,
     * or generic CANDIDATE_URL. Never treats a bare homepage or HTML listing page as a PDF.
     * Supports extensionless document-delivery endpoints (/download, /getfile, /document/,
     * /api/exams/.../syllabus, tg:...) whose final MIME/bytes are verified server-side.
     */
    @NonNull
    public static OfficialUrlKind classifyOfficialUrl(@Nullable String rawUrl) {
        if (rawUrl == null) return OfficialUrlKind.EMPTY;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return OfficialUrlKind.EMPTY;
        if (trimmed.startsWith("tg:")) return OfficialUrlKind.DIRECT_DOCUMENT;
        if (isBareHomepageUrl(trimmed)) return OfficialUrlKind.HOMEPAGE;
        String lower = trimmed.toLowerCase(Locale.US);
        if (lower.matches(".*\\.pdf([?#&].*)?$")
                || lower.contains(".pdf?")
                || lower.contains("/static/syllabus/")
                || lower.contains("/uploads/")
                || lower.contains("/api/exams/") && lower.contains("/syllabus")
                || lower.contains("/getfile")
                || lower.contains("/download") && (lower.contains("id=") || lower.contains("file=") || lower.contains("doc="))
                || lower.contains("/document/")
                || lower.contains("?file=")
                || lower.contains("&file=")
                || lower.contains("?doc=")
                || lower.contains("&doc=")) {
            if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".aspx")
                    || lower.endsWith(".php") || lower.endsWith(".jsp")) {
                return OfficialUrlKind.LISTING_PAGE;
            }
            return OfficialUrlKind.DIRECT_DOCUMENT;
        }
        try {
            java.net.URI uri = new java.net.URI(trimmed);
            String path = uri.getPath() != null ? uri.getPath().trim().toLowerCase(Locale.US) : "";
            String query = uri.getQuery() != null ? uri.getQuery().trim() : "";
            if (query.isEmpty() && (
                    path.endsWith("/recruitment") || path.endsWith("/recruitment/")
                    || path.endsWith("/recruitments") || path.endsWith("/recruitments/")
                    || path.endsWith("/syllabus") || path.endsWith("/syllabus/")
                    || path.endsWith("/syllabi") || path.endsWith("/syllabi/")
                    || path.endsWith("/active-exams") || path.endsWith("/active-exams/")
                    || path.endsWith("/examinations") || path.endsWith("/examinations/")
                    || path.endsWith("/vacancies") || path.endsWith("/vacancies/")
                    || path.endsWith("/notifications") || path.endsWith("/notifications/")
                    || path.endsWith("/careers") || path.endsWith("/careers/")
                    || path.endsWith("/downloads") || path.endsWith("/downloads/")
                    || path.endsWith(".html") || path.endsWith(".htm")
                    || path.endsWith(".aspx") || path.endsWith(".php") || path.endsWith(".jsp"))) {
                return OfficialUrlKind.LISTING_PAGE;
            }
        } catch (Throwable ignored) {
            return OfficialUrlKind.CANDIDATE_URL;
        }
        return OfficialUrlKind.CANDIDATE_URL;
    }

    /**
     * R31/R6: Returns true for direct document URLs (including extensionless verified
     * document-delivery endpoints), never bare homepages or HTML listing pages.
     */
    public static boolean isDirectDocumentUrl(@Nullable String rawUrl) {
        return classifyOfficialUrl(rawUrl) == OfficialUrlKind.DIRECT_DOCUMENT;
    }

    /**
     * R31/R6: Select strictly a direct syllabus document URL — NEVER fall back to
     * officialWebsiteUrl, a bare homepage, or an HTML listing page.
     */
    @NonNull
    public static String selectDirectSyllabusUrl(@Nullable String officialSyllabusUrl, @Nullable String officialWebsiteUrl) {
        String syl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
        if (isDirectDocumentUrl(syl)) {
            return syl;
        }
        return "";
    }

    /**
     * R10: Compare full canonical examination identity rather than officialName alone.
     * Any differing populated dimension (board, name, dept, post, level, stage, paper,
     * subject, or cycle year) is treated as a distinct examination identity.
     */
    public static boolean isSameCanonicalIdentity(
            @Nullable String curBoard, @Nullable String curName, @Nullable String curDept,
            @Nullable String curPost, @Nullable String curLevel, @Nullable String curStage,
            @Nullable String curPaper, @Nullable String curSubject, int curYear,
            @Nullable String nextBoard, @Nullable String nextName, @Nullable String nextDept,
            @Nullable String nextPost, @Nullable String nextLevel, @Nullable String nextStage,
            @Nullable String nextPaper, @Nullable String nextSubject, int nextYear) {
        if (!sameDim(curName, nextName)) return false;
        if (!sameDim(curBoard, nextBoard)) return false;
        if (!sameDim(curDept, nextDept)) return false;
        if (!sameDim(curPost, nextPost)) return false;
        if (!sameDim(curLevel, nextLevel)) return false;
        if (!sameDim(curStage, nextStage)) return false;
        if (!sameDim(curPaper, nextPaper)) return false;
        if (!sameDim(curSubject, nextSubject)) return false;
        if (curYear >= 1990 && nextYear >= 1990 && curYear != nextYear) return false;
        return true;
    }

    private static boolean sameDim(@Nullable String a, @Nullable String b) {
        String na = a != null ? normalizeQuery(a) : "";
        String nb = b != null ? normalizeQuery(b) : "";
        if (na.isEmpty() || nb.isEmpty()) return true;
        return na.equals(nb);
    }

    /**
     * R14: Strict identity compatibility for automatic verified document attachment.
     * Unlike partial enrichment, missing identity on either side when the other side is
     * populated does NOT establish positive compatibility.
     */
    public static boolean isStrictCanonicalIdentityCompatible(
            @Nullable String curBoard, @Nullable String curName, @Nullable String curDept,
            @Nullable String curPost, @Nullable String curLevel, @Nullable String curStage,
            @Nullable String curPaper, @Nullable String curSubject, int curYear,
            @Nullable String nextBoard, @Nullable String nextName, @Nullable String nextDept,
            @Nullable String nextPost, @Nullable String nextLevel, @Nullable String nextStage,
            @Nullable String nextPaper, @Nullable String nextSubject, int nextYear) {
        if (!strictSameDim(curName, nextName, true)) return false;
        if (!strictSameDim(curBoard, nextBoard, false)) return false;
        if (!strictSameDim(curDept, nextDept, false)) return false;
        if (!strictSameDim(curPost, nextPost, false)) return false;
        if (!strictSameDim(curLevel, nextLevel, false)) return false;
        if (!strictSameDim(curStage, nextStage, false)) return false;
        if (!strictSameDim(curPaper, nextPaper, false)) return false;
        if (!strictSameDim(curSubject, nextSubject, false)) return false;
        if (curYear >= 1990 && nextYear >= 1990 && curYear != nextYear) return false;
        if ((curYear >= 1990) != (nextYear >= 1990)) return false;
        return true;
    }

    private static boolean strictSameDim(@Nullable String a, @Nullable String b, boolean required) {
        String na = a != null ? normalizeQuery(a) : "";
        String nb = b != null ? normalizeQuery(b) : "";
        if (required && (na.isEmpty() || nb.isEmpty())) return false;
        if (na.isEmpty() && nb.isEmpty()) return true;
        if (na.isEmpty() || nb.isEmpty()) return false;
        return na.equals(nb);
    }

    /**
     * R18: Allow device-side India-IP fallback strictly for eligible official portal
     * retrieval failures. Never trigger on admin permission denials (API HTTP 403),
     * auth expiry (401), quota/rate limits (429), invalid requests (400), oversized PDFs (413),
     * AI unavailable (503), budget exhaustion, or verification rejections.
     */
    /**
     * EVE-P3-4A R3: Exclude denied press-note, result, answer-key, admit-card, cutoff,
     * interview, physical/medical/DV, and withdrawn/superseded/revoked URLs before
     * device-side portal fallback consumes fetch budget.
     * Decodes percent-encoded characters safely and matches `_`-delimited filenames.
     */
    private static final java.util.regex.Pattern FALLBACK_DENY_PATH_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?:^|[^a-z0-9\\u0900-\\u097f])(?:press[\\s_%-]*notes?|press[\\s_%-]*releases?|प्रेस[\\s_%-]*नोट|results?|परिणाम|admit[\\s_%-]*cards?|hall[\\s_%-]*tickets?|प्रवेश[\\s_%-]*पत्र|answer[\\s_%-]*keys?|उत्तर[\\s_%-]*कुंजी|cut[\\s_%-]*offs?|merit[\\s_%-]*lists?|score[\\s_%-]*cards?|interviews?|साक्षात्कार|physical[\\s_%-]*(?:efficiency|standard|measurement|endurance|test)|pet[\\s_%-]*\\/?[\\s_%-]*pst|doc(?:ument)?[\\s_%-]*verif(?:ication)?|medical[\\s_%-]*(?:exam(?:ination)?|test)|withdrawn|cancell?ed|superseded|revoked|निरस्त|रद्द)(?:$|[^a-z0-9\\u0900-\\u097f])",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    @NonNull
    private static String safeDecodeForDenyCheck(@NonNull String rawUrl) {
        try {
            return java.net.URLDecoder.decode(rawUrl, "UTF-8");
        } catch (Throwable ignored) {
            return rawUrl;
        }
    }

    @NonNull
    public static List<String> filterEligibleFallbackUrls(@Nullable List<String> urls) {
        if (urls == null || urls.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        for (String raw : urls) {
            if (raw == null) continue;
            String u = raw.trim();
            if (u.isEmpty() || !u.toLowerCase(Locale.US).startsWith("https://")) continue;
            String decoded = safeDecodeForDenyCheck(u);
            if (FALLBACK_DENY_PATH_PATTERN.matcher(decoded).find()) continue;
            if (!out.contains(u)) {
                out.add(u);
            }
        }
        return out;
    }

    /**
     * EVE-P3-4A R1: Honest label for catalog-search result sourceCategory.
     * Directory seeds and curated rows NEVER claim authoritative verified status.
     */
    @NonNull
    public static String honestCatalogSourceBadge(@Nullable String sourceCategory) {
        String s = sourceCategory != null ? sourceCategory.trim().toLowerCase(Locale.US) : "";
        if ("vault_verified".equals(s)) return "Verified Vault";
        if ("admin_curated".equals(s)) return "Catalog";
        if ("adapter_listing".equals(s)) return "Official Portal";
        return "Board Seed";
    }

    /**
     * EVE-P3-4A R1: Keep account-scoped offline catalog fallback strictly on transient
     * network/server failures — never hide auth/permission denials (401/403).
     */
    public static boolean shouldKeepOfflineCatalogFallback(int httpStatus) {
        return httpStatus != 401 && httpStatus != 403;
    }

    /**
     * EVE-4B-1.5 R4: Pure category inference matching backend examDiscoveryBudget.ts.
     * Returns empty string "" (neutral) when unknown.
     */
    @NonNull
    public static String inferCategoryFromIdentity(@Nullable String raw) {
        String s = normalizeQuery(raw);
        if (s.isEmpty()) return "";
        if (s.matches(".*\\b(school lecturer|senior teacher|primary teacher|assistant professor|reet|rtet|ctet|tet|pgt|tgt|prt|1st\\s*grade|2nd\\s*grade)\\b.*")
                || (s.matches(".*\\b(rpsc|rajasthan|teacher|lecturer|school|adhyapak|shikshak)\\b.*")
                && s.matches(".*\\b(grade\\s*[12]|first\\s*grade|second\\s*grade)\\b.*"))
                || s.contains("\u0935\u094d\u092f\u093e\u0916\u094d\u092f\u093e\u0924\u093e")
                || s.contains("\u0905\u0927\u094d\u092f\u093e\u092a\u0915")) {
            return "Teaching";
        }
        if (s.matches(".*\\b(police|constable|sub[\\s_-]*inspector|si|bsf|cisf|crpf|nda|cds|afcat|army|navy|air\\s*force|defence|defense|jail\\s*prahari|forest\\s*guard)\\b.*")
                || s.contains("\u092a\u0941\u0932\u093f\u0938")
                || s.contains("\u0915\u093e\u0902\u0938\u094d\u091f\u0947\u092c\u0932")) {
            return "Police & Defence";
        }
        if (s.matches(".*\\b(ras|rts|state pcs|uppsc|bpsc|mppsc|gpsc|mpsc|kpsc|tnpsc|opsc|keralapsc)\\b.*")) {
            return "RAS / State PCS";
        }
        if (s.matches(".*\\b(upsc|civil services|ias|ips|ifs|capf)\\b.*")) {
            return "UPSC / Civil Services";
        }
        if (s.matches(".*\\b(ssc|cgl|chsl|mts|cpo|steno)\\b.*")) {
            return "SSC";
        }
        if (s.matches(".*\\b(rrb|railway|ntpc|alp|group\\s*d)\\b.*")) {
            return "Railways";
        }
        if (s.matches(".*\\b(ibps|sbi|rbi|nabard|bank\\s*po|bank\\s*clerk|banking)\\b.*")) {
            return "Banking";
        }
        if (s.matches(".*\\b(neet|jee|gate|aiims|nmc)\\b.*")) {
            return "Medical & Engineering";
        }
        if (s.matches(".*\\b(cuet|ugc\\s*net|cat|clat|ignou|university entrance)\\b.*")) {
            return "University Entrance";
        }
        return "";
    }

    public static boolean isEligibleForDevicePortalFallback(
            @Nullable String serverFailureReason,
            int apiHttpStatus) {
        if (apiHttpStatus == 400 || apiHttpStatus == 401 || apiHttpStatus == 403
                || apiHttpStatus == 413 || apiHttpStatus == 429 || apiHttpStatus == 432 || apiHttpStatus == 503) {
            return false;
        }
        String r = serverFailureReason != null ? serverFailureReason.trim().toLowerCase(Locale.US) : "";
        if (r.isEmpty()) {
            return false;
        }
        if ("provider_limit_reached".equals(r) || "quota_exceeded".equals(r)
                || "auth_expired".equals(r) || "admin_forbidden".equals(r)
                || "doc_gate_rejected".equals(r) || "non_pdf_html".equals(r)
                || "budget_exhausted".equals(r) || "ai_not_configured".equals(r)) {
            return false;
        }
        return "http_403_waf".equals(r)
                || "http_5xx".equals(r)
                || "ssl_error".equals(r)
                || "timeout".equals(r)
                || "network_error".equals(r);
    }

    /**
     * R34: Once an unambiguous non-bundle exam identity is selected, overlap independent
     * official discovery alongside AI credential enrichment instead of waiting 32s sequentially.
     * Bundles wait for multi-paper disambiguation before attaching a document.
     */
    public static boolean shouldStartParallelDiscoveryOnSuggestion(
            @Nullable String officialName,
            boolean isBundle,
            boolean alreadyStagedOrInFlight) {
        if (isBundle || alreadyStagedOrInFlight) {
            return false;
        }
        return officialName != null && !officialName.trim().isEmpty();
    }

    /**
     * EVE-4B R6: Canonical actionable state mapping.
     * Strictly separates EVE auth/RBAC denials (401/403) from government portal errors.
     */
    @NonNull
    public static String mapActionableState(
            int apiHttpStatus,
            @Nullable String serverActionableState,
            @Nullable String discoveryStatus,
            @Nullable String failureReason,
            @Nullable String documentStatus,
            @Nullable String metadataStatus) {
        if (apiHttpStatus == 401) return STATE_AUTH_REQUIRED;
        if (apiHttpStatus == 403) return STATE_PERMISSION_DENIED;
        if (apiHttpStatus == 429 || apiHttpStatus == 432) return STATE_PROVIDER_LIMIT_REACHED;

        String explicit = serverActionableState != null ? serverActionableState.trim().toUpperCase(Locale.US) : "";
        if (STATE_SEARCHING_OFFICIAL.equals(explicit)
                || STATE_EXAM_SELECTION_REQUIRED.equals(explicit)
                || STATE_PAPER_SELECTION_REQUIRED.equals(explicit)
                || STATE_FETCHING_DOCUMENT.equals(explicit)
                || STATE_VERIFYING_SCAN.equals(explicit)
                || STATE_VERIFIED_ATTACHED.equals(explicit)
                || STATE_METADATA_REVIEW_REQUIRED.equals(explicit)
                || STATE_SCAN_REVIEW_REQUIRED.equals(explicit)
                || STATE_PORTAL_INTERACTION_REQUIRED.equals(explicit)
                || STATE_HTML_ONLY.equals(explicit)
                || STATE_OFFICIAL_SOURCE_UNAVAILABLE.equals(explicit)
                || STATE_PROVIDER_LIMIT_REACHED.equals(explicit)
                || STATE_AUTH_REQUIRED.equals(explicit)
                || STATE_PERMISSION_DENIED.equals(explicit)
                || STATE_DOCUMENT_REJECTED.equals(explicit)
                || STATE_DOCUMENT_SUPERSEDED.equals(explicit)) {
            return explicit;
        }

        String docSt = documentStatus != null ? documentStatus.trim().toLowerCase(Locale.US) : "";
        String metaSt = metadataStatus != null ? metadataStatus.trim().toLowerCase(Locale.US) : "";
        if ("verified_attached".equals(docSt)) {
            return "verified".equals(metaSt) ? STATE_VERIFIED_ATTACHED : STATE_METADATA_REVIEW_REQUIRED;
        }
        if ("rejected".equals(docSt)) {
            return STATE_DOCUMENT_REJECTED;
        }

        String disc = discoveryStatus != null ? discoveryStatus.trim().toLowerCase(Locale.US) : "";
        String fail = failureReason != null ? failureReason.trim().toLowerCase(Locale.US) : "";
        if ("multiple_exams_found".equals(disc) || "subject_selection_required".equals(disc)) {
            return STATE_EXAM_SELECTION_REQUIRED;
        }
        if ("paper_selection_required".equals(disc) || "needs_paper".equals(fail)) {
            return STATE_PAPER_SELECTION_REQUIRED;
        }
        if ("review_required".equals(disc) || "review_required".equals(docSt)) {
            return STATE_SCAN_REVIEW_REQUIRED;
        }
        if ("device_capture_required".equals(disc) || "http_403_waf".equals(fail)) {
            return STATE_PORTAL_INTERACTION_REQUIRED;
        }
        if ("non_pdf_html".equals(fail)) {
            return STATE_HTML_ONLY;
        }
        if ("rate_limit".equals(fail) || "provider_limit_reached".equals(fail)) {
            return STATE_PROVIDER_LIMIT_REACHED;
        }
        if ("document_superseded".equals(fail)) {
            return STATE_DOCUMENT_SUPERSEDED;
        }
        if ("invalid_or_mismatched_document".equals(disc) || "doc_gate_rejected".equals(fail)) {
            return STATE_DOCUMENT_REJECTED;
        }
        if ("auth_expired".equals(fail)) return STATE_AUTH_REQUIRED;
        if ("admin_forbidden".equals(fail)) return STATE_PERMISSION_DENIED;
        return STATE_OFFICIAL_SOURCE_UNAVAILABLE;
    }

    @NonNull
    public static String describeActionableState(@Nullable String state, @Nullable String detail) {
        String s = state != null ? state.trim().toUpperCase(Locale.US) : "";
        String extra = detail != null ? detail.trim() : "";
        if (STATE_SEARCHING_OFFICIAL.equals(s)) {
            return "Searching official government sources\u2026";
        }
        if (STATE_EXAM_SELECTION_REQUIRED.equals(s)) {
            return !extra.isEmpty() ? extra : "Multiple official notices matched \u2014 select the exact exam.";
        }
        if (STATE_PAPER_SELECTION_REQUIRED.equals(s)) {
            return !extra.isEmpty() ? extra : "Select the exact paper before verifying the syllabus PDF.";
        }
        if (STATE_FETCHING_DOCUMENT.equals(s)) {
            return "Downloading official PDF document\u2026";
        }
        if (STATE_VERIFYING_SCAN.equals(s)) {
            return "Verifying scanned official PDF pages\u2026";
        }
        if (STATE_VERIFIED_ATTACHED.equals(s)) {
            return "Official syllabus PDF verified and attached.";
        }
        if (STATE_METADATA_REVIEW_REQUIRED.equals(s)) {
            return !extra.isEmpty()
                    ? "Verified PDF attached \u2014 review metadata: " + extra
                    : "Verified PDF attached \u2014 confirm uncertain question count/marks/duration before publishing live.";
        }
        if (STATE_SCAN_REVIEW_REQUIRED.equals(s)) {
            return !extra.isEmpty() ? extra : "Scanned PDF needs manual review in the in-app viewer.";
        }
        if (STATE_PORTAL_INTERACTION_REQUIRED.equals(s)) {
            return "Portal requires verification \u2014 tap Open Official Site to capture the PDF inside EVE.";
        }
        if (STATE_HTML_ONLY.equals(s)) {
            return "Official link opened a web page without a direct PDF \u2014 open inside EVE to locate the PDF.";
        }
        if (STATE_PROVIDER_LIMIT_REACHED.equals(s)) {
            return !extra.isEmpty() ? extra : "Search/verifier quota reached \u2014 open the official portal or attach PDF manually.";
        }
        if (STATE_AUTH_REQUIRED.equals(s)) {
            return "Authentication expired \u2014 sign in again to continue.";
        }
        if (STATE_PERMISSION_DENIED.equals(s)) {
            return "Permission denied \u2014 manage_exams access is required.";
        }
        if (STATE_DOCUMENT_SUPERSEDED.equals(s)) {
            return "A newer official syllabus edition superseded this document \u2014 re-verify before publishing.";
        }
        if (STATE_DOCUMENT_REJECTED.equals(s)) {
            return !extra.isEmpty() ? extra : "Document did not match this exam's official syllabus requirements.";
        }
        return !extra.isEmpty() ? extra : "No verified official PDF source found yet \u2014 open Official Site or upload manually.";
    }

    /**
     * Reuse canonical Devanagari-aware choice filtering for recycled pickers.
     */
    @NonNull
    public static List<String> filterPickerChoices(@Nullable List<String> choices, @Nullable String query) {
        return EveAdminExamEditorHelper.filterChoices(choices, query);
    }
}
