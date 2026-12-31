package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JVM unit & repository-boundary regression tests for MISSION EVE-2026-02:
 * strict JSON/CSV validation, BOM/UTF-8/Hindi/quotes/header edge cases,
 * 2 MiB bounded reads & paste cap, 1,500 row cap, source-row mapping,
 * canonical SHA-256 hashing, dual count+byte chunking, durable frozen chunk plan
 * resume with EveStorage, actor isolation, and strict server response count verification.
 */
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 35,
        manifest = Config.NONE,
        application = Application.class,
        shadows = {
                EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
                EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
                EveAdminLeaderboardThemeTest.ShadowLocalization.class,
                EveAdminLeaderboardThemeTest.ShadowLocationController.class
        }
)
public class EveAdminQuestionImportTest {

    private Context appContext;

    @Before
    public void setUp() {
        appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
    }

    private static JSONObject validQuestion(int i) throws Exception {
        JSONObject q = new JSONObject();
        q.put("questionText", "Question " + i);
        q.put("optionA", "Opt A " + i);
        q.put("optionB", "Opt B " + i);
        q.put("optionC", "Opt C " + i);
        q.put("optionD", "Opt D " + i);
        q.put("correctAnswer", "B");
        q.put("explanation", "Exp " + i);
        q.put("topic", "Polity");
        return q;
    }

    @Test
    public void jsonStrict_rejectsMissingAnswerAliasesOptionEScoringBadPyqAndConflictingExamId() throws Exception {
        String[] badRows = new String[] {
                // Missing correctAnswer (no silent default to "A")
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\"}]",
                // Numeric alias rejected
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"2\"}]",
                // Option E rejected even if option text equals E
                "[{\"questionText\":\"Q1\",\"optionA\":\"E\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"E\"}]",
                // Conflicting answer alias rejected
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\",\"answer\":\"C\"}]",
                // Nonempty optionE rejected
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\",\"optionE\":\"None\"}]",
                // Scoring override rejected
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\",\"negativeMarking\":0.25}]",
                // String isPyq "false" rejected (never coerced to true)
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\",\"isPyq\":\"false\"}]",
                // Out-of-bounds pyqYear
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\",\"isPyq\":true,\"pyqYear\":1949}]",
                // pyqYear when isPyq is false
                "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\",\"isPyq\":false,\"pyqYear\":2022}]",
                // Conflicting examId
                "[{\"examId\":\"other-exam\",\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\"}]",
        };
        for (String raw : badRows) {
            EveAdminQuestionImport.StrictParseResult res = EveAdminQuestionImport.parseStrict(raw, "target-exam");
            assertEquals("Expected JSON format for " + raw, "JSON", res.format);
            assertEquals("Expected 0 valid for " + raw, 0, res.validQuestions.length());
            assertEquals("Expected 1 error for " + raw, 1, res.errors.size());
            assertTrue("Expected Row #1 error for " + raw, res.errors.get(0).contains("Row #1"));
        }

        // Unknown extra keys are stripped (allowlist only, no raw copy leakage)
        String withExtra = "[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\",\"optionE\":\"\",\"extraJunk\":\"nope\",\"_sourceRow\":99}]";
        EveAdminQuestionImport.StrictParseResult ok = EveAdminQuestionImport.parseStrict(withExtra, "target-exam");
        assertEquals(1, ok.validQuestions.length());
        JSONObject clean = ok.validQuestions.getJSONObject(0);
        assertFalse(clean.has("extraJunk"));
        assertFalse(clean.has("_sourceRow"));
        assertFalse(clean.has("optionE"));
        assertEquals("target-exam", clean.getString("examId"));
    }

    @Test
    public void bomAndUtf8_singleBomStrippedJsonDetectedAndMalformedUtf8Rejected() throws Exception {
        String json = "[{\"questionText\":\"भारत की राजधानी?\",\"optionA\":\"दिल्ली\",\"optionB\":\"मुंबई\",\"optionC\":\"कोलकाता\",\"optionD\":\"चेन्नई\",\"correctAnswer\":\"A\"}]";
        byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);
        byte[] withOneBom = new byte[jsonBytes.length + 3];
        withOneBom[0] = (byte) 0xEF;
        withOneBom[1] = (byte) 0xBB;
        withOneBom[2] = (byte) 0xBF;
        System.arraycopy(jsonBytes, 0, withOneBom, 3, jsonBytes.length);

        String decoded = EveAdminQuestionImport.decodeStrictUtf8StripSingleBom(withOneBom);
        assertTrue(decoded.startsWith("["));
        EveAdminQuestionImport.StrictParseResult res = EveAdminQuestionImport.parseStrict(decoded, "ex-1");
        assertEquals("JSON", res.format);
        assertEquals(1, res.validQuestions.length());
        assertEquals("भारत की राजधानी?", res.validQuestions.getJSONObject(0).getString("questionText"));

        // Malformed UTF-8 bytes must throw CharacterCodingException
        try {
            EveAdminQuestionImport.decodeStrictUtf8StripSingleBom(new byte[] { (byte) 0xFF, (byte) 0xFE, 0x41 });
            fail("Expected CharacterCodingException for invalid UTF-8");
        } catch (CharacterCodingException expected) {
            // Expected
        }
    }

    @Test
    public void csvStrict_exactHeaderDetectionQuotesEmbeddedNewlinesCrlfAndLogicalRowNumbers() {
        // Row 1 starts with "Question about..." WITHOUT a header -> MUST NOT be skipped!
        String noHeader = "\"Question about, \"\"Polity\"\"?\r\nLine 2\",A,B,C,D,A,Exp,Polity\r\n"
                + "Second Q,X,Y,Z,W,C,Exp2,Hist\r\n";
        EveAdminQuestionImport.StrictParseResult noHdrRes = EveAdminQuestionImport.parseStrict(noHeader, "ex-1");
        assertEquals("CSV", noHdrRes.format);
        assertEquals(2, noHdrRes.validQuestions.length());
        assertEquals(0, noHdrRes.errors.size());
        assertEquals(Integer.valueOf(1), noHdrRes.validSourceRows.get(0));
        assertEquals(Integer.valueOf(3), noHdrRes.validSourceRows.get(1));
        assertTrue(noHdrRes.validQuestions.optJSONObject(0).optString("questionText").contains("\"Polity\""));
        assertTrue(noHdrRes.validQuestions.optJSONObject(0).optString("questionText").contains("\nLine 2"));

        // Unterminated quote rejected
        String badQuote = "questionText,optionA,optionB,optionC,optionD,correctAnswer\n\"Unclosed,A,B,C,D,A";
        EveAdminQuestionImport.StrictParseResult badQuoteRes = EveAdminQuestionImport.parseStrict(badQuote, "ex-1");
        assertEquals(0, badQuoteRes.validQuestions.length());
        assertFalse(badQuoteRes.errors.isEmpty());
        assertTrue(badQuoteRes.errors.get(0).toLowerCase().contains("unterminated"));

        // Trailing garbage after closing quote rejected
        String badTrail = "questionText,optionA,optionB,optionC,optionD,correctAnswer\n\"Q1\"junk,A,B,C,D,A";
        EveAdminQuestionImport.StrictParseResult badTrailRes = EveAdminQuestionImport.parseStrict(badTrail, "ex-1");
        assertEquals(0, badTrailRes.validQuestions.length());
        assertFalse(badTrailRes.errors.isEmpty());

        // Header declares 6 columns, row has 7 -> rejected with exact logical row #2
        String extraCol = "questionText,optionA,optionB,optionC,optionD,correctAnswer\nQ1,A,B,C,D,A,ExtraCol";
        EveAdminQuestionImport.StrictParseResult extraColRes = EveAdminQuestionImport.parseStrict(extraCol, "ex-1");
        assertEquals(0, extraColRes.validQuestions.length());
        assertTrue(extraColRes.errors.get(0).contains("#2"));
    }

    @Test
    public void bounds_2MiBExactVsPlusOneDeclaredSizePasteCapAnd1500RowCap() throws Exception {
        int cap = EveAdminQuestionImport.MAX_IMPORT_BYTES;

        // Declared size check
        EveAdminQuestionImport.checkDeclaredSizeBounded(cap, cap);
        try {
            EveAdminQuestionImport.checkDeclaredSizeBounded(cap + 1L, cap);
            fail("Expected ImportSizeLimitException for declared size cap + 1");
        } catch (EveAdminQuestionImport.ImportSizeLimitException expected) {
            // Expected
        }

        // Streaming read exact 2 MiB succeeds
        byte[] exact = new byte[cap];
        exact[0] = 'x';
        exact[cap - 1] = 'y';
        byte[] readExact = EveAdminQuestionImport.readStreamBounded(new ByteArrayInputStream(exact), cap);
        assertEquals(cap, readExact.length);

        // Streaming read 2 MiB + 1 rejected (zero silent truncation)
        byte[] over = new byte[cap + 1];
        try {
            EveAdminQuestionImport.readStreamBounded(new ByteArrayInputStream(over), cap);
            fail("Expected ImportSizeLimitException for stream cap + 1");
        } catch (EveAdminQuestionImport.ImportSizeLimitException expected) {
            assertEquals(cap, expected.maxBytes);
        }

        // Paste cap
        EveAdminQuestionImport.checkPasteSizeBounded("hello", 5);
        try {
            EveAdminQuestionImport.checkPasteSizeBounded("hello!", 5);
            fail("Expected ImportSizeLimitException for paste cap");
        } catch (EveAdminQuestionImport.ImportSizeLimitException expected) {
            // Expected
        }

        // 1,501 total questions rejected
        JSONArray overRowCap = new JSONArray();
        for (int i = 0; i < 1501; i++) {
            overRowCap.put(validQuestion(i));
        }
        EveAdminQuestionImport.StrictParseResult capRes = EveAdminQuestionImport.parseStrict(overRowCap.toString(), "ex-1");
        assertTrue(capRes.exceededRowCap);
        assertEquals(0, capRes.validQuestions.length());

        // Bounded preview & bounded error formatting (first 50 + total)
        String longText = new String(new char[5000]).replace('\0', 'a');
        String preview = EveAdminQuestionImport.buildBoundedPreview(longText, EveAdminQuestionImport.MAX_PREVIEW_CHARS);
        assertTrue(preview.length() < longText.length());
        assertTrue(preview.contains("truncated"));

        List<String> errs = new ArrayList<>();
        for (int i = 1; i <= 65; i++) errs.add("Row #" + i + ": err");
        String formatted = EveAdminQuestionImport.formatBoundedErrors(errs, 50);
        assertTrue(formatted.contains("Row #50"));
        assertFalse(formatted.contains("Row #51"));
        assertTrue(formatted.contains("+15 more; 65 total"));
    }

    @Test
    public void byteAwareChunkingAndSourceRowMappingWorkForHindiHeavyBatches() throws Exception {
        String hindiChunk = new String(new char[600]).replace('\0', 'अ'); // 1,800 UTF-8 bytes each
        JSONArray arr = new JSONArray();
        List<Integer> srcRows = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            JSONObject q = validQuestion(i);
            q.put("questionTextHi", hindiChunk);
            q.put("explanationHi", hindiChunk);
            arr.put(q);
            srcRows.add((i + 1) * 10);
        }

        // Small byte cap forces splitting well below count cap of 300
        List<EveAdminQuestionImport.ImportChunk> chunks =
                EveAdminQuestionImport.splitIntoByteAwareChunks("ex-1", arr, srcRows, 300, 12_000);
        assertTrue(chunks.size() >= 3);
        int total = 0;
        for (int i = 0; i < chunks.size(); i++) {
            EveAdminQuestionImport.ImportChunk c = chunks.get(i);
            assertEquals(i, c.chunkIndex);
            assertTrue(c.utf8Bytes <= 12_000);
            assertEquals(64, c.payloadSha256.length());
            assertEquals(c.questions.length(), c.sourceRows.size());
            total += c.questions.length();
        }
        assertEquals(12, total);
        assertEquals(Integer.valueOf(10), chunks.get(0).sourceRows.get(0));
        assertEquals(Integer.valueOf(120), chunks.get(chunks.size() - 1).sourceRows.get(chunks.get(chunks.size() - 1).sourceRows.size() - 1));
    }

    @Test
    public void frozenChunkPlan_persistsAndResumesWithStableBatchIdAndActorIsolation() throws Exception {
        File dbFile = new File(appContext.getCacheDir(), "eve_qimp_test_eve_cache4.db");
        if (dbFile.exists()) dbFile.delete();
        EveStorage storage = EveStorage.createIsolatedForTest(0, dbFile);
        try {
            JSONArray questions = new JSONArray();
            List<Integer> rows = new ArrayList<>();
            for (int i = 0; i < 650; i++) {
                questions.put(validQuestion(i));
                rows.add(i + 1);
            }
            List<EveAdminQuestionImport.ImportChunk> chunks =
                    EveAdminQuestionImport.splitIntoByteAwareChunks("ex-1", questions, rows, 300, EveAdminQuestionImport.MAX_CHUNK_UTF8_BYTES);
            assertEquals(3, chunks.size());

            String fp = EveAdminQuestionImport.sha256Hex("file-content-v1");
            List<Integer> skippedBankRows = Collections.singletonList(999);
            EveAdminQuestionImport.ImportPlan plan = EveAdminQuestionImport.resolveOrCreatePlan(
                    storage, 0, "actor-a", "ex-1", fp, 651, 0, 0, 1, skippedBankRows, chunks);
            assertNotNull(plan.batchId);
            assertEquals(3, plan.chunks.size());

            // Simulate chunk 0 confirmed and chunk 1 outcome unknown before app kill
            plan.chunks.get(0).state = EveAdminQuestionImport.CHUNK_CONFIRMED;
            plan.chunks.get(0).committedCount = 300;
            plan.chunks.get(1).state = EveAdminQuestionImport.CHUNK_UNKNOWN;
            assertTrue(EveAdminQuestionImport.savePlan(storage, plan));

            // Actor isolation: actor-b cannot observe actor-a's plan
            assertNull(EveAdminQuestionImport.loadPlan(storage, "actor-b", "ex-1", fp));
            assertNull(EveAdminQuestionImport.loadPlan(storage, "actor-a", "ex-2", fp));

            // Simulated reopen & same-file reselect: exact same batchId & chunk indexes preserved!
            EveAdminQuestionImport.ImportPlan resumed = EveAdminQuestionImport.resolveOrCreatePlan(
                    storage, 0, "actor-a", "ex-1", fp, 651, 0, 0, 1, skippedBankRows, chunks);
            assertEquals(plan.batchId, resumed.batchId);
            assertEquals(1, resumed.confirmedChunkCount());
            assertEquals(300, resumed.confirmedQuestionCount());
            assertEquals(EveAdminQuestionImport.CHUNK_CONFIRMED, resumed.chunks.get(0).state);
            assertEquals(EveAdminQuestionImport.CHUNK_UNKNOWN, resumed.chunks.get(1).state);
            assertEquals(EveAdminQuestionImport.CHUNK_PENDING, resumed.chunks.get(2).state);
            assertEquals(Collections.singletonList(999), resumed.skippedBankSourceRows);

            // Cleanup once complete
            assertTrue(EveAdminQuestionImport.deletePlan(storage, "actor-a", "ex-1", fp));
            assertNull(EveAdminQuestionImport.loadPlan(storage, "actor-a", "ex-1", fp));
        } finally {
            storage.close();
            if (dbFile.exists()) dbFile.delete();
        }
    }

    @Test
    public void repository_missingOrInvalidServerCountThrowsNeverFabricatesSuccess() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        EveBackendClient missingCountClient = new EveBackendClient(
                "https://eve-backend.anyqueairdrop.workers.dev",
                (method, url, token, body) -> {
                    calls.incrementAndGet();
                    return new EveBackendClient.HttpResponse(201, "{\"success\":true}");
                });
        EveAdminRepository badRepo = new EveAdminRepository(missingCountClient);
        JSONArray chunk = new JSONArray().put(validQuestion(1));
        try {
            badRepo.batchImportQuestionsChunk("tok", "ex-1", "batch-1", 0, chunk);
            fail("Expected BackendException INVALID_RESPONSE when count is missing");
        } catch (EveBackendClient.BackendException ex) {
            assertEquals(EveBackendClient.ErrorKind.INVALID_RESPONSE, ex.kind);
        }
        assertEquals(1, calls.get());

        // Valid replayed response parsed cleanly
        List<String> sentBodies = new ArrayList<>();
        EveBackendClient okClient = new EveBackendClient(
                "https://eve-backend.anyqueairdrop.workers.dev",
                (method, url, token, body) -> {
                    sentBodies.add(body != null ? body : "");
                    return new EveBackendClient.HttpResponse(201,
                            "{\"success\":true,\"count\":1,\"replayed\":true,\"examId\":\"ex-1\",\"batchId\":\"batch-1\",\"chunkIndex\":0}");
                });
        EveAdminRepository okRepo = new EveAdminRepository(okClient);
        EveAdminExamsRepository.BatchImportResult res =
                okRepo.batchImportQuestionsChunk("tok", "ex-1", "batch-1", 0, chunk);
        assertEquals(1, res.count);
        assertTrue(res.replayed);
        assertEquals("batch-1", res.batchId);
        assertEquals(0, res.chunkIndex);
        JSONObject sent = new JSONObject(sentBodies.get(0));
        assertEquals("ex-1", sent.getString("examId"));
        assertEquals("batch-1", sent.getString("batchId"));
        assertEquals(0, sent.getInt("chunkIndex"));
    }

    @Test
    public void sourceRowMappingAndDuplicateFilteringStayConsistent() {
        String csv = "questionText,optionA,optionB,optionC,optionD,correctAnswer\n"
                + "Bank Dupe,A1,B1,C1,D1,A\n"
                + "Fresh 1,A2,B2,C2,D2,B\n"
                + "Fresh 1,A2,B2,C2,D2,B\n"
                + "Invalid,Same,Same,C3,D3,A\n"
                + "Fresh 2,A4,B4,C4,D4,D\n";
        Set<String> bank = new HashSet<>();
        bank.add(EveAdminQuestionDialogs.normalizeQuestionStem("Bank Dupe"));
        EveAdminQuestionDialogs.BulkImportAnalysis a =
                EveAdminQuestionImport.analyzeWithDuplicates(csv, "ex-1", bank);
        assertEquals(2, a.uniqueValidQuestions.length());
        assertEquals(Integer.valueOf(3), a.uniqueSourceRows.get(0)); // Fresh 1 at CSV logical row 3
        assertEquals(Integer.valueOf(6), a.uniqueSourceRows.get(1)); // Fresh 2 at CSV logical row 6
        assertEquals(Collections.singletonList(2), a.skippedBankSourceRows); // Bank Dupe at CSV row 2
        assertEquals(1, a.inFileDuplicates.size());
        assertEquals(1, a.invalidRows.size());
        assertTrue(a.invalidRows.get(0).contains("#5"));
    }

    @Test
    public void crossLayerHashParityWrapperExamIdMixedRowsAndBackendByteOverhead() throws Exception {
        // Exact SHA-256 parity with backend computeCanonicalImportPayloadHash() including '/', '"', '\\', '\n', and Hindi
        JSONObject parityQ = new JSONObject();
        parityQ.put("questionText", "Speed 1/2 \"km/h\" \\ test\nline2");
        parityQ.put("optionA", "a/b");
        parityQ.put("optionB", "c/d");
        parityQ.put("optionC", "e/f");
        parityQ.put("optionD", "g/h");
        parityQ.put("correctAnswer", "C");
        parityQ.put("explanation", "See https://example.com/path");
        parityQ.put("topic", "Physics/Math");
        parityQ.put("isPyq", true);
        parityQ.put("pyqYear", 2024);
        parityQ.put("pyqPaper", "SSC 2024/25");
        parityQ.put("questionTextHi", "चाल 1/2 किमी/घंटा");
        parityQ.put("optionAHi", "क/ख");
        parityQ.put("optionBHi", "ग");
        parityQ.put("optionCHi", "घ");
        parityQ.put("optionDHi", "ङ");
        parityQ.put("explanationHi", "उत्तर: 1/2");
        assertEquals(
                "b4081eecddac751d82822d342cf487cea25e5d0a691d151f81577bc7def38055",
                EveAdminQuestionImport.computeChunkPayloadHash("exam-parity", new JSONArray().put(parityQ)));

        // Wrapper-level examId mismatch must be rejected
        String badWrapper = "{\"examId\":\"other-exam\",\"questions\":[{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"A\"}]}";
        EveAdminQuestionImport.StrictParseResult badWrapperRes = EveAdminQuestionImport.parseStrict(badWrapper, "target-exam");
        assertEquals(0, badWrapperRes.validQuestions.length());
        assertFalse(badWrapperRes.errors.isEmpty());

        // Mixed missing + present row examId with empty targetExamId rejected
        String mixedMissing = "["
                + "{\"questionText\":\"Q1\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"A\"},"
                + "{\"examId\":\"ex-1\",\"questionText\":\"Q2\",\"optionA\":\"A\",\"optionB\":\"B\",\"optionC\":\"C\",\"optionD\":\"D\",\"correctAnswer\":\"B\"}"
                + "]";
        EveAdminQuestionImport.StrictParseResult mixedRes = EveAdminQuestionImport.parseStrict(mixedMissing, "");
        assertEquals(1, mixedRes.validQuestions.length());
        assertEquals(1, mixedRes.errors.size());

        // Zero-alloc UTF-8 byte counter matches Devanagari (3 bytes/char) and emoji surrogate pair (4 bytes)
        assertEquals(6, EveAdminQuestionImport.countUtf8BytesBounded("अक", 100));
        assertEquals(4, EveAdminQuestionImport.countUtf8BytesBounded("\uD83D\uDE00", 100));

        // Chunk byte estimator reserves backend UUID id + topicId overhead
        JSONObject q = validQuestion(1);
        int rawBytes = q.toString().getBytes(StandardCharsets.UTF_8).length;
        List<EveAdminQuestionImport.ImportChunk> chunks = EveAdminQuestionImport.splitIntoByteAwareChunks(
                "ex-1", new JSONArray().put(q), Collections.singletonList(1), 300, 10_000);
        assertEquals(1, chunks.size());
        assertTrue("Expected backend overhead (>= 57 bytes) to be included", chunks.get(0).utf8Bytes >= rawBytes + 57);
    }
}
