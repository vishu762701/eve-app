package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/**
 * Pure Java 8 unit tests for Phase 3 search reliability, decoupled discovery,
 * honest actionable error classification, save-during-discovery safety, and
 * Devanagari-aware recycled picker filtering.
 */
public class EveExamSearchReliabilityTest {

    @Test
    public void normalizeQuery_handlesEnglishHindiDevanagariRomanAndSpacing() {
        assertEquals("", EveExamDiscoveryCoordinator.normalizeQuery(""));
        assertEquals("", EveExamDiscoveryCoordinator.normalizeQuery("   "));
        assertEquals("rpsc paper 2", EveExamDiscoveryCoordinator.normalizeQuery("  RPSC   Paper   II "));
        assertEquals("paper 1 history", EveExamDiscoveryCoordinator.normalizeQuery("PAPER I History"));
        assertEquals("पेपर 2 इतिहास", EveExamDiscoveryCoordinator.normalizeQuery("पेपर २ इतिहास"));
    }

    @Test
    public void shouldSkipDuplicateSuggest_deduplicatesInFlightAndFreshCompletedQueries() {
        long now = 10_000L;
        assertTrue(EveExamDiscoveryCoordinator.shouldSkipDuplicateSuggest("  ", null, null, now, 0L, 30_000L));
        assertTrue(EveExamDiscoveryCoordinator.shouldSkipDuplicateSuggest("RPSC Paper II", "rpsc paper 2", null, now, 0L, 30_000L));
        assertTrue(EveExamDiscoveryCoordinator.shouldSkipDuplicateSuggest("RPSC Paper 2", null, "rpsc paper 2", now, 5_000L, 30_000L));
        assertFalse(EveExamDiscoveryCoordinator.shouldSkipDuplicateSuggest("RPSC Paper 2", null, "rpsc paper 2", now + 40_000L, 5_000L, 30_000L));
        assertFalse(EveExamDiscoveryCoordinator.shouldSkipDuplicateSuggest("SSC CGL", "rpsc paper 2", "rpsc paper 2", now, 5_000L, 30_000L));
    }

    @Test
    public void shouldStartIndependentDiscovery_decouplesFromGeminiFailure() {
        assertTrue(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("RPSC School Lecturer", false, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("", false, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("RPSC School Lecturer", true, false));
        assertFalse(EveExamDiscoveryCoordinator.shouldStartIndependentDiscovery("RPSC School Lecturer", false, true));
    }

    @Test
    public void evaluateSaveDuringDiscovery_preventsSilentAttachmentLoss() {
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(true, false, false, false));
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.WAIT_OR_CONFIRM_WITHOUT_ATTACHMENT,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(false, true, false, false));
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.PROCEED,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(false, false, true, false));
        assertEquals(
                EveExamDiscoveryCoordinator.SaveDiscoveryDecision.PROCEED,
                EveExamDiscoveryCoordinator.evaluateSaveDuringDiscovery(false, false, false, true));
    }

    @Test
    public void classifyHonestError_providesActionableSafeMessagesWithoutSecrets() {
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(0, "SocketException").contains("Network unavailable"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(401, "").contains("Authentication expired"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(404, "").contains("unavailable"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(413, "").contains("15 MB"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(429, "").contains("Rate limit"));
        assertTrue(EveExamDiscoveryCoordinator.classifyHonestError(504, "").contains("delayed"));
        String redacted = EveExamDiscoveryCoordinator.classifyHonestError(500, "leaked AIzaSyFakeKey123");
        assertFalse(redacted.contains("AIza"));
        assertTrue(redacted.contains("retry"));
    }

    @Test
    public void filterPickerChoices_supportsLargeListsAndDevanagariDigits() {
        List<String> choices = Arrays.asList(
                "Paper 1 General Studies",
                "Paper 2 History",
                "Paper 2 Geography",
                "पेपर २ राजनीति विज्ञान");
        assertEquals(4, EveExamDiscoveryCoordinator.filterPickerChoices(choices, "").size());
        assertEquals(1, EveExamDiscoveryCoordinator.filterPickerChoices(choices, "geography").size());
        assertEquals(3, EveExamDiscoveryCoordinator.filterPickerChoices(choices, "२").size());
    }
}
