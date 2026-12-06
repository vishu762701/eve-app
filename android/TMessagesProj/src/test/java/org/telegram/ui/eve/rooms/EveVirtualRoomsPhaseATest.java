package org.telegram.ui.eve.rooms;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.widget.FrameLayout;

import androidx.core.util.Consumer;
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
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveUserProfile;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unit tests for Mission 3 Phase A & Mission 4 Phase 1A: EVE Virtual Peer Registry, Message Mapper,
 * pinnedInfoDidLoad HashMap arg type, and virtual Announcements ChatActivity launch path.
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
public class EveVirtualRoomsPhaseATest {

    @After
    public void tearDown() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Before
    public void setUpAppContext() {
        Context appContext = ApplicationProvider.getApplicationContext();
        ApplicationLoader.applicationContext = appContext;
        ApplicationLoader.applicationHandler = new Handler(Looper.getMainLooper());
        if (ApplicationLoader.applicationLoaderInstance == null) {
            ApplicationLoader.applicationLoaderInstance = new ApplicationLoader() {
                @Override protected String onGetApplicationId() { return "com.eve.app"; }
                @Override protected ILocationServiceProvider onCreateLocationServiceProvider() {
                    return new ILocationServiceProvider() {
                        @Override public void init(Context context) {}
                        @Override public ILocationRequest onCreateLocationRequest() {
                            return new ILocationRequest() {
                                @Override public void setPriority(int priority) {}
                                @Override public void setInterval(long interval) {}
                                @Override public void setFastestInterval(long interval) {}
                            };
                        }
                        @Override public IMapApiClient onCreateLocationServicesAPI(Context c, IAPIConnectionCallbacks a, IAPIOnConnectionFailedListener b) {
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

        // Phase 1A null-safety: minimal empty message JSON produces all non-null required TLRPC fields
        TLRPC.TL_message minimal = EveVirtualMessageMapper.mapJsonToTLMessage(
                EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, new JSONObject().put("id", 90), null);
        assertNotNull(minimal.peer_id);
        assertNotNull(minimal.from_id);
        assertNotNull(minimal.media);
        assertNotNull(minimal.entities);
        assertTrue(minimal.date > 0);
        assertEquals(90, minimal.id);

        assertNotNull(EveVirtualChatTransport.getInstance());
    }

    @Test
    public void virtualAnnouncementsLaunch_pinnedInfoUsesHashMapAndChatActivityOnCreateSucceeds() throws Exception {
        EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                false, "", 1, "live", "EVE Announcements", "", "", "", "auto", "", "");
        EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, cfg.announcementChannelName, null, 0);
        Bundle args = EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg);
        ChatActivity chatActivity = new ChatActivity(args);
        assertTrue("Virtual ChatActivity onFragmentCreate must return true", chatActivity.onFragmentCreate());
        chatActivity.onFragmentDestroy();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        // Assert pinnedInfoDidLoad posts HashMap<Integer, MessageObject> at args[2], NEVER SparseArray
        AtomicBoolean received = new AtomicBoolean(false);
        AtomicReference<Object> mapArgRef = new AtomicReference<>();
        AtomicReference<Integer> messagesModeRef = new AtomicReference<>();
        NotificationCenter.NotificationCenterDelegate delegate = (id, account, nArgs) -> {
            if (id == NotificationCenter.pinnedInfoDidLoad && ((Long) nArgs[0]) == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID) {
                received.set(true);
                mapArgRef.set(nArgs[2]);
            } else if (id == NotificationCenter.messagesDidLoad && ((Long) nArgs[0]) == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID) {
                messagesModeRef.set((Integer) nArgs[14]);
            }
        };
        NotificationCenter.getInstance(0).addObserver(delegate, NotificationCenter.pinnedInfoDidLoad);
        NotificationCenter.getInstance(0).addObserver(delegate, NotificationCenter.messagesDidLoad);
        try {
            EveVirtualChatTransport transport = EveVirtualChatTransport.getInstance();
            Method stateFor = EveVirtualChatTransport.class.getDeclaredMethod("stateFor", long.class);
            stateFor.setAccessible(true);
            Object state = stateFor.invoke(transport, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID);
            Class<?> stateCls = state.getClass();
            Method syncPinned = EveVirtualChatTransport.class.getDeclaredMethod(
                    "syncPinnedInfoToUi", int.class, long.class, stateCls, JSONObject.class);
            syncPinned.setAccessible(true);
            JSONObject pinnedPayload = new JSONObject()
                    .put("pinnedMsgId", 5)
                    .put("pinnedMessage", new JSONObject().put("id", 5).put("text", "Pinned notice").put("createdAt", 1700000000000L));
            syncPinned.invoke(transport, 0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, state, pinnedPayload);
            assertTrue(received.get());
            assertTrue("args[2] must be HashMap to match ChatActivity cast", mapArgRef.get() instanceof HashMap);

            // Non-admin MODE_SCHEDULED returns empty messagesDidLoad with MODE_SCHEDULED cleanly
            transport.loadMessages(0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, 1, 0, 1, 2, 0, ChatActivity.MODE_SCHEDULED);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(Integer.valueOf(ChatActivity.MODE_SCHEDULED), messagesModeRef.get());
        } finally {
            NotificationCenter.getInstance(0).removeObserver(delegate, NotificationCenter.pinnedInfoDidLoad);
            NotificationCenter.getInstance(0).removeObserver(delegate, NotificationCenter.messagesDidLoad);
        }
    }

    @Test
    public void virtualAnnouncements_adminAndStudentOnCreateAndCustomEmojiPremiumBypass() throws Exception {
        Field cachedProfileField = EveAuthManager.class.getDeclaredField("cachedProfile");
        cachedProfileField.setAccessible(true);
        try {
            EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                    false, "", 1, "live", "EVE Announcements", "", "", "", "auto", "", "");

            // 1. Admin session: ChatActivity.onFragmentCreate succeeds & channel has admin_rights
            EveUserProfile adminProfile = new EveUserProfile(
                    "adm-1", "EVE0001", "Admin", "admin@eve.app", "", "google.com",
                    true, EveUserProfile.STATUS_ACTIVE, true, "admin", "General", "", 1L, 1L, 1L, true);
            cachedProfileField.set(EveAuthManager.getInstance(), adminProfile);
            assertTrue(EveAdminConfig.isAdminAvailable());
            assertTrue(EveVirtualPeerRegistry.isCurrentUserRoomAdmin());

            EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, cfg.announcementChannelName, null, 0);
            ChatActivity adminChat = new ChatActivity(EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg));
            assertTrue("Admin virtual ChatActivity onFragmentCreate must return true", adminChat.onFragmentCreate());
            adminChat.onFragmentDestroy();
            Shadows.shadowOf(Looper.getMainLooper()).idle();

            // 2. Student session: ChatActivity.onFragmentCreate succeeds with read-only peer
            EveUserProfile studentProfile = new EveUserProfile(
                    "stu-1", "EVE0002", "Student", "student@eve.app", "", "google.com",
                    true, EveUserProfile.STATUS_ACTIVE, false, "", "General", "", 1L, 1L, 1L, true);
            cachedProfileField.set(EveAuthManager.getInstance(), studentProfile);
            assertFalse(EveAdminConfig.isAdminAvailable());
            assertFalse(EveVirtualPeerRegistry.isCurrentUserRoomAdmin());

            EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, cfg.announcementChannelName, null, 0);
            ChatActivity studentChat = new ChatActivity(EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg));
            assertTrue("Student virtual ChatActivity onFragmentCreate must return true", studentChat.onFragmentCreate());
            studentChat.onFragmentDestroy();
            Shadows.shadowOf(Looper.getMainLooper()).idle();

            // 3. Client-side Telegram Premium popup/check is bypassed ONLY on EVE virtual dialog IDs
            UserConfig.getInstance(0).setCurrentUser(null);
            assertFalse(UserConfig.getInstance(0).isPremium());
            SpannableStringBuilder msg = new SpannableStringBuilder("Exam alert 🔥");
            msg.setSpan(new AnimatedEmojiSpan(5368324170671202286L, null), 11, 13, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

            final FrameLayout hostContainer = new FrameLayout(ApplicationLoader.applicationContext);
            BaseFragment hostFragment = new BaseFragment() {
                @Override
                public FrameLayout getLayoutContainer() {
                    return hostContainer;
                }
            };
            assertFalse("Virtual Announcements must NEVER trigger Telegram Premium check",
                    ChatActivityEnterView.checkPremiumAnimatedEmoji(
                            0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, hostFragment, hostContainer, msg));
            assertTrue("Real Telegram channel must keep native Premium check untouched",
                    ChatActivityEnterView.checkPremiumAnimatedEmoji(
                            0, -1001234567890L, hostFragment, hostContainer, msg));

            // 4. Custom emoji roundtrip produces TL_messageEntityCustomEmoji without 'abc' fallback replacement
            ArrayList<TLRPC.MessageEntity> sendEntities = new ArrayList<>();
            TLRPC.TL_messageEntityCustomEmoji ce = new TLRPC.TL_messageEntityCustomEmoji();
            ce.offset = 11;
            ce.length = 2;
            ce.document_id = 5368324170671202286L;
            sendEntities.add(ce);
            String encoded = EveVirtualMessageMapper.encodeCustomEmojiMarkup("Exam alert 🔥", sendEntities);
            assertEquals("Exam alert [tg_emoji:5368324170671202286:🔥]", encoded);
            assertFalse(encoded.contains("abc"));

            EveVirtualMessageMapper.DecodedTextResult decoded = EveVirtualMessageMapper.decodeTextAndEntities(encoded, null);
            assertEquals("Exam alert 🔥", decoded.text);
            assertEquals(1, decoded.entities.size());
            assertTrue(decoded.entities.get(0) instanceof TLRPC.TL_messageEntityCustomEmoji);
            assertEquals(5368324170671202286L, ((TLRPC.TL_messageEntityCustomEmoji) decoded.entities.get(0)).document_id);
        } finally {
            cachedProfileField.set(EveAuthManager.getInstance(), null);
        }
    }
}
