package org.telegram.ui.eve.admin;

import android.app.Application;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.ui.eve.exams.EvePdfHelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pack 19 unit tests covering curated official board registry lookup (English & Hindi),
 * honest Pack 18.1 verification badge mapping, actionable failureReason hints,
 * %PDF- / 15 MB binary upload validation, and Pack 18.1 JSON model parsing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EvePack19OfficialCaptureTest {

    @Test
    public void categoryInferenceAndDirectPdfChecks_workWithoutBoardRegistry() {
        assertEquals("Police & Defence",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("Rajasthan Police Constable"));
        assertEquals("Teaching",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("2nd Grade Teacher"));
        assertEquals("RAS / State PCS",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("RPSC RAS Prelims"));
        assertEquals("SSC",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("SSC CGL Tier 1"));
        assertEquals("Railways",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("RRB NTPC"));
        assertEquals("Banking",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("IBPS PO"));
        assertEquals("Medical & Engineering",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("JEE Main 2026"));
        assertEquals("",
                EveAdminExamEditorHelper.inferCategoryFromIdentity("Unknown Local Test"));
        assertTrue(EveAdminExamEditorHelper.isDirectDocumentUrl("https://police.rajasthan.gov.in/a.PDF?dl=1#top"));
        assertFalse(EveAdminExamEditorHelper.isDirectDocumentUrl("https://rpsc.rajasthan.gov.in/syllabus"));
        assertFalse(EveAdminExamEditorHelper.isDirectDocumentUrl("https://rpsc.rajasthan.gov.in/viewcommon?Slice=SL"));
    }

    @Test
    public void verificationBadgeMapper_neverFakesVerifiedOfficialOnClientUploads() {
        assertEquals("\u2713 Verified Official",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("verified_official", "worker_fetch"));
        assertEquals("\u2713 Verified Official",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("verified", "worker_fetch"));
        assertEquals("Captured from Official Site \u00b7 Admin Uploaded",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("admin_uploaded", "webview_capture"));
        assertEquals("Official PDF (via Mirror) \u00b7 Review & Confirm",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel(
                        "admin_uploaded", "worker_fetch",
                        "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/"));
        assertEquals("Admin Uploaded",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("admin_uploaded", "admin_upload"));
        assertEquals("Unverified",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("unverified", ""));
        assertEquals("Unverified",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel(null, null));
    }

    @Test
    public void failureReasonMapper_returnsSpecificActionableHints() {
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("http_403_waf")
                .contains("403/WAF"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("http_403_waf")
                .contains("pick the syllabus PDF manually"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("http_404")
                .contains("404"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("ssl_error")
                .contains("SSL certificate error"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("too_large")
                .contains("15 MB"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("timeout")
                .contains("timed out"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("non_pdf_html")
                .contains("web page"));
        assertTrue(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("invalid_pdf_magic")
                .contains("%PDF-"));
        assertFalse(EveAdminExamEditorHelper.formatOfficialFetchFailureMessage("http_403_waf")
                .toLowerCase().contains("unreachable"));
        assertEquals("This is an interview schedule, not a syllabus.",
                EveAdminExamEditorHelper.formatOfficialFetchFailureMessage(
                        "doc_gate_rejected", "This is an interview schedule, not a syllabus."));
        assertEquals("Training Course",
                EveAdminExamEditorHelper.formatDocTypeLabel("training_course"));
    }

    @Test
    public void pdfValidationAndSizeFormatting_enforces15MbAndMagicBytes() {
        assertEquals(15 * 1024 * 1024, EvePdfHelper.OFFICIAL_MAX_PDF_BYTES);

        byte[] valid = "%PDF-1.4\n1 0 obj\n%%EOF\n".getBytes();
        assertEquals("", EvePdfHelper.validateOfficialPdfBytes(valid));

        byte[] html = "<html>not a pdf</html>".getBytes();
        assertEquals("invalid_pdf_magic", EvePdfHelper.validateOfficialPdfBytes(html));
        assertEquals("invalid_pdf_magic", EvePdfHelper.validateOfficialPdfBytes(null));
        assertEquals("invalid_pdf_magic", EvePdfHelper.validateOfficialPdfBytes(new byte[0]));

        byte[] exact15Mb = new byte[15 * 1024 * 1024];
        System.arraycopy(valid, 0, exact15Mb, 0, valid.length);
        assertEquals("", EvePdfHelper.validateOfficialPdfBytes(exact15Mb));

        byte[] over15Mb = new byte[15 * 1024 * 1024 + 1];
        System.arraycopy(valid, 0, over15Mb, 0, valid.length);
        assertEquals("too_large", EvePdfHelper.validateOfficialPdfBytes(over15Mb));

        assertEquals("0 B", EvePdfHelper.formatPdfFileSize(0L));
        assertEquals("420 KB", EvePdfHelper.formatPdfFileSize(420L * 1024L));
        assertEquals("6.5 MB", EvePdfHelper.formatPdfFileSize(Math.round(6.5 * 1024.0 * 1024.0)));
    }

    @Test
    public void models_parsePack181VerificationCaptureFailureAndMetadataFields() throws Exception {
        JSONObject lookupJson = new JSONObject();
        lookupJson.put("officialName", "Rajasthan Police Constable");
        lookupJson.put("conductingBoard", "Rajasthan Police");
        lookupJson.put("timeLimitMinutes", 120);
        lookupJson.put("verificationStatus", "unverified");
        lookupJson.put("failureReason", "http_403_waf");
        lookupJson.put("captureMethod", "");
        EveAdminModels.AiExamLookupResult lookup = EveAdminModels.AiExamLookupResult.fromJson(lookupJson);
        assertFalse(lookup.isVerified);
        assertEquals("unverified", lookup.verificationStatus);
        assertEquals("http_403_waf", lookup.failureReason);

        JSONObject stageJson = new JSONObject();
        stageJson.put("staged", true);
        stageJson.put("syllabusUrl", "/api/admin/ai/syllabus-stage/preview?k=tg%3A1&name=a.pdf");
        stageJson.put("syllabusFileName", "a.pdf");
        stageJson.put("verificationStatus", "admin_uploaded");
        stageJson.put("captureMethod", "webview_capture");
        stageJson.put("syllabusPageRange", "Pages 11-15");
        stageJson.put("boardName", "Rajasthan Police");
        stageJson.put("officialYear", 2025);
        stageJson.put("sourceUrl", "https://police.rajasthan.gov.in/a.pdf");
        stageJson.put("mirrorSourceUrl", "https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/");
        stageJson.put("sourceMirrorHost", "doc.sarkariresults.org.in");
        stageJson.put("docType", "syllabus");
        stageJson.put("page1Heading", "Rajasthan Police Constable Recruitment 2025 Syllabus");
        stageJson.put("reusedFromVault", false);
        EveAdminModels.StagedSyllabusResult staged = EveAdminModels.StagedSyllabusResult.fromJson(stageJson);
        assertEquals("admin_uploaded", staged.verificationStatus);
        assertEquals("webview_capture", staged.captureMethod);
        assertEquals("Pages 11-15", staged.syllabusPageRange);
        assertEquals("Rajasthan Police", staged.boardName);
        assertEquals(2025, staged.officialYear);
        assertFalse(staged.reusedFromVault);
        assertEquals("syllabus", staged.docType);
        assertEquals("Rajasthan Police Constable Recruitment 2025 Syllabus", staged.page1Heading);
        assertEquals("https://www.sarkariresult.com/rpsc/rajasthan-police-constable-apr25/", staged.mirrorSourceUrl);
        assertEquals("doc.sarkariresults.org.in", staged.sourceMirrorHost);

        JSONObject rejectJson = new JSONObject();
        rejectJson.put("staged", false);
        rejectJson.put("failureReason", "doc_gate_rejected");
        rejectJson.put("reason", "This is a training/basic course syllabus, not a recruitment exam syllabus.");
        rejectJson.put("doc_type", "training_course");
        EveAdminModels.StagedSyllabusResult rejected = EveAdminModels.StagedSyllabusResult.fromJson(rejectJson);
        assertFalse(rejected.staged);
        assertEquals("training_course", rejected.docType);
        assertEquals("This is a training/basic course syllabus, not a recruitment exam syllabus.", rejected.gateRejectReason);

        JSONObject recheckJson = new JSONObject();
        recheckJson.put("examId", "ex_1");
        recheckJson.put("rechecked", true);
        recheckJson.put("revoked", true);
        recheckJson.put("gateDecision", "REJECT");
        recheckJson.put("reason", "This is a press note, not a syllabus.");
        recheckJson.put("docType", "press_note");
        recheckJson.put("verifierVersion", "pack20b-blind-v2");
        EveAdminModels.SyllabusRecheckResult recheck = EveAdminModels.SyllabusRecheckResult.fromJson(recheckJson);
        assertTrue(recheck.rechecked);
        assertTrue(recheck.revoked);
        assertEquals("REJECT", recheck.gateDecision);
        assertEquals("press_note", recheck.docType);

        JSONObject metaJson = new JSONObject();
        metaJson.put("boardName", "Rajasthan Police");
        metaJson.put("examName", "Constable 2025");
        metaJson.put("officialYear", 2025);
        metaJson.put("syllabusPageRange", "Pages 10-14");
        metaJson.put("syllabusOutline", "Part A: Reasoning");
        metaJson.put("isNotificationPdf", true);
        metaJson.put("scannedOrGarbled", false);
        metaJson.put("sha256", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        EveAdminModels.PdfMetadataResult meta = EveAdminModels.PdfMetadataResult.fromJson(metaJson);
        assertTrue(meta.isNotificationPdf);
        assertEquals("Pages 10-14", meta.syllabusPageRange);
        assertEquals("Part A: Reasoning", meta.syllabusOutline);
    }
}
