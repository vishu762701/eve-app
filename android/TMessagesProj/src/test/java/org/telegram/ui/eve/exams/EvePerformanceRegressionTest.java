package org.telegram.ui.eve.exams;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.File;
import java.util.List;
import java.util.Set;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EvePerformanceRegressionTest {

    private Context appContext;
    private File tempDbFile;
    private EveStorage storage;

    @Before
    public void setUp() throws Exception {
        appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        UserConfig.selectedAccount = 0;
        tempDbFile = File.createTempFile("eve_p2_perf_", ".db");
        storage = EveStorage.createIsolatedForTest(0, tempDbFile);
    }

    @After
    public void tearDown() {
        if (storage != null) {
            try {
                storage.close();
            } catch (Throwable ignored) {
            }
        }
        if (tempDbFile != null && tempDbFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            tempDbFile.delete();
        }
    }

    @Test
    public void storage_isOpenedAndLoadAttemptsRespectsBoundLimit() throws Exception {
        assertTrue(storage.isOpened());
        JSONArray arr = new JSONArray();
        for (int i = 1; i <= 15; i++) {
            JSONObject obj = new JSONObject();
            obj.put("id", "att_" + i);
            obj.put("examId", "exam_" + i);
            obj.put("examName", "Exam " + i);
            obj.put("category", "UR");
            obj.put("score", i);
            obj.put("total", 100);
            obj.put("correct", i);
            obj.put("wrong", 0);
            obj.put("unattempted", 100 - i);
            obj.put("timestamp", 1_766_000_000_000L + (i * 1000L));
            obj.put("answers", new JSONArray());
            arr.put(obj);
        }
        storage.replaceAttempts(arr);

        List<EveExamModels.AttemptResult> all = storage.loadAttempts();
        assertEquals(15, all.size());

        List<EveExamModels.AttemptResult> bounded = storage.loadAttempts(5);
        assertEquals(5, bounded.size());
        assertEquals("att_15", bounded.get(0).attemptId);
        assertEquals("att_11", bounded.get(4).attemptId);
    }

    @Test
    public void storage_offlineTestKeysRoundTripAndDeleteCleanly() {
        assertFalse(storage.hasOfflineTest("exam_1__test_1"));
        storage.saveOfflineTest("exam_1__test_1", "{\"questions\":[]}");
        storage.saveOfflineTest("exam_1__test_2", "{\"questions\":[]}");
        assertTrue(storage.hasOfflineTest("exam_1__test_1"));
        Set<String> keys = storage.listOfflineTestKeys();
        assertTrue(keys.contains("exam_1__test_1"));
        assertTrue(keys.contains("exam_1__test_2"));

        storage.deleteOfflineTest("exam_1__test_1");
        assertFalse(storage.hasOfflineTest("exam_1__test_1"));
        assertTrue(storage.hasOfflineTest("exam_1__test_2"));
    }
}
