package org.telegram.ui.eve.admin;

import org.json.JSONObject;
import org.junit.Test;
import org.telegram.ui.eve.exams.EvePdfHelper;

import java.util.Arrays;
import java.util.Collections;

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
    public void retiredOcrAndDiscoveryClassesAreAbsent() {
        String[] removed = new String[] {
                "org.telegram.ui.eve.exams.EvePdfOcr",
                "org.telegram.ui.eve.admin.EveOfficialPortalWebViewSheet",
                "org.telegram.ui.eve.admin.EveOfficialBoardRegistry",
                "org.telegram.ui.eve.admin.EveExamDiscoveryCoordinator",
                "org.telegram.ui.eve.admin.EveOfficialDocumentLibraryFragment"
        };
        for (String cls : removed) {
            try {
                Class.forName(cls);
                fail("Retired class should be absent: " + cls);
            } catch (ClassNotFoundException expected) {
                // expected
            }
        }
    }

    @Test
    public void mission2_manualPayloadGuardsOutlineProtectionAndStagedToken() throws Exception {
        // 1. Unrelated edit omits syllabusUrl completely (never sends empty string)
        EveAdminModels.MarkingRules rules = EveAdminExamEditorHelper.buildMarkingRules(
                100, "100", "1/3", false, "0", "0", "10", "0");
        JSONObject unrelated = EveAdminExamEditorHelper.buildExamPayload(
                "RAS Pre", "RAS / State PCS", 180, 100, rules,
                "live", "bilingual", "", "", "", "Manual outline", "",
                "", -1, "free", 0, true, true, true, true,
                "off", Collections.emptyMap(), 0, Collections.emptyMap(), 30,
                Collections.emptyList(), Collections.emptyList());
        assertFalse("Unrelated edit must omit syllabusUrl", unrelated.has("syllabusUrl"));
        assertFalse(unrelated.has("clearSyllabus"));

        // 2. Explicit remove sends guarded clear flags + expectedSyllabusUrl
        JSONObject clearPayload = new JSONObject();
        EveAdminExamEditorHelper.applyClearSyllabusToPayload(clearPayload, "/api/exams/e1/syllabus?k=tg%3Aold");
        assertFalse(clearPayload.has("syllabusUrl"));
        assertTrue(clearPayload.optBoolean("clearSyllabus"));
        assertTrue(clearPayload.optBoolean("removeSyllabus"));
        assertEquals("/api/exams/e1/syllabus?k=tg%3Aold", clearPayload.optString("expectedSyllabusUrl"));

        // 3. Staged manual PDF forwards reviewToken + post/level + handles 8192-char URL
        StringBuilder urlBuf = new StringBuilder("/api/admin/ai/syllabus-stage/preview?k=tg%3A1&reviewToken=");
        while (urlBuf.length() < 8000) urlBuf.append('a');
        String longStagedUrl = urlBuf.toString();
        assertTrue("Long staged preview URL must pass ref validation",
                EvePdfHelper.isValidStoredSyllabusPdfRef(longStagedUrl));

        JSONObject attachPayload = new JSONObject();
        EveAdminModels.SyllabusIdentityRequest scope = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "Education", "School Lecturer", "Level 2", "Mains", "Paper II",
                "subject_specific", "History", "Section A", 2026, "1-4", false);
        EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                attachPayload, longStagedUrl, "syllabus.pdf", 123456L,
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "", "signed-review-token-xyz", scope);
        assertEquals(longStagedUrl, attachPayload.optString("syllabusUrl"));
        assertEquals("signed-review-token-xyz", attachPayload.optString("reviewToken"));
        assertEquals("School Lecturer", attachPayload.optString("post"));
        assertEquals("Level 2", attachPayload.optString("level"));
        assertEquals("Mains", attachPayload.optString("stage"));
        assertEquals("Paper II", attachPayload.optString("paper"));
        assertEquals("subject_specific", attachPayload.optString("paperRole"));
        assertEquals("History", attachPayload.optString("subject"));
        assertEquals("Section A", attachPayload.optString("sectionLabel"));

        // 3b. Strict reviewToken scope reconciliation: stale inferred post/level/year MUST be removed
        // when the signed reviewToken was minted with empty boundPost/boundLevel/null officialYear.
        JSONObject driftedPayload = new JSONObject();
        driftedPayload.put("boardName", "RPSC");
        driftedPayload.put("post", "constable");
        driftedPayload.put("level", "level_2");
        driftedPayload.put("subject", "History");
        driftedPayload.put("officialYear", 2026);
        EveAdminModels.SyllabusIdentityRequest emptyBoundScope = new EveAdminModels.SyllabusIdentityRequest(
                "RSSB", "", "", "", "", "", "", "", "", 0, "", false, "exam_1");
        EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                driftedPayload, longStagedUrl, "syllabus.pdf", 123456L,
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "", "signed-review-token-empty-bound", emptyBoundScope);
        assertEquals("RSSB", driftedPayload.optString("boardName"));
        assertFalse("Stale post must be removed when token bound post is empty", driftedPayload.has("post"));
        assertFalse("Stale level must be removed when token bound level is empty", driftedPayload.has("level"));
        assertFalse("Stale subject must be removed when token bound subject is empty", driftedPayload.has("subject"));
        assertFalse("Stale officialYear must be removed when token bound year is null", driftedPayload.has("officialYear"));

        // 3c. Failure messages no longer reference retired "open official site" UI
        assertFalse(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("document_unavailable")
                .toLowerCase(java.util.Locale.US).contains("open official site"));

        // 4. Outline auto-fill policy: never overwrite manual outline with empty or unavailable results
        assertTrue(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("", "none", "Unit 1: Polity", "extracted"));
        assertTrue(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("Old auto", "auto", "Unit 1: Polity", "extracted"));
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("Admin manual", "manual", "Unit 1: Polity", "extracted"));
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("Admin manual", "manual", "", "unavailable"));
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("", "none", "Partial text", "unavailable"));
        assertFalse(EveAdminExamEditorHelper.shouldAutoFillOutlineAfterStage("", "none", "", "extracted"));

        // 5. Save-during-upload guard
        assertTrue(EveAdminExamEditorHelper.shouldConfirmSaveWhileUploadInFlight(true));
        assertFalse(EveAdminExamEditorHelper.shouldConfirmSaveWhileUploadInFlight(false));
    }
}
