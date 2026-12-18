package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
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
import org.telegram.ui.eve.exams.EveTestResultFragment;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
        arr.put(new JSONObject()
                .put("id", "t3")
                .put("examId", "ex1")
                .put("examName", "RAS")
                .put("testNumber", "Test 3")
                .put("title", "RAS Prelims 2023 PYQ")
                .put("status", "live")
                .put("questionCount", 150)
                .put("testKind", "pyq"));

        List<EveExamModels.GeneratedTestSummary> parsed = EveExamRepository.parseGeneratedTests(arr);
        assertEquals(3, parsed.size());
        assertFalse(parsed.get(0).isTopicWise());
        assertFalse(parsed.get(0).isPyq());
        assertTrue(parsed.get(1).isTopicWise());
        assertFalse(parsed.get(1).isPyq());
        assertEquals("Rajasthan Polity", parsed.get(1).topicTitle);
        assertTrue(parsed.get(2).isPyq());
        assertFalse(parsed.get(2).isTopicWise());
        assertEquals("PYQ", parsed.get(2).getTestKindDisplayLabel());

        assertTrue(EveExamTestsFragment.hasTopicTests(parsed));
        assertTrue(EveExamTestsFragment.hasPyqTests(parsed));
        assertFalse(EveExamTestsFragment.hasTopicTests(Collections.singletonList(parsed.get(0))));
        assertFalse(EveExamTestsFragment.hasPyqTests(Collections.singletonList(parsed.get(0))));

        List<EveExamModels.GeneratedTestSummary> all = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_ALL, "");
        assertEquals(3, all.size());

        List<EveExamModels.GeneratedTestSummary> fullOnly = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_FULL, "");
        assertEquals(1, fullOnly.size());
        assertEquals("t1", fullOnly.get(0).id);

        List<EveExamModels.GeneratedTestSummary> topicOnly = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_TOPIC, "");
        assertEquals(1, topicOnly.size());
        assertEquals("t2", topicOnly.get(0).id);

        List<EveExamModels.GeneratedTestSummary> pyqOnly = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_PYQ, "");
        assertEquals(1, pyqOnly.size());
        assertEquals("t3", pyqOnly.get(0).id);

        List<EveExamModels.GeneratedTestSummary> queryByTopicTitle = EveExamTestsFragment.filterTestsByKindAndQuery(
                parsed, EveExamTestsFragment.TEST_FILTER_ALL, "rajasthan polity");
        assertEquals(1, queryByTopicTitle.size());
        assertEquals("t2", queryByTopicTitle.get(0).id);

        assertEquals("Full Mocks", EveExamTestsFragment.getTestKindFilterLabel(EveExamTestsFragment.TEST_FILTER_FULL));
        assertEquals("Topic-Wise", EveExamTestsFragment.getTestKindFilterLabel(EveExamTestsFragment.TEST_FILTER_TOPIC));
        assertEquals("PYQ", EveExamTestsFragment.getTestKindFilterLabel(EveExamTestsFragment.TEST_FILTER_PYQ));

        // Admin model, filtering & update payload parity for PYQ
        List<EveAdminModels.AdminGeneratedTestItem> adminParsed = EveAdminModels.AdminGeneratedTestItem.parseList(arr);
        assertEquals(3, adminParsed.size());
        assertTrue(adminParsed.get(2).isPyq());
        assertFalse(adminParsed.get(2).isTopicWise());
        assertEquals("PYQ", adminParsed.get(2).getTestKindDisplayLabel());
        assertEquals(1, EveAdminGeneratedTestsFragment.filterScopedTestsByKindAndQuery(
                adminParsed, "ex1", EveAdminGeneratedTestsFragment.KIND_PYQ, "").size());
        assertEquals(1, EveAdminGeneratedTestsFragment.filterScopedTestsByKindAndQuery(
                adminParsed, "ex1", EveAdminGeneratedTestsFragment.KIND_FULL, "").size());
        assertEquals(1, EveAdminGeneratedTestsFragment.filterScopedTestsByKindAndQuery(
                adminParsed, "ex1", EveAdminGeneratedTestsFragment.KIND_TOPIC, "").size());
        assertEquals("pyq", EveAdminExamsRepository.buildTestKindPayload("PYQ", "top-ignored").getString("testKind"));
        assertFalse(EveAdminExamsRepository.buildTestKindPayload("pyq", "top-ignored").has("topicId"));
        assertEquals("top-1", EveAdminExamsRepository.buildTestKindPayload("topic", "top-1").getString("topicId"));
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
                "5 min \u2022 10 Qs \u2022 -0.25 neg \u2022 Live",
                EveAdminExamDetailFragment.buildExamSettingsSummary(
                        new EveAdminModels.AdminExamItem(
                                "ex-r", "Quick", "SSC", 5, 10, "Test 1", "0.25", "live", "")));
    }

    @Test
    public void studentPillTabs_groupTopicNamedRowsAndCleanHeaderSubtitle() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject()
                .put("id", "t-part1")
                .put("examId", "ex1")
                .put("examName", "SSC")
                .put("testNumber", "Part 1")
                .put("title", "Tenses & Verb Forms")
                .put("status", "live")
                .put("questionCount", 20)
                .put("timeLimitMinutes", 15)
                .put("testKind", "topic")
                .put("topicId", "top-tenses")
                .put("topicTitle", "Tenses & Verb Forms"));
        arr.put(new JSONObject()
                .put("id", "t-part2")
                .put("examId", "ex1")
                .put("examName", "SSC")
                .put("testNumber", "Part 2")
                .put("title", "Tenses & Verb Forms \u2014 Part 2")
                .put("status", "live")
                .put("questionCount", 20)
                .put("timeLimitMinutes", 15)
                .put("testKind", "topic")
                .put("topicId", "top-tenses")
                .put("topicTitle", "Tenses & Verb Forms"));
        arr.put(new JSONObject()
                .put("id", "t-voice")
                .put("examId", "ex1")
                .put("examName", "SSC")
                .put("testNumber", "Part 1")
                .put("title", "Active & Passive Voice")
                .put("status", "live")
                .put("questionCount", 20)
                .put("timeLimitMinutes", 15)
                .put("testKind", "topic")
                .put("topicId", "top-voice")
                .put("topicTitle", "Active & Passive Voice"));

        List<EveExamModels.GeneratedTestSummary> topicTests = EveExamRepository.parseGeneratedTests(arr);
        assertEquals(15, topicTests.get(0).timeLimitMinutes);

        Map<String, EveExamModels.AttemptResult> attempts = new HashMap<>();
        attempts.put(EveExamModels.buildAttemptKey("ex1", "t-part1"),
                new EveExamModels.AttemptResult(
                        "a1", "ex1__t-part1", "SSC", "SSC", "Tenses",
                        16.0, 20, 16, 4, 0, 100L, 400, 1, Collections.emptyList()));

        List<EveExamTestsFragment.TopicTestGroup> groups = EveExamTestsFragment.groupTopicTests(topicTests, attempts, "ex1");
        assertEquals(2, groups.size());
        assertEquals("Tenses & Verb Forms", groups.get(0).topicTitle);
        assertTrue(groups.get(0).isMultiPart());
        assertEquals(1, groups.get(0).doneCount);
        assertEquals("2 Parts \u2022 1/2 Done", EveExamTestsFragment.buildTopicGroupSubtitle(groups.get(0), null, attempts));

        assertEquals("Active & Passive Voice", groups.get(1).topicTitle);
        assertFalse(groups.get(1).isMultiPart());
        assertEquals("20 Qs \u2022 15 min \u2022 Foundation",
                EveExamTestsFragment.buildTopicGroupSubtitle(groups.get(1), null, attempts));
        attempts.put(EveExamModels.buildAttemptKey("ex1", "t-voice"),
                new EveExamModels.AttemptResult(
                        "a2", "ex1__t-voice", "SSC", "SSC", "Voice",
                        18.0, 20, 18, 2, 0, 100L, 300, 1, Collections.emptyList()));
        assertEquals("Completed \u2022 20 Qs \u2022 15 min \u2022 Foundation",
                EveExamTestsFragment.buildTopicGroupSubtitle(groups.get(1), null, attempts));
        Map<String, EveExamModels.AttemptSessionSummary> sessions = new HashMap<>();
        sessions.put(EveExamModels.buildAttemptKey("ex1", "t-voice"),
                new EveExamModels.AttemptSessionSummary("ex1__t-voice", "PAUSED", 1000L, 900, 120, 1120L, "cid", false));
        assertEquals("In progress \u2022 20 Qs \u2022 15 min \u2022 Foundation",
                EveExamTestsFragment.buildTopicGroupSubtitle(groups.get(1), null, attempts, sessions));
        assertEquals("5 tests", EveExamTestsFragment.formatHeaderTestCountSubtitle(5));
        assertEquals("1 test", EveExamTestsFragment.formatHeaderTestCountSubtitle(1));
    }

    @Test
    public void topicAutopilot_adaptiveDifficulty_andHealthModelParsingWork() throws Exception {
        JSONArray examArr = new JSONArray().put(new JSONObject()
                .put("id", "ex-ap")
                .put("examName", "RAS")
                .put("aiDifficulty", "adaptive")
                .put("topicCount", 12)
                .put("topicAutoGenEnabled", true)
                .put("topicQuestionsPerTest", 25)
                .put("topicTargetSetsPerTopic", 4)
                .put("topicDailyCount", 2));
        List<EveAdminModels.AdminExamItem> parsed = EveAdminExamModels.parseExamList(examArr);
        assertEquals(1, parsed.size());
        EveAdminModels.AdminExamItem exam = parsed.get(0);
        assertEquals("adaptive", exam.aiDifficulty);
        assertEquals("Performance-Guided", EveAdminExamDetailFragment.formatDifficultyDisplayLabel(exam.aiDifficulty));
        assertEquals("Random", EveAdminExamDetailFragment.formatDifficultyDisplayLabel("random"));
        assertEquals(12, exam.topicCount);
        assertTrue(exam.topicAutoGenEnabled);
        assertEquals(25, exam.topicQuestionsPerTest);
        assertEquals(4, exam.topicTargetSetsPerTopic);
        assertEquals(2, exam.topicDailyCount);

        EveAdminModels.ExamHealthSummary health = EveAdminExamModels.parseExamHealthSummary(new JSONObject()
                .put("examId", "ex-ap")
                .put("bankSize", 140)
                .put("totalTopics", 12)
                .put("coveredTopics", 9)
                .put("topicCoveragePct", 75)
                .put("autoPaused", true)
                .put("weakestTopic", new JSONObject()
                        .put("topicId", "top-1")
                        .put("title", "Polity")
                        .put("avgScorePct", 38.0)
                        .put("attempts", 6)));
        assertEquals(140, health.bankSize);
        assertEquals("Polity", health.weakestTopicTitle);
        assertTrue(health.autoPaused);
        assertTrue(EveAdminExamDetailFragment.formatHealthCardLine(exam, health, 1000L)
                .contains("Bank: 140 Qs \u2022 Topics: 9/12 \u2022 Weakest: Polity (38%)"));
    }

    @Test
    public void extraHardDifficulty_supportedAcrossModelsPickersAndFormatters() throws Exception {
        assertEquals("Extreme", EveAdminExamDetailFragment.formatDifficultyDisplayLabel("extra_hard"));
        assertEquals("Extreme", EveAdminExamDetailFragment.formatDifficultyDisplayLabel(" EXTRA_HARD "));
        assertEquals(
                "Next Test (#5): Extreme",
                EveAdminExamDetailFragment.formatNextTestDifficultyPreview("extra_hard", 0, "Test 5"));
        assertEquals(
                "Next Test (#3): Extreme \u2022 Easy in 1",
                EveAdminExamDetailFragment.formatNextTestDifficultyPreview("extra_hard", 4, "Test 3"));

        JSONArray examArr = new JSONArray().put(new JSONObject()
                .put("id", "ex-xh")
                .put("examName", "UPSC CSE")
                .put("aiDifficulty", "extra_hard"));
        List<EveAdminModels.AdminExamItem> exams = EveAdminExamModels.parseExamList(examArr);
        assertEquals(1, exams.size());
        assertEquals("extra_hard", exams.get(0).aiDifficulty);
        assertEquals("extra_hard", exams.get(0).withDifficulty("extra_hard").aiDifficulty);
        assertEquals("extra_hard", exams.get(0).withAiSettings("Deep PYQ", "english", "extra_hard").aiDifficulty);

        EveAdminModels.ExamTopicItem topic = new EveAdminModels.ExamTopicItem(
                "top-xh", "ex-xh", "Quantum Mechanics", "Physics", 10, 1, true, 0, 20, "extra_hard", 0L);
        assertEquals("extra_hard", topic.difficultyOverride);
        assertEquals("Extreme", topic.getDifficultyDisplayLabel());

        assertEquals(EveAdminExamPromptFragment.DIFF_VALUES.length, EveAdminExamPromptFragment.DIFF_LABELS.length);
        int promptIdx = Arrays.asList(EveAdminExamPromptFragment.DIFF_VALUES).indexOf("extra_hard");
        assertTrue(promptIdx >= 0);
        assertEquals("Extreme", EveAdminExamPromptFragment.DIFF_LABELS[promptIdx]);

        String aiGenSummary = EveAdminExamDetailFragment.buildAiGenerationSummary(
                exams.get(0).withAiSettings("Custom prompt", "english", "extra_hard", 4));
        assertTrue(aiGenSummary.contains("Prompt set"));
        assertTrue(aiGenSummary.contains("English"));
        assertTrue(aiGenSummary.contains("Extreme"));
        assertFalse(aiGenSummary.contains("Booster"));

        assertEquals(EveAdminExamTopicsFragment.TOPIC_DIFFICULTY_VALUES.length, EveAdminExamTopicsFragment.TOPIC_DIFFICULTY_LABELS.length);
        int topicIdx = Arrays.asList(EveAdminExamTopicsFragment.TOPIC_DIFFICULTY_VALUES).indexOf("extra_hard");
        assertTrue(topicIdx >= 0);
        assertEquals("Extreme", EveAdminExamTopicsFragment.TOPIC_DIFFICULTY_LABELS[topicIdx]);
    }

    @Test
    public void weakTopicPracticeTarget_resolvesWeakestBelow75PercentWithMatchingTopicTest() {
        List<EveExamModels.AttemptAnswerReview> answers = new ArrayList<>();
        answers.add(new EveExamModels.AttemptAnswerReview(
                "q1", 1, "Q1", "", "A", "A", "", "A", "A", "", "", "", "Polity", false, 10));
        answers.add(new EveExamModels.AttemptAnswerReview(
                "q2", 2, "Q2", "", "B", "B", "", "A", "A", "", "", "", "Economy", false, 10));
        answers.add(new EveExamModels.AttemptAnswerReview(
                "q3", 3, "Q3", "", "C", "C", "", "A", "A", "", "", "", "Economy", false, 10));

        EveExamModels.AttemptResult result = new EveExamModels.AttemptResult(
                "att-1", "ex1__full1", "RAS", "RAS", "RAS", 1.0, 3, 1, 2, 0, 100L, 120, 1, answers);

        List<EveExamModels.GeneratedTestSummary> tests = Arrays.asList(
                new EveExamModels.GeneratedTestSummary("t-full", "ex1", "RAS", "Test 1", "RAS - Test 1", 100L, "live", 100, 0L),
                new EveExamModels.GeneratedTestSummary("t-econ", "ex1", "RAS", "Part 1", "Economy", 200L, "live", 20, 0L, "", "", -1, "topic", "top-econ", "Economy", "progressive")
        );

        EveTestResultFragment.WeakTopicPracticeTarget target =
                EveTestResultFragment.findWeakestPracticeTarget(result, tests);
        assertTrue(target != null);
        assertEquals("Economy", target.topicName);
        assertEquals(0, target.accuracyPercent);
        assertEquals("t-econ", target.test.id);

        // When weakest topic is >= 75%, returns null
        List<EveExamModels.AttemptAnswerReview> strongAnswers = Collections.singletonList(
                new EveExamModels.AttemptAnswerReview(
                        "q1", 1, "Q1", "", "A", "A", "", "A", "A", "", "", "", "Economy", false, 10));
        EveExamModels.AttemptResult strongResult = new EveExamModels.AttemptResult(
                "att-2", "ex1__full1", "RAS", "RAS", "RAS", 1.0, 1, 1, 0, 0, 100L, 60, 1, strongAnswers);
        assertNull(EveTestResultFragment.findWeakestPracticeTarget(strongResult, tests));
    }

    @Test
    public void officialSyllabusTracking_parsesPreservesValidatesAndBuildsGeminiCommands() throws Exception {
        JSONArray examArr = new JSONArray().put(new JSONObject()
                .put("id", "ex-syl-1")
                .put("examName", "SSC CGL")
                .put("category", "SSC")
                .put("timeLimitMinutes", 60)
                .put("questionCount", 100)
                .put("testNumber", "Test 5")
                .put("negativeMarkingText", "0.5")
                .put("publishMode", "live")
                .put("aiLanguage", "bilingual")
                .put("aiDifficulty", "medium")
                .put("officialSyllabusUrl", "https://ssc.gov.in/cgl-syllabus.pdf")
                .put("syllabusHash", "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890")
                .put("syllabusCheckedAt", 1700000000000L));
        List<EveAdminModels.AdminExamItem> exams = EveAdminExamModels.parseExamList(examArr);
        assertEquals(1, exams.size());
        EveAdminModels.AdminExamItem item = exams.get(0);
        assertEquals("https://ssc.gov.in/cgl-syllabus.pdf", item.officialSyllabusUrl);
        assertEquals("abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890", item.syllabusHash);
        assertEquals(1700000000000L, item.syllabusCheckedAtMs);

        EveAdminModels.AdminExamItem preserved = item.withDifficulty("hard").withAiSettings("Prompt", "english", "hard");
        assertEquals("https://ssc.gov.in/cgl-syllabus.pdf", preserved.officialSyllabusUrl);
        assertEquals(item.syllabusHash, preserved.syllabusHash);

        EveAdminModels.AdminExamItem updated = item.withOfficialSyllabus("https://ssc.gov.in/new.pdf", "12345678abcd", 1710000000000L);
        assertEquals("https://ssc.gov.in/new.pdf", updated.officialSyllabusUrl);
        assertEquals("12345678abcd", updated.syllabusHash);
        assertEquals(1710000000000L, updated.syllabusCheckedAtMs);

        assertTrue(EveAdminExamsRepository.isValidOfficialSyllabusUrl(""));
        assertTrue(EveAdminExamsRepository.isValidOfficialSyllabusUrl("https://ssc.gov.in/cgl.pdf"));
        assertTrue(EveAdminExamsRepository.isValidOfficialSyllabusUrl("http://example.org/syllabus"));
        assertFalse(EveAdminExamsRepository.isValidOfficialSyllabusUrl("ftp://example.org/syllabus"));
        assertFalse(EveAdminExamsRepository.isValidOfficialSyllabusUrl("https://user:pass@example.org/syllabus"));
        assertFalse(EveAdminExamsRepository.isValidOfficialSyllabusUrl("not a valid url"));

        assertTrue(EveAdminExamDetailFragment.formatOfficialSyllabusSubtitle(null).contains("Not configured"));
        String configuredSub = EveAdminExamDetailFragment.formatOfficialSyllabusSubtitle(updated);
        assertTrue(configuredSub.contains("https://ssc.gov.in/new.pdf"));
        assertTrue(configuredSub.contains("SHA 12345678"));

        String fullCmd = EveAdminExamPromptFragment.buildGeminiTestCommand(
                "ex-syl-1", "SSC CGL", EveAdminExamPromptFragment.TEST_KIND_FULL, "https://ssc.gov.in/new.pdf");
        assertTrue(fullCmd.contains("Full Mock"));
        assertTrue(fullCmd.contains("eve_sync_official_syllabus(examId=\"ex-syl-1\")"));
        assertTrue(fullCmd.contains("https://ssc.gov.in/new.pdf"));
        assertTrue(fullCmd.contains("testKind=\"full\""));

        String topicCmd = EveAdminExamPromptFragment.buildGeminiTestCommand(
                "ex-syl-1", "SSC CGL", EveAdminExamPromptFragment.TEST_KIND_TOPIC, "");
        assertTrue(topicCmd.contains("Topic-Wise"));
        assertTrue(topicCmd.contains("eve_get_exam_generation_context(examId=\"ex-syl-1\")"));
        assertTrue(topicCmd.contains("eve_list_topics"));
        assertTrue(topicCmd.contains("testKind=\"topic\""));

        String pyqCmd = EveAdminExamPromptFragment.buildGeminiTestCommand(
                "ex-syl-1", "SSC CGL", EveAdminExamPromptFragment.TEST_KIND_PYQ, "");
        assertTrue(pyqCmd.contains("PYQ"));
        assertTrue(pyqCmd.contains("testKind=\"pyq\""));
    }

    @Test
    public void moderationInbox_defaultsToNewFilter_compactsRowsAndBuildsGeminiTriagePrompt() throws Exception {
        EveAdminModerationInboxFragment fragment = new EveAdminModerationInboxFragment();
        Field filterField = EveAdminModerationInboxFragment.class.getDeclaredField("statusFilter");
        filterField.setAccessible(true);
        assertEquals("new", filterField.get(fragment));

        String longMultiLineQuestion = "Consider the following statements:\n"
                + "1. Statement one with lots of extra details about the constitution.\n"
                + "2. Statement two about parliamentary procedure and quorum rules.\n"
                + "3. Statement three about judicial review in India.\n"
                + "Which of the above statements is/are correct?";
        EveAdminModels.ModerationInboxItem reportItem = new EveAdminModels.ModerationInboxItem(
                "rep-1",
                "report",
                "new",
                "SSC CGL • Wrong Answer • Extra long title segment that should stay compact on one line",
                longMultiLineQuestion,
                "Wrong Answer",
                "Answer should be B",
                "student.one@example.com",
                "Student",
                "q-123",
                "ex-1",
                "SSC CGL",
                "",
                1700000000000L);

        String compactTitle = EveAdminModerationInboxFragment.buildCompactTitle(reportItem);
        String compactSub = EveAdminModerationInboxFragment.buildCompactSubtitle(reportItem);
        assertFalse(compactTitle.contains("\n"));
        assertFalse(compactSub.contains("\n"));
        assertTrue(compactTitle.length() <= 52);
        assertTrue(compactSub.length() <= 84);
        assertTrue(compactSub.contains("student.one@example.com"));
        assertTrue(compactSub.endsWith("\u2026"));

        String geminiPrompt = EveAdminModerationInboxFragment.buildFixAllReportsGeminiPrompt(4);
        assertTrue(geminiPrompt.contains("Eveapp"));
        assertTrue(geminiPrompt.contains("4 pending"));
        assertTrue(geminiPrompt.contains("eve_list_reports"));
        assertTrue(geminiPrompt.contains("eve_resolve_report"));
        assertTrue(geminiPrompt.contains("notifyStudent=true"));
    }
}
