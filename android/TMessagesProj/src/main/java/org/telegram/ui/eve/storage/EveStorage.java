package org.telegram.ui.eve.storage;

import android.content.Context;
import android.database.Cursor;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLiteException;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.admin.EveErrorReporter;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Official Telegram-style per-account local SQLite engine ({@code eve_cache4.db})
 * extending {@link BaseController} and mirroring {@code MessagesStorage} architecture.
 * <p>
 * Backed by {@link org.telegram.SQLite.SQLiteDatabase} on Android devices, with a
 * clean internal {@link android.database.sqlite.SQLiteDatabase} fallback used strictly
 * when native JNI ({@code libtmessages.so}) throws {@link UnsatisfiedLinkError} in
 * Robolectric JVM unit tests.
 */
public class EveStorage extends BaseController {

    public static final int SCHEMA_VERSION = 2;
    public static final String DB_FILE_NAME = "eve_cache4.db";

    public static final String KV_APP_CONFIG = "app_config";
    public static final String KV_LAST_SEEN_ANNOUNCEMENT_MS = "last_seen_announcement_ms";
    public static final String KV_PREFERRED_TEST_LANG = "preferred_test_lang";
    public static final String KV_ATTEMPT_LANG_PREFIX = "attempt_lang_";
    public static final String KV_ROOM_HIST_PREFIX = "eve_room_hist_v1_";
    public static final String KV_PREMIUM_SNAPSHOT = "premium_snapshot_v1";
    public static final String KV_ADMIN_PREFIX = "admin_";
    public static final String KV_BANNER_INSTALLATION_ID = "banner_installation_id_v1";
    public static final String KV_BANNER_CAP_STATE = "banner_cap_state_v1";
    public static final String KV_EXAM_EDITOR_DRAFT_PREFIX = "exam_editor_draft_v1_";
    public static final String KV_PENDING_SUBMIT_PREFIX = "pending_submit_v1_";
    public static final String KV_PENDING_SUBMIT_V2_PREFIX = "pending_submit_v2_";
    public static final String KV_PENDING_SUBMIT_V3_PREFIX = "pending_submit_v3_";
    public static final String KV_OFFLINE_TEST_PREFIX = "offline_test_v1_";
    public static final String KV_ANSWER_CHANGES_PREFIX = "answer_changes_v1_";

    public interface OwnerStillMatchesCheck {
        boolean stillMatches();
    }

    public static final int NATIVE_STEP_ROW = 0;
    public static final int NATIVE_STEP_DONE = 1;
    public static final int NATIVE_STEP_BUSY = -1;
    private static final int NATIVE_BUSY_MAX_RETRIES = 5;

    /**
     * Minimal checked-status seam over {@link SQLitePreparedStatement} so native
     * step return codes ({@code ROW=0}, {@code DONE=1}, {@code BUSY=-1}) can be
     * verified deterministically in JVM tests without modifying upstream SQLite classes.
     */
    public interface NativeStmt {
        void bindNull(int index) throws Exception;
        void bindInteger(int index, int value) throws Exception;
        void bindLong(int index, long value) throws Exception;
        void bindDouble(int index, double value) throws Exception;
        void bindString(int index, String value) throws Exception;
        int step() throws Exception;
        void dispose();
    }

    public interface NativeDbAdapter {
        NativeStmt prepare(String sql) throws Exception;
        int queryInt(String sql, Object... args) throws Exception;
        @Nullable String queryString(String sql, Object... args) throws Exception;
        <T> List<T> queryRows(String sql, @Nullable Object[] args, RowMapper<T> mapper) throws Exception;
        void close();
    }

    public static final class PendingReadResult {
        public final boolean ok;
        @NonNull public final List<EveExamModels.PendingSubmitRecord> records;
        @Nullable public final Throwable error;

        public PendingReadResult(boolean ok, @NonNull List<EveExamModels.PendingSubmitRecord> records, @Nullable Throwable error) {
            this.ok = ok;
            this.records = records;
            this.error = error;
        }
    }

    public static final class PendingClearResult {
        public final boolean ok;
        public final int deletedCount;
        @Nullable public final Throwable error;

        public PendingClearResult(boolean ok, int deletedCount, @Nullable Throwable error) {
            this.ok = ok;
            this.deletedCount = Math.max(0, deletedCount);
            this.error = error;
        }
    }

    @NonNull
    public static String buildOwnerScopeToken(@Nullable String ownerUid) {
        String clean = ownerUid != null ? ownerUid.trim() : "";
        if (clean.isEmpty()) {
            return "";
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(clean.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < Math.min(16, digest.length); i++) {
                int v = digest[i] & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(clean.hashCode());
        }
    }

    @NonNull
    public static String buildOwnerPendingKey(@NonNull String ownerUid, @NonNull String attemptKey) {
        String token = buildOwnerScopeToken(ownerUid);
        if (token.isEmpty()) {
            return "";
        }
        return KV_PENDING_SUBMIT_V2_PREFIX + token + "__" + attemptKey.trim();
    }

    /**
     * Exact non-destructive pending key bound to (ownerUid, attemptKey, clientAttemptId)
     * so two distinct attempts for the same exam never overwrite each other.
     */
    @NonNull
    public static String buildOwnerAttemptPendingKey(
            @NonNull String ownerUid,
            @NonNull String attemptKey,
            @NonNull String clientAttemptId) {
        String ownerToken = buildOwnerScopeToken(ownerUid);
        String cidToken = buildOwnerScopeToken(clientAttemptId);
        String cleanAttempt = attemptKey.trim();
        if (ownerToken.isEmpty() || cidToken.isEmpty() || cleanAttempt.isEmpty()) {
            return "";
        }
        return KV_PENDING_SUBMIT_V3_PREFIX + ownerToken + "__" + cleanAttempt + "__" + cidToken;
    }

    /**
     * Persists a sanitized mock test payload for offline attempts in eve_cache4.db.
     * HARD SECURITY RULE: defensively strips any answer key or explanation field before writing.
     */
    public void saveOfflineTest(@Nullable String attemptKey, @Nullable String jsonPayload) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return;
        String cleanKey = KV_OFFLINE_TEST_PREFIX + attemptKey.trim();
        if (jsonPayload == null || jsonPayload.trim().isEmpty()) {
            deleteKvCache(cleanKey);
            return;
        }
        try {
            JSONObject root = new JSONObject(jsonPayload);
            JSONArray qs = root.optJSONArray("questions");
            if (qs != null) {
                for (int i = 0; i < qs.length(); i++) {
                    JSONObject q = qs.optJSONObject(i);
                    if (q != null) {
                        q.remove("correctAnswer");
                        q.remove("correct_answer");
                        q.remove("answer");
                        q.remove("explanation");
                        q.remove("explanationHi");
                        q.remove("explanation_hi");
                        q.remove("explanationImageUrl");
                        q.remove("explanation_image_url");
                    }
                }
            }
            saveKvCache(cleanKey, root.toString(), false);
        } catch (Throwable t) {
            EveErrorReporter.report("EveStorage", "saveOfflineTest failed", t);
        }
    }

    @NonNull
    public String loadOfflineTest(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return "";
        return loadKvCache(KV_OFFLINE_TEST_PREFIX + attemptKey.trim());
    }

    public boolean hasOfflineTest(@Nullable String attemptKey) {
        return !loadOfflineTest(attemptKey).trim().isEmpty();
    }

    public void deleteOfflineTest(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return;
        deleteKvCache(KV_OFFLINE_TEST_PREFIX + attemptKey.trim());
    }

    @NonNull
    public Set<String> listOfflineTestKeys() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return Collections.emptySet();
            try {
                List<String> rows = driver.queryRows(
                        "SELECT cache_key FROM eve_kv_cache WHERE cache_key LIKE ?",
                        new Object[] { KV_OFFLINE_TEST_PREFIX + "%" },
                        c -> c.stringValue(0));
                Set<String> out = new HashSet<>();
                for (String key : rows) {
                    if (key != null && key.startsWith(KV_OFFLINE_TEST_PREFIX)) {
                        out.add(key.substring(KV_OFFLINE_TEST_PREFIX.length()));
                    }
                }
                return out;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "listOfflineTestKeys failed", t);
                return Collections.emptySet();
            }
        }
    }

    public void saveAnswerChanges(@Nullable String idOrKey, @Nullable String jsonPayload) {
        if (idOrKey == null || idOrKey.trim().isEmpty()) return;
        String cleanKey = KV_ANSWER_CHANGES_PREFIX + idOrKey.trim();
        if (jsonPayload == null || jsonPayload.trim().isEmpty()) {
            deleteKvCache(cleanKey);
        } else {
            saveKvCache(cleanKey, jsonPayload, true);
        }
    }

    @NonNull
    public String loadAnswerChanges(@Nullable String idOrKey) {
        if (idOrKey == null || idOrKey.trim().isEmpty()) return "";
        return loadKvCache(KV_ANSWER_CHANGES_PREFIX + idOrKey.trim());
    }

    private static boolean recordsMatchForCas(
            @NonNull EveExamModels.PendingSubmitRecord existing,
            @NonNull EveExamModels.PendingSubmitRecord expected) {
        return existing.ownerUid.equals(expected.ownerUid)
                && existing.attemptKey.equals(expected.attemptKey)
                && existing.clientAttemptId.equals(expected.clientAttemptId)
                && existing.state == expected.state
                && existing.retryCount == expected.retryCount
                && existing.updatedAtMs == expected.updatedAtMs
                && existing.payloadJson.equals(expected.payloadJson);
    }

    public boolean savePendingSubmitRecord(@NonNull EveExamModels.PendingSubmitRecord record) {
        String cleanOwner = record.ownerUid.trim();
        String cleanAttemptKey = record.attemptKey.trim();
        String cleanCid = record.clientAttemptId.trim();
        if (cleanOwner.isEmpty() || cleanAttemptKey.isEmpty() || cleanCid.isEmpty() || record.payloadJson.trim().isEmpty()) {
            return false;
        }
        String storageKey = buildOwnerAttemptPendingKey(cleanOwner, cleanAttemptKey, cleanCid);
        if (storageKey.isEmpty()) {
            return false;
        }
        try {
            String encoded = record.toEnvelopeJson().toString();
            // user_scoped = 0 so account switching (clearUserData) preserves pending records
            // for their rightful owner; explicit full sign-out (clearAll) still removes them.
            return saveKvCacheChecked(storageKey, encoded, false);
        } catch (Throwable t) {
            EveErrorReporter.report("EveStorage", "savePendingSubmitRecord failed", t);
            return false;
        }
    }

    /**
     * Saves a pending submit record only if no record already exists for the exact
     * (ownerUid, attemptKey, clientAttemptId) key. Returns true if inserted, or if the
     * exact same immutable payload already exists for that key.
     */
    public boolean savePendingSubmitRecordIfAbsent(@NonNull EveExamModels.PendingSubmitRecord record) {
        String cleanOwner = record.ownerUid.trim();
        String cleanAttemptKey = record.attemptKey.trim();
        String cleanCid = record.clientAttemptId.trim();
        if (cleanOwner.isEmpty() || cleanAttemptKey.isEmpty() || cleanCid.isEmpty() || record.payloadJson.trim().isEmpty()) {
            return false;
        }
        String v3Key = buildOwnerAttemptPendingKey(cleanOwner, cleanAttemptKey, cleanCid);
        if (v3Key.isEmpty()) {
            return false;
        }
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            try {
                String existingRaw = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v3Key);
                if (existingRaw != null && !existingRaw.trim().isEmpty()) {
                    EveExamModels.PendingSubmitRecord existing = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(cleanAttemptKey, existingRaw);
                    return existing != null
                            && cleanOwner.equals(existing.ownerUid)
                            && cleanCid.equals(existing.clientAttemptId)
                            && existing.payloadJson.equals(record.payloadJson);
                }
                String encoded = record.toEnvelopeJson().toString();
                saveKvCacheLocked(v3Key, encoded, false, System.currentTimeMillis());
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "savePendingSubmitRecordIfAbsent failed", t);
                return false;
            }
        }
    }

    /**
     * Atomically updates a pending submit record only when the currently stored row matches
     * the expected snapshot (owner, attemptKey, clientAttemptId, state, retryCount, updatedAtMs, payloadJson).
     * Supports proven-owner v3, v2, and legacy v1 rows; when updating a proven-owner v1/v2 row,
     * atomically promotes it to the canonical v3 key inside a single checked transaction.
     * Never updates unbound legacy v1 rows.
     */
    public boolean updatePendingSubmitRecordIfMatching(
            @NonNull EveExamModels.PendingSubmitRecord expected,
            @NonNull EveExamModels.PendingSubmitRecord next) {
        if (!expected.ownerUid.equals(next.ownerUid)
                || !expected.attemptKey.equals(next.attemptKey)
                || !expected.clientAttemptId.equals(next.clientAttemptId)
                || expected.ownerUid.isEmpty()
                || expected.attemptKey.isEmpty()
                || expected.clientAttemptId.isEmpty()
                || next.payloadJson.trim().isEmpty()) {
            return false;
        }
        String v3Key = buildOwnerAttemptPendingKey(expected.ownerUid, expected.attemptKey, expected.clientAttemptId);
        if (v3Key.isEmpty()) {
            return false;
        }
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            boolean txActive = false;
            try {
                driver.beginTransaction();
                txActive = true;
                String matchedLegacyKey = null;
                String raw = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v3Key);
                if (raw == null || raw.trim().isEmpty()) {
                    String v2Key = buildOwnerPendingKey(expected.ownerUid, expected.attemptKey);
                    String rawV2 = !v2Key.isEmpty()
                            ? driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v2Key)
                            : null;
                    if (rawV2 != null && !rawV2.trim().isEmpty()) {
                        raw = rawV2;
                        matchedLegacyKey = v2Key;
                    }
                }
                if (raw == null || raw.trim().isEmpty()) {
                    String v1Key = KV_PENDING_SUBMIT_PREFIX + expected.attemptKey;
                    String rawV1 = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v1Key);
                    if (rawV1 != null && !rawV1.trim().isEmpty()) {
                        raw = rawV1;
                        matchedLegacyKey = v1Key;
                    }
                }
                if (raw == null || raw.trim().isEmpty()) {
                    txActive = false;
                    driver.endTransaction(false);
                    return false;
                }
                EveExamModels.PendingSubmitRecord existing = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(expected.attemptKey, raw);
                if (existing == null || !recordsMatchForCas(existing, expected)) {
                    txActive = false;
                    driver.endTransaction(false);
                    return false;
                }
                String encoded = next.toEnvelopeJson().toString();
                saveKvCacheLocked(v3Key, encoded, false, System.currentTimeMillis());
                if (matchedLegacyKey != null) {
                    driver.executeSql("DELETE FROM eve_kv_cache WHERE cache_key = ?", matchedLegacyKey);
                }
                txActive = false;
                commitTransactionCheckedLocked();
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "updatePendingSubmitRecordIfMatching failed", t);
                if (txActive) {
                    try {
                        driver.endTransaction(false);
                    } catch (Throwable rollbackErr) {
                        EveErrorReporter.report("EveStorage", "updatePendingSubmitRecordIfMatching rollback failed", rollbackErr);
                    }
                }
                return false;
            }
        }
    }

    @Nullable
    public EveExamModels.PendingSubmitRecord loadPendingSubmitRecord(
            @Nullable String ownerUid,
            @Nullable String attemptKey,
            @Nullable String clientAttemptId) {
        if (ownerUid == null || ownerUid.trim().isEmpty()
                || attemptKey == null || attemptKey.trim().isEmpty()
                || clientAttemptId == null || clientAttemptId.trim().isEmpty()) {
            return null;
        }
        String cleanOwner = ownerUid.trim();
        String cleanAttemptKey = attemptKey.trim();
        String cleanCid = clientAttemptId.trim();
        String v3Raw = loadKvCache(buildOwnerAttemptPendingKey(cleanOwner, cleanAttemptKey, cleanCid));
        if (!v3Raw.trim().isEmpty()) {
            EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(cleanAttemptKey, v3Raw);
            if (rec != null && cleanOwner.equals(rec.ownerUid) && cleanCid.equals(rec.clientAttemptId)) {
                return rec;
            }
            return null;
        }
        String v2Raw = loadKvCache(buildOwnerPendingKey(cleanOwner, cleanAttemptKey));
        if (!v2Raw.trim().isEmpty()) {
            EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(cleanAttemptKey, v2Raw);
            if (rec != null && cleanOwner.equals(rec.ownerUid) && cleanCid.equals(rec.clientAttemptId)) {
                return rec;
            }
        }
        String legacyRaw = loadKvCache(KV_PENDING_SUBMIT_PREFIX + cleanAttemptKey);
        if (!legacyRaw.trim().isEmpty()) {
            EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(cleanAttemptKey, legacyRaw);
            if (rec != null && cleanOwner.equals(rec.ownerUid) && cleanCid.equals(rec.clientAttemptId)) {
                return rec;
            }
        }
        return null;
    }

    @Nullable
    public EveExamModels.PendingSubmitRecord loadPendingSubmitRecord(
            @Nullable String ownerUid,
            @Nullable String attemptKey) {
        if (ownerUid == null || ownerUid.trim().isEmpty() || attemptKey == null || attemptKey.trim().isEmpty()) {
            return null;
        }
        String cleanOwner = ownerUid.trim();
        String cleanAttemptKey = attemptKey.trim();
        List<EveExamModels.PendingSubmitRecord> matches = listPendingSubmitRecordsForOwnerAndAttempt(cleanOwner, cleanAttemptKey);
        if (matches.isEmpty()) {
            return null;
        }
        if (matches.size() == 1) {
            return matches.get(0);
        }
        // Multiple distinct pending attempts exist for the same exam: return the most recently updated one.
        EveExamModels.PendingSubmitRecord best = matches.get(0);
        for (int i = 1; i < matches.size(); i++) {
            EveExamModels.PendingSubmitRecord candidate = matches.get(i);
            if (candidate.updatedAtMs > best.updatedAtMs
                    || (candidate.updatedAtMs == best.updatedAtMs && candidate.createdAtMs > best.createdAtMs)) {
                best = candidate;
            }
        }
        return best;
    }

    @NonNull
    public List<EveExamModels.PendingSubmitRecord> listPendingSubmitRecordsForOwnerAndAttempt(
            @Nullable String ownerUid,
            @Nullable String attemptKey) {
        PendingReadResult res = listPendingSubmitRecordsForOwnerAndAttemptChecked(ownerUid, attemptKey);
        return res.ok ? res.records : Collections.emptyList();
    }

    /**
     * Checked owner+attempt pending read that distinguishes storage read failure from
     * an empty result set so recovery never mistakes an unreadable database for missing work.
     */
    @NonNull
    public PendingReadResult listPendingSubmitRecordsForOwnerAndAttemptChecked(
            @Nullable String ownerUid,
            @Nullable String attemptKey) {
        if (ownerUid == null || ownerUid.trim().isEmpty() || attemptKey == null || attemptKey.trim().isEmpty()) {
            return new PendingReadResult(true, Collections.emptyList(), null);
        }
        final String cleanOwner = ownerUid.trim();
        final String cleanAttemptKey = attemptKey.trim();
        final String ownerToken = buildOwnerScopeToken(cleanOwner);
        final String v3Prefix = KV_PENDING_SUBMIT_V3_PREFIX + ownerToken + "__" + cleanAttemptKey + "__";
        final String v2Key = KV_PENDING_SUBMIT_V2_PREFIX + ownerToken + "__" + cleanAttemptKey;
        final String v1Key = KV_PENDING_SUBMIT_PREFIX + cleanAttemptKey;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) {
                return new PendingReadResult(false, Collections.emptyList(), new IllegalStateException("EveStorage is not open"));
            }
            try {
                List<EveExamModels.PendingSubmitRecord> out = new ArrayList<>();
                Set<String> seenCids = new HashSet<>();
                List<String[]> v3Rows = driver.queryRows(
                        "SELECT cache_key, cache_value FROM eve_kv_cache WHERE cache_key LIKE ?",
                        new Object[] { v3Prefix + "%" },
                        c -> new String[] { c.stringValue(0), c.stringValue(1) });
                for (String[] row : v3Rows) {
                    if (row == null || row.length != 2 || row[1] == null) continue;
                    EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(cleanAttemptKey, row[1]);
                    if (rec != null && cleanOwner.equals(rec.ownerUid) && !rec.clientAttemptId.isEmpty() && seenCids.add(rec.clientAttemptId)) {
                        out.add(rec);
                    }
                }
                String rawV2 = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v2Key);
                if (rawV2 != null && !rawV2.trim().isEmpty()) {
                    EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(cleanAttemptKey, rawV2);
                    if (rec != null && cleanOwner.equals(rec.ownerUid) && !rec.clientAttemptId.isEmpty() && seenCids.add(rec.clientAttemptId)) {
                        out.add(rec);
                    }
                }
                String rawV1 = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v1Key);
                if (rawV1 != null && !rawV1.trim().isEmpty()) {
                    EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(cleanAttemptKey, rawV1);
                    if (rec != null && cleanOwner.equals(rec.ownerUid) && !rec.clientAttemptId.isEmpty() && seenCids.add(rec.clientAttemptId)) {
                        out.add(rec);
                    }
                }
                return new PendingReadResult(true, out, null);
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "listPendingSubmitRecordsForOwnerAndAttemptChecked failed", t);
                return new PendingReadResult(false, Collections.emptyList(), t);
            }
        }
    }

    /**
     * Erases pending submissions proven to belong strictly to {@code ownerUid},
     * distinguishing genuine zero-row success from unavailable storage or transaction failure.
     * Covers owner-bound v3, v2, and v1 rows; preserves unrelated owners and unbound/malformed legacy v1 rows.
     */
    @NonNull
    public PendingClearResult clearPendingSubmitsForOwnerChecked(@Nullable String ownerUid) {
        if (ownerUid == null || ownerUid.trim().isEmpty()) {
            return new PendingClearResult(false, 0, new IllegalArgumentException("ownerUid is required"));
        }
        final String cleanOwner = ownerUid.trim();
        final String ownerToken = buildOwnerScopeToken(cleanOwner);
        final String v3Prefix = KV_PENDING_SUBMIT_V3_PREFIX + ownerToken + "__";
        final String v2Prefix = KV_PENDING_SUBMIT_V2_PREFIX + ownerToken + "__";
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) {
                return new PendingClearResult(false, 0, new IllegalStateException("EveStorage is unavailable"));
            }
            boolean txActive = false;
            int deleted = 0;
            try {
                driver.beginTransaction();
                txActive = true;
                for (String prefix : new String[] { v3Prefix, v2Prefix, KV_PENDING_SUBMIT_PREFIX }) {
                    List<String[]> rows = driver.queryRows(
                            "SELECT cache_key, cache_value FROM eve_kv_cache WHERE cache_key LIKE ?",
                            new Object[] { prefix + "%" },
                            c -> new String[] { c.stringValue(0), c.stringValue(1) });
                    for (String[] row : rows) {
                        if (row == null || row.length != 2 || row[0] == null || row[1] == null) continue;
                        String aKey = row[0].startsWith(v3Prefix)
                                ? row[0].substring(v3Prefix.length())
                                : (row[0].startsWith(v2Prefix)
                                        ? row[0].substring(v2Prefix.length())
                                        : (row[0].startsWith(KV_PENDING_SUBMIT_PREFIX)
                                                ? row[0].substring(KV_PENDING_SUBMIT_PREFIX.length())
                                                : ""));
                        if (prefix.equals(v3Prefix)) {
                            int split = aKey.lastIndexOf("__");
                            aKey = split > 0 ? aKey.substring(0, split) : "";
                        }
                        if (aKey.isEmpty()) continue;
                        EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(aKey, row[1]);
                        if (rec != null && cleanOwner.equals(rec.ownerUid)) {
                            driver.executeSql("DELETE FROM eve_kv_cache WHERE cache_key = ?", row[0]);
                            deleted++;
                        }
                    }
                }
                txActive = false;
                commitTransactionCheckedLocked();
                return new PendingClearResult(true, deleted, null);
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "clearPendingSubmitsForOwnerChecked failed", t);
                if (txActive) {
                    try {
                        driver.endTransaction(false);
                    } catch (Throwable rollbackErr) {
                        EveErrorReporter.report("EveStorage", "clearPendingSubmitsForOwnerChecked rollback failed", rollbackErr);
                    }
                }
                return new PendingClearResult(false, 0, t);
            }
        }
    }

    /**
     * Erases pending submissions proven to belong strictly to {@code ownerUid}.
     * Never deletes another owner's preserved records or unbound legacy v1 rows.
     */
    public int clearPendingSubmitsForOwner(@Nullable String ownerUid) {
        PendingClearResult res = clearPendingSubmitsForOwnerChecked(ownerUid);
        return res.ok ? res.deletedCount : 0;
    }

    @NonNull
    public List<EveExamModels.PendingSubmitRecord> listPendingSubmitRecordsForOwner(@Nullable String ownerUid) {
        if (ownerUid == null || ownerUid.trim().isEmpty()) {
            return Collections.emptyList();
        }
        final String cleanOwner = ownerUid.trim();
        final String ownerToken = buildOwnerScopeToken(cleanOwner);
        final String v3OwnerPrefix = KV_PENDING_SUBMIT_V3_PREFIX + ownerToken + "__";
        final String v2OwnerPrefix = KV_PENDING_SUBMIT_V2_PREFIX + ownerToken + "__";
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return Collections.emptyList();
            List<EveExamModels.PendingSubmitRecord> out = new ArrayList<>();
            Set<String> seenPairs = new HashSet<>();
            try {
                List<String[]> v3Rows = driver.queryRows(
                        "SELECT cache_key, cache_value FROM eve_kv_cache WHERE cache_key LIKE ?",
                        new Object[] { v3OwnerPrefix + "%" },
                        c -> new String[] { c.stringValue(0), c.stringValue(1) });
                for (String[] row : v3Rows) {
                    if (row == null || row.length != 2 || row[0] == null || row[1] == null) continue;
                    String remainder = row[0].startsWith(v3OwnerPrefix) ? row[0].substring(v3OwnerPrefix.length()) : "";
                    int splitIdx = remainder.lastIndexOf("__");
                    String aKey = splitIdx > 0 ? remainder.substring(0, splitIdx) : "";
                    if (aKey.isEmpty()) continue;
                    EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(aKey, row[1]);
                    if (rec != null && cleanOwner.equals(rec.ownerUid) && !rec.clientAttemptId.isEmpty()) {
                        String pairKey = rec.attemptKey + "\0" + rec.clientAttemptId;
                        if (seenPairs.add(pairKey)) {
                            out.add(rec);
                        }
                    }
                }
                List<String[]> v2Rows = driver.queryRows(
                        "SELECT cache_key, cache_value FROM eve_kv_cache WHERE cache_key LIKE ?",
                        new Object[] { v2OwnerPrefix + "%" },
                        c -> new String[] { c.stringValue(0), c.stringValue(1) });
                for (String[] row : v2Rows) {
                    if (row == null || row.length != 2 || row[0] == null || row[1] == null) continue;
                    String aKey = row[0].startsWith(v2OwnerPrefix) ? row[0].substring(v2OwnerPrefix.length()) : "";
                    EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(aKey, row[1]);
                    if (rec != null && cleanOwner.equals(rec.ownerUid)) {
                        String pairKey = rec.attemptKey + "\0" + rec.clientAttemptId;
                        if (seenPairs.add(pairKey)) {
                            out.add(rec);
                        }
                    }
                }
                // Check legacy v1 entries ONLY where explicit expectedUid proves ownership.
                List<String[]> v1Rows = driver.queryRows(
                        "SELECT cache_key, cache_value FROM eve_kv_cache WHERE cache_key LIKE ?",
                        new Object[] { KV_PENDING_SUBMIT_PREFIX + "%" },
                        c -> new String[] { c.stringValue(0), c.stringValue(1) });
                for (String[] row : v1Rows) {
                    if (row == null || row.length != 2 || row[0] == null || row[1] == null) continue;
                    String aKey = row[0].startsWith(KV_PENDING_SUBMIT_PREFIX)
                            ? row[0].substring(KV_PENDING_SUBMIT_PREFIX.length())
                            : row[0];
                    EveExamModels.PendingSubmitRecord rec = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(aKey, row[1]);
                    if (rec != null && cleanOwner.equals(rec.ownerUid)) {
                        String pairKey = rec.attemptKey + "\0" + rec.clientAttemptId;
                        if (seenPairs.add(pairKey)) {
                            out.add(rec);
                        }
                    }
                }
                return out;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "listPendingSubmitRecordsForOwner failed", t);
                return Collections.emptyList();
            }
        }
    }

    @NonNull
    public Map<String, String> listLegacyUnboundPendingSubmits() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return Collections.emptyMap();
            Map<String, String> out = new LinkedHashMap<>();
            try {
                List<String[]> rows = driver.queryRows(
                        "SELECT cache_key, cache_value FROM eve_kv_cache WHERE cache_key LIKE ?",
                        new Object[] { KV_PENDING_SUBMIT_PREFIX + "%" },
                        c -> new String[] { c.stringValue(0), c.stringValue(1) });
                for (String[] row : rows) {
                    if (row == null || row.length != 2 || row[0] == null || row[1] == null || row[1].trim().isEmpty()) {
                        continue;
                    }
                    String aKey = row[0].startsWith(KV_PENDING_SUBMIT_PREFIX)
                            ? row[0].substring(KV_PENDING_SUBMIT_PREFIX.length())
                            : row[0];
                    // Include only entries that do NOT carry a verifiable owner expectedUid.
                    if (EveExamModels.PendingSubmitRecord.fromEnvelopeJson(aKey, row[1]) == null) {
                        out.put(aKey, row[1]);
                    }
                }
                return out;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "listLegacyUnboundPendingSubmits failed", t);
                return Collections.emptyMap();
            }
        }
    }

    public boolean deletePendingSubmitIfMatching(
            @Nullable String ownerUid,
            @Nullable String attemptKey,
            @Nullable String expectedClientAttemptId) {
        if (ownerUid == null || ownerUid.trim().isEmpty()
                || attemptKey == null || attemptKey.trim().isEmpty()
                || expectedClientAttemptId == null || expectedClientAttemptId.trim().isEmpty()) {
            return false;
        }
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            try {
                return deleteMatchingPendingLocked(ownerUid.trim(), attemptKey.trim(), expectedClientAttemptId.trim()) > 0;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "deletePendingSubmitIfMatching failed", t);
                return false;
            }
        }
    }

    /**
     * Deletes pending rows ONLY when ownerUid, attemptKey, and expectedClientAttemptId are all
     * non-empty and match the parsed stored record exactly. Never deletes malformed or ambiguous rows.
     */
    private int deleteMatchingPendingLocked(
            @NonNull String ownerUid,
            @NonNull String attemptKey,
            @NonNull String expectedClientAttemptId) throws Exception {
        if (ownerUid.isEmpty() || attemptKey.isEmpty() || expectedClientAttemptId.isEmpty()) {
            return 0;
        }
        int deleted = 0;
        String v3Key = buildOwnerAttemptPendingKey(ownerUid, attemptKey, expectedClientAttemptId);
        if (!v3Key.isEmpty()) {
            String rawV3 = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v3Key);
            if (rawV3 != null && !rawV3.trim().isEmpty()) {
                EveExamModels.PendingSubmitRecord existing = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(attemptKey, rawV3);
                if (existing != null
                        && ownerUid.equals(existing.ownerUid)
                        && !existing.clientAttemptId.isEmpty()
                        && expectedClientAttemptId.equals(existing.clientAttemptId)) {
                    driver.executeSql("DELETE FROM eve_kv_cache WHERE cache_key = ?", v3Key);
                    deleted++;
                }
            }
        }
        String v2Key = buildOwnerPendingKey(ownerUid, attemptKey);
        if (!v2Key.isEmpty()) {
            String rawV2 = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", v2Key);
            if (rawV2 != null && !rawV2.trim().isEmpty()) {
                EveExamModels.PendingSubmitRecord existing = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(attemptKey, rawV2);
                if (existing != null
                        && ownerUid.equals(existing.ownerUid)
                        && !existing.clientAttemptId.isEmpty()
                        && expectedClientAttemptId.equals(existing.clientAttemptId)) {
                    driver.executeSql("DELETE FROM eve_kv_cache WHERE cache_key = ?", v2Key);
                    deleted++;
                }
            }
        }
        String legacyKey = KV_PENDING_SUBMIT_PREFIX + attemptKey;
        String rawV1 = driver.queryString("SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", legacyKey);
        if (rawV1 != null && !rawV1.trim().isEmpty()) {
            EveExamModels.PendingSubmitRecord existing = EveExamModels.PendingSubmitRecord.fromEnvelopeJson(attemptKey, rawV1);
            if (existing != null
                    && ownerUid.equals(existing.ownerUid)
                    && !existing.clientAttemptId.isEmpty()
                    && expectedClientAttemptId.equals(existing.clientAttemptId)) {
                driver.executeSql("DELETE FROM eve_kv_cache WHERE cache_key = ?", legacyKey);
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * Atomically commits the authoritative attempt result AND clears only the matching
     * pending submit record and matching active session row inside a single SQLite transaction.
     * Returns {@code true} ONLY after the underlying driver COMMIT completes without throwing.
     */
    public boolean commitAttemptResultAndClearPending(
            @NonNull EveExamModels.AttemptResult result,
            @Nullable JSONObject rawDataObj,
            @NonNull String ownerUid,
            @NonNull String attemptKey,
            @Nullable String expectedClientAttemptId) {
        return commitAttemptResultAndClearPending(result, rawDataObj, ownerUid, attemptKey, expectedClientAttemptId, null);
    }

    public boolean commitAttemptResultAndClearPending(
            @NonNull EveExamModels.AttemptResult result,
            @Nullable JSONObject rawDataObj,
            @NonNull String ownerUid,
            @NonNull String attemptKey,
            @Nullable String expectedClientAttemptId,
            @Nullable OwnerStillMatchesCheck ownerCheck) {
        String cleanOwner = ownerUid.trim();
        String cleanAttemptKey = attemptKey.trim();
        String safeExpectedCid = expectedClientAttemptId != null ? expectedClientAttemptId.trim() : "";
        if (cleanOwner.isEmpty() || cleanAttemptKey.isEmpty() || safeExpectedCid.isEmpty()) {
            return false;
        }
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            if (ownerCheck != null && !ownerCheck.stillMatches()) {
                return false;
            }
            boolean txActive = false;
            try {
                driver.beginTransaction();
                txActive = true;
                if (rawDataObj != null) {
                    JSONObject persistObj = new JSONObject(rawDataObj.toString());
                    if (!persistObj.has("id") && !persistObj.has("attemptId")) {
                        persistObj.put("id", result.attemptId);
                    }
                    if (!persistObj.has("examId") || persistObj.optString("examId", "").trim().isEmpty()) {
                        persistObj.put("examId", result.examId);
                    }
                    if (!persistObj.has("examName") || persistObj.optString("examName", "").trim().isEmpty()) {
                        persistObj.put("examName", result.examName);
                    }
                    if (!persistObj.has("category") || persistObj.optString("category", "").trim().isEmpty()) {
                        persistObj.put("category", result.category);
                    }
                    if (!persistObj.has("displayName") || persistObj.optString("displayName", "").trim().isEmpty()) {
                        persistObj.put("displayName", result.displayName);
                    }
                    if (!persistObj.has("timestamp") || persistObj.optLong("timestamp", 0L) <= 0L) {
                        persistObj.put("timestamp", result.timestampMs);
                    }
                    upsertAttemptObjectLocked(persistObj);
                } else {
                    JSONObject obj = buildAttemptJsonFromModel(result);
                    upsertAttemptObjectLocked(obj);
                }
                deleteMatchingPendingLocked(cleanOwner, cleanAttemptKey, safeExpectedCid);
                driver.executeSql(
                        "DELETE FROM eve_sessions WHERE exam_key = ? AND client_attempt_id = ?",
                        cleanAttemptKey,
                        safeExpectedCid);
                Runnable hook = beforeTxCommitHookForTest;
                if (hook != null) {
                    hook.run();
                }
                if (ownerCheck != null && !ownerCheck.stillMatches()) {
                    txActive = false;
                    driver.endTransaction(false);
                    return false;
                }
                txActive = false;
                commitTransactionCheckedLocked();
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "commitAttemptResultAndClearPending failed", t);
                if (txActive) {
                    try {
                        driver.endTransaction(false);
                    } catch (Throwable rollbackErr) {
                        EveErrorReporter.report("EveStorage", "commitAttemptResultAndClearPending rollback failed", rollbackErr);
                    }
                }
                return false;
            }
        }
    }

    public boolean savePendingSubmit(@Nullable String attemptKey, @Nullable String jsonPayload) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return false;
        String cleanKey = KV_PENDING_SUBMIT_PREFIX + attemptKey.trim();
        if (jsonPayload == null || jsonPayload.trim().isEmpty()) {
            deleteKvCache(cleanKey);
            return true;
        } else {
            // Never stores answer keys; only student's selected picks, timings, and idempotency key.
            // Preserve across account switches (user_scoped = 0) so switching slots cannot silently discard work.
            return saveKvCacheChecked(cleanKey, jsonPayload, false);
        }
    }

    @NonNull
    public String loadPendingSubmit(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return "";
        return loadKvCache(KV_PENDING_SUBMIT_PREFIX + attemptKey.trim());
    }

    public void clearPendingSubmit(@Nullable String attemptKey) {
        if (attemptKey == null || attemptKey.trim().isEmpty()) return;
        deleteKvCache(KV_PENDING_SUBMIT_PREFIX + attemptKey.trim());
    }

    @NonNull
    public Map<String, String> listPendingSubmits() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return Collections.emptyMap();
            try {
                List<String[]> rows = driver.queryRows(
                        "SELECT cache_key, cache_value FROM eve_kv_cache WHERE cache_key LIKE ?",
                        new Object[] { KV_PENDING_SUBMIT_PREFIX + "%" },
                        c -> new String[] { c.stringValue(0), c.stringValue(1) });
                Map<String, String> out = new LinkedHashMap<>();
                for (String[] row : rows) {
                    if (row != null && row.length == 2 && row[0] != null && row[1] != null && !row[1].trim().isEmpty()) {
                        String attemptKey = row[0].startsWith(KV_PENDING_SUBMIT_PREFIX)
                                ? row[0].substring(KV_PENDING_SUBMIT_PREFIX.length())
                                : row[0];
                        out.put(attemptKey, row[1]);
                    }
                }
                return out;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "listPendingSubmits failed", t);
                return Collections.emptyMap();
            }
        }
    }

    public void saveExamEditorDraft(@Nullable String draftKey, @Nullable String jsonPayload) {
        String key = (draftKey == null || draftKey.trim().isEmpty()) ? "new" : draftKey.trim();
        if (jsonPayload == null || jsonPayload.trim().isEmpty()) {
            saveKvCache(KV_EXAM_EDITOR_DRAFT_PREFIX + key, "", false);
        } else {
            saveKvCache(KV_EXAM_EDITOR_DRAFT_PREFIX + key, jsonPayload, false);
        }
    }

    @NonNull
    public String loadExamEditorDraft(@Nullable String draftKey) {
        String key = (draftKey == null || draftKey.trim().isEmpty()) ? "new" : draftKey.trim();
        return loadKvCache(KV_EXAM_EDITOR_DRAFT_PREFIX + key);
    }

    public void clearExamEditorDraft(@Nullable String draftKey) {
        String key = (draftKey == null || draftKey.trim().isEmpty()) ? "new" : draftKey.trim();
        saveKvCache(KV_EXAM_EDITOR_DRAFT_PREFIX + key, "", false);
    }

    private static final String META_SYNC_VERSION = "sync_version";
    private static final String META_LAST_SYNC_AT = "last_sync_at_ms";

    private static volatile EveStorage[] Instance = new EveStorage[UserConfig.MAX_ACCOUNT_COUNT];
    private static final Object[] lockObjects = new Object[UserConfig.MAX_ACCOUNT_COUNT];

    static {
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            lockObjects[i] = new Object();
        }
    }

    private final DispatchQueue storageQueue;
    private final CountDownLatch openSync = new CountDownLatch(1);
    private final Object dbLock = new Object();

    @Nullable
    private final File explicitDbFile;
    private File cacheFile;
    private DbDriver driver;
    private boolean usingJvmFallback;
    @Nullable private volatile Runnable beforeTxCommitHookForTest;
    @Nullable private volatile RuntimeException injectedCommitFailureForTest;

    /** Test-only hook to simulate mid-transaction owner switches or driver COMMIT failures. */
    public void setCommitHooksForTest(@Nullable Runnable beforeCommitHook, @Nullable RuntimeException commitFailure) {
        this.beforeTxCommitHookForTest = beforeCommitHook;
        this.injectedCommitFailureForTest = commitFailure;
    }

    private void commitTransactionCheckedLocked() throws Exception {
        RuntimeException fail = injectedCommitFailureForTest;
        if (fail != null) {
            // Roll back cleanly without marking successful so Android SQLiteDatabase truly aborts.
            driver.endTransaction(false);
            throw fail;
        }
        driver.setTransactionSuccessful();
        driver.endTransaction(true);
    }

    private static boolean isJvmUnitTestEnv() {
        try {
            String fingerprint = android.os.Build.FINGERPRINT;
            if (fingerprint == null || fingerprint.isEmpty() || "robolectric".equalsIgnoreCase(fingerprint)) {
                return true;
            }
        } catch (Throwable ignored) {
            return true;
        }
        try {
            return android.os.Looper.getMainLooper() == null;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static EveStorage getInstance(int num) {
        int safeAccount = (num >= 0 && num < UserConfig.MAX_ACCOUNT_COUNT) ? num : 0;
        EveStorage localInstance = Instance[safeAccount];
        if (localInstance == null) {
            synchronized (lockObjects[safeAccount]) {
                localInstance = Instance[safeAccount];
                if (localInstance == null) {
                    Instance[safeAccount] = localInstance = new EveStorage(safeAccount, null);
                }
            }
        }
        return localInstance;
    }

    public static EveStorage createIsolatedForTest(int account, @NonNull File dbFile) {
        return new EveStorage(account, dbFile);
    }

    private EveStorage(int num, @Nullable File explicitDbFile) {
        super(num);
        this.explicitDbFile = explicitDbFile;
        if (isJvmUnitTestEnv()) {
            // Robolectric PAUSED looper mode and plain JUnit4 JVM tests (mockable Looper/Handler)
            // do not pump custom Looper threads; open synchronously so ensureOpened() never stalls 10s.
            this.storageQueue = new DispatchQueue("eveStorageQueue", false);
            openDatabase();
        } else {
            this.storageQueue = new DispatchQueue("eveStorageQueue");
            if (!this.storageQueue.postRunnable(this::openDatabase)) {
                openDatabase();
            }
        }
    }

    public DispatchQueue getStorageQueue() {
        return storageQueue;
    }

    public File getDatabaseFile() {
        ensureOpened();
        return cacheFile;
    }

    public boolean isUsingJvmFallback() {
        ensureOpened();
        return usingJvmFallback;
    }

    public boolean isOpened() {
        return openSync.getCount() == 0;
    }

    public void ensureOpened() {
        try {
            openSync.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private File resolveDatabaseFile() {
        if (explicitDbFile != null) {
            File parent = explicitDbFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            return explicitDbFile;
        }
        File filesDir = null;
        try {
            filesDir = ApplicationLoader.getFilesDirFixed();
        } catch (Throwable ignored) {
        }
        if (filesDir == null) {
            try {
                Context ctx = ApplicationLoader.applicationContext;
                if (ctx != null) {
                    filesDir = ctx.getFilesDir();
                }
            } catch (Throwable ignored) {
            }
        }
        if (filesDir == null) {
            filesDir = new File(System.getProperty("java.io.tmpdir", "/tmp"), "eve_storage");
        }
        if (currentAccount != 0) {
            filesDir = new File(filesDir, "account" + currentAccount + "/");
        }
        if (!filesDir.exists()) {
            filesDir.mkdirs();
        }
        return new File(filesDir, DB_FILE_NAME);
    }

    private void openDatabase() {
        synchronized (dbLock) {
            try {
                cacheFile = resolveDatabaseFile();
                boolean newlyCreated = !cacheFile.exists();
                driver = openDriverWithFallback(cacheFile);
                if (driver == null) {
                    return;
                }

                try {
                    driver.executePragma("PRAGMA temp_store = MEMORY");
                    driver.executePragma("PRAGMA journal_mode = WAL");
                    driver.executePragma("PRAGMA synchronous = NORMAL");
                } catch (Throwable ignored) {
                }

                int version = driver.queryInt("PRAGMA user_version");
                if (newlyCreated || version == 0) {
                    createTablesLocked(driver);
                    driver.executeSql("PRAGMA user_version = " + SCHEMA_VERSION);
                } else if (version < SCHEMA_VERSION) {
                    migrateLocked(driver, version, SCHEMA_VERSION);
                    driver.executeSql("PRAGMA user_version = " + SCHEMA_VERSION);
                }
            } catch (Throwable t) {
                FileLog.e("EveStorage: openDatabase failed", t);
                EveErrorReporter.report("EveStorage", "openDatabase failed", t);
            } finally {
                openSync.countDown();
            }
        }
    }

    @Nullable
    private DbDriver openDriverWithFallback(File dbFile) throws Exception {
        try {
            SQLiteDatabase nativeDb = new SQLiteDatabase(dbFile.getPath());
            usingJvmFallback = false;
            return new TelegramNativeDriver(nativeDb);
        } catch (UnsatisfiedLinkError | NoClassDefFoundError | ExceptionInInitializerError jniMissing) {
            // Native libtmessages.so is absent in Robolectric/JVM tests; fall back cleanly.
            return openJvmFallbackDriver(dbFile);
        } catch (NullPointerException npe) {
            // Plain @RunWith(JUnit4.class) tests leave ApplicationLoader.applicationContext null,
            // causing SQLiteDatabase.<init> -> getFilesDirFixed() to throw NPE before JNI loads.
            if (isJvmUnitTestEnv()) {
                return openJvmFallbackDriver(dbFile);
            }
            throw npe;
        }
    }

    @Nullable
    private DbDriver openJvmFallbackDriver(File dbFile) {
        usingJvmFallback = true;
        android.database.sqlite.SQLiteDatabase jvmDb = null;
        try {
            jvmDb = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null);
        } catch (Throwable ignored) {
        }
        if (jvmDb == null) {
            // Plain JUnit4 mockable Android stubs return null; operate cleanly in no-disk mode.
            return null;
        }
        return new JvmSqliteFallbackDriver(jvmDb);
    }

    private void createTablesLocked(DbDriver db) throws Exception {
        db.beginTransaction();
        boolean committed = false;
        try {
            createV1TablesSqlLocked(db);
            createV2TablesSqlLocked(db);
            db.setTransactionSuccessful();
            committed = true;
        } finally {
            db.endTransaction(committed);
        }
    }

    private void createV1TablesSqlLocked(DbDriver db) throws Exception {
        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_exams ("
                        + "id TEXT PRIMARY KEY, "
                        + "exam_name TEXT NOT NULL, "
                        + "category TEXT NOT NULL DEFAULT 'General', "
                        + "parent_exam_id TEXT NOT NULL DEFAULT '', "
                        + "publish_mode TEXT NOT NULL DEFAULT 'inherit', "
                        + "time_limit_minutes INTEGER NOT NULL DEFAULT 30, "
                        + "question_count INTEGER NOT NULL DEFAULT 20, "
                        + "test_number TEXT NOT NULL DEFAULT 'Test 1', "
                        + "negative_marking_text TEXT NOT NULL DEFAULT '0', "
                        + "last_generation_time INTEGER NOT NULL DEFAULT 0, "
                        + "display_order INTEGER NOT NULL DEFAULT 0, "
                        + "ai_language TEXT NOT NULL DEFAULT '', "
                        + "pinned INTEGER NOT NULL DEFAULT 0, "
                        + "payload_json TEXT NOT NULL, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_exams_parent_order "
                        + "ON eve_exams (parent_exam_id, display_order, exam_name);");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_tests ("
                        + "id TEXT PRIMARY KEY, "
                        + "exam_id TEXT NOT NULL, "
                        + "exam_name TEXT NOT NULL DEFAULT '', "
                        + "test_number TEXT NOT NULL DEFAULT '', "
                        + "title TEXT NOT NULL DEFAULT '', "
                        + "generated_at INTEGER NOT NULL DEFAULT 0, "
                        + "status TEXT NOT NULL DEFAULT 'paused', "
                        + "question_count INTEGER NOT NULL DEFAULT 0, "
                        + "available_from INTEGER NOT NULL DEFAULT 0, "
                        + "test_kind TEXT NOT NULL DEFAULT 'full', "
                        + "topic_id TEXT NOT NULL DEFAULT '', "
                        + "topic_title TEXT NOT NULL DEFAULT '', "
                        + "cycle_tag TEXT NOT NULL DEFAULT '', "
                        + "time_limit_minutes INTEGER NOT NULL DEFAULT 0, "
                        + "review_status TEXT NOT NULL DEFAULT '', "
                        + "payload_json TEXT NOT NULL, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_tests_exam_kind_gen "
                        + "ON eve_tests (exam_id, test_kind, generated_at);");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_pins ("
                        + "exam_id TEXT PRIMARY KEY, "
                        + "pinned_at INTEGER NOT NULL DEFAULT 0"
                        + ");");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_attempts ("
                        + "id TEXT PRIMARY KEY, "
                        + "exam_id TEXT NOT NULL, "
                        + "exam_name TEXT NOT NULL DEFAULT '', "
                        + "category TEXT NOT NULL DEFAULT 'General', "
                        + "display_name TEXT NOT NULL DEFAULT 'Student', "
                        + "score REAL NOT NULL DEFAULT 0, "
                        + "total INTEGER NOT NULL DEFAULT 0, "
                        + "correct INTEGER NOT NULL DEFAULT 0, "
                        + "wrong INTEGER NOT NULL DEFAULT 0, "
                        + "unattempted INTEGER NOT NULL DEFAULT 0, "
                        + "timestamp INTEGER NOT NULL DEFAULT 0, "
                        + "time_taken_seconds INTEGER NOT NULL DEFAULT 0, "
                        + "counted INTEGER NOT NULL DEFAULT 1, "
                        + "payload_json TEXT NOT NULL"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_attempts_ts "
                        + "ON eve_attempts (timestamp DESC);");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_attempts_exam_ts "
                        + "ON eve_attempts (exam_id, timestamp DESC);");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_sessions ("
                        + "exam_key TEXT PRIMARY KEY, "
                        + "status TEXT NOT NULL DEFAULT 'RUNNING', "
                        + "started_at INTEGER NOT NULL DEFAULT 0, "
                        + "time_limit_seconds INTEGER NOT NULL DEFAULT 0, "
                        + "accumulated_active_seconds INTEGER NOT NULL DEFAULT 0, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0, "
                        + "client_attempt_id TEXT NOT NULL DEFAULT ''"
                        + ");");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_leaderboard_cache ("
                        + "target_key TEXT PRIMARY KEY, "
                        + "payload_json TEXT NOT NULL, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_sync_meta ("
                        + "meta_key TEXT PRIMARY KEY, "
                        + "meta_value TEXT NOT NULL DEFAULT '', "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
    }

    private void createV2TablesSqlLocked(DbDriver db) throws Exception {
        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_broadcasts ("
                        + "id TEXT PRIMARY KEY, "
                        + "title TEXT NOT NULL DEFAULT '', "
                        + "message TEXT NOT NULL DEFAULT '', "
                        + "type TEXT NOT NULL DEFAULT 'announcement', "
                        + "sent_at INTEGER NOT NULL DEFAULT 0, "
                        + "is_pinned INTEGER NOT NULL DEFAULT 0, "
                        + "payload_json TEXT NOT NULL, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_broadcasts_pin_sent "
                        + "ON eve_broadcasts (is_pinned DESC, sent_at DESC);");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_polls ("
                        + "id TEXT PRIMARY KEY, "
                        + "question TEXT NOT NULL DEFAULT '', "
                        + "active INTEGER NOT NULL DEFAULT 1, "
                        + "created_at INTEGER NOT NULL DEFAULT 0, "
                        + "ends_at INTEGER NOT NULL DEFAULT 0, "
                        + "is_quiz INTEGER NOT NULL DEFAULT 1, "
                        + "payload_json TEXT NOT NULL, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_polls_active_created "
                        + "ON eve_polls (active DESC, created_at DESC);");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_banners ("
                        + "id TEXT PRIMARY KEY, "
                        + "image_url TEXT NOT NULL DEFAULT '', "
                        + "media_type TEXT NOT NULL DEFAULT 'image', "
                        + "sort_order INTEGER NOT NULL DEFAULT 0, "
                        + "active INTEGER NOT NULL DEFAULT 1, "
                        + "payload_json TEXT NOT NULL, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_banners_order "
                        + "ON eve_banners (sort_order ASC, id ASC);");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_bookmarks ("
                        + "question_id TEXT PRIMARY KEY, "
                        + "exam_id TEXT NOT NULL DEFAULT '', "
                        + "exam_name TEXT NOT NULL DEFAULT '', "
                        + "question_number INTEGER NOT NULL DEFAULT 1, "
                        + "bookmarked_at INTEGER NOT NULL DEFAULT 0, "
                        + "personal_note TEXT NOT NULL DEFAULT '', "
                        + "note_updated_at INTEGER NOT NULL DEFAULT 0, "
                        + "payload_json TEXT NOT NULL, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_bookmarks_time "
                        + "ON eve_bookmarks (bookmarked_at DESC);");

        db.executeSql(
                "CREATE TABLE IF NOT EXISTS eve_kv_cache ("
                        + "cache_key TEXT PRIMARY KEY, "
                        + "cache_value TEXT NOT NULL DEFAULT '', "
                        + "user_scoped INTEGER NOT NULL DEFAULT 0, "
                        + "updated_at INTEGER NOT NULL DEFAULT 0"
                        + ");");
        db.executeSql(
                "CREATE INDEX IF NOT EXISTS idx_eve_kv_user_scoped "
                        + "ON eve_kv_cache (user_scoped);");
    }

    private void migrateLocked(DbDriver db, int fromVersion, int toVersion) throws Exception {
        db.beginTransaction();
        boolean committed = false;
        try {
            if (fromVersion < 1) {
                createV1TablesSqlLocked(db);
            }
            if (fromVersion < 2 && toVersion >= 2) {
                createV2TablesSqlLocked(db);
            }
            db.setTransactionSuccessful();
            committed = true;
        } finally {
            db.endTransaction(committed);
        }
    }

    public int getSchemaVersion() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return 0;
            try {
                return driver.queryInt("PRAGMA user_version");
            } catch (Throwable t) {
                return 0;
            }
        }
    }

    @NonNull
    public String getSyncVersion() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return "";
            try {
                String val = driver.queryString(
                        "SELECT meta_value FROM eve_sync_meta WHERE meta_key = ?",
                        META_SYNC_VERSION);
                return val != null ? val.trim() : "";
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "getSyncVersion failed", t);
                return "";
            }
        }
    }

    public long getLastSyncAtMs() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return 0L;
            try {
                String val = driver.queryString(
                        "SELECT meta_value FROM eve_sync_meta WHERE meta_key = ?",
                        META_LAST_SYNC_AT);
                return val != null && !val.trim().isEmpty() ? Long.parseLong(val.trim()) : 0L;
            } catch (Throwable t) {
                return 0L;
            }
        }
    }

    public void setSyncVersion(@Nullable String version) {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                setSyncMetaLocked(META_SYNC_VERSION, version != null ? version.trim() : "", System.currentTimeMillis());
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "setSyncVersion failed", t);
            }
        }
    }

    public void clearSyncVersion() {
        setSyncVersion("");
    }

    private void setSyncMetaLocked(String key, String value, long nowMs) throws Exception {
        driver.executeSql(
                "INSERT INTO eve_sync_meta (meta_key, meta_value, updated_at) VALUES (?, ?, ?) "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value, updated_at = excluded.updated_at",
                key,
                value != null ? value : "",
                nowMs);
    }

    public void applySyncSnapshot(
            @Nullable String version,
            @Nullable JSONArray examsArr,
            @Nullable JSONArray testsArr,
            @Nullable JSONArray pinsArr,
            @Nullable JSONArray attemptsArr,
            @Nullable JSONArray sessionsArr) {
        applySyncSnapshot(version, examsArr, testsArr, pinsArr, attemptsArr, sessionsArr,
                null, null, null, null, null);
    }

    public void applySyncSnapshot(
            @Nullable String version,
            @Nullable JSONArray examsArr,
            @Nullable JSONArray testsArr,
            @Nullable JSONArray pinsArr,
            @Nullable JSONArray attemptsArr,
            @Nullable JSONArray sessionsArr,
            @Nullable JSONArray broadcastsArr,
            @Nullable JSONArray pollsArr,
            @Nullable JSONArray bannersArr,
            @Nullable JSONArray bookmarksArr,
            @Nullable JSONObject appConfigJson) {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            long now = System.currentTimeMillis();
            boolean committed = false;
            try {
                driver.beginTransaction();
                if (pinsArr != null) {
                    replacePinsLocked(pinsArr, now);
                }
                if (examsArr != null) {
                    replaceExamsLocked(examsArr, now);
                }
                if (testsArr != null) {
                    replaceAllTestsLocked(testsArr, now);
                }
                if (attemptsArr != null) {
                    replaceAttemptsLocked(attemptsArr);
                }
                if (sessionsArr != null) {
                    replaceSessionsLocked(sessionsArr);
                }
                if (broadcastsArr != null) {
                    replaceBroadcastsLocked(broadcastsArr, now);
                }
                if (pollsArr != null) {
                    replacePollsLocked(pollsArr, now);
                }
                if (bannersArr != null) {
                    replaceBannersLocked(bannersArr, now);
                }
                if (bookmarksArr != null) {
                    replaceBookmarksLocked(bookmarksArr, now);
                }
                if (appConfigJson != null) {
                    saveKvCacheLocked(KV_APP_CONFIG, appConfigJson.toString(), false, now);
                }
                if (version != null && !version.trim().isEmpty()) {
                    setSyncMetaLocked(META_SYNC_VERSION, version.trim(), now);
                }
                setSyncMetaLocked(META_LAST_SYNC_AT, String.valueOf(now), now);
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                FileLog.e("EveStorage: applySyncSnapshot failed", t);
                EveErrorReporter.report("EveStorage", "applySyncSnapshot failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public void saveCatalogSnapshot(
            @Nullable JSONArray examsArr,
            @Nullable JSONArray testsArr,
            @Nullable Set<String> pins) {
        JSONArray pinsArr = null;
        if (pins != null) {
            pinsArr = new JSONArray();
            for (String p : pins) {
                if (p != null && !p.trim().isEmpty()) {
                    pinsArr.put(p.trim());
                }
            }
        }
        applySyncSnapshot(null, examsArr, testsArr, pinsArr, null, null);
    }

    private void replaceExamsLocked(@NonNull JSONArray examsArr, long now) throws Exception {
        driver.executeSql("DELETE FROM eve_exams");
        for (int i = 0; i < examsArr.length(); i++) {
            JSONObject obj = examsArr.optJSONObject(i);
            if (obj == null) continue;
            String id = obj.optString("id", "").trim();
            if (id.isEmpty()) continue;
            JSONObject sanitized = sanitizeExamJson(obj);
            driver.executeSql(
                    "INSERT OR REPLACE INTO eve_exams ("
                            + "id, exam_name, category, parent_exam_id, publish_mode, "
                            + "time_limit_minutes, question_count, test_number, negative_marking_text, "
                            + "last_generation_time, display_order, ai_language, pinned, payload_json, updated_at"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id,
                    obj.optString("examName", ""),
                    obj.optString("category", "General"),
                    obj.optString("parentExamId", ""),
                    obj.optString("publishMode", "inherit"),
                    obj.optInt("timeLimitMinutes", 30),
                    obj.optInt("questionCount", 20),
                    obj.optString("testNumber", "Test 1"),
                    obj.optString("negativeMarkingText", "0"),
                    obj.optLong("lastGenerationTime", 0L),
                    obj.optInt("displayOrder", 0),
                    obj.optString("aiLanguage", obj.optString("ai_language", "")),
                    0,
                    sanitized.toString(),
                    now);
        }
    }

    private void replaceAllTestsLocked(@NonNull JSONArray testsArr, long now) throws Exception {
        driver.executeSql("DELETE FROM eve_tests");
        insertTestsLocked(testsArr, now);
    }

    private void insertTestsLocked(@NonNull JSONArray testsArr, long now) throws Exception {
        for (int i = 0; i < testsArr.length(); i++) {
            JSONObject obj = testsArr.optJSONObject(i);
            if (obj == null) continue;
            String id = obj.optString("id", "").trim();
            if (id.isEmpty()) continue;
            JSONObject sanitized = sanitizeTestJson(obj);
            driver.executeSql(
                    "INSERT OR REPLACE INTO eve_tests ("
                            + "id, exam_id, exam_name, test_number, title, generated_at, status, "
                            + "question_count, available_from, test_kind, topic_id, topic_title, "
                            + "cycle_tag, time_limit_minutes, review_status, payload_json, updated_at"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id,
                    obj.optString("examId", ""),
                    obj.optString("examName", ""),
                    obj.optString("testNumber", ""),
                    obj.optString("title", ""),
                    obj.optLong("generatedAt", 0L),
                    obj.optString("status", "paused"),
                    obj.optInt("questionCount", 0),
                    obj.optLong("availableFrom", 0L),
                    obj.optString("testKind", "full"),
                    obj.optString("topicId", ""),
                    obj.optString("topicTitle", ""),
                    obj.optString("cycleTag", ""),
                    obj.optInt("timeLimitMinutes", obj.optInt("time_limit_minutes", 0)),
                    obj.optString("reviewStatus", ""),
                    sanitized.toString(),
                    now);
        }
    }

    private void replacePinsLocked(@NonNull JSONArray pinsArr, long now) throws Exception {
        driver.executeSql("DELETE FROM eve_pins");
        for (int i = 0; i < pinsArr.length(); i++) {
            String examId = pinsArr.optString(i, "").trim();
            if (!examId.isEmpty()) {
                driver.executeSql(
                        "INSERT OR REPLACE INTO eve_pins (exam_id, pinned_at) VALUES (?, ?)",
                        examId,
                        now);
            }
        }
    }

    private void replaceAttemptsLocked(@NonNull JSONArray attemptsArr) throws Exception {
        driver.executeSql("DELETE FROM eve_attempts");
        for (int i = 0; i < attemptsArr.length(); i++) {
            JSONObject obj = attemptsArr.optJSONObject(i);
            if (obj == null) continue;
            upsertAttemptObjectLocked(obj);
        }
    }

    private void upsertAttemptObjectLocked(@NonNull JSONObject obj) throws Exception {
        String id = obj.optString("id", obj.optString("attemptId", "")).trim();
        if (id.isEmpty()) {
            id = obj.optString("examId", "") + "_" + obj.optLong("timestamp", System.currentTimeMillis());
        }
        driver.executeSql(
                "INSERT OR REPLACE INTO eve_attempts ("
                        + "id, exam_id, exam_name, category, display_name, score, total, "
                        + "correct, wrong, unattempted, timestamp, time_taken_seconds, counted, payload_json"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id,
                obj.optString("examId", ""),
                obj.optString("examName", "Mock Test"),
                obj.optString("category", "General"),
                obj.optString("displayName", "Student"),
                obj.optDouble("score", 0.0),
                obj.optInt("total", 0),
                obj.optInt("correct", 0),
                obj.optInt("wrong", 0),
                obj.optInt("unattempted", 0),
                obj.optLong("timestamp", 0L),
                obj.optInt("timeTakenSeconds", 0),
                obj.optInt("counted", 1),
                obj.toString());
    }

    private void replaceSessionsLocked(@NonNull JSONArray sessionsArr) throws Exception {
        driver.executeSql("DELETE FROM eve_sessions");
        for (int i = 0; i < sessionsArr.length(); i++) {
            JSONObject obj = sessionsArr.optJSONObject(i);
            if (obj == null) continue;
            String examKey = obj.optString("examId", obj.optString("exam_key", "")).trim();
            if (examKey.isEmpty()) continue;
            long startedAt = obj.optLong("startedAt", obj.optLong("started_at", 0L));
            int limitSec = obj.optInt("timeLimitSeconds", obj.optInt("time_limit_seconds", 0));
            int accumSec = obj.optInt("accumulatedActiveSeconds", obj.optInt("accumulated_active_seconds", 0));
            long updatedAt = obj.optLong("updatedAt", Math.max(startedAt, obj.optLong("lastResumedAt", obj.optLong("last_resumed_at", 0L))));
            String status = obj.optString("status", "RUNNING").trim();
            if (status.isEmpty()) status = "RUNNING";
            String cid = obj.optString("clientAttemptId", obj.optString("session_instance_id", ""));
            driver.executeSql(
                    "INSERT OR REPLACE INTO eve_sessions ("
                            + "exam_key, status, started_at, time_limit_seconds, "
                            + "accumulated_active_seconds, updated_at, client_attempt_id"
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?)",
                    examKey,
                    status,
                    startedAt,
                    limitSec,
                    accumSec,
                    updatedAt,
                    cid);
        }
    }

    /**
     * Strips any raw question payloads / answer keys before storing test metadata.
     */
    @NonNull
    private static JSONObject sanitizeTestJson(@NonNull JSONObject obj) {
        try {
            JSONObject copy = new JSONObject(obj.toString());
            copy.remove("questions");
            copy.remove("questions_json");
            copy.remove("questionsJson");
            copy.remove("correctAnswer");
            copy.remove("correct_answer");
            return copy;
        } catch (Throwable ignored) {
            return obj;
        }
    }

    /**
     * Strips any question bank payloads or admin prompts before storing exam catalog rows.
     */
    @NonNull
    private static JSONObject sanitizeExamJson(@NonNull JSONObject obj) {
        try {
            JSONObject copy = new JSONObject(obj.toString());
            copy.remove("questions");
            copy.remove("questions_json");
            copy.remove("questionsJson");
            copy.remove("generationPrompt");
            copy.remove("aiPrompt");
            copy.remove("customPromptNotes");
            return copy;
        } catch (Throwable ignored) {
            return obj;
        }
    }

    @NonNull
    public JSONArray loadExamsJson() {
        ensureOpened();
        synchronized (dbLock) {
            JSONArray out = new JSONArray();
            if (driver == null) return out;
            try {
                List<String> payloads = driver.queryStrings(
                        "SELECT payload_json FROM eve_exams ORDER BY display_order ASC, exam_name ASC");
                for (String raw : payloads) {
                    if (raw != null && !raw.isEmpty()) {
                        out.put(new JSONObject(raw));
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadExamsJson failed", t);
            }
            return out;
        }
    }

    @NonNull
    public JSONArray loadTestsJson() {
        ensureOpened();
        synchronized (dbLock) {
            JSONArray out = new JSONArray();
            if (driver == null) return out;
            try {
                List<String> payloads = driver.queryStrings(
                        "SELECT payload_json FROM eve_tests ORDER BY generated_at ASC");
                for (String raw : payloads) {
                    if (raw != null && !raw.isEmpty()) {
                        out.put(new JSONObject(raw));
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadTestsJson failed", t);
            }
            return out;
        }
    }

    @NonNull
    public List<EveExamModels.GeneratedTestSummary> loadTestsForExam(@Nullable String examId) {
        if (examId == null || examId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return Collections.emptyList();
            try {
                JSONArray arr = new JSONArray();
                List<String> payloads = driver.queryStrings(
                        "SELECT payload_json FROM eve_tests WHERE exam_id = ? ORDER BY generated_at ASC",
                        examId.trim());
                for (String raw : payloads) {
                    if (raw != null && !raw.isEmpty()) {
                        arr.put(new JSONObject(raw));
                    }
                }
                return Collections.unmodifiableList(EveExamRepository.parseGeneratedTests(arr));
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadTestsForExam failed", t);
                return Collections.emptyList();
            }
        }
    }

    public void replaceTestsForExam(@Nullable String examId, @Nullable JSONArray testsArr) {
        if (examId == null || examId.trim().isEmpty() || testsArr == null) {
            return;
        }
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            long now = System.currentTimeMillis();
            boolean committed = false;
            try {
                driver.beginTransaction();
                driver.executeSql("DELETE FROM eve_tests WHERE exam_id = ?", examId.trim());
                insertTestsLocked(testsArr, now);
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "replaceTestsForExam failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @NonNull
    public Set<String> loadPinnedExamIds() {
        ensureOpened();
        synchronized (dbLock) {
            Set<String> out = new HashSet<>();
            if (driver == null) return out;
            try {
                List<String> ids = driver.queryStrings("SELECT exam_id FROM eve_pins");
                for (String id : ids) {
                    if (id != null && !id.trim().isEmpty()) {
                        out.add(id.trim());
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadPinnedExamIds failed", t);
            }
            return out;
        }
    }

    public void savePinnedExamIds(@Nullable Set<String> pins) {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            long now = System.currentTimeMillis();
            boolean committed = false;
            try {
                driver.beginTransaction();
                driver.executeSql("DELETE FROM eve_pins");
                if (pins != null) {
                    for (String id : pins) {
                        if (id != null && !id.trim().isEmpty()) {
                            driver.executeSql(
                                    "INSERT OR REPLACE INTO eve_pins (exam_id, pinned_at) VALUES (?, ?)",
                                    id.trim(),
                                    now);
                        }
                    }
                }
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "savePinnedExamIds failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @NonNull
    public List<EveExamModels.AttemptResult> loadAttempts() {
        return loadAttempts(0);
    }

    @NonNull
    public List<EveExamModels.AttemptResult> loadAttempts(int limit) {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return Collections.emptyList();
            try {
                JSONArray arr = new JSONArray();
                List<String> payloads = limit > 0
                        ? driver.queryStrings(
                                "SELECT payload_json FROM eve_attempts ORDER BY timestamp DESC LIMIT " + Math.max(1, Math.min(limit, 500)))
                        : driver.queryStrings(
                                "SELECT payload_json FROM eve_attempts ORDER BY timestamp DESC");
                for (String raw : payloads) {
                    if (raw != null && !raw.isEmpty()) {
                        arr.put(new JSONObject(raw));
                    }
                }
                return Collections.unmodifiableList(EveExamRepository.parseAttemptHistory(arr));
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadAttempts failed", t);
                return Collections.emptyList();
            }
        }
    }

    public void replaceAttempts(@Nullable JSONArray attemptsArr) {
        if (attemptsArr == null) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            boolean committed = false;
            try {
                driver.beginTransaction();
                replaceAttemptsLocked(attemptsArr);
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "replaceAttempts failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static JSONObject buildAttemptJsonFromModel(@NonNull EveExamModels.AttemptResult result) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("id", result.attemptId);
        obj.put("examId", result.examId);
        obj.put("examName", result.examName);
        obj.put("category", result.category);
        obj.put("displayName", result.displayName);
        obj.put("score", result.score);
        obj.put("total", result.total);
        obj.put("correct", result.correct);
        obj.put("wrong", result.wrong);
        obj.put("unattempted", result.unattempted);
        obj.put("timestamp", result.timestampMs);
        obj.put("timeTakenSeconds", result.timeTakenSeconds);
        obj.put("counted", result.counted);
        return obj;
    }

    public boolean upsertAttemptChecked(@Nullable EveExamModels.AttemptResult result, @Nullable JSONObject rawDataObj) {
        if (result == null && rawDataObj == null) return false;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            boolean txActive = false;
            try {
                driver.beginTransaction();
                txActive = true;
                if (rawDataObj != null) {
                    upsertAttemptObjectLocked(rawDataObj);
                } else {
                    upsertAttemptObjectLocked(buildAttemptJsonFromModel(result));
                }
                txActive = false;
                commitTransactionCheckedLocked();
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "upsertAttempt failed", t);
                if (txActive) {
                    try {
                        driver.endTransaction(false);
                    } catch (Throwable rollbackErr) {
                        EveErrorReporter.report("EveStorage", "upsertAttempt rollback failed", rollbackErr);
                    }
                }
                return false;
            }
        }
    }

    public void upsertAttempt(@Nullable EveExamModels.AttemptResult result, @Nullable JSONObject rawDataObj) {
        upsertAttemptChecked(result, rawDataObj);
    }

    @NonNull
    public Map<String, EveExamModels.AttemptSessionSummary> loadSessions() {
        ensureOpened();
        synchronized (dbLock) {
            Map<String, EveExamModels.AttemptSessionSummary> out = new LinkedHashMap<>();
            if (driver == null) return out;
            try {
                List<EveExamModels.AttemptSessionSummary> rows = driver.queryRows(
                        "SELECT exam_key, status, started_at, time_limit_seconds, "
                                + "accumulated_active_seconds, updated_at, client_attempt_id "
                                + "FROM eve_sessions ORDER BY updated_at DESC",
                        null,
                        cursor -> new EveExamModels.AttemptSessionSummary(
                                cursor.stringValue(0),
                                cursor.stringValue(1),
                                cursor.longValue(2),
                                cursor.intValue(3),
                                cursor.intValue(4),
                                cursor.longValue(5),
                                cursor.stringValue(6),
                                false));
                for (EveExamModels.AttemptSessionSummary s : rows) {
                    if (s != null && !s.examId.isEmpty()) {
                        out.put(s.examId, s);
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadSessions failed", t);
            }
            return Collections.unmodifiableMap(out);
        }
    }

    public void replaceSessions(@Nullable JSONArray sessionsArr) {
        if (sessionsArr == null) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            boolean committed = false;
            try {
                driver.beginTransaction();
                replaceSessionsLocked(sessionsArr);
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "replaceSessions failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public void upsertSession(@Nullable EveExamModels.AttemptSessionSummary session) {
        if (session == null || session.examId.trim().isEmpty()) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql(
                        "INSERT OR REPLACE INTO eve_sessions ("
                                + "exam_key, status, started_at, time_limit_seconds, "
                                + "accumulated_active_seconds, updated_at, client_attempt_id"
                                + ") VALUES (?, ?, ?, ?, ?, ?, ?)",
                        session.examId.trim(),
                        session.status,
                        session.startedAtMs,
                        session.timeLimitSeconds,
                        session.accumulatedActiveSeconds,
                        session.updatedAtMs,
                        session.clientAttemptId);
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "upsertSession failed", t);
            }
        }
    }

    public void deleteSession(@Nullable String examKey) {
        if (examKey == null || examKey.trim().isEmpty()) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql("DELETE FROM eve_sessions WHERE exam_key = ?", examKey.trim());
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "deleteSession failed", t);
            }
        }
    }

    /**
     * Deletes a local session row ONLY when both examKey and clientAttemptId match exactly
     * so closing/clearing one attempt can never remove a newer session for the same exam.
     */
    public boolean deleteSessionIfMatching(@Nullable String examKey, @Nullable String expectedClientAttemptId) {
        String cleanKey = examKey != null ? examKey.trim() : "";
        String cleanCid = expectedClientAttemptId != null ? expectedClientAttemptId.trim() : "";
        if (cleanKey.isEmpty() || cleanCid.isEmpty()) return false;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            try {
                driver.executeSql(
                        "DELETE FROM eve_sessions WHERE exam_key = ? AND client_attempt_id = ?",
                        cleanKey,
                        cleanCid);
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "deleteSessionIfMatching failed", t);
                return false;
            }
        }
    }

    public void saveLeaderboardJson(@Nullable String targetKey, @Nullable String payloadJson) {
        if (targetKey == null || targetKey.trim().isEmpty() || payloadJson == null) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql(
                        "INSERT OR REPLACE INTO eve_leaderboard_cache (target_key, payload_json, updated_at) VALUES (?, ?, ?)",
                        targetKey.trim(),
                        payloadJson,
                        System.currentTimeMillis());
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "saveLeaderboardJson failed", t);
            }
        }
    }

    @NonNull
    public String loadLeaderboardJson(@Nullable String targetKey) {
        if (targetKey == null || targetKey.trim().isEmpty()) return "";
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return "";
            try {
                String raw = driver.queryString(
                        "SELECT payload_json FROM eve_leaderboard_cache WHERE target_key = ?",
                        targetKey.trim());
                return raw != null ? raw : "";
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadLeaderboardJson failed", t);
                return "";
            }
        }
    }

    public void invalidateLeaderboard(@Nullable String targetKey) {
        if (targetKey == null || targetKey.trim().isEmpty()) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql("DELETE FROM eve_leaderboard_cache WHERE target_key = ?", targetKey.trim());
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "invalidateLeaderboard failed", t);
            }
        }
    }

    public void invalidateAllLeaderboards() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql("DELETE FROM eve_leaderboard_cache");
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "invalidateAllLeaderboards failed", t);
            }
        }
    }

    private void replaceBroadcastsLocked(@NonNull JSONArray arr, long now) throws Exception {
        driver.executeSql("DELETE FROM eve_broadcasts");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String id = obj.optString("id", "").trim();
            if (id.isEmpty()) continue;
            int pinned = obj.optBoolean("isPinned", obj.optInt("is_pinned", 0) == 1) ? 1 : 0;
            long sentAt = obj.optLong("sentAt", obj.optLong("sent_at", 0L));
            driver.executeSql(
                    "INSERT OR REPLACE INTO eve_broadcasts "
                            + "(id, title, message, type, sent_at, is_pinned, payload_json, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    id,
                    obj.optString("title", ""),
                    obj.optString("message", ""),
                    obj.optString("type", "announcement"),
                    sentAt,
                    pinned,
                    obj.toString(),
                    now);
        }
    }

    private void replacePollsLocked(@NonNull JSONArray arr, long now) throws Exception {
        driver.executeSql("DELETE FROM eve_polls");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String id = obj.optString("id", "").trim();
            if (id.isEmpty()) continue;
            int active = obj.optBoolean("active", obj.optBoolean("isActive", obj.optInt("is_active", 1) == 1)) ? 1 : 0;
            int isQuiz = obj.optBoolean("isQuiz", obj.optInt("is_quiz", 1) == 1) ? 1 : 0;
            driver.executeSql(
                    "INSERT OR REPLACE INTO eve_polls "
                            + "(id, question, active, created_at, ends_at, is_quiz, payload_json, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    id,
                    obj.optString("question", ""),
                    active,
                    obj.optLong("createdAt", obj.optLong("created_at", 0L)),
                    obj.optLong("endsAt", obj.optLong("ends_at", 0L)),
                    isQuiz,
                    obj.toString(),
                    now);
        }
    }

    private void replaceBannersLocked(@NonNull JSONArray arr, long now) throws Exception {
        driver.executeSql("DELETE FROM eve_banners");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String id = obj.optString("id", "").trim();
            if (id.isEmpty()) continue;
            int active = obj.optBoolean("active", obj.optInt("active", 1) == 1) ? 1 : 0;
            int sortOrder = obj.optInt("order", obj.optInt("sortOrder", obj.optInt("sort_order", i)));
            driver.executeSql(
                    "INSERT OR REPLACE INTO eve_banners "
                            + "(id, image_url, media_type, sort_order, active, payload_json, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    id,
                    obj.optString("imageUrl", obj.optString("image_url", "")),
                    obj.optString("mediaType", obj.optString("media_type", "image")),
                    sortOrder,
                    active,
                    obj.toString(),
                    now);
        }
    }

    private void replaceBookmarksLocked(@NonNull JSONArray arr, long now) throws Exception {
        driver.executeSql("DELETE FROM eve_bookmarks");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String qId = obj.optString("questionId", obj.optString("question_id", obj.optString("id", ""))).trim();
            if (qId.isEmpty()) continue;
            driver.executeSql(
                    "INSERT OR REPLACE INTO eve_bookmarks "
                            + "(question_id, exam_id, exam_name, question_number, bookmarked_at, personal_note, note_updated_at, payload_json, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    qId,
                    obj.optString("examId", obj.optString("exam_id", "")),
                    obj.optString("examName", obj.optString("exam_name", "")),
                    obj.optInt("questionNumber", obj.optInt("question_number", i + 1)),
                    obj.optLong("bookmarkedAt", obj.optLong("bookmarked_at", 0L)),
                    obj.optString("personalNote", obj.optString("personal_note", "")),
                    obj.optLong("noteUpdatedAt", obj.optLong("note_updated_at", 0L)),
                    obj.toString(),
                    now);
        }
    }

    private void saveKvCacheLocked(@NonNull String key, @NonNull String value, boolean userScoped, long now) throws Exception {
        driver.executeSql(
                "INSERT OR REPLACE INTO eve_kv_cache (cache_key, cache_value, user_scoped, updated_at) VALUES (?, ?, ?, ?)",
                key,
                value,
                userScoped ? 1 : 0,
                now);
    }

    @NonNull
    private JSONArray loadPayloadArrayLocked(@NonNull String sql, String tag) {
        JSONArray out = new JSONArray();
        if (driver == null) return out;
        try {
            List<String> payloads = driver.queryStrings(sql);
            for (String raw : payloads) {
                if (raw != null && !raw.isEmpty()) {
                    out.put(new JSONObject(raw));
                }
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveStorage", tag + " failed", t);
        }
        return out;
    }

    public void saveBroadcasts(@Nullable JSONArray arr) {
        if (arr == null) return;
        runArrayReplaceTransaction(arr, true, false, false, false, "saveBroadcasts");
    }

    @NonNull
    public JSONArray loadBroadcastsJson() {
        ensureOpened();
        synchronized (dbLock) {
            return loadPayloadArrayLocked(
                    "SELECT payload_json FROM eve_broadcasts ORDER BY is_pinned DESC, sent_at DESC",
                    "loadBroadcastsJson");
        }
    }

    public void clearBroadcasts() {
        executeSimpleDelete("DELETE FROM eve_broadcasts", "clearBroadcasts");
    }

    public void savePolls(@Nullable JSONArray arr) {
        if (arr == null) return;
        runArrayReplaceTransaction(arr, false, true, false, false, "savePolls");
    }

    @NonNull
    public JSONArray loadPollsJson() {
        ensureOpened();
        synchronized (dbLock) {
            return loadPayloadArrayLocked(
                    "SELECT payload_json FROM eve_polls ORDER BY active DESC, created_at DESC",
                    "loadPollsJson");
        }
    }

    public void clearPolls() {
        executeSimpleDelete("DELETE FROM eve_polls", "clearPolls");
    }

    public void saveBanners(@Nullable JSONArray arr) {
        if (arr == null) return;
        runArrayReplaceTransaction(arr, false, false, true, false, "saveBanners");
    }

    @NonNull
    public JSONArray loadBannersJson() {
        ensureOpened();
        synchronized (dbLock) {
            return loadPayloadArrayLocked(
                    "SELECT payload_json FROM eve_banners ORDER BY sort_order ASC, id ASC",
                    "loadBannersJson");
        }
    }

    public void clearBanners() {
        executeSimpleDelete("DELETE FROM eve_banners", "clearBanners");
    }

    public void saveBookmarks(@Nullable JSONArray arr) {
        if (arr == null) return;
        runArrayReplaceTransaction(arr, false, false, false, true, "saveBookmarks");
    }

    @NonNull
    public JSONArray loadBookmarksJson() {
        ensureOpened();
        synchronized (dbLock) {
            return loadPayloadArrayLocked(
                    "SELECT payload_json FROM eve_bookmarks ORDER BY bookmarked_at DESC",
                    "loadBookmarksJson");
        }
    }

    public void updateBookmarkNoteLocal(@Nullable String questionId, @Nullable String note, long updatedAtMs) {
        if (questionId == null || questionId.trim().isEmpty()) return;
        final String cleanId = questionId.trim();
        final String safeNote = note != null ? note : "";
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                String existingRaw = driver.queryString(
                        "SELECT payload_json FROM eve_bookmarks WHERE question_id = ?", cleanId);
                if (existingRaw == null || existingRaw.isEmpty()) return;
                JSONObject obj = new JSONObject(existingRaw);
                obj.put("personalNote", safeNote);
                obj.put("noteUpdatedAt", updatedAtMs);
                driver.executeSql(
                        "UPDATE eve_bookmarks SET personal_note = ?, note_updated_at = ?, payload_json = ?, updated_at = ? WHERE question_id = ?",
                        safeNote, updatedAtMs, obj.toString(), System.currentTimeMillis(), cleanId);
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "updateBookmarkNoteLocal failed", t);
            }
        }
    }

    public void deleteBookmarkLocal(@Nullable String questionId) {
        if (questionId == null || questionId.trim().isEmpty()) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql("DELETE FROM eve_bookmarks WHERE question_id = ?", questionId.trim());
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "deleteBookmarkLocal failed", t);
            }
        }
    }

    public boolean saveKvCacheChecked(@Nullable String key, @Nullable String value, boolean userScoped) {
        if (key == null || key.trim().isEmpty() || value == null) return false;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            try {
                saveKvCacheLocked(key.trim(), value, userScoped, System.currentTimeMillis());
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "saveKvCache failed for " + key, t);
                return false;
            }
        }
    }

    public void saveKvCache(@Nullable String key, @Nullable String value, boolean userScoped) {
        saveKvCacheChecked(key, value, userScoped);
    }

    @NonNull
    public String loadKvCache(@Nullable String key) {
        if (key == null || key.trim().isEmpty()) return "";
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return "";
            try {
                String raw = driver.queryString(
                        "SELECT cache_value FROM eve_kv_cache WHERE cache_key = ?", key.trim());
                return raw != null ? raw : "";
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "loadKvCache failed for " + key, t);
                return "";
            }
        }
    }

    public boolean deleteKvCacheChecked(@Nullable String key) {
        if (key == null || key.trim().isEmpty()) return false;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            try {
                driver.executeSql("DELETE FROM eve_kv_cache WHERE cache_key = ?", key.trim());
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "deleteKvCacheChecked failed for " + key, t);
                return false;
            }
        }
    }

    public void deleteKvCache(@Nullable String key) {
        deleteKvCacheChecked(key);
    }

    public void deleteKvCacheByPrefix(@Nullable String prefix) {
        if (prefix == null || prefix.trim().isEmpty()) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql("DELETE FROM eve_kv_cache WHERE cache_key LIKE ?", prefix.trim() + "%");
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "deleteKvCacheByPrefix failed", t);
            }
        }
    }

    @NonNull
    public String getOrCreateBannerInstallationId() {
        synchronized (dbLock) {
            String existing = loadKvCache(KV_BANNER_INSTALLATION_ID).trim();
            if (!existing.isEmpty()) {
                return existing;
            }
            String generated = java.util.UUID.randomUUID().toString();
            saveKvCache(KV_BANNER_INSTALLATION_ID, generated, false);
            return generated;
        }
    }

    @NonNull
    public static String getIstDateString(long epochMs) {
        java.util.Calendar cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Kolkata"), java.util.Locale.US);
        cal.setTimeInMillis(epochMs);
        return String.format(
                java.util.Locale.US,
                "%04d-%02d-%02d",
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH));
    }

    public boolean isBannerFrequencyCapped(
            @Nullable String bannerId,
            int capVersion,
            int maxImpressionsPerDevice,
            @Nullable String frequencyWindow,
            long nowMs) {
        if (bannerId == null || bannerId.trim().isEmpty() || maxImpressionsPerDevice <= 0) {
            return false;
        }
        String cleanId = bannerId.trim();
        int safeCapVersion = Math.max(1, capVersion);
        boolean isDaily = "daily".equalsIgnoreCase(frequencyWindow);
        String todayIst = getIstDateString(nowMs);
        synchronized (dbLock) {
            String raw = loadKvCache(KV_BANNER_CAP_STATE);
            if (raw.isEmpty()) return false;
            try {
                JSONObject root = new JSONObject(raw);
                JSONObject rec = root.optJSONObject(cleanId);
                if (rec == null) return false;
                int storedVer = rec.optInt("capVersion", 1);
                if (storedVer != safeCapVersion) {
                    return false;
                }
                int shown = rec.optInt("shownCount", 0);
                String lastDate = rec.optString("lastShownDateIst", "");
                if (isDaily) {
                    if (!todayIst.equals(lastDate)) {
                        return false;
                    }
                    return shown >= maxImpressionsPerDevice;
                }
                return shown >= maxImpressionsPerDevice;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    public void recordBannerImpressionLocal(
            @Nullable String bannerId,
            int capVersion,
            @Nullable String frequencyWindow,
            long nowMs) {
        if (bannerId == null || bannerId.trim().isEmpty()) return;
        String cleanId = bannerId.trim();
        int safeCapVersion = Math.max(1, capVersion);
        boolean isDaily = "daily".equalsIgnoreCase(frequencyWindow);
        String todayIst = getIstDateString(nowMs);
        synchronized (dbLock) {
            try {
                String raw = loadKvCache(KV_BANNER_CAP_STATE);
                JSONObject root = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
                JSONObject rec = root.optJSONObject(cleanId);
                int nextCount;
                if (rec == null || rec.optInt("capVersion", 1) != safeCapVersion) {
                    nextCount = 1;
                } else if (isDaily && !todayIst.equals(rec.optString("lastShownDateIst", ""))) {
                    nextCount = 1;
                } else {
                    nextCount = Math.max(0, rec.optInt("shownCount", 0)) + 1;
                }
                JSONObject updated = new JSONObject();
                updated.put("capVersion", safeCapVersion);
                updated.put("shownCount", nextCount);
                updated.put("lastShownDateIst", todayIst);
                root.put(cleanId, updated);
                saveKvCache(KV_BANNER_CAP_STATE, root.toString(), false);
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "recordBannerImpressionLocal failed", t);
            }
        }
    }

    private void runArrayReplaceTransaction(
            @NonNull JSONArray arr,
            boolean isBroadcasts,
            boolean isPolls,
            boolean isBanners,
            boolean isBookmarks,
            @NonNull String tag) {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            long now = System.currentTimeMillis();
            boolean committed = false;
            try {
                driver.beginTransaction();
                if (isBroadcasts) replaceBroadcastsLocked(arr, now);
                if (isPolls) replacePollsLocked(arr, now);
                if (isBanners) replaceBannersLocked(arr, now);
                if (isBookmarks) replaceBookmarksLocked(arr, now);
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", tag + " failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void executeSimpleDelete(@NonNull String sql, @NonNull String tag) {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            try {
                driver.executeSql(sql);
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", tag + " failed", t);
            }
        }
    }

    /**
     * Clears user-scoped tables while preserving shared public catalog rows
     * ({@code eve_exams}, {@code eve_tests}, {@code eve_banners}, {@code eve_broadcasts}, and public {@code eve_kv_cache}).
     * Returns {@code true} only when the SQLite transaction durably committed.
     */
    public boolean clearUserDataChecked() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return false;
            boolean txActive = false;
            try {
                driver.beginTransaction();
                txActive = true;
                driver.executeSql("DELETE FROM eve_pins");
                driver.executeSql("DELETE FROM eve_attempts");
                driver.executeSql("DELETE FROM eve_sessions");
                driver.executeSql("DELETE FROM eve_leaderboard_cache");
                driver.executeSql("DELETE FROM eve_sync_meta");
                driver.executeSql("DELETE FROM eve_bookmarks");
                driver.executeSql("DELETE FROM eve_polls");
                driver.executeSql("DELETE FROM eve_kv_cache WHERE user_scoped != 0 AND cache_key NOT LIKE 'pending_submit_%'");
                txActive = false;
                commitTransactionCheckedLocked();
                return true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "clearUserDataChecked failed", t);
                if (txActive) {
                    try {
                        driver.endTransaction(false);
                    } catch (Throwable rollbackErr) {
                        EveErrorReporter.report("EveStorage", "clearUserDataChecked rollback failed", rollbackErr);
                    }
                }
                return false;
            }
        }
    }

    /**
     * Clears user-scoped tables on account switch while preserving shared public catalog rows
     * ({@code eve_exams}, {@code eve_tests}, {@code eve_banners}, {@code eve_broadcasts}, and public {@code eve_kv_cache}).
     */
    public void clearUserData() {
        clearUserDataChecked();
    }

    /**
     * Clears all tables in {@code eve_cache4.db} on full sign-out reset.
     */
    public void clearAll() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            boolean committed = false;
            try {
                driver.beginTransaction();
                driver.executeSql("DELETE FROM eve_exams");
                driver.executeSql("DELETE FROM eve_tests");
                driver.executeSql("DELETE FROM eve_pins");
                driver.executeSql("DELETE FROM eve_attempts");
                driver.executeSql("DELETE FROM eve_sessions");
                driver.executeSql("DELETE FROM eve_leaderboard_cache");
                driver.executeSql("DELETE FROM eve_sync_meta");
                driver.executeSql("DELETE FROM eve_broadcasts");
                driver.executeSql("DELETE FROM eve_polls");
                driver.executeSql("DELETE FROM eve_banners");
                driver.executeSql("DELETE FROM eve_bookmarks");
                driver.executeSql("DELETE FROM eve_kv_cache");
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "clearAll failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public void close() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver != null) {
                try {
                    driver.close();
                } catch (Throwable ignored) {
                }
                driver = null;
            }
        }
        if (storageQueue != null && storageQueue.isReady()) {
            storageQueue.recycle();
        }
    }

    public interface RowCursor {
        int intValue(int col) throws Exception;
        long longValue(int col) throws Exception;
        String stringValue(int col) throws Exception;
    }

    public interface RowMapper<T> {
        T map(RowCursor cursor) throws Exception;
    }

    private interface DbDriver {
        void executePragma(String sql) throws Exception;
        void executeSql(String sql, Object... args) throws Exception;
        int queryInt(String sql, Object... args) throws Exception;
        @Nullable String queryString(String sql, Object... args) throws Exception;
        <T> List<T> queryRows(String sql, @Nullable Object[] args, RowMapper<T> mapper) throws Exception;
        @NonNull List<String> queryStrings(String sql, Object... args) throws Exception;
        void beginTransaction() throws Exception;
        void setTransactionSuccessful();
        void endTransaction(boolean committed) throws Exception;
        void close();
    }

    /**
     * Reuses this storage instance's existing serial {@link DispatchQueue} for off-main
     * persistence, JSON serialization, and draft/recovery reads without creating duplicate executors.
     */
    public void runOnStorageQueue(@NonNull Runnable task) {
        if (storageQueue != null && storageQueue.isReady()) {
            storageQueue.postRunnable(task);
        } else {
            Thread fallback = new Thread(task, "eve_storage_serial_fallback");
            fallback.start();
        }
    }

    /** Test-only factory that wires {@link TelegramNativeDriver} directly over a fake {@link NativeDbAdapter}. */
    @NonNull
    public static EveStorage createForNativeAdapterTest(int account, @NonNull NativeDbAdapter adapter) {
        EveStorage s = new EveStorage(account, null, adapter);
        return s;
    }

    private EveStorage(int account, @Nullable File explicitDbFile, @NonNull NativeDbAdapter testAdapter) {
        super(account);
        this.explicitDbFile = explicitDbFile;
        this.storageQueue = new DispatchQueue("eve_storage_native_test_" + account);
        this.storageQueue.setPriority(Thread.NORM_PRIORITY);
        this.driver = new TelegramNativeDriver(testAdapter);
        this.usingJvmFallback = false;
        this.openSync.countDown();
    }

    private static final class TelegramNativeDriver implements DbDriver {
        private final NativeDbAdapter adapter;
        private boolean txActive;
        private boolean txSuccessful;
        private boolean txOutcomeUncertain;

        TelegramNativeDriver(@NonNull SQLiteDatabase db) {
            this(new RealTelegramNativeAdapter(db));
        }

        TelegramNativeDriver(@NonNull NativeDbAdapter adapter) {
            this.adapter = adapter;
        }

        private void assertNotUncertain() throws SQLiteException {
            if (txOutcomeUncertain) {
                throw new SQLiteException("Previous native SQLite transaction outcome is uncertain; failing closed");
            }
        }

        private void stepChecked(@NonNull NativeStmt stmt, @NonNull String opLabel, boolean allowRow) throws Exception {
            for (int attempt = 0; ; attempt++) {
                int status = stmt.step();
                if (status == NATIVE_STEP_DONE) {
                    return;
                }
                if (status == NATIVE_STEP_ROW) {
                    if (allowRow) {
                        return;
                    }
                    throw new SQLiteException("Unexpected SQLITE_ROW (" + status + ") from " + opLabel);
                }
                if (status == NATIVE_STEP_BUSY) {
                    if (attempt >= NATIVE_BUSY_MAX_RETRIES || isOnAndroidMainThread()) {
                        throw new SQLiteException("SQLITE_BUSY (" + status + ") executing " + opLabel);
                    }
                    try {
                        Thread.sleep(Math.min(160L, 10L << attempt));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new SQLiteException("Interrupted while retrying SQLITE_BUSY on " + opLabel);
                    }
                    continue;
                }
                throw new SQLiteException("Unexpected SQLite step status (" + status + ") from " + opLabel);
            }
        }

        private static boolean isOnAndroidMainThread() {
            try {
                android.os.Looper main = android.os.Looper.getMainLooper();
                return main != null && android.os.Looper.myLooper() == main;
            } catch (Throwable ignored) {
                return false;
            }
        }

        private void execChecked(@NonNull String sql, @Nullable Object[] args, @NonNull String opLabel, boolean allowRow) throws Exception {
            NativeStmt stmt = adapter.prepare(sql);
            try {
                if (args != null && args.length > 0) {
                    for (int i = 0; i < args.length; i++) {
                        Object arg = args[i];
                        int idx = i + 1;
                        if (arg == null) {
                            stmt.bindNull(idx);
                        } else if (arg instanceof Integer) {
                            stmt.bindInteger(idx, (Integer) arg);
                        } else if (arg instanceof Long) {
                            stmt.bindLong(idx, (Long) arg);
                        } else if (arg instanceof Double) {
                            stmt.bindDouble(idx, (Double) arg);
                        } else {
                            stmt.bindString(idx, String.valueOf(arg));
                        }
                    }
                }
                stepChecked(stmt, opLabel, allowRow);
            } finally {
                stmt.dispose();
            }
        }

        @Override
        public void executePragma(String sql) throws Exception {
            assertNotUncertain();
            execChecked(sql, null, "PRAGMA", true);
        }

        @Override
        public void executeSql(String sql, Object... args) throws Exception {
            assertNotUncertain();
            execChecked(sql, args, "DML", false);
        }

        @Override
        public int queryInt(String sql, Object... args) throws Exception {
            return adapter.queryInt(sql, args != null ? args : new Object[0]);
        }

        @Nullable
        @Override
        public String queryString(String sql, Object... args) throws Exception {
            return adapter.queryString(sql, args != null ? args : new Object[0]);
        }

        @Override
        public <T> List<T> queryRows(String sql, @Nullable Object[] args, RowMapper<T> mapper) throws Exception {
            return adapter.queryRows(sql, args != null ? args : new Object[0], mapper);
        }

        @NonNull
        @Override
        public List<String> queryStrings(String sql, Object... args) throws Exception {
            return queryRows(sql, args, c -> c.stringValue(0));
        }

        @Override
        public void beginTransaction() throws Exception {
            assertNotUncertain();
            if (txActive) {
                throw new IllegalStateException("Transaction already active on TelegramNativeDriver");
            }
            // Manage SQLite transaction statements directly so we never mix raw ROLLBACK
            // with upstream SQLiteDatabase's internal inTransaction flag, and verify DONE=1.
            execChecked("BEGIN IMMEDIATE", null, "BEGIN IMMEDIATE", false);
            txActive = true;
            txSuccessful = false;
        }

        @Override
        public void setTransactionSuccessful() {
            if (txActive && !txOutcomeUncertain) {
                txSuccessful = true;
            }
        }

        @Override
        public void endTransaction(boolean committed) throws Exception {
            if (!txActive) {
                return;
            }
            boolean shouldCommit = committed && txSuccessful;
            txActive = false;
            txSuccessful = false;
            if (shouldCommit) {
                try {
                    execChecked("COMMIT", null, "COMMIT", false);
                } catch (Exception commitErr) {
                    try {
                        execChecked("ROLLBACK", null, "ROLLBACK", false);
                    } catch (Throwable rollbackErr) {
                        txOutcomeUncertain = true;
                        commitErr.addSuppressed(rollbackErr);
                    }
                    throw commitErr;
                }
            } else {
                try {
                    execChecked("ROLLBACK", null, "ROLLBACK", false);
                } catch (Exception rollbackErr) {
                    txOutcomeUncertain = true;
                    throw rollbackErr;
                }
            }
        }

        @Override
        public void close() {
            adapter.close();
        }
    }

    private static final class RealTelegramNativeAdapter implements NativeDbAdapter {
        private final SQLiteDatabase db;

        RealTelegramNativeAdapter(@NonNull SQLiteDatabase db) {
            this.db = db;
        }

        @Override
        public NativeStmt prepare(String sql) throws Exception {
            final SQLitePreparedStatement stmt = db.executeFast(sql);
            return new NativeStmt() {
                @Override public void bindNull(int index) throws Exception { stmt.bindNull(index); }
                @Override public void bindInteger(int index, int value) throws Exception { stmt.bindInteger(index, value); }
                @Override public void bindLong(int index, long value) throws Exception { stmt.bindLong(index, value); }
                @Override public void bindDouble(int index, double value) throws Exception { stmt.bindDouble(index, value); }
                @Override public void bindString(int index, String value) throws Exception { stmt.bindString(index, value); }
                @Override public int step() throws Exception { return stmt.step(); }
                @Override public void dispose() { stmt.dispose(); }
            };
        }

        @Override
        public int queryInt(String sql, Object... args) throws Exception {
            Integer val = db.executeInt(sql, args != null ? args : new Object[0]);
            return val != null ? val : 0;
        }

        @Nullable
        @Override
        public String queryString(String sql, Object... args) throws Exception {
            SQLiteCursor cursor = db.queryFinalized(sql, args != null ? args : new Object[0]);
            try {
                if (cursor.next() && !cursor.isNull(0)) {
                    return cursor.stringValue(0);
                }
                return null;
            } finally {
                cursor.dispose();
            }
        }

        @Override
        public <T> List<T> queryRows(String sql, @Nullable Object[] args, RowMapper<T> mapper) throws Exception {
            List<T> out = new ArrayList<>();
            SQLiteCursor cursor = db.queryFinalized(sql, args != null ? args : new Object[0]);
            try {
                RowCursor wrapper = new RowCursor() {
                    @Override public int intValue(int col) throws SQLiteException { return cursor.intValue(col); }
                    @Override public long longValue(int col) throws SQLiteException { return cursor.longValue(col); }
                    @Override public String stringValue(int col) throws SQLiteException {
                        return cursor.isNull(col) ? "" : cursor.stringValue(col);
                    }
                };
                while (cursor.next()) {
                    out.add(mapper.map(wrapper));
                }
            } finally {
                cursor.dispose();
            }
            return out;
        }

        @Override
        public void close() {
            db.close();
        }
    }

    private static final class JvmSqliteFallbackDriver implements DbDriver {
        private final android.database.sqlite.SQLiteDatabase db;
        private boolean txActive;
        private boolean txSuccessful;

        JvmSqliteFallbackDriver(android.database.sqlite.SQLiteDatabase db) {
            this.db = db;
        }

        private static String[] toStringArgs(@Nullable Object[] args) {
            if (args == null || args.length == 0) {
                return null;
            }
            String[] out = new String[args.length];
            for (int i = 0; i < args.length; i++) {
                out[i] = args[i] != null ? String.valueOf(args[i]) : null;
            }
            return out;
        }

        @Override
        public void executePragma(String sql) {
            try (Cursor cursor = db.rawQuery(sql, null)) {
                if (cursor != null) {
                    cursor.moveToFirst();
                }
            }
        }

        @Override
        public void executeSql(String sql, Object... args) {
            if (args != null && args.length > 0) {
                db.execSQL(sql, args);
            } else {
                db.execSQL(sql);
            }
        }

        @Override
        public int queryInt(String sql, Object... args) {
            try (Cursor cursor = db.rawQuery(sql, toStringArgs(args))) {
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    return cursor.getInt(0);
                }
                return 0;
            }
        }

        @Nullable
        @Override
        public String queryString(String sql, Object... args) {
            try (Cursor cursor = db.rawQuery(sql, toStringArgs(args))) {
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    return cursor.getString(0);
                }
                return null;
            }
        }

        @Override
        public <T> List<T> queryRows(String sql, @Nullable Object[] args, RowMapper<T> mapper) throws Exception {
            List<T> out = new ArrayList<>();
            try (Cursor cursor = db.rawQuery(sql, toStringArgs(args))) {
                RowCursor wrapper = new RowCursor() {
                    @Override public int intValue(int col) { return cursor.isNull(col) ? 0 : cursor.getInt(col); }
                    @Override public long longValue(int col) { return cursor.isNull(col) ? 0L : cursor.getLong(col); }
                    @Override public String stringValue(int col) {
                        return cursor.isNull(col) ? "" : cursor.getString(col);
                    }
                };
                while (cursor.moveToNext()) {
                    out.add(mapper.map(wrapper));
                }
            }
            return out;
        }

        @NonNull
        @Override
        public List<String> queryStrings(String sql, Object... args) throws Exception {
            return queryRows(sql, args, c -> c.stringValue(0));
        }

        @Override
        public void beginTransaction() throws Exception {
            if (txActive) {
                throw new IllegalStateException("Transaction already active on JvmSqliteFallbackDriver");
            }
            db.beginTransaction();
            txActive = true;
            txSuccessful = false;
        }

        @Override
        public void setTransactionSuccessful() {
            if (txActive) {
                txSuccessful = true;
                db.setTransactionSuccessful();
            }
        }

        @Override
        public void endTransaction(boolean committed) throws Exception {
            if (!txActive) {
                return;
            }
            txActive = false;
            txSuccessful = false;
            // Android SQLiteDatabase.endTransaction() commits if setTransactionSuccessful() was called,
            // otherwise rolls back, and propagates SQLiteException on commit failure.
            db.endTransaction();
        }

        @Override
        public void close() {
            db.close();
        }
    }
}
