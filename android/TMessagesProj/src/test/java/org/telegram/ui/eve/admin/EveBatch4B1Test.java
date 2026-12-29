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
        assertEquals("Teaching", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("RPSC First Grade"));
        assertEquals("Teaching", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("RPSC Second Grade"));
        assertEquals("Teaching", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("RPSC School Lecturer"));
        assertEquals("", EveExamDiscoveryCoordinator.inferCategoryFromIdentity("ABRSM Grade 1 Piano"));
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
        match.put("sourceCategory", "scope_option");
        match.put("portalSeedUrl", "https://neet.nta.nic.in/");
        matches.put(match);

        JSONObject seedEcho = new JSONObject();
        seedEcho.put("displayName", "NEET");
        seedEcho.put("boardKey", "nta");
        seedEcho.put("boardName", "NTA");
        seedEcho.put("sourceCategory", "directory_seed");
        seedEcho.put("portalSeedUrl", "https://neet.nta.nic.in/");
        matches.put(seedEcho);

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
        // EVE-4B Batch 2.0 (R2): Raw cached web URLs (cachedLeads) MUST NEVER appear in Exam Name dropdown.
        EveAdminModels.AiExamSuggestResult suggest = parsed.toSuggestResult();
        assertEquals(1, suggest.suggestions.size());
        assertEquals("NEET UG", suggest.suggestions.get(0).officialName);
        assertEquals("unverified", suggest.suggestions.get(0).verificationStatus);
        assertFalse(suggest.suggestions.get(0).shortMeta.contains("Cached"));
    }

    @Test
    public void imeSafeSchedulingAndIntentionalCardAutoFill() throws Exception {
        // Active Gboard/Samsung composing span on single words ("Jee", "Neet") NEVER silently drops suggestions.
        EveExamDiscoveryCoordinator.SuggestScheduleDecision jeeComp =
                EveExamDiscoveryCoordinator.decideSuggestSchedule("Jee", true, false, true, 2);
        assertTrue(jeeComp.shouldScheduleCatalog);
        assertTrue(jeeComp.catalogDelayMs >= EveExamDiscoveryCoordinator.CATALOG_AUTO_SEARCH_DEBOUNCE_MS);
        assertTrue(jeeComp.shouldScheduleIdentity);
        assertEquals(EveExamDiscoveryCoordinator.OFFICIAL_AUTO_SEARCH_DEBOUNCE_MS, jeeComp.identityDelayMs);
        assertTrue(jeeComp.deferredForComposing);

        EveExamDiscoveryCoordinator.SuggestScheduleDecision neetDone =
                EveExamDiscoveryCoordinator.decideSuggestSchedule("Neet", false, false, true, 2);
        assertTrue(neetDone.shouldScheduleCatalog);
        assertEquals(EveExamDiscoveryCoordinator.CATALOG_AUTO_SEARCH_DEBOUNCE_MS, neetDone.catalogDelayMs);
        assertTrue(neetDone.shouldScheduleIdentity);
        assertFalse(neetDone.deferredForComposing);

        // Non-destructive preservation on empty/429/error online response
        assertTrue(EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(3, "jee", "JEE"));
        assertFalse(EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(0, "jee", "JEE"));
        assertFalse(EveExamDiscoveryCoordinator.shouldPreserveCardsOnOnlineFailure(3, "jee", "neet"));

        // Intentional Exam Card tap updates primary identity ("name") even after typing marked it manual,
        // while preserving independently edited fields ("minutes", "category").
        java.util.Map<String, String> owners = new java.util.HashMap<>();
        owners.put("name", "manual");
        owners.put("minutes", "manual");
        owners.put("category", "manual");
        assertTrue(EveAdminExamEditorHelper.shouldApplyIntentionalCardField(owners, "name", true));
        assertTrue(EveAdminExamEditorHelper.shouldApplyIntentionalCardField(owners, "board", true));
        assertFalse(EveAdminExamEditorHelper.shouldApplyIntentionalCardField(owners, "minutes", false));
        assertFalse(EveAdminExamEditorHelper.shouldApplyIntentionalCardField(owners, "category", false));
        assertTrue(EveAdminExamEditorHelper.shouldApplyIntentionalCardField(owners, "neg", false));

        // identityCards[] parser caps at 5 and rejects raw URLs / .pdf filenames
        org.json.JSONArray cards = new org.json.JSONArray();
        JSONObject urlCard = new JSONObject();
        urlCard.put("officialName", "https://example.com/fake");
        cards.put(urlCard);
        JSONObject pdfCard = new JSONObject();
        pdfCard.put("officialName", "B199401234567890123456.pdf");
        cards.put(pdfCard);
        for (int i = 1; i <= 7; i++) {
            JSONObject c = new JSONObject();
            c.put("officialName", "Global Exam " + i);
            c.put("conductingBoard", "Board " + i);
            c.put("officialDomain", "exam" + i + ".org");
            c.put("officialDomainAllowlisted", false);
            cards.put(c);
        }
        JSONObject envelope = new JSONObject();
        envelope.put("query", "global");
        envelope.put("identityCards", cards);
        EveAdminModels.AiExamSuggestResult parsedCards = EveAdminModels.AiExamSuggestResult.fromJson(envelope);
        assertEquals(5, parsedCards.suggestions.size());
        assertEquals("Global Exam 1", parsedCards.suggestions.get(0).officialName);
    }

    @Test
    public void readablePdfTitlesEditModeExamIdAndSanitizedDiagnostics() {
        // R5: Opaque hash / UUID / numeric PDF filenames NEVER appear as primary document titles.
        assertTrue(EvePdfHelper.isOpaqueHashFileName("B1994A82C3D4E5F6.pdf"));
        assertTrue(EvePdfHelper.isOpaqueHashFileName("550e8400-e29b-41d4-a716-446655440000.pdf"));
        assertTrue(EvePdfHelper.isOpaqueHashFileName("2026041299887766.pdf"));
        assertFalse(EvePdfHelper.isOpaqueHashFileName("JEE_Advanced_Syllabus_2026.pdf"));
        assertEquals("RPSC School Lecturer \u2014 Official Syllabus PDF",
                EvePdfHelper.deriveReadablePdfTitle("B1994A82C3D4E5F6.pdf", "RPSC School Lecturer", "B1994A82C3D4E5F6.pdf", true));
        assertEquals("Official Syllabus Notification 2026",
                EvePdfHelper.deriveReadablePdfTitle("Official Syllabus Notification 2026", "JEE Advanced", "B1994A82C3D4E5F6.pdf", true));

        // R8: Edit-mode examId preserved cleanly through withExamId().
        EveAdminModels.SyllabusIdentityRequest baseReq = new EveAdminModels.SyllabusIdentityRequest(
                "RPSC", "", "School Lecturer", "", "", "Paper I", "common", "History", "", 2026, "", false);
        assertEquals("", baseReq.examId);
        EveAdminModels.SyllabusIdentityRequest editReq = baseReq.withExamId("exam_edit_42");
        assertEquals("exam_edit_42", editReq.examId);
        assertEquals("RPSC", editReq.boardName);
        assertEquals("Paper I", editReq.paper);

        // R9: Sanitized diagnostics contain NO raw query, secrets, cookies, or signed URLs.
        String diag = EveExamDiscoveryCoordinator.formatSafeSuggestDiagnostics(true, true, 2, 5, 200, "identity_ok");
        assertEquals("elig=1 comp=1 cat=2 id=5 http=200 out=identity_ok", diag);
        assertFalse(diag.contains("http://"));
        assertFalse(diag.contains("https://"));
        assertFalse(diag.contains("AIza"));
    }

    @Test
    public void batch22ThreeStateVerificationCycleYearDiagnosticsAndUiHelpers() throws Exception {
        // 1) End-to-end officialYear preservation + 3-state verification + sanitized diagnostics
        JSONObject card = new JSONObject();
        card.put("officialName", "NEET UG 2026");
        card.put("conductingBoard", "NTA");
        card.put("officialDomain", "neet.nta.nic.in");
        card.put("officialDomainAllowlisted", true);
        card.put("officialYear", 2026);
        card.put("identityVerificationStatus", "verified_official");
        card.put("documentVerificationStatus", "unverified");
        card.put("metadataVerificationStatus", "partial");
        EveAdminModels.AiExamSuggestionItem parsedCard = EveAdminModels.AiExamSuggestResult.fromIdentityCardJson(card);
        assertNotNull(parsedCard);
        assertEquals(2026, parsedCard.officialYear);
        assertEquals("verified_official", parsedCard.getIdentityVerificationStatus());
        assertEquals("unverified", parsedCard.getDocumentVerificationStatus());
        assertEquals("partial", parsedCard.getMetadataVerificationStatus());
        assertTrue(parsedCard.isIdentityVerified());
        assertFalse(parsedCard.isVerified);

        // 2) Diagnostics parsed cleanly on fallback result without leaking secrets
        JSONObject envelope = new JSONObject();
        envelope.put("query", "TNPSC");
        envelope.put("aiEnrichmentStatus", "unavailable");
        org.json.JSONArray cards = new org.json.JSONArray();
        cards.put(card);
        envelope.put("identityCards", cards);
        JSONObject d = new JSONObject();
        d.put("endpoint", "/exam-suggest");
        d.put("errorCode", "AI_NOT_CONFIGURED");
        d.put("requestId", "abc123def456");
        d.put("workerVersion", "v22");
        d.put("configuredKeyCount", 0);
        d.put("fallbackCount", 1);
        envelope.put("diagnostics", d);
        EveAdminModels.AiExamSuggestResult sugRes = EveAdminModels.AiExamSuggestResult.fromJson(envelope);
        assertTrue(sugRes.isFallback);
        assertEquals("/exam-suggest", sugRes.diagEndpoint);
        assertEquals("AI_NOT_CONFIGURED", sugRes.diagErrorCode);
        assertEquals(0, sugRes.diagConfiguredKeyCount);

        // 3) Transparent 503 diagnostics without leaking secrets/JWTs/URLs
        String msg503 = EveExamDiscoveryCoordinator.classifyHonestErrorWithDiagnostics(
                503, "", "/exam-suggest", "AI_NOT_CONFIGURED", "req123456789", 0);
        assertTrue(msg503.contains("AI_NOT_CONFIGURED"));
        assertTrue(msg503.contains("keys=0"));
        assertTrue(msg503.contains("/exam-suggest"));
        String leakAttempt = EveExamDiscoveryCoordinator.classifyHonestErrorWithDiagnostics(
                503, "AIzaSecretToken", "https://evil.com/leak", "eyJhbGciOiJIUzI1NiJ9.payload", "Bearer xyz", 0);
        assertFalse(leakAttempt.contains("AIza"));
        assertFalse(leakAttempt.contains("eyJ"));
        assertFalse(leakAttempt.contains("Bearer"));
        assertFalse(leakAttempt.contains("evil.com"));

        // 4) Context-sensitive top PDF/Link bar visibility
        assertFalse(EveAdminExamEditorHelper.shouldShowTopSyllabusBar(true, "", false, false, false, false, false));
        assertFalse(EveAdminExamEditorHelper.shouldShowTopSyllabusBar(true, "N", false, false, false, false, false));
        assertTrue(EveAdminExamEditorHelper.shouldShowTopSyllabusBar(true, "NEET", false, false, false, false, false));
        assertTrue(EveAdminExamEditorHelper.shouldShowTopSyllabusBar(true, "", false, true, false, false, false));
        assertTrue(EveAdminExamEditorHelper.shouldShowTopSyllabusBar(false, "", false, false, false, false, false));

        // 5) Centralized identity-change invalidation
        assertFalse(EveAdminExamEditorHelper.shouldInvalidateIdentityOnNameEdit("", "", "NEET"));
        assertFalse(EveAdminExamEditorHelper.shouldInvalidateIdentityOnNameEdit("NEET UG 2026", "NEET UG", "NEET UG"));
        assertTrue(EveAdminExamEditorHelper.shouldInvalidateIdentityOnNameEdit("NEET UG 2026", "NEET UG", "JEE Main"));
        assertTrue(EveAdminExamEditorHelper.shouldInvalidateIdentityOnNameEdit("NEET UG 2026", "NEET UG", ""));

        // 6) Green/blue vs red checkmark badge visual mapping
        assertEquals(EveAdminExamEditorHelper.VerificationBadgeVisual.VERIFIED_GREEN,
                EveAdminExamEditorHelper.resolveVerificationBadgeVisual("verified_official", "worker_fetch", ""));
        assertEquals(EveAdminExamEditorHelper.VerificationBadgeVisual.OFFICIAL_BLUE,
                EveAdminExamEditorHelper.resolveVerificationBadgeVisual("issuer_backed", "", ""));
        assertEquals(EveAdminExamEditorHelper.VerificationBadgeVisual.OFFICIAL_BLUE,
                EveAdminExamEditorHelper.resolveVerificationBadgeVisual("verified_official", "webview_capture", ""));
        assertEquals(EveAdminExamEditorHelper.VerificationBadgeVisual.UNVERIFIED_RED,
                EveAdminExamEditorHelper.resolveVerificationBadgeVisual("admin_uploaded", "admin_upload", ""));
        assertEquals(EveAdminExamEditorHelper.VerificationBadgeVisual.UNVERIFIED_RED,
                EveAdminExamEditorHelper.resolveVerificationBadgeVisual("unverified", "", ""));
        assertEquals(EveAdminExamEditorHelper.VerificationBadgeVisual.UNVERIFIED_RED,
                EveAdminExamEditorHelper.resolveVerificationBadgeVisual("verified_official", "worker_fetch", "https://mirror.example/x.pdf"));
        assertEquals("Verified", EveAdminExamEditorHelper.resolveVerificationVisualLabel(
                EveAdminExamEditorHelper.VerificationBadgeVisual.VERIFIED_GREEN));
        assertEquals("Official", EveAdminExamEditorHelper.resolveVerificationVisualLabel(
                EveAdminExamEditorHelper.VerificationBadgeVisual.OFFICIAL_BLUE));
        assertEquals("Unverified", EveAdminExamEditorHelper.resolveVerificationVisualLabel(
                EveAdminExamEditorHelper.VerificationBadgeVisual.UNVERIFIED_RED));

        // 7) Raw web lead / coaching dropdown rejection
        assertTrue(EveAdminExamEditorHelper.isRawWebLeadForDropdown("[Web Page]", "Coaching Notes", "https://example.com"));
        assertTrue(EveAdminExamEditorHelper.isRawWebLeadForDropdown("[Unverified PDF]", "Random PDF", "https://example.com/a.pdf"));
        assertTrue(EveAdminExamEditorHelper.isRawWebLeadForDropdown("[Official Host]", "NEET", "https://testbook.com/neet"));
        assertFalse(EveAdminExamEditorHelper.isRawWebLeadForDropdown("[Official Host]", "NEET UG 2026 Syllabus", "https://neet.nta.nic.in/syllabus/"));

        // 8) HTTP 200 fallback renders honest official-fallback message (never "Request could not complete")
        String msg200Fallback = EveExamDiscoveryCoordinator.classifyHonestErrorWithDiagnostics(
                200, "", "/exam-suggest", "AI_NOT_CONFIGURED", "req987654321", 0);
        assertFalse(msg200Fallback.contains("Request could not complete"));
        assertTrue(msg200Fallback.contains("AI_NOT_CONFIGURED"));
        assertTrue(msg200Fallback.contains("official matches"));

        // 9) AiExamSuggestionItem.fromJson preserves 3-state verification fields
        JSONObject sugItemJson = new JSONObject();
        sugItemJson.put("officialName", "TNPSC Group 2");
        sugItemJson.put("conductingBoard", "TNPSC");
        sugItemJson.put("officialYear", 2026);
        sugItemJson.put("identityVerificationStatus", "verified_official");
        sugItemJson.put("documentVerificationStatus", "unverified");
        sugItemJson.put("metadataVerificationStatus", "partial");
        EveAdminModels.AiExamSuggestionItem parsedSug = EveAdminModels.AiExamSuggestionItem.fromJson(sugItemJson);
        assertEquals(2026, parsedSug.officialYear);
        assertEquals("verified_official", parsedSug.getIdentityVerificationStatus());
        assertEquals("unverified", parsedSug.getDocumentVerificationStatus());
        assertEquals("partial", parsedSug.getMetadataVerificationStatus());

        // 10) CatalogSearchResult.toSuggestResult maps real backend sourceCategory values accurately
        JSONObject catRoot = new JSONObject();
        org.json.JSONArray catMatches = new org.json.JSONArray();
        JSONObject m1 = new JSONObject();
        m1.put("id", "m1");
        m1.put("displayName", "RPSC School Lecturer 2026");
        m1.put("boardKey", "rpsc");
        m1.put("boardName", "RPSC");
        m1.put("sourceCategory", "adapter_listing");
        m1.put("officialYear", 2026);
        m1.put("requiresScopeSelection", false);
        catMatches.put(m1);
        JSONObject m2 = new JSONObject();
        m2.put("id", "m2");
        m2.put("displayName", "Curated Exam 2026");
        m2.put("boardKey", "upsc");
        m2.put("boardName", "UPSC");
        m2.put("sourceCategory", "admin_curated");
        m2.put("officialYear", 2026);
        m2.put("requiresScopeSelection", false);
        catMatches.put(m2);
        catRoot.put("matches", catMatches);
        EveAdminModels.AiExamSuggestResult catRes = EveAdminModels.CatalogSearchResult.fromJson("RPSC", catRoot).toSuggestResult();
        assertEquals(2, catRes.suggestions.size());
        assertEquals("issuer_backed", catRes.suggestions.get(0).getIdentityVerificationStatus());
        assertEquals("issuer_backed", catRes.suggestions.get(1).getIdentityVerificationStatus());
    }
}
