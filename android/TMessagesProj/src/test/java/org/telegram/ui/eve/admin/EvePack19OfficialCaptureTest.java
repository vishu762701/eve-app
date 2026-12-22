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
    public void officialBoardRegistry_resolvesAllMajorBoardsAndHindiNames() {
        assertEquals("https://police.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("Rajasthan Police Constable", ""));
        assertEquals("https://police.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("राजस्थान पुलिस कांस्टेबल 2025", ""));
        assertEquals("https://rpsc.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("RPSC RAS Prelims", "RPSC"));
        assertEquals("https://rpsc.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("2nd Grade Teacher", ""));
        assertEquals("https://rssb.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("Rajasthan Patwari", "RSMSSB"));
        assertEquals("https://rssb.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("CET LDC", "RSSB"));
        assertEquals("https://ssc.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("SSC CGL Tier 1", ""));
        assertEquals("https://upsc.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("UPSC CSE Prelims", "UPSC"));
        assertEquals("https://nta.ac.in/",
                EveOfficialBoardRegistry.resolveUrl("JEE Main 2026", "NTA"));
        assertEquals("https://www.rrbcdg.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("RRB NTPC", "रेलवे भर्ती बोर्ड"));
        assertEquals("https://www.ibps.in/",
                EveOfficialBoardRegistry.resolveUrl("IBPS PO", ""));
        assertEquals("https://sbi.co.in/web/careers",
                EveOfficialBoardRegistry.resolveUrl("SBI Clerk", ""));
        assertEquals("https://rajeduboard.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrl("REET Level 2", "RBSE"));

        // Non-word boundary safety: "physics" must NOT match "ssc" or "si".
        assertNull(EveOfficialBoardRegistry.findBoard("Physics Olympiad", "Custom Institute"));
        assertEquals("", EveOfficialBoardRegistry.resolveUrl("Unknown Local Test", ""));

        // Fallback logic: prefer valid https:// URL, reject http:// and fall back to registry.
        assertEquals("https://police.rajasthan.gov.in/recruitment.html",
                EveOfficialBoardRegistry.resolveUrlOrFallback(
                        "https://police.rajasthan.gov.in/recruitment.html",
                        "Rajasthan Police Constable", ""));
        assertEquals("https://police.rajasthan.gov.in/",
                EveOfficialBoardRegistry.resolveUrlOrFallback(
                        "http://insecure.example.com/",
                        "Rajasthan Police Constable", ""));
        assertNotNull(EveOfficialBoardRegistry.findBoard("Constable", "Rajasthan Police"));
    }

    @Test
    public void verificationBadgeMapper_neverFakesVerifiedOfficialOnClientUploads() {
        assertEquals("\u2713 Verified Official",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("verified_official", "worker_fetch"));
        assertEquals("\u2713 Verified Official",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("verified", "worker_fetch"));
        assertEquals("Captured from Official Site \u00b7 Admin Uploaded",
                EveAdminExamEditorHelper.formatVerificationBadgeLabel("admin_uploaded", "webview_capture"));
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
                .contains("Open Official Site"));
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
        stageJson.put("reusedFromVault", true);
        EveAdminModels.StagedSyllabusResult staged = EveAdminModels.StagedSyllabusResult.fromJson(stageJson);
        assertEquals("admin_uploaded", staged.verificationStatus);
        assertEquals("webview_capture", staged.captureMethod);
        assertEquals("Pages 11-15", staged.syllabusPageRange);
        assertEquals("Rajasthan Police", staged.boardName);
        assertEquals(2025, staged.officialYear);
        assertTrue(staged.reusedFromVault);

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
