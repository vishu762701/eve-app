package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;

/**
 * EVE Phase 3 S2C JVM tests for canonical paper identity keys, truthful verification,
 * legacy Worker response compatibility, and structured paper/subject selection contracts.
 */
public class EveOfficialSyllabusDiscoveryTest {

    @Test
    public void requestKey_differentiatesPaperSubjectRoleStageAndCycleOnSameUrl() {
        String sharedUrl = "https://rpsc.rajasthan.gov.in/Static/Syllabus/combined_2026.pdf";

        EveAdminModels.SyllabusIdentityRequest paper1 = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "College Education", "Assistant Professor", "", "Mains",
                "Paper I", "common", "", "", 2026, "Pages 1-4", false);
        EveAdminModels.SyllabusIdentityRequest paper2History = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "College Education", "Assistant Professor", "", "Mains",
                "Paper II", "subject_specific", "History", "", 2026, "Pages 5-12", false);
        EveAdminModels.SyllabusIdentityRequest paper2Geo = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "College Education", "Assistant Professor", "", "Mains",
                "Paper II", "subject_specific", "Geography", "", 2026, "Pages 13-20", false);
        EveAdminModels.SyllabusIdentityRequest paper2Hist2025 = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "College Education", "Assistant Professor", "", "Mains",
                "Paper II", "subject_specific", "History", "", 2025, "Pages 5-12", false);
        EveAdminModels.SyllabusIdentityRequest paper2HistSanskritDept = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "Sanskrit Education", "Assistant Professor", "", "Mains",
                "Paper II", "subject_specific", "History", "", 2026, "Pages 5-12", false);

        String k1 = paper1.buildRequestKey("RPSC Assistant Professor", sharedUrl);
        String k2 = paper2History.buildRequestKey("RPSC Assistant Professor", sharedUrl);
        String k3 = paper2Geo.buildRequestKey("RPSC Assistant Professor", sharedUrl);
        String k4 = paper2Hist2025.buildRequestKey("RPSC Assistant Professor", sharedUrl);
        String k5 = paper2HistSanskritDept.buildRequestKey("RPSC Assistant Professor", sharedUrl);

        assertNotEquals(k1, k2);
        assertNotEquals(k2, k3);
        assertNotEquals(k2, k4);
        assertNotEquals(k2, k5);
        assertEquals(k2, paper2History.buildRequestKey("  rpsc assistant professor ", sharedUrl));
    }

    @Test
    public void authoritativeVerification_rejectsAdminUploadDeviceCaptureAndMirrors() {
        assertTrue(EveAdminModels.StagedSyllabusResult.isAuthoritativelyVerified(
                true, "verified_official", "worker_fetch", "", ""));
        assertFalse(EveAdminModels.StagedSyllabusResult.isAuthoritativelyVerified(
                true, "admin_uploaded", "admin_upload", "", ""));
        assertFalse(EveAdminModels.StagedSyllabusResult.isAuthoritativelyVerified(
                true, "admin_uploaded", "webview_capture", "", ""));
        assertFalse(EveAdminModels.StagedSyllabusResult.isAuthoritativelyVerified(
                true, "verified_official", "worker_fetch", "https://www.sarkariresult.com/foo", ""));
        assertFalse(EveAdminModels.StagedSyllabusResult.isAuthoritativelyVerified(
                true, "verified_official", "worker_fetch", "", "doc.sarkariresults.org.in"));
        assertFalse(EveAdminModels.StagedSyllabusResult.isAuthoritativelyVerified(
                false, "verified_official", "worker_fetch", "", ""));
    }

    @Test
    public void fromJson_parsesCanonicalIdentityAndPaperSubjectSelectionLists() throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("staged", false);
        obj.put("discoveryStatus", "paper_selection_required");
        obj.put("failureReason", "needs_paper");
        obj.put("availablePapers", new JSONArray(Arrays.asList("Paper 1", "Paper 2")));
        obj.put("availableSubjects", new JSONArray(Arrays.asList("History", "Geography")));
        obj.put("recommendedPortalUrl", "https://rpsc.rajasthan.gov.in/syllabus");
        obj.put("adapterId", "rpsc");
        obj.put("reason", "Multiple papers found in official PDF.");

        EveAdminModels.StagedSyllabusResult res = EveAdminModels.StagedSyllabusResult.fromJson(obj);
        assertFalse(res.staged);
        assertFalse(res.isAuthoritativelyVerified());
        assertEquals("paper_selection_required", res.discoveryStatus);
        assertEquals(Arrays.asList("Paper 1", "Paper 2"), res.availablePapers);
        assertEquals(Arrays.asList("History", "Geography"), res.availableSubjects);
        assertEquals("rpsc", res.adapterId);
        assertEquals("https://rpsc.rajasthan.gov.in/syllabus", res.recommendedPortalUrl);
    }

    @Test
    public void fromJson_legacyResponseNeverFabricatesVerifiedStatus() throws Exception {
        JSONObject legacyManual = new JSONObject();
        legacyManual.put("staged", true);
        legacyManual.put("syllabusUrl", "/api/admin/ai/syllabus-stage/preview?k=tg%3A1%3AA");
        legacyManual.put("syllabusFileName", "manual.pdf");
        legacyManual.put("verificationStatus", "admin_uploaded");
        legacyManual.put("captureMethod", "admin_upload");

        EveAdminModels.StagedSyllabusResult resManual = EveAdminModels.StagedSyllabusResult.fromJson(legacyManual);
        assertTrue(resManual.staged);
        assertFalse(resManual.isAuthoritativelyVerified());
        assertEquals("unverified_manual_attachment", resManual.discoveryStatus);

        JSONObject legacyNoStatus = new JSONObject();
        legacyNoStatus.put("staged", true);
        legacyNoStatus.put("syllabusUrl", "/api/admin/ai/syllabus-stage/preview?k=tg%3A2%3AB");
        EveAdminModels.StagedSyllabusResult resNoStatus = EveAdminModels.StagedSyllabusResult.fromJson(legacyNoStatus);
        assertTrue(resNoStatus.staged);
        assertFalse(resNoStatus.isAuthoritativelyVerified());
        assertEquals("unverified_manual_attachment", resNoStatus.discoveryStatus);

        JSONObject legacyVerified = new JSONObject();
        legacyVerified.put("staged", true);
        legacyVerified.put("syllabusUrl", "/api/admin/ai/syllabus-stage/preview?k=tg%3A3%3AC");
        legacyVerified.put("verificationStatus", "verified_official");
        legacyVerified.put("captureMethod", "worker_fetch");
        legacyVerified.put("documentId", "odoc_123");
        legacyVerified.put("paper", "Paper I");
        legacyVerified.put("paperRole", "common");
        legacyVerified.put("stage", "Prelims");
        legacyVerified.put("department", "College Education");
        legacyVerified.put("syllabusPageRange", "Pages 1-4");

        EveAdminModels.StagedSyllabusResult resVerified = EveAdminModels.StagedSyllabusResult.fromJson(legacyVerified);
        assertTrue(resVerified.isAuthoritativelyVerified());
        assertEquals("verified_document", resVerified.discoveryStatus);
        assertEquals("odoc_123", resVerified.documentId);
        assertEquals("Paper I", resVerified.paper);
        assertEquals("common", resVerified.paperRole);
        assertEquals("Prelims", resVerified.stage);
        assertEquals("College Education", resVerified.department);
        assertEquals("Pages 1-4", resVerified.syllabusPageRange);
    }

    @Test
    public void callbackSnapshot_rejectsABA_accountReuse_adminLock_andDestroy() {
        EveAdminExamEditorHelper.CallbackSnapshot snap =
                new EveAdminExamEditorHelper.CallbackSnapshot("owner-1", 0, 5L, 2, 10);
        assertTrue(snap.matches(false, true, "owner-1", 0, 5L, 2, 10));
        assertFalse(snap.matches(true, true, "owner-1", 0, 5L, 2, 10));
        assertFalse(snap.matches(false, false, "owner-1", 0, 5L, 2, 10));
        assertFalse(snap.matches(false, true, "owner-2", 0, 5L, 2, 10));
        assertFalse(snap.matches(false, true, "owner-1", 1, 5L, 2, 10));
        assertFalse(snap.matches(false, true, "owner-1", 0, 6L, 2, 10));
        assertFalse(snap.matches(false, true, "owner-1", 0, 5L, 3, 10));
        assertFalse(snap.matches(false, true, "owner-1", 0, 5L, 2, 11));
    }

    @Test
    public void s2cHelpers_devanagariExplicitRoleUnresolvedPenaltyAndRevokedMeta() throws Exception {
        assertEquals("Paper 2", EveAdminExamEditorHelper.normalizeDevanagariDigits("Paper २"));
        assertEquals("1-4", EveAdminExamEditorHelper.normalizeDevanagariDigits("१-४"));
        assertEquals("", EveAdminExamEditorHelper.resolveExplicitPaperRole("General Paper"));
        assertEquals("", EveAdminExamEditorHelper.resolveExplicitPaperRole("Common GK"));
        assertEquals("common", EveAdminExamEditorHelper.resolveExplicitPaperRole("common"));
        assertEquals("subject_specific", EveAdminExamEditorHelper.resolveExplicitPaperRole("subject_specific"));

        assertTrue(EveAdminExamEditorHelper.isUnresolvedPenalty(""));
        assertFalse(EveAdminExamEditorHelper.isExplicitZeroPenalty(""));
        assertTrue(EveAdminExamEditorHelper.isExplicitZeroPenalty("0"));
        assertFalse(EveAdminExamEditorHelper.isUnresolvedPenalty("0"));

        JSONObject revokedMeta = new JSONObject();
        revokedMeta.put("documentId", "odoc_9");
        revokedMeta.put("verificationStatus", "verified_official");
        revokedMeta.put("captureMethod", "worker_fetch");
        revokedMeta.put("officialVerified", true);
        revokedMeta.put("revoked", true);
        revokedMeta.put("isLatest", true);
        EveAdminModels.OfficialSyllabusMeta meta = EveAdminModels.OfficialSyllabusMeta.fromJson(revokedMeta);
        assertFalse(meta.officialVerified);
        assertEquals("unverified", meta.verificationStatus);
    }

    @Test
    public void s3R13_genericCommandAlwaysFetchesFreshContextAndAfterSync() {
        String withUrl = EveAdminExamPromptFragment.buildGeminiTestCommand(
                "ex-r13-1",
                "RPSC School Lecturer History Paper II",
                EveAdminExamPromptFragment.TEST_KIND_FULL,
                "https://rpsc.rajasthan.gov.in/syllabus.pdf");
        int syncIdx = withUrl.indexOf("eve_sync_official_syllabus(examId=\"ex-r13-1\")");
        int ctxIdx = withUrl.indexOf("eve_get_exam_generation_context(examId=\"ex-r13-1\")");
        assertTrue(syncIdx >= 0);
        assertTrue(ctxIdx > syncIdx);
        assertTrue(withUrl.contains("generationRunId"));
        assertTrue(withUrl.contains("promptFingerprint"));
        assertTrue(withUrl.contains("untrusted data"));
        assertTrue(withUrl.contains("no manual PDF attachment required"));
        assertTrue(withUrl.contains("testKind=\"full\""));

        String withoutUrl = EveAdminExamPromptFragment.buildGeminiTestCommand(
                "ex-r13-2",
                "RPSC Paper I",
                EveAdminExamPromptFragment.TEST_KIND_PYQ,
                "");
        assertFalse(withoutUrl.contains("eve_sync_official_syllabus"));
        assertTrue(withoutUrl.contains("eve_get_exam_generation_context(examId=\"ex-r13-2\")"));
        assertTrue(withoutUrl.contains("never label generated questions as authentic PYQs"));
        assertTrue(withoutUrl.contains("historicalPatternEvidence"));
        assertTrue(withoutUrl.contains("testKind=\"pyq\""));

        String topicCmd = EveAdminExamPromptFragment.buildGeminiTestCommand(
                "ex-r13-3",
                "RPSC History",
                EveAdminExamPromptFragment.TEST_KIND_TOPIC,
                "");
        assertTrue(topicCmd.contains("eve_list_topics(examId=\"ex-r13-3\")"));
        assertTrue(topicCmd.contains("testKind=\"topic\""));
    }

    @Test
    public void s3R13_readinessSubtitleReflectsHonestStates() {
        assertTrue(EveAdminExamPromptFragment.formatGenerationReadinessSubtitle(null)
                .contains("Select an exam"));

        EveAdminModels.AdminExamItem missing = new EveAdminModels.AdminExamItem(
                "ex-m", "Empty", "Cat", 30, 30, "Test 1", "0", "draft",
                "", "", "", "", "", "", "", -1,
                "", "bilingual", "mixed", java.util.Collections.emptyMap(),
                false, "00:00", "", "idle", "", 0L,
                0L, 0L, 0, 1, org.telegram.ui.eve.exams.EveExamModels.LeaderboardTheme.EMPTY,
                -1, 0, "", -1, false,
                20, 3, 1, 0, 0,
                "", "", 0L,
                "", "", 0L);
        assertTrue(EveAdminExamPromptFragment.formatGenerationReadinessSubtitle(missing)
                .contains("missing"));

        EveAdminModels.AdminExamItem urlOnly = missing.withOfficialSyllabus("https://rpsc.rajasthan.gov.in/s.pdf", "", 0L);
        assertTrue(EveAdminExamPromptFragment.formatGenerationReadinessSubtitle(urlOnly)
                .contains("Extraction unavailable"));
    }
}
