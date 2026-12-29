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
        assertEquals("", EveAdminExamEditorHelper.normalizeQuery(""));
        assertEquals("", EveAdminExamEditorHelper.normalizeQuery("   "));
        assertEquals("rpsc paper 2", EveAdminExamEditorHelper.normalizeQuery("  RPSC   Paper   II "));
        assertEquals("paper 1 history", EveAdminExamEditorHelper.normalizeQuery("PAPER I History"));
        assertEquals("पेपर 2 इतिहास", EveAdminExamEditorHelper.normalizeQuery("पेपर २ इतिहास"));
    }

    @Test
    public void evaluateSaveDuringUpload_preventsSilentAttachmentLoss() {
        assertTrue(EveAdminExamEditorHelper.shouldConfirmSaveWhileUploadInFlight(true));
        assertFalse(EveAdminExamEditorHelper.shouldConfirmSaveWhileUploadInFlight(false));
    }

    @Test
    public void filterPickerChoices_supportsLargeListsAndDevanagariDigits() {
        List<String> choices = Arrays.asList(
                "Paper 1 General Studies",
                "Paper 2 History",
                "Paper 2 Geography",
                "पेपर २ राजनीति विज्ञान");
        assertEquals(4, EveAdminExamEditorHelper.filterChoices(choices, "").size());
        assertEquals(1, EveAdminExamEditorHelper.filterChoices(choices, "geography").size());
        assertEquals(3, EveAdminExamEditorHelper.filterChoices(choices, "२").size());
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
    }

    @Test
    public void homepageUrlNeverMasqueradesAsSyllabusUrl_andValidPdfIsPreserved() {
        assertTrue(EveAdminExamEditorHelper.isBareHomepageUrl("https://police.rajasthan.gov.in"));
        assertTrue(EveAdminExamEditorHelper.isBareHomepageUrl("https://police.rajasthan.gov.in/"));
        assertTrue(EveAdminExamEditorHelper.isBareHomepageUrl("https://rpsc.rajasthan.gov.in/index.html"));
        assertFalse(EveAdminExamEditorHelper.isBareHomepageUrl("https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf"));
        assertFalse(EveAdminExamEditorHelper.isBareHomepageUrl("https://rpsc.rajasthan.gov.in/Static/Syllabus/123.pdf"));

        assertFalse(EveAdminExamEditorHelper.isDirectDocumentUrl("https://police.rajasthan.gov.in/"));
        assertTrue(EveAdminExamEditorHelper.isDirectDocumentUrl("https://police.rajasthan.gov.in/uploads/1360_01c57d32ab.pdf"));
        assertTrue(EveAdminExamEditorHelper.isDirectDocumentUrl("https://example.gov.in/getfile?id=1360"));
        assertTrue(EveAdminExamEditorHelper.isDirectDocumentUrl("tg:123:abc"));
    }

    @Test
    public void honestFailureClassification_matchesActionableHints() {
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
    public void r10_honestCatalogBadgeAndOutlineProtectionPreserveManualEdits() {
        assertEquals("Verified Vault", EveAdminExamEditorHelper.honestCatalogSourceBadge("vault_verified"));
        assertEquals("Catalog", EveAdminExamEditorHelper.honestCatalogSourceBadge("admin_curated"));
        assertEquals("Official Portal", EveAdminExamEditorHelper.honestCatalogSourceBadge("adapter_listing"));
        assertEquals("Board Seed", EveAdminExamEditorHelper.honestCatalogSourceBadge("directory_seed"));
        assertTrue(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("", "none", "Unit 1", "extracted"));
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("Manual", "manual", "Unit 1", "extracted"));
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("Manual", "manual", "", "unavailable"));
    }
}
