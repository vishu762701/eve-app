package org.telegram.ui.eve.admin;

import org.json.JSONObject;
import org.junit.Test;
import org.telegram.ui.eve.exams.EvePdfOcr;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.Assert.*;

public class EveExamDiscoveryFlowTest {
    @Test
    public void authoritySeedIsASelectionLeadNotVerifiedExam() throws Exception {
        JSONObject data = new JSONObject("{\"data\":{\"matches\":[{\"id\":\"dir_raj_police\","
                + "\"displayName\":\"Rajasthan Police\",\"boardKey\":\"raj_police\","
                + "\"boardName\":\"Rajasthan Police\",\"sourceCategory\":\"directory_seed\","
                + "\"requiresScopeSelection\":true,\"portalSeedUrl\":\"https://police.rajasthan.gov.in/portal/RecruitmentsResults\"}],\"authorities\":[]}}");
        EveAdminModels.AiExamSuggestionItem lead = EveAdminModels.CatalogSearchResult.fromJson("Rajasthan police", data)
                .toSuggestResult().suggestions.get(0);
        assertTrue(lead.isCatalogLead());
        assertTrue(lead.requiresScopeSelection());
        assertFalse(lead.isVerified);
        assertFalse(lead.hasCorePattern());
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
