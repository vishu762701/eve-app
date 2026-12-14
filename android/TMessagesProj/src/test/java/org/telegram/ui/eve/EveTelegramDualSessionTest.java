package org.telegram.ui.eve;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.R;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.MainTabsActivity;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminDialogUi;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveAuthCoordinator;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.exams.EveExamDialogsMapper;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;
import org.telegram.ui.eve.premium.EvePremiumRepository;

import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveTelegramDualSessionTest {

    private Context appContext;

    @Before
    public void setUp() {
        appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
    }

    @Test
    public void testDcAndRealMtprotoSessionGuards_behaveDeterministically() {
        // Production DC must be default across Debug and Release builds.
        assertFalse(EveTelegramSessionManager.shouldUseTestDc());

        long eveSyntheticId = 123456789L;
        assertFalse(EveTelegramSessionManager.isRealMtprotoUserId(false, 9996628429L, eveSyntheticId));
        assertFalse(EveTelegramSessionManager.isRealMtprotoUserId(true, 0L, eveSyntheticId));
        assertFalse(EveTelegramSessionManager.isRealMtprotoUserId(true, eveSyntheticId, eveSyntheticId));
        assertTrue(EveTelegramSessionManager.isRealMtprotoUserId(true, 9996628429L, eveSyntheticId));
        assertTrue(EveTelegramSessionManager.isRealMtprotoUserId(true, 555001L, 0L));
    }

    @Test
    public void ownerAndAdminEvePremiumAutoUnlock_worksWithoutSpoofingTelegramPremium() {
        EveUserProfile owner = new EveUserProfile(
                "own-1", "EV-OWN01", "Owner", "pronlike9@gmail.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, true, "owner", "General", "", "", "", 1L, 1L, 1L, true);
        EveUserProfile subAdmin = new EveUserProfile(
                "adm-1", "EV-ADM01", "Sub Admin", "subadmin@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, true, false, "adm", "General", "", "", "", 1L, 1L, 1L, true);
        EveUserProfile student = new EveUserProfile(
                "stu-1", "EV-STU01", "Student", "student@example.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, false, "stu", "General", "", 1L, 1L, 1L, true);

        assertTrue(EveAdminConfig.isOwner(owner));
        assertFalse(EveAdminConfig.isOwner(subAdmin));
        assertTrue(EveAdminConfig.isServerAdminProfile(subAdmin));
        assertFalse(EveAdminConfig.isOwner(student));

        EvePremiumRepository.EntitlementStatus unlocked = EvePremiumRepository.resolveEffectiveEntitlement(
                new EvePremiumRepository.EntitlementStatus(false, "NONE", "", 0L, null, false, ""),
                true);
        assertTrue(unlocked.isPremium);
        assertTrue(unlocked.isLifetime);
        assertEquals("ACTIVE", unlocked.status);
        assertEquals("EVE Owner Access", unlocked.planName);

        EvePremiumRepository.EntitlementStatus locked = EvePremiumRepository.resolveEffectiveEntitlement(
                new EvePremiumRepository.EntitlementStatus(false, "NONE", "", 0L, null, false, ""),
                false);
        assertFalse(locked.isPremium);
        assertEquals("NONE", locked.status);
    }

    @Test
    public void usernameSanitizer_normalizesLinksAndRejectsInvalidHandles() {
        assertEquals("eve_official", EveTelegramSessionManager.sanitizeUsernameForResolve("@eve_official"));
        assertEquals("eve_official", EveTelegramSessionManager.sanitizeUsernameForResolve("https://t.me/eve_official?start=1"));
        assertEquals("eve_support", EveTelegramSessionManager.sanitizeUsernameForResolve("t.me/eve_support/"));
        assertEquals("", EveTelegramSessionManager.sanitizeUsernameForResolve("bad handle!"));
        assertEquals("", EveTelegramSessionManager.sanitizeUsernameForResolve("   "));
        assertEquals("", EveTelegramSessionManager.sanitizeUsernameForResolve(null));
    }

    @Test
    public void cloudSyncIdentityBridge_includesTelegramIdentityWhenConnected() throws Exception {
        AtomicReference<String> capturedSyncBody = new AtomicReference<>("");
        EveBackendClient.HttpTransport transport = (method, url, bearerToken, jsonBody) -> {
            if (url.endsWith("/api/users/sync")) {
                capturedSyncBody.set(jsonBody != null ? jsonBody : "");
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"eveId\":\"EV-TEST99\",\"telegramUserId\":\"9996628429\",\"telegramUsername\":\"aarav_test\"}}");
            }
            if (url.endsWith("/api/users/profile")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"id\":\"u1\",\"eveId\":\"EV-TEST99\",\"displayName\":\"Aarav\"}}");
            }
            if (url.endsWith("/api/auth/me")) {
                return new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{\"uid\":\"u1\",\"email\":\"a@b.com\",\"displayName\":\"Aarav\",\"isAdmin\":false}}");
            }
            return new EveBackendClient.HttpResponse(404, "{\"success\":false}");
        };
        EveBackendClient client = new EveBackendClient("https://example.workers.dev", transport);
        EveUserProfile base = new EveUserProfile(
                "u1", "", "Aarav", "a@b.com", "", "google.com",
                true, EveUserProfile.STATUS_ACTIVE, false, "", "General", "", 1L, 1L, 1L, false);

        EveAuthCoordinator.SyncOutcome outcome = EveAuthCoordinator.executeCloudSync(
                client, base, "firebase-jwt", "9996628429", "@aarav_test");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, outcome.state);
        JSONObject sent = new JSONObject(capturedSyncBody.get());
        assertEquals("Aarav", sent.getString("displayName"));
        assertEquals("9996628429", sent.getString("telegramUserId"));
        assertEquals("aarav_test", sent.getString("telegramUsername"));

        // Unified MTProto identity overload syncs phone, username, displayName, and bio together
        EveAuthCoordinator.SyncOutcome unifiedOutcome = EveAuthCoordinator.executeCloudSync(
                client, base, "firebase-jwt",
                "9996628429", "@aarav_tg", "+917627018989", "Aarav Sharma", "Target UPSC");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, unifiedOutcome.state);
        JSONObject unifiedSent = new JSONObject(capturedSyncBody.get());
        assertEquals("Aarav Sharma", unifiedSent.getString("displayName"));
        assertEquals("9996628429", unifiedSent.getString("telegramUserId"));
        assertEquals("aarav_tg", unifiedSent.getString("username"));
        assertEquals("+917627018989", unifiedSent.getString("phone"));
        assertEquals("Target UPSC", unifiedSent.getString("bio"));
        assertEquals("+917627018989", unifiedOutcome.profile.phone);
        assertEquals("aarav_tg", unifiedOutcome.profile.username);

        // Without Telegram session, sync remains clean and omits telegram fields
        EveAuthCoordinator.SyncOutcome plainOutcome = EveAuthCoordinator.executeCloudSync(
                client, base, "firebase-jwt");
        assertEquals(EveAuthCoordinator.SyncState.CLOUD_SYNCHRONIZED, plainOutcome.state);
        JSONObject plainSent = new JSONObject(capturedSyncBody.get());
        assertFalse(plainSent.has("telegramUserId"));
        assertFalse(plainSent.has("telegramUsername"));
        assertFalse(plainSent.has("phone"));
    }

    @Test
    public void appConfigAndTabs_parseOfficialTelegramHandlesAndExposeFourTabs() throws Exception {
        JSONObject json = new JSONObject();
        json.put("maintenance_mode", false);
        json.put("officialTelegramChannelUsername", "@eve_channel");
        json.put("official_telegram_support_username", "@eve_support");

        EveBackendClient.AppConfigResult clientCfg = EveBackendClient.AppConfigResult.fromJson(json);
        assertEquals("@eve_channel", clientCfg.officialTelegramChannelUsername);
        assertEquals("@eve_support", clientCfg.officialTelegramSupportUsername);

        EveAdminModels.AppConfigModel adminCfg = EveAdminModels.AppConfigModel.fromJson(json);
        assertEquals("@eve_channel", adminCfg.officialTelegramChannelUsername);
        assertEquals("@eve_support", adminCfg.officialTelegramSupportUsername);

        assertEquals(4, MainTabsActivity.TABS_COUNT);
        assertEquals("Exams", appContext.getString(R.string.MainTabsExams));
        assertEquals("Chats", appContext.getString(R.string.MainTabsChats));
        assertEquals("Telegram Chat & Sync", appContext.getString(R.string.EveTelegramChatSync));
    }

    @Test
    public void dialogCellAvatarCoordinatesAndBindings_workForChatsAndExams() {
        ImageReceiver receiver = new ImageReceiver(null);
        assertEquals(0f, receiver.getImageWidth(), 0.01f);
        assertEquals(0f, receiver.getImageHeight(), 0.01f);

        RectF avatarRect = new RectF(16f, 12f, 120f, 116f);
        DialogCell.syncAvatarImageCoords(receiver, avatarRect);
        assertEquals(16f, receiver.getImageX(), 0.01f);
        assertEquals(12f, receiver.getImageY(), 0.01f);
        assertEquals(104f, receiver.getImageWidth(), 0.01f);
        assertEquals(104f, receiver.getImageHeight(), 0.01f);
        assertFalse(receiver.isAspectFit());

        assertEquals(26, DialogCell.resolveCustomDialogAvatarRoundRadiusDp(false));
        assertEquals(28, DialogCell.resolveCustomDialogAvatarRoundRadiusDp(true));

        EveExamModels.ExamSummary exam = new EveExamModels.ExamSummary(
                "ex-1", "UPSC CSE", 120, "UPSC", 100, "Test 1", "", "", "live",
                1700000000000L, 1, "Mock 1", 1700000000, false,
                "/api/exams/ex-1/avatar?v=4", "\uD83D\uDCDA", 3);
        DialogCell.CustomDialog examDialog = EveExamDialogsMapper.toCustomDialog(exam);
        assertEquals("/api/exams/ex-1/avatar?v=4", examDialog.avatarUrl);
        assertEquals("\uD83D\uDCDA", examDialog.avatarEmoji);
        assertEquals(3, examDialog.avatarColor);
        assertTrue(EveBackendClient.resolveMediaUrl(examDialog.avatarUrl).startsWith("https://"));

        DialogCell.CustomDialog channelDialog = EveExamDialogsMapper.toAnnouncementChannelDialog(
                new EveExamRepository.AnnouncementChannelSummary(
                        "EVE Updates", "/api/announcement-channel/avatar?v=2", "Notice", 1700000000, 1700000000000L, 1));
        assertEquals("/api/announcement-channel/avatar?v=2", channelDialog.avatarUrl);
        assertTrue(EveBackendClient.resolveMediaUrl(channelDialog.avatarUrl).startsWith("https://"));
    }

    @Test
    public void perAccountGmailIsolation_bindsAndClearsWithoutLeakingToSecondPhone() {
        EveTelegramSessionManager mgr = EveTelegramSessionManager.getInstance();
        long tgAdmin = 100001L;
        long tgSecond = 200002L;
        mgr.bindEmailToTelegramUser(tgAdmin, null);
        mgr.bindEmailToTelegramUser(tgSecond, null);

        mgr.bindEmailToTelegramUser(tgAdmin, "pronlike9@gmail.com");
        assertEquals("pronlike9@gmail.com", mgr.getBoundEmailForTelegramUser(tgAdmin));
        assertNull(mgr.getBoundEmailForTelegramUser(tgSecond));

        assertTrue(mgr.isEmailBoundToAnyOtherTelegramUser("pronlike9@gmail.com", tgSecond));
        assertFalse(mgr.isEmailBoundToAnyOtherTelegramUser("pronlike9@gmail.com", tgAdmin));

        mgr.bindEmailToTelegramUser(tgSecond, "student2@gmail.com");
        assertEquals("student2@gmail.com", mgr.getBoundEmailForTelegramUser(tgSecond));
        assertEquals("pronlike9@gmail.com", mgr.getBoundEmailForTelegramUser(tgAdmin));

        mgr.bindEmailToTelegramUser(tgSecond, null);
        assertNull(mgr.getBoundEmailForTelegramUser(tgSecond));
        assertEquals("pronlike9@gmail.com", mgr.getBoundEmailForTelegramUser(tgAdmin));
    }

    @Test
    public void animateDpPlaybackLoopAndSplitSwitchHitbox_workAccurately() {
        String encoded = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(5368324170671202286L, new int[] { 0xFF112233, 0xFF445566 });
        EveAnimatedEmojiHelper.AnimatedAvatarSpec loopSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(encoded);
        assertNotNull(loopSpec);
        assertTrue(loopSpec.isAnimationEnabled());
        assertEquals(-1, loopSpec.getRepeatCount());

        String onceEncoded = EveAnimatedEmojiHelper.withAvatarPlaybackMode(encoded, EveAnimatedEmojiHelper.PLAYBACK_ONCE);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec onceSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(onceEncoded);
        assertNotNull(onceSpec);
        assertTrue(onceSpec.isAnimationEnabled());
        assertEquals(1, onceSpec.getRepeatCount());

        String offEncoded = EveAnimatedEmojiHelper.withAvatarPlaybackMode(encoded, EveAnimatedEmojiHelper.PLAYBACK_OFF);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec offSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(offEncoded);
        assertNotNull(offSpec);
        assertFalse(offSpec.isAnimationEnabled());
        assertEquals(0, offSpec.getRepeatCount());

        android.view.View rowView = new android.view.View(appContext);
        rowView.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(100, android.view.View.MeasureSpec.EXACTLY));
        rowView.layout(0, 0, 1000, 100);
        // Left-side text area must NOT toggle switch; only right dp(76) hit box toggles.
        assertFalse(EveAdminDialogUi.isNotificationsSwitchTap(rowView, 120f));
        assertFalse(EveAdminDialogUi.isNotificationsSwitchTap(rowView, 500f));
        assertTrue(EveAdminDialogUi.isNotificationsSwitchTap(rowView, 980f));

        EveExamModels.BroadcastItem imgItem = new EveExamModels.BroadcastItem(
                "b-1", "", "Notice", "general", 1700000000000L, "", "", 0, "", "/api/broadcasts/b-1/media?v=1");
        assertTrue(imgItem.hasImage());
        assertFalse(imgItem.hasSticker());
    }

    @Test
    public void customEmojiEntityExtractionAndNonPremiumGuard_detectsCustomEmojisAndWarnsOnlyNonPremium() {
        CharSequence decodedWithCustom = EveAnimatedEmojiHelper.decode(
                "[tg_emoji:5368324170671202286:\u2620\uFE0F] Exam Update", null, true);
        java.util.ArrayList<org.telegram.tgnet.TLRPC.MessageEntity> entities =
                EveTelegramSessionManager.extractCustomEmojiEntities(decodedWithCustom);
        assertNotNull(entities);
        assertEquals(1, entities.size());
        assertTrue(entities.get(0) instanceof org.telegram.tgnet.TLRPC.TL_messageEntityCustomEmoji);
        assertEquals(5368324170671202286L,
                ((org.telegram.tgnet.TLRPC.TL_messageEntityCustomEmoji) entities.get(0)).document_id);
        assertEquals(0, entities.get(0).offset);
        assertTrue(entities.get(0).length > 0);

        assertTrue(EveTelegramSessionManager.shouldWarnNonPremiumCustomEmoji(decodedWithCustom, false));
        assertFalse(EveTelegramSessionManager.shouldWarnNonPremiumCustomEmoji(decodedWithCustom, true));

        CharSequence plainDecoded = EveAnimatedEmojiHelper.decode("Plain notice \u2764\uFE0F", null, true);
        assertNull(EveTelegramSessionManager.extractCustomEmojiEntities(plainDecoded));
        assertFalse(EveTelegramSessionManager.shouldWarnNonPremiumCustomEmoji(plainDecoded, false));
        assertFalse(EveTelegramSessionManager.shouldWarnNonPremiumCustomEmoji(null, false));
    }
}
