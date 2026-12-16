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

    public static final int SCHEMA_VERSION = 1;
    public static final String DB_FILE_NAME = "eve_cache4.db";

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

    private static boolean isRobolectricEnv() {
        try {
            return "robolectric".equals(android.os.Build.FINGERPRINT);
        } catch (Throwable ignored) {
            return false;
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
        if (isRobolectricEnv()) {
            // Robolectric PAUSED looper mode does not auto-pump custom Looper threads;
            // open synchronously so ensureOpened() never deadlocks in JVM tests.
            this.storageQueue = new DispatchQueue("eveStorageQueue", false);
            openDatabase();
        } else {
            this.storageQueue = new DispatchQueue("eveStorageQueue");
            this.storageQueue.postRunnable(this::openDatabase);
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

    private DbDriver openDriverWithFallback(File dbFile) throws Exception {
        try {
            SQLiteDatabase nativeDb = new SQLiteDatabase(dbFile.getPath());
            usingJvmFallback = false;
            return new TelegramNativeDriver(nativeDb);
        } catch (UnsatisfiedLinkError | NoClassDefFoundError jniMissing) {
            // Native libtmessages.so is absent in Robolectric JVM tests; fall back cleanly.
            usingJvmFallback = true;
            android.database.sqlite.SQLiteDatabase jvmDb =
                    android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null);
            return new JvmSqliteFallbackDriver(jvmDb);
        }
    }

    private void createTablesLocked(DbDriver db) throws Exception {
        db.beginTransaction();
        boolean committed = false;
        try {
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

            db.setTransactionSuccessful();
            committed = true;
        } finally {
            db.endTransaction(committed);
        }
    }

    private void migrateLocked(DbDriver db, int fromVersion, int toVersion) throws Exception {
        if (fromVersion < SCHEMA_VERSION) {
            createTablesLocked(db);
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
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return Collections.emptyList();
            try {
                JSONArray arr = new JSONArray();
                List<String> payloads = driver.queryStrings(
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

    public void upsertAttempt(@Nullable EveExamModels.AttemptResult result, @Nullable JSONObject rawDataObj) {
        if (result == null && rawDataObj == null) return;
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            boolean committed = false;
            try {
                driver.beginTransaction();
                if (rawDataObj != null) {
                    upsertAttemptObjectLocked(rawDataObj);
                } else {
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
                    upsertAttemptObjectLocked(obj);
                }
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "upsertAttempt failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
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

    /**
     * Clears user-scoped tables on account switch while preserving shared exam/test catalog rows.
     */
    public void clearUserData() {
        ensureOpened();
        synchronized (dbLock) {
            if (driver == null) return;
            boolean committed = false;
            try {
                driver.beginTransaction();
                driver.executeSql("DELETE FROM eve_pins");
                driver.executeSql("DELETE FROM eve_attempts");
                driver.executeSql("DELETE FROM eve_sessions");
                driver.executeSql("DELETE FROM eve_leaderboard_cache");
                driver.executeSql("DELETE FROM eve_sync_meta");
                driver.setTransactionSuccessful();
                committed = true;
            } catch (Throwable t) {
                EveErrorReporter.report("EveStorage", "clearUserData failed", t);
            } finally {
                try {
                    driver.endTransaction(committed);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Clears all tables in {@code eve_cache4.db} on sign-out.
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

    private interface RowCursor {
        int intValue(int col) throws Exception;
        long longValue(int col) throws Exception;
        String stringValue(int col) throws Exception;
    }

    private interface RowMapper<T> {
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

    private static final class TelegramNativeDriver implements DbDriver {
        private final SQLiteDatabase db;

        TelegramNativeDriver(SQLiteDatabase db) {
            this.db = db;
        }

        @Override
        public void executePragma(String sql) throws Exception {
            db.executeFast(sql).stepThis().dispose();
        }

        @Override
        public void executeSql(String sql, Object... args) throws Exception {
            SQLitePreparedStatement stmt = db.executeFast(sql);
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
                stmt.stepThis();
            } finally {
                stmt.dispose();
            }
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

        @NonNull
        @Override
        public List<String> queryStrings(String sql, Object... args) throws Exception {
            return queryRows(sql, args, c -> c.stringValue(0));
        }

        @Override
        public void beginTransaction() throws Exception {
            db.beginTransaction();
        }

        @Override
        public void setTransactionSuccessful() {
            // Handled via endTransaction -> commitTransaction on Telegram native SQLiteDatabase.
        }

        @Override
        public void endTransaction(boolean committed) {
            if (!committed) {
                try {
                    db.executeFast("ROLLBACK").stepThis().dispose();
                } catch (Throwable ignored) {
                }
            }
            try {
                db.commitTransaction();
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void close() {
            db.close();
        }
    }

    private static final class JvmSqliteFallbackDriver implements DbDriver {
        private final android.database.sqlite.SQLiteDatabase db;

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
        public void beginTransaction() {
            db.beginTransaction();
        }

        @Override
        public void setTransactionSuccessful() {
            db.setTransactionSuccessful();
        }

        @Override
        public void endTransaction(boolean committed) {
            db.endTransaction();
        }

        @Override
        public void close() {
            db.close();
        }
    }
}
