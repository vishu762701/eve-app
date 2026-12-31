package org.telegram.ui.eve.admin;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure Java 8 strict bulk question import engine for Android Admin Control Center.
 * Handles bounded stream reading, strict UTF-8 decoding with single leading BOM stripping,
 * strict JSON & CSV parsing on an explicit field allowlist, source-row mapping preservation,
 * canonical SHA-256 hashing matching backend/src/services/questionImport.ts,
 * dual count+UTF-8-byte chunking, and lightweight frozen chunk-plan persistence in EveStorage.
 *
 * No UI/Context dependencies here so every rule is exhaustively JVM-testable.
 */
public final class EveAdminQuestionImport {

    public static final int MAX_IMPORT_BYTES = 2 * 1024 * 1024; // 2 MiB
    public static final int MAX_TOTAL_QUESTIONS = 1500;
    public static final int MAX_CHUNK_QUESTIONS = 300;
    public static final int MAX_CHUNK_UTF8_BYTES = 1_500_000; // safely below D1 2 MB string limit
    public static final int MAX_INLINE_ERRORS = 50;
    public static final int MAX_PREVIEW_CHARS = 4096;

    public static final int MAX_QUESTION_LEN = 2000;
    public static final int MAX_OPTION_LEN = 500;
    public static final int MAX_EXPLANATION_LEN = 3000;
    public static final int MAX_TOPIC_LEN = 120;
    public static final int MAX_PYQ_PAPER_LEN = 200;
    public static final int MAX_ID_LEN = 128;
    public static final int MIN_PYQ_YEAR = 1950;
    public static final int MAX_PYQ_YEAR = 2035;
    // Reserved overhead for backend-added fields when omitted client-side:
    // "id":"00000000-0000-4000-8000-000000000000", (44 bytes) + "topicId":"", (13 bytes)
    private static final int BACKEND_GENERATED_ID_OVERHEAD_BYTES = 44;
    private static final int BACKEND_DEFAULT_TOPIC_ID_OVERHEAD_BYTES = 13;

    public static final String PLAN_KEY_PREFIX = "eve_qimp_plan_v1_";
    public static final String CHUNK_PENDING = "pending";
    public static final String CHUNK_CONFIRMED = "confirmed";
    public static final String CHUNK_REPLAYED = "replayed";
    public static final String CHUNK_FAILED = "failed";
    public static final String CHUNK_UNKNOWN = "unknown";

    private static final String[] CANONICAL_CSV_HEADERS = new String[] {
            "questiontext",
            "optiona",
            "optionb",
            "optionc",
            "optiond",
            "correctanswer",
            "explanation",
            "topic",
            "ispyq",
            "pyqyear",
            "pyqpaper",
            "questiontexthi",
            "optionahi",
            "optionbhi",
            "optionchi",
            "optiondhi",
            "explanationhi"
    };

    private static final Set<String> ANSWER_ALIAS_EXACT_KEYS = new HashSet<>(Arrays.asList(
            "answer", "correct_answer", "correctOption", "correct_option", "ans"
    ));

    private static final Set<String> UNSUPPORTED_SCORING_KEYS = new HashSet<>(Arrays.asList(
            "marks", "positiveMarks", "positive_marks",
            "negativeMarks", "negative_marks", "negativeMarking", "negative_marking",
            "negativeMarkingValue", "negative_marking_value", "negativeMarkingText", "negative_marking_text",
            "scoring", "scoringOverride", "scoring_override", "scoreOverride", "score_override",
            "omrFifthOptionEnabled", "omr_fifth_option_enabled", "optionEBonus", "option_e_bonus", "penalty"
    ));

    private EveAdminQuestionImport() {
    }

    public static final class ImportSizeLimitException extends Exception {
        public final long observedBytes;
        public final int maxBytes;

        public ImportSizeLimitException(long observedBytes, int maxBytes, String message) {
            super(message);
            this.observedBytes = observedBytes;
            this.maxBytes = maxBytes;
        }
    }

    public static final class ImportChunk {
        public final int chunkIndex;
        public final JSONArray questions;
        public final List<Integer> sourceRows;
        public final int utf8Bytes;
        public final String payloadSha256;

        public ImportChunk(int chunkIndex, JSONArray questions, List<Integer> sourceRows, int utf8Bytes, String payloadSha256) {
            this.chunkIndex = chunkIndex;
            this.questions = questions != null ? questions : new JSONArray();
            this.sourceRows = sourceRows != null ? sourceRows : Collections.emptyList();
            this.utf8Bytes = utf8Bytes;
            this.payloadSha256 = payloadSha256 != null ? payloadSha256 : "";
        }
    }

    public static final class StrictParseResult {
        public final String format;
        public final int totalRows;
        public final JSONArray validQuestions;
        public final List<Integer> validSourceRows;
        public final List<String> errors;
        public final boolean exceededRowCap;

        public StrictParseResult(
                String format,
                int totalRows,
                JSONArray validQuestions,
                List<Integer> validSourceRows,
                List<String> errors,
                boolean exceededRowCap) {
            this.format = format != null ? format : "unknown";
            this.totalRows = totalRows;
            this.validQuestions = validQuestions != null ? validQuestions : new JSONArray();
            this.validSourceRows = validSourceRows != null ? validSourceRows : Collections.emptyList();
            this.errors = errors != null ? errors : Collections.emptyList();
            this.exceededRowCap = exceededRowCap;
        }
    }

    public static final class CsvLogicalRow {
        public final int sourceRow;
        public final List<String> columns;

        public CsvLogicalRow(int sourceRow, List<String> columns) {
            this.sourceRow = sourceRow;
            this.columns = columns;
        }
    }

    public static final class CsvParseOutput {
        public final List<CsvLogicalRow> rows;
        @Nullable public final String fatalError;

        public CsvParseOutput(List<CsvLogicalRow> rows, @Nullable String fatalError) {
            this.rows = rows != null ? rows : Collections.emptyList();
            this.fatalError = fatalError;
        }
    }

    public static final class ChunkPlanEntry {
        public final int index;
        public final int count;
        public final int utf8Bytes;
        public final String payloadSha256;
        public String state;
        public int committedCount;
        public String lastError;

        public ChunkPlanEntry(
                int index,
                int count,
                int utf8Bytes,
                String payloadSha256,
                String state,
                int committedCount,
                String lastError) {
            this.index = index;
            this.count = count;
            this.utf8Bytes = utf8Bytes;
            this.payloadSha256 = payloadSha256 != null ? payloadSha256 : "";
            this.state = state != null ? state : CHUNK_PENDING;
            this.committedCount = committedCount;
            this.lastError = lastError != null ? lastError : "";
        }

        public boolean isDone() {
            return CHUNK_CONFIRMED.equals(state) || CHUNK_REPLAYED.equals(state);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("index", index);
            obj.put("count", count);
            obj.put("utf8Bytes", utf8Bytes);
            obj.put("payloadSha256", payloadSha256);
            obj.put("state", state);
            obj.put("committedCount", committedCount);
            obj.put("lastError", lastError);
            return obj;
        }

        public static ChunkPlanEntry fromJson(JSONObject obj) {
            return new ChunkPlanEntry(
                    obj.optInt("index", 0),
                    obj.optInt("count", 0),
                    obj.optInt("utf8Bytes", 0),
                    obj.optString("payloadSha256", ""),
                    obj.optString("state", CHUNK_PENDING),
                    obj.optInt("committedCount", 0),
                    obj.optString("lastError", ""));
        }
    }

    /**
     * Lightweight frozen chunk plan persisted in EveStorage (zero raw question text stored).
     */
    public static final class ImportPlan {
        public final String batchId;
        public final int accountSlot;
        public final String actorUid;
        public final String examId;
        public final String sourceFingerprint;
        public final int totalParsed;
        public final int invalidCount;
        public final int inFileDuplicateCount;
        public final int bankDuplicateCount;
        public final List<Integer> skippedBankSourceRows;
        public final List<ChunkPlanEntry> chunks;
        public final long createdAtMs;
        public long updatedAtMs;

        public ImportPlan(
                String batchId,
                int accountSlot,
                String actorUid,
                String examId,
                String sourceFingerprint,
                int totalParsed,
                int invalidCount,
                int inFileDuplicateCount,
                int bankDuplicateCount,
                List<Integer> skippedBankSourceRows,
                List<ChunkPlanEntry> chunks,
                long createdAtMs,
                long updatedAtMs) {
            this.batchId = batchId;
            this.accountSlot = accountSlot;
            this.actorUid = actorUid;
            this.examId = examId;
            this.sourceFingerprint = sourceFingerprint;
            this.totalParsed = totalParsed;
            this.invalidCount = invalidCount;
            this.inFileDuplicateCount = inFileDuplicateCount;
            this.bankDuplicateCount = bankDuplicateCount;
            this.skippedBankSourceRows = skippedBankSourceRows != null ? skippedBankSourceRows : new ArrayList<>();
            this.chunks = chunks != null ? chunks : new ArrayList<>();
            this.createdAtMs = createdAtMs;
            this.updatedAtMs = updatedAtMs;
        }

        public boolean allConfirmed() {
            if (chunks.isEmpty()) return false;
            for (ChunkPlanEntry e : chunks) {
                if (!e.isDone()) return false;
            }
            return true;
        }

        public int confirmedChunkCount() {
            int n = 0;
            for (ChunkPlanEntry e : chunks) {
                if (e.isDone()) n++;
            }
            return n;
        }

        public int confirmedQuestionCount() {
            int n = 0;
            for (ChunkPlanEntry e : chunks) {
                if (CHUNK_CONFIRMED.equals(e.state)) n += e.committedCount;
            }
            return n;
        }

        public int replayedQuestionCount() {
            int n = 0;
            for (ChunkPlanEntry e : chunks) {
                if (CHUNK_REPLAYED.equals(e.state)) n += e.committedCount;
            }
            return n;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("batchId", batchId);
            obj.put("accountSlot", accountSlot);
            obj.put("actorUid", actorUid);
            obj.put("examId", examId);
            obj.put("sourceFingerprint", sourceFingerprint);
            obj.put("totalParsed", totalParsed);
            obj.put("invalidCount", invalidCount);
            obj.put("inFileDuplicateCount", inFileDuplicateCount);
            obj.put("bankDuplicateCount", bankDuplicateCount);
            JSONArray skipArr = new JSONArray();
            for (Integer sr : skippedBankSourceRows) {
                skipArr.put(sr);
            }
            obj.put("skippedBankSourceRows", skipArr);
            obj.put("createdAtMs", createdAtMs);
            obj.put("updatedAtMs", updatedAtMs);
            JSONArray arr = new JSONArray();
            for (ChunkPlanEntry entry : chunks) {
                arr.put(entry.toJson());
            }
            obj.put("chunks", arr);
            return obj;
        }

        @Nullable
        public static ImportPlan fromJson(@Nullable String raw) {
            if (raw == null || raw.trim().isEmpty()) return null;
            try {
                JSONObject obj = new JSONObject(raw);
                String batchId = obj.optString("batchId", "").trim();
                String actorUid = obj.optString("actorUid", "").trim();
                String examId = obj.optString("examId", "").trim();
                String fp = obj.optString("sourceFingerprint", "").trim();
                if (batchId.isEmpty() || actorUid.isEmpty() || examId.isEmpty() || fp.isEmpty()) {
                    return null;
                }
                JSONArray skipArr = obj.optJSONArray("skippedBankSourceRows");
                List<Integer> skippedRows = new ArrayList<>();
                if (skipArr != null) {
                    for (int i = 0; i < skipArr.length(); i++) {
                        skippedRows.add(skipArr.optInt(i, -1));
                    }
                }
                JSONArray arr = obj.optJSONArray("chunks");
                List<ChunkPlanEntry> list = new ArrayList<>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject cObj = arr.optJSONObject(i);
                        if (cObj != null) {
                            list.add(ChunkPlanEntry.fromJson(cObj));
                        }
                    }
                }
                return new ImportPlan(
                        batchId,
                        obj.optInt("accountSlot", 0),
                        actorUid,
                        examId,
                        fp,
                        obj.optInt("totalParsed", 0),
                        obj.optInt("invalidCount", 0),
                        obj.optInt("inFileDuplicateCount", 0),
                        obj.optInt("bankDuplicateCount", 0),
                        skippedRows,
                        list,
                        obj.optLong("createdAtMs", 0L),
                        obj.optLong("updatedAtMs", 0L));
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    public static void checkDeclaredSizeBounded(long declaredSizeBytes, int maxBytes) throws ImportSizeLimitException {
        if (declaredSizeBytes > maxBytes) {
            throw new ImportSizeLimitException(
                    declaredSizeBytes,
                    maxBytes,
                    "File size (" + declaredSizeBytes + " bytes) exceeds the 2 MiB limit.");
        }
    }

    /**
     * Zero-allocation UTF-8 byte counter that stops early once {@code maxBytes + 1} is exceeded.
     */
    public static int countUtf8BytesBounded(@NonNull String text, int maxBytes) {
        int len = text.length();
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch <= 0x7F) {
                bytes += 1;
            } else if (ch <= 0x7FF) {
                bytes += 2;
            } else if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
            if (bytes > maxBytes) {
                return bytes;
            }
        }
        return bytes;
    }

    public static void checkPasteSizeBounded(@Nullable String text, int maxBytes) throws ImportSizeLimitException {
        if (text == null) return;
        int bytes = countUtf8BytesBounded(text, maxBytes);
        if (bytes > maxBytes) {
            throw new ImportSizeLimitException(
                    bytes,
                    maxBytes,
                    "Pasted content exceeds the 2 MiB limit.");
        }
    }

    /**
     * Reads at most {@code maxBytes + 1} bytes from {@code inputStream}.
     * Rejects oversized inputs instead of silently truncating.
     */
    @NonNull
    public static byte[] readStreamBounded(@NonNull InputStream inputStream, int maxBytes)
            throws IOException, ImportSizeLimitException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(maxBytes, 16 * 1024));
        byte[] buf = new byte[8192];
        long total = 0L;
        int read;
        while ((read = inputStream.read(buf)) != -1) {
            if (read == 0) continue;
            total += read;
            if (total > maxBytes) {
                throw new ImportSizeLimitException(
                        total,
                        maxBytes,
                        "File exceeds the 2 MiB limit. Split it into smaller files.");
            }
            baos.write(buf, 0, read);
        }
        return baos.toByteArray();
    }

    /**
     * Strips at most a SINGLE leading UTF-8 BOM (0xEF 0xBB 0xBF).
     */
    @NonNull
    public static byte[] stripSingleLeadingUtf8Bom(@NonNull byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            return Arrays.copyOfRange(bytes, 3, bytes.length);
        }
        return bytes;
    }

    @NonNull
    public static String stripSingleLeadingUtf8Bom(@NonNull String text) {
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            return text.substring(1);
        }
        return text;
    }

    /**
     * Strictly decodes UTF-8 bytes (rejects malformed byte sequences) and strips a single leading BOM.
     */
    @NonNull
    public static String decodeStrictUtf8StripSingleBom(@NonNull byte[] rawBytes) throws CharacterCodingException {
        byte[] withoutBom = stripSingleLeadingUtf8Bom(rawBytes);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(withoutBom)).toString();
    }

    @NonNull
    public static String buildBoundedPreview(@Nullable String text, int maxChars) {
        if (text == null || text.isEmpty()) return "";
        if (text.length() <= maxChars) return text;
        return text.substring(0, maxChars)
                + "\n\n... [Preview truncated at " + maxChars + " chars of " + text.length() + " total]";
    }

    @NonNull
    public static String formatBoundedErrors(@Nullable List<String> errors, int maxDisplay) {
        if (errors == null || errors.isEmpty()) return "";
        int limit = Math.max(1, maxDisplay);
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(limit, errors.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append('\n');
            sb.append("- ").append(errors.get(i));
        }
        if (errors.size() > shown) {
            sb.append("\n... (+").append(errors.size() - shown).append(" more; ").append(errors.size()).append(" total)");
        }
        return sb.toString();
    }

    private static boolean hasInvalidControlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if ((ch < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') || ch == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether a row exactly matches the canonical supported CSV header prefix (6..17 columns).
     */
    public static boolean isExactCsvHeader(@Nullable List<String> row) {
        if (row == null || row.size() < 6 || row.size() > CANONICAL_CSV_HEADERS.length) {
            return false;
        }
        for (int i = 0; i < row.size(); i++) {
            String col = row.get(i);
            if (col == null) return false;
            String norm = col.trim().toLowerCase(Locale.US);
            if (i == 0) {
                norm = stripSingleLeadingUtf8Bom(norm);
            }
            if (!CANONICAL_CSV_HEADERS[i].equals(norm)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Strict RFC-4180 style CSV parser preserving quoted commas, escaped quotes (""),
     * embedded newlines, CRLF, and original 1-based logical row numbers.
     * Rejects unterminated quotes and unexpected characters after a closing quote.
     */
    @NonNull
    public static CsvParseOutput parseCsvStrict(@NonNull String input) {
        List<CsvLogicalRow> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean fieldWasQuoted = false;
        boolean afterClosingQuote = false;
        int logicalRow = 1;
        int rowStartLine = 1;

        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < input.length() && input.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                        afterClosingQuote = true;
                    }
                } else {
                    if (ch == '\r') {
                        field.append('\n');
                        if (i + 1 < input.length() && input.charAt(i + 1) == '\n') {
                            i++;
                        }
                        logicalRow++;
                    } else {
                        field.append(ch);
                        if (ch == '\n') {
                            logicalRow++;
                        }
                    }
                }
            } else if (afterClosingQuote) {
                if (ch == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    fieldWasQuoted = false;
                    afterClosingQuote = false;
                } else if (ch == '\n' || ch == '\r') {
                    if (ch == '\r' && i + 1 < input.length() && input.charAt(i + 1) == '\n') {
                        i++;
                    }
                    currentRow.add(field.toString());
                    field.setLength(0);
                    fieldWasQuoted = false;
                    afterClosingQuote = false;
                    if (hasAnyNonEmpty(currentRow)) {
                        rows.add(new CsvLogicalRow(rowStartLine, currentRow));
                    }
                    currentRow = new ArrayList<>();
                    logicalRow++;
                    rowStartLine = logicalRow;
                } else if (ch == ' ' || ch == '\t') {
                    // Allow trailing whitespace after closing quote.
                } else {
                    return new CsvParseOutput(rows, "CSV row #" + rowStartLine + ": unexpected character after closing quote.");
                }
            } else if (ch == '"') {
                if (field.length() == 0 && !fieldWasQuoted) {
                    inQuotes = true;
                    fieldWasQuoted = true;
                } else {
                    return new CsvParseOutput(rows, "CSV row #" + rowStartLine + ": unexpected quote inside unquoted field.");
                }
            } else if (ch == ',') {
                currentRow.add(field.toString());
                field.setLength(0);
                fieldWasQuoted = false;
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < input.length() && input.charAt(i + 1) == '\n') {
                    i++;
                }
                currentRow.add(field.toString());
                field.setLength(0);
                fieldWasQuoted = false;
                if (hasAnyNonEmpty(currentRow)) {
                    rows.add(new CsvLogicalRow(rowStartLine, currentRow));
                }
                currentRow = new ArrayList<>();
                logicalRow++;
                rowStartLine = logicalRow;
            } else {
                field.append(ch);
            }
        }

        if (inQuotes) {
            return new CsvParseOutput(rows, "CSV row #" + rowStartLine + ": unterminated quoted field.");
        }

        currentRow.add(field.toString());
        if (hasAnyNonEmpty(currentRow)) {
            rows.add(new CsvLogicalRow(rowStartLine, currentRow));
        }
        return new CsvParseOutput(rows, null);
    }

    private static boolean hasAnyNonEmpty(List<String> cols) {
        for (String c : cols) {
            if (c != null && !c.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCanonicalAnswer(String value) {
        return "A".equals(value) || "B".equals(value) || "C".equals(value) || "D".equals(value);
    }

    /**
     * Parses and strictly validates bulk JSON or CSV input on an explicit field allowlist.
     * Single leading UTF-8 BOM is stripped before format detection so BOM-prefixed JSON never mis-detects as CSV.
     */
    @NonNull
    public static StrictParseResult parseStrict(@Nullable String rawInput, @Nullable String targetExamId) {
        String cleanExamId = targetExamId != null ? targetExamId.trim() : "";
        String withoutBom = rawInput != null ? stripSingleLeadingUtf8Bom(rawInput) : "";
        String trimmed = withoutBom.trim();
        List<String> errors = new ArrayList<>();
        JSONArray out = new JSONArray();
        List<Integer> outRows = new ArrayList<>();

        if (trimmed.isEmpty()) {
            errors.add("Input is empty.");
            return new StrictParseResult("empty", 0, out, outRows, errors, false);
        }

        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            return parseJsonStrict(trimmed, cleanExamId);
        }

        return parseCsvQuestionsStrict(withoutBom, cleanExamId);
    }

    @NonNull
    private static StrictParseResult parseJsonStrict(String trimmed, String targetExamId) {
        List<String> errors = new ArrayList<>();
        JSONArray out = new JSONArray();
        List<Integer> outRows = new ArrayList<>();
        JSONArray arr;
        String resolvedExamId = targetExamId;
        try {
            if (trimmed.startsWith("[")) {
                arr = new JSONArray(trimmed);
            } else {
                JSONObject wrapper = new JSONObject(trimmed);
                // Enforce wrapper-level examId / exam_id consistency matching backend handleBulkQuestionImport.
                String wrapperExamId = "";
                if (wrapper.has("examId") && !wrapper.isNull("examId")) {
                    Object wv = wrapper.opt("examId");
                    if (!(wv instanceof String)) {
                        errors.add("JSON field 'examId' must be a string.");
                        return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                    }
                    wrapperExamId = ((String) wv).trim();
                    if (wrapperExamId.isEmpty() || wrapperExamId.length() > MAX_ID_LEN || hasInvalidControlChars(wrapperExamId)) {
                        errors.add("JSON field 'examId' is invalid.");
                        return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                    }
                }
                if (wrapper.has("exam_id") && !wrapper.isNull("exam_id")) {
                    Object wsv = wrapper.opt("exam_id");
                    if (!(wsv instanceof String)) {
                        errors.add("JSON field 'exam_id' must be a string.");
                        return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                    }
                    String snakeWrapperExam = ((String) wsv).trim();
                    if (snakeWrapperExam.isEmpty() || snakeWrapperExam.length() > MAX_ID_LEN || hasInvalidControlChars(snakeWrapperExam)) {
                        errors.add("JSON field 'exam_id' is invalid.");
                        return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                    }
                    if (!wrapperExamId.isEmpty() && !wrapperExamId.equals(snakeWrapperExam)) {
                        errors.add("Conflicting wrapper examId and exam_id values.");
                        return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                    }
                    if (wrapperExamId.isEmpty()) {
                        wrapperExamId = snakeWrapperExam;
                    }
                }
                if (!wrapperExamId.isEmpty()) {
                    if (!resolvedExamId.isEmpty() && !resolvedExamId.equals(wrapperExamId)) {
                        errors.add("Wrapper examId '" + wrapperExamId + "' does not match target exam '" + resolvedExamId + "'.");
                        return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                    }
                    resolvedExamId = wrapperExamId;
                }
                if (wrapper.has("questions") && !wrapper.isNull("questions")) {
                    Object qsObj = wrapper.get("questions");
                    if (!(qsObj instanceof JSONArray)) {
                        errors.add("JSON field 'questions' must be an array.");
                        return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                    }
                    arr = (JSONArray) qsObj;
                } else {
                    errors.add("Provide a JSON array of questions (or object with 'questions' array).");
                    return new StrictParseResult("JSON", 0, out, outRows, errors, false);
                }
            }
        } catch (JSONException ex) {
            errors.add("Invalid JSON: " + ex.getMessage());
            return new StrictParseResult("JSON", 0, out, outRows, errors, false);
        }

        if (arr.length() == 0) {
            errors.add("Questions array is empty.");
            return new StrictParseResult("JSON", 0, out, outRows, errors, false);
        }

        if (arr.length() > MAX_TOTAL_QUESTIONS) {
            errors.add("Input contains " + arr.length() + " questions; maximum allowed per import is " + MAX_TOTAL_QUESTIONS + ".");
            return new StrictParseResult("JSON", arr.length(), out, outRows, errors, true);
        }

        final boolean allowOmittedRowExamId = !resolvedExamId.isEmpty();
        Set<String> seenIds = new HashSet<>();
        boolean sawMissingExamId = false;

        for (int i = 0; i < arr.length(); i++) {
            int rowNum = i + 1;
            Object item = arr.opt(i);
            if (!(item instanceof JSONObject)) {
                errors.add("Row #" + rowNum + ": item is not a JSON object.");
                continue;
            }
            JSONObject q = (JSONObject) item;
            String err = validateAndNormalizeJsonRow(q, rowNum, resolvedExamId, allowOmittedRowExamId, sawMissingExamId, seenIds, out);
            if (err != null) {
                errors.add("Row #" + rowNum + ": " + err);
                continue;
            }
            JSONObject added = out.optJSONObject(out.length() - 1);
            if (added != null) {
                String addedExam = added.optString("examId", "");
                if (addedExam.isEmpty()) {
                    sawMissingExamId = true;
                } else if (resolvedExamId.isEmpty()) {
                    resolvedExamId = addedExam;
                }
            }
            outRows.add(rowNum);
        }

        return new StrictParseResult("JSON", arr.length(), out, outRows, errors, false);
    }

    @Nullable
    private static String validateAndNormalizeJsonRow(
            JSONObject q,
            int rowNum,
            String resolvedExamId,
            boolean allowOmittedRowExamId,
            boolean sawMissingExamId,
            Set<String> seenIds,
            JSONArray out) {
        // Reject nonempty optionE
        for (String eKey : new String[] { "optionE", "option_e" }) {
            if (q.has(eKey) && !q.isNull(eKey)) {
                Object ev = q.opt(eKey);
                if (!(ev instanceof String) || !((String) ev).trim().isEmpty()) {
                    return "optionE is not supported for 4-option question bank imports.";
                }
            }
        }
        // Reject unsupported scoring / negative-marking overrides
        for (String key : UNSUPPORTED_SCORING_KEYS) {
            if (q.has(key) && !q.isNull(key)) {
                return "unsupported per-question override '" + key + "'.";
            }
        }

        // Optional explicit legacy ID
        String explicitId = null;
        if (q.has("id") && !q.isNull("id")) {
            Object idVal = q.opt("id");
            if (!(idVal instanceof String)) return "id must be a string.";
            String idTrim = ((String) idVal).trim();
            if (idTrim.isEmpty()) return "id cannot be blank.";
            if (idTrim.length() > MAX_ID_LEN || hasInvalidControlChars(idTrim)) return "id is invalid or too long.";
            if (!seenIds.add(idTrim)) return "duplicate question id in input.";
            explicitId = idTrim;
        }

        // Exam ID check (single authoritative exam)
        String rowExamId = "";
        if (q.has("examId") && !q.isNull("examId")) {
            Object ev = q.opt("examId");
            if (!(ev instanceof String)) return "examId must be a string.";
            rowExamId = ((String) ev).trim();
            if (rowExamId.isEmpty() || rowExamId.length() > MAX_ID_LEN || hasInvalidControlChars(rowExamId)) {
                return "examId is invalid.";
            }
        }
        if (q.has("exam_id") && !q.isNull("exam_id")) {
            Object ev = q.opt("exam_id");
            if (!(ev instanceof String)) return "exam_id must be a string.";
            String snakeExamId = ((String) ev).trim();
            if (snakeExamId.isEmpty() || snakeExamId.length() > MAX_ID_LEN || hasInvalidControlChars(snakeExamId)) {
                return "exam_id is invalid.";
            }
            if (!rowExamId.isEmpty() && !rowExamId.equals(snakeExamId)) {
                return "conflicting examId and exam_id values.";
            }
            if (rowExamId.isEmpty()) rowExamId = snakeExamId;
        }
        String finalExamId = resolvedExamId;
        if (!rowExamId.isEmpty()) {
            if (finalExamId.isEmpty()) {
                if (sawMissingExamId) {
                    return "conflicting examId '" + rowExamId + "' with earlier row missing examId.";
                }
                finalExamId = rowExamId;
            } else if (!finalExamId.equals(rowExamId)) {
                return "conflicting examId '" + rowExamId + "' (expected '" + finalExamId + "').";
            }
        } else if (!finalExamId.isEmpty() && !allowOmittedRowExamId) {
            return "missing examId; entire batch must target '" + finalExamId + "'.";
        }

        // Required text fields
        String qText = readStrictString(q, "questionText", true, MAX_QUESTION_LEN);
        if (qText == null) return "questionText is required and must be a string (max " + MAX_QUESTION_LEN + " chars).";
        String optA = readStrictString(q, "optionA", true, MAX_OPTION_LEN);
        if (optA == null) return "optionA is required and must be a string (max " + MAX_OPTION_LEN + " chars).";
        String optB = readStrictString(q, "optionB", true, MAX_OPTION_LEN);
        if (optB == null) return "optionB is required and must be a string (max " + MAX_OPTION_LEN + " chars).";
        String optC = readStrictString(q, "optionC", true, MAX_OPTION_LEN);
        if (optC == null) return "optionC is required and must be a string (max " + MAX_OPTION_LEN + " chars).";
        String optD = readStrictString(q, "optionD", true, MAX_OPTION_LEN);
        if (optD == null) return "optionD is required and must be a string (max " + MAX_OPTION_LEN + " chars).";

        EveAdminQuestionDialogs.QuestionValidationErrors coreErrs =
                EveAdminQuestionDialogs.validateQuestionFields(qText, optA, optB, optC, optD, "A", "", "", false, "");
        if (!coreErrs.isValid()) {
            return coreErrs.firstSummary();
        }

        // Strict canonical correctAnswer (NO silent default to "A"!)
        if (!q.has("correctAnswer") || q.isNull("correctAnswer")) {
            return "correctAnswer is required and must be 'A', 'B', 'C', or 'D'.";
        }
        Object ansRaw = q.opt("correctAnswer");
        if (!(ansRaw instanceof String)) {
            return "correctAnswer must be a string ('A', 'B', 'C', or 'D').";
        }
        String ans = ((String) ansRaw).trim();
        if (!isCanonicalAnswer(ans)) {
            return "correctAnswer must be exactly 'A', 'B', 'C', or 'D'.";
        }

        // Reject conflicting or invalid answer aliases
        for (String aliasKey : ANSWER_ALIAS_EXACT_KEYS) {
            if (q.has(aliasKey)) {
                if (q.isNull(aliasKey)) {
                    return "conflicting or null answer alias '" + aliasKey + "'.";
                }
                Object av = q.opt(aliasKey);
                if (!(av instanceof String)) {
                    return "invalid non-string answer alias '" + aliasKey + "'.";
                }
                String avTrim = ((String) av).trim();
                if (!isCanonicalAnswer(avTrim)) {
                    return "invalid answer alias '" + aliasKey + "'; expected 'A', 'B', 'C', or 'D'.";
                }
                if (!avTrim.equals(ans)) {
                    return "conflicting answer alias '" + aliasKey + "' disagrees with correctAnswer.";
                }
            }
        }

        // Optional string fields
        String explanation = readStrictString(q, "explanation", false, MAX_EXPLANATION_LEN);
        if (explanation == null) return "explanation must be a string (max " + MAX_EXPLANATION_LEN + " chars).";
        String topic = readStrictString(q, "topic", false, MAX_TOPIC_LEN);
        if (topic == null) return "topic must be a string (max " + MAX_TOPIC_LEN + " chars).";
        String topicId = readStrictString(q, "topicId", false, MAX_ID_LEN);
        if (topicId == null) return "topicId must be a string (max " + MAX_ID_LEN + " chars).";

        // Strict isPyq boolean only (never coerce "false" to true)
        boolean isPyq = false;
        if (q.has("isPyq") && !q.isNull("isPyq")) {
            Object pyqRaw = q.opt("isPyq");
            if (!(pyqRaw instanceof Boolean)) {
                return "isPyq must be an explicit boolean (true or false).";
            }
            isPyq = (Boolean) pyqRaw;
        }

        int pyqYear = 0;
        if (q.has("pyqYear") && !q.isNull("pyqYear")) {
            Object yrRaw = q.opt("pyqYear");
            if (!(yrRaw instanceof Integer) && !(yrRaw instanceof Long)) {
                return "pyqYear must be an integer.";
            }
            long yrLong = ((Number) yrRaw).longValue();
            if (yrLong == 0L) {
                pyqYear = 0;
            } else if (!isPyq) {
                return "pyqYear can only be set when isPyq is true.";
            } else if (yrLong < MIN_PYQ_YEAR || yrLong > MAX_PYQ_YEAR) {
                return "pyqYear must be between " + MIN_PYQ_YEAR + " and " + MAX_PYQ_YEAR + ".";
            } else {
                pyqYear = (int) yrLong;
            }
        }

        String rawPyqPaper = readStrictString(q, "pyqPaper", false, MAX_PYQ_PAPER_LEN);
        if (rawPyqPaper == null) return "pyqPaper must be a string (max " + MAX_PYQ_PAPER_LEN + " chars).";
        String pyqPaper = isPyq ? rawPyqPaper : "";

        // Bilingual Hindi fields with equivalent bounds
        String qHi = readStrictString(q, "questionTextHi", false, MAX_QUESTION_LEN);
        if (qHi == null) return "questionTextHi must be a string (max " + MAX_QUESTION_LEN + " chars).";
        String aHi = readStrictString(q, "optionAHi", false, MAX_OPTION_LEN);
        if (aHi == null) return "optionAHi must be a string (max " + MAX_OPTION_LEN + " chars).";
        String bHi = readStrictString(q, "optionBHi", false, MAX_OPTION_LEN);
        if (bHi == null) return "optionBHi must be a string (max " + MAX_OPTION_LEN + " chars).";
        String cHi = readStrictString(q, "optionCHi", false, MAX_OPTION_LEN);
        if (cHi == null) return "optionCHi must be a string (max " + MAX_OPTION_LEN + " chars).";
        String dHi = readStrictString(q, "optionDHi", false, MAX_OPTION_LEN);
        if (dHi == null) return "optionDHi must be a string (max " + MAX_OPTION_LEN + " chars).";
        String expHi = readStrictString(q, "explanationHi", false, MAX_EXPLANATION_LEN);
        if (expHi == null) return "explanationHi must be a string (max " + MAX_EXPLANATION_LEN + " chars).";

        // Build clean allowlisted JSON object (zero raw copy leakage)
        try {
            JSONObject clean = buildCanonicalQuestionObject(
                    explicitId, finalExamId, qText, optA, optB, optC, optD, ans,
                    explanation, topic, topicId, isPyq, pyqYear, pyqPaper,
                    qHi, aHi, bHi, cHi, dHi, expHi);
            out.put(clean);
            return null;
        } catch (JSONException ex) {
            return "failed to serialize normalized question.";
        }
    }

    @Nullable
    private static String readStrictString(JSONObject obj, String key, boolean required, int maxLen) {
        if (!obj.has(key) || obj.isNull(key)) {
            return required ? null : "";
        }
        Object raw = obj.opt(key);
        if (!(raw instanceof String)) {
            return null;
        }
        String trimmed = ((String) raw).trim();
        if (required && trimmed.isEmpty()) return null;
        if (trimmed.length() > maxLen) return null;
        if (hasInvalidControlChars(trimmed)) return null;
        return trimmed;
    }

    @NonNull
    private static StrictParseResult parseCsvQuestionsStrict(String input, String targetExamId) {
        List<String> errors = new ArrayList<>();
        JSONArray out = new JSONArray();
        List<Integer> outRows = new ArrayList<>();

        CsvParseOutput parsed = parseCsvStrict(input);
        if (parsed.fatalError != null) {
            errors.add(parsed.fatalError);
            return new StrictParseResult("CSV", parsed.rows.size(), out, outRows, errors, false);
        }
        if (parsed.rows.isEmpty()) {
            errors.add("No CSV rows found.");
            return new StrictParseResult("CSV", 0, out, outRows, errors, false);
        }

        int startIdx = 0;
        int expectedCols = -1;
        if (isExactCsvHeader(parsed.rows.get(0).columns)) {
            startIdx = 1;
            expectedCols = parsed.rows.get(0).columns.size();
        }

        int dataRowCount = parsed.rows.size() - startIdx;
        if (dataRowCount <= 0) {
            errors.add("CSV contains a header row but no question rows.");
            return new StrictParseResult("CSV", 0, out, outRows, errors, false);
        }
        if (dataRowCount > MAX_TOTAL_QUESTIONS) {
            errors.add("CSV contains " + dataRowCount + " questions; maximum allowed per import is " + MAX_TOTAL_QUESTIONS + ".");
            return new StrictParseResult("CSV", dataRowCount, out, outRows, errors, true);
        }

        for (int r = startIdx; r < parsed.rows.size(); r++) {
            CsvLogicalRow row = parsed.rows.get(r);
            List<String> cols = row.columns;
            int displayRow = row.sourceRow;
            if (cols.size() < 6) {
                errors.add("CSV row #" + displayRow + ": expected at least 6 columns (question, A, B, C, D, answer).");
                continue;
            }
            if (cols.size() > CANONICAL_CSV_HEADERS.length) {
                errors.add("CSV row #" + displayRow + ": too many columns (" + cols.size() + "); max supported is " + CANONICAL_CSV_HEADERS.length + ".");
                continue;
            }
            if (expectedCols > 0 && cols.size() > expectedCols) {
                errors.add("CSV row #" + displayRow + ": row has " + cols.size() + " columns but header declared " + expectedCols + ".");
                continue;
            }

            String qText = cols.get(0).trim();
            String optA = cols.get(1).trim();
            String optB = cols.get(2).trim();
            String optC = cols.get(3).trim();
            String optD = cols.get(4).trim();
            String ans = cols.get(5).trim();
            String explanation = cols.size() > 6 ? cols.get(6).trim() : "";
            String topic = cols.size() > 7 ? cols.get(7).trim() : "";
            String isPyqRaw = cols.size() > 8 ? cols.get(8).trim().toLowerCase(Locale.US) : "";
            String pyqYearRaw = cols.size() > 9 ? cols.get(9).trim() : "";
            String pyqPaper = cols.size() > 10 ? cols.get(10).trim() : "";
            String qHi = cols.size() > 11 ? cols.get(11).trim() : "";
            String aHi = cols.size() > 12 ? cols.get(12).trim() : "";
            String bHi = cols.size() > 13 ? cols.get(13).trim() : "";
            String cHi = cols.size() > 14 ? cols.get(14).trim() : "";
            String dHi = cols.size() > 15 ? cols.get(15).trim() : "";
            String expHi = cols.size() > 16 ? cols.get(16).trim() : "";

            if (!isCanonicalAnswer(ans)) {
                errors.add("CSV row #" + displayRow + ": correctAnswer must be exactly 'A', 'B', 'C', or 'D'.");
                continue;
            }

            boolean isPyq;
            if (isPyqRaw.isEmpty() || "false".equals(isPyqRaw) || "0".equals(isPyqRaw) || "no".equals(isPyqRaw)) {
                isPyq = false;
            } else if ("true".equals(isPyqRaw) || "1".equals(isPyqRaw) || "yes".equals(isPyqRaw)) {
                isPyq = true;
            } else {
                errors.add("CSV row #" + displayRow + ": invalid isPyq value '" + isPyqRaw + "'.");
                continue;
            }

            int pyqYear = 0;
            if (!pyqYearRaw.isEmpty()) {
                try {
                    pyqYear = Integer.parseInt(pyqYearRaw);
                } catch (NumberFormatException ex) {
                    errors.add("CSV row #" + displayRow + ": pyqYear must be an integer.");
                    continue;
                }
                if (pyqYear != 0 && !isPyq) {
                    errors.add("CSV row #" + displayRow + ": pyqYear can only be set when isPyq is true.");
                    continue;
                }
            }

            EveAdminQuestionDialogs.QuestionValidationErrors val =
                    EveAdminQuestionDialogs.validateQuestionFields(
                            qText, optA, optB, optC, optD, ans, topic, explanation, isPyq,
                            (isPyq && pyqYear != 0) ? String.valueOf(pyqYear) : "");
            if (!val.isValid()) {
                errors.add("CSV row #" + displayRow + ": " + val.firstSummary());
                continue;
            }

            if (pyqPaper.length() > MAX_PYQ_PAPER_LEN) {
                errors.add("CSV row #" + displayRow + ": pyqPaper cannot exceed " + MAX_PYQ_PAPER_LEN + " characters.");
                continue;
            }
            if (qHi.length() > MAX_QUESTION_LEN || aHi.length() > MAX_OPTION_LEN || bHi.length() > MAX_OPTION_LEN
                    || cHi.length() > MAX_OPTION_LEN || dHi.length() > MAX_OPTION_LEN || expHi.length() > MAX_EXPLANATION_LEN) {
                errors.add("CSV row #" + displayRow + ": Hindi field exceeds maximum length.");
                continue;
            }
            if (hasInvalidControlChars(qText) || hasInvalidControlChars(optA) || hasInvalidControlChars(optB)
                    || hasInvalidControlChars(optC) || hasInvalidControlChars(optD) || hasInvalidControlChars(explanation)
                    || hasInvalidControlChars(topic) || hasInvalidControlChars(pyqPaper)
                    || hasInvalidControlChars(qHi) || hasInvalidControlChars(aHi) || hasInvalidControlChars(bHi)
                    || hasInvalidControlChars(cHi) || hasInvalidControlChars(dHi) || hasInvalidControlChars(expHi)) {
                errors.add("CSV row #" + displayRow + ": contains invalid control characters.");
                continue;
            }

            try {
                JSONObject obj = buildCanonicalQuestionObject(
                        null, targetExamId, qText, optA, optB, optC, optD, ans,
                        explanation, topic, "", isPyq, isPyq ? pyqYear : 0, isPyq ? pyqPaper : "",
                        qHi, aHi, bHi, cHi, dHi, expHi);
                out.put(obj);
                outRows.add(displayRow);
            } catch (JSONException ignored) {
                errors.add("CSV row #" + displayRow + ": failed to serialize question.");
            }
        }

        return new StrictParseResult("CSV", dataRowCount, out, outRows, errors, false);
    }

    private static JSONObject buildCanonicalQuestionObject(
            @Nullable String explicitId,
            String examId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic,
            String topicId,
            boolean isPyq,
            int pyqYear,
            String pyqPaper,
            String questionTextHi,
            String optionAHi,
            String optionBHi,
            String optionCHi,
            String optionDHi,
            String explanationHi) throws JSONException {
        JSONObject obj = new JSONObject();
        if (explicitId != null && !explicitId.isEmpty()) {
            obj.put("id", explicitId);
        }
        obj.put("examId", examId != null ? examId : "");
        obj.put("questionText", questionText);
        obj.put("optionA", optionA);
        obj.put("optionB", optionB);
        obj.put("optionC", optionC);
        obj.put("optionD", optionD);
        obj.put("correctAnswer", correctAnswer);
        obj.put("explanation", explanation);
        obj.put("topic", topic);
        if (topicId != null && !topicId.isEmpty()) {
            obj.put("topicId", topicId);
        }
        obj.put("isPyq", isPyq);
        obj.put("pyqYear", isPyq ? pyqYear : 0);
        obj.put("pyqPaper", isPyq ? pyqPaper : "");
        obj.put("questionTextHi", questionTextHi);
        obj.put("optionAHi", optionAHi);
        obj.put("optionBHi", optionBHi);
        obj.put("optionCHi", optionCHi);
        obj.put("optionDHi", optionDHi);
        obj.put("explanationHi", explanationHi);
        return obj;
    }

    @NonNull
    public static EveAdminQuestionDialogs.BulkImportAnalysis analyzeWithDuplicates(
            @Nullable String rawInput,
            @Nullable String examId,
            @Nullable Set<String> existingNormalizedStems) {
        return analyzeWithDuplicatesInternal(rawInput, examId, existingNormalizedStems, null);
    }

    /**
     * Reconstructs a frozen chunk plan's analysis without re-running bank dedup
     * by excluding the exact source row numbers that were skipped when the plan was frozen.
     */
    @NonNull
    public static EveAdminQuestionDialogs.BulkImportAnalysis analyzeForFrozenPlan(
            @Nullable String rawInput,
            @Nullable String examId,
            @Nullable Set<Integer> frozenSkippedBankSourceRows) {
        return analyzeWithDuplicatesInternal(
                rawInput,
                examId,
                Collections.emptySet(),
                frozenSkippedBankSourceRows != null ? frozenSkippedBankSourceRows : Collections.emptySet());
    }

    @NonNull
    private static EveAdminQuestionDialogs.BulkImportAnalysis analyzeWithDuplicatesInternal(
            @Nullable String rawInput,
            @Nullable String examId,
            @Nullable Set<String> existingNormalizedStems,
            @Nullable Set<Integer> frozenSkippedBankRows) {
        StrictParseResult parsed = parseStrict(rawInput, examId);
        Set<String> bankSet = existingNormalizedStems != null ? existingNormalizedStems : Collections.emptySet();
        Set<String> inFileSet = new HashSet<>();
        JSONArray uniqueOut = new JSONArray();
        List<Integer> uniqueSourceRows = new ArrayList<>();
        List<String> inFileDupes = new ArrayList<>();
        List<String> existingDupes = new ArrayList<>();
        List<Integer> skippedBankSourceRows = new ArrayList<>();

        for (int i = 0; i < parsed.validQuestions.length(); i++) {
            JSONObject obj = parsed.validQuestions.optJSONObject(i);
            if (obj == null) continue;
            int rowNum = i < parsed.validSourceRows.size() ? parsed.validSourceRows.get(i) : (i + 1);
            String qText = obj.optString("questionText", "");
            String norm = EveAdminQuestionDialogs.normalizeQuestionStem(qText);
            if (norm.isEmpty()) continue;
            String preview = qText.length() > 48 ? qText.substring(0, 48) + "..." : qText;
            if (inFileSet.contains(norm)) {
                inFileDupes.add("Row #" + rowNum + " duplicate in input: " + preview);
                continue;
            }
            if ((frozenSkippedBankRows != null && frozenSkippedBankRows.contains(rowNum))
                    || (frozenSkippedBankRows == null && bankSet.contains(norm))) {
                existingDupes.add("Row #" + rowNum + " already exists in exam bank: " + preview);
                skippedBankSourceRows.add(rowNum);
                continue;
            }
            inFileSet.add(norm);
            uniqueOut.put(obj);
            uniqueSourceRows.add(rowNum);
        }

        return new EveAdminQuestionDialogs.BulkImportAnalysis(
                parsed.format,
                parsed.totalRows,
                uniqueOut,
                uniqueSourceRows,
                parsed.errors,
                inFileDupes,
                existingDupes,
                skippedBankSourceRows,
                parsed.exceededRowCap);
    }

    /**
     * JS {@code JSON.stringify()}-compatible string encoder.
     * Critically avoids escaping {@code /} as {@code \/} (which Android's org.json.JSONStringer does),
     * ensuring byte-for-byte SHA-256 parity with backend {@code computeCanonicalImportPayloadHash()}.
     */
    private static void appendJsonString(@NonNull StringBuilder sb, @NonNull String value) {
        sb.append('"');
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (ch < 0x20) {
                        sb.append("\\u00");
                        char hi = Character.forDigit((ch >> 4) & 0xF, 16);
                        char lo = Character.forDigit(ch & 0xF, 16);
                        sb.append(hi).append(lo);
                    } else {
                        sb.append(ch);
                    }
                    break;
            }
        }
        sb.append('"');
    }

    /**
     * Computes SHA-256 hex digest matching backend computeCanonicalImportPayloadHash().
     */
    @NonNull
    public static String computeChunkPayloadHash(@NonNull String examId, @NonNull JSONArray questions) {
        StringBuilder sb = new StringBuilder(Math.max(128, questions.length() * 192));
        sb.append('[');
        appendJsonString(sb, examId);
        sb.append(",[");
        boolean firstRow = true;
        for (int i = 0; i < questions.length(); i++) {
            JSONObject q = questions.optJSONObject(i);
            if (q == null) continue;
            if (!firstRow) sb.append(',');
            firstRow = false;
            boolean isPyq = q.optBoolean("isPyq", false);
            String explicitId = q.has("id") && !q.isNull("id") ? q.optString("id", "").trim() : "";
            sb.append('[');
            if (explicitId.isEmpty()) {
                sb.append("null");
            } else {
                appendJsonString(sb, explicitId);
            }
            sb.append(','); appendJsonString(sb, examId);
            sb.append(','); appendJsonString(sb, q.optString("questionText", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionA", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionB", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionC", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionD", ""));
            sb.append(','); appendJsonString(sb, q.optString("correctAnswer", ""));
            sb.append(','); appendJsonString(sb, q.optString("explanation", ""));
            sb.append(','); appendJsonString(sb, q.optString("topic", ""));
            sb.append(','); appendJsonString(sb, q.optString("topicId", ""));
            sb.append(',').append(isPyq ? '1' : '0');
            sb.append(',').append(isPyq ? q.optInt("pyqYear", 0) : 0);
            sb.append(','); appendJsonString(sb, isPyq ? q.optString("pyqPaper", "") : "");
            sb.append(','); appendJsonString(sb, q.optString("questionTextHi", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionAHi", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionBHi", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionCHi", ""));
            sb.append(','); appendJsonString(sb, q.optString("optionDHi", ""));
            sb.append(','); appendJsonString(sb, q.optString("explanationHi", ""));
            sb.append(']');
        }
        sb.append("]]");
        return sha256Hex(sb.toString());
    }

    /**
     * Estimates the exact normalized backend SQL bind UTF-8 byte length for a single question,
     * including backend-generated {@code id} UUID and always-present {@code topicId} key overhead.
     */
    private static int estimateBackendRecordUtf8Bytes(@NonNull String cleanExam, @NonNull JSONObject q) {
        StringBuilder sb = new StringBuilder(256);
        boolean isPyq = q.optBoolean("isPyq", false);
        String explicitId = q.has("id") && !q.isNull("id") ? q.optString("id", "").trim() : "";
        String topicId = q.optString("topicId", "");
        String rowExam = cleanExam.isEmpty() ? q.optString("examId", "") : cleanExam;
        sb.append('{');
        int overhead = 0;
        if (explicitId.isEmpty()) {
            overhead += BACKEND_GENERATED_ID_OVERHEAD_BYTES;
        } else {
            sb.append("\"id\":"); appendJsonString(sb, explicitId); sb.append(',');
        }
        sb.append("\"examId\":"); appendJsonString(sb, rowExam);
        sb.append(",\"questionText\":"); appendJsonString(sb, q.optString("questionText", ""));
        sb.append(",\"optionA\":"); appendJsonString(sb, q.optString("optionA", ""));
        sb.append(",\"optionB\":"); appendJsonString(sb, q.optString("optionB", ""));
        sb.append(",\"optionC\":"); appendJsonString(sb, q.optString("optionC", ""));
        sb.append(",\"optionD\":"); appendJsonString(sb, q.optString("optionD", ""));
        sb.append(",\"correctAnswer\":"); appendJsonString(sb, q.optString("correctAnswer", ""));
        sb.append(",\"explanation\":"); appendJsonString(sb, q.optString("explanation", ""));
        sb.append(",\"topic\":"); appendJsonString(sb, q.optString("topic", ""));
        if (topicId.isEmpty()) {
            overhead += BACKEND_DEFAULT_TOPIC_ID_OVERHEAD_BYTES;
        } else {
            sb.append(",\"topicId\":"); appendJsonString(sb, topicId);
        }
        sb.append(",\"isPyq\":").append(isPyq ? '1' : '0');
        sb.append(",\"pyqYear\":").append(isPyq ? q.optInt("pyqYear", 0) : 0);
        sb.append(",\"pyqPaper\":"); appendJsonString(sb, isPyq ? q.optString("pyqPaper", "") : "");
        sb.append(",\"questionTextHi\":"); appendJsonString(sb, q.optString("questionTextHi", ""));
        sb.append(",\"optionAHi\":"); appendJsonString(sb, q.optString("optionAHi", ""));
        sb.append(",\"optionBHi\":"); appendJsonString(sb, q.optString("optionBHi", ""));
        sb.append(",\"optionCHi\":"); appendJsonString(sb, q.optString("optionCHi", ""));
        sb.append(",\"optionDHi\":"); appendJsonString(sb, q.optString("optionDHi", ""));
        sb.append(",\"explanationHi\":"); appendJsonString(sb, q.optString("explanationHi", ""));
        sb.append('}');
        return countUtf8BytesBounded(sb.toString(), Integer.MAX_VALUE - overhead) + overhead;
    }

    @NonNull
    public static String sha256Hex(@NonNull String input) {
        return sha256Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    @NonNull
    public static String sha256Hex(@NonNull byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                int v = b & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Splits questions dynamically by BOTH count cap AND serialized UTF-8 byte cap
     * so byte-heavy Hindi batches never exceed Cloudflare D1's 2,000,000-byte string limit.
     */
    @NonNull
    public static List<ImportChunk> splitIntoByteAwareChunks(
            @Nullable String examId,
            @Nullable JSONArray questions,
            @Nullable List<Integer> sourceRows,
            int maxCount,
            int maxUtf8Bytes) {
        List<ImportChunk> chunks = new ArrayList<>();
        if (questions == null || questions.length() == 0) {
            return chunks;
        }
        String cleanExam = examId != null ? examId.trim() : "";
        int countCap = Math.max(1, Math.min(MAX_CHUNK_QUESTIONS, maxCount));
        int byteCap = Math.max(512, Math.min(MAX_CHUNK_UTF8_BYTES, maxUtf8Bytes));

        JSONArray current = new JSONArray();
        List<Integer> currentRows = new ArrayList<>();
        int currentBytes = 2; // "[]"

        for (int i = 0; i < questions.length(); i++) {
            JSONObject obj = questions.optJSONObject(i);
            if (obj == null) continue;
            int rowNum = (sourceRows != null && i < sourceRows.size()) ? sourceRows.get(i) : (i + 1);
            int itemBytes = estimateBackendRecordUtf8Bytes(cleanExam, obj);
            if (itemBytes + 2 > byteCap) {
                throw new IllegalArgumentException(
                        "Row #" + rowNum + " exceeds maximum chunk byte cap (" + byteCap + " bytes).");
            }
            int deltaBytes = itemBytes + (current.length() > 0 ? 1 : 0);
            if (current.length() > 0 && (current.length() >= countCap || currentBytes + deltaBytes > byteCap)) {
                int idx = chunks.size();
                chunks.add(new ImportChunk(idx, current, currentRows, currentBytes, computeChunkPayloadHash(cleanExam, current)));
                current = new JSONArray();
                currentRows = new ArrayList<>();
                currentBytes = 2;
                deltaBytes = itemBytes;
            }
            current.put(obj);
            currentRows.add(rowNum);
            currentBytes += deltaBytes;
        }

        if (current.length() > 0) {
            int idx = chunks.size();
            chunks.add(new ImportChunk(idx, current, currentRows, currentBytes, computeChunkPayloadHash(cleanExam, current)));
        }
        return chunks;
    }

    @NonNull
    public static String buildPlanStorageKey(@NonNull String actorUid, @NonNull String examId, @NonNull String sourceFingerprint) {
        return PLAN_KEY_PREFIX + sha256Hex(actorUid.trim() + "\0" + examId.trim() + "\0" + sourceFingerprint.trim()).substring(0, 32);
    }

    @Nullable
    public static ImportPlan loadPlan(
            @Nullable EveStorage storage,
            @NonNull String actorUid,
            @NonNull String examId,
            @NonNull String sourceFingerprint) {
        if (storage == null || actorUid.trim().isEmpty() || examId.trim().isEmpty() || sourceFingerprint.trim().isEmpty()) {
            return null;
        }
        String key = buildPlanStorageKey(actorUid, examId, sourceFingerprint);
        ImportPlan plan = ImportPlan.fromJson(storage.loadKvCache(key));
        if (plan == null) return null;
        if (!actorUid.trim().equals(plan.actorUid)
                || !examId.trim().equals(plan.examId)
                || !sourceFingerprint.trim().equals(plan.sourceFingerprint)) {
            return null;
        }
        return plan;
    }

    public static boolean savePlan(@Nullable EveStorage storage, @NonNull ImportPlan plan) {
        if (storage == null) return false;
        try {
            plan.updatedAtMs = System.currentTimeMillis();
            String key = buildPlanStorageKey(plan.actorUid, plan.examId, plan.sourceFingerprint);
            // userScoped=false because actorUid is explicitly bound in key and envelope;
            // account switches will never expose another actor's plan.
            return storage.saveKvCacheChecked(key, plan.toJson().toString(), false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean deletePlan(
            @Nullable EveStorage storage,
            @NonNull String actorUid,
            @NonNull String examId,
            @NonNull String sourceFingerprint) {
        if (storage == null || actorUid.trim().isEmpty() || examId.trim().isEmpty() || sourceFingerprint.trim().isEmpty()) {
            return false;
        }
        String key = buildPlanStorageKey(actorUid, examId, sourceFingerprint);
        return storage.deleteKvCacheChecked(key);
    }

    @NonNull
    public static ImportPlan createFrozenPlan(
            int accountSlot,
            @NonNull String actorUid,
            @NonNull String examId,
            @NonNull String sourceFingerprint,
            int totalParsed,
            int invalidCount,
            int inFileDuplicateCount,
            int bankDuplicateCount,
            @Nullable List<Integer> skippedBankSourceRows,
            @NonNull List<ImportChunk> chunks) {
        long now = System.currentTimeMillis();
        String batchId = "imp_" + now + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        List<ChunkPlanEntry> entries = new ArrayList<>(chunks.size());
        for (ImportChunk chunk : chunks) {
            entries.add(new ChunkPlanEntry(
                    chunk.chunkIndex,
                    chunk.questions.length(),
                    chunk.utf8Bytes,
                    chunk.payloadSha256,
                    CHUNK_PENDING,
                    0,
                    ""));
        }
        return new ImportPlan(
                batchId,
                accountSlot,
                actorUid.trim(),
                examId.trim(),
                sourceFingerprint.trim(),
                totalParsed,
                invalidCount,
                inFileDuplicateCount,
                bankDuplicateCount,
                skippedBankSourceRows != null ? new ArrayList<>(skippedBankSourceRows) : new ArrayList<>(),
                entries,
                now,
                now);
    }

    /**
     * Checks whether a list of freshly chunked items matches a previously frozen plan's
     * chunk count and canonical payload hashes so resume never shifts chunk indices.
     */
    public static boolean doesPlanMatchChunks(@Nullable ImportPlan plan, @NonNull List<ImportChunk> chunks) {
        if (plan == null || plan.chunks.size() != chunks.size() || chunks.isEmpty()) {
            return false;
        }
        for (int i = 0; i < chunks.size(); i++) {
            ChunkPlanEntry entry = plan.chunks.get(i);
            ImportChunk chunk = chunks.get(i);
            if (entry.index != chunk.chunkIndex
                    || entry.count != chunk.questions.length()
                    || !entry.payloadSha256.equals(chunk.payloadSha256)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Re-uses a frozen plan when resuming the exact same source without re-running bank dedup
     * to shift chunk boundaries. If the existing bank gained rows since chunk 0 committed,
     * the frozen plan keeps the original unique question list & chunk hashes intact.
     */
    @NonNull
    public static ImportPlan resolveOrCreatePlan(
            @Nullable EveStorage storage,
            int accountSlot,
            @NonNull String actorUid,
            @NonNull String examId,
            @NonNull String sourceFingerprint,
            int totalParsed,
            int invalidCount,
            int inFileDuplicateCount,
            int bankDuplicateCount,
            @Nullable List<Integer> skippedBankSourceRows,
            @NonNull List<ImportChunk> chunks) {
        ImportPlan existing = loadPlan(storage, actorUid, examId, sourceFingerprint);
        if (existing != null && !existing.allConfirmed() && doesPlanMatchChunks(existing, chunks)) {
            return existing;
        }
        ImportPlan fresh = createFrozenPlan(
                accountSlot, actorUid, examId, sourceFingerprint,
                totalParsed, invalidCount, inFileDuplicateCount, bankDuplicateCount, skippedBankSourceRows, chunks);
        savePlan(storage, fresh);
        return fresh;
    }
}
