package org.telegram.ui.eve.admin;

import org.json.JSONObject;
import org.junit.Test;
import org.telegram.ui.eve.exams.EvePdfOcr;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.Assert.*;

public class EveExamDiscoveryFlowTest {
    @Test
    public void directorySeedNeverBecomesFakeSelectableExamWhileScopeOptionRemainsSelectable() throws Exception {
        JSONObject dirData = new JSONObject("{\"data\":{\"matches\":[{\"id\":\"dir_raj_police\","
                + "\"displayName\":\"Rajasthan Police\",\"boardKey\":\"raj_police\","
                + "\"boardName\":\"Rajasthan Police\",\"sourceCategory\":\"directory_seed\","
                + "\"requiresScopeSelection\":true,\"portalSeedUrl\":\"https://police.rajasthan.gov.in/portal/RecruitmentsResults\"}],\"authorities\":[{\"boardKey\":\"raj_police\",\"displayName\":\"Rajasthan Police\",\"officialHosts\":[\"police.rajasthan.gov.in\"]}]}}");
        EveAdminModels.AiExamSuggestResult dirResult = EveAdminModels.CatalogSearchResult.fromJson("Jee", dirData)
                .toSuggestResult();
        assertTrue("directory_seed and authorities must never emit fake 'Board Seed' cards echoing raw typed query",
                dirResult.suggestions.isEmpty());

        JSONObject scopeData = new JSONObject("{\"data\":{\"matches\":[{\"id\":\"scope_raj_si\","
                + "\"displayName\":\"Rajasthan Police Sub Inspector (SI)\",\"boardKey\":\"rpsc\","
                + "\"boardName\":\"RPSC\",\"sourceCategory\":\"scope_option\","
                + "\"requiresScopeSelection\":true,\"portalSeedUrl\":\"https://rpsc.rajasthan.gov.in/\"}],\"authorities\":[]}}");
        EveAdminModels.AiExamSuggestionItem scopeLead = EveAdminModels.CatalogSearchResult.fromJson("Rajasthan police", scopeData)
                .toSuggestResult().suggestions.get(0);
        assertTrue(scopeLead.isCatalogLead());
        assertTrue(scopeLead.requiresScopeSelection());
        assertFalse(scopeLead.isVerified);
        assertFalse(scopeLead.hasCorePattern());
    }

    @Test
    public void verifiedOfficialBadgePaperVariantsAndSyllabusOutlineParseCleanly() throws Exception {
        JSONObject cardsRoot = new JSONObject("{\"query\":\"jee\",\"identityCards\":[{"
                + "\"officialName\":\"JEE Main\",\"conductingBoard\":\"NTA\",\"category\":\"Medical & Engineering\","
                + "\"officialDomain\":\"jeemain.nta.nic.in\",\"officialDomainAllowlisted\":true,"
                + "\"isBundle\":true,\"paperVariants\":[\"Paper 1 (B.E./B.Tech)\",\"Paper 2A (B.Arch)\"],"
                + "\"verificationStatus\":\"verified_official\"}]}");
        EveAdminModels.AiExamSuggestionItem card = EveAdminModels.AiExamSuggestResult.fromJson(cardsRoot)
                .suggestions.get(0);
        assertTrue(card.isVerified);
        assertEquals("verified_official", card.verificationStatus);
        assertTrue(card.requiresScopeSelection());
        assertEquals(Arrays.asList("Paper 1 (B.E./B.Tech)", "Paper 2A (B.Arch)"), card.getPaperVariants());

        EveAdminModels.StagedSyllabusResult staged = EveAdminModels.StagedSyllabusResult.fromJson(
                new JSONObject("{\"staged\":true,\"syllabusUrl\":\"/api/exams/e1/syllabus?k=tg:1\","
                        + "\"verificationStatus\":\"verified_official\",\"captureMethod\":\"worker_fetch\","
                        + "\"syllabusOutline\":\"UNIT 1: Physics and Measurement\\nKinematics and Laws of Motion\","
                        + "\"syllabusOutlineStatus\":\"extracted\",\"syllabusOutlinePages\":\"1-3\"}"));
        assertTrue(staged.isAuthoritativelyVerified());
        assertEquals("extracted", staged.getSyllabusOutlineStatus());
        assertEquals("1-3", staged.getSyllabusOutlinePages());
        assertTrue(staged.getSyllabusOutline().contains("UNIT 1: Physics and Measurement"));
    }

    @Test
    public void pendingReviewAndChoicesCannotBecomeVerifiedAttachment() throws Exception {
        EveAdminModels.StagedSyllabusResult review = EveAdminModels.StagedSyllabusResult.fromJson(
                new JSONObject("{\"staged\":false,\"pendingReview\":true,\"sha256\":\""
                        + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" + "\",\"sourceUrl\":\"https://police.rajasthan.gov.in/uploads/test.pdf\"}"));
        assertTrue(review.isPendingReview());
        assertFalse(review.isAuthoritativelyVerified());
        assertTrue(review.syllabusUrl.isEmpty());
        EveAdminModels.StagedSyllabusResult choices = EveAdminModels.StagedSyllabusResult.fromJson(
                new JSONObject("{\"staged\":false,\"discoveryStatus\":\"multiple_exams_found\","
                        + "\"availableExams\":[\"Constable 2025\",\"Telecom 2025\"]}"));
        assertEquals(Arrays.asList("Constable 2025", "Telecom 2025"), choices.getAvailableExams());
        assertFalse(choices.staged);
    }

    @Test
    public void rejectsUnsafePageWindowBeforeNativeOcr() {
        try {
            EvePdfOcr.read(null, "", 1, 5, () -> false, null);
            fail("oversized window accepted");
        } catch (Exception expected) {
            assertTrue(expected instanceof IOException);
        }
    }
}
