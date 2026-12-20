package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EvePresenceManager;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies Pack 4 Android Contracts:
 *  - Indian + Rajasthan Categories (MBC NCL) & separate nullable PwD + safe DP URL checks
 *  - EvePresenceManager immediate foreground/background & 2-min heartbeat throttle
 *  - Cursor search, visible presence polling, masked phone reveal, admin-meta & zero-404-scan
 *  - Server-authoritative Bulk Preview/Execute/Push-Chunk/Undo models
 *  - De-bloated Students Directory PinnedTabs & Student Detail 360 UI composition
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
                EveAdminLeaderboardThemeTest.ShadowLocationController.class,
                EveAdminMission5FragmentsSmokeTest.ShadowResLottieMeta.class,
                EveAdminMission5FragmentsSmokeTest.ShadowRLottieDrawable.class
        }
)
public class EvePack4Students360Test {

    @Before
    public void setUp() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
    }

    @After
    public void tearDown() {
        EveAdminRepository.getInstance().clearOnSignOut();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void categoryModel_supportsRajasthanMbcAndSeparatesPwdWithoutCoercingUnknown() {
        assertArrayEquals(
                new String[] { "General", "EWS", "OBC (NCL)", "MBC (NCL)", "SC", "ST", "Not set" },
                EveUserProfile.CANONICAL_CATEGORIES
        );
        assertEquals("General", EveUserProfile.normalizeCategory("ur"));
        assertEquals("EWS", EveUserProfile.normalizeCategory("Gen-EWS"));
        assertEquals("OBC (NCL)", EveUserProfile.normalizeCategory("obc"));
        assertEquals("MBC (NCL)", EveUserProfile.normalizeCategory("sbc"));
        assertEquals("MBC (NCL)", EveUserProfile.normalizeCategory("mbc ncl"));
        assertEquals("SC", EveUserProfile.normalizeCategory("sc"));
        assertEquals("ST", EveUserProfile.normalizeCategory("st"));
        assertEquals("Not set", EveUserProfile.normalizeCategory(""));
        assertEquals("Not set", EveUserProfile.normalizeCategory(null));
        // Unknown legacy values must NEVER be silently coerced to General
        assertEquals("UPSC", EveUserProfile.normalizeCategory("UPSC"));
        assertEquals("SSC", EveUserProfile.normalizeCategory("SSC"));

        assertEquals("MBC (NCL) • PwD", EveUserProfile.formatCategoryWithPwd("mbc", Boolean.TRUE));
        assertEquals("OBC (NCL)", EveUserProfile.formatCategoryWithPwd("obc", Boolean.FALSE));
        assertEquals("Not set", EveUserProfile.formatCategoryWithPwd("", null));

        // Telegram Bot API token URLs must be strictly rejected
        assertFalse(EveUserProfile.isSafePhotoUrl("https://api.telegram.org/file/bot123456:ABC/photos/file_0.jpg"));
        assertFalse(EveUserProfile.isSafePhotoUrl("/file/bot123456:ABC/avatar.png"));
        assertTrue(EveUserProfile.isSafePhotoUrl("/api/users/stu-1/avatar?v=2"));
        assertTrue(EveUserProfile.isSafePhotoUrl("https://cdn.eve.app/avatars/stu-1.webp"));

        EveUserProfile p = new EveUserProfile(
                "uid-1", "EV-1001", "Meera", "meera@eve.app", "/api/users/uid-1/avatar",
                "telegram_phone", true, EveUserProfile.STATUS_ACTIVE,
                false, false, "meera_rj", "MBC (NCL)", Boolean.TRUE,
                "Bio", "2002-01-01", "+919876543210", "1.4.0", 1000L, 2000L, 3000L, true);
        EveUserProfile rt = EveUserProfile.fromJson(p.toJson().toString());
        assertNotNull(rt);
        assertEquals("MBC (NCL)", rt.category);
        assertEquals(Boolean.TRUE, rt.pwd);
        assertEquals("1.4.0", rt.appVersion);
    }

    @Test
    public void presenceManager_enforcesTwoMinuteThrottleAndImmediateTransitions() throws Exception {
        final long[] nowMs = new long[] { 10_000L };
        final AtomicInteger postCount = new AtomicInteger(0);
        final AtomicInteger deleteCount = new AtomicInteger(0);
        final CountDownLatch postLatch = new CountDownLatch(1);
        final CountDownLatch delLatch = new CountDownLatch(1);

        EvePresenceManager manager = new EvePresenceManager(
                () -> nowMs[0],
                new EvePresenceManager.Transport() {
                    @Override
                    public String resolveToken() {
                        return "student-jwt";
                    }

                    @Override
                    public void postPresence(String token, String sessionId) {
                        postCount.incrementAndGet();
                        postLatch.countDown();
                    }

                    @Override
                    public void deletePresence(String token, String sessionId) {
                        deleteCount.incrementAndGet();
                        delLatch.countDown();
                    }
                }
        );

        assertFalse(manager.isForeground());
        manager.handleBecameForeground();
        assertTrue(manager.isForeground());
        assertTrue(postLatch.await(3, TimeUnit.SECONDS));
        assertEquals(1, postCount.get());

        // Within 2-minute window: periodic heartbeat must NOT fire
        nowMs[0] = 70_000L;
        assertFalse(manager.shouldSendForegroundHeartbeat(false, nowMs[0]));
        assertFalse(manager.shouldSendForegroundHeartbeat(true, 11_000L)); // burst debounced

        // After 120s: periodic heartbeat eligible
        nowMs[0] = 135_000L;
        assertTrue(manager.shouldSendForegroundHeartbeat(false, nowMs[0]));

        // Background stops foreground state and sends DELETE /api/users/presence immediately
        manager.handleBecameBackground();
        assertFalse(manager.isForeground());
        assertFalse(manager.shouldSendForegroundHeartbeat(false, 500_000L));
        assertTrue(delLatch.await(3, TimeUnit.SECONDS));
        assertEquals(1, deleteCount.get());
    }

    @Test
    public void studentsRepository_usesKeysetNo404ScanAndMaskedRevealAndBulkEndpoints() throws Exception {
        List<String> calls = new ArrayList<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            calls.add(method + " " + url + (body != null && !body.isEmpty() ? " :: " + body : ""));
            if ("GET".equals(method) && url.endsWith("/api/admin/users/missing-id")) {
                return new EveBackendClient.HttpResponse(404, "{\"success\":false,\"error\":\"Not found\"}");
            }
            if ("GET".equals(method) && url.contains("/api/admin/users?")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":["
                        + "{\"id\":\"s1\",\"eveId\":\"EV-01\",\"displayName\":\"Karan\",\"category\":\"MBC (NCL)\",\"pwd\":true,"
                        + "\"maskedPhone\":\"+91 ••••••4321\",\"hasPhone\":true,\"isOnline\":true,\"lastActive\":1700000000000}"
                        + "],\"summary\":{\"total\":10,\"online\":3,\"premium\":4,\"banned\":1},"
                        + "\"pagination\":{\"total\":5,\"hasMore\":true,\"nextCursor\":\"cur_123\"}}");
            }
            if ("POST".equals(method) && url.endsWith("/api/admin/users/presence")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"onlineIds\":[\"s1\"],\"summary\":{\"total\":10,\"online\":4,\"premium\":4,\"banned\":1}}}");
            }
            if ("POST".equals(method) && url.endsWith("/api/admin/users/s1/reveal-phone")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"phone\":\"+919876544321\"}}");
            }
            if ("PUT".equals(method) && url.endsWith("/api/admin/users/s1/admin-meta")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"category\":\"EWS\",\"pwd\":false,\"adminNote\":\"Verified\"}}");
            }
            if ("POST".equals(method) && url.endsWith("/api/admin/users/bulk/preview")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"previewId\":\"prev-1\",\"expiresAt\":9999999,\"action\":\"grant_premium\","
                        + "\"totalRequested\":2,\"eligibleCount\":1,\"skippedCount\":1,\"notifyDefault\":true,"
                        + "\"notifyTitle\":\"Unlocked\",\"notifyMessage\":\"Active now\",\"items\":["
                        + "{\"userId\":\"s1\",\"displayName\":\"Karan\",\"eligible\":true,\"newExpiresAt\":88888888}"
                        + ",{\"userId\":\"s2\",\"displayName\":\"Priya\",\"eligible\":false,\"skipReason\":\"Already lifetime\"}"
                        + "]}}");
            }
            if ("POST".equals(method) && url.endsWith("/api/admin/users/bulk/execute")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"batchId\":\"batch-1\",\"action\":\"grant_premium\",\"undoExpiresAt\":9999999,\"deduplicated\":false,"
                        + "\"summary\":{\"requested\":2,\"applied\":1,\"skipped\":1,\"failed\":0},"
                        + "\"pushPendingIds\":[\"s1\"],\"notifyTitle\":\"Unlocked\",\"notifyMessage\":\"Active now\"}}");
            }
            if ("POST".equals(method) && url.endsWith("/api/admin/users/bulk/push-chunk")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"attempted\":1,\"sent\":1,\"failed\":0}}");
            }
            if ("POST".equals(method) && url.endsWith("/api/admin/users/bulk/batch-1/undo")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"undoneCount\":1,\"skippedCount\":0}}");
            }
            return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{}}");
        });

        EveAdminRepository repo = new EveAdminRepository(client);
        // 404 fetchStudentById must return null immediately without any 200-user scan!
        assertNull(repo.fetchStudentById("admin-jwt", "missing-id", "Fallback"));
        assertEquals(1, calls.size());
        assertFalse(calls.get(0).contains("limit="));

        EveAdminRepository.StudentsPageResult page = repo.students.searchStudentsCursor(
                "admin-jwt", "karan", "all", "expiring_7d", "MBC (NCL)", "true", "online_first", "cur_0", 25);
        assertEquals(1, page.users.size());
        assertEquals("+91 ••••••4321", page.users.get(0).maskedPhone);
        assertEquals(Boolean.TRUE, page.users.get(0).pwd);
        assertEquals("cur_123", page.nextCursor);
        assertTrue(page.hasMore);
        assertEquals(5, page.matchingCount);

        String listCall = calls.get(calls.size() - 1);
        assertTrue(listCall.contains("segment=expiring_7d"));
        assertTrue(listCall.contains("pwd=true"));
        assertTrue(listCall.contains("sort=online_first"));
        assertTrue(listCall.contains("cursor=cur_0"));

        EveAdminModels.StudentsPresenceResult pres = repo.students.fetchVisiblePresence("admin-jwt", Collections.singletonList("s1"));
        assertTrue(pres.onlineIds.contains("s1"));
        assertEquals(4, pres.onlineCount);

        assertEquals("+919876544321", repo.students.revealStudentPhone("admin-jwt", "s1"));
        EveAdminModels.AdminStudentItem updatedMeta = repo.students.updateStudentAdminMeta(
                "admin-jwt", "s1", "EWS", Boolean.FALSE, true, "Verified", true);
        assertNotNull(updatedMeta);
        assertEquals("EWS", updatedMeta.category);
        assertEquals(Boolean.FALSE, updatedMeta.pwd);
        assertEquals("Verified", updatedMeta.adminNote);

        EveAdminModels.BulkPreviewResult prev = repo.students.previewBulkStudents(
                "admin-jwt", Arrays.asList("s1", "s2"), "grant_premium", new JSONObject().put("durationDays", 30));
        assertEquals("prev-1", prev.previewId);
        assertEquals(1, prev.eligibleCount);
        assertTrue(prev.notifyDefault);

        EveAdminModels.BulkExecuteResult exec = repo.students.executeBulkStudents(
                "admin-jwt", "prev-1", "idem-1", true, "Unlocked", "Active now", false);
        assertEquals("batch-1", exec.batchId);
        assertEquals(1, exec.appliedCount);
        assertEquals(Collections.singletonList("s1"), exec.pushPendingIds);

        EveAdminModels.BulkPushChunkResult push = repo.students.dispatchBulkPushChunk(
                "admin-jwt", "batch-1", Collections.singletonList("s1"), "Unlocked", "Active now");
        assertEquals(1, push.sent);

        EveAdminModels.BulkUndoResult undo = repo.students.undoBulkBatch("admin-jwt", "batch-1");
        assertEquals(1, undo.undoneCount);
    }

    @Test
    public void studentModels_parseTrueOnlineFcmStatusAttemptsUsedAndEntitlementHistory() throws Exception {
        JSONObject obj = new JSONObject("{"
                + "\"id\":\"stu-360\",\"eveId\":\"EV-42\",\"displayName\":\"Ananya\",\"category\":\"mbc\",\"pwd\":null,"
                + "\"lastActive\":" + System.currentTimeMillis() + "," // fresh lastActive alone MUST NOT force isOnline
                + "\"maskedPhone\":\"+91 ••••••9012\",\"hasPhone\":true,\"appVersion\":\"2.0.1\","
                + "\"adminNote\":\"Internal check\",\"suspensionReason\":\"\","
                + "\"fcmTokenStatus\":{\"tokenRegistered\":true,\"tokenUpdatedAt\":1000,\"lastFcmAcceptedAt\":2000,\"tokenInvalid\":false},"
                + "\"attemptsUsedByExam\":[{\"examId\":\"ex1\",\"examName\":\"RAS Mock\",\"totalUsed\":4,\"usedSinceReset\":3,\"locked\":true,\"bonusRemaining\":0}],"
                + "\"entitlementHistory\":[{\"id\":\"ent1\",\"action\":\"grant\",\"planName\":\"Pro\",\"durationDays\":30,\"isLifetime\":false,\"previousExpiresAt\":0,\"newExpiresAt\":99999,\"createdAt\":5000}]"
                + "}");
        EveAdminModels.AdminStudentItem st = EveAdminUserModels.parseStudentObject(obj);
        assertNotNull(st);
        assertFalse("Fresh lastActive without presence session must stay offline", st.isOnline);
        assertEquals("MBC (NCL)", st.category);
        assertNull(st.pwd);
        assertEquals("+91 ••••••9012", st.maskedPhone);
        assertNotNull(st.fcmTokenStatus);
        assertTrue(st.fcmTokenStatus.getDisplayLabel().contains("FCM Accepted"));
        assertFalse(st.fcmTokenStatus.getDisplayLabel().contains("Push Reachable"));
        assertEquals(1, st.attemptsUsedByExam.size());
        assertTrue(st.attemptsUsedByExam.get(0).locked);
        assertEquals(1, st.entitlementHistory.size());
        assertEquals("grant", st.entitlementHistory.get(0).action);
    }

    @Test
    public void studentsAndDetailFragments_enforcePack4UiAndCleanupContracts() throws Exception {
        // Legacy clutter & constants removed
        for (Field f : EveAdminStudentsFragment.class.getDeclaredFields()) {
            assertFalse("ID_SUMMARY_ROW must be removed", "ID_SUMMARY_ROW".equals(f.getName()));
        }
        Field maxSel = EveAdminStudentsFragment.class.getDeclaredField("MAX_BULK_SELECTION");
        maxSel.setAccessible(true);
        assertEquals(100, maxSel.getInt(null));

        Context ctx = ApplicationProvider.getApplicationContext();

        // Students Fragment: native ViewPagerFixed + TabsView (All | Online | Premium | Suspended) + masked phone fallback
        EveAdminStudentsFragment listFrag = new EveAdminStudentsFragment();
        listFrag.createSimpleActionBar(ctx);
        listFrag.createView(ctx);

        Field pagerField = EveAdminStudentsFragment.class.getDeclaredField("pagerTabs");
        pagerField.setAccessible(true);
        EveAdminUiChrome.PagerTabs tabs = (EveAdminUiChrome.PagerTabs) pagerField.get(listFrag);
        assertNotNull(tabs);
        assertNotNull(tabs.viewPager);
        assertNotNull(tabs.tabsView);
        assertEquals(4, tabs.getTabCount());
        assertTrue(tabs.getLabels()[0].startsWith("All "));
        assertTrue(tabs.getLabels()[1].startsWith("Online "));
        assertTrue(tabs.getLabels()[2].startsWith("Premium "));
        assertTrue(tabs.getLabels()[3].startsWith("Suspended "));

        Field loadingField = EveAdminStudentsFragment.class.getDeclaredField("loading");
        loadingField.setAccessible(true);
        loadingField.setBoolean(listFrag, false);

        Field studentsField = EveAdminStudentsFragment.class.getDeclaredField("students");
        studentsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<EveAdminModels.AdminStudentItem> rows = (List<EveAdminModels.AdminStudentItem>) studentsField.get(listFrag);
        rows.add(EveAdminUserModels.parseStudentObject(new JSONObject("{"
                + "\"id\":\"stu-ui-1\",\"eveId\":\"EV-88\",\"displayName\":\"Bhavna\",\"category\":\"MBC (NCL)\","
                + "\"pwd\":true,\"maskedPhone\":\"+91 ••••••7788\",\"hasPhone\":true,\"username\":\"\",\"isOnline\":true,\"createdAt\":1700000000000"
                + "}")));

        Method fillList = EveAdminStudentsFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillList.setAccessible(true);
        ArrayList<UItem> listItems = new ArrayList<>();
        fillList.invoke(listFrag, listItems, null);

        EveAdminUiChrome.AvatarRowCell.Payload foundPayload = null;
        for (UItem u : listItems) {
            if (u.object2 instanceof EveAdminUiChrome.AvatarRowCell.Payload) {
                foundPayload = (EveAdminUiChrome.AvatarRowCell.Payload) u.object2;
                break;
            }
        }
        assertNotNull(foundPayload);
        assertTrue(foundPayload.isOnline);
        assertTrue(foundPayload.subtitle.toString().contains("+91 ••••••7788"));
        assertTrue(foundPayload.subtitle.toString().contains("MBC (NCL) • PwD"));
        listFrag.onFragmentDestroy();

        // Student Detail 360 Fragment: Masked phone reveal row, FCM Token Status, Admin Note, Filtered Audit constructor
        EveAdminModels.AdminStudentItem detailSt = EveAdminUserModels.parseStudentObject(new JSONObject("{"
                + "\"id\":\"stu-ui-2\",\"eveId\":\"EV-99\",\"displayName\":\"Deepak\",\"category\":\"OBC (NCL)\","
                + "\"pwd\":false,\"maskedPhone\":\"+91 ••••••1234\",\"hasPhone\":true,\"appVersion\":\"1.9.0\","
                + "\"adminNote\":\"Verified ID\",\"fcmTokenStatus\":{\"tokenRegistered\":true,\"tokenInvalid\":false}"
                + "}"));
        EveAdminStudentDetailFragment detailFrag = new EveAdminStudentDetailFragment(detailSt, null);
        detailFrag.createSimpleActionBar(ctx);
        detailFrag.createView(ctx);
        Method fillDetail = EveAdminStudentDetailFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillDetail.setAccessible(true);
        ArrayList<UItem> detailItems = new ArrayList<>();
        fillDetail.invoke(detailFrag, detailItems, null);
        assertFalse(detailItems.isEmpty());
        detailFrag.onFragmentDestroy();

        // Filtered Audit Log accepts targetUserId & label
        EveAdminAuditLogFragment auditFrag = new EveAdminAuditLogFragment("stu-ui-2", "Deepak");
        auditFrag.createSimpleActionBar(ctx);
        auditFrag.createView(ctx);
        auditFrag.onFragmentDestroy();
    }
}
