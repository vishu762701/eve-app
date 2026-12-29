package org.telegram.ui.eve.admin;

import org.json.JSONObject;
import org.junit.Test;
import org.telegram.ui.eve.exams.EvePdfHelper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * EVE-4B-BATCH-1 JVM unit tests: domain allowlist parity, actionable state mapping,
 * 3-way StagedSyllabusResult parsing, and optional marking-rules builder (no silent fallback).
 */
public class EveBatch4B1Test {

    @Test
    public void domainAllowlistParityMatchesBackend() {
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("rpsc.rajasthan.gov.in"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("ssc.nic.in"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("sbi.bank.in"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("nmc.org.in"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("ibps.in"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("nta.ac.in"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("jeeadv.ac.in"));
        assertTrue(EvePdfHelper.isAllowlistedOfficialHost("aiimsexams.ac.in"));

        // Arbitrary .ac.in/.edu.in are discovery leads only, NOT auto-approved official
        assertFalse(EvePdfHelper.isAllowlistedOfficialHost("somecollege.ac.in"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialHost("myuniversity.edu.in"));
        assertTrue(EvePdfHelper.isDiscoveryLeadHost("somecollege.ac.in"));
        assertTrue(EvePdfHelper.isDiscoveryLeadHost("myuniversity.edu.in"));
        assertTrue(EvePdfHelper.isDiscoveryLeadUrl("https://somecollege.ac.in/syllabus.pdf"));

        // Never blanket-allow arbitrary .org.in/.bank.in/.co.in or local hosts
        assertFalse(EvePdfHelper.isAllowlistedOfficialHost("evil.org.in"));
        assertFalse(EvePdfHelper.isDiscoveryLeadHost("evil.org.in"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialHost("fake.bank.in"));
        assertFalse(EvePdfHelper.isDiscoveryLeadHost("fake.bank.in"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialHost("coaching.co.in"));
        assertFalse(EvePdfHelper.isDiscoveryLeadHost("coaching.co.in"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialHost("localhost"));
        assertFalse(EvePdfHelper.isAllowlistedOfficialHost("127.0.0.1"));
    }

    @Test
    public void actionableStatesNeverTurnAuthErrorsIntoPortalErrors() {
        assertEquals(EveExamDiscoveryCoordinator.STATE_AUTH_REQUIRED,
                EveExamDiscoveryCoordinator.mapActionableState(401, "", "", "http_403_waf", "", ""));
        assertEquals(EveExamDiscoveryCoordinator.STATE_PERMISSION_DENIED,
                EveExamDiscoveryCoordinator.mapActionableState(403, "", "device_capture_required", "http_403_waf", "", ""));
        assertFalse(EveExamDiscoveryCoordinator.classifyHonestError(403, "").toLowerCase().contains("official authority"));

        assertEquals(EveExamDiscoveryCoordinator.STATE_PROVIDER_LIMIT_REACHED,
                EveExamDiscoveryCoordinator.mapActionableState(429, "", "", "", "", ""));
        assertEquals(EveExamDiscoveryCoordinator.STATE_PROVIDER_LIMIT_REACHED,
                EveExamDiscoveryCoordinator.mapActionableState(432, "", "", "", "", ""));
        assertEquals(EveExamDiscoveryCoordinator.STATE_HTML_ONLY,
                EveExamDiscoveryCoordinator.mapActionableState(200, "", "", "non_pdf_html", "", ""));
        assertEquals(EveExamDiscoveryCoordinator.STATE_METADATA_REVIEW_REQUIRED,
                EveExamDiscoveryCoordinator.mapActionableState(200, "", "", "", "verified_attached", "partial"));
        assertEquals(EveExamDiscoveryCoordinator.STATE_VERIFIED_ATTACHED,
                EveExamDiscoveryCoordinator.mapActionableState(200, "", "", "", "verified_attached", "verified"));
        assertEquals(EveExamDiscoveryCoordinator.STATE_PORTAL_INTERACTION_REQUIRED,
                EveExamDiscoveryCoordinator.mapActionableState(200, "", "device_capture_required", "http_403_waf", "", ""));
    }

    @Test
    public void stagedSyllabusResultParsesThreeWaySeparation() throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("staged", true);
        obj.put("verificationStatus", "verified_official");
        obj.put("captureMethod", "worker_fetch");
        obj.put("examIdentityStatus", "resolved");
        obj.put("documentStatus", "verified_attached");
        obj.put("metadataStatus", "partial");
        obj.put("actionableState", "METADATA_REVIEW_REQUIRED");
        obj.put("officialSearchUsed", true);
        obj.put("officialSearchCached", true);
        obj.put("officialSearchStatus", "ok");

        EveAdminModels.StagedSyllabusResult parsed = EveAdminModels.StagedSyllabusResult.fromJson(obj);
        assertTrue(parsed.staged);
        assertEquals("resolved", parsed.getExamIdentityStatus());
        assertEquals("verified_attached", parsed.getDocumentStatus());
        assertEquals("partial", parsed.getMetadataStatus());
        assertEquals("METADATA_REVIEW_REQUIRED", parsed.getActionableState());
        assertTrue(parsed.isOfficialSearchUsed());
        assertTrue(parsed.isOfficialSearchCached());
        assertEquals("ok", parsed.getOfficialSearchStatus());
    }

    @Test
    public void buildMarkingRulesOptionalAvoidsSilentTotalMarksFallback() {
        assertNull(EveAdminExamEditorHelper.buildMarkingRulesOptional(
                0, "", "1/3", false, "0", "0", "10", "0", true));
        assertNull(EveAdminExamEditorHelper.buildMarkingRulesOptional(
                150, "", "1/3", false, "0", "0", "10", "0", true));
        assertNotNull(EveAdminExamEditorHelper.buildMarkingRulesOptional(
                150, "200", "1/3", false, "0", "0", "10", "0", true));
    }

    @Test
    public void categoryInferenceAndNeutralUnknown() {
        assertEquals("Teaching", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("Rpsc grade 1"));
        assertEquals("Teaching", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("RPSC School Lecturer"));
        assertEquals("Police & Defence", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("Rajasthan Police"));
        assertEquals("Police & Defence", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("Rajasthan Police SI"));
        assertEquals("", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("Unknown Mystery Board 2026"));
    }

    @Test
    public void deviceFallbackBlocksProviderAndAuthErrorsAndDirectFetchBlocksHtml() {
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("timeout", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("http_403_waf", 200));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("http_5xx", 502));

        // Provider quota / auth / non-PDF / gate errors MUST NEVER trigger phone fallback
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("provider_limit_reached", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("quota_exceeded", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("auth_expired", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("admin_forbidden", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("doc_gate_rejected", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("non_pdf_html", 200));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("timeout", 401));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("timeout", 403));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("timeout", 429));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForDevicePortalFallback("timeout", 432));

        // Direct-only fetch skips non-PDF HTML pages and honors non-positive budget immediately
        assertNull(EvePdfHelper.fetchDirectOfficialPdfFromDevice(
                java.util.Collections.singletonList("https://rpsc.rajasthan.gov.in/syllabus"),
                5000L, null));
        assertNull(EvePdfHelper.fetchDirectOfficialPdfFromDevice(
                java.util.Collections.singletonList("https://rpsc.rajasthan.gov.in/Static/Syllabus/test.pdf"),
                0L, null));
    }

    @Test
    public void optionBAutoSearchEligibilityAndSafeWebViewIsolation() {
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch(""));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("RA"));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("123"));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("2026"));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("---"));
        assertFalse(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("\u200B\u200C\uFEFF"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("sat"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("SAT"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("Jee"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("jee"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("Cat"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("Ras"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("CAT"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("GRE"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("IELTS"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("JLPT N3"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("日本語能力"));
        assertTrue(EveExamDiscoveryCoordinator.isEligibleForAutoOnlineSearch("राजस्थान"));

        // Canonical storage ref parity (raw/wrapped R2 + traversal/encoding rejection)
        assertEquals("syllabi/Test_Syllabus.pdf", EvePdfHelper.extractCanonicalSyllabusStorageRef("r2://syllabi/Test_Syllabus.pdf"));
        assertEquals("syllabi/Test_Syllabus.pdf", EvePdfHelper.extractCanonicalSyllabusStorageRef("/api/exams/e1/syllabus?k=r2%3A%2F%2Fsyllabi%2FTest_Syllabus.pdf"));
        assertEquals("", EvePdfHelper.extractCanonicalSyllabusStorageRef("r2://other/secret.pdf"));
        assertEquals("", EvePdfHelper.extractCanonicalSyllabusStorageRef("syllabi/../secret.pdf"));
        assertEquals("", EvePdfHelper.extractCanonicalSyllabusStorageRef("/api/exams/e1/syllabus?k=syllabi%2F%252e%252e%2Fsecret.pdf"));
        assertEquals("", EvePdfHelper.extractCanonicalSyllabusStorageRef("/api/exams/e1/syllabus?k=tg:a&ref=tg:b"));

        // R8: Only allowlisted official portals open inside EveOfficialPortalWebViewSheet
        assertTrue(EveExamDiscoveryCoordinator.shouldOpenInOfficialPortalWebView("https://rpsc.rajasthan.gov.in/syllabus"));
        assertFalse(EveExamDiscoveryCoordinator.shouldOpenInOfficialPortalWebView("https://www.collegeboard.org/sat"));
        assertFalse(EveExamDiscoveryCoordinator.shouldOpenInOfficialPortalWebView("https://www.jlpt.jp/e/about/levelsummary.html"));
    }

    @Test
    public void catalogSearchResultParsesAndDeduplicatesCachedLeads() throws Exception {
        org.json.JSONArray matches = new org.json.JSONArray();
        JSONObject match = new JSONObject();
        match.put("displayName", "NEET UG");
        match.put("boardKey", "nta");
        match.put("boardName", "NTA");
        match.put("sourceCategory", "directory_seed");
        match.put("portalSeedUrl", "https://neet.nta.nic.in/");
        matches.put(match);

        org.json.JSONArray leads = new org.json.JSONArray();
        JSONObject dupLead = new JSONObject();
        dupLead.put("url", "https://neet.nta.nic.in/");
        dupLead.put("title", "Duplicate Portal");
        dupLead.put("host", "neet.nta.nic.in");
        leads.put(dupLead);

        JSONObject httpLead = new JSONObject();
        httpLead.put("url", "http://insecure.example.com/syllabus.pdf");
        httpLead.put("title", "Insecure PDF");
        httpLead.put("host", "insecure.example.com");
        leads.put(httpLead);

        JSONObject validCachedPdf = new JSONObject();
        validCachedPdf.put("url", "https://www.nmc.org.in/neet-ug-syllabus-2026.pdf");
        validCachedPdf.put("title", "NMC NEET UG Syllabus 2026");
        validCachedPdf.put("host", "www.nmc.org.in");
        validCachedPdf.put("boardName", "NMC");
        validCachedPdf.put("isPdf", true);
        validCachedPdf.put("isOfficialAllowlisted", true);
        validCachedPdf.put("cycleYear", 2026);
        leads.put(validCachedPdf);

        JSONObject root = new JSONObject();
        JSONObject data = new JSONObject();
        data.put("matches", matches);
        data.put("cachedLeads", leads);
        root.put("data", data);

        EveAdminModels.CatalogSearchResult parsed = EveAdminModels.CatalogSearchResult.fromJson("NEET UG", root);
        assertEquals(2, parsed.cachedLeads.size()); // http lead dropped
        EveAdminModels.AiExamSuggestResult suggest = parsed.toSuggestResult();
        assertEquals(2, suggest.suggestions.size()); // duplicate portal URL deduped against match
        EveAdminModels.AiExamSuggestionItem cachedItem = suggest.suggestions.get(1);
        assertTrue(cachedItem.sourceUrls.contains("https://www.nmc.org.in/neet-ug-syllabus-2026.pdf"));
        assertTrue(cachedItem.shortMeta.contains("Cached"));
        assertEquals("unverified", cachedItem.verificationStatus);
    }
}
