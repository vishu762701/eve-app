package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

/**
 * Pack 12 pure JVM unit tests for client-side India-IP fallback URL/PDF validation,
 * HTML PDF discovery, and readable exam-named syllabus PDF filenames.
 */
public class EvePack12SyllabusAndLeaderboardTest {

    @Test
    public void officialUrlAllowlist_enforcesHttpsAndIndianOfficialDomains() {
        assertTrue(EvePdfHelper.isAllowlistedOfficialUrl("https://police.rajasthan.gov.in/"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialUrl("https://rpsc.rajasthan.gov.in/Static/Syllabus/ras.pdf"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialUrl("https://nta.ac.in/Download/NEET_UG.pdf"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialUrl("https://ssc.nic.in/Portal/Syllabus"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialUrl("https://ibps.in/syllabus.pdf"));

        assertFalse(EvePdfHelper.isAllowlistedOfficialUrl(null));
        assertFalse(EvePdfHelper.isAllowlistedOfficialUrl(""));
        assertFalse(EvePdfHelper.isAllowlistedOfficialUrl("http://police.rajasthan.gov.in/"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialUrl("https://rpsc.rajasthan.gov.in.evil.com/syl.pdf"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialUrl("https://127.0.0.1/syllabus.pdf"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialUrl("https://localhost/syllabus.pdf"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialUrl("https://user:pass@rpsc.rajasthan.gov.in/s.pdf"));
    }

    @Test
    public void htmlPdfDiscovery_ranksSyllabusPdfLinksAndRejectsExternalUrls() {
        String html = "<html><body>"
                + "<a href=\"/Static/Notice/tender.pdf\">Tender PDF</a>"
                + "<a href=\"https://evil.example.org/constable_syllabus.pdf\">Evil Syllabus PDF</a>"
                + "<a href=\"javascript:void(0)\">Click</a>"
                + "<a href=\"/uploads/constable_syllabus_2026.pdf?dl=1&amp;v=2\">Police Constable Detailed Syllabus PDF</a>"
                + "</body></html>";
        List<String> ranked = EvePdfHelper.extractCandidatePdfUrlsFromHtml(
                html,
                "https://police.rajasthan.gov.in/recruitment",
                "Rajasthan Police Constable");
        assertFalse(ranked.isEmpty());
        assertEquals("https://police.rajasthan.gov.in/uploads/constable_syllabus_2026.pdf?dl=1&v=2", ranked.get(0));
        for (String u : ranked) {
            assertFalse(u.contains("evil.example.org"));
            assertFalse(u.startsWith("javascript:"));
        }
    }

    @Test
    public void pdfValidationAndReadableExamFilename_enforcesMagicBytesAndCleanNames() {
        assertTrue(EvePdfHelper.hasPdfMagicBytes(new byte[] { '%', 'P', 'D', 'F', '-', '1', '.', '4' }));
        assertFalse(EvePdfHelper.hasPdfMagicBytes(new byte[] { '<', 'h', 't', 'm', 'l' }));
        assertFalse(EvePdfHelper.hasPdfMagicBytes(null));

        assertEquals("NEET UG Syllabus.pdf", EvePdfHelper.buildReadableExamSyllabusFileName("NEET UG"));
        assertEquals("RPSC RAS Prelims Syllabus.pdf", EvePdfHelper.buildReadableExamSyllabusFileName("RPSC RAS Prelims Syllabus.pdf"));
        assertEquals("Official Exam Syllabus.pdf", EvePdfHelper.buildReadableExamSyllabusFileName("   "));
    }

    @Test
    public void downloadAndShareFilenames_useExactExamNameNeverUuid() {
        assertEquals(
                "NEET UG Syllabus.pdf",
                EvePdfHelper.resolveSyllabusDownloadFileName("NEET UG", "3a12f4c8-9999-4111-8888-abcdef123456.pdf"));
        assertEquals(
                "Rajasthan Police Constable Syllabus.pdf",
                EvePdfHelper.resolveSyllabusDownloadFileName("Rajasthan Police Constable", "official-syllabus.pdf"));
        assertEquals(
                "SSC CGL Tier 1.pdf",
                EvePdfHelper.resolveSyllabusDownloadFileName(null, "SSC CGL Tier 1"));
        assertEquals(
                "JEE Advanced Syllabus.pdf",
                EvePdfHelper.sanitizePublicDownloadFileName("JEE: Advanced / Syllabus?", "Syllabus.pdf"));
    }

    @Test
    public void leaderboardEntry_parsesPhotoUrlAndPreservesBackwardCompatibleDefaults() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject()
                .put("userId", "pub_1")
                .put("publicId", "pub_1")
                .put("examId", "ex-1")
                .put("examName", "NEET UG")
                .put("displayName", "Aarav")
                .put("photoUrl", "/api/users/u1/avatar?v=12")
                .put("score", 680.0)
                .put("total", 720)
                .put("accuracy", 95)
                .put("timestamp", 1770000000000L)
                .put("timeTakenSeconds", 3600));
        List<EveExamModels.LeaderboardEntry> parsed = EveExamRepository.parseLeaderboardEntries(arr);
        assertEquals(1, parsed.size());
        assertEquals("/api/users/u1/avatar?v=12", parsed.get(0).photoUrl);

        EveExamModels.LeaderboardEntry legacy = new EveExamModels.LeaderboardEntry(
                "u2", "ex-1", "NEET UG", "Diya", 640.0, 720, 90, 1770000000000L, 3800);
        assertEquals("", legacy.photoUrl);
    }

    @Test
    public void pdfHelper_dataAttrsIframeHttpUpgradeAndSubPage_extractsAllowlistedOnly() {
        assertEquals(
                "https://police.rajasthan.gov.in/raj/police/constable%20syllabus.pdf",
                EvePdfHelper.upgradeAllowlistedHttpToHttps("http://police.rajasthan.gov.in/raj/police/constable syllabus.pdf"));
        assertEquals(
                "http://evil.example.com/syllabus.pdf",
                EvePdfHelper.upgradeAllowlistedHttpToHttps("http://evil.example.com/syllabus.pdf"));
        assertTrue(EvePdfHelper.isDeepAllowlistedOfficialUrl("https://police.rajasthan.gov.in/raj/police/constable-syllabus"));
        assertFalse(EvePdfHelper.isDeepAllowlistedOfficialUrl("https://police.rajasthan.gov.in/"));
        assertFalse(EvePdfHelper.isDeepAllowlistedOfficialUrl("https://evil.example.com/raj/police/syllabus.pdf"));

        String html = "<html><body>"
                + "<a href=\"/raj/police/constable-recruitment\">Constable Recruitment Syllabus</a>"
                + "<a href=\"https://evil.example.com/recruitment\">External</a>"
                + "<button data-href=\"http://police.rajasthan.gov.in/uploads/constable syllabus.pdf\">Download</button>"
                + "<iframe src=\"/embed/syllabus_viewer.pdf?doc=1\"></iframe>"
                + "<div onclick=\"window.open('/circulars/constable_pattern.pdf')\">Open</div>"
                + "</body></html>";

        List<String> pdfs = EvePdfHelper.extractCandidatePdfUrlsFromHtml(
                html,
                "https://police.rajasthan.gov.in/raj/police/home",
                "Rajasthan Police Constable");
        assertTrue(pdfs.contains("https://police.rajasthan.gov.in/uploads/constable%20syllabus.pdf"));
        assertTrue(pdfs.contains("https://police.rajasthan.gov.in/embed/syllabus_viewer.pdf?doc=1"));
        assertTrue(pdfs.contains("https://police.rajasthan.gov.in/circulars/constable_pattern.pdf"));

        List<String> subPages = EvePdfHelper.extractCandidateSubPageUrlsFromHtml(
                html,
                "https://police.rajasthan.gov.in/raj/police/home",
                "Rajasthan Police Constable");
        assertEquals(1, subPages.size());
        assertEquals("https://police.rajasthan.gov.in/raj/police/constable-recruitment", subPages.get(0));
    }
}
