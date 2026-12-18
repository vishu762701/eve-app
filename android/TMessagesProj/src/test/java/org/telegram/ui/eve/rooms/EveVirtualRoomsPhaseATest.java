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
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminLeaderboardThemeTest;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
                EveAdminLeaderboardThemeTest.ShadowLocationController.class,
                EveVirtualRoomsPhaseATest.ShadowEveAdminConfig.class
        }
)
public class EveVirtualRoomsPhaseATest {

    @Implements(EveAdminConfig.class)
    public static class ShadowEveAdminConfig {
        static boolean adminOverride = false;

        @Implementation
        public static boolean isAdminAvailable() {
            return adminOverride;
        }
    }

    @After
    public void tearDown() throws Exception {
        ShadowEveAdminConfig.adminOverride = false;
        drainVirtualTransportIoExecutor();
        resetVirtualTransportAndCache();
    }

    private static void resetVirtualTransportAndCache() throws Exception {
        EveStorage.getInstance(0).clearAll();
        Field roomStatesField = EveVirtualChatTransport.class.getDeclaredField("roomStates");
        roomStatesField.setAccessible(true);
        java.util.Map<?, ?> roomStates = (java.util.Map<?, ?>) roomStatesField.get(EveVirtualChatTransport.getInstance());
        if (roomStates != null) {
            roomStates.clear();
        }
    }

    private static void drainVirtualTransportIoExecutor() throws Exception {
        Field ioExecutorField = EveVirtualChatTransport.class.getDeclaredField("ioExecutor");
        ioExecutorField.setAccessible(true);
        ExecutorService ioExecutor = (ExecutorService) ioExecutorField.get(EveVirtualChatTransport.getInstance());
        if (ioExecutor instanceof ThreadPoolExecutor) {
            ThreadPoolExecutor pool = (ThreadPoolExecutor) ioExecutor;
            long drainDeadline = System.currentTimeMillis() + 12_000L;
            while (pool.getActiveCount() > 0 && System.currentTimeMillis() < drainDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                Thread.sleep(10L);
            }
            assertEquals("Pending EveVirtualChatTransport ioExecutor tasks must drain", 0, pool.getActiveCount());
        }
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
                EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID, "EVE Updates [tg_emoji:5368324170671202286:🔥]", false);
        assertTrue(studentChannel.broadcast);
        assertFalse(studentChannel.megagroup);
        assertFalse(studentChannel.creator);
        assertNull(studentChannel.admin_rights);
        assertEquals("EVE Updates 🔥", studentChannel.title);
        assertFalse(studentChannel.title.contains("[tg_emoji:"));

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
        assertEquals(0, tl.views);
        assertEquals(0, tl.flags & TLRPC.MESSAGE_FLAG_HAS_VIEWS);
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
        drainVirtualTransportIoExecutor();

        CountDownLatch initialLoadLatch = new CountDownLatch(1);
        NotificationCenter.NotificationCenterDelegate initialLoadObserver = (id, account, nArgs) -> {
            if (id == NotificationCenter.messagesDidLoad
                    && ((Long) nArgs[0]) == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID
                    && Integer.valueOf(ChatActivity.MODE_DEFAULT).equals(nArgs[14])) {
                initialLoadLatch.countDown();
            }
        };
        NotificationCenter.getInstance(0).addObserver(initialLoadObserver, NotificationCenter.messagesDidLoad);
        try {
            ChatActivity chatActivity = new ChatActivity(args);
            assertTrue("Virtual ChatActivity onFragmentCreate must return true", chatActivity.onFragmentCreate());
            chatActivity.onFragmentDestroy();
            long loadDeadline = System.currentTimeMillis() + 5_000L;
            while (initialLoadLatch.getCount() > 0 && System.currentTimeMillis() < loadDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                initialLoadLatch.await(10L, TimeUnit.MILLISECONDS);
            }
            assertEquals("Initial onFragmentCreate async messagesDidLoad must complete", 0L, initialLoadLatch.getCount());
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        } finally {
            NotificationCenter.getInstance(0).removeObserver(initialLoadObserver, NotificationCenter.messagesDidLoad);
        }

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
        try {
            EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                    false, "", 1, "live", "EVE Announcements", "", "", "", "auto", "", "");

            // 1. Admin session: ChatActivity.onFragmentCreate succeeds & channel has admin_rights
            ShadowEveAdminConfig.adminOverride = true;
            assertTrue(EveAdminConfig.isAdminAvailable());
            assertTrue(EveVirtualPeerRegistry.isCurrentUserRoomAdmin());

            EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, cfg.announcementChannelName, null, 0);
            ChatActivity adminChat = new ChatActivity(EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg));
            assertTrue("Admin virtual ChatActivity onFragmentCreate must return true", adminChat.onFragmentCreate());
            adminChat.onFragmentDestroy();
            Shadows.shadowOf(Looper.getMainLooper()).idle();

            // 2. Student session: ChatActivity.onFragmentCreate succeeds with read-only peer
            ShadowEveAdminConfig.adminOverride = false;
            assertFalse(EveAdminConfig.isAdminAvailable());
            assertFalse(EveVirtualPeerRegistry.isCurrentUserRoomAdmin());

            EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, cfg.announcementChannelName, null, 0);
            ChatActivity studentChat = new ChatActivity(EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg));
            assertTrue("Student virtual ChatActivity onFragmentCreate must return true", studentChat.onFragmentCreate());
            studentChat.onFragmentDestroy();
            Shadows.shadowOf(Looper.getMainLooper()).idle();

            // 3. Client-side Telegram Premium popup/check is bypassed ONLY on EVE virtual dialog IDs
            TLRPC.TL_user nonPremiumUser = new TLRPC.TL_user();
            nonPremiumUser.id = 123456L;
            nonPremiumUser.premium = false;
            UserConfig.getInstance(0).setCurrentUser(nonPremiumUser);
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
            ShadowEveAdminConfig.adminOverride = false;
        }
    }

    @Test
    public void virtualAnnouncements_stickerFallbackAndAlignmentRules() throws Exception {
        // 1. Sticker with webp/tgs metadata resolves to valid sticker/animated sticker document (never 0 KB file)
        JSONObject webpStickerJson = new JSONObject()
                .put("id", 201)
                .put("mediaType", "sticker")
                .put("createdAt", 1700000100000L)
                .put("mediaMeta", new JSONObject()
                        .put("docId", "99887766")
                        .put("accessHash", "123456")
                        .put("dcId", 2)
                        .put("mimeType", "image/webp")
                        .put("size", 18432)
                        .put("w", 512)
                        .put("h", 512)
                        .put("emoji", "🎯")
                        .put("setId", "554433")
                        .put("setAccessHash", "778899"));
        MessageObject webpStickerObj = EveVirtualMessageMapper.mapJsonToMessageObject(
                0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, webpStickerJson, null);
        assertTrue(MessageObject.isStickerDocument(webpStickerObj.getDocument()));
        assertTrue(webpStickerObj.getDocument().size >= 18432);
        assertTrue("Sticker on virtual announcements must align RIGHT", webpStickerObj.isOutOwner());
        assertFalse(webpStickerObj.messageOwner.post);

        JSONObject tgsStickerJson = new JSONObject()
                .put("id", 202)
                .put("mediaType", "sticker")
                .put("createdAt", 1700000200000L)
                .put("mediaMeta", new JSONObject()
                        .put("docId", "99887767")
                        .put("mimeType", "application/x-tgsticker")
                        .put("emoji", "🔥"));
        MessageObject tgsStickerObj = EveVirtualMessageMapper.mapJsonToMessageObject(
                0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, tgsStickerJson, null);
        assertTrue(MessageObject.isAnimatedStickerDocument(tgsStickerObj.getDocument(), true));
        assertTrue(tgsStickerObj.getDocument().size > 0);
        assertTrue("Animated sticker on virtual announcements must align RIGHT", tgsStickerObj.isOutOwner());

        // 2. Emoji-only / custom-emoji-only message aligns RIGHT; normal text & photo align LEFT
        JSONObject emojiOnlyJson = new JSONObject()
                .put("id", 203)
                .put("text", "[tg_emoji:5368324170671202286:🔥]")
                .put("createdAt", 1700000300000L);
        MessageObject emojiOnlyObj = EveVirtualMessageMapper.mapJsonToMessageObject(
                0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, emojiOnlyJson, null);
        assertTrue("Emoji-only message on virtual announcements must align RIGHT", emojiOnlyObj.isOutOwner());
        assertFalse(emojiOnlyObj.messageOwner.post);

        JSONObject normalTextJson = new JSONObject()
                .put("id", 204)
                .put("text", "Exam schedule updated for December 6")
                .put("createdAt", 1700000400000L);
        MessageObject normalTextObj = EveVirtualMessageMapper.mapJsonToMessageObject(
                0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, normalTextJson, null);
        assertFalse("Normal text on virtual announcements must align LEFT", normalTextObj.isOutOwner());
        assertTrue(normalTextObj.messageOwner.post);
        assertEquals(0, normalTextObj.messageOwner.views);
        assertEquals(0, normalTextObj.messageOwner.flags & TLRPC.MESSAGE_FLAG_HAS_VIEWS);
    }

    @Test
    public void virtualAnnouncements_settingsDeleteId1AndClearRoomHistory() throws Exception {
        try {
            // 1. RoomDescriptor parses & updates settings cleanly
            JSONObject roomJson = new JSONObject()
                    .put("id", EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID)
                    .put("roomType", "channel")
                    .put("title", "EVE [tg_emoji:5368324170671202286:🔥] Alerts")
                    .put("settings", new JSONObject()
                            .put("hideDateHeaders", true)
                            .put("chatTheme", "💎")
                            .put("wallpaperUrl", "/api/rooms/announcements/media?key=wp.jpg"));
            EveVirtualPeerRegistry.RoomDescriptor parsed = EveVirtualPeerRegistry.RoomDescriptor.fromJson(roomJson);
            assertTrue(parsed.hideDateHeaders);
            assertEquals("💎", parsed.chatTheme);
            assertEquals("/api/rooms/announcements/media?key=wp.jpg", parsed.wallpaperUrl);

            ShadowEveAdminConfig.adminOverride = true;
            EveVirtualPeerRegistry.registerVirtualRoom(0, parsed);
            TLRPC.Chat channel = MessagesController.getInstance(0).getChat(EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID);
            assertNotNull(channel);
            assertFalse("Virtual channel title must never expose raw tg_emoji markup", channel.title.contains("[tg_emoji:"));
            assertTrue(channel.creator);
            assertNotNull(channel.admin_rights);
            assertTrue(channel.admin_rights.delete_messages);
            assertTrue(channel.admin_rights.edit_messages);
            assertTrue(channel.admin_rights.pin_messages);

            EveVirtualPeerRegistry.RoomDescriptor updated = EveVirtualPeerRegistry.updateCachedRoomSettings(
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID, false, "🌙", "");
            assertFalse(updated.hideDateHeaders);
            assertEquals("🌙", updated.chatTheme);
            assertEquals("", updated.wallpaperUrl);

            // 2. Message #1 on virtual Announcements MUST be deletable by Admin (no id != 1 lock)
            JSONObject msgOneJson = new JSONObject()
                    .put("id", 1)
                    .put("text", "First post #1")
                    .put("createdAt", 1700000000000L);
            MessageObject msgOne = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, msgOneJson, null);
            assertTrue("Admin must be able to delete message id=1 on virtual Announcements",
                    msgOne.canDeleteMessage(false, channel));
            assertTrue("Admin must be able to edit virtual Announcements message",
                    msgOne.canEditMessage(channel));

            // Non-admin student cannot delete or edit virtual Announcements messages
            ShadowEveAdminConfig.adminOverride = false;
            TLRPC.TL_channel studentChannel = EveVirtualPeerRegistry.buildVirtualChannel(
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID, updated, false);
            assertFalse("Student must NOT delete virtual Announcements messages",
                    msgOne.canDeleteMessage(false, studentChannel));
            assertFalse("Student must NOT edit virtual Announcements messages",
                    msgOne.canEditMessage(studentChannel));

            // 3. Optimistic clearRoomMessages emits historyCleared synchronously with Integer.MAX_VALUE
            AtomicBoolean clearedFired = new AtomicBoolean(false);
            NotificationCenter.NotificationCenterDelegate clearObs = (id, account, args) -> {
                if (id == NotificationCenter.historyCleared
                        && ((Long) args[0]) == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID
                        && ((Integer) args[1]) == Integer.MAX_VALUE) {
                    clearedFired.set(true);
                }
            };
            NotificationCenter.getInstance(0).addObserver(clearObs, NotificationCenter.historyCleared);
            try {
                EveVirtualChatTransport.getInstance().clearRoomMessages(0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertTrue("clearRoomMessages must immediately emit NotificationCenter.historyCleared", clearedFired.get());
            } finally {
                NotificationCenter.getInstance(0).removeObserver(clearObs, NotificationCenter.historyCleared);
            }
        } finally {
            ShadowEveAdminConfig.adminOverride = false;
        }
    }

    @Test
    public void virtualAnnouncements_cachedEmptyAndSingleMessageSettleWithoutSkeletons() throws Exception {
        EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                false, "", 1, "live", "EVE Announcements", "", "", "", "auto", "", "");
        EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, cfg.announcementChannelName, null, 0);

        Field endReachedField = ChatActivity.class.getDeclaredField("endReached");
        endReachedField.setAccessible(true);
        Field loadingField = ChatActivity.class.getDeclaredField("loading");
        loadingField.setAccessible(true);
        Field animateProgressField = ChatActivity.class.getDeclaredField("animateProgressViewTo");
        animateProgressField.setAccessible(true);
        Field messagesField = ChatActivity.class.getDeclaredField("messages");
        messagesField.setAccessible(true);
        Method isSkeletonVisible = ChatActivity.class.getDeclaredMethod("isSkeletonVisible");
        isSkeletonVisible.setAccessible(true);

        // 1. Cached empty room (0 messages) paints immediately with endReached[0] = true and loading = false
        JSONObject emptySnapshot = new JSONObject()
                .put("messages", new JSONArray())
                .put("hasMore", false)
                .put("latestSeq", 10);
        EveStorage.getInstance(0).saveKvCache("eve_room_hist_v1_announcements", emptySnapshot.toString(), false);

        ChatActivity emptyChat = new ChatActivity(EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg));
        assertTrue(emptyChat.onFragmentCreate());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Cached empty room must mark endReached[0]=true", ((boolean[]) endReachedField.get(emptyChat))[0]);
        assertFalse("Cached empty room must clear loading flag", loadingField.getBoolean(emptyChat));
        assertFalse("Cached empty room must hide progress/skeleton indicator", animateProgressField.getBoolean(emptyChat));
        assertFalse("Cached empty room must not show skeletons", (Boolean) isSkeletonVisible.invoke(emptyChat));
        assertTrue(((ArrayList<?>) messagesField.get(emptyChat)).isEmpty());
        emptyChat.onFragmentDestroy();
        drainVirtualTransportIoExecutor();
        resetVirtualTransportAndCache();

        // 2. Cached 1-message room paints immediately with endReached[0] = true (never stuck skeletons above 1 msg)
        JSONObject singleSnapshot = new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject()
                        .put("id", 42)
                        .put("text", "Single notice")
                        .put("createdAt", 1700000000000L)))
                .put("hasMore", false)
                .put("latestSeq", 11);
        EveStorage.getInstance(0).saveKvCache("eve_room_hist_v1_announcements", singleSnapshot.toString(), false);

        ChatActivity singleChat = new ChatActivity(EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg));
        assertTrue(singleChat.onFragmentCreate());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Cached 1-msg room must mark endReached[0]=true", ((boolean[]) endReachedField.get(singleChat))[0]);
        assertFalse("Cached 1-msg room must clear loading flag", loadingField.getBoolean(singleChat));
        assertFalse("Cached 1-msg room must hide progress/skeleton indicator", animateProgressField.getBoolean(singleChat));
        assertFalse("Cached 1-msg room must not show skeletons", (Boolean) isSkeletonVisible.invoke(singleChat));
        assertFalse(((ArrayList<?>) messagesField.get(singleChat)).isEmpty());
        singleChat.onFragmentDestroy();
    }

    @Test
    public void virtualAnnouncements_deltaSyncSilentWhenUnchangedAndUpdatesOnChange() throws Exception {
        EveVirtualChatTransport transport = EveVirtualChatTransport.getInstance();
        Method stateFor = EveVirtualChatTransport.class.getDeclaredMethod("stateFor", long.class);
        stateFor.setAccessible(true);
        Object state = stateFor.invoke(transport, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID);
        Class<?> stateCls = state.getClass();

        Method parseAndStore = EveVirtualChatTransport.class.getDeclaredMethod(
                "parseAndStorePage", int.class, long.class, stateCls, JSONObject.class, boolean.class);
        parseAndStore.setAccessible(true);
        JSONObject initialPage = new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject()
                        .put("id", 10)
                        .put("text", "Initial post")
                        .put("createdAt", 1700000000000L)))
                .put("hasMore", false)
                .put("latestSeq", 5);
        parseAndStore.invoke(transport, 0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, state, initialPage, false);

        AtomicBoolean anyNotification = new AtomicBoolean(false);
        AtomicBoolean newMsgFired = new AtomicBoolean(false);
        AtomicBoolean clearedFired = new AtomicBoolean(false);
        NotificationCenter.NotificationCenterDelegate obs = (id, account, args) -> {
            if (args != null && args.length > 0 && Long.valueOf(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID).equals(args[0])) {
                anyNotification.set(true);
                if (id == NotificationCenter.didReceiveNewMessages) {
                    newMsgFired.set(true);
                } else if (id == NotificationCenter.historyCleared) {
                    clearedFired.set(true);
                }
            }
        };
        int[] watched = {
                NotificationCenter.messagesDidLoad,
                NotificationCenter.didReceiveNewMessages,
                NotificationCenter.replaceMessagesObjects,
                NotificationCenter.historyCleared,
                NotificationCenter.pinnedInfoDidLoad
        };
        for (int nId : watched) {
            NotificationCenter.getInstance(0).addObserver(obs, nId);
        }
        try {
            // 1. No-op delta emits ZERO UI notifications
            JSONObject noopDelta = new JSONObject()
                    .put("events", new JSONArray())
                    .put("pinnedMsgId", 0)
                    .put("latestSeq", 5)
                    .put("nextAfterSeq", 5);
            boolean changed = transport.applyDeltaData(
                    0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, (EveVirtualChatTransport.RoomSessionState) state, noopDelta);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("Unchanged server state must not emit UI notifications", changed);
            assertFalse(anyNotification.get());

            // 2. message_created delta emits didReceiveNewMessages and updates SWR cache
            JSONObject createdDelta = new JSONObject()
                    .put("events", new JSONArray().put(new JSONObject()
                            .put("seq", 6)
                            .put("eventType", "message_created")
                            .put("msgId", 11)))
                    .put("messagesById", new JSONObject().put("11", new JSONObject()
                            .put("id", 11)
                            .put("text", "Delta post")
                            .put("createdAt", 1700000100000L)))
                    .put("pinnedMsgId", 0)
                    .put("latestSeq", 6)
                    .put("nextAfterSeq", 6);
            assertTrue(transport.applyDeltaData(
                    0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, (EveVirtualChatTransport.RoomSessionState) state, createdDelta));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(newMsgFired.get());
            JSONObject swrAfterCreate = new JSONObject(EveStorage.getInstance(0).loadKvCache("eve_room_hist_v1_announcements"));
            assertEquals(2, swrAfterCreate.getJSONArray("messages").length());
            assertEquals(6L, swrAfterCreate.getLong("latestSeq"));

            // 3. clear_history delta emits historyCleared and clears SWR cache messages
            JSONObject clearDelta = new JSONObject()
                    .put("events", new JSONArray().put(new JSONObject()
                            .put("seq", 7)
                            .put("eventType", "clear_history")
                            .put("msgId", 0)))
                    .put("pinnedMsgId", 0)
                    .put("latestSeq", 7)
                    .put("nextAfterSeq", 7);
            assertTrue(transport.applyDeltaData(
                    0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, (EveVirtualChatTransport.RoomSessionState) state, clearDelta));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(clearedFired.get());
            JSONObject swrAfterClear = new JSONObject(EveStorage.getInstance(0).loadKvCache("eve_room_hist_v1_announcements"));
            assertEquals(0, swrAfterClear.getJSONArray("messages").length());
        } finally {
            for (int nId : watched) {
                NotificationCenter.getInstance(0).removeObserver(obs, nId);
            }
        }
    }

    @Test
    public void virtualAnnouncements_studentHidesOutgoingReadTicksWhileKeepingRightAlignment() throws Exception {
        try {
            JSONObject emojiOnlyJson = new JSONObject()
                    .put("id", 301)
                    .put("text", "🎉")
                    .put("createdAt", 1700000500000L);
            MessageObject obj = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, emojiOnlyJson, null);
            assertTrue(obj.isOutOwner());

            // Student: right-aligned emoji/sticker hides ✓✓ checkmarks
            ShadowEveAdminConfig.adminOverride = false;
            assertTrue(EveVirtualMessageMapper.shouldHideOutgoingChecks(obj));
            assertEquals("Student must NOT show outgoing check ticks", 0,
                    org.telegram.ui.Cells.ChatMessageTransitionParams.createStatusDrawableParams(obj) & 3);

            // Admin: checkmarks remain enabled
            ShadowEveAdminConfig.adminOverride = true;
            assertFalse(EveVirtualMessageMapper.shouldHideOutgoingChecks(obj));
            assertEquals("Admin keeps outgoing check ticks", 3,
                    org.telegram.ui.Cells.ChatMessageTransitionParams.createStatusDrawableParams(obj) & 3);
        } finally {
            ShadowEveAdminConfig.adminOverride = false;
        }
    }

    @Test
    public void virtualAnnouncements_studentBottomBarFlagsAndShareArrowDisabled() throws Exception {
        ChatActivity chat = null;
        try {
            ShadowEveAdminConfig.adminOverride = false;
            EveBackendClient.AppConfigResult cfg = new EveBackendClient.AppConfigResult(
                    false, "", 1, "live", "EVE Announcements", "", "", "", "auto", "", "");
            EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, cfg.announcementChannelName, null, 0);

            JSONObject snapshot = new JSONObject()
                    .put("messages", new JSONArray().put(new JSONObject()
                            .put("id", 401)
                            .put("text", "Exam notice")
                            .put("createdAt", 1700000600000L)))
                    .put("hasMore", false)
                    .put("latestSeq", 20);
            EveStorage.getInstance(0).saveKvCache("eve_room_hist_v1_announcements", snapshot.toString(), false);

            chat = new ChatActivity(EveVirtualPeerRegistry.buildAnnouncementsVirtualChatArgs(cfg));
            assertTrue(chat.onFragmentCreate());
            Shadows.shadowOf(Looper.getMainLooper()).idle();

            // Student virtual channel flags trigger Telegram's native [Search] + [Mute/Unmute] channel bottom bar
            TLRPC.Chat currentChat = chat.getCurrentChat();
            assertNotNull(currentChat);
            assertTrue(org.telegram.messenger.ChatObject.isChannel(currentChat));
            assertFalse(currentChat.megagroup);
            assertFalse(org.telegram.messenger.ChatObject.isNotInChat(currentChat));
            assertFalse(org.telegram.messenger.ChatObject.canWriteToChat(currentChat));

            // Selective forward/share in Announcements:
            // - Normal text, photo, document/PDF, and poll messages allow side share & forward
            // - Stickers & emoji-only messages hide side share & block forward
            MessageObject virtualTextMsg = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0,
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                    new JSONObject().put("id", 402).put("text", "Hello boys 7:00 AM").put("createdAt", 1700000700000L),
                    null);
            assertTrue("Announcements text post allows side share arrow", virtualTextMsg.needDrawShareButton());
            assertTrue("Announcements text post allows forward", virtualTextMsg.canForwardMessage());
            assertFalse(EveVirtualUiHelper.isShareButtonBlocked(virtualTextMsg));
            assertFalse(EveVirtualUiHelper.isForwardBlockedForMessage(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, virtualTextMsg));

            MessageObject virtualPhotoMsg = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0,
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                    new JSONObject()
                            .put("id", 4021)
                            .put("text", "Schedule image")
                            .put("mediaType", "photo")
                            .put("mediaUrl", "https://example.com/pic.jpg")
                            .put("createdAt", 1700000701000L),
                    null);
            assertTrue("Announcements photo post allows side share arrow", virtualPhotoMsg.needDrawShareButton());
            assertTrue("Announcements photo post allows forward", virtualPhotoMsg.canForwardMessage());

            MessageObject virtualPdfMsg = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0,
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                    new JSONObject()
                            .put("id", 4022)
                            .put("text", "Syllabus PDF")
                            .put("mediaType", "file")
                            .put("mediaUrl", "https://example.com/syllabus.pdf")
                            .put("mediaMeta", new JSONObject().put("fileName", "syllabus.pdf").put("mimeType", "application/pdf"))
                            .put("createdAt", 1700000702000L),
                    null);
            assertTrue("Announcements PDF post allows side share arrow", virtualPdfMsg.needDrawShareButton());
            assertTrue("Announcements PDF post allows forward", virtualPdfMsg.canForwardMessage());

            MessageObject virtualEmojiOnlyMsg = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0,
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                    new JSONObject().put("id", 4023).put("text", "\uD83D\uDD25").put("createdAt", 1700000703000L),
                    null);
            assertFalse("Announcements emoji-only message hides side share arrow", virtualEmojiOnlyMsg.needDrawShareButton());
            assertFalse("Announcements emoji-only message blocks forward", virtualEmojiOnlyMsg.canForwardMessage());

            MessageObject virtualMultiEmojiMsg = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0,
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                    new JSONObject().put("id", 4024).put("text", "\uD83D\uDD25\uD83C\uDF89\uD83D\uDE80\uD83D\uDC4F").put("createdAt", 1700000704000L),
                    null);
            assertFalse("Announcements multi-emoji-only message hides side share arrow", virtualMultiEmojiMsg.needDrawShareButton());
            assertFalse("Announcements multi-emoji-only message blocks forward", virtualMultiEmojiMsg.canForwardMessage());

            MessageObject virtualStickerMsg = EveVirtualMessageMapper.mapJsonToMessageObject(
                    0,
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                    new JSONObject()
                            .put("id", 4025)
                            .put("mediaType", "sticker")
                            .put("mediaMeta", new JSONObject().put("docId", "123456789").put("mimeType", "application/x-tgsticker"))
                            .put("createdAt", 1700000705000L),
                    null);
            assertFalse("Announcements sticker hides side share arrow", virtualStickerMsg.needDrawShareButton());
            assertFalse("Announcements sticker blocks forward", virtualStickerMsg.canForwardMessage());

            ArrayList<MessageObject> fwdBatch = new ArrayList<>();
            fwdBatch.add(virtualTextMsg);
            assertTrue(EveVirtualChatTransport.hasVirtualSourceMessages(fwdBatch));
            assertTrue("Student Announcements lock mode enables Gift -> EVE Premium button", chat.isEveStudentAnnouncementsLock());
            assertTrue(EveVirtualUiHelper.shouldShowAnnouncementsGiftButton(
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, chat.isEveStudentAnnouncementsLock()));
            assertFalse(EveVirtualUiHelper.shouldShowAnnouncementsGiftButton(
                    EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, false));

            org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout channelButtons =
                    new org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout(
                            ApplicationProvider.getApplicationContext(),
                            null,
                            org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl.tabsPanelNoShadow(null),
                            new org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory(
                                    (org.telegram.utils.glass.source.GlassSource) null));
            channelButtons.showButton(
                    org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout.BUTTON_SEARCH,
                    true,
                    false);
            channelButtons.showButton(
                    org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout.BUTTON_GIFT,
                    EveVirtualUiHelper.shouldShowAnnouncementsGiftButton(
                            EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, chat.isEveStudentAnnouncementsLock()),
                    false);
            assertTrue("Student Announcements bottom bar must show Gift button",
                    channelButtons.isButtonVisible(org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout.BUTTON_GIFT));
            assertTrue("Student Announcements bottom bar keeps Search button",
                    channelButtons.isButtonVisible(org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout.BUTTON_SEARCH));
            AtomicBoolean giftClicked = new AtomicBoolean(false);
            channelButtons.setButtonOnClickListener(
                    org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout.BUTTON_GIFT,
                    v -> giftClicked.set(true));
            Field holdersField = org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout.class.getDeclaredField("buttonHolders");
            holdersField.setAccessible(true);
            Object[] holders = (Object[]) holdersField.get(channelButtons);
            Object giftHolder = holders[org.telegram.ui.Components.chat.layouts.ChatActivityChannelButtonsLayout.BUTTON_GIFT];
            assertNotNull("Gift button holder must be created", giftHolder);
            Field buttonField = giftHolder.getClass().getDeclaredField("button");
            buttonField.setAccessible(true);
            ((android.view.View) buttonField.get(giftHolder)).performClick();
            assertTrue("Gift button click must fire wired handler", giftClicked.get());

            TLRPC.TL_message realChannelTl = new TLRPC.TL_message();
            realChannelTl.id = 403;
            realChannelTl.dialog_id = -1001234567890L;
            realChannelTl.peer_id = new TLRPC.TL_peerChannel();
            realChannelTl.peer_id.channel_id = 1001234567890L;
            realChannelTl.from_id = new TLRPC.TL_peerChannel();
            realChannelTl.from_id.channel_id = 1001234567890L;
            realChannelTl.post = true;
            realChannelTl.message = "Real Telegram channel post";
            realChannelTl.media = new TLRPC.TL_messageMediaEmpty();
            MessageObject realMsg = new MessageObject(0, realChannelTl, false, false);
            assertTrue("Real Telegram channel post keeps native share arrow", realMsg.needDrawShareButton());
            assertTrue("Real Telegram channel post keeps forward", realMsg.canForwardMessage());

            // EveVirtualUiHelper.animateClearHistory runs finalizeClear synchronously when no RecyclerListView is attached
            AtomicBoolean clearFinalized = new AtomicBoolean(false);
            EveVirtualUiHelper.animateClearHistory(null, false, null, () -> clearFinalized.set(true));
            assertTrue(clearFinalized.get());
        } finally {
            if (chat != null) {
                try {
                    chat.onFragmentDestroy();
                } catch (Throwable ignored) {
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            ShadowEveAdminConfig.adminOverride = false;
        }
    }

    @Test
    public void virtualAnnouncements_sendAnimationDataAndMultiUserReactionsDiff() throws Exception {
        // 1. Optimistic sendMessage preserves wasJustSent + SendAnimationData so TextMessageEnterTransition triggers
        org.telegram.messenger.SendMessagesHelper.SendMessageParams params =
                org.telegram.messenger.SendMessagesHelper.SendMessageParams.of(
                        "Animated announcement",
                        EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                        null, null, null, false, null, null, null, true, 0, 0,
                        new MessageObject.SendAnimationData(), false);
        ArrayList<MessageObject> sentBatch = new ArrayList<>();
        NotificationCenter.NotificationCenterDelegate obs = (id, account, args) -> {
            if (id == NotificationCenter.didReceiveNewMessages
                    && Long.valueOf(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID).equals(args[0])) {
                @SuppressWarnings("unchecked")
                ArrayList<MessageObject> arr = (ArrayList<MessageObject>) args[1];
                sentBatch.addAll(arr);
            }
        };
        NotificationCenter.getInstance(0).addObserver(obs, NotificationCenter.didReceiveNewMessages);
        ShadowEveAdminConfig.adminOverride = true;
        try {
            EveVirtualChatTransport.getInstance().sendMessage(0, params);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(1, sentBatch.size());
            assertTrue(sentBatch.get(0).wasJustSent);
            assertNotNull(sentBatch.get(0).sendAnimationData);
            assertTrue("Optimistic virtual message must satisfy shouldAnimateSending()",
                    sentBatch.get(0).shouldAnimateSending());
        } finally {
            ShadowEveAdminConfig.adminOverride = false;
            NotificationCenter.getInstance(0).removeObserver(obs, NotificationCenter.didReceiveNewMessages);
        }

        // 2. Multi-user reaction diff detects User A's reaction (count 1, chosen=false) -> User B adds (count 2, chosen=true) -> User B removes (count 1, chosen=false)
        JSONObject baseMsg = new JSONObject().put("id", 501).put("text", "React test").put("createdAt", 1700000800000L);
        JSONObject userAReacted = new JSONObject(baseMsg.toString()).put("reactions", new JSONObject()
                .put("counts", new JSONObject().put("❤️", 1))
                .put("myReactions", new JSONArray()));
        JSONObject userBAdded = new JSONObject(baseMsg.toString()).put("reactions", new JSONObject()
                .put("counts", new JSONObject().put("❤️", 2))
                .put("myReactions", new JSONArray().put("❤️")));

        MessageObject m0 = EveVirtualMessageMapper.mapJsonToMessageObject(0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, baseMsg, null);
        MessageObject m1 = EveVirtualMessageMapper.mapJsonToMessageObject(0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, userAReacted, null);
        MessageObject m2 = EveVirtualMessageMapper.mapJsonToMessageObject(0, EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID, userBAdded, null);

        assertTrue("Incoming reaction from User A must mark reactionsChanged", EveVirtualMessageMapper.haveReactionsChanged(m0, m1));
        assertTrue("User B adding to User A's reaction must mark reactionsChanged", EveVirtualMessageMapper.haveReactionsChanged(m1, m2));
        assertFalse("Identical reactions must not mark reactionsChanged", EveVirtualMessageMapper.haveReactionsChanged(m2, m2));
        assertFalse(m1.messageOwner.reactions.results.get(0).chosen);
        assertEquals(1, m1.messageOwner.reactions.results.get(0).count);
        assertTrue(m2.messageOwner.reactions.results.get(0).chosen);
        assertEquals(2, m2.messageOwner.reactions.results.get(0).count);
    }

    @Test
    public void virtualAnnouncements_nonAdminReadOnlyEnforcedEverywhere() throws Exception {
        try {
            ShadowEveAdminConfig.adminOverride = false;
            JSONObject permissiveJson = new JSONObject()
                    .put("id", "announcements")
                    .put("roomType", "group")
                    .put("name", "Announcements")
                    .put("role", "member")
                    .put("canSend", true)
                    .put("canSendText", true)
                    .put("canSendMedia", true)
                    .put("canSendStickers", true)
                    .put("canSendPolls", true)
                    .put("canSendLinks", true);
            EveVirtualPeerRegistry.RoomDescriptor descriptor = EveVirtualPeerRegistry.RoomDescriptor.fromJson(permissiveJson);
            assertNotNull(descriptor);
            assertFalse("Announcements must never allow student canSend", descriptor.canSend);

            EveVirtualPeerRegistry.registerVirtualAnnouncementsChannel(0, "EVE Announcements", null, 0);
            TLRPC.Chat channel = MessagesController.getInstance(0).getChat(EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID);
            assertNotNull(channel);
            assertTrue(channel.broadcast);
            assertFalse(channel.megagroup);
            assertFalse(channel.creator);
            assertNull(channel.admin_rights);
            assertFalse(org.telegram.messenger.ChatObject.canWriteToChat(channel));
            assertFalse(org.telegram.messenger.ChatObject.canSendStickers(channel));
            assertFalse(org.telegram.messenger.ChatObject.canSendAnyMedia(channel));
            assertFalse(org.telegram.messenger.ChatObject.canSendPlain(channel));
            assertFalse(org.telegram.messenger.ChatObject.canSendPolls(channel));
            assertFalse(org.telegram.messenger.ChatObject.canSendEmbed(channel));
            assertFalse(org.telegram.messenger.ChatObject.canPost(channel));

            ArrayList<MessageObject> blockedBatch = new ArrayList<>();
            NotificationCenter.NotificationCenterDelegate obs = (id, account, args) -> {
                if (id == NotificationCenter.didReceiveNewMessages
                        && Long.valueOf(EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID).equals(args[0])) {
                    @SuppressWarnings("unchecked")
                    ArrayList<MessageObject> arr = (ArrayList<MessageObject>) args[1];
                    blockedBatch.addAll(arr);
                }
            };
            NotificationCenter.getInstance(0).addObserver(obs, NotificationCenter.didReceiveNewMessages);
            try {
                org.telegram.messenger.SendMessagesHelper.SendMessageParams studentParams =
                        org.telegram.messenger.SendMessagesHelper.SendMessageParams.of(
                                "Should be blocked",
                                EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID,
                                null, null, null, false, null, null, null, true, 0, 0,
                                null, false);
                EveVirtualChatTransport.getInstance().sendMessage(0, studentParams);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertTrue("Student send to Announcements must be dropped before optimistic dispatch",
                        blockedBatch.isEmpty());
            } finally {
                NotificationCenter.getInstance(0).removeObserver(obs, NotificationCenter.didReceiveNewMessages);
            }
        } finally {
            ShadowEveAdminConfig.adminOverride = false;
        }
    }
}
