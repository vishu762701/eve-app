package org.telegram.ui.eve.admin;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * Pure Java 8 coordinator for EVE Phase 3 exam search, decoupled official discovery,
 * honest actionable error classification, and save-during-discovery safety.
 * Zero Android UI/network/storage dependencies (100% JVM unit-testable).
 */
public final class EveExamDiscoveryCoordinator {

    public static final long SUGGEST_CACHE_TTL_MS = 30_000L;

    public enum SaveDiscoveryDecision {
        PROCEED,
        WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT
    }

    public enum SuggestCacheDecision {
        FETCH,
        RETURN_CACHED,
        SKIP_IN_FLIGHT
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
     * Deduplicate identical normalized searches already in flight or freshly completed.
     */
    public static boolean shouldSkipDuplicateSuggest(
            @Nullable String rawQuery,
            @Nullable String inFlightNormalizedQuery,
            @Nullable String lastCompletedNormalizedQuery,
            long nowMs,
            long lastCompletedAtMs,
            long ttlMs) {
        return evaluateSuggestCache(
                rawQuery,
                inFlightNormalizedQuery,
                lastCompletedNormalizedQuery,
                true,
                nowMs,
                lastCompletedAtMs,
                ttlMs) != SuggestCacheDecision.FETCH;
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
        if (httpStatus == 0) {
            return "Network unavailable \u2014 check connection and tap Retry.";
        }
        if (httpStatus == 401) {
            return "Authentication expired \u2014 please sign in again.";
        }
        if (httpStatus == 403) {
            return "Official authority or admin access unavailable right now.";
        }
        if (httpStatus == 404) {
            return "Official document unavailable at the listed address.";
        }
        if (httpStatus == 413) {
            return "Official PDF exceeds the 15 MB upload limit.";
        }
        if (httpStatus == 429) {
            return "Rate limit reached \u2014 wait briefly or continue with official discovery.";
        }
        if (httpStatus == 504) {
            return "Examination lookup delayed \u2014 retry or continue with official discovery.";
        }
        if (httpStatus == 502 || httpStatus == 503) {
            return "Official authority or enrichment service temporarily unavailable \u2014 retry available.";
        }
        String clean = serverMessage != null ? serverMessage.trim() : "";
        if (!clean.isEmpty() && clean.length() <= 160
                && !clean.contains("AIza")
                && !clean.contains("Bearer ")
                && !clean.contains("http://")
                && !clean.contains("https://")) {
            return clean;
        }
        return "Request could not complete \u2014 retry available.";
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
     * R31: Returns true for direct document URLs (e.g. PDF links) that are never bare homepages.
     */
    public static boolean isDirectDocumentUrl(@Nullable String rawUrl) {
        if (rawUrl == null) return false;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty() || isBareHomepageUrl(trimmed)) return false;
        String lower = trimmed.toLowerCase(Locale.US);
        return lower.contains(".pdf") || lower.contains("/static/syllabus/");
    }

    /**
     * R31: Select strictly an actual syllabus document URL — NEVER fall back to officialWebsiteUrl
     * or a bare homepage URL.
     */
    @NonNull
    public static String selectDirectSyllabusUrl(@Nullable String officialSyllabusUrl, @Nullable String officialWebsiteUrl) {
        String syl = officialSyllabusUrl != null ? officialSyllabusUrl.trim() : "";
        if (!syl.isEmpty() && !isBareHomepageUrl(syl)) {
            return syl;
        }
        return "";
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
     * Reuse canonical Devanagari-aware choice filtering for recycled pickers.
     */
    @NonNull
    public static List<String> filterPickerChoices(@Nullable List<String> choices, @Nullable String query) {
        return EveAdminExamEditorHelper.filterChoices(choices, query);
    }
}
