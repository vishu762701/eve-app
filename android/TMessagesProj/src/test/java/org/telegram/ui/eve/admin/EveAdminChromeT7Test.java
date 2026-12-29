package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextEmoji;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveTelegramSessionManager;

import java.util.concurrent.atomic.AtomicReference;

/**
 * T7 Robolectric tests verifying T4/T6 class splits and Android UI chrome helpers.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveAdminChromeT7Test {

    @Test
    public void t4AndT6SplitClassesAndFragmentsExist() throws Exception {
        ClassLoader cl = EveAdminChromeT7Test.class.getClassLoader();
        String[] requiredClasses = {
                "org.telegram.ui.eve.admin.EveAdminDialogUi",
                "org.telegram.ui.eve.admin.EveAdminExamEditorFragment",
                "org.telegram.ui.eve.admin.EveAdminQuestionDialogs",
                "org.telegram.ui.eve.admin.EveAdminAvatarChrome",
                "org.telegram.ui.eve.admin.EveAdminFormatting",
                "org.telegram.ui.eve.admin.EveAdminRepoCore",
                "org.telegram.ui.eve.admin.EveAdminExamsRepository",
                "org.telegram.ui.eve.admin.EveAdminStudentsRepository",
                "org.telegram.ui.eve.admin.EveAdminRevenueRepository",
                "org.telegram.ui.eve.admin.EveAdminContentRepository",
                "org.telegram.ui.eve.admin.EveAdminSystemRepository",
                "org.telegram.ui.eve.admin.EveAdminExamModels",
                "org.telegram.ui.eve.admin.EveAdminUserModels",
                "org.telegram.ui.eve.admin.EveAdminRevenueModels",
                "org.telegram.ui.eve.admin.EveAdminContentModels",
                "org.telegram.ui.eve.admin.EveAdminSystemModels",
                "org.telegram.ui.eve.admin.EveAdminGeneratedTestsReviewFragment",
                "org.telegram.ui.Components.VectorAvatarThumbDrawable"
        };
        for (String name : requiredClasses) {
            assertNotNull("Missing class " + name, Class.forName(name, false, cl));
        }
    }

    @Test
    public void t6_appendConfigDiffLine_formatsOnlyChangedValuesAndBoundsLength() {
        StringBuilder diff = new StringBuilder();
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Mode", "OFF", "OFF");
        assertEquals("", diff.toString());

        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Mode", "OFF", "ON");
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Banner", "", "Scheduled downtime");
        String veryLong = "1234567890123456789012345678901234567890123456789012345678901234567890";
        EveAdminUiChrome.appendConfigDiffLine(diff, "Master Prompt", "Old", veryLong);

        String out = diff.toString();
        assertTrue(out.contains("• Maintenance Mode: OFF -> ON"));
        assertTrue(out.contains("• Maintenance Banner: (empty) -> Scheduled downtime"));
        assertTrue(out.contains("• Master Prompt: Old -> "));
        assertTrue(out.contains("..."));
        assertFalse(out.contains(veryLong));
    }

    @Test
    public void sheetHostAndStyleDialogEditTextEmoji_contractAndMarkupRoundTrip() throws Exception {
        assertNotNull(EveAnimatedEmojiHelper.SheetHost.class.getConstructor(
                Context.class, String.class, Theme.ResourcesProvider.class));
        assertNotNull(EveAnimatedEmojiHelper.SheetHost.class.getField("sheet"));
        assertNotNull(EveAnimatedEmojiHelper.SheetHost.class.getField("root"));
        assertNotNull(EveAnimatedEmojiHelper.SheetHost.class.getField("scrollView"));
        assertNotNull(EveAnimatedEmojiHelper.SheetHost.class.getField("formColumn"));
        assertNotNull(EveAnimatedEmojiHelper.class.getMethod(
                "createEditTextEmoji",
                Context.class,
                SizeNotifierFrameLayout.class,
                BaseFragment.class,
                String.class,
                String.class,
                boolean.class,
                int.class,
                Theme.ResourcesProvider.class));
        assertNotNull(EveAnimatedEmojiHelper.EmojiHostSizeNotifierFrameLayout.class.getMethod(
                "setScrollContentTarget",
                View.class));
        assertTrue(EditTextEmoji.STYLE_DIALOG != EditTextEmoji.STYLE_FRAGMENT);

        SpannableStringBuilder decodedStatic = EveAnimatedEmojiHelper.decode(
                "[tg_emoji:5368324170671202286:💀]", null, false);
        assertEquals("💀", decodedStatic.toString());
        assertEquals("💀", EveAnimatedEmojiHelper.stripMarkupToPlainText("[tg_emoji:5368324170671202286:💀]"));
    }

    @Test
    public void sendBroadcast_animatedEmojiOnlyPayloadIncludesExplicitTypeAndAudience() throws Exception {
        AtomicReference<String> sentBody = new AtomicReference<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            sentBody.set(body);
            return new EveBackendClient.HttpResponse(201, "{\"success\":true,\"data\":{\"id\":\"bc-1\"}}");
        });
        EveAdminRepository repo = new EveAdminRepository(client);
        repo.sendBroadcast("jwt-1", "", "[tg_emoji:5368324170671202286:💀]", "", "", 0, "");
        JSONObject payload = new JSONObject(sentBody.get());
        assertEquals("", payload.getString("title"));
        assertEquals("[tg_emoji:5368324170671202286:💀]", payload.getString("message"));
        assertEquals("general", payload.getString("type"));
        assertEquals("All Users", payload.getString("targetCategory"));
    }

    @Test
    public void sendBroadcast_setsDispatchedToTelegramFlagOnlyWhenDispatched() throws Exception {
        AtomicReference<String> sentBody = new AtomicReference<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            sentBody.set(body);
            return new EveBackendClient.HttpResponse(201, "{\"success\":true,\"data\":{\"id\":\"bc-2\"}}");
        });
        EveAdminRepository repo = new EveAdminRepository(client);
        repo.sendBroadcast("jwt-1", "Heading", "Hello", "", "", 0, "", 0L, true);
        JSONObject dispatchedPayload = new JSONObject(sentBody.get());
        assertTrue(dispatchedPayload.optBoolean("dispatchedToTelegram", false));

        repo.sendBroadcast("jwt-1", "Heading", "Scheduled", "", "", 0, "", 1700000000000L, false);
        JSONObject pendingPayload = new JSONObject(sentBody.get());
        assertFalse(pendingPayload.has("dispatchedToTelegram"));
    }

    @Test
    public void animatedAvatarPlaybackMode_encodesParsesAndCapsWithin128Chars() {
        String emojiBase = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(
                5368324170671202286L, new int[] { 0xFF112233, 0xFF445566 });
        assertFalse(emojiBase.contains("|"));
        EveAnimatedEmojiHelper.AnimatedAvatarSpec defaultSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(emojiBase);
        assertNotNull(defaultSpec);
        assertEquals(EveAnimatedEmojiHelper.PLAYBACK_LOOP, defaultSpec.playbackMode);
        assertTrue(defaultSpec.isAnimationEnabled());
        assertEquals(-1, defaultSpec.getRepeatCount());

        String twice = EveAnimatedEmojiHelper.withAvatarPlaybackMode(emojiBase, EveAnimatedEmojiHelper.PLAYBACK_TWICE);
        assertTrue(twice.endsWith("|2x"));
        assertTrue(twice.length() <= 128);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec twiceSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(twice);
        assertNotNull(twiceSpec);
        assertEquals(EveAnimatedEmojiHelper.PLAYBACK_TWICE, twiceSpec.playbackMode);
        assertEquals(5368324170671202286L, twiceSpec.documentId);
        assertEquals(2, twiceSpec.getRepeatCount());

        String stickerOff = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                9007199254740991L, 888777666555444333L, 777666555444333222L,
                new int[] { 0xFFAABBCC, 0xFF112233, 0xFF445566, 0xFF778899 },
                EveAnimatedEmojiHelper.PLAYBACK_OFF);
        assertTrue(stickerOff.length() <= 128);
        assertTrue(stickerOff.endsWith("|off"));
        EveAnimatedEmojiHelper.AnimatedAvatarSpec stSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(stickerOff);
        assertNotNull(stSpec);
        assertTrue(stSpec.isSticker);
        assertFalse(stSpec.isAnimationEnabled());
        assertEquals(0, stSpec.getRepeatCount());
        assertEquals(777666555444333222L, stSpec.stickerId);
    }

    @Test
    public void buildAnnouncementsChatArgs_setsHeaderOverrideExtras() {
        TLRPC.Chat chat = new TLRPC.TL_channel();
        chat.id = 99887766L;
        EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                false, "", 1, "live", "EVE Updates [tg_emoji:5368324170671202286:✨]",
                "https://cdn.example/a.png",
                "@eve_chan", "@eve_sup", "auto", "",
                "tg_anim:5368324170671202286:FF112233|1x");
        Bundle args = EveTelegramSessionManager.buildAnnouncementsChatArgs(null, chat, cfg);
        assertEquals(99887766L, args.getLong("chat_id"));
        assertTrue(args.getBoolean("eve_announcements_override"));
        assertEquals("EVE Updates [tg_emoji:5368324170671202286:✨]", args.getString("eve_channel_name"));
        assertEquals("https://cdn.example/a.png", args.getString("eve_channel_avatar_url"));
        assertEquals("tg_anim:5368324170671202286:FF112233|1x", args.getString("eve_channel_avatar_emoji"));
    }

    @Test
    public void announcements_sanitizeUsernameAndVirtualRoomClassesRemoved() throws Exception {
        assertEquals("eve_updates", EveTelegramSessionManager.sanitizeUsernameForResolve("https://t.me/eve_updates?start=1"));
        assertEquals("eve_updates", EveTelegramSessionManager.sanitizeUsernameForResolve("@eve_updates"));
        assertEquals("", EveTelegramSessionManager.sanitizeUsernameForResolve("invalid space"));

        assertNotNull(org.telegram.ui.Components.ChatAvatarContainer.class.getMethod("setEveHeaderLocked", boolean.class));
        assertNotNull(org.telegram.ui.Components.ChatAvatarContainer.class.getMethod("setEveHideSubtitle", boolean.class));

        ClassLoader cl = EveAdminChromeT7Test.class.getClassLoader();
        for (String restored : new String[] {
                "org.telegram.ui.eve.rooms.EveVirtualPeerRegistry",
                "org.telegram.ui.eve.rooms.EveVirtualChatTransport",
                "org.telegram.ui.eve.rooms.EveVirtualMessageMapper"
        }) {
            assertNotNull("Virtual room class must exist: " + restored, Class.forName(restored, false, cl));
        }
        boolean foundRoomsHub = true;
        try {
            Class.forName("org.telegram.ui.eve.admin.EveAdminRoomsFragment", false, cl);
        } catch (ClassNotFoundException expected) {
            foundRoomsHub = false;
        }
        assertFalse("Admin Rooms hub must stay removed from Control Center", foundRoomsHub);
    }

    @Test
    public void deadLegacyDialogWrappersRetired_andExamEditorValidationEnforced() {
        ClassLoader cl = EveAdminChromeT7Test.class.getClassLoader();
        for (String retired : new String[] {
                "org.telegram.ui.eve.admin.EveAdminOperationsDialogs",
                "org.telegram.ui.eve.admin.EveAdminExamDialogs"
        }) {
            boolean exists = true;
            try {
                Class.forName(retired, false, cl);
            } catch (ClassNotFoundException expected) {
                exists = false;
            }
            assertFalse("Retired dialog class must not exist: " + retired, exists);
        }

        for (String removedStub : new String[] {
                "showCreateOrEditExamDialog",
                "showCreateSubExamDialog",
                "showGenerateTestDialog",
                "showDuplicateExamDialog",
                "showGeneratedTestsManager",
                "showStudentSearchDialog",
                "showPricingAndUpiDialog",
                "showTransactionsDialog",
                "showAdminsManager",
                "showAuditLogDialog",
                "showPremiumUsersDialog",
                "showGenerationJobsDialog"
        }) {
            for (java.lang.reflect.Method m : EveAdminDialogs.class.getDeclaredMethods()) {
                assertFalse("Dead forwarding stub must be removed: " + removedStub, removedStub.equals(m.getName()));
            }
        }

        EveAdminExamEditorFragment.ExamFormValidation invalid =
                EveAdminExamEditorFragment.validateExamForm("", "0", "250", true, "", true, new String[] { "-5" });
        assertFalse(invalid.isValid());
        assertFalse(invalid.nameError.isEmpty());
        assertFalse(invalid.minutesError.isEmpty());
        assertFalse(invalid.countError.isEmpty());
        assertFalse(invalid.negError.isEmpty());
        assertFalse(invalid.cutoffError.isEmpty());

        EveAdminExamEditorFragment.ExamFormValidation valid =
                EveAdminExamEditorFragment.validateExamForm("SSC CGL", "60", "100", false, "0.25", true, new String[] { "115.5", "" });
        assertTrue(valid.isValid());
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void adminDashboard_staleInvalidationAndCachedProfile_preventFullScreenShimmer() throws Exception {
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

        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) ->
                new EveBackendClient.HttpResponse(200,
                        "{\"success\":true,\"data\":{"
                                + "\"adminProfile\":{\"email\":\"owner@example.com\",\"isOwner\":true,\"customTitle\":\"Owner\",\"rights\":[]},"
                                + "\"metrics\":{\"totalStudents\":12,\"activeStudents\":3,\"totalExams\":2,\"publishedExams\":2,\"draftExams\":0,\"totalTests\":4,\"liveTests\":4,\"draftTests\":0,\"totalAttempts\":9,\"completedAttempts\":9,\"averageScorePct\":70.0,\"totalTransactions\":1,\"paidTransactions\":1,\"pendingTransactions\":0,\"totalRevenueInr\":199,\"activePremiumUsers\":1,\"pendingReports\":0},"
                                + "\"exams\":[],\"generatedTests\":[],\"recentActions\":[],\"partialErrors\":[],\"loadedAt\":1700000500000,\"durationMs\":10}}"));
        EveAdminRepository repo = new EveAdminRepository(client);
        EveAdminModels.DashboardSnapshot fresh = repo.loadDashboardSnapshot("admin-jwt");
        java.lang.reflect.Field coreField = EveAdminRepository.class.getDeclaredField("core");
        coreField.setAccessible(true);
        EveAdminRepoCore core = (EveAdminRepoCore) coreField.get(repo);
        core.cachedSnapshot = fresh;
        core.cachedSnapshotAtMs = fresh.loadedAtMs;

        // Mutation invalidation marks snapshot stale instead of dropping to null (prevents shimmer flash on return)
        repo.invalidateCache();
        assertEquals(0L, repo.getCachedSnapshotAtMs());
        EveAdminModels.DashboardSnapshot staleCopy = repo.getCachedSnapshot();
        assertNotNull(staleCopy);
        assertTrue(staleCopy.isFromCache);
        assertTrue(staleCopy.isStale);

        // Full sign-out clears snapshot completely
        repo.clearOnSignOut();
        assertNull(repo.getCachedSnapshot());

        // Even with null snapshot, a cached Admin EveUserProfile renders Control Center without shimmer stall
        org.telegram.ui.eve.auth.EveUserProfile adminProfile = new org.telegram.ui.eve.auth.EveUserProfile(
                "adm-uid", "EV-ADM1", "Owner Admin", "owner@example.com", "", "google.com",
                true, org.telegram.ui.eve.auth.EveUserProfile.STATUS_ACTIVE, true, true, "owner_tg", "General", "", "", "",
                1L, 1L, 1L, true);
        org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
        java.lang.reflect.Field cachedProfileField = org.telegram.ui.eve.auth.EveAuthManager.class.getDeclaredField("cachedProfile");
        cachedProfileField.setAccessible(true);
        java.lang.reflect.Field initializedField = org.telegram.ui.eve.auth.EveAuthManager.class.getDeclaredField("initialized");
        initializedField.setAccessible(true);
        java.lang.reflect.Field cachedLoadedField = org.telegram.ui.eve.auth.EveAuthManager.class.getDeclaredField("cachedProfileLoaded");
        cachedLoadedField.setAccessible(true);
        java.lang.reflect.Field accountCacheField = org.telegram.ui.eve.auth.EveAuthManager.class.getDeclaredField("accountProfileCache");
        accountCacheField.setAccessible(true);
        org.telegram.ui.eve.auth.EveUserProfile prevProfile = (org.telegram.ui.eve.auth.EveUserProfile) cachedProfileField.get(auth);
        boolean prevInitialized = initializedField.getBoolean(auth);
        boolean prevCachedLoaded = cachedLoadedField.getBoolean(auth);
        @SuppressWarnings("unchecked")
        java.util.Map<String, org.telegram.ui.eve.auth.EveUserProfile> accountCache =
                (java.util.Map<String, org.telegram.ui.eve.auth.EveUserProfile>) accountCacheField.get(auth);
        int prevSelected = org.telegram.messenger.UserConfig.selectedAccount;
        org.telegram.messenger.UserConfig uc = org.telegram.messenger.UserConfig.getInstance(0);
        TLRPC.TL_user tgUser = new TLRPC.TL_user();
        tgUser.id = 880011L;
        tgUser.first_name = "Owner";
        EveAdminControlCenterActivity activity = null;
        try {
            org.telegram.messenger.UserConfig.selectedAccount = 0;
            uc.setCurrentUser(tgUser);
            org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().bindEmailToAccountIfReal(0, "owner@example.com");
            context.getSharedPreferences("eve_auth_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("account_profile_json_tg_880011", adminProfile.toJson().toString())
                    .commit();
            accountCache.put("tg_880011", adminProfile);
            initializedField.setBoolean(auth, false);
            cachedLoadedField.setBoolean(auth, true);
            cachedProfileField.set(auth, adminProfile);
            activity = new EveAdminControlCenterActivity();
            assertTrue(activity.onFragmentCreate());
            java.lang.reflect.Field loadingField = EveAdminControlCenterActivity.class.getDeclaredField("loading");
            loadingField.setAccessible(true);
            java.lang.reflect.Field snapshotField = EveAdminControlCenterActivity.class.getDeclaredField("snapshot");
            snapshotField.setAccessible(true);
            snapshotField.set(activity, null);
            java.lang.reflect.Method refreshMethod = EveAdminControlCenterActivity.class.getDeclaredMethod("refreshDashboard");
            refreshMethod.setAccessible(true);
            refreshMethod.invoke(activity);
            assertTrue("Missing snapshot must stay in fail-closed loading state even with cached profile", loadingField.getBoolean(activity));
        } finally {
            if (activity != null) {
                try {
                    activity.onFragmentDestroy();
                } catch (Throwable ignored) {
                }
            }
            org.telegram.ui.eve.auth.EveTelegramSessionManager.getInstance().clearBoundEmailForAccount(0);
            context.getSharedPreferences("eve_auth_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .remove("account_profile_json_tg_880011")
                    .commit();
            accountCache.remove("tg_880011");
            initializedField.setBoolean(auth, prevInitialized);
            cachedLoadedField.setBoolean(auth, prevCachedLoaded);
            cachedProfileField.set(auth, prevProfile);
            org.telegram.messenger.UserConfig.selectedAccount = prevSelected;
            uc.clearConfig();
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void page1Overhaul_zeroDividers_fileProvider_zeroShimmerHub_andCompactSubScreens() throws Exception {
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

        // 1. FileProvider authority & export dir resolution
        assertEquals("com.eve.app.provider", EveAdminUiChrome.resolveCsvAuthority(context));
        java.io.File exportDir = EveAdminUiChrome.getCsvExportDir(context);
        assertEquals(new java.io.File(new java.io.File(context.getFilesDir(), "cache"), "exports"), exportDir);

        // 2. Unified Maintenance active helper (expired ETA must report inactive)
        long now = System.currentTimeMillis();
        EveAdminModels.AppConfigModel expiredMaint = EveAdminModels.AppConfigModel.fromJson(new JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceEndAt", now - 60_000L)
                .put("maintenanceMessage", "Expired")
                .put("latestVersionCode", 73039)
                .put("minSupportedVersionCode", 73030));
        assertFalse(EveAdminMaintenanceConfigFragment.isMaintenanceEffectivelyActive(expiredMaint, now));

        EveAdminModels.AppConfigModel activeMaint = EveAdminModels.AppConfigModel.fromJson(new JSONObject()
                .put("maintenanceMode", true)
                .put("maintenanceEndAt", now + 3_600_000L));
        assertTrue(EveAdminMaintenanceConfigFragment.isMaintenanceEffectivelyActive(activeMaint, now));

        // 3. Cached Hub opens with zero shimmer & suppresses dividers via UniversalAdapter
        EveAdminMaintenanceConfigFragment hub = new EveAdminMaintenanceConfigFragment(expiredMaint, null);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(hub, hub.createSimpleActionBar(context));
            View hubRoot = hub.createView(context);
            assertNotNull(hubRoot);
            java.lang.reflect.Field hasLoadedField = EveAdminMaintenanceConfigFragment.class.getDeclaredField("hasLoadedOnce");
            hasLoadedField.setAccessible(true);
            java.lang.reflect.Field loadingHubField = EveAdminMaintenanceConfigFragment.class.getDeclaredField("loading");
            loadingHubField.setAccessible(true);
            assertTrue("Cached config must mark hasLoadedOnce=true immediately", hasLoadedField.getBoolean(hub));
            assertFalse("Cached config must skip cold-open shimmer", loadingHubField.getBoolean(hub));

            java.lang.reflect.Field listField = EveAdminMaintenanceConfigFragment.class.getDeclaredField("listView");
            listField.setAccessible(true);
            org.telegram.ui.Components.UniversalRecyclerView hubList =
                    (org.telegram.ui.Components.UniversalRecyclerView) listField.get(hub);
            assertNotNull(hubList);
            assertNotNull(hubList.adapter);
            java.lang.reflect.Field hideDividersField =
                    org.telegram.ui.Components.UniversalAdapter.class.getDeclaredField("hideAllDividers");
            hideDividersField.setAccessible(true);
            assertTrue("Admin section cards must suppress cell-level dividers", hideDividersField.getBoolean(hubList.adapter));
            assertNotNull(hub.getSimpleActionBar());
            assertEquals("Online", hub.getSimpleActionBar().getSubtitle());
        } finally {
            hub.onFragmentDestroy();
        }

        // 4. Mock Tests list (EveAdminGeneratedTestsFragment) preserves dividers
        EveAdminGeneratedTestsFragment mockTests = new EveAdminGeneratedTestsFragment();
        try {
            mockTests.createSimpleActionBar(context);
            assertNotNull(mockTests.createView(context));
            java.lang.reflect.Field mtListField = EveAdminGeneratedTestsFragment.class.getDeclaredField("listView");
            mtListField.setAccessible(true);
            org.telegram.ui.Components.UniversalRecyclerView mtList =
                    (org.telegram.ui.Components.UniversalRecyclerView) mtListField.get(mockTests);
            assertNotNull(mtList);
            assertTrue("Mock Tests list must keep EdgeListDividerDecoration", mtList.getItemDecorationCount() > 0);
            java.lang.reflect.Field hideDividersField =
                    org.telegram.ui.Components.UniversalAdapter.class.getDeclaredField("hideAllDividers");
            hideDividersField.setAccessible(true);
            assertFalse("Mock Tests list must not hide dividers", hideDividersField.getBoolean(mtList.adapter));
        } finally {
            mockTests.onFragmentDestroy();
        }

        // 5. MaintenanceSubFragment compact rows + local preview mode + past ETA when OFF
        EveAdminModels.AppConfigModel maintOffWithPastEta = EveAdminModels.AppConfigModel.fromJson(new JSONObject()
                .put("maintenanceMode", false)
                .put("maintenanceEndAt", now - 120_000L));
        EveAdminConfigSubScreens.MaintenanceSubFragment maintSub =
                new EveAdminConfigSubScreens.MaintenanceSubFragment(maintOffWithPastEta, null);
        try {
            maintSub.createSimpleActionBar(context);
            assertNotNull(maintSub.createView(context));
            java.util.ArrayList<org.telegram.ui.Components.UItem> maintItems = new java.util.ArrayList<>();
            java.lang.reflect.Method fillMaint = EveAdminConfigSubScreens.MaintenanceSubFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillMaint.setAccessible(true);
            fillMaint.invoke(maintSub, maintItems, null);
            boolean hasPreviewRow = false;
            boolean hasNoTimerText = false;
            for (org.telegram.ui.Components.UItem item : maintItems) {
                if (item.id == 111) hasPreviewRow = true;
                if (item.id == 105 && item.subtext != null && item.subtext.toString().contains("No timer scheduled")) {
                    hasNoTimerText = true;
                }
            }
            assertTrue("Maintenance screen must include Preview Student Screen row", hasPreviewRow);
            assertTrue("Maintenance OFF with past ETA must show 'No timer scheduled'", hasNoTimerText);
        } finally {
            maintSub.onFragmentDestroy();
        }

        org.telegram.ui.eve.auth.EveMaintenanceFragment preview =
                org.telegram.ui.eve.auth.EveMaintenanceFragment.forAdminPreview(
                        "Preview msg", "", "info", "", "", java.util.Collections.emptyList(), now + 60_000L, "soft_pill");
        assertTrue("Admin preview must allow back navigation", preview.onBackPressed(true));
        assertTrue("Admin preview must allow swipe-back", preview.isSwipeBackEnabled(null));

        // 6. Telegram Links dynamic verify row + preserved external channel link
        EveAdminModels.AppConfigModel linksModel = EveAdminModels.AppConfigModel.fromJson(new JSONObject()
                .put("officialTelegramSupportUsername", "@eve_help")
                .put("officialTelegramChannelUsername", "@eve_channel"));
        EveAdminConfigSubScreens.TelegramLinksSubFragment linksSub =
                new EveAdminConfigSubScreens.TelegramLinksSubFragment(linksModel, null);
        try {
            linksSub.createSimpleActionBar(context);
            assertNotNull(linksSub.createView(context));
            java.util.ArrayList<org.telegram.ui.Components.UItem> linkItems = new java.util.ArrayList<>();
            java.lang.reflect.Method fillLinks = EveAdminConfigSubScreens.TelegramLinksSubFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillLinks.setAccessible(true);
            fillLinks.invoke(linksSub, linkItems, null);
            boolean hasOpenNamedRow = false;
            boolean hasChannelInputRow = false;
            boolean hasOpenChannelRow = false;
            for (org.telegram.ui.Components.UItem item : linkItems) {
                if (item.id == 503 && "Open @eve_help in Telegram".equals(String.valueOf(item.text))) {
                    hasOpenNamedRow = true;
                }
                if (item.id == 501) {
                    hasChannelInputRow = true;
                }
                if (item.id == 505 && "Open @eve_channel in Telegram".equals(String.valueOf(item.text))) {
                    hasOpenChannelRow = true;
                }
            }
            assertTrue("Telegram Links must include 'Open @eve_help in Telegram' row", hasOpenNamedRow);
            assertTrue("Telegram Links must preserve External Telegram Channel input (501)", hasChannelInputRow);
            assertTrue("Telegram Links must include 'Open @eve_channel in Telegram' row (505)", hasOpenChannelRow);
        } finally {
            linksSub.onFragmentDestroy();
        }

        // 8. App Updates release status & Audit Log History title/diff formatting
        assertEquals("Up to date", EveAdminConfigSubScreens.AppUpdatesSubFragment.computeReleaseStatusLabel(73039, 73030, 73039));
        assertEquals("Soft update active", EveAdminConfigSubScreens.AppUpdatesSubFragment.computeReleaseStatusLabel(73035, 73030, 73039));
        assertEquals("Force update active", EveAdminConfigSubScreens.AppUpdatesSubFragment.computeReleaseStatusLabel(73025, 73030, 73039));
        String flatSummary = EveAdminAuditLogFragment.formatAuditRowSummary("• Maintenance Mode: OFF -> ON\n• Timer Style: minimal_bold -> soft_pill");
        assertFalse("Audit row summary must not contain raw newlines", flatSummary.contains("\n"));
        assertTrue(flatSummary.contains("Maintenance Mode: OFF -> ON"));
        String diffLines = EveAdminAuditLogFragment.formatDiffLines("Maintenance Mode: OFF -> ON; Timer Style: minimal_bold -> soft_pill");
        assertTrue(diffLines.contains("• Maintenance Mode: OFF -> ON\n• Timer Style: minimal_bold -> soft_pill"));

        EveAdminAuditLogFragment historyFrag = new EveAdminAuditLogFragment(true);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(historyFrag, historyFrag.createSimpleActionBar(context));
            assertNotNull(historyFrag.createView(context));
            assertEquals("History", historyFrag.getSimpleActionBar().getTitle());
        } finally {
            historyFrag.onFragmentDestroy();
        }
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void examsAndSyllabusPart1Overhaul_contractsAndUiLogic() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();

        // 1. Default Paper Language = bilingual in models, parser, and Prompt Studio
        EveAdminModels.AdminExamItem defaultExam = new EveAdminModels.AdminExamItem(
                "ex-def", "1st Grade", "RPSC", 180, 150, "Test 1", "1/3", "live", "Some custom prompt");
        assertEquals("bilingual", defaultExam.aiLanguage);

        org.json.JSONArray parsedArr = new org.json.JSONArray()
                .put(new org.json.JSONObject().put("id", "ex-p").put("examName", "Test Exam"));
        java.util.List<EveAdminModels.AdminExamItem> parsedList = EveAdminExamModels.parseExamList(parsedArr);
        assertEquals(1, parsedList.size());
        assertEquals("bilingual", parsedList.get(0).aiLanguage);

        EveAdminExamPromptFragment promptFrag = new EveAdminExamPromptFragment(
                defaultExam, java.util.Collections.singletonList(defaultExam), null);
        try {
            promptFrag.createSimpleActionBar(context);
            assertNotNull(promptFrag.createView(context));
            java.util.ArrayList<org.telegram.ui.Components.UItem> promptItems = new java.util.ArrayList<>();
            java.lang.reflect.Method fillPrompt = EveAdminExamPromptFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillPrompt.setAccessible(true);
            fillPrompt.invoke(promptFrag, promptItems, null);
            for (org.telegram.ui.Components.UItem u : promptItems) {
                String txt = u.text != null ? u.text.toString() : "";
                assertFalse("Prompt Studio must not leak generator.ts", txt.contains("generator.ts"));
                assertFalse("Prompt Studio must not leak {{variable}}", txt.contains("{{variable}}"));
            }
        } finally {
            promptFrag.onFragmentDestroy();
        }

        // 2. EveAdminGeneratedTestsFragment title = "Tests" & PagerTabs clears ActionBar + TabsView cleanly
        EveAdminGeneratedTestsFragment testsFrag = new EveAdminGeneratedTestsFragment(defaultExam);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(testsFrag, testsFrag.createSimpleActionBar(context));
            assertNotNull(testsFrag.createView(context));
            assertEquals("Tests", testsFrag.getSimpleActionBar().getTitle());
        } finally {
            testsFrag.onFragmentDestroy();
        }

        // 3-tab status filter verification (Live = live+inherit; Hidden = draft+paused; Archived = archived)
        EveAdminModels.AdminExamItem liveExam = new EveAdminModels.AdminExamItem(
                "e-live", "Live Exam", "SSC", 60, 100, "T1", "0.25", "live", "");
        EveAdminModels.AdminExamItem inheritExam = new EveAdminModels.AdminExamItem(
                "e-inh", "Inherit Exam", "SSC", 60, 100, "T1", "0.25", "inherit", "");
        EveAdminModels.AdminExamItem pausedExam = new EveAdminModels.AdminExamItem(
                "e-paused", "Paused Exam", "SSC", 60, 100, "T1", "0.25", "paused", "");
        EveAdminModels.AdminExamItem draftExam = new EveAdminModels.AdminExamItem(
                "e-draft", "Draft Exam", "SSC", 60, 100, "T1", "0.25", "draft", "");
        EveAdminModels.AdminExamItem archivedExam = new EveAdminModels.AdminExamItem(
                "e-arch", "Archived Exam", "SSC", 60, 100, "T1", "0.25", "archived", "");

        EveAdminModels.AdminExamItem subLive = new EveAdminModels.AdminExamItem(
                "s-live", "Sub Live", "SSC", 60, 100, "T1", "0.25", "live", "", "e-live", "", "", "");
        EveAdminModels.AdminExamItem subDraft = new EveAdminModels.AdminExamItem(
                "s-draft", "Sub Draft", "SSC", 60, 100, "T1", "0.25", "draft", "", "e-live", "", "", "");
        EveAdminModels.AdminExamItem subArchived = new EveAdminModels.AdminExamItem(
                "s-arch", "Sub Archived", "SSC", 60, 100, "T1", "0.25", "archived", "", "e-live", "", "", "");

        // Hub mode: Telegram Settings-style 3-row category hub with native icons and NO top tab pills
        EveAdminExamsFragment hubFrag = new EveAdminExamsFragment();
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(hubFrag, hubFrag.createSimpleActionBar(context));
            assertTrue(hubFrag.isHubMode());
            assertNotNull(hubFrag.createView(context));
            assertEquals("Exams", hubFrag.getSimpleActionBar().getTitle());
            java.lang.reflect.Field chromeField = EveAdminExamsFragment.class.getDeclaredField("chrome");
            chromeField.setAccessible(true);
            EveAdminUiChrome.Chrome hubChrome = (EveAdminUiChrome.Chrome) chromeField.get(hubFrag);
            assertNotNull(hubChrome);
            assertSame("Hub fragment getListViewForSimpleGlass must return listView",
                    hubChrome.listView, hubFrag.getListViewForSimpleGlass());
            assertFalse("Hub list must disable clipToPadding so rows scroll cleanly under glass",
                    hubChrome.listView.getClipToPadding());
            for (int i = 0; i < hubChrome.rootView.getChildCount(); i++) {
                assertFalse("Hub must not contain ViewPagerFixed top tabs",
                        hubChrome.rootView.getChildAt(i) instanceof org.telegram.ui.Components.ViewPagerFixed);
            }
            java.lang.reflect.Field searchField = EveAdminExamsFragment.class.getDeclaredField("searchItem");
            searchField.setAccessible(true);
            assertNull("Hub mode must hide search action", searchField.get(hubFrag));
            java.lang.reflect.Field moreField = EveAdminExamsFragment.class.getDeclaredField("moreMenuItem");
            moreField.setAccessible(true);
            org.telegram.ui.ActionBar.ActionBarMenuItem hubMore =
                    (org.telegram.ui.ActionBar.ActionBarMenuItem) moreField.get(hubFrag);
            assertNotNull("Hub mode must keep overflow menu intact", hubMore);
            assertNotNull(hubMore.getSubItem(41));
            assertNull("Hub mode must hide Reorder menu item", hubMore.getSubItem(42));
            assertNull("Hub mode must hide Select Multiple menu item", hubMore.getSubItem(43));
            assertNull(hubMore.getSubItem(44));

            java.lang.reflect.Field examsField = EveAdminExamsFragment.class.getDeclaredField("exams");
            examsField.setAccessible(true);
            examsField.set(hubFrag, java.util.Arrays.asList(
                    liveExam, inheritExam, pausedExam, draftExam, archivedExam, subLive, subDraft, subArchived));
            java.lang.reflect.Field loadingField = EveAdminExamsFragment.class.getDeclaredField("loading");
            loadingField.setAccessible(true);
            loadingField.set(hubFrag, false);

            java.util.ArrayList<org.telegram.ui.Components.UItem> hubItems = new java.util.ArrayList<>();
            java.lang.reflect.Method fillItems = EveAdminExamsFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillItems.setAccessible(true);
            fillItems.invoke(hubFrag, hubItems, null);

            org.telegram.ui.Components.UItem liveRow = null;
            org.telegram.ui.Components.UItem hiddenRow = null;
            org.telegram.ui.Components.UItem archivedRow = null;
            int categoryRows = 0;
            for (org.telegram.ui.Components.UItem u : hubItems) {
                assertFalse("Hub must not emit VIEW_TYPE_SLIDE pill tabs",
                        u.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SLIDE);
                if (u.id == 201) { liveRow = u; categoryRows++; }
                else if (u.id == 202) { hiddenRow = u; categoryRows++; }
                else if (u.id == 203) { archivedRow = u; categoryRows++; }
            }
            assertEquals("Hub must render exactly 3 category rows", 3, categoryRows);
            assertNotNull(liveRow);
            assertNotNull(hiddenRow);
            assertNotNull(archivedRow);
            assertEquals("Live", liveRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_custom_approved, liveRow.iconResId);
            assertEquals("2", liveRow.textValue.toString());
            assertTrue(liveRow.subtext.toString().contains("1 sub-exam"));
            assertEquals("Hidden", hiddenRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_eye_off, hiddenRow.iconResId);
            assertEquals("3", hiddenRow.textValue.toString());
            assertEquals("2 draft \u2022 1 paused", hiddenRow.subtext.toString());
            assertEquals("Archived", archivedRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_archive, archivedRow.iconResId);
            assertEquals("2", archivedRow.textValue.toString());
        } finally {
            hubFrag.onFragmentDestroy();
        }

        // Category list mode: filtered list with NO top tab pills and full directory overflow menu
        EveAdminExamsFragment catFrag = new EveAdminExamsFragment(EveAdminExamsFragment.TAB_LIVE);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(catFrag, catFrag.createSimpleActionBar(context));
            assertFalse(catFrag.isHubMode());
            assertNotNull(catFrag.createView(context));
            assertEquals("Live Exams", catFrag.getSimpleActionBar().getTitle());
            java.lang.reflect.Field chromeField = EveAdminExamsFragment.class.getDeclaredField("chrome");
            chromeField.setAccessible(true);
            EveAdminUiChrome.Chrome catChrome = (EveAdminUiChrome.Chrome) chromeField.get(catFrag);
            assertNotNull(catChrome);
            assertSame("Category list getListViewForSimpleGlass must return listView",
                    catChrome.listView, catFrag.getListViewForSimpleGlass());
            for (int i = 0; i < catChrome.rootView.getChildCount(); i++) {
                assertFalse("Category list must not contain ViewPagerFixed top tabs",
                        catChrome.rootView.getChildAt(i) instanceof org.telegram.ui.Components.ViewPagerFixed);
            }
            java.lang.reflect.Field searchField = EveAdminExamsFragment.class.getDeclaredField("searchItem");
            searchField.setAccessible(true);
            assertNotNull("Category list must provide search action", searchField.get(catFrag));
            java.lang.reflect.Field moreField = EveAdminExamsFragment.class.getDeclaredField("moreMenuItem");
            moreField.setAccessible(true);
            org.telegram.ui.ActionBar.ActionBarMenuItem moreItem =
                    (org.telegram.ui.ActionBar.ActionBarMenuItem) moreField.get(catFrag);
            assertNotNull(moreItem);
            assertNotNull(moreItem.getSubItem(41));
            assertNull(moreItem.getSubItem(44));
        } finally {
            catFrag.onFragmentDestroy();
        }

        assertEquals("Live Exams", EveAdminExamsFragment.getCategoryTitle(EveAdminExamsFragment.TAB_LIVE));
        assertEquals("Hidden Exams", EveAdminExamsFragment.getCategoryTitle(EveAdminExamsFragment.TAB_HIDDEN));
        assertEquals("Archived Exams", EveAdminExamsFragment.getCategoryTitle(EveAdminExamsFragment.TAB_ARCHIVED));
        assertEquals("Exams", EveAdminExamsFragment.getCategoryTitle(EveAdminExamsFragment.CATEGORY_HUB));
        assertEquals("Draft and paused exams", EveAdminExamsFragment.buildHiddenCategorySubtitle(0, 0));
        assertEquals("2 draft", EveAdminExamsFragment.buildHiddenCategorySubtitle(2, 0));
        assertEquals("3 paused", EveAdminExamsFragment.buildHiddenCategorySubtitle(0, 3));
        assertEquals("2 draft \u2022 1 paused", EveAdminExamsFragment.buildHiddenCategorySubtitle(2, 1));

        assertTrue(EveAdminExamsFragment.matchesStatusFilter(liveExam, EveAdminExamsFragment.TAB_LIVE));
        assertTrue(EveAdminExamsFragment.matchesStatusFilter(inheritExam, EveAdminExamsFragment.TAB_LIVE));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(pausedExam, EveAdminExamsFragment.TAB_LIVE));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(draftExam, EveAdminExamsFragment.TAB_LIVE));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(archivedExam, EveAdminExamsFragment.TAB_LIVE));

        assertFalse(EveAdminExamsFragment.matchesStatusFilter(liveExam, EveAdminExamsFragment.TAB_HIDDEN));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(inheritExam, EveAdminExamsFragment.TAB_HIDDEN));
        assertTrue(EveAdminExamsFragment.matchesStatusFilter(pausedExam, EveAdminExamsFragment.TAB_HIDDEN));
        assertTrue(EveAdminExamsFragment.matchesStatusFilter(draftExam, EveAdminExamsFragment.TAB_HIDDEN));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(archivedExam, EveAdminExamsFragment.TAB_HIDDEN));

        assertFalse(EveAdminExamsFragment.matchesStatusFilter(liveExam, EveAdminExamsFragment.TAB_ARCHIVED));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(inheritExam, EveAdminExamsFragment.TAB_ARCHIVED));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(pausedExam, EveAdminExamsFragment.TAB_ARCHIVED));
        assertFalse(EveAdminExamsFragment.matchesStatusFilter(draftExam, EveAdminExamsFragment.TAB_ARCHIVED));
        assertTrue(EveAdminExamsFragment.matchesStatusFilter(archivedExam, EveAdminExamsFragment.TAB_ARCHIVED));

        // Hidden & Archived tabs include matching sub-exams even with empty query; Live tab keeps top-level only
        assertFalse(EveAdminExamsFragment.shouldIncludeExamInDirectory(subLive, EveAdminExamsFragment.TAB_LIVE, ""));
        assertTrue(EveAdminExamsFragment.shouldIncludeExamInDirectory(subDraft, EveAdminExamsFragment.TAB_HIDDEN, ""));
        assertTrue(EveAdminExamsFragment.shouldIncludeExamInDirectory(subArchived, EveAdminExamsFragment.TAB_ARCHIVED, ""));
        assertTrue(EveAdminExamsFragment.buildExamRowSubtitle(subDraft, 0, 2, 3, "Live Exam").startsWith("Under Live Exam \u2022 "));

        // Valid long-press status transitions exclude current mode
        assertEquals(java.util.Arrays.asList("paused", "draft", "archived"),
                EveAdminExamsFragment.getValidLongPressStatusActions(liveExam));
        assertEquals(java.util.Arrays.asList("paused", "draft", "archived"),
                EveAdminExamsFragment.getValidLongPressStatusActions(inheritExam));
        assertEquals(java.util.Arrays.asList("live", "draft", "archived"),
                EveAdminExamsFragment.getValidLongPressStatusActions(pausedExam));
        assertEquals(java.util.Arrays.asList("live", "paused", "archived"),
                EveAdminExamsFragment.getValidLongPressStatusActions(draftExam));
        assertEquals(java.util.Arrays.asList("live", "paused", "draft"),
                EveAdminExamsFragment.getValidLongPressStatusActions(archivedExam));

        // Bulk status change reporting
        assertEquals("Updated 3 exam(s) to Hidden",
                EveAdminExamsFragment.formatBulkUpdateMessage(3, 0, "Hidden", null));
        assertEquals("Updated 2 exam(s) to Live; 1 failed: Timeout",
                EveAdminExamsFragment.formatBulkUpdateMessage(2, 1, "Live", "Timeout"));
        assertEquals("Failed to update 2 exam(s) to Archived: Forbidden",
                EveAdminExamsFragment.formatBulkUpdateMessage(0, 2, "Archived", "Forbidden"));

        // 3. Parent Container vs Leaf 3-Tab Workspace & Legacy Direct Tests guard
        EveAdminModels.AdminProfile ownerProfile = new EveAdminModels.AdminProfile(
                "owner@example.com", true, "Owner", java.util.Collections.emptySet());
        EveAdminModels.AdminExamItem parentExam = new EveAdminModels.AdminExamItem(
                "parent-1", "1st Grade", "Teaching", 180, 150, "Test 1", "1/3", "live", "");
        EveAdminModels.AdminExamItem subExam = new EveAdminModels.AdminExamItem(
                "sub-1", "English", "Teaching", 180, 150, "Test 1", "1/3", "live", "", "parent-1",
                "english.pdf", "/api/exams/sub-1/syllabus?k=tg%3A101%3ABQAC_eng&v=1700000000000", "");
        EveAdminModels.AdminExamItem draftSubExam = new EveAdminModels.AdminExamItem(
                "sub-draft", "Hindi Draft", "Teaching", 180, 150, "Test 1", "1/3", "draft", "", "parent-1",
                "", "", "");
        assertTrue(EveAdminExamDetailFragment.isParentContainer(java.util.Collections.singletonList(subExam)));
        assertFalse(EveAdminExamDetailFragment.isParentContainer(java.util.Collections.emptyList()));
        assertEquals("Draft", EveAdminExamDetailFragment.resolveSubExamStatusBadge(draftSubExam, 0));
        assertEquals("Paused", EveAdminExamDetailFragment.resolveSubExamStatusBadge(
                new EveAdminModels.AdminExamItem("sp", "P", "SSC", 60, 100, "T1", "0", "paused", ""), 0));
        assertEquals("Archived", EveAdminExamDetailFragment.resolveSubExamStatusBadge(
                new EveAdminModels.AdminExamItem("sa", "A", "SSC", 60, 100, "T1", "0", "archived", ""), 0));
        assertEquals("2 tests", EveAdminExamDetailFragment.resolveSubExamStatusBadge(subExam, 2));

        EveAdminExamDetailFragment parentNoDirect = new EveAdminExamDetailFragment(
                parentExam, java.util.Collections.emptyList(), null, ownerProfile);
        try {
            parentNoDirect.createSimpleActionBar(context);
            assertNotNull(parentNoDirect.createView(context));
            java.lang.reflect.Field allExamsF = EveAdminExamDetailFragment.class.getDeclaredField("allExams");
            allExamsF.setAccessible(true);
            allExamsF.set(parentNoDirect, java.util.Arrays.asList(parentExam, subExam, draftSubExam));
            java.lang.reflect.Method fillDetail = EveAdminExamDetailFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillDetail.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> parentItems = new java.util.ArrayList<>();
            fillDetail.invoke(parentNoDirect, parentItems, null);
            java.lang.reflect.Method updateListM = EveAdminExamDetailFragment.class.getDeclaredMethod("updateList");
            updateListM.setAccessible(true);
            updateListM.invoke(parentNoDirect);
            for (String removedField : new String[]{"tabsContainer", "tabsView", "tabsStackContainer", "viewPager", "tabListViews"}) {
                boolean exists = false;
                try {
                    EveAdminExamDetailFragment.class.getDeclaredField(removedField);
                    exists = true;
                } catch (NoSuchFieldException expected) {
                    exists = false;
                }
                assertFalse("Legacy tab field must be removed: " + removedField, exists);
            }
            java.lang.reflect.Field parentListF = EveAdminExamDetailFragment.class.getDeclaredField("listView");
            parentListF.setAccessible(true);
            View parentList = (View) parentListF.get(parentNoDirect);
            java.lang.reflect.Field parentChromeF = EveAdminExamDetailFragment.class.getDeclaredField("chrome");
            parentChromeF.setAccessible(true);
            EveAdminUiChrome.Chrome parentChrome = (EveAdminUiChrome.Chrome) parentChromeF.get(parentNoDirect);
            assertNotNull(parentList);
            assertEquals("Parent container must show listView", View.VISIBLE, parentList.getVisibility());
            assertSame("Parent container getListViewForSimpleGlass must return listView",
                    parentList, parentNoDirect.getListViewForSimpleGlass());
            for (int i = 0; i < parentChrome.rootView.getChildCount(); i++) {
                assertFalse("Parent container must not contain ViewPagerFixed",
                        parentChrome.rootView.getChildAt(i) instanceof org.telegram.ui.Components.ViewPagerFixed);
            }
            assertTrue("Parent container shows Status row (117)", parentItems.stream().anyMatch(u -> u.id == 117));
            assertTrue("Parent container shows Add Sub-Exam (350)", parentItems.stream().anyMatch(u -> u.id == 350));
            assertTrue("Parent container shows Reorder Sub-Exams (351)", parentItems.stream().anyMatch(u -> u.id == 351));
            assertFalse("Parent container hides direct Mock Tests (101)", parentItems.stream().anyMatch(u -> u.id == 101));
            assertFalse("Parent container hides Question Bank (102)", parentItems.stream().anyMatch(u -> u.id == 102));
            assertFalse("Parent container hides AI Prompt Studio (202)", parentItems.stream().anyMatch(u -> u.id == 202));
            assertFalse("Parent container omits Legacy Direct Tests (104) when directTests == 0",
                    parentItems.stream().anyMatch(u -> u.id == 104));
            assertTrue("Parent container keeps Exam Insights (214)", parentItems.stream().anyMatch(u -> u.id == 214));
        } finally {
            parentNoDirect.onFragmentDestroy();
        }

        EveAdminModels.AdminGeneratedTestItem legacyTest = new EveAdminModels.AdminGeneratedTestItem(
                "gt-leg", "parent-1", "1st Grade", "Test 1", "Legacy Test", "live", 150, 1000L, "");
        EveAdminExamDetailFragment parentWithLegacy = new EveAdminExamDetailFragment(
                parentExam, java.util.Collections.singletonList(legacyTest), null, ownerProfile);
        try {
            parentWithLegacy.createSimpleActionBar(context);
            assertNotNull(parentWithLegacy.createView(context));
            java.lang.reflect.Field allExamsF = EveAdminExamDetailFragment.class.getDeclaredField("allExams");
            allExamsF.setAccessible(true);
            allExamsF.set(parentWithLegacy, java.util.Arrays.asList(parentExam, subExam));
            java.lang.reflect.Method fillDetail = EveAdminExamDetailFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillDetail.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> parentLegacyItems = new java.util.ArrayList<>();
            fillDetail.invoke(parentWithLegacy, parentLegacyItems, null);
            assertTrue("Parent container shows Legacy Direct Tests (104) when directTests > 0",
                    parentLegacyItems.stream().anyMatch(u -> u.id == 104));
        } finally {
            parentWithLegacy.onFragmentDestroy();
        }

        // Leaf exam default mode is Telegram Settings-style 3-row Hub (Tests, Syllabus, Settings) with NO top tabs
        EveAdminExamDetailFragment detailHubFrag = new EveAdminExamDetailFragment(
                subExam, java.util.Collections.emptyList(), null, ownerProfile);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(detailHubFrag, detailHubFrag.createSimpleActionBar(context));
            assertTrue(detailHubFrag.isHubMode());
            assertNotNull(detailHubFrag.createView(context));
            assertEquals("English", detailHubFrag.getSimpleActionBar().getTitle());
            java.lang.reflect.Field hubListF = EveAdminExamDetailFragment.class.getDeclaredField("listView");
            hubListF.setAccessible(true);
            android.view.ViewGroup hubList = (android.view.ViewGroup) hubListF.get(detailHubFrag);
            java.lang.reflect.Field hubChromeF = EveAdminExamDetailFragment.class.getDeclaredField("chrome");
            hubChromeF.setAccessible(true);
            EveAdminUiChrome.Chrome hubChrome = (EveAdminUiChrome.Chrome) hubChromeF.get(detailHubFrag);
            assertNotNull(hubList);
            assertSame("Leaf hub getListViewForSimpleGlass must return listView",
                    hubList, detailHubFrag.getListViewForSimpleGlass());
            assertFalse("Leaf hub list must disable clipToPadding so rows scroll cleanly under glass",
                    hubList.getClipToPadding());
            for (int i = 0; i < hubChrome.rootView.getChildCount(); i++) {
                assertFalse("Leaf hub must not contain ViewPagerFixed top tabs",
                        hubChrome.rootView.getChildAt(i) instanceof org.telegram.ui.Components.ViewPagerFixed);
            }

            java.lang.reflect.Method fillDetail = EveAdminExamDetailFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillDetail.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> hubItems = new java.util.ArrayList<>();
            fillDetail.invoke(detailHubFrag, hubItems, null);
            assertFalse("Hub removes Exam Header (96)", hubItems.stream().anyMatch(u -> u.id == 96));
            assertFalse("Hub removes Status row (117)", hubItems.stream().anyMatch(u -> u.id == 117));
            assertFalse("Hub removes compact Setup Checklist (120)", hubItems.stream().anyMatch(u -> u.id == 120));
            assertFalse("Hub removes grey footer fluff",
                    hubItems.stream().anyMatch(u -> u.text != null && u.text.toString().contains("Tap a section")));
            assertEquals("Hub renders exactly 3 SettingCell rows",
                    3, hubItems.stream().filter(u -> u.id > 0).count());
            assertFalse("Hub must not emit shadow footer fluff",
                    hubItems.stream().anyMatch(u -> u.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SHADOW));
            org.telegram.ui.Components.UItem testsRow = hubItems.stream().filter(u -> u.id == 131).findFirst().orElse(null);
            org.telegram.ui.Components.UItem syllabusRow = hubItems.stream().filter(u -> u.id == 132).findFirst().orElse(null);
            org.telegram.ui.Components.UItem settingsRow = hubItems.stream().filter(u -> u.id == 133).findFirst().orElse(null);
            assertNotNull("Hub renders Tests row (131)", testsRow);
            assertNotNull("Hub renders Syllabus row (132)", syllabusRow);
            assertNotNull("Hub renders Settings row (133)", settingsRow);
            assertEquals("Tests", testsRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_full_mocks, testsRow.iconResId);
            assertEquals("0", testsRow.textValue.toString());
            assertEquals("Syllabus", syllabusRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_syllabus, syllabusRow.iconResId);
            assertEquals("PDF", syllabusRow.textValue.toString());
            assertEquals("Settings", settingsRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.filled_profile_settings, settingsRow.iconResId);
            assertEquals("Live", settingsRow.textValue.toString());

            // Hub mode must not fire secondary section lazy loads
            java.lang.reflect.Field topicsLoadingF = EveAdminExamDetailFragment.class.getDeclaredField("topicsLoading");
            java.lang.reflect.Field freshnessReqF = EveAdminExamDetailFragment.class.getDeclaredField("freshnessRequested");
            java.lang.reflect.Field healthReqF = EveAdminExamDetailFragment.class.getDeclaredField("healthRequested");
            topicsLoadingF.setAccessible(true);
            freshnessReqF.setAccessible(true);
            healthReqF.setAccessible(true);
            java.lang.reflect.Method lazyLoadM = EveAdminExamDetailFragment.class.getDeclaredMethod("loadActiveTabSecondaryDataIfNeeded");
            lazyLoadM.setAccessible(true);
            lazyLoadM.invoke(detailHubFrag);
            assertFalse("SECTION_HUB must not trigger topics load", topicsLoadingF.getBoolean(detailHubFrag));
            assertFalse("SECTION_HUB must not trigger freshness load", freshnessReqF.getBoolean(detailHubFrag));
            assertFalse("SECTION_HUB must not trigger health load", healthReqF.getBoolean(detailHubFrag));
        } finally {
            detailHubFrag.onFragmentDestroy();
        }

        // Single-section child screens (TAB_TESTS, TAB_SYLLABUS, TAB_SETTINGS) use single listView with NO top tabs
        EveAdminExamDetailFragment leafFrag = new EveAdminExamDetailFragment(
                subExam, java.util.Collections.emptyList(), null, ownerProfile, EveAdminExamDetailFragment.TAB_TESTS);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(leafFrag, leafFrag.createSimpleActionBar(context));
            assertFalse(leafFrag.isHubMode());
            assertNotNull(leafFrag.createView(context));
            assertEquals("Tests", leafFrag.getSimpleActionBar().getTitle());
            assertTrue(String.valueOf(leafFrag.getSimpleActionBar().getSubtitle()).contains("English"));
            java.lang.reflect.Field leafListF = EveAdminExamDetailFragment.class.getDeclaredField("listView");
            leafListF.setAccessible(true);
            View leafList = (View) leafListF.get(leafFrag);
            assertSame("Single-section screen getListViewForSimpleGlass must return listView",
                    leafList, leafFrag.getListViewForSimpleGlass());

            java.lang.reflect.Method fillDetail = EveAdminExamDetailFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillDetail.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> tab0Items = new java.util.ArrayList<>();
            fillDetail.invoke(leafFrag, tab0Items, null);
            assertTrue("Tab 0 shows Exam Header (96)", tab0Items.stream().anyMatch(u -> u.id == 96));
            assertTrue("Tab 0 shows Status row (117)", tab0Items.stream().anyMatch(u -> u.id == 117));
            assertEquals("Tab 0 shows single compact Setup row (120) when incomplete",
                    1, tab0Items.stream().filter(u -> u.id == 120).count());
            assertFalse("Tab 0 removes 4-row Readiness bloat (121..124)",
                    tab0Items.stream().anyMatch(u -> u.id >= 121 && u.id <= 124));
            assertFalse("Tab 0 hides Pending Review (109) when count == 0", tab0Items.stream().anyMatch(u -> u.id == 109));
            assertTrue("Tab 0 shows Full Mocks (107)", tab0Items.stream().anyMatch(u -> u.id == 107));
            assertTrue("Tab 0 shows Topic-Wise Tests (108)", tab0Items.stream().anyMatch(u -> u.id == 108));
            assertTrue("Tab 0 shows PYQ Papers (115)", tab0Items.stream().anyMatch(u -> u.id == 115));
            assertTrue("Tab 0 shows Question Bank (102)", tab0Items.stream().anyMatch(u -> u.id == 102));
            assertTrue("Tab 0 shows Create Test with Gemini (218)", tab0Items.stream().anyMatch(u -> u.id == 218));
            assertFalse("Tab 0 removes inline Recent Tests (2000..2999)", tab0Items.stream().anyMatch(u -> u.id >= 2000 && u.id < 3000));
            assertFalse("Tab 0 must not mention EVE Remote MCP",
                    tab0Items.stream().anyMatch(u -> u.text != null && u.text.toString().contains("MCP")));
            assertTrue("Tab 0 uses plain empty state when zero tests",
                    tab0Items.stream().anyMatch(u -> u.text != null && "No tests created yet.".equals(u.text.toString())));
            assertFalse("Tab 0 removes duplicate Difficulty Calibration (217)", tab0Items.stream().anyMatch(u -> u.id == 217));
            assertFalse("Tab 0 removes duplicate Easy Booster Cycle (216)", tab0Items.stream().anyMatch(u -> u.id == 216));
            assertFalse("Tab 0 does not mix Settings (201) into Tests tab", tab0Items.stream().anyMatch(u -> u.id == 201));

            java.lang.reflect.Field activeTabF = EveAdminExamDetailFragment.class.getDeclaredField("activeTab");
            activeTabF.setAccessible(true);
            activeTabF.setInt(leafFrag, EveAdminExamDetailFragment.TAB_SYLLABUS);
            java.util.ArrayList<org.telegram.ui.Components.UItem> tab1Items = new java.util.ArrayList<>();
            fillDetail.invoke(leafFrag, tab1Items, null);
            assertTrue("Syllabus tab keeps Exam Header (96)", tab1Items.stream().anyMatch(u -> u.id == 96));
            assertTrue("Syllabus tab keeps Status row (117)", tab1Items.stream().anyMatch(u -> u.id == 117));
            assertFalse("Syllabus tab hides retired Official Syllabus URL (116)", tab1Items.stream().anyMatch(u -> u.id == 116));
            assertFalse("Syllabus tab hides retired AI Fetch Syllabus (121)", tab1Items.stream().anyMatch(u -> u.id == 121));
            assertTrue("Syllabus tab shows Syllabus PDF (103)", tab1Items.stream().anyMatch(u -> u.id == 103));
            assertTrue("Syllabus tab shows Syllabus Outline (113)", tab1Items.stream().anyMatch(u -> u.id == 113));
            assertTrue("Syllabus tab shows Ingest PDF Text (114) when PDF exists", tab1Items.stream().anyMatch(u -> u.id == 114));
            assertTrue("Syllabus tab shows Manage Topics (105)", tab1Items.stream().anyMatch(u -> u.id == 105));
            assertFalse("Syllabus tab removes duplicate inline topic previews (>= 3000)",
                    tab1Items.stream().anyMatch(u -> u.id >= 3000));

            activeTabF.setInt(leafFrag, EveAdminExamDetailFragment.TAB_SETTINGS);
            java.util.ArrayList<org.telegram.ui.Components.UItem> tab2Items = new java.util.ArrayList<>();
            fillDetail.invoke(leafFrag, tab2Items, null);
            assertTrue("Settings tab keeps Exam Header (96)", tab2Items.stream().anyMatch(u -> u.id == 96));
            assertTrue("Settings tab keeps Status row (117)", tab2Items.stream().anyMatch(u -> u.id == 117));
            assertTrue("Settings tab keeps Setup Checklist (120) when incomplete", tab2Items.stream().anyMatch(u -> u.id == 120));
            assertTrue("Settings tab shows Exam Settings (201)", tab2Items.stream().anyMatch(u -> u.id == 201));
            assertTrue("Settings tab shows AI Generation (202)", tab2Items.stream().anyMatch(u -> u.id == 202));
            assertTrue("Settings tab shows Exam Insights (214)", tab2Items.stream().anyMatch(u -> u.id == 214));
            assertTrue("Settings tab shows Exam Health (111)", tab2Items.stream().anyMatch(u -> u.id == 111));
            assertTrue("Settings tab shows Question Freshness (106)", tab2Items.stream().anyMatch(u -> u.id == 106));
            assertFalse("Settings tab omits duplicate Exam Photo / Emoji row (95)", tab2Items.stream().anyMatch(u -> u.id == 95));
            assertTrue("Settings tab shows Leaderboard Appearance (213)", tab2Items.stream().anyMatch(u -> u.id == 213));

            // Strict per-tab lazy loading: TAB_TESTS never fires topics/freshness/health
            java.lang.reflect.Field topicsLoadingF = EveAdminExamDetailFragment.class.getDeclaredField("topicsLoading");
            java.lang.reflect.Field freshnessReqF = EveAdminExamDetailFragment.class.getDeclaredField("freshnessRequested");
            java.lang.reflect.Field healthReqF = EveAdminExamDetailFragment.class.getDeclaredField("healthRequested");
            topicsLoadingF.setAccessible(true);
            freshnessReqF.setAccessible(true);
            healthReqF.setAccessible(true);
            java.lang.reflect.Method lazyLoadM = EveAdminExamDetailFragment.class.getDeclaredMethod("loadActiveTabSecondaryDataIfNeeded");
            lazyLoadM.setAccessible(true);

            activeTabF.setInt(leafFrag, EveAdminExamDetailFragment.TAB_TESTS);
            lazyLoadM.invoke(leafFrag);
            assertFalse("TAB_TESTS must not trigger topics load", topicsLoadingF.getBoolean(leafFrag));
            assertFalse("TAB_TESTS must not trigger freshness load", freshnessReqF.getBoolean(leafFrag));
            assertFalse("TAB_TESTS must not trigger health load", healthReqF.getBoolean(leafFrag));

            activeTabF.setInt(leafFrag, EveAdminExamDetailFragment.TAB_SYLLABUS);
            lazyLoadM.invoke(leafFrag);
            assertTrue("TAB_SYLLABUS triggers topics load", topicsLoadingF.getBoolean(leafFrag));
            assertFalse("TAB_SYLLABUS must not trigger freshness load", freshnessReqF.getBoolean(leafFrag));
            assertFalse("TAB_SYLLABUS must not trigger health load", healthReqF.getBoolean(leafFrag));

            activeTabF.setInt(leafFrag, EveAdminExamDetailFragment.TAB_SETTINGS);
            lazyLoadM.invoke(leafFrag);
            assertTrue("TAB_SETTINGS triggers freshness load", freshnessReqF.getBoolean(leafFrag));
            assertTrue("TAB_SETTINGS triggers health load", healthReqF.getBoolean(leafFrag));

            assertEquals("Next: Add Mock Test",
                    EveAdminExamDetailFragment.buildCompactSetupSubtitle(
                            new EveAdminExamDetailFragment.ReadinessStatus(true, true, false, true),
                            true, true, true));
            assertEquals("Missing: Exam Photo, Mock Test",
                    EveAdminExamDetailFragment.buildCompactSetupSubtitle(
                            new EveAdminExamDetailFragment.ReadinessStatus(false, true, false, true),
                            true, true, true));
        } finally {
            leafFrag.onFragmentDestroy();
        }

        assertEquals("Tests", EveAdminExamDetailFragment.getSectionTitle(EveAdminExamDetailFragment.TAB_TESTS));
        assertEquals("Syllabus", EveAdminExamDetailFragment.getSectionTitle(EveAdminExamDetailFragment.TAB_SYLLABUS));
        assertEquals("Settings", EveAdminExamDetailFragment.getSectionTitle(EveAdminExamDetailFragment.TAB_SETTINGS));

        // Readiness strip hides automatically once 100% ready (Avatar + Syllabus + Tests + Prompt)
        // and Pending Review (109) renders when pendingCount > 0 while inline tests remain removed
        EveAdminModels.AdminExamItem readyLeaf = subExam
                .withAvatar("", "🎯", 1)
                .withAiSettings("Custom prompt", "bilingual", "mixed");
        EveAdminModels.AdminGeneratedTestItem readyTest = new EveAdminModels.AdminGeneratedTestItem(
                "gt-rdy", "sub-1", "English", "Test 1", "Ready Mock", "draft", 150, 1000L, "");
        EveAdminExamDetailFragment readyFrag = new EveAdminExamDetailFragment(
                readyLeaf, java.util.Collections.singletonList(readyTest), null, ownerProfile,
                EveAdminExamDetailFragment.TAB_TESTS);
        try {
            readyFrag.createSimpleActionBar(context);
            assertNotNull(readyFrag.createView(context));
            java.lang.reflect.Method fillDetail = EveAdminExamDetailFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillDetail.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> readyItems = new java.util.ArrayList<>();
            fillDetail.invoke(readyFrag, readyItems, null);
            assertFalse("Setup Readiness row (120) must auto-hide when 4/4 ready",
                    readyItems.stream().anyMatch(u -> u.id == 120 || (u.id >= 121 && u.id <= 124)));
            assertTrue("Pending Review (109) renders when pendingCount > 0",
                    readyItems.stream().anyMatch(u -> u.id == 109));
            assertFalse("Recent Tests inline rows must remain removed even when tests exist",
                    readyItems.stream().anyMatch(u -> u.id >= 2000 && u.id < 3000));
        } finally {
            readyFrag.onFragmentDestroy();
        }

        // 5. forCloneExam (empty prompt, " (Copy)", bilingual) & Indian Exam Presets + Sanity Hints + Live Summary
        EveAdminExamEditorFragment cloneFrag = EveAdminExamEditorFragment.forCloneExam(defaultExam, null);
        try {
            cloneFrag.createSimpleActionBar(context);
            assertNotNull(cloneFrag.createView(context));
            java.lang.reflect.Field nameF = EveAdminExamEditorFragment.class.getDeclaredField("initialName");
            nameF.setAccessible(true);
            assertEquals("1st Grade (Copy)", nameF.get(cloneFrag));
            java.lang.reflect.Field langF = EveAdminExamEditorFragment.class.getDeclaredField("selectedLanguage");
            langF.setAccessible(true);
            assertEquals("bilingual", langF.get(cloneFrag));
            java.lang.reflect.Field promptF = EveAdminExamEditorFragment.class.getDeclaredField("promptInput");
            promptF.setAccessible(true);
            android.widget.EditText promptEt = (android.widget.EditText) promptF.get(cloneFrag);
            assertNotNull(promptEt);
            assertEquals("", promptEt.getText().toString());
        } finally {
            cloneFrag.onFragmentDestroy();
        }

        // Server-driven ExamPresetItem replaces legacy hardcoded INDIAN_PRESETS
        java.util.Map<String, Double> rasPresetCutoffs = new java.util.LinkedHashMap<>();
        rasPresetCutoffs.put("General", 100.0);
        rasPresetCutoffs.put("OBC (NCL)", 98.0);
        rasPresetCutoffs.put("MBC (NCL)", 94.0);
        rasPresetCutoffs.put("PwD", 72.0);
        EveAdminModels.MarkingRules rasRules = new EveAdminModels.MarkingRules(
                200, 150, 4, 3, 1, 3, "1/3", true, 0, 1, "0", 1, 3, "1/3", 10.0, 10);
        EveAdminModels.ExamPresetItem rasPreset = new EveAdminModels.ExamPresetItem(
                "preset-ras", "rpsc-ras-pre", "RPSC RAS Pre", "Rajasthan", "rajasthan",
                false, 180, 150, "1/3", "bilingual", "", -1,
                "https://rpsc.rajasthan.gov.in/", "2026-01-15", false,
                rasRules, java.util.Collections.emptyList(), rasPresetCutoffs, 2024,
                rasPresetCutoffs, java.util.Collections.emptyList());

        EveAdminExamEditorFragment createFrag = EveAdminExamEditorFragment.forCreateExam(null);
        try {
            createFrag.createSimpleActionBar(context);
            assertNotNull(createFrag.createView(context));
            createFrag.applyExamPreset(rasPreset);
            java.lang.reflect.Field minF = EveAdminExamEditorFragment.class.getDeclaredField("minutesInput");
            java.lang.reflect.Field cntF = EveAdminExamEditorFragment.class.getDeclaredField("countInput");
            java.lang.reflect.Field negF = EveAdminExamEditorFragment.class.getDeclaredField("selectedNeg");
            java.lang.reflect.Field langF = EveAdminExamEditorFragment.class.getDeclaredField("selectedLanguage");
            java.lang.reflect.Field promptF = EveAdminExamEditorFragment.class.getDeclaredField("promptInput");
            minF.setAccessible(true); cntF.setAccessible(true); negF.setAccessible(true);
            langF.setAccessible(true); promptF.setAccessible(true);
            assertEquals("180", ((android.widget.EditText) minF.get(createFrag)).getText().toString());
            assertEquals("150", ((android.widget.EditText) cntF.get(createFrag)).getText().toString());
            assertEquals("1/3", negF.get(createFrag));
            assertEquals("bilingual", langF.get(createFrag));
            assertEquals("", ((android.widget.EditText) promptF.get(createFrag)).getText().toString());
        } finally {
            createFrag.onFragmentDestroy();
        }

        assertEquals("150 Qs \u2022 180 min \u2022 -1/3 neg \u2022 Bilingual \u2022 Live",
                EveAdminExamEditorFragment.formatLiveRuleSummary(150, 180, "1/3", "bilingual", "live"));
        assertFalse(EveAdminExamEditorFragment.buildCutoffSanityHint(
                new String[] { "General", "SC" }, new String[] { "115", "60" }).isEmpty());
        assertFalse(EveAdminExamEditorFragment.buildCutoffSanityHint(
                new String[] { "General", "SC" }, new String[] { "50", "65" }).isEmpty());
        assertEquals("", EveAdminExamEditorFragment.buildCutoffSanityHint(
                new String[] { "General", "SC" }, new String[] { "75", "55" }));

        // 6. Directory Health Signals & Smart Sort
        assertEquals("3 sub-exams \u2022 14 tests",
                EveAdminExamsFragment.buildExamRowSubtitle(parentExam, 3, 14));
        assertEquals("Sub-exam \u2022 14 tests \u2022 Syllabus \u2713",
                EveAdminExamsFragment.buildExamRowSubtitle(
                        subExam.withExtendedSettings("English", "Teaching", 180, 150, "1/3", "live",
                                java.util.Collections.emptyMap(), true, "00:00", "bilingual"),
                        0, 14));
        EveAdminModels.AdminExamItem leafWithSyllabusAndAuto = new EveAdminModels.AdminExamItem(
                "leaf-1", "2nd Grade Paper 1", "Teaching", 180, 150, "Test 1", "1/3", "live", "", "",
                "paper1.pdf", "/api/exams/leaf-1/syllabus?k=tg%3A102%3ABQAC_leaf1&v=1700000000000", "")
                .withExtendedSettings("2nd Grade Paper 1", "Teaching", 180, 150, "1/3", "live",
                        java.util.Collections.emptyMap(), true, "00:00", "bilingual");
        assertEquals("14 tests \u2022 6 topics",
                EveAdminExamsFragment.buildExamRowSubtitle(leafWithSyllabusAndAuto, 0, 14, 6));
        assertEquals("14 tests \u2022 Syllabus \u2713",
                EveAdminExamsFragment.buildExamRowSubtitle(leafWithSyllabusAndAuto, 0, 14));
        EveAdminModels.AdminExamItem leafWithHtmlOnly = new EveAdminModels.AdminExamItem(
                "leaf-html", "2nd Grade Paper 2", "Teaching", 180, 150, "Test 1", "1/3", "live", "", "",
                "syllabus.html", "https://rpsc.rajasthan.gov.in/syllabus", "");
        assertEquals("0 tests \u2022 No Syllabus",
                EveAdminExamsFragment.buildExamRowSubtitle(leafWithHtmlOnly, 0, 0));
        assertEquals("0 tests \u2022 No Syllabus",
                EveAdminExamsFragment.buildExamRowSubtitle(defaultExam, 0, 0));

        java.util.List<EveAdminModels.AdminExamItem> sortable = new java.util.ArrayList<>(
                java.util.Arrays.asList(subExam, defaultExam));
        java.util.Map<String, Integer> testCounts = new java.util.HashMap<>();
        testCounts.put(subExam.id, 10);
        testCounts.put(defaultExam.id, 0);
        EveAdminExamsFragment.sortExams(sortable, EveAdminExamsFragment.SORT_NEEDS_ATTENTION,
                testCounts, java.util.Collections.emptyMap());
        assertEquals(defaultExam.id, sortable.get(0).id);
        EveAdminExamsFragment.sortExams(sortable, EveAdminExamsFragment.SORT_MOST_TESTS,
                testCounts, java.util.Collections.emptyMap());
        assertEquals(subExam.id, sortable.get(0).id);
    }

    private static void ensureTestApplicationLoader(Context context) {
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
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void chromeTopSpace_accountsForTwoLineSubtitleAndMeasuredBarHeight() {
        Context context = ApplicationProvider.getApplicationContext();
        ensureTestApplicationLoader(context);
        int barH = org.telegram.ui.ActionBar.ActionBar.getCurrentActionBarHeight();
        int oneLineSpace = EveAdminUiChrome.computeTopSpacePx(barH, false);
        int twoLineSpace = EveAdminUiChrome.computeTopSpacePx(barH, true);
        assertTrue("2-line ActionBar top spacer must exceed 1-line top spacer", twoLineSpace > oneLineSpace);
        assertEquals(barH + org.telegram.messenger.AndroidUtilities.dp(18), twoLineSpace);

        org.telegram.ui.ActionBar.SimpleActionBar simpleBar =
                new org.telegram.ui.ActionBar.SimpleActionBar(context, null);
        simpleBar.setTitle("1st grade");
        simpleBar.setSubtitle("Teaching \u2022 5 min \u2022 10 Qs \u2022 Live");

        java.util.ArrayList<org.telegram.ui.Components.UItem> withSubItems = new java.util.ArrayList<>();
        EveAdminUiChrome.addTopSpace(withSubItems, simpleBar);
        assertEquals(1, withSubItems.size());
        assertEquals(twoLineSpace, withSubItems.get(0).intValue);

        simpleBar.setSubtitle("");
        java.util.ArrayList<org.telegram.ui.Components.UItem> noSubItems = new java.util.ArrayList<>();
        EveAdminUiChrome.addTopSpace(noSubItems, simpleBar);
        assertEquals(1, noSubItems.size());
        assertEquals(oneLineSpace, noSubItems.get(0).intValue);
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void navigationAndGlassGuards_blockTransitionsSwipesAndDoubleFinish() {
        Context context = ApplicationProvider.getApplicationContext();
        ensureTestApplicationLoader(context);
        final java.util.concurrent.atomic.AtomicBoolean transitionInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean swipeInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);
        final View rootView = new View(context);

        org.telegram.ui.ActionBar.INavigationLayout mockLayout =
                (org.telegram.ui.ActionBar.INavigationLayout) java.lang.reflect.Proxy.newProxyInstance(
                        org.telegram.ui.ActionBar.INavigationLayout.class.getClassLoader(),
                        new Class<?>[] { org.telegram.ui.ActionBar.INavigationLayout.class },
                        (proxy, method, args) -> {
                            String name = method.getName();
                            if ("isTransitionAnimationInProgress".equals(name)) {
                                return transitionInProgress.get();
                            }
                            if ("isSwipeInProgress".equals(name)) {
                                return swipeInProgress.get();
                            }
                            if ("getView".equals(name)) {
                                return new android.widget.FrameLayout(context);
                            }
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class) return false;
                            if (rt == int.class) return 0;
                            if (rt == long.class) return 0L;
                            if (rt == float.class) return 0f;
                            return null;
                        });

        final java.util.concurrent.atomic.AtomicInteger presentCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger finishCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicBoolean hostFinishing = new java.util.concurrent.atomic.AtomicBoolean(false);

        BaseFragment host = new BaseFragment() {
            @Override
            public boolean isFragmentFinishing() {
                return hostFinishing.get();
            }

            @Override
            public boolean presentFragment(BaseFragment fragment, boolean removeLast) {
                presentCalls.incrementAndGet();
                return true;
            }

            @Override
            public boolean finishFragment(boolean animated) {
                finishCalls.incrementAndGet();
                hostFinishing.set(true);
                return true;
            }
        };
        host.setParentLayout(mockLayout);
        BaseFragment target = new BaseFragment() {};

        transitionInProgress.set(true);
        assertFalse(EveAdminUiChrome.canInvalidateGlass(host));
        assertFalse(EveAdminUiChrome.shouldAnimateListUpdates(host));
        assertFalse(EveAdminUiChrome.safePresentFragment(host, target));
        assertFalse(EveAdminUiChrome.safeFinishFragment(host));
        assertEquals(0, presentCalls.get());
        assertEquals(0, finishCalls.get());

        transitionInProgress.set(false);
        swipeInProgress.set(true);
        assertFalse(EveAdminUiChrome.canInvalidateGlass(host));
        assertFalse(EveAdminUiChrome.safePresentFragment(host, target));
        assertFalse(EveAdminUiChrome.safeFinishFragment(host));
        assertEquals(0, presentCalls.get());
        assertEquals(0, finishCalls.get());

        swipeInProgress.set(false);
        assertTrue(EveAdminUiChrome.canInvalidateGlass(host));
        // Unattached fragmentView still suppresses animated DiffUtil updates
        assertFalse(EveAdminUiChrome.shouldAnimateListUpdates(host));
        assertNotNull(rootView);
        // removeLast=true must bypass debounce and delegate cleanly when idle
        assertTrue(EveAdminUiChrome.safePresentFragment(host, target, true));
        assertEquals(1, presentCalls.get());
        // Single finish succeeds; immediate retry is blocked because host is finishing
        assertTrue(EveAdminUiChrome.safeFinishFragment(host));
        assertFalse(EveAdminUiChrome.safeFinishFragment(host));
        assertEquals(1, finishCalls.get());
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void transitionRefreshGate_andOffMainThreadCache_deferCreateViewWork() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ensureTestApplicationLoader(context);

        // 1. TransitionRefreshGate only fires on forward open animation end and cancels cleanly
        final java.util.concurrent.atomic.AtomicInteger gateRuns = new java.util.concurrent.atomic.AtomicInteger(0);
        EveAdminUiChrome.TransitionRefreshGate gate = new EveAdminUiChrome.TransitionRefreshGate(gateRuns::incrementAndGet);
        gate.scheduleAfterCreate(null);
        assertTrue(gate.isWaitingForInitialTransition());
        assertEquals(0, gateRuns.get());
        gate.onTransitionAnimationEnd(true, true);
        assertTrue("Backward transition end must not trigger open refresh", gate.isWaitingForInitialTransition());
        assertEquals(0, gateRuns.get());
        gate.onTransitionAnimationEnd(true, false);
        assertFalse(gate.isWaitingForInitialTransition());
        assertEquals(1, gateRuns.get());
        gate.onTransitionAnimationEnd(true, false);
        assertEquals("Gate must not double-fire after completion", 1, gateRuns.get());

        gate.scheduleAfterCreate(null);
        gate.cancel();
        gate.onTransitionAnimationEnd(true, false);
        assertEquals("Cancelled gate must not fire on animation end", 1, gateRuns.get());

        // 2. EveAdminExamDetailFragment keeps initial refresh gated until transition completes
        EveAdminModels.AdminExamItem detailExam = new EveAdminModels.AdminExamItem(
                "detail-1", "1st grade", "Teaching", 5, 10, "Test 1", "none", "live", "", "", "", "", "");
        EveAdminExamDetailFragment detailFragment = new EveAdminExamDetailFragment(
                detailExam,
                java.util.Collections.emptyList(),
                null);
        java.lang.reflect.Field gateField = EveAdminExamDetailFragment.class.getDeclaredField("initialRefreshGate");
        gateField.setAccessible(true);
        try {
            detailFragment.createSimpleActionBar(context);
            assertNotNull(detailFragment.createView(context));
            EveAdminUiChrome.TransitionRefreshGate fragGate =
                    (EveAdminUiChrome.TransitionRefreshGate) gateField.get(detailFragment);
            assertNotNull(fragGate);
            assertTrue("createView() must defer network reload past transition",
                    fragGate.isWaitingForInitialTransition());
        } finally {
            detailFragment.onFragmentDestroy();
            EveAdminUiChrome.TransitionRefreshGate fragGateAfter =
                    (EveAdminUiChrome.TransitionRefreshGate) gateField.get(detailFragment);
            assertFalse("onFragmentDestroy() must cancel pending initial refresh gate",
                    fragGateAfter.isWaitingForInitialTransition());
        }

        // 3. Off-main-thread SWR JSON parsing: main thread stays non-blocking when only raw JSON exists
        assertTrue("Robolectric test runs on main looper", EveAdminRepoCore.isMainThread());
        EveAdminRepoCore core = new EveAdminRepoCore(null);
        core.swrMemory.put("catalog_exams", "[{\"id\":\"ex-1\",\"examName\":\"1st grade\",\"category\":\"Teaching\",\"timeLimitMinutes\":5,\"questionCount\":10,\"publishMode\":\"live\"}]");
        core.swrMemory.put("catalog_tests", "[]");
        EveAdminExamsRepository examsRepo = new EveAdminExamsRepository(core);

        assertNull("Cold main-thread call must return null instead of parsing JSON synchronously",
                examsRepo.getCachedExamsCatalog());
        long deadline = System.currentTimeMillis() + 2000L;
        EveAdminRepository.ExamsCatalogData warm = null;
        while (System.currentTimeMillis() < deadline) {
            Object mem = core.parsedMemoryCache.get("parsed:catalog");
            if (mem instanceof EveAdminRepository.ExamsCatalogData) {
                warm = examsRepo.getCachedExamsCatalog();
                break;
            }
            Thread.sleep(10L);
        }
        assertNotNull("Background queue must hydrate parsed catalog snapshot for instant main-thread read", warm);
        assertEquals(1, warm.exams.size());
        assertEquals("1st grade", warm.exams.get(0).examName);
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void r3CleanToggleRows_useAsCheckAndSuppressRowHighlight() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ensureTestApplicationLoader(context);
        org.telegram.ui.Components.UniversalRecyclerView cleanList = EveAdminUiChrome.createCleanListView(
                context, 0, 1, (items, adapter) -> {}, null, null, null);
        org.telegram.ui.Cells.TextCheckCell checkCell = new org.telegram.ui.Cells.TextCheckCell(context);
        org.telegram.ui.Cells.TextInfoPrivacyCell otherCell = new org.telegram.ui.Cells.TextInfoPrivacyCell(context);
        java.lang.reflect.Method canHighlight = org.telegram.ui.Components.RecyclerListView.class
                .getDeclaredMethod("canHighlightChildAt", View.class, float.class, float.class);
        canHighlight.setAccessible(true);
        assertFalse("Toggle TextCheckCell must suppress full-row dark grey press highlight",
                (Boolean) canHighlight.invoke(cleanList, checkCell, 10f, 10f));
        assertTrue("Non-toggle rows keep normal press highlight",
                (Boolean) canHighlight.invoke(cleanList, otherCell, 10f, 10f));

        EveAdminBannersFragment bannersFrag = new EveAdminBannersFragment();
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(bannersFrag, bannersFrag.createSimpleActionBar(context));
            assertTrue(bannersFrag.isHubMode());
            assertNotNull(bannersFrag.createView(context));
            assertEquals("Banners & Promotions", bannersFrag.getSimpleActionBar().getTitle());
            java.lang.reflect.Field chromeF = EveAdminBannersFragment.class.getDeclaredField("chrome");
            chromeF.setAccessible(true);
            EveAdminUiChrome.Chrome bChrome = (EveAdminUiChrome.Chrome) chromeF.get(bannersFrag);
            assertNotNull(bChrome);
            assertSame(bChrome.listView, bannersFrag.getListViewForSimpleGlass());
            for (int i = 0; i < bChrome.rootView.getChildCount(); i++) {
                assertFalse("Banners hub must not contain ViewPagerFixed top tabs",
                        bChrome.rootView.getChildAt(i) instanceof org.telegram.ui.Components.ViewPagerFixed);
            }
            java.lang.reflect.Method fillItems = EveAdminBannersFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillItems.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> items = new java.util.ArrayList<>();
            fillItems.invoke(bannersFrag, items, null);
            assertNotNull(items.stream().filter(u -> u.id == EveAdminBannersFragment.ID_CAT_ALL).findFirst().orElse(null));
            assertNotNull(items.stream().filter(u -> u.id == EveAdminBannersFragment.ID_CAT_HOME).findFirst().orElse(null));
            assertNotNull(items.stream().filter(u -> u.id == EveAdminBannersFragment.ID_CAT_POPUPS).findFirst().orElse(null));
            assertNotNull(items.stream().filter(u -> u.id == EveAdminBannersFragment.ID_CAT_EXAMS).findFirst().orElse(null));
            assertNotNull(items.stream().filter(u -> u.id == EveAdminBannersFragment.ID_CAT_WISHES).findFirst().orElse(null));
            assertNotNull(items.stream().filter(u -> u.id == EveAdminBannersFragment.ID_NEW_BANNER).findFirst().orElse(null));
            org.telegram.ui.Components.UItem killBanners = items.stream().filter(u -> u.id == 101).findFirst().orElse(null);
            org.telegram.ui.Components.UItem killPopups = items.stream().filter(u -> u.id == 102).findFirst().orElse(null);
            assertNotNull(killBanners);
            assertNotNull(killPopups);
            assertEquals(org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_CHECK, killBanners.viewType);
            assertEquals(org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_CHECK, killPopups.viewType);
        } finally {
            bannersFrag.onFragmentDestroy();
        }
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void r4RoundedPopupScrim_resolvesRoundedDrawable() {
        Context context = ApplicationProvider.getApplicationContext();
        ensureTestApplicationLoader(context);
        android.view.View anchor = new android.view.View(context);
        android.graphics.drawable.Drawable scrim = EveAdminUiChrome.resolvePopupScrimBackground(null, anchor, null);
        assertNotNull("Rounded scrim fallback drawable must not be null", scrim);
        assertFalse("Scrim must never be an unrounded ColorDrawable",
                scrim instanceof android.graphics.drawable.ColorDrawable);
        assertTrue("Scrim must be a rounded ShapeDrawable",
                scrim instanceof android.graphics.drawable.ShapeDrawable);
        assertTrue("Scrim shape must be RoundRectShape",
                ((android.graphics.drawable.ShapeDrawable) scrim).getShape() instanceof android.graphics.drawable.shapes.RoundRectShape);

        org.telegram.ui.Components.UniversalRecyclerView sectionedList = EveAdminUiChrome.createCleanListView(
                context, 0, 1, (items, adapter) -> {}, null, null, null);
        sectionedList.setSections();
        android.graphics.drawable.Drawable sectionedScrim =
                EveAdminUiChrome.resolvePopupScrimBackground(sectionedList, anchor, null);
        assertFalse("Sectioned list scrim must never be an unrounded ColorDrawable",
                sectionedScrim instanceof android.graphics.drawable.ColorDrawable);
        assertTrue("Sectioned list scrim must be a rounded ShapeDrawable",
                sectionedScrim instanceof android.graphics.drawable.ShapeDrawable);
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class
    })
    public void r5MaintenancePresets_areStrictlyEnglishOnly() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ensureTestApplicationLoader(context);
        EveAdminConfigSubScreens.MaintenanceSubFragment frag = new EveAdminConfigSubScreens.MaintenanceSubFragment(null, null);
        try {
            frag.createSimpleActionBar(context);
            assertNotNull(frag.createView(context));
            java.lang.reflect.Field msgCardF = EveAdminConfigSubScreens.MaintenanceSubFragment.class.getDeclaredField("msgCard");
            msgCardF.setAccessible(true);
            android.view.ViewGroup msgCard = (android.view.ViewGroup) msgCardF.get(frag);
            java.lang.reflect.Field msgInputF = EveAdminConfigSubScreens.MaintenanceSubFragment.class.getDeclaredField("msgInput");
            msgInputF.setAccessible(true);
            android.widget.EditText msgInput = (android.widget.EditText) msgInputF.get(frag);
            assertNotNull(msgCard);
            assertNotNull(msgInput);
            java.util.List<android.widget.TextView> chips = new java.util.ArrayList<>();
            java.util.ArrayDeque<android.view.View> q = new java.util.ArrayDeque<>();
            q.add(msgCard);
            while (!q.isEmpty()) {
                android.view.View v = q.poll();
                if (v instanceof android.widget.HorizontalScrollView) {
                    android.widget.HorizontalScrollView hsv = (android.widget.HorizontalScrollView) v;
                    if (hsv.getChildCount() > 0 && hsv.getChildAt(0) instanceof android.view.ViewGroup) {
                        android.view.ViewGroup strip = (android.view.ViewGroup) hsv.getChildAt(0);
                        for (int i = 0; i < strip.getChildCount(); i++) {
                            if (strip.getChildAt(i) instanceof android.widget.TextView) {
                                chips.add((android.widget.TextView) strip.getChildAt(i));
                            }
                        }
                    }
                } else if (v instanceof android.view.ViewGroup) {
                    android.view.ViewGroup vg = (android.view.ViewGroup) v;
                    for (int i = 0; i < vg.getChildCount(); i++) q.add(vg.getChildAt(i));
                }
            }
            assertEquals(3, chips.size());
            for (android.widget.TextView chip : chips) {
                chip.performClick();
                String text = msgInput.getText().toString();
                assertFalse("Preset must not contain Devanagari", text.matches(".*[\\u0900-\\u097F].*"));
            }
        } finally {
            frag.onFragmentDestroy();
        }
    }

    @Test
    @Config(shadows = {
            EveAdminLeaderboardThemeTest.ShadowConnectionsManager.class,
            EveAdminLeaderboardThemeTest.ShadowMessagesStorage.class,
            EveAdminLeaderboardThemeTest.ShadowLocalization.class,
            EveAdminLeaderboardThemeTest.ShadowLocationController.class,
            EveAdminMission5FragmentsSmokeTest.ShadowResLottieMeta.class,
            EveAdminMission5FragmentsSmokeTest.ShadowRLottieDrawable.class
    })
    public void r1TabMargins_examDetailAndExamTestsClearTabsBarOnFrame0AndRelayout() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        ensureTestApplicationLoader(context);

        EveAdminModels.AdminExamItem leafExam = new EveAdminModels.AdminExamItem(
                "leaf-r1", "RAS", "State PSC", 180, 150, "Test 1", "1/3", "live", "");
        EveAdminExamDetailFragment detailFrag = new EveAdminExamDetailFragment(
                leafExam, java.util.Collections.emptyList(), null);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(detailFrag, detailFrag.createSimpleActionBar(context));
            assertNotNull(detailFrag.createView(context));
            java.lang.reflect.Field chromeF = EveAdminExamDetailFragment.class.getDeclaredField("chrome");
            chromeF.setAccessible(true);
            EveAdminUiChrome.Chrome detailChrome = (EveAdminUiChrome.Chrome) chromeF.get(detailFrag);
            assertTrue(detailFrag.isHubMode());
            assertSame("Leaf hub getListViewForSimpleGlass must return listView",
                    detailChrome.listView, detailFrag.getListViewForSimpleGlass());
            assertFalse("Leaf hub list must disable clipToPadding", detailChrome.listView.getClipToPadding());
            for (int i = 0; i < detailChrome.rootView.getChildCount(); i++) {
                assertFalse("Leaf hub must not host ViewPagerFixed",
                        detailChrome.rootView.getChildAt(i) instanceof org.telegram.ui.Components.ViewPagerFixed);
            }
            assertFalse("actionBarFadeView must use soft top fade instead of solid ColorDrawable",
                    detailChrome.actionBarFadeView.getBackground() instanceof android.graphics.drawable.ColorDrawable);
        } finally {
            detailFrag.onFragmentDestroy();
        }

        org.telegram.ui.eve.exams.EveExamModels.ExamSummary studentExam =
                new org.telegram.ui.eve.exams.EveExamModels.ExamSummary(
                        "leaf-r1", "RAS", 180, "State PSC", 150, "Test 1", "1/3",
                        "", "live", 0L, 1, "Mock 1", 0, false);
        org.telegram.ui.eve.exams.EveExamTestsFragment testsFrag =
                new org.telegram.ui.eve.exams.EveExamTestsFragment(studentExam);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(testsFrag, testsFrag.createSimpleActionBar(context));
            assertTrue(testsFrag.isHubMode());
            assertNotNull(testsFrag.createView(context));
            for (String removedField : new String[]{"tabsStackContainer", "tabsContainer", "tabsView", "viewPager", "tabListViews", "errorEmptyView"}) {
                boolean exists = false;
                try {
                    org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField(removedField);
                    exists = true;
                } catch (NoSuchFieldException expected) {
                    exists = false;
                }
                assertFalse("Legacy tab field must be removed from EveExamTestsFragment: " + removedField, exists);
            }
            java.lang.reflect.Field chromeF = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField("chrome");
            chromeF.setAccessible(true);
            EveAdminUiChrome.Chrome testsChrome = (EveAdminUiChrome.Chrome) chromeF.get(testsFrag);
            java.lang.reflect.Method getListM = org.telegram.ui.eve.exams.EveExamTestsFragment.class
                    .getDeclaredMethod("getListViewForSimpleGlass");
            getListM.setAccessible(true);
            assertSame("Student hub getListViewForSimpleGlass must return listView",
                    testsChrome.listView, getListM.invoke(testsFrag));
            assertFalse("Student hub list must disable clipToPadding", testsChrome.listView.getClipToPadding());
            assertTrue("Student hub rootView must use windowBackgroundGray (useSectionCards=true)",
                    testsChrome.rootView.getBackground() instanceof android.graphics.drawable.ColorDrawable
                            && ((android.graphics.drawable.ColorDrawable) testsChrome.rootView.getBackground()).getColor()
                                    == androidx.core.graphics.ColorUtils.setAlphaComponent(
                                            Theme.getColor(Theme.key_windowBackgroundGray), 255));
            for (int i = 0; i < testsChrome.rootView.getChildCount(); i++) {
                assertFalse("Student hub must not host ViewPagerFixed",
                        testsChrome.rootView.getChildAt(i) instanceof org.telegram.ui.Components.ViewPagerFixed);
            }
            assertFalse("actionBarFadeView must use soft top fade instead of solid ColorDrawable",
                    testsChrome.actionBarFadeView.getBackground() instanceof android.graphics.drawable.ColorDrawable);
            testsChrome.syncHeaderBackdropAppearance();
            assertFalse("syncHeaderBackdropAppearance must keep soft top fade drawable",
                    testsChrome.actionBarFadeView.getBackground() instanceof android.graphics.drawable.ColorDrawable);
            // Verify center ActionBar pill subtitle descender fix (no clip for g, y, p on "Teaching")
            java.lang.reflect.Field avatarHeaderF = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField("avatarHeader");
            avatarHeaderF.setAccessible(true);
            EveAdminUiChrome.AvatarHeaderHandle avatarHandle =
                    (EveAdminUiChrome.AvatarHeaderHandle) avatarHeaderF.get(testsFrag);
            assertNotNull("Student hub must attach center avatar header pill", avatarHandle);
            assertFalse("Center pill container must disable clipChildren to protect descenders",
                    avatarHandle.container.getClipChildren());
            assertFalse("Center pill container must disable clipToPadding to protect descenders",
                    avatarHandle.container.getClipToPadding());
            assertTrue("Center pill vertical padding must stay <= dp(2) for 2-line height inside 46dp pill",
                    avatarHandle.container.getPaddingTop() <= org.telegram.messenger.AndroidUtilities.dp(2)
                            && avatarHandle.container.getPaddingBottom() <= org.telegram.messenger.AndroidUtilities.dp(2));
            java.lang.reflect.Field subViewF = EveAdminUiChrome.AvatarHeaderHandle.class.getDeclaredField("subtitleView");
            subViewF.setAccessible(true);
            android.widget.TextView pillSub = (android.widget.TextView) subViewF.get(avatarHandle);
            assertFalse("Center pill subtitle must disable includeFontPadding",
                    pillSub.getIncludeFontPadding());
            assertTrue("Center pill subtitle must keep >= dp(2) bottom descender clearance",
                    pillSub.getPaddingBottom() >= org.telegram.messenger.AndroidUtilities.dp(2));

            // Hub mode eliminates duplicate top-bar/menu entries (Leaderboard/History/Info/Syllabus live in Cards 2 & 3)
            java.lang.reflect.Field hubSearchF = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField("searchItem");
            hubSearchF.setAccessible(true);
            assertNull("Student hub must hide search action", hubSearchF.get(testsFrag));
            assertNull("Student hub must not duplicate menu/overflow when actions are in Cards 2 & 3",
                    testsFrag.getSimpleActionBar().getMenu());

            java.lang.reflect.Method fillStudentItems = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillStudentItems.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> studentHubItems = new java.util.ArrayList<>();
            fillStudentItems.invoke(testsFrag, studentHubItems, null);
            assertTrue("Student hub shadows must be blank section separators with zero hint fluff",
                    studentHubItems.stream()
                            .filter(u -> u.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SHADOW)
                            .allMatch(u -> u.text == null || u.text.length() == 0));
            // Exact 3-card order:
            // Card 1 ("Mock Tests"): 161 (Full Mocks), 162 (Topic-Wise), 163 (PYQ)
            // shadow gap
            // Card 2 (standalone): 164 (Leaderboard)
            // shadow gap
            // Card 3 (symmetric 3-row): 167 (Syllabus), 165 (Exam Info), 166 (Result History)
            // trailing shadow
            java.util.List<Integer> positiveIds = new java.util.ArrayList<>();
            java.util.List<Integer> shadowIndices = new java.util.ArrayList<>();
            for (int i = 0; i < studentHubItems.size(); i++) {
                org.telegram.ui.Components.UItem u = studentHubItems.get(i);
                if (u.id > 0) positiveIds.add(u.id);
                if (u.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SHADOW) {
                    shadowIndices.add(i);
                }
            }
            assertEquals(java.util.Arrays.asList(161, 162, 163, 164, 167, 165, 166), positiveIds);
            assertEquals("Student hub must separate the 3 cards cleanly with 2 inter-card shadows + 1 trailing shadow",
                    3, shadowIndices.size());
            assertEquals(org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_SHADOW,
                    studentHubItems.get(shadowIndices.get(0)).viewType);
            assertEquals(163, studentHubItems.get(shadowIndices.get(0) - 1).id);
            assertEquals(164, studentHubItems.get(shadowIndices.get(0) + 1).id);
            assertEquals(164, studentHubItems.get(shadowIndices.get(1) - 1).id);
            assertEquals(167, studentHubItems.get(shadowIndices.get(1) + 1).id);
            assertEquals(166, studentHubItems.get(shadowIndices.get(2) - 1).id);
            org.telegram.ui.Components.UItem fullRow = studentHubItems.stream().filter(u -> u.id == 161).findFirst().orElse(null);
            org.telegram.ui.Components.UItem topicRow = studentHubItems.stream().filter(u -> u.id == 162).findFirst().orElse(null);
            org.telegram.ui.Components.UItem pyqRow = studentHubItems.stream().filter(u -> u.id == 163).findFirst().orElse(null);
            org.telegram.ui.Components.UItem lbRow = studentHubItems.stream().filter(u -> u.id == 164).findFirst().orElse(null);
            org.telegram.ui.Components.UItem sylMissingRow = studentHubItems.stream().filter(u -> u.id == 167).findFirst().orElse(null);
            org.telegram.ui.Components.UItem infoRow = studentHubItems.stream().filter(u -> u.id == 165).findFirst().orElse(null);
            org.telegram.ui.Components.UItem histRow = studentHubItems.stream().filter(u -> u.id == 166).findFirst().orElse(null);
            assertNotNull(fullRow);
            assertNotNull(topicRow);
            assertNotNull(pyqRow);
            assertNotNull(lbRow);
            assertNotNull(sylMissingRow);
            assertNotNull(infoRow);
            assertNotNull(histRow);
            assertEquals("Full Mocks", fullRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_full_mocks, fullRow.iconResId);
            assertNull("Full Mocks must not show right-side count", fullRow.textValue);
            assertEquals("Topic-Wise", topicRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.filled_poll_multiple_24, topicRow.iconResId);
            assertNull("Topic-Wise must not show right-side count", topicRow.textValue);
            assertEquals("PYQ", pyqRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_pyq, pyqRow.iconResId);
            assertNull("PYQ must not show right-side count", pyqRow.textValue);
            assertEquals(org.telegram.messenger.R.drawable.filled_rating_crown, lbRow.iconResId);
            assertEquals("Syllabus", sylMissingRow.text.toString());
            assertEquals("Not uploaded yet", sylMissingRow.subtext.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_syllabus, sylMissingRow.iconResId);
            assertEquals("Exam Info", infoRow.text.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_info, infoRow.iconResId);
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_history, histRow.iconResId);
            for (org.telegram.ui.Components.UItem u : studentHubItems) {
                if (u.text != null) {
                    assertFalse("No bracket count in title: " + u.text, u.text.toString().contains("(0)"));
                }
                if (u.subtext != null) {
                    assertFalse("No '0 tests' in subtitle: " + u.subtext, u.subtext.toString().contains("0 tests"));
                }
            }
        } finally {
            testsFrag.onFragmentDestroy();
        }

        // Hub with syllabus PDF: Syllabus lives inside Card 3 (Syllabus -> Exam Info -> Result History) and NOT in top-right menu
        org.telegram.ui.eve.exams.EveExamModels.ExamSummary syllabusExam =
                new org.telegram.ui.eve.exams.EveExamModels.ExamSummary(
                        "leaf-syl", "RAS", 180, "State PSC", 150, "Test 1", "1/3",
                        "", "live", 0L, 1, "Mock 1", 0, false, "", "", -1,
                        "/api/exams/leaf-syl/syllabus?k=tg%3A101%3ABQAC_ras&v=1700000000000", "ras.pdf", null);
        org.telegram.ui.eve.exams.EveExamTestsFragment sylHub =
                new org.telegram.ui.eve.exams.EveExamTestsFragment(syllabusExam);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(sylHub, sylHub.createSimpleActionBar(context));
            assertNotNull(sylHub.createView(context));
            assertNull("Hub with syllabus must NOT show overflow menu (Syllabus lives in Card 3)",
                    sylHub.getSimpleActionBar().getMenu());
            java.lang.reflect.Method fillStudentItems = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredMethod(
                    "fillItems", java.util.ArrayList.class, org.telegram.ui.Components.UniversalAdapter.class);
            fillStudentItems.setAccessible(true);
            java.util.ArrayList<org.telegram.ui.Components.UItem> sylItems = new java.util.ArrayList<>();
            fillStudentItems.invoke(sylHub, sylItems, null);
            java.util.List<Integer> sylIds = new java.util.ArrayList<>();
            for (org.telegram.ui.Components.UItem u : sylItems) {
                if (u.id > 0) sylIds.add(u.id);
            }
            assertEquals(java.util.Arrays.asList(161, 162, 163, 164, 167, 165, 166), sylIds);
            org.telegram.ui.Components.UItem sylRow = sylItems.stream().filter(u -> u.id == 167).findFirst().orElse(null);
            assertNotNull(sylRow);
            assertEquals("Syllabus", sylRow.text.toString());
            assertEquals("Official exam syllabus PDF", sylRow.subtext.toString());
            assertEquals(org.telegram.messenger.R.drawable.eve_ic_fluent_syllabus, sylRow.iconResId);
        } finally {
            sylHub.onFragmentDestroy();
        }

        // Single-category mode: edge-to-edge white chat list (useSectionCards=false), Search kept, 3-dot overflow removed
        org.telegram.ui.eve.exams.EveExamTestsFragment fullCatFrag =
                new org.telegram.ui.eve.exams.EveExamTestsFragment(
                        studentExam, org.telegram.ui.eve.exams.EveExamTestsFragment.TEST_FILTER_FULL);
        try {
            java.lang.reflect.Field sabField = BaseFragment.class.getDeclaredField("simpleActionBar");
            sabField.setAccessible(true);
            sabField.set(fullCatFrag, fullCatFrag.createSimpleActionBar(context));
            assertFalse(fullCatFrag.isHubMode());
            assertNotNull(fullCatFrag.createView(context));
            assertEquals("Full Mocks", fullCatFrag.getSimpleActionBar().getTitle());
            assertEquals("RAS", fullCatFrag.getSimpleActionBar().getSubtitle());
            java.lang.reflect.Field chromeF = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField("chrome");
            chromeF.setAccessible(true);
            EveAdminUiChrome.Chrome catChrome = (EveAdminUiChrome.Chrome) chromeF.get(fullCatFrag);
            assertFalse("Category test list must render edge-to-edge without rounded inset section cards",
                    catChrome.listView.hasSections());
            assertTrue("Category test list rootView must use windowBackgroundWhite",
                    catChrome.rootView.getBackground() instanceof android.graphics.drawable.ColorDrawable
                            && ((android.graphics.drawable.ColorDrawable) catChrome.rootView.getBackground()).getColor()
                                    == androidx.core.graphics.ColorUtils.setAlphaComponent(
                                            Theme.getColor(Theme.key_windowBackgroundWhite), 255));
            java.lang.reflect.Method getCatListM = org.telegram.ui.eve.exams.EveExamTestsFragment.class
                    .getDeclaredMethod("getListViewForSimpleGlass");
            getCatListM.setAccessible(true);
            assertSame("Category mode getListViewForSimpleGlass must return listView",
                    catChrome.listView, getCatListM.invoke(fullCatFrag));
            java.lang.reflect.Field searchF = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField("searchItem");
            searchF.setAccessible(true);
            assertNotNull("Category mode must keep search action", searchF.get(fullCatFrag));
            assertNull("Category mode must NOT show redundant 3-dot overflow menu",
                    fullCatFrag.getSimpleActionBar().getMenu().getItem(2));

            java.lang.reflect.Field loadingF = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField("loading");
            loadingF.setAccessible(true);
            java.lang.reflect.Field errorF = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredField("errorMessage");
            errorF.setAccessible(true);
            java.lang.reflect.Method updateListM = org.telegram.ui.eve.exams.EveExamTestsFragment.class.getDeclaredMethod("updateList");
            updateListM.setAccessible(true);

            loadingF.setBoolean(fullCatFrag, true);
            errorF.set(fullCatFrag, "");
            updateListM.invoke(fullCatFrag);
            assertFalse("Empty state must stay hidden while loading", catChrome.isEmptyStateVisible());

            loadingF.setBoolean(fullCatFrag, false);
            errorF.set(fullCatFrag, "");
            updateListM.invoke(fullCatFrag);
            assertTrue("Empty category must show native duck StickerEmptyView", catChrome.isEmptyStateVisible());
            assertEquals("listView must hide when empty state is visible", View.GONE, catChrome.listView.getVisibility());
            java.lang.reflect.Field emptyViewF = EveAdminUiChrome.Chrome.class.getDeclaredField("emptyView");
            emptyViewF.setAccessible(true);
            org.telegram.ui.Components.StickerEmptyView emptyView =
                    (org.telegram.ui.Components.StickerEmptyView) emptyViewF.get(catChrome);
            assertNotNull("Native StickerEmptyView must be created", emptyView);
            assertEquals("No Full Mocks Yet", emptyView.title.getText().toString());
        } finally {
            fullCatFrag.onFragmentDestroy();
        }
    }
}
