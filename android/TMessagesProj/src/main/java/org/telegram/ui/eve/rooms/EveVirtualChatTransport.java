/*
 * Copyright (C) 2026 Eve
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */

package org.telegram.ui.eve.rooms;

import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.SparseArray;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.auth.GetTokenResult;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble;
import org.telegram.ui.eve.admin.EveErrorReporter;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.auth.EveLocalDiskCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * EVE Backend transport for virtual peers opened inside original {@link ChatActivity}.
 * Routes history, sends, edits, deletes, pins, reactions, poll votes, search, read states,
 * view counts, media uploads/caching, and 4s live delta sync 100% through EVE Worker `/api/rooms/*`.
 */
public final class EveVirtualChatTransport {

    private static final String SWR_PREFIX = "eve_room_hist_v1_";
    private static final long DELTA_POLL_INTERVAL_MS = 4_000L;

    private static volatile EveVirtualChatTransport instance;

    private static final class RoomSessionState {
        final String roomId;
        final int threadTopMsgId;
        final ConcurrentHashMap<Integer, MessageObject> messagesById = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Integer, JSONObject> rawById = new ConcurrentHashMap<>();
        volatile long latestSeq = 0L;
        volatile int pinnedMsgId = 0;
        volatile int lastReadMsgId = 0;
        volatile boolean hasMore = false;
        volatile ArrayList<MessageObject> searchResults = new ArrayList<>();
        volatile int searchIndex = 0;
        volatile String lastSearchQuery = "";

        RoomSessionState(String roomId, int threadTopMsgId) {
            this.roomId = roomId;
            this.threadTopMsgId = Math.max(0, threadTopMsgId);
        }
    }

    private final EveBackendClient client = new EveBackendClient();
    private final ExecutorService ioExecutor = Executors.newCachedThreadPool();
    private final ScheduledExecutorService pollerExecutor = Executors.newSingleThreadScheduledExecutor();
    private final ConcurrentHashMap<Long, RoomSessionState> roomStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> activePollers = new ConcurrentHashMap<>();
    private final HashSet<String> mediaDownloadsInFlight = new HashSet<>();

    private EveVirtualChatTransport() {
    }

    public static EveVirtualChatTransport getInstance() {
        EveVirtualChatTransport local = instance;
        if (local == null) {
            synchronized (EveVirtualChatTransport.class) {
                local = instance;
                if (local == null) {
                    local = new EveVirtualChatTransport();
                    instance = local;
                }
            }
        }
        return local;
    }

    @NonNull
    private RoomSessionState stateFor(long dialogId) {
        RoomSessionState existing = roomStates.get(dialogId);
        if (existing != null) {
            return existing;
        }
        EveVirtualPeerRegistry.ThreadTarget thread = EveVirtualPeerRegistry.resolveThreadTargetForDialog(dialogId);
        String roomId = thread != null ? thread.roomId : EveVirtualPeerRegistry.resolveRoomIdForDialog(dialogId);
        if (roomId.isEmpty()) {
            roomId = EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID;
        }
        int threadTopMsgId = thread != null ? thread.threadTopMsgId : 0;
        RoomSessionState created = new RoomSessionState(roomId, threadTopMsgId);
        RoomSessionState prev = roomStates.putIfAbsent(dialogId, created);
        return prev != null ? prev : created;
    }

    @Nullable
    private String fetchTokenSync() {
        try {
            EveAuthManager auth = EveAuthManager.getInstance();
            auth.ensureInitialized();
            FirebaseUser user = auth.getCurrentUser();
            if (user == null) {
                return null;
            }
            Task<GetTokenResult> task = user.getIdToken(false);
            Tasks.await(task, 5, TimeUnit.SECONDS);
            if (task.isSuccessful() && task.getResult() != null) {
                return task.getResult().getToken();
            }
        } catch (Throwable t) {
            EveErrorReporter.report("EveVirtualChatTransport", "fetchTokenSync", t);
        }
        return null;
    }

    @NonNull
    private static String urlEncode(@NonNull String val) {
        try {
            return URLEncoder.encode(val, "UTF-8");
        } catch (Exception e) {
            return val;
        }
    }

    @Nullable
    private File resolveCachedMediaFile(@NonNull String mediaUrl, @Nullable String mimeType, @Nullable String fileName) {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null || TextUtils.isEmpty(mediaUrl)) {
                return null;
            }
            File dir = new File(ctx.getCacheDir(), "eve_room_media");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(mediaUrl.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < Math.min(16, digest.length); i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            String ext = inferExtension(mimeType, fileName, mediaUrl);
            return new File(dir, hex + "." + ext);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @NonNull
    private static String inferExtension(@Nullable String mimeType, @Nullable String fileName, @NonNull String mediaUrl) {
        if (!TextUtils.isEmpty(fileName) && fileName.contains(".")) {
            String ext = fileName.substring(fileName.lastIndexOf('.') + 1).replaceAll("[^a-zA-Z0-9]", "");
            if (!ext.isEmpty() && ext.length() <= 6) {
                return ext;
            }
        }
        if (mimeType != null) {
            String m = mimeType.toLowerCase();
            if (m.contains("png")) return "png";
            if (m.contains("webp")) return "webp";
            if (m.contains("gif")) return "gif";
            if (m.contains("mp4")) return "mp4";
            if (m.contains("ogg") || m.contains("opus")) return "ogg";
            if (m.contains("mpeg")) return "mp3";
            if (m.contains("pdf")) return "pdf";
            if (m.contains("jpeg") || m.contains("jpg")) return "jpg";
        }
        if (mediaUrl.contains(".png")) return "png";
        if (mediaUrl.contains(".mp4")) return "mp4";
        if (mediaUrl.contains(".ogg")) return "ogg";
        if (mediaUrl.contains(".pdf")) return "pdf";
        return "jpg";
    }

    private void ensureMediaCachedAsync(int account, long dialogId, @NonNull JSONObject msgJson) {
        String mediaType = msgJson.optString("mediaType", "");
        if (!"photo".equals(mediaType) && !"video".equals(mediaType) && !"gif".equals(mediaType)
                && !"voice".equals(mediaType) && !"file".equals(mediaType)) {
            return;
        }
        String mediaUrl = EveBackendClient.resolveMediaUrl(msgJson.optString("mediaUrl", ""));
        if (mediaUrl.isEmpty()) {
            return;
        }
        JSONObject meta = msgJson.optJSONObject("mediaMeta");
        String mimeType = meta != null ? meta.optString("mimeType", "") : "";
        String fileName = meta != null ? meta.optString("fileName", "") : "";
        File target = resolveCachedMediaFile(mediaUrl, mimeType, fileName);
        if (target == null || (target.exists() && target.length() > 0L)) {
            return;
        }
        synchronized (mediaDownloadsInFlight) {
            if (!mediaDownloadsInFlight.add(mediaUrl)) {
                return;
            }
        }
        ioExecutor.execute(() -> {
            HttpURLConnection conn = null;
            File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
            try {
                URL url = new URL(mediaUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(8_000);
                conn.setReadTimeout(20_000);
                conn.setRequestMethod("GET");
                if (mediaUrl.contains("/messages/") && mediaUrl.contains("/media")) {
                    String token = fetchTokenSync();
                    if (!TextUtils.isEmpty(token)) {
                        conn.setRequestProperty("Authorization", "Bearer " + token);
                    }
                }
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    try (InputStream is = conn.getInputStream();
                         FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[8192];
                        int read;
                        while ((read = is.read(buf)) != -1) {
                            fos.write(buf, 0, read);
                        }
                    }
                    if (tmp.renameTo(target)) {
                        int msgId = msgJson.optInt("id", 0);
                        RoomSessionState state = stateFor(dialogId);
                        MessageObject updated = EveVirtualMessageMapper.mapJsonToMessageObject(
                                account, dialogId, msgJson, target.getAbsolutePath());
                        state.messagesById.put(msgId, updated);
                        ArrayList<MessageObject> arr = new ArrayList<>(1);
                        arr.add(updated);
                        AndroidUtilities.runOnUIThread(() -> {
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.replaceMessagesObjects, dialogId, arr);
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.updateMessageMedia, updated.messageOwner);
                        });
                    }
                }
            } catch (Throwable t) {
                FileLog.e("EveVirtualChatTransport: media download failed", t);
            } finally {
                if (tmp.exists()) {
                    tmp.delete();
                }
                if (conn != null) {
                    conn.disconnect();
                }
                synchronized (mediaDownloadsInFlight) {
                    mediaDownloadsInFlight.remove(mediaUrl);
                }
            }
        });
    }

    @Nullable
    private String getCachedMediaPathIfExists(@NonNull JSONObject msgJson) {
        String mediaUrl = EveBackendClient.resolveMediaUrl(msgJson.optString("mediaUrl", ""));
        if (mediaUrl.isEmpty()) {
            return null;
        }
        JSONObject meta = msgJson.optJSONObject("mediaMeta");
        String mimeType = meta != null ? meta.optString("mimeType", "") : "";
        String fileName = meta != null ? meta.optString("fileName", "") : "";
        File file = resolveCachedMediaFile(mediaUrl, mimeType, fileName);
        return (file != null && file.exists() && file.length() > 0L) ? file.getAbsolutePath() : null;
    }

    public void loadMessages(
            int account,
            long dialogId,
            int count,
            int maxId,
            int classGuid,
            int loadType,
            int loadIndex,
            int mode) {
        final RoomSessionState state = stateFor(dialogId);
        if (state.threadTopMsgId > 0) {
            ioExecutor.execute(() -> {
                try {
                    String token = fetchTokenSync();
                    if (TextUtils.isEmpty(token)) {
                        postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                        return;
                    }
                    String path = "/api/rooms/" + urlEncode(state.roomId)
                            + "/messages/" + state.threadTopMsgId
                            + "/comments?limit=" + Math.max(10, Math.min(100, count > 0 ? count : 50));
                    JSONObject root = client.getJsonRoot(path, token);
                    JSONObject data = root.optJSONObject("data");
                    if (data == null) {
                        postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                        return;
                    }
                    JSONObject synthetic = new JSONObject();
                    JSONArray rawComments = data.optJSONArray("comments");
                    JSONArray reversed = new JSONArray();
                    if (rawComments != null) {
                        for (int i = rawComments.length() - 1; i >= 0; i--) {
                            reversed.put(rawComments.optJSONObject(i));
                        }
                    }
                    synthetic.put("messages", reversed);
                    ArrayList<MessageObject> objects = parseAndStorePage(account, dialogId, state, synthetic, true);
                    int lastId = !objects.isEmpty() ? objects.get(0).getId() : 0;
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.messagesDidLoad,
                                    dialogId,
                                    objects.size(),
                                    objects,
                                    false,
                                    0,
                                    lastId,
                                    0,
                                    0,
                                    loadType,
                                    true,
                                    classGuid,
                                    loadIndex,
                                    maxId,
                                    0,
                                    mode));
                } catch (Throwable t) {
                    EveErrorReporter.report("EveVirtualChatTransport", "loadComments", t);
                    postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                }
            });
            return;
        }
        final boolean isScheduledMode = mode == ChatActivity.MODE_SCHEDULED;
        if (isScheduledMode) {
            if (!EveVirtualPeerRegistry.isCurrentUserRoomAdmin()) {
                postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                return;
            }
            ioExecutor.execute(() -> {
                try {
                    String token = fetchTokenSync();
                    if (TextUtils.isEmpty(token)) {
                        postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                        return;
                    }
                    String path = "/api/rooms/" + urlEncode(state.roomId)
                            + "/messages?status=scheduled&limit="
                            + Math.max(10, Math.min(100, count > 0 ? count : 50));
                    JSONObject root = client.getJsonRoot(path, token);
                    JSONObject data = root.optJSONObject("data");
                    if (data == null) {
                        postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                        return;
                    }
                    ArrayList<MessageObject> scheduledObjects = mapMessagesPageReadOnly(account, dialogId, data);
                    boolean hasMore = data.optBoolean("hasMore", false);
                    int lastId = !scheduledObjects.isEmpty() ? scheduledObjects.get(0).getId() : 0;
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.messagesDidLoad,
                                    dialogId,
                                    scheduledObjects.size(),
                                    scheduledObjects,
                                    false,
                                    0,
                                    lastId,
                                    0,
                                    0,
                                    loadType,
                                    !hasMore,
                                    classGuid,
                                    loadIndex,
                                    maxId,
                                    0,
                                    mode));
                } catch (Throwable t) {
                    EveErrorReporter.report("EveVirtualChatTransport", "loadScheduledMessages", t);
                    postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                }
            });
            return;
        }

        final boolean isInitialLoad = maxId <= 0;
        final String swrKey = SWR_PREFIX + state.roomId;

        boolean paintedFromSwrCache = false;
        if (isInitialLoad) {
            try {
                String cachedRaw = EveLocalDiskCache.getInstance().get(swrKey);
                if (!TextUtils.isEmpty(cachedRaw)) {
                    JSONObject cachedData = new JSONObject(cachedRaw);
                    ArrayList<MessageObject> cachedObjects = parseAndStorePage(account, dialogId, state, cachedData, false);
                    if (!cachedObjects.isEmpty()) {
                        paintedFromSwrCache = true;
                        boolean hasMore = cachedData.optBoolean("hasMore", false);
                        int lastId = cachedObjects.get(0).getId();
                        int negativeLoadIndex = loadIndex > 0 ? -loadIndex : loadIndex;
                        final JSONObject cachedRoomObj = cachedData.optJSONObject("room");
                        AndroidUtilities.runOnUIThread(() -> {
                            registerRoomOnUi(account, dialogId, cachedRoomObj);
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.messagesDidLoad,
                                    dialogId,
                                    cachedObjects.size(),
                                    cachedObjects,
                                    true,
                                    0,
                                    lastId,
                                    0,
                                    0,
                                    loadType,
                                    !hasMore,
                                    classGuid,
                                    negativeLoadIndex,
                                    maxId,
                                    0,
                                    mode);
                        });
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        final boolean hadSwrPaint = paintedFromSwrCache;

        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) {
                    postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                    return;
                }
                StringBuilder path = new StringBuilder("/api/rooms/")
                        .append(urlEncode(state.roomId))
                        .append("/messages?limit=")
                        .append(Math.max(10, Math.min(100, count > 0 ? count : 50)));
                if (maxId > 0) {
                    path.append("&beforeId=").append(maxId);
                }
                JSONObject root = client.getJsonRoot(path.toString(), token);
                JSONObject data = root.optJSONObject("data");
                if (data == null) {
                    postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                    return;
                }

                if (isInitialLoad) {
                    EveLocalDiskCache.getInstance().put(swrKey, data.toString());
                }

                ArrayList<MessageObject> objects = parseAndStorePage(account, dialogId, state, data, true);
                boolean hasMore = data.optBoolean("hasMore", false);
                int lastId = !objects.isEmpty() ? objects.get(0).getId() : 0;
                final JSONObject roomObj = data.optJSONObject("room");

                AndroidUtilities.runOnUIThread(() -> {
                    registerRoomOnUi(account, dialogId, roomObj);
                    syncPinnedInfoToUi(account, dialogId, state, data);
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.messagesDidLoad,
                            dialogId,
                            objects.size(),
                            objects,
                            false,
                            0,
                            lastId,
                            0,
                            0,
                            loadType,
                            !hasMore,
                            classGuid,
                            loadIndex,
                            maxId,
                            0,
                            mode);
                    if (hadSwrPaint && !objects.isEmpty()) {
                        NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.replaceMessagesObjects,
                                dialogId,
                                objects);
                    }
                });
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "loadMessages", t);
                postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
            }
        });
    }

    private void postEmptyMessagesLoaded(
            int account,
            long dialogId,
            int count,
            int maxId,
            int classGuid,
            int loadType,
            int loadIndex,
            int mode) {
        ArrayList<MessageObject> empty = new ArrayList<>();
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(
                NotificationCenter.messagesDidLoad,
                dialogId,
                0,
                empty,
                false,
                0,
                0,
                0,
                0,
                loadType,
                true,
                classGuid,
                loadIndex,
                maxId,
                0,
                mode));
    }

    private static void registerRoomOnUi(int account, long dialogId, @Nullable JSONObject roomObj) {
        if (roomObj == null || EveVirtualPeerRegistry.resolveThreadTargetForDialog(dialogId) != null) {
            return;
        }
        EveVirtualPeerRegistry.RoomDescriptor desc = EveVirtualPeerRegistry.RoomDescriptor.fromJson(roomObj);
        EveVirtualPeerRegistry.registerVirtualRoom(account, desc);
    }

    @NonNull
    private ArrayList<MessageObject> mapMessagesPageReadOnly(
            int account,
            long dialogId,
            @NonNull JSONObject data) {
        JSONArray arr = data.optJSONArray("messages");
        ArrayList<MessageObject> objects = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject mJson = arr.optJSONObject(i);
                if (mJson == null) continue;
                int msgId = mJson.optInt("id", 0);
                if (msgId <= 0) continue;
                String localPath = getCachedMediaPathIfExists(mJson);
                objects.add(EveVirtualMessageMapper.mapJsonToMessageObject(account, dialogId, mJson, localPath));
            }
        }
        return objects;
    }

    @NonNull
    private ArrayList<MessageObject> parseAndStorePage(
            int account,
            long dialogId,
            @NonNull RoomSessionState state,
            @NonNull JSONObject data,
            boolean triggerMediaDownloads) {
        state.pinnedMsgId = data.optInt("pinnedMsgId", 0);
        state.lastReadMsgId = data.optInt("lastReadMsgId", state.lastReadMsgId);
        state.hasMore = data.optBoolean("hasMore", false);
        long seq = data.optLong("latestSeq", 0L);
        if (seq > state.latestSeq) {
            state.latestSeq = seq;
        }

        JSONArray arr = data.optJSONArray("messages");
        ArrayList<MessageObject> objects = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject mJson = arr.optJSONObject(i);
                if (mJson == null) continue;
                int msgId = mJson.optInt("id", 0);
                if (msgId <= 0) continue;
                state.rawById.put(msgId, mJson);
                String localPath = getCachedMediaPathIfExists(mJson);
                MessageObject obj = EveVirtualMessageMapper.mapJsonToMessageObject(account, dialogId, mJson, localPath);
                state.messagesById.put(msgId, obj);
                objects.add(obj);
                if (triggerMediaDownloads && localPath == null) {
                    ensureMediaCachedAsync(account, dialogId, mJson);
                }
            }
        }
        return objects;
    }

    private void syncPinnedInfoToUi(
            int account,
            long dialogId,
            @NonNull RoomSessionState state,
            @NonNull JSONObject data) {
        int pinnedId = data.optInt("pinnedMsgId", 0);
        state.pinnedMsgId = pinnedId;
        long chatId = -dialogId;
        TLRPC.ChatFull full = org.telegram.messenger.MessagesController.getInstance(account).getChatFull(chatId);
        if (full != null) {
            full.pinned_msg_id = pinnedId;
            if (pinnedId > 0) full.flags |= 32;
            else full.flags &= ~32;
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.chatInfoDidLoad, full, 0, false, false);
        }
        ArrayList<Integer> ids = new ArrayList<>();
        HashMap<Integer, MessageObject> map = new HashMap<>();
        JSONObject pinnedJson = data.optJSONObject("pinnedMessage");
        if (pinnedId > 0) {
            ids.add(pinnedId);
            MessageObject pinnedObj = state.messagesById.get(pinnedId);
            if (pinnedObj == null && pinnedJson != null) {
                pinnedObj = EveVirtualMessageMapper.mapJsonToMessageObject(
                        account, dialogId, pinnedJson, getCachedMediaPathIfExists(pinnedJson));
                state.messagesById.put(pinnedId, pinnedObj);
            }
            if (pinnedObj != null) {
                map.put(pinnedId, pinnedObj);
            }
        }
        NotificationCenter.getInstance(account).postNotificationName(
                NotificationCenter.pinnedInfoDidLoad,
                dialogId,
                ids,
                map,
                ids.size(),
                true);
    }

    public void loadPinnedMessages(int account, long dialogId) {
        RoomSessionState state = stateFor(dialogId);
        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject root = client.getJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/messages?limit=1", token);
                JSONObject data = root.optJSONObject("data");
                if (data != null) {
                    AndroidUtilities.runOnUIThread(() -> syncPinnedInfoToUi(account, dialogId, state, data));
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "loadPinnedMessages", t);
            }
        });
    }

    public void searchMessages(
            int account,
            long dialogId,
            @Nullable String query,
            int guid,
            int direction,
            boolean jumpToMessage) {
        RoomSessionState state = stateFor(dialogId);
        if (query == null) {
            if (state.searchResults.isEmpty()) {
                return;
            }
            if (direction == 1) {
                if (state.searchIndex + 1 < state.searchResults.size()) {
                    state.searchIndex++;
                }
            } else if (direction == 2) {
                if (state.searchIndex - 1 >= 0) {
                    state.searchIndex--;
                }
            }
            MessageObject target = state.searchResults.get(state.searchIndex);
            NotificationCenter.getInstance(account).postNotificationName(
                    NotificationCenter.chatSearchResultsAvailable,
                    guid,
                    target.getId(),
                    0,
                    dialogId,
                    state.searchIndex,
                    state.searchResults.size(),
                    jumpToMessage);
            return;
        }

        final String trimmed = query.trim();
        state.lastSearchQuery = trimmed;
        if (trimmed.isEmpty()) {
            state.searchResults = new ArrayList<>();
            state.searchIndex = 0;
            NotificationCenter.getInstance(account).postNotificationName(
                    NotificationCenter.chatSearchResultsAvailable,
                    guid, 0, 0, dialogId, -1, 0, false);
            return;
        }

        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                String path = "/api/rooms/" + urlEncode(state.roomId)
                        + "/messages?limit=50&q=" + urlEncode(trimmed);
                JSONObject root = client.getJsonRoot(path, token);
                JSONObject data = root.optJSONObject("data");
                ArrayList<MessageObject> found = new ArrayList<>();
                if (data != null) {
                    JSONArray arr = data.optJSONArray("messages");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject mJson = arr.optJSONObject(i);
                            if (mJson == null) continue;
                            found.add(EveVirtualMessageMapper.mapJsonToMessageObject(
                                    account, dialogId, mJson, getCachedMediaPathIfExists(mJson)));
                        }
                    }
                }
                state.searchResults = found;
                state.searchIndex = 0;
                AndroidUtilities.runOnUIThread(() -> {
                    if (found.isEmpty()) {
                        NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.chatSearchResultsAvailable,
                                guid, 0, 0, dialogId, -1, 0, false);
                    } else {
                        NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.chatSearchResultsAvailable,
                                guid,
                                found.get(0).getId(),
                                0,
                                dialogId,
                                0,
                                found.size(),
                                true);
                    }
                });
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "searchMessages", t);
            }
        });
    }

    public void sendMessage(int account, @NonNull SendMessagesHelper.SendMessageParams params) {
        final long dialogId = params.peer;
        final RoomSessionState state = stateFor(dialogId);
        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) {
                    return;
                }
                JSONObject payload = new JSONObject();
                String rawText = !TextUtils.isEmpty(params.message) ? params.message : params.caption;
                String encodedText = EveVirtualMessageMapper.encodeCustomEmojiMarkup(rawText, params.entities);
                payload.put("text", encodedText);
                JSONArray extraEntities = EveVirtualMessageMapper.serializeNonCustomEntities(params.entities);
                if (extraEntities.length() > 0) {
                    payload.put("entities", extraEntities);
                }
                if (params.replyToMsg != null && params.replyToMsg.getId() > 0) {
                    payload.put("replyToMsgId", params.replyToMsg.getId());
                }
                if (params.params != null && params.params.containsKey("groupId")) {
                    try {
                        long gid = Long.parseLong(params.params.get("groupId"));
                        if (gid > 0L) {
                            payload.put("groupedId", gid);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                payload.put("isSilent", !params.notify);
                if (params.scheduleDate > 0) {
                    payload.put("scheduledAt", params.scheduleDate * 1000L);
                }

                final TLRPC.TL_messageMediaPoll mediaPoll = params.poll != null
                        ? params.poll
                        : (params.pollSendParams != null ? params.pollSendParams.poll : null);
                if (mediaPoll != null && mediaPoll.poll != null) {
                    payload.put("mediaType", "poll");
                    JSONObject pollObj = new JSONObject();
                    pollObj.put("question", mediaPoll.poll.question != null ? mediaPoll.poll.question.text : "");
                    JSONArray optArr = new JSONArray();
                    if (mediaPoll.poll.answers != null) {
                        for (TLRPC.PollAnswer a : mediaPoll.poll.answers) {
                            if (a != null && a.text != null && !TextUtils.isEmpty(a.text.text)) {
                                optArr.put(a.text.text);
                            }
                        }
                    }
                    pollObj.put("options", optArr);
                    pollObj.put("isQuiz", mediaPoll.poll.quiz);
                    pollObj.put("anonymous", !mediaPoll.poll.public_voters);
                    pollObj.put("multipleChoice", mediaPoll.poll.multiple_choice);
                    if (mediaPoll.poll.quiz) {
                        int correctIdx = -1;
                        if (params.pollSendParams != null
                                && params.pollSendParams.inputMediaPoll != null
                                && params.pollSendParams.inputMediaPoll.correct_answers != null
                                && !params.pollSendParams.inputMediaPoll.correct_answers.isEmpty()) {
                            Integer idx = params.pollSendParams.inputMediaPoll.correct_answers.get(0);
                            if (idx != null && idx >= 0) {
                                correctIdx = idx;
                            }
                        } else if (mediaPoll.results != null && mediaPoll.results.results != null) {
                            for (int ri = 0; ri < mediaPoll.results.results.size(); ri++) {
                                TLRPC.PollAnswerVoters pav = mediaPoll.results.results.get(ri);
                                if (pav != null && pav.correct) {
                                    correctIdx = ri;
                                    break;
                                }
                            }
                        }
                        if (correctIdx >= 0) {
                            pollObj.put("correctOptionIndex", correctIdx);
                        }
                    }
                    String solution = (params.pollSendParams != null
                            && params.pollSendParams.inputMediaPoll != null
                            && !TextUtils.isEmpty(params.pollSendParams.inputMediaPoll.solution))
                            ? params.pollSendParams.inputMediaPoll.solution
                            : (mediaPoll.results != null ? mediaPoll.results.solution : null);
                    if (!TextUtils.isEmpty(solution)) {
                        pollObj.put("explanation", solution);
                    }
                    payload.put("poll", pollObj);
                } else if (params.document != null && isStickerDocument(params.document)) {
                    payload.put("mediaType", "sticker");
                    JSONObject meta = new JSONObject();
                    meta.put("stickerDocId", String.valueOf(params.document.id));
                    meta.put("stickerAccessHash", String.valueOf(params.document.access_hash));
                    meta.put("stickerDcId", Math.max(0, params.document.dc_id));
                    meta.put("stickerMimeType", params.document.mime_type != null ? params.document.mime_type : "application/x-tgsticker");
                    for (TLRPC.DocumentAttribute attr : params.document.attributes) {
                        if (attr instanceof TLRPC.TL_documentAttributeSticker) {
                            meta.put("stickerEmoji", attr.alt != null ? attr.alt : "\u2728");
                            if (attr.stickerset instanceof TLRPC.TL_inputStickerSetID) {
                                meta.put("stickerSetId", String.valueOf(attr.stickerset.id));
                                meta.put("stickerSetAccessHash", String.valueOf(attr.stickerset.access_hash));
                            }
                        }
                    }
                    payload.put("mediaMeta", meta);
                } else if (!TextUtils.isEmpty(params.path)) {
                    File file = new File(params.path);
                    if (file.exists() && file.isFile()) {
                        boolean isGif = (params.document != null && isGifDocument(params.document))
                                || params.path.toLowerCase().endsWith(".gif");
                        String inferredType = params.photo != null ? "photo"
                                : (isGif ? "gif"
                                : (params.videoEditedInfo != null ? "video"
                                : (params.document != null && org.telegram.messenger.MessageObject.isVoiceDocument(params.document) ? "voice" : "file")));
                        String mime = params.document != null && !TextUtils.isEmpty(params.document.mime_type)
                                ? params.document.mime_type
                                : ("photo".equals(inferredType) ? "image/jpeg" : "gif".equals(inferredType) ? "image/gif" : "video".equals(inferredType) ? "video/mp4" : "voice".equals(inferredType) ? "audio/ogg" : "application/octet-stream");
                        byte[] bytes = readFileBytes(file);
                        if (bytes != null && bytes.length > 0) {
                            JSONObject uploadPayload = new JSONObject();
                            uploadPayload.put("mediaType", inferredType);
                            uploadPayload.put("mimeType", mime);
                            uploadPayload.put("fileName", file.getName());
                            uploadPayload.put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
                            JSONObject upRes = client.postJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/media", token, uploadPayload);
                            JSONObject upData = upRes.optJSONObject("data");
                            if (upData != null) {
                                payload.put("mediaType", inferredType);
                                payload.put("mediaUrl", upData.optString("url", ""));
                                JSONObject meta = new JSONObject();
                                meta.put("mediaKey", upData.optString("mediaKey", ""));
                                meta.put("mimeType", upData.optString("mimeType", mime));
                                meta.put("sizeBytes", upData.optLong("sizeBytes", bytes.length));
                                meta.put("fileName", file.getName());
                                payload.put("mediaMeta", meta);
                            }
                        }
                    }
                } else if (params.mediaWebPage != null && params.mediaWebPage.webpage != null) {
                    payload.put("mediaType", "webpage");
                    payload.put("mediaUrl", params.mediaWebPage.webpage.url != null ? params.mediaWebPage.webpage.url : "");
                    JSONObject meta = new JSONObject();
                    meta.put("webpageUrl", params.mediaWebPage.webpage.url != null ? params.mediaWebPage.webpage.url : "");
                    meta.put("webpageTitle", params.mediaWebPage.webpage.title != null ? params.mediaWebPage.webpage.title : "");
                    meta.put("webpageDescription", params.mediaWebPage.webpage.description != null ? params.mediaWebPage.webpage.description : "");
                    payload.put("mediaMeta", meta);
                }

                String postPath = state.threadTopMsgId > 0
                        ? ("/api/rooms/" + urlEncode(state.roomId) + "/messages/" + state.threadTopMsgId + "/comments")
                        : ("/api/rooms/" + urlEncode(state.roomId) + "/messages");
                JSONObject res = client.postJsonRoot(postPath, token, payload);
                JSONObject msgJson = res.optJSONObject("data");
                if (msgJson != null) {
                    int msgId = msgJson.optInt("id", 0);
                    state.rawById.put(msgId, msgJson);
                    String localPath = !TextUtils.isEmpty(params.path) ? params.path : getCachedMediaPathIfExists(msgJson);
                    MessageObject obj = EveVirtualMessageMapper.mapJsonToMessageObject(account, dialogId, msgJson, localPath);
                    state.messagesById.put(msgId, obj);
                    if (localPath == null) {
                        ensureMediaCachedAsync(account, dialogId, msgJson);
                    }
                    boolean scheduled = "scheduled".equals(msgJson.optString("status"));
                    if (!scheduled) {
                        ArrayList<MessageObject> arr = new ArrayList<>(1);
                        arr.add(obj);
                        AndroidUtilities.runOnUIThread(() ->
                                NotificationCenter.getInstance(account).postNotificationName(
                                        NotificationCenter.didReceiveNewMessages,
                                        dialogId,
                                        arr,
                                        false,
                                        ChatActivity.MODE_DEFAULT));
                    }
                }
            } catch (EveBackendClient.BackendException be) {
                EveErrorReporter.report("EveVirtualChatTransport", "sendMessage:" + be.httpStatus, be);
                if (be.httpStatus == 429 || be.httpStatus == 403) {
                    handleSendRejectedOnUi(account, dialogId, be);
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "sendMessage", t);
            }
        });
    }

    private void handleSendRejectedOnUi(int account, long dialogId, @NonNull EveBackendClient.BackendException be) {
        final String msg = !TextUtils.isEmpty(be.getMessage()) ? be.getMessage() : "Message could not be sent";
        int retrySec = 0;
        if (be.httpStatus == 429) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)s").matcher(msg);
            if (m.find()) {
                try {
                    retrySec = Math.max(1, Integer.parseInt(m.group(1)));
                } catch (NumberFormatException ignored) {
                }
            }
            if (retrySec == 0) {
                retrySec = 10;
            }
        }
        final int finalRetrySec = retrySec;
        AndroidUtilities.runOnUIThread(() -> {
            if (finalRetrySec > 0) {
                TLRPC.ChatFull full = MessagesController.getInstance(account).getChatFull(-dialogId);
                if (full instanceof TLRPC.TL_channelFull) {
                    full.slowmode_next_send_date = (int) (System.currentTimeMillis() / 1000L) + finalRetrySec;
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.chatInfoDidLoad, full, 0, false, false);
                }
            }
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    public void openCommentsThread(
            @Nullable BaseFragment host,
            int account,
            long parentDialogId,
            int parentMsgId,
            @Nullable MessageObject parentMessage) {
        if (host == null || host.getParentActivity() == null || parentMsgId <= 0) {
            return;
        }
        String roomId = EveVirtualPeerRegistry.resolveRoomIdForDialog(parentDialogId);
        if (roomId.isEmpty()) {
            roomId = EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID;
        }
        EveVirtualPeerRegistry.RoomDescriptor parentDesc = EveVirtualPeerRegistry.getCachedRoomDescriptor(roomId);
        String title = parentDesc != null ? ("Comments • " + parentDesc.title) : "Comments";
        EveVirtualPeerRegistry.RoomDescriptor threadDesc = new EveVirtualPeerRegistry.RoomDescriptor(
                roomId,
                "group",
                title,
                parentMessage != null && parentMessage.messageOwner != null && !TextUtils.isEmpty(parentMessage.messageOwner.message)
                        ? parentMessage.messageOwner.message
                        : "Discussion thread",
                "",
                "",
                0,
                0,
                0,
                true,
                "",
                "member",
                true,
                0L,
                new EveVirtualPeerRegistry.RoomPermissions(true, true, false, false, false, false, false, false, false),
                parentMsgId);
        EveVirtualPeerRegistry.registerVirtualRoom(account, threadDesc);
        Bundle args = EveVirtualPeerRegistry.buildVirtualRoomChatArgs(threadDesc);
        host.presentFragment(new ChatActivity(args));
    }

    public void forwardMessages(
            int account,
            @Nullable ArrayList<MessageObject> messages,
            long targetDialogId,
            boolean notify,
            int scheduleDate) {
        if (messages == null || messages.isEmpty()) return;
        for (MessageObject src : messages) {
            if (src == null || src.messageOwner == null) continue;
            SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(
                    src.messageOwner.message != null ? src.messageOwner.message : "",
                    targetDialogId,
                    null, null, null, false,
                    src.messageOwner.entities,
                    null, null, notify, scheduleDate, 0, null, false);
            p.path = src.messageOwner.attachPath;
            if (src.messageOwner.media instanceof TLRPC.TL_messageMediaPoll) {
                p.poll = (TLRPC.TL_messageMediaPoll) src.messageOwner.media;
            } else if (src.messageOwner.media instanceof TLRPC.TL_messageMediaDocument) {
                p.document = (TLRPC.TL_document) src.messageOwner.media.document;
            }
            sendMessage(account, p);
        }
    }

    public void editMessage(int account, @NonNull MessageObject messageObject) {
        final long dialogId = messageObject.getDialogId();
        final RoomSessionState state = stateFor(dialogId);
        final int msgId = messageObject.getId();
        if (msgId <= 0) return;

        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject payload = new JSONObject();
                String encodedText = EveVirtualMessageMapper.encodeCustomEmojiMarkup(
                        messageObject.messageOwner.message,
                        messageObject.messageOwner.entities);
                payload.put("text", encodedText);
                payload.put("entities", EveVirtualMessageMapper.serializeNonCustomEntities(messageObject.messageOwner.entities));

                JSONObject res = client.putJsonRoot(
                        "/api/rooms/" + urlEncode(state.roomId) + "/messages/" + msgId,
                        token,
                        payload);
                JSONObject msgJson = res.optJSONObject("data");
                if (msgJson != null) {
                    state.rawById.put(msgId, msgJson);
                    MessageObject updated = EveVirtualMessageMapper.mapJsonToMessageObject(
                            account, dialogId, msgJson, getCachedMediaPathIfExists(msgJson));
                    state.messagesById.put(msgId, updated);
                    ArrayList<MessageObject> arr = new ArrayList<>(1);
                    arr.add(updated);
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.replaceMessagesObjects, dialogId, arr));
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "editMessage", t);
            }
        });
    }

    public void deleteMessages(int account, long dialogId, @Nullable ArrayList<Integer> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return;
        final RoomSessionState state = stateFor(dialogId);
        final ArrayList<Integer> idsCopy = new ArrayList<>(messageIds);
        ioExecutor.execute(() -> {
            ArrayList<Integer> deleted = new ArrayList<>();
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                for (Integer id : idsCopy) {
                    if (id == null || id <= 0) continue;
                    try {
                        client.deleteJsonRoot(
                                "/api/rooms/" + urlEncode(state.roomId) + "/messages/" + id,
                                token);
                        state.messagesById.remove(id);
                        state.rawById.remove(id);
                        deleted.add(id);
                    } catch (Throwable t) {
                        EveErrorReporter.report("EveVirtualChatTransport", "deleteMessage:" + id, t);
                    }
                }
            } finally {
                if (!deleted.isEmpty()) {
                    long channelId = -dialogId;
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.messagesDeleted,
                                    deleted,
                                    channelId,
                                    false,
                                    false,
                                    false,
                                    0));
                }
            }
        });
    }

    public void pinMessage(int account, long dialogId, int msgId, boolean unpin) {
        final RoomSessionState state = stateFor(dialogId);
        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject payload = new JSONObject();
                payload.put("pinned", !unpin);
                JSONObject res = client.postJsonRoot(
                        "/api/rooms/" + urlEncode(state.roomId) + "/messages/" + msgId + "/pin",
                        token,
                        payload);
                JSONObject data = res.optJSONObject("data");
                int nextPinned = data != null ? data.optInt("pinnedMsgId", unpin ? 0 : msgId) : (unpin ? 0 : msgId);
                state.pinnedMsgId = nextPinned;
                AndroidUtilities.runOnUIThread(() -> {
                    JSONObject synth = new JSONObject();
                    try {
                        synth.put("pinnedMsgId", nextPinned);
                    } catch (Exception ignored) {
                    }
                    syncPinnedInfoToUi(account, dialogId, state, synth);
                });
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "pinMessage", t);
            }
        });
    }

    public void sendReaction(
            int account,
            @NonNull MessageObject messageObject,
            @Nullable ReactionsLayoutInBubble.VisibleReaction addedReaction,
            @Nullable Runnable callback) {
        final long dialogId = messageObject.getDialogId();
        final RoomSessionState state = stateFor(dialogId);
        final int msgId = messageObject.getId();
        final String emoji = addedReaction != null && !TextUtils.isEmpty(addedReaction.emojicon)
                ? addedReaction.emojicon
                : "";
        if (msgId <= 0 || emoji.isEmpty()) {
            if (callback != null) AndroidUtilities.runOnUIThread(callback);
            return;
        }
        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject payload = new JSONObject();
                payload.put("emoji", emoji);
                JSONObject res = client.postJsonRoot(
                        "/api/rooms/" + urlEncode(state.roomId) + "/messages/" + msgId + "/react",
                        token,
                        payload);
                JSONObject data = res.optJSONObject("data");
                JSONObject reactionsObj = data != null ? data.optJSONObject("reactions") : null;
                JSONObject cached = state.rawById.get(msgId);
                if (cached != null && reactionsObj != null) {
                    cached.put("reactions", reactionsObj);
                }
                if (reactionsObj != null) {
                    messageObject.messageOwner.reactions = EveVirtualMessageMapper.mapReactions(reactionsObj);
                    if (messageObject.messageOwner.reactions != null) {
                        messageObject.messageOwner.flags |= 1048576;
                    } else {
                        messageObject.messageOwner.flags &= ~1048576;
                    }
                }
                ArrayList<MessageObject> arr = new ArrayList<>(1);
                arr.add(messageObject);
                AndroidUtilities.runOnUIThread(() -> {
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.replaceMessagesObjects, dialogId, arr);
                    if (callback != null) callback.run();
                });
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "sendReaction", t);
                if (callback != null) AndroidUtilities.runOnUIThread(callback);
            }
        });
    }

    public void sendVote(
            int account,
            @NonNull MessageObject messageObject,
            @Nullable ArrayList<TLRPC.PollAnswer> answers,
            @Nullable Runnable finishRunnable) {
        final long dialogId = messageObject.getDialogId();
        final RoomSessionState state = stateFor(dialogId);
        final int msgId = messageObject.getId();
        if (msgId <= 0) {
            if (finishRunnable != null) AndroidUtilities.runOnUIThread(finishRunnable);
            return;
        }
        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject payload = new JSONObject();
                if (answers == null || answers.isEmpty() || answers.get(0) == null || answers.get(0).option == null || answers.get(0).option.length == 0) {
                    payload.put("optionIndex", JSONObject.NULL);
                } else {
                    payload.put("optionIndex", (int) answers.get(0).option[0]);
                }
                JSONObject res = client.postJsonRoot(
                        "/api/rooms/" + urlEncode(state.roomId) + "/messages/" + msgId + "/vote",
                        token,
                        payload);
                JSONObject data = res.optJSONObject("data");
                JSONObject pollObj = data != null ? data.optJSONObject("poll") : null;
                if (pollObj != null) {
                    JSONObject cached = state.rawById.get(msgId);
                    if (cached != null) {
                        cached.put("poll", pollObj);
                    }
                    messageObject.messageOwner.media = EveVirtualMessageMapper.mapPollMedia(msgId, pollObj);
                    ArrayList<MessageObject> arr = new ArrayList<>(1);
                    arr.add(messageObject);
                    AndroidUtilities.runOnUIThread(() -> {
                        NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.updateMessageMedia, messageObject.messageOwner);
                        NotificationCenter.getInstance(account).postNotificationName(
                                NotificationCenter.replaceMessagesObjects, dialogId, arr);
                    });
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "sendVote", t);
            } finally {
                if (finishRunnable != null) {
                    AndroidUtilities.runOnUIThread(finishRunnable);
                }
            }
        });
    }

    public void markReadAndViews(
            int account,
            long dialogId,
            int maxPositiveId,
            @Nullable ArrayList<Integer> viewedIds) {
        final RoomSessionState state = stateFor(dialogId);
        if (maxPositiveId <= 0 && (viewedIds == null || viewedIds.isEmpty())) {
            return;
        }
        final ArrayList<Integer> viewsCopy = viewedIds != null ? new ArrayList<>(viewedIds) : new ArrayList<>();
        ioExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject payload = new JSONObject();
                if (maxPositiveId > 0) {
                    payload.put("lastReadMsgId", maxPositiveId);
                }
                if (!viewsCopy.isEmpty()) {
                    JSONArray arr = new JSONArray();
                    for (int i = 0; i < Math.min(100, viewsCopy.size()); i++) {
                        Integer id = viewsCopy.get(i);
                        if (id != null && id > 0) arr.put(id);
                    }
                    payload.put("viewedMsgIds", arr);
                }
                JSONObject res = client.postJsonRoot(
                        "/api/rooms/" + urlEncode(state.roomId) + "/read",
                        token,
                        payload);
                JSONObject data = res.optJSONObject("data");
                if (data != null) {
                    state.lastReadMsgId = data.optInt("lastReadMsgId", state.lastReadMsgId);
                    JSONObject viewsCounts = data.optJSONObject("viewsCounts");
                    if (viewsCounts != null && viewsCounts.length() > 0) {
                        ArrayList<MessageObject> updated = new ArrayList<>();
                        Iterator<String> keys = viewsCounts.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            try {
                                int mid = Integer.parseInt(k);
                                int views = viewsCounts.optInt(k, 0);
                                MessageObject mo = state.messagesById.get(mid);
                                if (mo != null && mo.messageOwner != null && views > mo.messageOwner.views) {
                                    mo.messageOwner.views = views;
                                    mo.messageOwner.flags |= TLRPC.MESSAGE_FLAG_HAS_VIEWS;
                                    updated.add(mo);
                                }
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        if (!updated.isEmpty()) {
                            AndroidUtilities.runOnUIThread(() ->
                                    NotificationCenter.getInstance(account).postNotificationName(
                                            NotificationCenter.replaceMessagesObjects, dialogId, updated));
                        }
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "markReadAndViews", t);
            }
        });
    }

    public void startDeltaPolling(int account, long dialogId) {
        stopDeltaPolling(dialogId);
        ScheduledFuture<?> future = pollerExecutor.scheduleWithFixedDelay(
                () -> pollDeltaOnce(account, dialogId),
                DELTA_POLL_INTERVAL_MS,
                DELTA_POLL_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
        activePollers.put(dialogId, future);
    }

    public void stopDeltaPolling(long dialogId) {
        ScheduledFuture<?> existing = activePollers.remove(dialogId);
        if (existing != null) {
            existing.cancel(false);
        }
    }

    private void pollDeltaOnce(int account, long dialogId) {
        RoomSessionState state = stateFor(dialogId);
        try {
            String token = fetchTokenSync();
            if (TextUtils.isEmpty(token)) return;
            String path = "/api/rooms/" + urlEncode(state.roomId) + "/events?after=" + state.latestSeq;
            JSONObject root = client.getJsonRoot(path, token);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return;

            long nextSeq = data.optLong("nextAfterSeq", state.latestSeq);
            JSONArray events = data.optJSONArray("events");
            JSONObject messagesById = data.optJSONObject("messagesById");
            int nextPinned = data.optInt("pinnedMsgId", state.pinnedMsgId);
            boolean pinChanged = nextPinned != state.pinnedMsgId;
            if (nextSeq > state.latestSeq) {
                state.latestSeq = nextSeq;
            }
            if ((events == null || events.length() == 0) && !pinChanged) {
                return;
            }

            ArrayList<MessageObject> created = new ArrayList<>();
            ArrayList<MessageObject> replaced = new ArrayList<>();
            ArrayList<Integer> deleted = new ArrayList<>();

            if (events != null) {
                for (int i = 0; i < events.length(); i++) {
                    JSONObject ev = events.optJSONObject(i);
                    if (ev == null) continue;
                    String type = ev.optString("eventType", "");
                    int msgId = ev.optInt("msgId", 0);
                    if (msgId <= 0) continue;

                    if ("message_deleted".equals(type)) {
                        state.messagesById.remove(msgId);
                        state.rawById.remove(msgId);
                        deleted.add(msgId);
                        continue;
                    }

                    JSONObject mJson = messagesById != null ? messagesById.optJSONObject(String.valueOf(msgId)) : null;
                    if (mJson == null) continue;
                    state.rawById.put(msgId, mJson);
                    String localPath = getCachedMediaPathIfExists(mJson);
                    MessageObject obj = EveVirtualMessageMapper.mapJsonToMessageObject(account, dialogId, mJson, localPath);
                    boolean existed = state.messagesById.containsKey(msgId);
                    state.messagesById.put(msgId, obj);
                    if (localPath == null) {
                        ensureMediaCachedAsync(account, dialogId, mJson);
                    }
                    if ("message_created".equals(type) && !existed) {
                        created.add(obj);
                    } else {
                        replaced.add(obj);
                    }
                }
            }

            AndroidUtilities.runOnUIThread(() -> {
                if (!created.isEmpty()) {
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.didReceiveNewMessages,
                            dialogId,
                            created,
                            false,
                            ChatActivity.MODE_DEFAULT);
                }
                if (!replaced.isEmpty()) {
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.replaceMessagesObjects,
                            dialogId,
                            replaced);
                }
                if (!deleted.isEmpty()) {
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.messagesDeleted,
                            deleted,
                            -dialogId,
                            false,
                            false,
                            false,
                            0);
                }
                if (pinChanged) {
                    JSONObject synth = new JSONObject();
                    try {
                        synth.put("pinnedMsgId", nextPinned);
                    } catch (Exception ignored) {
                    }
                    syncPinnedInfoToUi(account, dialogId, state, synth);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static boolean isGifDocument(@NonNull TLRPC.Document doc) {
        if ("image/gif".equalsIgnoreCase(doc.mime_type)) {
            return true;
        }
        if (doc.attributes == null) return false;
        boolean hasAnimated = false;
        boolean hasSticker = false;
        for (TLRPC.DocumentAttribute attr : doc.attributes) {
            if (attr instanceof TLRPC.TL_documentAttributeAnimated) {
                hasAnimated = true;
            } else if (attr instanceof TLRPC.TL_documentAttributeSticker) {
                hasSticker = true;
            }
        }
        return hasAnimated && !hasSticker;
    }

    private static boolean isStickerDocument(@NonNull TLRPC.Document doc) {
        if (doc.attributes == null) return false;
        for (TLRPC.DocumentAttribute attr : doc.attributes) {
            if (attr instanceof TLRPC.TL_documentAttributeSticker) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static byte[] readFileBytes(@NonNull File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = fis.read(buf)) != -1) {
                bos.write(buf, 0, r);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }
}
