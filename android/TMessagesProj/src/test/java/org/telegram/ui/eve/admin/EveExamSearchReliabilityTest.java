package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/**
 * Pure Java 8 unit tests for Phase 3 search reliability, decoupled discovery,
 * honest actionable error classification, save-during-discovery safety, and
 * Devanagari-aware recycled picker filtering.
 */
public class EveExamSearchReliabilityTest {

    @Test
    public void normalizeQuery_handlesEnglishHindiDevanagariRomanAndSpacing() {
        assertEquals("", EveExamDiscoveryCoordinator.normalizeQuery(""));
        assertEquals("", EveExamDiscoveryCoordinator.normalizeQuery("   "));
        assertEquals("rpsc paper 2", EveExamDiscoveryCoordinator.normalizeQuery("  RPSC   Paper   II "));
        assertEquals("paper 1 history", EveExamDiscoveryCoordinator.normalizeQuery("PAPER I History"));
        assertEquals("पेपर 2 इतिहास", EveExamDiscoveryCoordinator.normalizeQuery("पेपर २ इतिहास"));
    }

    @Test
    public void evaluateSuggestCache_deduplicatesInFlightAndFreshCompletedQueries() {
        long now = 10_000L;
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.SKIP_IN_FLIGHT,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("  ", null, null, false, now, 0L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.SKIP_IN_FLIGHT,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("RPSC Paper II", "rpsc paper 2", null, false, now, 0L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.RETURN_CACHED,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("RPSC Paper 2", null, "rpsc paper 2", true, now, 5_000L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.FETCH,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("RPSC Paper 2", null, "rpsc paper 2", true, now + 40_000L, 5_000L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.FETCH,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("SSC CGL", "rpsc paper 2", "rpsc paper 2", true, now, 5_000L, 30_000L));
    }

    @Test
    public void shouldStartIndependentDiscovery_decouplesFromGeminiFailure() {
        assertTrue(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("RPSC School Lecturer", false, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("", false, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("RPSC School Lecturer", true, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("RPSC School Lecturer", false, true));
    }

    @Test
    public void evaluateSaveDuringDiscovery_preventsSilentAttachmentLoss() {
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(true, false, false, false));
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(false, true, false, false));
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.PROCEED,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(false, false, true, false));
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.PROCEED,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(false, false, false, true));
    }

    @Test
    public void classifyHonestError_providesActionableSafeMessagesWithoutSecrets() {
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(0, "SocketException").contains("Network unavailable"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(401, "").contains("Authentication expired"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(404, "").contains("unavailable"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(413, "").contains("15 MB"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(429, "").contains("Rate limit"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(504, "").contains("delayed"));
        String redacted = EveExamDiscoveryCoordinator.classifyHonestError(500, "leaked AIzaSyFakeKey123");
        assertFalse(redacted.contains("AIza"));
        assertTrue(redacted.contains("retry"));
    }

    @Test
    public void filterPickerChoices_supportsLargeListsAndDevanagariDigits() {
        List<String> choices = Arrays.asList(
                "Paper 1 General Studies",
                "Paper 2 History",
                "Paper 2 Geography",
                "पेपर २ राजनीति विज्ञान");
        assertEquals(4, EveExamDiscoveryCoordinator.filterPickerChoices(choices, "").size());
        assertEquals(1, EveExamDiscoveryCoordinator.filterPickerChoices(choices, "geography").size());
        assertEquals(3, EveExamDiscoveryCoordinator.filterPickerChoices(choices, "२").size());
    }

    @Test
    public void evaluateSuggestCache_distinguishesFetchReturnCachedAndSkipInFlight() {
        long now = 20_000L;
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.SKIP_IN_FLIGHT,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("RPSC Paper II", "rpsc paper 2", null, false, now, 0L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.RETURN_CACHED,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("RPSC Paper 2", null, "rpsc paper 2", true, now, 10_000L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.FETCH,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("RPSC Paper 2", null, "rpsc paper 2", false, now, 10_000L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.FETCH,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("RPSC Paper 2", null, "rpsc paper 2", true, now + 35_000L, 10_000L, 30_000L));
        assertEquals(
                EveExamDiscoveryCoordinator.SuggestCacheDecision.FETCH,
                EveExamDiscoveryCoordinator.evaluateSuggestCache("SSC CGL", "rpsc paper 2", "rpsc paper 2", true, now, 10_000L, 30_000L));
    }

    @Test
    public void parseFallbackSuggestionsFromErrorBody_acceptsOnly429And503AndPreservesHonestMetadata() {
        String validBody = "{\"success\":false,\"code\":\"RATE_LIMIT\",\"error\":\"Quota reached\","
                + "\"aiEnrichmentStatus\":\"rate_limited\",\"retryable\":true,"
                + "\"fallbackSuggestions\":[{\"officialName\":\"RPSC School Lecturer\","
                + "\"conductingBoard\":\"RPSC\",\"verificationStatus\":\"unverified\"}]}";

        EveAdminModels.AiExamSuggestResult r429 =
                EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody(
                        "rpsc", validBody, 429, 12_500L);
        assertNotNull(r429);
        assertTrue(r429.isFallback);
        assertFalse(r429.grounded);
        assertEquals(429, r429.httpStatus);
        assertEquals(12_500L, r429.retryAfterMs);
        assertEquals("rate_limited", r429.aiEnrichmentStatus);
        assertTrue(r429.retryable);
        assertEquals(1, r429.suggestions.size());
        assertFalse(r429.suggestions.get(0).isVerified);

        EveAdminModels.AiExamSuggestResult r503 =
                EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody(
                        "rpsc", validBody.replace("rate_limited", "unavailable"), 503, 0L);
        assertNotNull(r503);
        assertTrue(r503.isFallback);
        assertEquals(503, r503.httpStatus);
        assertEquals("unavailable", r503.aiEnrichmentStatus);

        // R1: Authentication / permission / unrelated errors MUST NEVER yield fallback suggestions.
        assertNull(EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody("rpsc", validBody, 401, 0L));
        assertNull(EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody("rpsc", validBody, 403, 0L));
        assertNull(EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody("rpsc", validBody, 500, 0L));
        assertNull(EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody("rpsc", "{bad json", 429, 0L));
        assertNull(EveAdminModels.AiExamSuggestResult.parseFallbackSuggestionsFromErrorBody("rpsc", "{\"fallbackSuggestions\":[]}", 429, 0L));

        String banner429 = EveExamDiscoveryCoordinator.honestFallbackBannerStatus(2, 429, "rate_limited", 12_500L);
        assertTrue(banner429.contains("2 fallback suggestions"));
        assertTrue(banner429.contains("13s"));
        assertTrue(banner429.contains("Verify after selection"));
        String banner503 = EveExamDiscoveryCoordinator.honestFallbackBannerStatus(1, 503, "unavailable", 0L);
        assertTrue(banner503.contains("AI unavailable"));
    }

    @Test
    public void homepageUrlNeverMasqueradesAsSyllabusUrl_andValidPdfIsPreserved() {
        assertTrue(EveExamDiscoveryCoordinator.isBareHomepageUrl("https://police.rajasthan.gov.in"));
        assertTrue(EveExamDiscoveryCoordinator.isBareHomepageUrl("https://police.rajasthan.gov.in/"));
        assertTrue(EveExamDiscoveryCoordinator.isBareHomepageUrl("https://rpsc.rajasthan.gov.in/index.html"));
        assertFalse(EveExamDiscoveryCoordinator.isBareHomepageUrl("https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf"));
        assertFalse(EveExamDiscoveryCoordinator.isBareHomepageUrl("https://rpsc.rajasthan.gov.in/Static/Syllabus/123.pdf"));

        assertFalse(EveExamDiscoveryCoordinator.isDirectDocumentUrl("https://police.rajasthan.gov.in/"));
        assertTrue(EveExamDiscoveryCoordinator.isDirectDocumentUrl("https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf"));

        // Never fall back to officialWebsiteUrl homepage!
        assertEquals("", EveExamDiscoveryCoordinator.selectDirectSyllabusUrl("", "https://police.rajasthan.gov.in/"));
        assertEquals("", EveExamDiscoveryCoordinator.selectDirectSyllabusUrl("https://police.rajasthan.gov.in/", "https://police.rajasthan.gov.in/"));
        assertEquals(
                "https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf",
                EveExamDiscoveryCoordinator.selectDirectSyllabusUrl(
                        "https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf",
                        "https://police.rajasthan.gov.in/"));
    }

    @Test
    public void parallelDiscoveryAndHonestFailureClassification_matchR34AndR36() {
        assertTrue(EveExamDiscoveryCoordinator.shouldStartParallelDiscoveryOnSuggestion("Rajasthan Police Constable", false, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartParallelDiscoveryOnSuggestion("RPSC School Lecturer", true, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartParallelDiscoveryOnSuggestion("Rajasthan Police Constable", false, true));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartParallelDiscoveryOnSuggestion("", false, false));

        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("budget_exhausted").contains("budget expired"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("ai_timeout").contains("verification delayed"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("retryable_provider_failure").contains("Verification service"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("document_unavailable").contains("not found yet"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("timeout").contains("Portal timed out"));
    }

    @Test
    public void r16_cacheHitIsNeverClassifiedAsFallback() throws Exception {
        assertFalse(EveAdminModels.AiExamSuggestResult.isFallbackEnrichStatus(""));
        assertFalse(EveAdminModels.AiExamSuggestResult.isFallbackEnrichStatus("ok"));
        assertFalse(EveAdminModels.AiExamSuggestResult.isFallbackEnrichStatus("cache_hit"));
        assertTrue(EveAdminModels.AiExamSuggestResult.isFallbackEnrichStatus("rate_limited"));
        assertTrue(EveAdminModels.AiExamSuggestResult.isFallbackEnrichStatus("unavailable"));
        assertTrue(EveAdminModels.AiExamSuggestResult.isFallbackEnrichStatus("timeout"));
        assertTrue(EveAdminModels.AiExamSuggestResult.isFallbackEnrichStatus("invalid_output"));

        org.json.JSONObject cacheHitJson = new org.json.JSONObject(
                "{\"query\":\"rpsc\",\"aiEnrichmentStatus\":\"cache_hit\",\"cached\":true,\"suggestions\":[]}");
        EveAdminModels.AiExamSuggestResult cacheHit = EveAdminModels.AiExamSuggestResult.fromJson(cacheHitJson);
        assertFalse(cacheHit.isFallback);
        assertTrue(cacheHit.cached);
        assertEquals("cache_hit", cacheHit.aiEnrichmentStatus);

        org.json.JSONObject degradedJson = new org.json.JSONObject(
                "{\"query\":\"rpsc\",\"aiEnrichmentStatus\":\"timeout\",\"retryable\":true,\"suggestions\":[]}");
        EveAdminModels.AiExamSuggestResult degraded = EveAdminModels.AiExamSuggestResult.fromJson(degradedJson);
        assertTrue(degraded.isFallback);
        assertTrue(degraded.retryable);
    }

    @Test
    public void r6_officialUrlTaxonomySeparatesHomepageListingAndDirectDocument() {
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.EMPTY,
                EveExamDiscoveryCoordinator.classifyOfficialUrl(""));
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.HOMEPAGE,
                EveExamDiscoveryCoordinator.classifyOfficialUrl("https://police.rajasthan.gov.in/"));
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.LISTING_PAGE,
                EveExamDiscoveryCoordinator.classifyOfficialUrl("https://police.rajasthan.gov.in/Recruitment"));
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.LISTING_PAGE,
                EveExamDiscoveryCoordinator.classifyOfficialUrl("https://rpsc.rajasthan.gov.in/syllabus"));
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.LISTING_PAGE,
                EveExamDiscoveryCoordinator.classifyOfficialUrl("https://upsc.gov.in/examinations/active-exams"));
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.DIRECT_DOCUMENT,
                EveExamDiscoveryCoordinator.classifyOfficialUrl("https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf"));
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.DIRECT_DOCUMENT,
                EveExamDiscoveryCoordinator.classifyOfficialUrl("https://example.gov.in/getfile?id=1360"));
        assertEquals(EveExamDiscoveryCoordinator.OfficialUrlKind.DIRECT_DOCUMENT,
                EveExamDiscoveryCoordinator.classifyOfficialUrl("tg:123:abc"));

        // Listing page MUST NOT pass as direct syllabus URL!
        assertEquals("", EveExamDiscoveryCoordinator.selectDirectSyllabusUrl(
                "https://police.rajasthan.gov.in/Recruitment",
                "https://police.rajasthan.gov.in/"));
        assertEquals("https://example.gov.in/getfile?id=1360",
                EveExamDiscoveryCoordinator.selectDirectSyllabusUrl(
                        "https://example.gov.in/getfile?id=1360",
                        "https://example.gov.in/"));
    }

    @Test
    public void r10_canonicalIdentityDetectsScopeDifferencesEvenWithSameName() {
        assertTrue(EveExamDiscoveryCoordinator.isSameCanonicalIdentity(
                "RPSC", "School Lecturer", "School Education", "Lecturer", "PG", "Mains",
                "Paper II", "History", 2025,
                "RPSC", "School Lecturer", "School Education", "Lecturer", "PG", "Mains",
                "Paper 2", "History", 2025));
        assertFalse(EveExamDiscoveryCoordinator.isSameCanonicalIdentity(
                "RPSC", "School Lecturer", "School Education", "Lecturer", "PG", "Mains",
                "Paper II", "History", 2025,
                "RPSC", "School Lecturer", "School Education", "Lecturer", "PG", "Mains",
                "Paper II", "Geography", 2025));
        assertFalse(EveExamDiscoveryCoordinator.isSameCanonicalIdentity(
                "RPSC", "School Lecturer", "School Education", "Lecturer", "PG", "Mains",
                "Paper II", "History", 2025,
                "RPSC", "School Lecturer", "Sanskrit Education", "Lecturer", "PG", "Mains",
                "Paper II", "History", 2025));
        assertFalse(EveExamDiscoveryCoordinator.isSameCanonicalIdentity(
                "RPSC", "School Lecturer", "", "", "", "", "", "", 2024,
                "RPSC", "School Lecturer", "", "", "", "", "", "", 2025));
    }
}
