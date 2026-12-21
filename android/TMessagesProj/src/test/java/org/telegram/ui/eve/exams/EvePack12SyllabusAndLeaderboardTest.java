package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
}
