package org.telegram.ui.eve.rooms;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.ArrayList;

/**
 * Unit tests for Mission 3 Phase A: EVE Virtual Peer Registry, Message Mapper, and Transport routing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveVirtualRoomsPhaseATest {

    @Test
    public void virtualPeerRegistry_isolatesVirtualIdsFromRealTelegramPeers() {
        assertTrue(EveVirtualPeerRegistry.isVirtualChatId(EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID));
        assertTrue(EveVirtualPeerRegistry.isVirtualDialogId(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID));
        assertEquals("announcements", EveVirtualPeerRegistry.resolveRoomIdForDialog(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID));
        assertEquals(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, EveVirtualPeerRegistry.resolveDialogIdForRoom("announcements"));

        // Real Telegram IDs remain 100% untouched
        assertFalse(EveVirtualPeerRegistry.isVirtualChatId(123456789L));
        assertFalse(EveVirtualPeerRegistry.isVirtualDialogId(123456789L));
        assertFalse(EveVirtualPeerRegistry.isVirtualDialogId(-1001234567890L));
        assertEquals("", EveVirtualPeerRegistry.resolveRoomIdForDialog(-1001234567890L));
    }

    @Test
    public void virtualChannel_grantsAdminRightsOnlyToAdminAndReadOnlyToStudents() {
        TLRPC.TL_channel studentChannel = EveVirtualPeerRegistry.buildVirtualChannel(
                EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID, "EVE Updates", false);
        assertTrue(studentChannel.broadcast);
        assertFalse(studentChannel.megagroup);
        assertFalse(studentChannel.creator);
        assertNull(studentChannel.admin_rights);
        assertEquals("EVE Updates", studentChannel.title);

        TLRPC.TL_channel adminChannel = EveVirtualPeerRegistry.buildVirtualChannel(
                EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID, "EVE Updates", true);
        assertTrue(adminChannel.broadcast);
        assertFalse(adminChannel.megagroup);
        assertTrue(adminChannel.creator);
        assertNotNull(adminChannel.admin_rights);
        assertTrue(adminChannel.admin_rights.post_messages);
        assertTrue(adminChannel.admin_rights.edit_messages);
        assertTrue(adminChannel.admin_rights.delete_messages);
        assertTrue(adminChannel.admin_rights.pin_messages);

        TLRPC.TL_channelFull full = EveVirtualPeerRegistry.buildVirtualChannelFull(
                EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID, "Official updates", 42);
        assertEquals(42, full.pinned_msg_id);
        assertTrue(full.available_reactions instanceof TLRPC.TL_chatReactionsAll);
    }

    @Test
    public void virtualChatArgs_targetsVirtualAnnouncementsChannel() {
        EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                false, "", 1, "live", "EVE Official",
                "/api/announcement-channel/avatar?k=channel-avatars/a.png",
                "@eve_chan", "@eve_sup", "auto", "", "");
        Bundle args = EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg);
        assertEquals(EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID, args.getLong("chat_id"));
        assertTrue(args.getBoolean("eve_announcements_override"));
        assertEquals("announcements", args.getString("eve_virtual_room_id"));
        assertEquals("EVE Official", args.getString("eve_channel_name"));
    }

    @Test
    public void messageMapper_mapsTextCustomEmojiReplyReactionsPollSilentAndScheduled() throws Exception {
        JSONObject msgJson = new JSONObject()
                .put("id", 77)
                .put("text", "Hello [tg_emoji:5368324170671202286:🔥]!")
                .put("entities", new JSONArray().put(new JSONObject()
                        .put("type", "bold")
                        .put("offset", 0)
                        .put("length", 5)))
                .put("replyToMsgId", 12)
                .put("viewsCount", 345)
                .put("isSilent", true)
                .put("status", "scheduled")
                .put("editedAt", 1700000500000L)
                .put("createdAt", 1700000000000L)
                .put("reactions", new JSONObject()
                        .put("counts", new JSONObject().put("🔥", 4).put("👍", 2))
                        .put("myReactions", new JSONArray().put("🔥")))
                .put("mediaType", "poll")
                .put("poll", new JSONObject()
                        .put("question", "Capital of India?")
                        .put("options", new JSONArray().put("New Delhi").put("Mumbai"))
                        .put("isQuiz", true)
                        .put("anonymous", true)
                        .put("multipleChoice", false)
                        .put("closed", false)
                        .put("totalVotes", 10)
                        .put("optionCounts", new JSONArray().put(8).put(2))
                        .put("myVote", 0)
                        .put("correctOptionIndex", 0)
                        .put("explanation", "New Delhi is the capital."));

        TLRPC.TL_message tl = EveVirtualMessageMapper.mapJsonToTLMessage(
                EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, msgJson, null);

        assertEquals(77, tl.id);
        assertEquals(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, tl.dialog_id);
        assertTrue(tl.post);
        assertTrue(tl.silent);
        assertTrue(tl.from_scheduled);
        assertEquals(345, tl.views);
        assertTrue(tl.edit_date > 0);
        assertEquals("Hello 🔥!", tl.message);
        assertEquals(2, tl.entities.size());
        assertTrue(tl.entities.get(0) instanceof TLRPC.TL_messageEntityCustomEmoji);
        assertEquals(5368324170671202286L, ((TLRPC.TL_messageEntityCustomEmoji) tl.entities.get(0)).document_id);
        assertTrue(tl.entities.get(1) instanceof TLRPC.TL_messageEntityBold);
        assertNotNull(tl.reply_to);
        assertEquals(12, tl.reply_to.reply_to_msg_id);
        assertNotNull(tl.reactions);
        assertEquals(2, tl.reactions.results.size());
        assertTrue(tl.media instanceof TLRPC.TL_messageMediaPoll);
        TLRPC.TL_messageMediaPoll mp = (TLRPC.TL_messageMediaPoll) tl.media;
        assertTrue(mp.poll.quiz);
        assertEquals("Capital of India?", mp.poll.question.text);
        assertEquals(2, mp.poll.answers.size());
        assertEquals("New Delhi is the capital.", mp.results.solution);

        // Verify custom emoji markup roundtrip
        ArrayList<TLRPC.MessageEntity> onlyCustom = new ArrayList<>();
        onlyCustom.add(tl.entities.get(0));
        assertEquals("Hello [tg_emoji:5368324170671202286:🔥]!",
                EveVirtualMessageMapper.encodeCustomEmojiMarkup(tl.message, onlyCustom));
    }

    @Test
    public void messageMapper_mapsMediaAndWebpageTypesAndTransportSingletonExists() throws Exception {
        JSONObject photoJson = new JSONObject()
                .put("id", 81)
                .put("text", "Timetable")
                .put("mediaType", "photo")
                .put("mediaUrl", "/api/rooms/announcements/media?k=room-media/announcements/a.png")
                .put("mediaMeta", new JSONObject().put("width", 1200).put("height", 800))
                .put("createdAt", 1700000000000L);
        TLRPC.TL_message photoMsg = EveVirtualMessageMapper.mapJsonToTLMessage(
                EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, photoJson, "/tmp/a.png");
        assertTrue(photoMsg.media instanceof TLRPC.TL_messageMediaPhoto);
        assertEquals("/tmp/a.png", photoMsg.attachPath);

        JSONObject webJson = new JSONObject()
                .put("id", 82)
                .put("text", "https://eve.app")
                .put("mediaType", "webpage")
                .put("mediaUrl", "https://eve.app")
                .put("mediaMeta", new JSONObject().put("webpageTitle", "EVE App").put("webpageDescription", "Free Mock Tests"))
                .put("createdAt", 1700000000000L);
        TLRPC.TL_message webMsg = EveVirtualMessageMapper.mapJsonToTLMessage(
                EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, webJson, null);
        assertTrue(webMsg.media instanceof TLRPC.TL_messageMediaWebPage);
        assertEquals("EVE App", webMsg.media.webpage.title);

        assertNotNull(EveVirtualChatTransport.getInstance());
    }
}
