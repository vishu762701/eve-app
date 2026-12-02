package org.telegram.ui.eve.rooms;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.LocationController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminRoomsFragment;
import org.telegram.utils.localization.Localization;

import java.lang.reflect.Method;

/**
 * Unit tests for Mission 4 Phase B & C: dynamic multi-room peers, groups/direct roles,
 * slow mode, mutes, albums, GIFs, comment threads, and EveAdminRoomsFragment lifecycle.
 */
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 35,
        manifest = Config.NONE,
        application = Application.class,
        shadows = {
                EveVirtualRoomsPhaseBCTest.ShadowConnectionsManager.class,
                EveVirtualRoomsPhaseBCTest.ShadowMessagesStorage.class,
                EveVirtualRoomsPhaseBCTest.ShadowLocalization.class,
                EveVirtualRoomsPhaseBCTest.ShadowLocationController.class
        }
)
public class EveVirtualRoomsPhaseBCTest {

    @Implements(ConnectionsManager.class)
    public static class ShadowConnectionsManager {
        @Implementation public static int native_isTestBackend(int currentAccount) { return 0; }
        @Implementation public static int native_getCurrentTime(int currentAccount) { return (int) (System.currentTimeMillis() / 1000L); }
        @Implementation public static long native_getCurrentTimeMillis(int currentAccount) { return System.currentTimeMillis(); }
        @Implementation public static int native_getConnectionState(int currentAccount) { return 0; }
        @Implementation public static int native_getCurrentDatacenterId(int currentAccount) { return 1; }
        @Implementation public static int native_getTimeDifference(int currentAccount) { return 0; }
    }

    @Implements(MessagesStorage.class)
    public static class ShadowMessagesStorage {
        @Implementation public void openDatabase(int openTries) {}
    }

    @Implements(Localization.class)
    public static class ShadowLocalization {
        @Implementation public String getByResId(Context context, int resId) { return null; }
    }

    @Implements(LocationController.class)
    public static class ShadowLocationController {
        @Implementation protected void loadSharingLocations() {}
    }

    @Before
    public void setUpApp() {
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
    public void dynamicRooms_resolveDeterministicDisjointVirtualIdsAndGroupRights() throws Exception {
        long grpChatId = EveVirtualPeerRegistry.resolveChatIdForRoom("ssc-cgl-batch");
        long dmChatId = EveVirtualPeerRegistry.resolveChatIdForRoom("mentor-dm-1");
        assertTrue(EveVirtualPeerRegistry.isVirtualChatId(grpChatId));
        assertTrue(EveVirtualPeerRegistry.isVirtualChatId(dmChatId));
        assertNotEquals(EveVirtualPeerRegistry.ANNOUNCEMENTS_CHAT_ID, grpChatId);
        assertNotEquals(grpChatId, dmChatId);
        assertEquals("ssc-cgl-batch", EveVirtualPeerRegistry.resolveRoomIdForDialog(-grpChatId));

        long futureMute = System.currentTimeMillis() + 600_000L;
        JSONObject grpJson = new JSONObject()
                .put("id", "ssc-cgl-batch")
                .put("roomType", "group")
                .put("title", "SSC CGL Study Group")
                .put("description", "Daily Quant doubts")
                .put("slowModeSeconds", 30)
                .put("memberCount", 42)
                .put("commentsEnabled", true)
                .put("myRole", "restricted")
                .put("canSend", false)
                .put("mutedUntil", futureMute)
                .put("myPermissions", new JSONObject()
                        .put("canSendMessages", false)
                        .put("canSendMedia", false)
                        .put("canSendPolls", false));

        EveVirtualPeerRegistry.RoomDescriptor desc = EveVirtualPeerRegistry.RoomDescriptor.fromJson(grpJson);
        TLRPC.TL_channel tlGroup = EveVirtualPeerRegistry.buildVirtualChannel(grpChatId, desc, false);
        assertFalse(tlGroup.broadcast);
        assertTrue(tlGroup.megagroup);
        assertNotNull(tlGroup.default_banned_rights);
        assertTrue(tlGroup.default_banned_rights.send_messages);
        assertNotNull(tlGroup.banned_rights);
        assertTrue(tlGroup.banned_rights.until_date > 0);

        TLRPC.TL_channelFull full = EveVirtualPeerRegistry.buildVirtualChannelFull(grpChatId, desc);
        assertEquals(30, full.slowmode_seconds);
        assertEquals(42, full.participants_count);
        assertTrue(full.can_view_participants);

        Bundle args = EveVirtualPeerRegistry.buildVirtualRoomChatArgs(desc);
        assertEquals(grpChatId, args.getLong("chat_id"));
        assertEquals("group", args.getString("eve_room_type"));
        assertEquals("ssc-cgl-batch", args.getString("eve_virtual_room_id"));
    }

    @Test
    public void messageMapper_mapsGroupSenderAlbumGifAndCommentsReplies() throws Exception {
        JSONObject grpJson = new JSONObject()
                .put("id", "quant-hub")
                .put("roomType", "group")
                .put("title", "Quant Hub")
                .put("commentsEnabled", true)
                .put("myRole", "member")
                .put("canSend", true);
        EveVirtualPeerRegistry.registerVirtualRoom(0, EveVirtualPeerRegistry.RoomDescriptor.fromJson(grpJson));
        long dialogId = EveVirtualPeerRegistry.resolveDialogIdForRoom("quant-hub");

        JSONObject msgJson = new JSONObject()
                .put("id", 205)
                .put("senderUid", "student-42")
                .put("senderName", "Aarav Sharma")
                .put("text", "Solved geometry shortcut")
                .put("groupedId", 778899L)
                .put("commentsCount", 6)
                .put("mediaType", "gif")
                .put("mediaUrl", "https://example.test/anim.mp4")
                .put("mediaMeta", new JSONObject().put("width", 480).put("height", 360))
                .put("createdAt", 1700000000000L);

        TLRPC.TL_message tl = EveVirtualMessageMapper.mapJsonToTLMessage(dialogId, msgJson, null);
        assertFalse(tl.post);
        assertTrue(tl.from_id instanceof TLRPC.TL_peerUser);
        assertTrue(EveVirtualPeerRegistry.isVirtualUserId(tl.from_id.user_id));
        assertEquals(778899L, tl.grouped_id);
        assertNotNull(tl.replies);
        assertTrue(tl.replies.comments);
        assertEquals(6, tl.replies.replies);
        assertTrue(tl.media instanceof TLRPC.TL_messageMediaDocument);
        assertTrue(tl.media.document.attributes.get(0) instanceof TLRPC.TL_documentAttributeAnimated);

        long threadDialog = EveVirtualPeerRegistry.resolveThreadDialogId("quant-hub", 205);
        assertTrue(EveVirtualPeerRegistry.isVirtualDialogId(threadDialog));
        EveVirtualPeerRegistry.ThreadTarget target = EveVirtualPeerRegistry.resolveThreadTargetForDialog(threadDialog);
        assertNotNull(target);
        assertEquals("quant-hub", target.roomId);
        assertEquals(205, target.threadTopMsgId);
        assertNull(EveVirtualPeerRegistry.resolveThreadTargetForDialog(dialogId));
    }

    @Test
    public void adminRoomsFragment_lifecycleAndChromeContractSucceedsWithoutUiDebt() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        EveAdminRoomsFragment fragment = new EveAdminRoomsFragment();
        Method useSimple = EveAdminRoomsFragment.class.getDeclaredMethod("useSimpleActionBar");
        useSimple.setAccessible(true);
        assertTrue((Boolean) useSimple.invoke(fragment));
        Method useFade = EveAdminRoomsFragment.class.getDeclaredMethod("useFadeDrawableForActionBar");
        useFade.setAccessible(true);
        assertFalse((Boolean) useFade.invoke(fragment));
        assertTrue(fragment.isSupportEdgeToEdge());
        assertFalse(fragment.drawEdgeNavigationBar());
        assertEquals(EveAdminConfig.isAdminAvailable(), fragment.onFragmentCreate());

        SimpleActionBar bar = fragment.createSimpleActionBar(context);
        assertNotNull(bar);
        View root = fragment.createView(context);
        assertNotNull(root);
        fragment.onResume();
        fragment.onPause();
        fragment.onFragmentDestroy();
    }
}
