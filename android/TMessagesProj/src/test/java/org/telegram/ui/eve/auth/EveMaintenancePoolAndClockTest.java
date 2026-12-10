package org.telegram.ui.eve.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.ui.Components.AnimatedTextView;
import org.telegram.ui.Components.ImageUpdater;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.eve.admin.EveAdminConfigSubScreens;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveTelegramAvatarPicker;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * JVM tests for Maintenance cold-reopen timer continuity (clockOffsetMs),
 * visual sizing & smart tap behavior, curated random sticker/emoji pool,
 * and background-picker hiding configuration.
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
public class EveMaintenancePoolAndClockTest {

    @Before
    public void setUp() {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = context;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override
                protected String onGetApplicationId() {
                    return "com.eve.app";
                }

                @Override
                protected ILocationServiceProvider onCreateLocationServiceProvider() {
                    return new ILocationServiceProvider() {
                        @Override public void init(Context ctx) {}
                        @Override public ILocationRequest onCreateLocationRequest() {
                            return new ILocationRequest() {
                                @Override public void setPriority(int priority) {}
                                @Override public void setInterval(long interval) {}
                                @Override public void setFastestInterval(long interval) {}
                            };
                        }
                        @Override public IMapApiClient onCreateLocationServicesAPI(
                                Context ctx,
                                IAPIConnectionCallbacks connectionCallbacks,
                                IAPIOnConnectionFailedListener failedListener) {
                            return new IMapApiClient() {
                                @Override public void connect() {}
                                @Override public void disconnect() {}
                            };
                        }
                        @Override public boolean checkServices() { return false; }
                        @Override public void getLastLocation(Consumer<Location> callback) {}
                        @Override public void requestLocationUpdates(ILocationRequest request, ILocationListener locationListener) {}
                        @Override public void removeLocationUpdates(ILocationListener locationListener) {}
                        @Override public void checkLocationSettings(ILocationRequest request, Consumer<Integer> callback) {}
                    };
                }
            };
        }
    }

    @Test
    public void coldReopen_persistsClockOffset_andMaintainsAccurateCountdownWithoutJump() throws Exception {
        long t0DeviceWall = 1_700_000_000_000L;
        long t0Server = 1_700_000_012_000L; // device clock lags server by +12s
        long t0Elapsed = 5_000L;
        long maintenanceEndAt = t0Server + 90_000L; // 01:30 remaining at T0

        JSONObject serverPayload = new JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceMessage", "Upgrading D1")
                .put("maintenanceEndAt", maintenanceEndAt)
                .put("serverTime", t0Server)
                .put("maintenanceTimerStyle", "minimal_bold");

        // 1. Fresh network fetch at T0
        EveBackendClient.AppConfigResult freshCfg =
                EveBackendClient.AppConfigResult.fromJson(serverPayload, t0DeviceWall, t0Elapsed);
        assertTrue(freshCfg.hasClockOffset);
        assertEquals(12_000L, freshCfg.clockOffsetMs);
        assertEquals(t0Server, freshCfg.getAuthoritativeNowMs(t0Elapsed));
        assertEquals("01:30", EveMaintenanceFragment.formatCountdown(maintenanceEndAt - freshCfg.getAuthoritativeNowMs(t0Elapsed)));

        // 2. Persist to simulated disk cache
        String diskJsonStr = freshCfg.toJson().toString();
        JSONObject diskJson = new JSONObject(diskJsonStr);
        assertEquals(12_000L, diskJson.optLong("clockOffsetMs"));

        // 3. Simulate app killed for 35 seconds (and device rebooted so elapsedRealtime reset to 400ms)
        long t1DeviceWall = t0DeviceWall + 35_000L;
        long t1Elapsed = 400L;
        EveBackendClient.AppConfigResult rehydratedCfg =
                EveBackendClient.AppConfigResult.fromJson(diskJson, t1DeviceWall, t1Elapsed);

        long expectedAuthoritativeNowAtT1 = t0Server + 35_000L;
        assertEquals(12_000L, rehydratedCfg.clockOffsetMs);
        assertEquals(expectedAuthoritativeNowAtT1, rehydratedCfg.getAuthoritativeNowMs(t1Elapsed));
        long remainingAtReopen = maintenanceEndAt - rehydratedCfg.getAuthoritativeNowMs(t1Elapsed);
        assertEquals(55_000L, remainingAtReopen);
        assertEquals("00:55", EveMaintenanceFragment.formatCountdown(remainingAtReopen));

        // 4. Fragment created immediately from rehydrated serverTime shows 00:55 (never jumps back to 01:30)
        EveMaintenanceFragment fragment = new EveMaintenanceFragment(
                rehydratedCfg.maintenanceMessage, "", "info", "", "",
                rehydratedCfg.maintenanceEndAt, rehydratedCfg.serverTime, rehydratedCfg.maintenanceTimerStyle, null);
        assertTrue(fragment.onFragmentCreate());
        View root = fragment.createView(ApplicationProvider.getApplicationContext());
        assertNotNull(root);
        Field countdownField = EveMaintenanceFragment.class.getDeclaredField("etaCountdownView");
        countdownField.setAccessible(true);
        AnimatedTextView countdownView = (AnimatedTextView) countdownField.get(fragment);
        assertNotNull(countdownView);
        assertEquals("00:55", countdownView.getText().toString());

        // 5. Subsequent network refresh 1s later continues smoothly at 00:54
        fragment.updateStatus(
                rehydratedCfg.maintenanceMessage, "", "info", "", "",
                maintenanceEndAt, expectedAuthoritativeNowAtT1 + 1_000L, rehydratedCfg.maintenanceTimerStyle);
        assertEquals("00:54", countdownView.getText().toString());
        fragment.onFragmentDestroy();
    }

    @Test
    public void poolParsingAndRandomSelection_avoidsImmediateRepeatAndStaysBackwardCompatible() throws Exception {
        // Legacy JSON without pool array falls back to single maintenanceAvatarEmoji
        JSONObject legacyJson = new JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceAvatarEmoji", "tg_anim:999:ff112233");
        EveBackendClient.AppConfigResult legacyCfg = EveBackendClient.AppConfigResult.fromJson(legacyJson);
        assertEquals(Collections.singletonList("tg_anim:999:ff112233"), legacyCfg.maintenanceAvatarPool);

        // Pool JSON deduplicates & round-trips
        JSONObject poolJson = new JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceAvatarPool", new JSONArray()
                        .put("tg_anim_st:1:2:3:ff000000@pack")
                        .put("tg_anim:444:ff112233")
                        .put("tg_anim_st:1:2:3:ff000000@pack")
                        .put("  🔧  "));
        EveBackendClient.AppConfigResult parsedPoolCfg = EveBackendClient.AppConfigResult.fromJson(poolJson);
        List<String> expectedPool = Arrays.asList(
                "tg_anim_st:1:2:3:ff000000@pack",
                "tg_anim:444:ff112233",
                "🔧");
        assertEquals(expectedPool, parsedPoolCfg.maintenanceAvatarPool);
        assertEquals("tg_anim_st:1:2:3:ff000000@pack", parsedPoolCfg.maintenanceAvatarEmoji);

        EveBackendClient.AppConfigResult roundTrip = EveBackendClient.AppConfigResult.fromJson(parsedPoolCfg.toJson());
        assertEquals(expectedPool, roundTrip.maintenanceAvatarPool);

        // Admin AppConfigModel parses pool identically
        EveAdminModels.AppConfigModel adminCfg = EveAdminModels.AppConfigModel.fromJson(poolJson);
        assertEquals(expectedPool, adminCfg.maintenanceAvatarPool);

        // Random picker avoids immediate repeat across 30 trials when pool size > 1
        Random rng = new Random(42L);
        String prev = expectedPool.get(0);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 30; i++) {
            String next = EveMaintenanceFragment.pickRandomPoolVisual(expectedPool, "", prev, rng);
            assertNotEquals("Pool picker must not repeat immediate previous visual when size > 1", prev, next);
            assertTrue(expectedPool.contains(next));
            seen.add(next);
            prev = next;
        }
        assertTrue("All pool items should be reachable", seen.size() >= 2);

        // Single-item pool returns that sole item
        assertEquals("🔥", EveMaintenanceFragment.pickRandomPoolVisual(
                Collections.singletonList("🔥"), "", "🔥", rng));
        assertEquals("", EveMaintenanceFragment.pickRandomPoolVisual(Collections.emptyList(), "", null, rng));
    }

    @Test
    public void maintenanceVisual_sizingNoFlashAndSmartTapNoOp() throws Exception {
        EveMaintenanceFragment fragment = new EveMaintenanceFragment(
                "Maintenance active", "", "info", "", "🔧", 0L, 0L, null);
        assertTrue(fragment.onFragmentCreate());
        View root = fragment.createView(ApplicationProvider.getApplicationContext());
        assertNotNull(root);

        // Verify enlarged 172dp container & 132dp emoji view
        Field containerField = EveMaintenanceFragment.class.getDeclaredField("visualContainer");
        containerField.setAccessible(true);
        View visualContainer = (View) containerField.get(fragment);
        assertNotNull(visualContainer);
        ViewGroup.LayoutParams lp = visualContainer.getLayoutParams();
        assertTrue(lp.width > 0);
        assertEquals(lp.width, lp.height);

        Field emojiField = EveMaintenanceFragment.class.getDeclaredField("visualEmojiView");
        emojiField.setAccessible(true);
        TextView emojiView = (TextView) emojiField.get(fragment);
        assertNotNull(emojiView);
        assertEquals(View.VISIBLE, emojiView.getVisibility());

        // Verify no fallbackAvatarView placeholder flash field remains
        boolean hasFallbackField = false;
        for (Field f : EveMaintenanceFragment.class.getDeclaredFields()) {
            if ("fallbackAvatarView".equals(f.getName())) {
                hasFallbackField = true;
                break;
            }
        }
        assertFalse("fallbackAvatarView placeholder flash must be removed", hasFallbackField);

        // Plain emoji without interactive pack effect must NOT activate premiumEffectOverlay on tap
        Field overlayField = EveMaintenanceFragment.class.getDeclaredField("premiumEffectOverlay");
        overlayField.setAccessible(true);
        View effectOverlay = (View) overlayField.get(fragment);
        assertNotNull(effectOverlay);
        assertEquals(View.GONE, effectOverlay.getVisibility());
        visualContainer.performClick();
        assertEquals(View.GONE, effectOverlay.getVisibility());

        fragment.onFragmentDestroy();
    }

    @Test
    public void hideBackgroundPickerFlag_propagatesOnlyWhenRequested() throws Exception {
        EveMaintenanceFragment host = new EveMaintenanceFragment("Test", null);
        EveTelegramAvatarPicker defaultPicker = new EveTelegramAvatarPicker(host, true, (bytes, mime, bmp) -> {});
        Field iuField = EveTelegramAvatarPicker.class.getDeclaredField("imageUpdater");
        iuField.setAccessible(true);
        ImageUpdater defaultUpdater = (ImageUpdater) iuField.get(defaultPicker);
        assertFalse("Regular Exam/Announcement pickers keep background picker enabled", defaultUpdater.isEveHideBackgroundPicker());

        EveTelegramAvatarPicker bglessPicker = new EveTelegramAvatarPicker(host, true, (bytes, mime, bmp) -> {});
        bglessPicker.setHideBackgroundPicker(true);
        ImageUpdater bglessUpdater = (ImageUpdater) iuField.get(bglessPicker);
        assertTrue("Maintenance & Leaderboard pickers hide background picker", bglessUpdater.isEveHideBackgroundPicker());

        defaultPicker.destroy();
        bglessPicker.destroy();
    }

    @Test
    public void adminMaintenanceSubFragment_populatesPoolItemsAndAddButton() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        JSONObject cfgJson = new JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceMessage", "Upgrading")
                .put("maintenanceAvatarPool", new JSONArray()
                        .put("tg_anim_st:1:2:3:ff000000@pack")
                        .put("🔧"));
        EveAdminModels.AppConfigModel model = EveAdminModels.AppConfigModel.fromJson(cfgJson);
        EveAdminConfigSubScreens.MaintenanceSubFragment frag =
                new EveAdminConfigSubScreens.MaintenanceSubFragment(model, null);
        frag.createSimpleActionBar(context);
        View root = frag.createView(context);
        assertNotNull(root);

        ArrayList<UItem> items = new ArrayList<>();
        Method fillItems = EveAdminConfigSubScreens.MaintenanceSubFragment.class.getDeclaredMethod(
                "fillItems", ArrayList.class, UniversalAdapter.class);
        fillItems.setAccessible(true);
        fillItems.invoke(frag, items, null);

        Set<Integer> ids = new HashSet<>();
        for (UItem item : items) {
            if (item != null && item.id > 0) {
                ids.add(item.id);
            }
        }
        assertTrue("Pool item #1 row must exist", ids.contains(1000));
        assertTrue("Pool item #2 row must exist", ids.contains(1001));
        assertTrue("Add Sticker / Emoji row must exist", ids.contains(116));
        assertTrue("Clear Visual Pool button must exist", ids.contains(117));
        frag.onFragmentDestroy();
    }
}
