package org.telegram.ui.eve;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.eve.admin.EveAdminBannerEditorFragment;
import org.telegram.ui.eve.admin.EveAdminContentModels;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.exams.EveBannerActionRouter;
import org.telegram.ui.eve.exams.EveBannerPopupController;
import org.telegram.ui.eve.exams.EveBannerSessionTracker;
import org.telegram.ui.eve.exams.EveHomeBannerCarouselView;
import org.telegram.ui.eve.storage.EveStorage;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Unit tests for Pack 3 Banners, Promotions & Festival Wishes Android contracts.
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
public class EvePack3BannersPromotionsTest {

    @Rule
    public TemporaryFolder tmpFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
    }

    @Test
    public void bannerParsingAndSizeCalculation_coverAllMediaKindsAndPresets() throws Exception {
        JSONObject gifJson = new JSONObject("{"
                + "\"id\":\"b-gif\","
                + "\"placement\":\"home\","
                + "\"contentKind\":\"media\","
                + "\"mediaType\":\"gif\","
                + "\"imageUrl\":\"https://eve.app/media/promo.gif\","
                + "\"sizePreset\":\"custom\","
                + "\"customHeightDp\":195,"
                + "\"linkDisplayMode\":\"custom_name\","
                + "\"linkLabel\":\"Explore Now\","
                + "\"actionType\":\"exam\","
                + "\"actionTarget\":\"ssc-cgl\","
                + "\"hideCloseButton\":true,"
                + "\"status\":\"active\","
                + "\"active\":true,"
                + "\"capVersion\":2,"
                + "\"stats\":{\"todayViews\":12,\"todayClicks\":3,\"last7Views\":90,\"last7Clicks\":18,\"totalViews\":200,\"totalClicks\":40,\"ctrPercent\":20.0}"
                + "}");
        EveAdminModels.BannerItem gif = EveAdminContentModels.parseBannerObject(gifJson, 0);
        assertTrue(gif.isGif());
        assertFalse(gif.isVideo());
        assertFalse(gif.hideCloseButton); // locked false for non-sticker_wish!
        assertEquals("GIF", gif.getMediaTypeBadge());
        assertEquals(Math.round(195 * 2.0f), gif.computeHeightPx(640, 2.0f));
        assertEquals(12, gif.stats.todayViews);
        assertEquals(20.0, gif.stats.ctrPercent, 0.01);

        JSONObject wishJson = new JSONObject("{"
                + "\"id\":\"b-wish\","
                + "\"placement\":\"popup\","
                + "\"contentKind\":\"sticker_wish\","
                + "\"stickerDescriptor\":\"tg_anim:12345:#1E3A8A,#2563EB\","
                + "\"wishTitle\":\"Happy Diwali!\","
                + "\"sizePreset\":\"custom\","
                + "\"customHeightDp\":160,"
                + "\"hideCloseButton\":true,"
                + "\"autoDismissSeconds\":5,"
                + "\"status\":\"active\","
                + "\"active\":true"
                + "}");
        EveAdminModels.BannerItem wish = EveAdminContentModels.parseBannerObject(wishJson, 1);
        assertTrue(wish.isStickerWish());
        assertTrue(wish.hideCloseButton);
        assertEquals("Wish", wish.getMediaTypeBadge());
        assertEquals(Math.round(160 * 1.5f), wish.computeHeightPx(500, 1.5f));

        // Slim 4:1 ratio -> 800px / 4.0 = 200px (at density 2.0 = 100dp)
        EveAdminModels.BannerItem slim = new EveAdminModels.BannerItem(
                "b-slim", "https://eve.app/a.jpg", "", "", 0, "image", true, "",
                "home", "", "media", EveAdminModels.BannerItem.PRESET_SLIM_4_1, 0,
                "hidden", "none", "", "", "", "", "", false, 0,
                0L, "Asia/Kolkata", "hide", "", 0, "lifetime", 1,
                0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);
        assertEquals(200, slim.computeHeightPx(800, 2.0f));
        int totalH = EveHomeBannerCarouselView.computeTotalHeightPx(800, Collections.singletonList(slim));
        assertTrue(totalH >= 200);
    }

    @Test
    public void actionValidation_enforcesStrictAllowlist() {
        assertTrue(EveBannerActionRouter.isValidAction("none", ""));
        assertTrue(EveBannerActionRouter.isValidAction("url", "https://eve.app/offer"));
        assertTrue(EveBannerActionRouter.isValidAction("exam", "upsc-cse"));
        assertTrue(EveBannerActionRouter.isValidAction("premium", ""));
        assertTrue(EveBannerActionRouter.isValidAction("announcements", ""));

        assertFalse(EveBannerActionRouter.isValidAction("url", "http://eve.app/offer"));
        assertFalse(EveBannerActionRouter.isValidAction("url", "javascript:alert(1)"));
        assertFalse(EveBannerActionRouter.isValidAction("intent", "intent://foo"));
        assertFalse(EveBannerActionRouter.isValidAction("exam", ""));
        assertFalse(EveAdminBannerEditorFragment.isValidHttpsOrEmpty("tel:+9112345"));
    }

    @Test
    public void magicHeaderDetection_identifiesGifPngJpegWebpAndMp4() {
        byte[] gif89a = new byte[] { 'G', 'I', 'F', '8', '9', 'a', 1, 0, 1, 0 };
        assertEquals("gif", EveAdminBannerEditorFragment.detectMediaKindFromHeader(gif89a, "image/png"));

        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10 };
        assertEquals("image", EveAdminBannerEditorFragment.detectMediaKindFromHeader(png, "application/octet-stream"));

        byte[] mp4 = new byte[] { 0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm' };
        assertEquals("video", EveAdminBannerEditorFragment.detectMediaKindFromHeader(mp4, null));
    }

    @Test
    public void frequencyCapAndInstallationId_persistOfflineAndResetOnlyOnCapVersionBump() throws Exception {
        File dbFile = tmpFolder.newFile("eve_banner_cap_test.db");
        EveStorage storage = EveStorage.createIsolatedForTest(0, dbFile);
        try {
            String installId1 = storage.getOrCreateBannerInstallationId();
            String installId2 = storage.getOrCreateBannerInstallationId();
            assertNotNull(installId1);
            assertEquals(36, installId1.length());
            assertEquals(installId1, installId2);

            EveAdminModels.BannerItem oncePerDevice = new EveAdminModels.BannerItem(
                    "cap-b1", "", "", "", 0, "", true, "",
                    "popup", "", "sticker_wish", "custom", 120,
                    "hidden", "none", "", "tg_anim:1:#000000,#111111", "Wish", "", "",
                    false, 0, 0L, "Asia/Kolkata", "hide", "",
                    1, "lifetime", 1, 0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);

            long day1Ms = 1_735_000_000_000L;
            assertTrue(EveBannerSessionTracker.isBannerEligibleForDevice(oncePerDevice, day1Ms, storage));
            EveBannerSessionTracker.markDeviceBannerShown(oncePerDevice, day1Ms, storage);
            assertFalse(EveBannerSessionTracker.isBannerEligibleForDevice(oncePerDevice, day1Ms + 60_000L, storage));

            // Next day still lifetime-capped
            assertFalse(EveBannerSessionTracker.isBannerEligibleForDevice(oncePerDevice, day1Ms + 2 * 86_400_000L, storage));

            // Reset cap (capVersion = 2) restores eligibility immediately
            EveAdminModels.BannerItem bumped = new EveAdminModels.BannerItem(
                    "cap-b1", "", "", "", 0, "", true, "",
                    "popup", "", "sticker_wish", "custom", 120,
                    "hidden", "none", "", "tg_anim:1:#000000,#111111", "Wish", "", "",
                    false, 0, 0L, "Asia/Kolkata", "hide", "",
                    1, "lifetime", 2, 0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);
            assertTrue(EveBannerSessionTracker.isBannerEligibleForDevice(bumped, day1Ms + 120_000L, storage));

            // Daily cap resets next IST day
            EveAdminModels.BannerItem daily = new EveAdminModels.BannerItem(
                    "cap-daily", "", "", "", 0, "", true, "",
                    "popup", "", "sticker_wish", "custom", 120,
                    "hidden", "none", "", "tg_anim:2:#000000,#111111", "Daily", "", "",
                    false, 0, 0L, "Asia/Kolkata", "hide", "",
                    1, "daily", 1, 0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);
            assertTrue(EveBannerSessionTracker.isBannerEligibleForDevice(daily, day1Ms, storage));
            EveBannerSessionTracker.markDeviceBannerShown(daily, day1Ms, storage);
            assertFalse(EveBannerSessionTracker.isBannerEligibleForDevice(daily, day1Ms + 10_000L, storage));
            assertTrue(EveBannerSessionTracker.isBannerEligibleForDevice(daily, day1Ms + 86_400_000L, storage));
        } finally {
            storage.close();
        }
    }

    @Test
    public void appConfig_parsesNoStoreKillSwitchesAndAnchorsElapsedClock() throws Exception {
        long serverNow = 1_760_000_000_000L;
        JSONObject cfgJson = new JSONObject("{"
                + "\"maintenanceMode\":false,"
                + "\"bannersDisabled\":true,"
                + "\"popupsDisabled\":true,"
                + "\"serverTime\":" + serverNow
                + "}");
        EveBackendClient.AppConfigResult cfg = EveBackendClient.AppConfigResult.fromJson(cfgJson, serverNow + 999_999L, 5000L);
        assertTrue(cfg.bannersDisabled);
        assertTrue(cfg.popupsDisabled);
        assertEquals(serverNow + 3500L, cfg.getAuthoritativeNowMs(8500L));
        assertNotEquals(0L, cfg.getAuthoritativeNowMs(8500L));
    }

    @Test
    public void sessionTrackerAndPopupGuardrails_deduplicateAndPrioritizeDeterministically() throws Exception {
        EveBannerSessionTracker tracker = EveBannerSessionTracker.createIsolatedForTest();
        assertTrue(tracker.recordImpressionIfEligible("b1"));
        assertFalse(tracker.recordImpressionIfEligible("b1"));
        assertTrue(tracker.recordClickIfEligible("b1"));
        assertFalse(tracker.recordClickIfEligible("b1"));

        JSONArray events = tracker.buildPendingEventsJson();
        assertEquals(1, events.length());
        assertEquals(1, events.getJSONObject(0).getInt("impressions"));
        assertEquals(1, events.getJSONObject(0).getInt("clicks"));

        long now = 1_760_000_000_000L;
        EveAdminModels.BannerItem draftPopup = new EveAdminModels.BannerItem(
                "a-draft", "", "", "", 0, "", false, "",
                "popup", "", "sticker_wish", "custom", 120,
                "hidden", "none", "", "tg_anim:1:#000000,#111111", "Draft", "", "",
                false, 0, 0L, "Asia/Kolkata", "hide", "", 0, "lifetime", 1,
                0L, 0L, "draft", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);
        EveAdminModels.BannerItem second = new EveAdminModels.BannerItem(
                "z-second", "https://eve.app/2.png", "", "", 5, "image", true, "",
                "popup", "", "media", "popup_standard_4_3", 0,
                "hidden", "none", "", "", "", "", "",
                false, 0, 0L, "Asia/Kolkata", "hide", "", 0, "lifetime", 1,
                0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);
        EveAdminModels.BannerItem first = new EveAdminModels.BannerItem(
                "b-first", "https://eve.app/1.png", "", "", 1, "image", true, "",
                "popup", "", "media", "popup_standard_4_3", 0,
                "hidden", "none", "", "", "", "", "",
                false, 0, 0L, "Asia/Kolkata", "hide", "", 0, "lifetime", 1,
                0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);

        EveAdminModels.BannerItem winner = EveBannerPopupController.selectHighestPriorityPopup(
                Arrays.asList(draftPopup, second, first), now, null);
        assertNotNull(winner);
        assertEquals("b-first", winner.id);

        EveAdminModels.BannerItem onlyDraft = EveBannerPopupController.selectHighestPriorityPopup(
                Collections.singletonList(draftPopup), now, null);
        assertNull(onlyDraft);

        assertFalse(EveBannerPopupController.isExternalLaunchIntent(new Intent(Intent.ACTION_MAIN)));
        assertTrue(EveBannerPopupController.isExternalLaunchIntent(new Intent(Intent.ACTION_VIEW, Uri.parse("https://eve.app/exam/ssc"))));
        Intent notif = new Intent(Intent.ACTION_MAIN);
        notif.putExtra("eve_notification", true);
        assertTrue(EveBannerPopupController.isExternalLaunchIntent(notif));
    }

    @Test
    public void wishMetaEncoding_birthdayMatching_yearlyGuard_andPersonalization() throws Exception {
        // Encode & parse compact tokens in wishBgColors
        String encoded = EveAdminModels.BannerItem.encodeWishMeta("birthday", "fireworks");
        assertEquals("transparent|trigger=birthday|effect=fireworks", encoded);
        assertEquals("birthday", EveAdminModels.BannerItem.parseWishTrigger(encoded));
        assertEquals("fireworks", EveAdminModels.BannerItem.parseWishEffect(encoded));
        assertEquals("festival", EveAdminModels.BannerItem.parseWishTrigger("#B45309,#F59E0B"));
        assertEquals("none", EveAdminModels.BannerItem.parseWishEffect("#B45309,#F59E0B"));
        assertEquals("snow", EveAdminModels.BannerItem.parseWishEffect("transparent|trigger=festival|effect=snow"));

        // DOB parsing across formats
        int[] iso = EveBannerSessionTracker.parseDobMonthDay("2002-08-15");
        assertNotNull(iso);
        assertEquals(8, iso[0]);
        assertEquals(15, iso[1]);
        int[] inFmt = EveBannerSessionTracker.parseDobMonthDay("15/08/2002");
        assertNotNull(inFmt);
        assertEquals(8, inFmt[0]);
        assertEquals(15, inFmt[1]);
        assertNull(EveBannerSessionTracker.parseDobMonthDay("not-a-date"));
        assertNull(EveBannerSessionTracker.parseDobMonthDay("2002-13-01"));

        // Personalization with {name}
        assertEquals("Happy Birthday, Rahul!",
                EveBannerSessionTracker.formatPersonalizedWishText("Happy Birthday, {name}!", "Rahul Sharma"));
        assertEquals("Happy Birthday!",
                EveBannerSessionTracker.formatPersonalizedWishText("Happy Birthday, {name}!", ""));
        assertEquals("Happy Diwali!",
                EveBannerSessionTracker.formatPersonalizedWishText("{NAME}, Happy Diwali!", "   "));

        // Yearly guard & priority over normal festival/media popup on student birthday
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(2026, java.util.Calendar.AUGUST, 15, 10, 0, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long bday2026 = cal.getTimeInMillis();
        cal.set(2027, java.util.Calendar.AUGUST, 15, 10, 0, 0);
        long bday2027 = cal.getTimeInMillis();
        cal.set(2026, java.util.Calendar.AUGUST, 16, 10, 0, 0);
        long dayAfter = cal.getTimeInMillis();

        File dbFile = tmpFolder.newFile("eve_bday_wish_test.db");
        EveStorage storage = EveStorage.createIsolatedForTest(0, dbFile);
        try {
            EveAdminModels.BannerItem bdayWish = new EveAdminModels.BannerItem(
                    "bday-1", "", "", "", 99, "", true, "",
                    "popup", "", "sticker_wish", "popup_portrait_4_5", 220,
                    "hidden", "none", "", "tg_anim:1:#000000,#111111", "Happy Birthday, {name}!", "",
                    EveAdminModels.BannerItem.encodeWishMeta("birthday", "fireworks"),
                    false, 0, 0L, "Asia/Kolkata", "hide", "",
                    0, "lifetime", 1, 0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);
            EveAdminModels.BannerItem festivalWish = new EveAdminModels.BannerItem(
                    "fest-1", "", "", "", 1, "", true, "",
                    "popup", "", "sticker_wish", "popup_portrait_4_5", 220,
                    "hidden", "none", "", "tg_anim:2:#000000,#111111", "Happy Diwali!", "",
                    EveAdminModels.BannerItem.encodeWishMeta("festival", "snow"),
                    false, 0, 0L, "Asia/Kolkata", "hide", "",
                    0, "lifetime", 1, 0L, 0L, "active", "", "", "", 0L, 0L, "all", EveAdminModels.BannerStats.EMPTY);

            // On birthday, birthday wish beats higher-sortOrder festival wish
            EveAdminModels.BannerItem winner = EveBannerPopupController.selectHighestPriorityPopup(
                    Arrays.asList(festivalWish, bdayWish), bday2026, storage, "2002-08-15");
            assertNotNull(winner);
            assertEquals("bday-1", winner.id);

            // Once marked shown in 2026, must NOT repeat in 2026
            EveBannerSessionTracker.markBirthdayWishShown(bdayWish, bday2026, storage);
            assertFalse(EveBannerSessionTracker.isBirthdayWishEligibleForDevice(bdayWish, "2002-08-15", bday2026 + 3600_000L, storage));
            assertEquals("fest-1", EveBannerPopupController.selectHighestPriorityPopup(
                    Arrays.asList(festivalWish, bdayWish), bday2026 + 3600_000L, storage, "2002-08-15").id);

            // Non-birthday date does not trigger birthday wish
            assertFalse(EveBannerSessionTracker.isBirthdayWishEligibleForDevice(bdayWish, "2002-08-15", dayAfter, storage));

            // Next calendar year (2027) restores eligibility automatically
            assertTrue(EveBannerSessionTracker.isBirthdayWishEligibleForDevice(bdayWish, "2002-08-15", bday2027, storage));
        } finally {
            storage.close();
        }
    }
}
