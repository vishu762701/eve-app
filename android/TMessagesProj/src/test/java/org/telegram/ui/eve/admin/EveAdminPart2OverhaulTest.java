package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;
import org.telegram.ui.eve.exams.EveExamTestsFragment;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * JVM unit tests for Part 2 Overhaul: Easy Booster Cycle preview formatting,
 * Student Full Mocks vs Topic-Wise corner switcher filtering,
 * AI Exam Discover blueprint parsing (strictly empty prompt + bilingual default),
 * and Question Freshness summary/pair formatting.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveAdminPart2OverhaulTest {

    @Test
    public void easyBoosterCycle_labelsAndNextTestPreviewFormatAccurately() {
        assertEquals("Off", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(0));
        assertEquals("Off", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(1));
        assertEquals("Every 2nd", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(2));
        assertEquals("Every 3rd", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(3));
        assertEquals("Every 4th", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(4));
        assertEquals("Every 5th", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(5));
        assertEquals("Every 10th", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(10));
        assertEquals("Off", EveAdminExamDetailFragment.formatEasyBoosterCycleLabel(11));

        assertEquals(
                "Next Test (#4): Easy Booster",
                EveAdminExamDetailFragment.formatNextTestDifficultyPreview("hard", 4, "Test 4"));
        assertEquals(
                "Next Test (#3): Hard \u2022 Easy in 1",
                EveAdminExamDetailFragment.formatNextTestDifficultyPreview("hard", 4, "Test 3"));
        assertEquals(
                "Next Test (#6): Easy Booster",
                EveAdminExamDetailFragment.formatNextTestDifficultyPreview("medium", 3, "Mock 6"));
        assertEquals(
                "Next Test (#5): Mixed",
                EveAdminExamDetailFragment.formatNextTestDifficultyPreview("mixed", 0, "Test 5"));
    }

    @Test
    public void studentCornerSwitcher_filtersFullMocksAndTopicWiseTestsCleanly() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject()
                .put("id", "t1")
                .put("examId", "ex1")
                .put("examName", "RAS")
                .put("testNumber", "Test 1")
                .put("title", "RAS - Test 1")
                .put("status", "live")
                .put("questionCount", 150)
                .put("testKind", "full"));
        arr.put(new JSONObject()
                .put("id", "t2")
                .put("examId", "ex1")
                .put("examName", "RAS")
                .put("testNumber", "Test 2")
                .put("title", "RAS - Polity (Test 2)")
                .put("status", "live")
                .put("questionCount", 25)
                .put("testKind", "topic")
                .put("topicId", "top-polity")
                .put("topicTitle", "Rajasthan Polity"));

        List<EveExamModels.GeneratedTestSummary> parsed = EveExamRepository.parseGeneratedTests(arr);
        assertEquals(2, parsed.size());
        assertFalse(parsed.get(0).isTopicWise());
        assertTrue(parsed.get(1).isTopicWise());
        assertEquals("Rajasthan Polity", parsed.get(1).topicTitle);

        assertTrue(EveExamTestsFragment.hasTopicTests(parsed));
        assertFalse(EveExamTestsFragment.hasTopicTests(Collections.singletonList(parsed.get(0))));

        List<EveExamModels.GeneratedTestSummary> all = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_ALL, "");
        assertEquals(2, all.size());

        List<EveExamModels.GeneratedTestSummary> fullOnly = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_FULL, "");
        assertEquals(1, fullOnly.size());
        assertEquals("t1", fullOnly.get(0).id);

        List<EveExamModels.GeneratedTestSummary> topicOnly = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_TOPIC, "");
        assertEquals(1, topicOnly.size());
        assertEquals("t2", topicOnly.get(0).id);

        List<EveExamModels.GeneratedTestSummary> queryByTopicTitle = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_ALL, "rajasthan polity");
        assertEquals(1, queryByTopicTitle.size());
        assertEquals("t2", queryByTopicTitle.get(0).id);

        assertEquals("Full Mocks", EveExamTestsFragment.getTestKindFilterLabel(EveExamTestsFragment.TEST_FILTER_FULL));
        assertEquals("Topic-Wise", EveExamTestsFragment.getTestKindFilterLabel(EveExamTestsFragment.TEST_FILTER_TOPIC));
    }

    @Test
    public void discoverBlueprintParsing_enforcesEmptyPromptAndBilingualDefault() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject()
                .put("examName", "RPSC 2nd Grade Teacher")
                .put("category", "RPSC")
                .put("timeLimitMinutes", 120)
                .put("questionCount", 100)
                .put("negativeMarkingText", "1/3")
                .put("aiLanguage", "english")
                .put("customPrompt", "INJECTED PROMPT SHOULD BE IGNORED")
                .put("syllabusOutline", "Unit 1: Rajasthan GK")
                .put("cutoffs", new JSONObject().put("General", 64.5).put("OBC", 61.0))
                .put("topics", new JSONArray()
                        .put(new JSONObject().put("title", "Rajasthan Geography").put("unitName", "GK").put("weight", 25))));

        List<EveAdminModels.DiscoveredExamBlueprint> bps = EveAdminExamDiscoverFragment.parseBlueprintArray(arr);
        assertEquals(1, bps.size());
        EveAdminModels.DiscoveredExamBlueprint bp = bps.get(0);
        assertEquals("RPSC 2nd Grade Teacher", bp.examName);
        assertEquals("bilingual", bp.aiLanguage);
        assertEquals("", bp.customPrompt);
        assertEquals("", bp.toJson().optString("customPrompt", "non-empty"));
        assertEquals("bilingual", bp.toJson().optString("aiLanguage"));
        assertEquals(1, bp.topics.size());
        assertTrue(EveAdminExamDiscoverFragment.formatBlueprintCardSubtitle(bp).contains("Prompt: Empty (Owner Controlled)"));
        assertTrue(EveAdminExamDiscoverFragment.formatCutoffsLine(bp.cutoffs).contains("General 64.5%"));
    }

    @Test
    public void questionFreshness_parsesAndFormatsSummaryAndPairs() throws Exception {
        JSONObject payload = new JSONObject()
                .put("examId", "ex1")
                .put("totalQuestions", 50)
                .put("uniqueCount", 49)
                .put("uniquenessPct", 98.0)
                .put("duplicateCount", 1)
                .put("twistedCount", 6)
                .put("deepCount", 8)
                .put("duplicatePairs", new JSONArray().put(new JSONObject()
                        .put("questionId", "q2")
                        .put("duplicateOfId", "q1")
                        .put("similarityScore", 0.86)
                        .put("sourceType", "bank")
                        .put("questionText", "Which Article deals with Election Commission?")
                        .put("matchedQuestionText", "Which Article deals with the Election Commission of India?")
                        .put("topic", "Polity")
                        .put("depthLevel", "standard")));

        EveAdminModels.QuestionFreshnessSummary summary = EveAdminExamModels.parseFreshnessSummary(payload);
        assertEquals(50, summary.totalQuestions);
        assertEquals(1, summary.duplicateCount);
        assertEquals(6, summary.twistedCount);
        assertEquals(8, summary.deepCount);
        assertEquals("98% Unique \u2022 1 duplicate", EveAdminQuestionFreshnessFragment.formatFreshnessHeadline(summary));
        assertEquals(1, summary.duplicatePairs.size());
        assertTrue(EveAdminQuestionFreshnessFragment.formatDuplicatePairSubtitle(summary.duplicatePairs.get(0))
                .contains("86% match (Question Bank)"));
    }

    @Test
    public void adminExamListParser_parsesEasyEveryNTestsAndSyllabusOutline() throws Exception {
        JSONArray arr = new JSONArray().put(new JSONObject()
                .put("id", "ex-1")
                .put("examName", "SSC CGL")
                .put("category", "SSC")
                .put("easyEveryNTests", 4)
                .put("syllabusOutline", "Quant, Reasoning, English, GA"));
        List<EveAdminModels.AdminExamItem> exams = EveAdminExamModels.parseExamList(arr);
        assertEquals(1, exams.size());
        assertEquals(4, exams.get(0).easyEveryNTests);
        assertEquals("Quant, Reasoning, English, GA", exams.get(0).syllabusOutline);
        assertTrue(EveAdminExamDetailFragment.isParentContainer(Arrays.asList(exams.get(0))));
        assertFalse(EveAdminExamDetailFragment.isParentContainer(Collections.emptyList()));
        assertEquals(
                "5 min \u2022 10 Qs \u2022 -0.25 \u2022 Bilingual",
                EveAdminExamDetailFragment.buildAutopilotExamRulesSummary(
                        new EveAdminModels.AdminExamItem(
                                "ex-r", "Quick", "SSC", 5, 10, "Test 1", "0.25", "live", "")));
    }
}
