package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveUserProfile;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamRepository;
import org.telegram.ui.eve.exams.EveLeaderboardFragment;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Verifies Pack 2 Android UI, Model, Repository, and RBAC hardening across:
 * 1. Announcements & Quizzes (Unified Channel Header, 3 Tabs, Targeting, Pin Expiry, 500-char Quiz Explanation)
 * 2. Leaderboard Appearance & Student List View (Direct-Tap Preview, Show Rank Delta, Synthetic Preview, Opaque IDs)
 * 3. Admin Roles (2-Line Rows w/ Custom Titles, Snapshot Presets, Owner Toggle, Expiry & Suspend/Resume)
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
public class EvePack2HardeningTest {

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
    public void pack2Models_parseTargetingPinExpiryLeaderboardDeltaAndAdminSecurityFields() throws Exception {
        JSONArray pollArr = new JSONArray("[{"
                + "\"id\":\"p1\",\"question\":\"Q1?\",\"options\":[\"A\",\"B\"],"
                + "\"active\":true,\"totalVotes\":10,\"accuracyPercent\":70,"
                + "\"isQuiz\":true,\"correctOptionIndex\":0,\"explanation\":\"Detailed solution\","
                + "\"targetCategory\":\"Specific Exam\",\"targetExamId\":\"upsc-1\",\"isSilent\":true,\"roomMsgId\":42"
                + "}]");
        List<EveAdminModels.PollItem> polls = EveAdminModels.PollItem.parseList(pollArr);
        assertEquals(1, polls.size());
        assertEquals(70, polls.get(0).accuracyPercent);
        assertEquals("Specific Exam", polls.get(0).targetCategory);
        assertEquals("upsc-1", polls.get(0).targetExamId);
        assertTrue(polls.get(0).isSilent);
        assertEquals(42L, polls.get(0).roomMsgId);

        long futurePin = System.currentTimeMillis() + 600_000L;
        JSONArray bcArr = new JSONArray("[{"
                + "\"id\":\"b1\",\"title\":\"Notice\",\"message\":\"Body\",\"sentAt\":1000,"
                + "\"targetCategory\":\"Premium Only\",\"isSilent\":true,\"isPinned\":true,"
                + "\"pinnedUntil\":" + futurePin + ",\"roomMsgId\":99"
                + "}]");
        List<EveAdminModels.BroadcastItem> bcs = EveAdminModels.BroadcastItem.parseList(bcArr);
        assertEquals(1, bcs.size());
        assertEquals("Premium Only", bcs.get(0).targetCategory);
        assertTrue(bcs.get(0).isSilent);
        assertTrue(bcs.get(0).isPinned);
        assertEquals(futurePin, bcs.get(0).pinnedUntil);
        assertEquals(99L, bcs.get(0).roomMsgId);

        EveBackendClient.AppConfigResult cfg = EveBackendClient.AppConfigResult.fromJson(new JSONObject(
                "{\"maintenanceMode\":false,\"showLeaderboardRankDelta\":false}"));
        assertFalse(cfg.showLeaderboardRankDelta);

        JSONArray lbArr = new JSONArray("[{"
                + "\"userId\":\"pub_1234abcd\",\"publicId\":\"pub_1234abcd\","
                + "\"examId\":\"ex1\",\"examName\":\"Mock 1\",\"displayName\":\"Aarav Sharma\","
                + "\"score\":185.5,\"total\":200,\"accuracy\":92,\"timestamp\":1000,\"timeTakenSeconds\":900,\"rankDelta\":3"
                + "}]");
        List<EveExamModels.LeaderboardEntry> lbEntries = EveExamRepository.parseLeaderboardEntries(lbArr);
        assertEquals("pub_1234abcd", lbEntries.get(0).publicId);
        assertEquals(Integer.valueOf(3), lbEntries.get(0).rankDelta);

        EveExamModels.LeaderboardStats stats = EveExamRepository.parseLeaderboardStats(new JSONObject(
                "{\"participants\":50,\"topperScore\":195,\"averageScore\":140,\"myRank\":2,\"myScore\":185.5,"
                + "\"myRankDelta\":-1,\"nextRankScoreGap\":9.5,\"nextRankTargetRank\":1,\"nextRankScore\":195,"
                + "\"selfPublicId\":\"pub_1234abcd\"}"));
        assertNotNull(stats);
        assertEquals(Integer.valueOf(-1), stats.myRankDelta);
        assertEquals(9.5, stats.nextRankScoreGap, 0.01);
        assertEquals(Integer.valueOf(1), stats.nextRankTargetRank);
        assertEquals("pub_1234abcd", stats.selfPublicId);

        JSONArray adminArr = new JSONArray("[{"
                + "\"email\":\"mod@eve.app\",\"name\":\"Mod User\",\"isOwner\":false,"
                + "\"customTitle\":\"Content Manager\",\"rights\":[\"manage_exams\"],"
                + "\"expiresAt\":" + (System.currentTimeMillis() + 86_400_000L) + ","
                + "\"isSuspended\":true,\"isExpired\":false"
                + "}]");
        List<EveAdminModels.AdminMemberItem> admins = EveAdminModels.AdminMemberItem.parseList(adminArr);
        assertEquals("Content Manager", admins.get(0).customTitle);
        assertTrue(admins.get(0).isSuspended);
        assertTrue(admins.get(0).isInactive());
    }

    @Test
    public void pack2Modules_verifyAnnouncementsPollCapLeaderboardThemeAndRolesUi() throws Exception {
        Field expCap = EveAdminPollCreateFragment.class.getDeclaredField("MAX_EXPLANATION_LEN");
        expCap.setAccessible(true);
        assertEquals(500, expCap.getInt(null));

        Context ctx = ApplicationProvider.getApplicationContext();

        // Admin Leaderboard Appearance: no duplicate ID_SLOT_* fields, includes Live Preview + Show Rank Delta
        boolean hasSlotRowField = false;
        for (Field f : EveAdminLeaderboardThemeFragment.class.getDeclaredFields()) {
            if (f.getName().startsWith("ID_SLOT_")) {
                hasSlotRowField = true;
            }
        }
        assertFalse("Duplicate ID_SLOT_* rows must be removed", hasSlotRowField);

        EveAdminLeaderboardThemeFragment themeFrag = new EveAdminLeaderboardThemeFragment();
        themeFrag.createSimpleActionBar(ctx);
        themeFrag.createView(ctx);
        Method fillTheme = EveAdminLeaderboardThemeFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillTheme.setAccessible(true);
        ArrayList<UItem> themeItems = new ArrayList<>();
        fillTheme.invoke(themeFrag, themeItems, null);
        assertTrue(themeItems.stream().anyMatch(u -> u.id == 215)); // Live Preview
        assertTrue(themeItems.stream().anyMatch(u -> u.id == 216)); // Show Rank Delta
        themeFrag.onFragmentDestroy();

        // Synthetic Live Preview on student EveLeaderboardFragment renders from Rank #1 without PII
        EveLeaderboardFragment preview = EveLeaderboardFragment.createSyntheticPreview(
                EveExamModels.LeaderboardTheme.EMPTY, true, "Mock Preview");
        preview.createSimpleActionBar(ctx);
        preview.createView(ctx);
        Method fillLb = EveLeaderboardFragment.class.getDeclaredMethod("fillItems", ArrayList.class, UniversalAdapter.class);
        fillLb.setAccessible(true);
        ArrayList<UItem> lbItems = new ArrayList<>();
        fillLb.invoke(preview, lbItems, null);
        assertTrue(lbItems.stream().anyMatch(u -> u.id == 1000)); // Starts directly at Rank #1 (BASE_ENTRY_ID + 0)
        assertFalse(lbItems.stream().anyMatch(u -> u.id == 175)); // Mid-screen Period Tabs removed in Pack 11 (top-right filter menu)
        preview.onFragmentDestroy();

        // Admin Roles: 2-line row uses actual customTitle badge + suspended badge
        EveAdminRolesFragment rolesFrag = new EveAdminRolesFragment();
        Method buildRow = EveAdminRolesFragment.class.getDeclaredMethod("buildAdminRow", int.class, EveAdminModels.AdminMemberItem.class);
        buildRow.setAccessible(true);
        EveAdminModels.AdminMemberItem customAdmin = new EveAdminModels.AdminMemberItem(
                "cm@eve.app", "Riya", 1000L, "Owner", 1000L, false, "Community Manager",
                Collections.singleton(EveAdminModels.RIGHT_SEND_BROADCASTS), 0L, false, false);
        UItem cmRow = (UItem) buildRow.invoke(rolesFrag, 0, customAdmin);
        EveAdminUiChrome.AvatarRowCell.Payload cmPayload = (EveAdminUiChrome.AvatarRowCell.Payload) cmRow.object2;
        assertEquals("Community Manager", cmPayload.badge);
        assertFalse(cmPayload.subtitle.toString().contains("\n"));

        EveAdminModels.AdminMemberItem suspAdmin = new EveAdminModels.AdminMemberItem(
                "susp@eve.app", "Arjun", 1000L, "Owner", 1000L, false, "Moderator",
                Collections.emptySet(), 0L, true, false);
        UItem suspRow = (UItem) buildRow.invoke(rolesFrag, 1, suspAdmin);
        EveAdminUiChrome.AvatarRowCell.Payload suspPayload = (EveAdminUiChrome.AvatarRowCell.Payload) suspRow.object2;
        assertEquals("Suspended", suspPayload.badge);

        // Snapshot Role Presets on EveAdminRoleEditFragment
        EveAdminRoleEditFragment roleEdit = new EveAdminRoleEditFragment("new@eve.app", null);
        roleEdit.createSimpleActionBar(ctx);
        roleEdit.createView(ctx);
        Method applyPreset = EveAdminRoleEditFragment.class.getDeclaredMethod(
                "applyPresetSnapshot", String.class, String.class, String[].class);
        applyPreset.setAccessible(true);
        applyPreset.invoke(roleEdit, "community_manager", "Community Manager",
                new String[]{ EveAdminModels.RIGHT_SEND_BROADCASTS, EveAdminModels.RIGHT_MODERATE_FEEDBACK });
        Field selField = EveAdminRoleEditFragment.class.getDeclaredField("selectedRights");
        selField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> rightsAfter = (Set<String>) selField.get(roleEdit);
        assertTrue(rightsAfter.contains(EveAdminModels.RIGHT_SEND_BROADCASTS));
        assertTrue(rightsAfter.contains(EveAdminModels.RIGHT_MODERATE_FEEDBACK));
        assertFalse(rightsAfter.contains(EveAdminModels.RIGHT_MANAGE_PREMIUM));
        roleEdit.onFragmentDestroy();
    }
}
