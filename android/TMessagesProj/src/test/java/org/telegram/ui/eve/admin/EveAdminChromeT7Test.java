package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
                "org.telegram.ui.eve.admin.EveAdminModerationInboxFragment",
                "org.telegram.ui.eve.admin.EveAdminIncidentsBoardFragment",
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
            assertFalse("Cached admin profile must suppress full-screen shimmer loading", loadingField.getBoolean(activity));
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
}
