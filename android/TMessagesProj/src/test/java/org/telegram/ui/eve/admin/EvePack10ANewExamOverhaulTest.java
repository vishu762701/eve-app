package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pack 10A Robolectric tests verifying:
 * 1. Bundle totals resolution (no stale 25/25 defaults).
 * 2. Editable short display name + locked official credentials (no dropdown re-open).
 * 3. Option E (OMR 5th option) auto extra-time add/subtract with zero drift.
 * 4. Official syllabus PDF staging models, payload wiring & stagedPdfSeq auto-swap guard.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EvePack10ANewExamOverhaulTest {

    @Test
    public void pureHelpers_shortNameBundleTotalsAndOptionETimeMath() {
        // 1. Short display name
        assertEquals("Rajasthan Police Constable",
                EveAdminExamEditorHelper.suggestShortDisplayName("Rajasthan Police Constable Recruitment Examination"));
        assertEquals("JEE Advanced",
                EveAdminExamEditorHelper.suggestShortDisplayName("Joint Entrance Examination (Advanced)"));
        assertEquals("RPSC RAS Prelims",
                EveAdminExamEditorHelper.suggestShortDisplayName("RPSC RAS Prelims"));

        // 2. Bundle totals (replaces stale 25/25 with real sum)
        EveAdminModels.AiExamSubPaper p1 = new EveAdminModels.AiExamSubPaper(
                "Paper 1", "Medical & Engineering", 54, 180.0, 180,
                "10/3", 10, 3, "1/3", 1, 3, Collections.emptyList());
        EveAdminModels.AiExamSubPaper p2 = new EveAdminModels.AiExamSubPaper(
                "Paper 2", "Medical & Engineering", 54, 180.0, 180,
                "10/3", 10, 3, "1/3", 1, 3, Collections.emptyList());
        EveAdminExamEditorHelper.ResolvedBundleTotals resolved =
                EveAdminExamEditorHelper.resolveBundleTotalsForEditor(true, 25, 25.0, 360, Arrays.asList(p1, p2));
        assertEquals(108, resolved.questionCount);
        assertEquals(360.0, resolved.totalMarks, 0.01);
        assertEquals(360, resolved.timeLimitMinutes);
        assertFalse(resolved.totalsUnknown);

        EveAdminExamEditorHelper.ResolvedBundleTotals unknown =
                EveAdminExamEditorHelper.resolveBundleTotalsForEditor(false, 0, 0.0, 120, Collections.emptyList());
        assertTrue(unknown.totalsUnknown);
        assertEquals(0, unknown.questionCount);

        // 3. Option E auto extra-time math
        assertEquals(180, EveAdminExamEditorHelper.computeEffectiveTimeLimit(180, 10, false));
        assertEquals(190, EveAdminExamEditorHelper.computeEffectiveTimeLimit(180, 10, true));
        assertEquals(180, EveAdminExamEditorHelper.computeBaseTimeLimit(190, 10, true));
        assertEquals(185, EveAdminExamEditorHelper.computeBaseTimeLimit(200, 15, true));
        assertEquals("", EveAdminExamEditorHelper.formatOptionETimeBreakdown(180, 10, false));
        assertEquals("180 min + 10 min Option E = 190 min",
                EveAdminExamEditorHelper.formatOptionETimeBreakdown(180, 10, true));
    }

    @Test
    public void models_markingRulesMetadataAndStagedSyllabusPayload() throws Exception {
        EveAdminModels.MarkingRules plain = EveAdminModels.MarkingRules.resolve(100, "1/4");
        JSONObject plainJson = plain.toJson();
        assertFalse(plainJson.has("officialName"));
        assertFalse(plainJson.has("officialVerified"));

        EveAdminModels.MarkingRules withMeta = plain.withOfficialCredentials(
                "Rajasthan Police Constable Recruitment Examination", "Rajasthan Police", true, true);
        JSONObject metaJson = withMeta.toJson();
        assertEquals("Rajasthan Police Constable Recruitment Examination", metaJson.getString("officialName"));
        assertEquals("Rajasthan Police", metaJson.getString("conductingBoard"));
        assertTrue(metaJson.getBoolean("officialVerified"));

        EveAdminModels.MarkingRules parsed = EveAdminModels.MarkingRules.fromJson(metaJson, 100, "1/4");
        assertEquals("Rajasthan Police Constable Recruitment Examination", parsed.officialName);
        assertEquals("Rajasthan Police", parsed.conductingBoard);
        assertTrue(parsed.hasOfficialVerified);
        assertTrue(parsed.officialVerified);

        // AiExamLookupResult Pack 10A fields
        JSONObject lookupJson = new JSONObject();
        lookupJson.put("officialName", "RPSC 2nd Grade Teacher Examination");
        lookupJson.put("conductingBoard", "RPSC");
        lookupJson.put("category", "Teaching");
        lookupJson.put("questionCount", 150);
        lookupJson.put("totalMarks", 300);
        lookupJson.put("timeLimitMinutes", 180);
        lookupJson.put("baseTimeLimitMinutes", 180);
        lookupJson.put("omrFifthOptionExtraMinutes", 10);
        lookupJson.put("verificationStatus", "verified");
        lookupJson.put("verifiedByLiveFetch", true);
        JSONObject adv = new JSONObject();
        adv.put("suggested", true);
        adv.put("reason", "RPSC uses Option E");
        lookupJson.put("advisoryFifthOption", adv);

        EveAdminModels.AiExamLookupResult lookup = EveAdminModels.AiExamLookupResult.fromJson(lookupJson);
        assertTrue(lookup.isVerified);
        assertTrue(lookup.verifiedByLiveFetch);
        assertEquals(180, lookup.baseTimeLimitMinutes);
        assertEquals(10, lookup.omrFifthOptionExtraMinutes);
        assertFalse(lookup.totalsUnknown);
        assertEquals("", lookup.syllabusOutline);

        lookupJson.put("syllabusOutline", "Unit 1: Rajasthan GK\nUnit 2: Educational Psychology");
        EveAdminModels.AiExamLookupResult withOutline = EveAdminModels.AiExamLookupResult.fromJson(lookupJson);
        assertEquals("Unit 1: Rajasthan GK\nUnit 2: Educational Psychology", withOutline.syllabusOutline);

        List<EveAdminModels.ExamSectionItem> sampleSections = Arrays.asList(
                new EveAdminModels.ExamSectionItem("s1", "Reasoning & Computer", 60, 1, 1, 45),
                new EveAdminModels.ExamSectionItem("s2", "Rajasthan GK", 45, 1, 1, 0)
        );
        String synthesized = EveAdminExamEditorHelper.synthesizeSyllabusOutline(
                "", sampleSections, Collections.emptyList(), "Rajasthan Police Constable");
        assertTrue(synthesized.contains("Unit 1: Reasoning & Computer (60 Qs, 45 min)"));
        assertTrue(synthesized.contains("Unit 2: Rajasthan GK (45 Qs)"));

        // StagedSyllabusResult + payload wiring
        String hash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        JSONObject stageJson = new JSONObject();
        stageJson.put("staged", true);
        stageJson.put("syllabusUrl", "/api/admin/ai/syllabus-stage/preview?k=tg%3A123&name=rpsc.pdf");
        stageJson.put("syllabusFileName", "rpsc.pdf");
        stageJson.put("officialSyllabusUrl", "https://rpsc.rajasthan.gov.in/rpsc.pdf");
        stageJson.put("sizeBytes", 54321);
        stageJson.put("sha256", hash);

        EveAdminModels.StagedSyllabusResult staged = EveAdminModels.StagedSyllabusResult.fromJson(stageJson);
        assertTrue(staged.staged);
        assertEquals("rpsc.pdf", staged.syllabusFileName);
        assertEquals(54321L, staged.sizeBytes);

        JSONObject createPayload = new JSONObject();
        EveAdminExamEditorHelper.applyStagedSyllabusToPayload(
                createPayload, staged.syllabusUrl, staged.syllabusFileName,
                staged.sizeBytes, staged.sha256, staged.officialSyllabusUrl);
        assertEquals(staged.syllabusUrl, createPayload.getString("syllabusUrl"));
        assertEquals("rpsc.pdf", createPayload.getString("syllabusFileName"));
        assertEquals(54321L, createPayload.getLong("syllabusSizeBytes"));
        assertEquals(hash, createPayload.getString("syllabusHash"));
        assertEquals("https://rpsc.rajasthan.gov.in/rpsc.pdf", createPayload.getString("officialSyllabusUrl"));
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void editorFragment_lockedCredentialsOptionETimeAndStagedPdfSwap() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        org.telegram.messenger.ApplicationLoader.applicationContext = context;
        org.telegram.messenger.ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (org.telegram.messenger.ApplicationLoader.applicationLoaderInstance == null) {
            org.telegram.messenger.ApplicationLoader.applicationLoaderInstance = new org.telegram.messenger.ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }
            };
        }

        EveAdminExamEditorFragment frag = EveAdminExamEditorFragment.forCreateExam(null);
        try {
            frag.createSimpleActionBar(context);
            assertNotNull(frag.createView(context));

            // Asymmetric two-paper synthetic fixtures (S2C R10)
            EveAdminModels.AiExamSubPaper paper1 = new EveAdminModels.AiExamSubPaper(
                    "Paper I", "Teaching", 75, 150.0, 90,
                    "2", 2, 1, "1/4", 1, 4, Collections.emptyList());
            EveAdminModels.AiExamSubPaper paper2 = new EveAdminModels.AiExamSubPaper(
                    "Paper II", "Teaching", 120, 300.0, 180,
                    "5/2", 5, 2, "1/3", 1, 3, Collections.emptyList());

            // 1. Apply Paper I lookup carrying multi-paper metadata -> single-paper credentials ONLY, ZERO unintended subExams!
            EveAdminModels.AiExamLookupResult p1Lookup = new EveAdminModels.AiExamLookupResult(
                    "RPSC Assistant Professor Paper I",
                    "RPSC",
                    "Teaching",
                    true,
                    Arrays.asList(paper1, paper2),
                    75, 150.0, 90, 90, 10, false,
                    "2", 2, 1, "1/4", 1, 4,
                    Collections.emptyList(),
                    "https://rpsc.rajasthan.gov.in/",
                    "",
                    Collections.singletonList("https://rpsc.rajasthan.gov.in/"),
                    true, true, "", false, 2026,
                    true, "Test Option E toggle",
                    null, false, "", "gemini-2.5-flash", "pack10a-v1", false, 1000L);
            frag.applyAiExamLookup(p1Lookup);

            org.telegram.ui.Components.EditTextEmoji nameEt = getField(frag, "nameInput");
            EditText countEt = getField(frag, "countInput");
            EditText marksEt = getField(frag, "totalMarksInput");
            EditText minsEt = getField(frag, "minutesInput");
            EditText extraEt = getField(frag, "extraMinutesInput");
            EditText customNegEt = getField(frag, "customNegInput");
            View omrToggle = getField(frag, "omrToggleCell");
            TextView breakdownView = getField(frag, "omrTimeBreakdownView");
            View linkedBar = getField(frag, "linkedCredentialBar");
            EditText syllabusOutlineEt = getField(frag, "syllabusOutlineInput");
            List<?> subExams = getField(frag, "activeBundleSubExams");

            // R1/R9: Multi-paper lookup MUST NOT auto-apply parent aggregate credentials before paper selection;
            // fresh MODE_CREATE_EXAM starts with neutral empty fields.
            assertEquals("", countEt.getText().toString());
            assertTrue("Single-paper selection must create zero unintended subExams", subExams.isEmpty());
            assertFalse("Lookup alone must not mint verified_official badge",
                    getBooleanField(frag, "linkedOfficialVerified"));

            // Now explicitly select Paper I -> binds strictly Paper I's own credentials (75 / 150 / 90 / 1/4).
            frag.applyAiExamSubPaper(p1Lookup, paper1);
            assertEquals("75", countEt.getText().toString());
            assertEquals("150", marksEt.getText().toString());
            assertEquals("90", minsEt.getText().toString());
            assertEquals("1/4", getField(frag, "selectedNeg"));
            assertTrue("1/4 uses custom input since NEG_PRESETS has 0.25", getBooleanField(frag, "customNegVisible"));
            assertEquals("1/4", customNegEt.getText().toString());
            assertTrue("Single-paper selection must create zero unintended subExams", subExams.isEmpty());
            assertEquals(View.VISIBLE, linkedBar.getVisibility());
            assertEquals("Syllabus Outline must remain empty without a real PDF",
                    "", syllabusOutlineEt.getText().toString());
            assertFalse("Lookup alone must not mint verified_official badge",
                    getBooleanField(frag, "linkedOfficialVerified"));

            // 2. Custom neg cleared when switching to preset scheme 1/3 (S2C R9 #4)
            EveAdminModels.AiExamLookupResult p2Lookup = new EveAdminModels.AiExamLookupResult(
                    "RPSC Assistant Professor Paper II",
                    "RPSC",
                    "Teaching",
                    false,
                    Collections.emptyList(),
                    120, 300.0, 180, 180, 10, false,
                    "5/2", 5, 2, "1/3", 1, 3,
                    Collections.emptyList(),
                    "https://rpsc.rajasthan.gov.in/",
                    "",
                    Collections.singletonList("https://rpsc.rajasthan.gov.in/"),
                    false, false, "", false, 2026,
                    false, "",
                    null, false, "", "gemini-2.5-flash", "pack10a-v1", false, 1001L);
            frag.applyAiExamLookup(p2Lookup);
            assertEquals("120", countEt.getText().toString());
            assertEquals("300", marksEt.getText().toString());
            assertEquals("180", minsEt.getText().toString());
            assertEquals("1/3", getField(frag, "selectedNeg"));
            assertFalse("1/3 is a preset chip", getBooleanField(frag, "customNegVisible"));
            assertEquals("Obsolete hidden customNegInput must be cleared", "", customNegEt.getText().toString());
            assertTrue(subExams.isEmpty());

            // 3. Missing negativeMarkFraction stays unresolved (never silently coerced to "0")
            EveAdminModels.AiExamLookupResult unresolvedNeg = new EveAdminModels.AiExamLookupResult(
                    "RPSC Assistant Professor Paper III",
                    "RPSC",
                    "Teaching",
                    false,
                    Collections.emptyList(),
                    100, 200.0, 120, 120, 0, false,
                    "2", 2, 1, "", 0, 1,
                    Collections.emptyList(),
                    "https://rpsc.rajasthan.gov.in/",
                    "",
                    Collections.emptyList(),
                    false, false, "", false, 2026,
                    false, "",
                    null, false, "", "gemini-2.5-flash", "pack10a-v1", false, 1002L);
            assertFalse(unresolvedNeg.hasExplicitNegativeMark);
            assertFalse(unresolvedNeg.isNegativeMarkExplicitZero());
            frag.applyAiExamLookup(unresolvedNeg);
            assertTrue("Missing negativeMarkFraction must stay unresolved", getBooleanField(frag, "negativeMarkUnresolved"));
            assertEquals("", getField(frag, "selectedNeg"));

            // 4. Editing short display name while linked preserves credentials & manual ownership and does NOT schedule suggest
            nameEt.setText("RPSC AP Paper III Custom");
            assertEquals("RPSC Assistant Professor Paper III", getField(frag, "linkedOfficialName"));
            assertTrue(getBooleanField(frag, "linkedExamActive"));
            assertNull(getField(frag, "pendingSuggestRunnable"));
            frag.applyAiExamLookup(p2Lookup);
            assertEquals("Manual name edit must survive subsequent auto-fill", "RPSC AP Paper III Custom", nameEt.getText().toString());

            // 5. Option E toggle ON adds extra minutes, OFF restores base, no drift across manual edit
            minsEt.setText("180");
            extraEt.setText("10");
            omrToggle.performClick();
            assertTrue(getBooleanField(frag, "omrFifthOptionEnabled"));
            assertEquals("190", minsEt.getText().toString());
            assertEquals(View.VISIBLE, breakdownView.getVisibility());
            assertEquals("180 min + 10 min Option E = 190 min", breakdownView.getText().toString());

            extraEt.setText("15");
            assertEquals("195", minsEt.getText().toString());

            // Manual edit while ON updates base cleanly (200 - 15 = 185)
            minsEt.setText("200");
            omrToggle.performClick();
            assertFalse(getBooleanField(frag, "omrFifthOptionEnabled"));
            assertEquals("185", minsEt.getText().toString());
            assertEquals(View.GONE, breakdownView.getVisibility());

            // Toggling ON again yields 200 (zero drift)
            omrToggle.performClick();
            assertEquals("200", minsEt.getText().toString());

            // 6. Switching / clearing linked exam increments stagedPdfSeq & selectionGeneration and discards previous staged PDF
            Field seqF = EveAdminExamEditorFragment.class.getDeclaredField("stagedPdfSeq");
            seqF.setAccessible(true);
            Field selF = EveAdminExamEditorFragment.class.getDeclaredField("selectionGeneration");
            selF.setAccessible(true);
            Field urlF = EveAdminExamEditorFragment.class.getDeclaredField("stagedSyllabusUrl");
            urlF.setAccessible(true);
            urlF.set(frag, "/api/admin/ai/syllabus-stage/preview?k=tg%3Aold&name=old.pdf");
            int seqBefore = seqF.getInt(frag);
            int selBefore = selF.getInt(frag);

            Method clearM = EveAdminExamEditorFragment.class.getDeclaredMethod("clearLinkedOfficialExam", boolean.class);
            clearM.setAccessible(true);
            clearM.invoke(frag, false);

            assertTrue("stagedPdfSeq must advance on clear/switch", seqF.getInt(frag) > seqBefore);
            assertTrue("selectionGeneration must advance on clear/switch", selF.getInt(frag) > selBefore);
            assertEquals("", urlF.get(frag));
            assertFalse(getBooleanField(frag, "linkedExamActive"));
            assertEquals(View.GONE, linkedBar.getVisibility());
        } finally {
            frag.onFragmentDestroy();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(target);
    }

    private static boolean getBooleanField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getBoolean(target);
    }
}
