package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * JVM unit tests covering Batch 2 Global Fixes, Question Validation,
 * 2-Step Bulk Import parser/dedup/chunker, Review Queue tabs, HTTPS Banner URL check,
 * and Exam Detail test counts / typed-name delete verification.
 */
@RunWith(JUnit4.class)
public class EveAdminBatch2Test {

    @Test
    public void globalFixes_stripEmojiMarkupAndResolvePendingReviewCount() {
        String encoded = "[tg_emoji:5368324170671202286:\uD83C\uDFC6] SSC CGL Tier 1";
        assertEquals("\uD83C\uDFC6 SSC CGL Tier 1", EveAnimatedEmojiHelper.stripMarkupToPlainText(encoded));
        assertEquals("Plain Name", EveAnimatedEmojiHelper.stripMarkupToPlainText("Plain Name"));

        EveAdminModels.AdminProfile owner = new EveAdminModels.AdminProfile("owner@example.com", true, "Owner", Collections.emptySet());
        EveAdminModels.DashboardSnapshot snap = new EveAdminModels.DashboardSnapshot(
                owner, 1, 1, 1, 1, 0, 0, 0, 4, 1, 1, 3, 0, 0, 0, 0, 0L, 0, 0, 0, 0.0,
                true, false, 0L, 12,
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                false, false, Collections.emptyList(), 1000L, 5L);
        assertEquals(1, EveAdminControlCenterActivity.resolvePendingReviewCount(snap));
        assertEquals(12, EveAdminControlCenterActivity.resolveMinSupportedVersion(snap, null, false));
    }

    @Test
    public void questionValidation_enforcesRequiredDistinctOptionsAndPyqYearBounds() {
        EveAdminQuestionDialogs.QuestionValidationErrors valid =
                EveAdminQuestionDialogs.validateQuestionFields(
                        "Capital of India?", "Delhi", "Mumbai", "Kolkata", "Chennai",
                        "A", "Geography", "New Delhi is capital.", true, "2023");
        assertTrue(valid.isValid());

        EveAdminQuestionDialogs.QuestionValidationErrors dupeOpts =
                EveAdminQuestionDialogs.validateQuestionFields(
                        "Q?", "Same", "same", "C", "D",
                        "A", "", "", false, "");
        assertFalse(dupeOpts.isValid());
        assertFalse(dupeOpts.optionBError.isEmpty());

        EveAdminQuestionDialogs.QuestionValidationErrors badAns =
                EveAdminQuestionDialogs.validateQuestionFields(
                        "Q?", "A", "B", "C", "D",
                        "Z", "", "", false, "");
        assertFalse(badAns.isValid());
        assertFalse(badAns.answerError.isEmpty());

        EveAdminQuestionDialogs.QuestionValidationErrors badPyqYear =
                EveAdminQuestionDialogs.validateQuestionFields(
                        "Q?", "A", "B", "C", "D",
                        "B", "", "", true, "1800");
        assertFalse(badPyqYear.isValid());
        assertFalse(badPyqYear.pyqError.isEmpty());
    }

    @Test
    public void bulkImport_detectsInFileAndBankDuplicatesParsesHindiPyqAndChunksAt300() throws Exception {
        String csv = "questionText,optionA,optionB,optionC,optionD,correctAnswer,explanation,topic,isPyq,pyqYear,pyqPaper,questionTextHi\n"
                + "\"Fresh Q\",\"A1\",\"B1\",\"C1\",\"D1\",\"A\",\"Exp\",\"Polity\",true,2022,\"CGL\",\"नया प्रश्न\"\n"
                + "\"Fresh Q\",\"A1\",\"B1\",\"C1\",\"D1\",\"A\",\"Exp\",\"Polity\",true,2022,\"CGL\",\"डुप्लीकेट\"\n"
                + "\"Existing Bank Q\",\"A2\",\"B2\",\"C2\",\"D2\",\"B\",\"Exp\",\"History\",false,0,\"\",\"\"\n"
                + "\"Broken Row\",\"Same\",\"Same\",\"C3\",\"D3\",\"A\"\n";

        Set<String> bank = new HashSet<>();
        bank.add(EveAdminQuestionDialogs.normalizeQuestionStem("Q1. Existing Bank Q"));

        EveAdminQuestionDialogs.BulkImportAnalysis analysis =
                EveAdminQuestionDialogs.analyzeBulkImportWithDuplicates(csv, "ex-1", bank);
        assertEquals("CSV", analysis.format);
        assertEquals(1, analysis.uniqueValidQuestions.length());
        assertEquals(1, analysis.invalidRows.size());
        assertEquals(1, analysis.inFileDuplicates.size());
        assertEquals(1, analysis.existingBankDuplicates.size());
        assertTrue(analysis.uniqueValidQuestions.getJSONObject(0).getBoolean("isPyq"));
        assertEquals(2022, analysis.uniqueValidQuestions.getJSONObject(0).getInt("pyqYear"));
        assertEquals("नया प्रश्न", analysis.uniqueValidQuestions.getJSONObject(0).getString("questionTextHi"));

        JSONArray many = new JSONArray();
        for (int i = 0; i < 650; i++) {
            many.put(analysis.uniqueValidQuestions.getJSONObject(0));
        }
        List<JSONArray> chunks = EveAdminQuestionDialogs.splitIntoChunks(many, 300);
        assertEquals(3, chunks.size());
        assertEquals(300, chunks.get(0).length());
        assertEquals(300, chunks.get(1).length());
        assertEquals(50, chunks.get(2).length());
    }

    @Test
    public void reviewQueue_classifiesTabsAndFormatsProviderLabel() {
        EveAdminModels.AdminGeneratedTestItem pending = new EveAdminModels.AdminGeneratedTestItem(
                "t1", "ex1", "SSC", "Test 1", "Title", "draft", 25, 1000L, "", "", "", -1, "Prompt", "Syl", "groq", "llama-3.3");
        EveAdminModels.AdminGeneratedTestItem live = new EveAdminModels.AdminGeneratedTestItem(
                "t2", "ex1", "SSC", "Test 2", "Title 2", "live", 25, 1000L, "");
        EveAdminModels.AdminGeneratedTestItem rejected = new EveAdminModels.AdminGeneratedTestItem(
                "t3", "ex1", "SSC", "Test 3", "Title 3", "rejected", 25, 1000L, "");

        assertEquals(EveAdminGeneratedTestsReviewFragment.TAB_PENDING, EveAdminGeneratedTestsReviewFragment.classifyReviewTab(pending));
        assertEquals(EveAdminGeneratedTestsReviewFragment.TAB_APPROVED, EveAdminGeneratedTestsReviewFragment.classifyReviewTab(live));
        assertEquals(EveAdminGeneratedTestsReviewFragment.TAB_REJECTED, EveAdminGeneratedTestsReviewFragment.classifyReviewTab(rejected));
        assertEquals("groq (llama-3.3)", pending.providerDisplayLabel());
    }

    @Test
    public void bannerAndExamDetail_validateHttpsSummaryCountsAndTypedDeleteGuard() {
        assertTrue(EveAdminBannerEditorFragment.isValidHttpsOrEmpty(""));
        assertTrue(EveAdminBannerEditorFragment.isValidHttpsOrEmpty("https://eve.app/promo"));
        assertFalse(EveAdminBannerEditorFragment.isValidHttpsOrEmpty("http://eve.app/promo"));
        assertFalse(EveAdminBannerEditorFragment.isValidHttpsOrEmpty("javascript:alert(1)"));

        EveAdminModels.AdminExamItem parent = new EveAdminModels.AdminExamItem(
                "p1", "[tg_emoji:1:\uD83C\uDFAF] REET", "Teaching", 150, 150, "Test 1", "0.25", "live", "");
        EveAdminModels.AdminExamItem sub1 = new EveAdminModels.AdminExamItem(
                "s1", "REET Level 1", "Teaching", 150, 150, "Test 1", "0.25", "live", "", "p1", "", "", "");

        List<EveAdminModels.AdminGeneratedTestItem> tests = Arrays.asList(
                new EveAdminModels.AdminGeneratedTestItem("gt1", "s1", "REET Level 1", "Test 1", "T1", "live", 150, 1000L, ""),
                new EveAdminModels.AdminGeneratedTestItem("gt2", "s1", "REET Level 1", "Test 2", "T2", "live", 150, 1000L, ""),
                new EveAdminModels.AdminGeneratedTestItem("gt3", "s1", "REET Level 1", "Test 3", "T3", "draft", 150, 1000L, "")
        );
        EveAdminExamDetailFragment.ExamTestCountSummary summary =
                EveAdminExamDetailFragment.computeExamTestSummary("p1", Collections.singletonList(sub1), tests);
        assertEquals(0, summary.directTests);
        assertEquals(3, summary.subExamTests);
        assertEquals("0 direct \u2022 3 sub", summary.badgeLabel());
        assertEquals("-0.25 per wrong answer", EveAdminExamDetailFragment.formatNegativeMarkingRule("0.25"));
        assertEquals("150 min \u2022 150 Qs \u2022 -0.25 neg \u2022 Live",
                EveAdminExamDetailFragment.buildExamSettingsSummary(parent));

        assertTrue(EveAdminExamDetailFragment.doesDeleteConfirmationMatch(parent.examName, "\uD83C\uDFAF REET"));
        assertFalse(EveAdminExamDetailFragment.doesDeleteConfirmationMatch(parent.examName, "REET"));

        String specLoop = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(123456L, new int[] { 0xFF001122 });
        EveAnimatedEmojiHelper.AnimatedAvatarSpec parsed = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(specLoop);
        assertEquals(-1, parsed.getRepeatCount());
        assertEquals("Always (Loop)", EveAdminDialogUi.formatAnimateDpRowSubtitle(parsed));
        String specOff = EveAnimatedEmojiHelper.withAvatarPlaybackMode(specLoop, EveAnimatedEmojiHelper.PLAYBACK_OFF);
        assertEquals("Off (Static) \u2022 Tap switch to enable",
                EveAdminDialogUi.formatAnimateDpRowSubtitle(EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(specOff)));
    }
}
