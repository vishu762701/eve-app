package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.telegram.ui.eve.exams.EveExamModels;
import org.telegram.ui.eve.exams.EveExamTestsFragment;
import org.telegram.ui.eve.exams.EveSubExamsFragment;

import java.lang.reflect.Field;
import java.util.List;

/**
 * JVM unit tests covering the 5-phase fixes:
 * (1) Bulk DP animation playback descriptors,
 * (2) Big standalone emoji detection & sticker metadata model,
 * (3) Exam autoGenCount parsing/clamping,
 * (4) Removal of SUB_ANNOUNCEMENTS from exam overflow menus.
 */
@RunWith(JUnit4.class)
public class EveFivePhaseFixesTest {

    @Test
    public void bulkDpPlaybackMode_roundTripsAllModesAndEnforcesLengthCap() {
        String baseEmoji = EveAnimatedEmojiHelper.encodeAnimatedAvatarDescriptor(
                5368324170671202286L, new int[] { 0xFF112233, 0xFF445566 });
        assertFalse(baseEmoji.contains("|"));

        String once = EveAnimatedEmojiHelper.withAvatarPlaybackMode(baseEmoji, EveAnimatedEmojiHelper.PLAYBACK_ONCE);
        assertTrue(once.endsWith("|1x"));
        assertEquals(1, EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(once).getRepeatCount());

        String twice = EveAnimatedEmojiHelper.withAvatarPlaybackMode(once, EveAnimatedEmojiHelper.PLAYBACK_TWICE);
        assertTrue(twice.endsWith("|2x"));
        assertEquals(2, EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(twice).getRepeatCount());

        String thrice = EveAnimatedEmojiHelper.withAvatarPlaybackMode(twice, EveAnimatedEmojiHelper.PLAYBACK_THRICE);
        assertTrue(thrice.endsWith("|3x"));
        assertEquals(3, EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(thrice).getRepeatCount());

        String off = EveAnimatedEmojiHelper.withAvatarPlaybackMode(thrice, EveAnimatedEmojiHelper.PLAYBACK_OFF);
        assertTrue(off.endsWith("|off"));
        assertFalse(EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(off).isAnimationEnabled());
        assertEquals(0, EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(off).getRepeatCount());

        String backToLoop = EveAnimatedEmojiHelper.withAvatarPlaybackMode(off, EveAnimatedEmojiHelper.PLAYBACK_LOOP);
        assertFalse(backToLoop.contains("|"));
        assertEquals(-1, EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(backToLoop).getRepeatCount());

        String stickerBase = EveAnimatedEmojiHelper.encodeAnimatedStickerAvatarDescriptor(
                123456789012345678L, -987654321098765432L, 555666777888999000L,
                new int[] { 0xFFAA00BB, 0xFFCC11DD, 0xFFEE22FF, 0xFF113355 },
                EveAnimatedEmojiHelper.PLAYBACK_THRICE);
        assertTrue(stickerBase.length() <= 128);
        EveAnimatedEmojiHelper.AnimatedAvatarSpec stSpec = EveAnimatedEmojiHelper.parseAnimatedAvatarDescriptor(stickerBase);
        assertNotNull(stSpec);
        assertTrue(stSpec.isSticker);
        assertEquals(3, stSpec.getRepeatCount());
    }

    @Test
    public void bigEmojiDetection_countsOneToThreeStandaloneAndRejectsTextOrFourPlus() {
        assertEquals(1, EveAnimatedEmojiHelper.countStandaloneEmojis("\uD83D\uDD25"));
        assertEquals(1, EveAnimatedEmojiHelper.countStandaloneEmojis("[tg_emoji:5368324170671202286:\uD83D\uDD25]"));
        assertEquals(2, EveAnimatedEmojiHelper.countStandaloneEmojis("\uD83D\uDD25 \u2764\uFE0F"));
        assertEquals(3, EveAnimatedEmojiHelper.countStandaloneEmojis("[tg_emoji:1:\uD83D\uDD25]\uD83C\uDF89[tg_emoji:2:\u2764\uFE0F]"));
        assertEquals(1, EveAnimatedEmojiHelper.countStandaloneEmojis("\uD83C\uDDEE\uD83C\uDDF3"));
        assertEquals(1, EveAnimatedEmojiHelper.countStandaloneEmojis("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"));
        assertEquals(1, EveAnimatedEmojiHelper.countStandaloneEmojis("1\uFE0F\u20E3"));

        assertEquals(0, EveAnimatedEmojiHelper.countStandaloneEmojis(""));
        assertEquals(0, EveAnimatedEmojiHelper.countStandaloneEmojis("   "));
        assertEquals(0, EveAnimatedEmojiHelper.countStandaloneEmojis("Hello \uD83D\uDD25"));
        assertEquals(0, EveAnimatedEmojiHelper.countStandaloneEmojis("1"));
        assertEquals(0, EveAnimatedEmojiHelper.countStandaloneEmojis("\uD83D\uDD25\n\uD83C\uDF89"));
        assertEquals(0, EveAnimatedEmojiHelper.countStandaloneEmojis("\uD83D\uDD25\uD83C\uDF89\u2764\uFE0F\uD83D\uDE80"));
    }

    @Test
    public void autoGenCount_parsesClampsAndUpdatesExamModels() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject().put("id", "e1").put("examName", "UPSC").put("autoGenCount", 3));
        arr.put(new JSONObject().put("id", "e2").put("examName", "SSC").put("autoGenCount", 25));
        arr.put(new JSONObject().put("id", "e3").put("examName", "CDS").put("autoGenCount", 0));

        List<EveAdminModels.AdminExamItem> parsed = EveAdminExamModels.parseExamList(arr);
        assertEquals(3, parsed.size());
        assertEquals(3, parsed.get(0).autoGenCount);
        assertEquals(10, parsed.get(1).autoGenCount);
        assertEquals(1, parsed.get(2).autoGenCount);

        EveAdminModels.AdminExamItem updated = parsed.get(0).withAutoGenCount(6);
        assertEquals(6, updated.autoGenCount);

        EveExamModels.ExamSummary summary = new EveExamModels.ExamSummary(
                "e1", "UPSC", 60, "UPSC", 50, "Test 1", "1/3", "", "live", 0L, 1, "Test 1", 0,
                false, "", "", -1, "", "", null, 4);
        assertEquals(4, summary.autoGenCount);

        EveExamModels.BroadcastItem stickerPost = new EveExamModels.BroadcastItem(
                "b1", "", "", "general", 1000L, "111", "222", 2, "\uD83C\uDF89", "",
                "333", "444", "application/x-tgsticker");
        assertTrue(stickerPost.hasSticker());
        assertEquals("333", stickerPost.stickerSetId);
        assertEquals("444", stickerPost.stickerSetAccessHash);
        assertEquals("application/x-tgsticker", stickerPost.stickerMimeType);
    }

    @Test
    public void subAnnouncements_removedFromExamOverflowMenus() {
        assertNoSubAnnouncementsField(EveSubExamsFragment.class);
        assertNoSubAnnouncementsField(EveExamTestsFragment.class);
    }

    private static void assertNoSubAnnouncementsField(Class<?> cls) {
        for (Field f : cls.getDeclaredFields()) {
            assertFalse("SUB_ANNOUNCEMENTS must be removed from " + cls.getSimpleName(),
                    "SUB_ANNOUNCEMENTS".equals(f.getName()));
        }
    }
}
