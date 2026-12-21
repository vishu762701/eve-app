package org.telegram.ui.eve.admin;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;
import org.telegram.ui.eve.exams.EveResultDetailFragment;
import org.telegram.ui.eve.exams.EveTestResultFragment;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = android.app.Application.class)
public class EvePack5AExamsScoringOmrTest {

    @Test
    public void rationalMarkingRules_rasAndReetSimulatorAccuracy() {
        // RAS Pre: 200 marks / 150 Qs -> exact 4/3 per question, 1/3 wrong, 1/3 blank, >10% blank disqualifies
        EveAdminModels.MarkingRules ras = EveAdminExamEditorHelper.buildMarkingRules(
                150, "200", "1/3", true, "0", "1/3", "10", "10");
        assertEquals(4, ras.marksPerQuestionNum);
        assertEquals(3, ras.marksPerQuestionDen);
        assertEquals(200.0, ras.totalMarks, 0.01);
        assertTrue(ras.omrFifthOptionEnabled);
        assertEquals(10, ras.extraMinutesForE);
        String sim = ras.formatSimulatorSummary();
        assertTrue(sim.contains("150 Qs = 200 marks"));
        assertTrue(sim.contains("+1.333"));
        assertTrue(sim.contains("wrong -0.444"));
        assertTrue(sim.contains("blank -0.444"));
        assertTrue(sim.contains(">10% blank disqualifies"));

        // REET: wrong = 0, blank = 1/3, 150 marks / 150 Qs
        EveAdminModels.MarkingRules reet = EveAdminExamEditorHelper.buildMarkingRules(
                150, "150", "0", true, "0", "1/3", "10", "0");
        assertEquals(0, reet.wrongPenaltyNum);
        assertEquals(1, reet.blankPenaltyNum);
        assertEquals(3, reet.blankPenaltyDen);
        String reetSim = reet.formatSimulatorSummary();
        assertTrue(reetSim.contains("wrong 0"));
        assertTrue(reetSim.contains("blank -0.333"));
    }

    @Test
    public void sqlCountsAndExtensibleCutoffs_eliminateZeroTestsFlashAndPreserveAliases() throws Exception {
        JSONObject rasJson = new JSONObject();
        rasJson.put("id", "exam-ras-parent");
        rasJson.put("examName", "RPSC RAS");
        rasJson.put("category", "Rajasthan");
        rasJson.put("timeLimitMinutes", 180);
        rasJson.put("questionCount", 150);
        rasJson.put("negativeMarkingText", "1/3");
        rasJson.put("publishMode", "live");
        rasJson.put("liveTestCount", 6);
        rasJson.put("totalTestCount", 9);
        rasJson.put("subExamCount", 2);
        rasJson.put("accessRule", "first_n_free");
        rasJson.put("freeMockLimit", 2);
        rasJson.put("enableTopicTests", false);
        rasJson.put("cutoffMode", "manual");
        rasJson.put("officialCutoffYear", 2024);

        JSONObject cutoffs = new JSONObject();
        cutoffs.put("General", 100.5);
        cutoffs.put("MBC (NCL)", 91.0);
        cutoffs.put("PwD", 68.5);
        cutoffs.put("TSP / Non-TSP", 74.25);
        rasJson.put("cutoffs", cutoffs);
        rasJson.put("officialCutoffs", new JSONObject().put("General", 99.0).put("PwD", 66.0));
        rasJson.put("markingRules", EveAdminExamEditorHelper.buildMarkingRules(
                150, "200", "1/3", true, "0", "1/3", "10", "10").toJson());

        // Even with testsJson == null (SWR initial load), SQL liveTestCount prevents "0 tests" flash!
        List<EveExamModels.ExamSummary> parsed = EveExamRepository.parseExamCatalog(
                new JSONArray().put(rasJson), null, Collections.emptySet());
        assertEquals(1, parsed.size());
        EveExamModels.ExamSummary sum = parsed.get(0);
        assertEquals(6, sum.liveTestCount);
        assertEquals(9, sum.totalTestCount);
        assertEquals(2, sum.subExamCount);
        assertEquals("first_n_free", sum.accessRule);
        assertEquals(2, sum.freeMockLimit);
        assertFalse(sum.enableTopicTests);
        assertTrue(sum.omrFifthOptionEnabled);
        assertEquals(200.0, sum.totalMarks, 0.01);
        assertEquals(Double.valueOf(91.0), sum.getCutoffForCategory("MBC (NCL)"));
        assertEquals(Double.valueOf(68.5), sum.getCutoffForCategory("PwD"));
        assertEquals(Double.valueOf(74.25), sum.getCutoffForCategory("TSP / Non-TSP"));
        assertEquals(Double.valueOf(99.0), sum.getOfficialCutoffForCategory("General"));
    }

    @Test
    public void attemptResultAndLeaderboardStats_honestEstimatedCutoffsAndBlankDisqualification() throws Exception {
        JSONObject attemptJson = new JSONObject();
        attemptJson.put("attemptId", "att-reet-1");
        attemptJson.put("examId", "exam-reet__t1");
        attemptJson.put("examName", "REET Level 2");
        attemptJson.put("category", "MBC (NCL)");
        attemptJson.put("score", 94.67);
        attemptJson.put("maxScore", 150.0);
        attemptJson.put("positiveTotal", 100.0);
        attemptJson.put("wrongPenaltyTotal", 0.0);
        attemptJson.put("blankPenaltyTotal", 5.33);
        attemptJson.put("total", 150);
        attemptJson.put("correct", 100);
        attemptJson.put("wrong", 20);
        attemptJson.put("unattempted", 30);
        attemptJson.put("explicitECount", 14);
        attemptJson.put("unmarkedCount", 16);
        attemptJson.put("disqualifiedBlankRule", true);
        attemptJson.put("markingRulesSnapshot", new JSONObject()
                .put("marksPerQuestionNum", 1)
                .put("marksPerQuestionDen", 1)
                .put("totalMarks", 150)
                .put("wrongPenaltyText", "0")
                .put("blankPenaltyText", "1/3")
                .put("omrFifthOptionEnabled", true)
                .put("disqualifyBlankPct", 10.0));

        EveExamModels.AttemptResult parsed = EveExamRepository.parseAttemptResult(
                attemptJson, "exam-reet__t1", "REET", "General", "Student");
        assertNotNull(parsed);
        assertTrue(parsed.disqualifiedBlankRule);
        assertEquals(5.33, parsed.blankPenaltyTotal, 0.001);
        assertEquals(16, parsed.unmarkedCount);
        assertEquals(14, parsed.explicitECount);
        assertEquals(63, EveResultDetailFragment.computeScorePercent(parsed));

        EveResultDetailFragment.MarkingBreakdown mb = EveResultDetailFragment.computeMarkingBreakdown(parsed, null);
        assertTrue(mb.omrFifthOptionEnabled);
        assertTrue(mb.disqualifiedBlankRule);
        assertEquals(5.33, mb.blankDeduction, 0.001);
        assertEquals(0.0, mb.wrongDeduction, 0.001);

        JSONObject lbJson = new JSONObject();
        lbJson.put("participants", 45);
        lbJson.put("cutoffMode", "auto");
        lbJson.put("cutoffSource", "auto");
        lbJson.put("estimated", true);
        lbJson.put("officialCutoffYear", 2023);
        lbJson.put("officialCutoffs", new JSONObject().put("General", 112.0));
        lbJson.put("dynamicCutoffs", new JSONObject().put("General", 95.5));
        lbJson.put("smartAutoCutoffs", new JSONObject()
                .put("minSample", 30)
                .put("sampleCount", new JSONObject().put("General", 34).put("PwD", 4))
                .put("statusByCategory", new JSONObject().put("General", "estimated").put("PwD", "insufficient_data")));

        EveExamModels.LeaderboardStats stats = EveExamRepository.parseLeaderboardStats(lbJson);
        assertNotNull(stats);
        assertTrue(stats.estimated);
        assertFalse(stats.isCategoryInsufficientData("General"));
        assertTrue(stats.isCategoryInsufficientData("PwD"));
        assertEquals(34, stats.getCategorySampleCount("General"));
        assertEquals(Double.valueOf(112.0), stats.getOfficialCutoffForCategory("General"));

        EveTestResultFragment.CutoffEvaluation estEval =
                EveTestResultFragment.evaluateCutoffStatus(96.0, "General", 95.5, true, false);
        assertTrue(estEval.cleared);
    }

    @Test
    public void editorValidatorsAndAttentionScore_enforceHardVsSoftAndIgnoreRetiredAutoGen() {
        // Hard block when sections question sum != totalQuestions
        List<EveAdminModels.ExamSectionItem> badSections = Arrays.asList(
                new EveAdminModels.ExamSectionItem("s1", "Part A", 40, 0, 1, 0),
                new EveAdminModels.ExamSectionItem("s2", "Part B", 40, 0, 1, 0));
        EveAdminExamEditorHelper.Pack5AValidation badVal = EveAdminExamEditorHelper.validatePack5AForm(
                "RAS Pre", "180", "150", "200", "1/3", true, "1/3", "10", "10",
                badSections, "first_n_free", "2", "2026-08-15", "auto", "30",
                Collections.emptyMap(), "2024", Collections.emptyMap(), 0);
        assertFalse(badVal.isValid());
        assertFalse(badVal.sectionsError.isEmpty());

        // Valid section sum passes hard check, Option A warns only softly when syllabus/live tests missing
        List<EveAdminModels.ExamSectionItem> goodSections = Arrays.asList(
                new EveAdminModels.ExamSectionItem("s1", "Part A", 100, 0, 1, 0),
                new EveAdminModels.ExamSectionItem("s2", "Part B", 50, 0, 1, 0));
        EveAdminExamEditorHelper.Pack5AValidation okVal = EveAdminExamEditorHelper.validatePack5AForm(
                "RAS Pre", "180", "150", "200", "1/3", true, "1/3", "10", "10",
                goodSections, "first_n_free", "2", "2026-08-15", "auto", "30",
                Collections.emptyMap(), "2024", Collections.emptyMap(), 0);
        assertTrue(okVal.isValid());
        String softWarn = EveAdminExamEditorHelper.buildSoftPublishWarning("live", "", "", false, 0, 0);
        assertFalse(softWarn.isEmpty());
        assertEquals("", EveAdminExamEditorHelper.buildSoftPublishWarning("draft", "", "", false, 0, 0));
        assertEquals("", EveAdminExamEditorHelper.buildSoftPublishWarning("live", "https://rpsc.gov.in", "", false, 1, 0));

        // Needs Attention: !autoGenerationEnabled & missing targetExamDate MUST NOT add penalty
        EveAdminModels.AdminExamItem healthyWithAutoGenOff = new EveAdminModels.AdminExamItem(
                "ex-healthy", "SSC CGL", "SSC", 60, 100, "Mock 1", "0.25", "live", "", "",
                "syl.pdf", "/api/exams/ex-healthy/syllabus?k=tg%3A105%3ABQAC_ssc&v=1700000000000", "")
                .withExtendedSettings("SSC CGL", "SSC", 60, 100, "0.25", "live",
                        Collections.emptyMap(), false, "00:00", "bilingual");
        assertEquals(0, EveAdminExamsFragment.computeAttentionScore(healthyWithAutoGenOff, 5, 0));

        // Preset stale detection (>12 months ago, fixed deterministic ref timestamp Dec 2026)
        long dec2026Ms = 1797580000000L;
        assertTrue(EveAdminModels.ExamPresetItem.isDateStale("2020-01-01", dec2026Ms));
        assertFalse(EveAdminModels.ExamPresetItem.isDateStale("2026-12-01", dec2026Ms));

        // Draft JSON serialize + parse round-trip
        Map<String, String> cutMap = new LinkedHashMap<>();
        cutMap.put("MBC (NCL)", "92");
        String draftRaw = EveAdminExamEditorHelper.serializeDraftJson(
                "Draft Exam", "Rajasthan", "180", "150", "200", "1/3",
                true, "0", "1/3", "10", "10", "draft", "bilingual",
                "https://example.com", "Outline", "2026-10-01", "first_n_free", "2",
                true, false, true, true, "manual", "30", cutMap, "2024", cutMap, "notes", goodSections);
        JSONObject reparsed = EveAdminExamEditorHelper.parseDraftJson(draftRaw);
        assertNotNull(reparsed);
        assertEquals("Draft Exam", reparsed.optString("name"));
        assertTrue(reparsed.optBoolean("omrFifth"));
        assertEquals("MBC (NCL)", reparsed.optJSONObject("rawManualCutoffs").keys().next());
    }
}
