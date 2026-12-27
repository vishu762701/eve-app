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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;


import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.eve.admin.EveErrorReporter;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.storage.EveStorage;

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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * EVE Backend transport for virtual peers opened inside original {@link ChatActivity}.
 * Routes history, sends, edits, deletes, pins, reactions, poll votes, search, read states,
 * view counts, media uploads/caching, and 4s live delta sync 100% through EVE Worker `/api/rooms/*`.
 */
public final class EveVirtualChatTransport {

    private static final String SWR_PREFIX = "eve_room_hist_v1_";
    private static final long DELTA_POLL_INTERVAL_MS = 4_000L;

    private static volatile EveVirtualChatTransport instance;

    static final class RoomSessionState {
        final String roomId;
        final int threadTopMsgId;
        final ConcurrentHashMap<Integer, MessageObject> messagesById = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Integer, JSONObject> rawById = new ConcurrentHashMap<>();
        final java.util.Set<Integer> locallySentIds = ConcurrentHashMap.newKeySet();
        final java.util.Set<Integer> cancelledTempIds = ConcurrentHashMap.newKeySet();
        volatile boolean hasCachedSnapshot = false;
        volatile boolean hasSeqCursor = false;
        volatile long latestSeq = 0L;
        volatile long latestCreatedAtMs = 0L;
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
    // R9/R10/R22: Bounded room IO pool (4 daemon threads, max 64 queued tasks) prevents unbounded
    // thread spawning and pending-task heap growth under burst traffic without running IO on UI thread.
    private final AtomicInteger ioThreadSeq = new AtomicInteger(1);
    private final java.util.concurrent.atomic.AtomicLong ioRejectedCount = new java.util.concurrent.atomic.AtomicLong(0L);
    private final ExecutorService ioExecutor = createBoundedIoExecutor();

    private ExecutorService createBoundedIoExecutor() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                4, 4, 60L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "eve-room-io-" + ioThreadSeq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    // R22: Never spill rejected room IO onto Utilities.globalQueue or run inline on caller/UI threads.
                    ioRejectedCount.incrementAndGet();
                    throw new java.util.concurrent.RejectedExecutionException(
                            "eve-room-io executor saturated (active=" + ex.getActiveCount()
                                    + ", queued=" + ex.getQueue().size() + ")");
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * R19/R21: Non-blocking bounded room IO submission policy.
     * Never spills rejected work onto Utilities.globalQueue or executes IO inline on caller/UI threads.
     */
    public static boolean submitBoundedIoTask(
            @NonNull ExecutorService executor,
            @NonNull Runnable task,
            @Nullable Runnable onOverload) {
        try {
            executor.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            if (onOverload != null) {
                onOverload.run();
            }
            return false;
        }
    }

    /**
     * R20/R21: Reserve {@code key} in {@code inFlight} and submit {@code task}; if the executor rejects
     * the submission before the Runnable starts, release {@code key} immediately so retries succeed.
     */
    public static boolean submitMediaDownloadWithReservation(
            @NonNull ExecutorService executor,
            @NonNull java.util.Set<String> inFlight,
            @NonNull String key,
            @NonNull Runnable task,
            @Nullable Runnable onOverload) {
        synchronized (inFlight) {
            if (!inFlight.add(key)) {
                return false;
            }
        }
        boolean accepted = submitBoundedIoTask(executor, task, () -> {
            synchronized (inFlight) {
                inFlight.remove(key);
            }
            if (onOverload != null) {
                onOverload.run();
            }
        });
        return accepted;
    }

    private void executeIoSafely(@NonNull Runnable task) {
        executeIoSafely(task, () -> FileLog.w("EveVirtualChatTransport: ioExecutor saturated — task deferred/dropped safely"));
    }

    private void executeIoSafely(@NonNull Runnable task, @Nullable Runnable onOverload) {
        submitBoundedIoTask(ioExecutor, task, onOverload);
    }

    public long getIoRejectedCount() {
        return ioRejectedCount.get();
    }
    private final ScheduledExecutorService pollerExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "eve-room-poll");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<Long, RoomSessionState> roomStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> activePollers = new ConcurrentHashMap<>();
    private final ExecutorService reactionExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "eve-room-react");
        t.setDaemon(true);
        return t;
    });
    private final HashSet<String> mediaDownloadsInFlight = new HashSet<>();
    private final AtomicInteger tempIdSeq = new AtomicInteger(-2_000_000);
    private final Object tokenLock = new Object();
    private volatile String cachedToken;
    private volatile long cachedTokenExpiresAtMs = 0L;
    private volatile int cachedTokenAccount = -1;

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

    private void invalidateCachedToken() {
        cachedToken = null;
        cachedTokenExpiresAtMs = 0L;
    }

    @Nullable
    private String fetchTokenSync() {
        final int activeAccount = UserConfig.selectedAccount;
        long now = System.currentTimeMillis();
        String existing = cachedToken;
        if (cachedTokenAccount == activeAccount && !TextUtils.isEmpty(existing) && now < cachedTokenExpiresAtMs - 120_000L) {
            return existing;
        }
        synchronized (tokenLock) {
            now = System.currentTimeMillis();
            existing = cachedToken;
            if (cachedTokenAccount == activeAccount && !TextUtils.isEmpty(existing) && now < cachedTokenExpiresAtMs - 120_000L) {
                return existing;
            }
            try {
                EveAuthManager auth = EveAuthManager.getInstance();
                final String[] tokenHolder = new String[1];
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                auth.ensureStudentToken(activeAccount, false, (tok, err) -> {
                    tokenHolder[0] = tok;
                    latch.countDown();
                });
                latch.await(5, TimeUnit.SECONDS);
                String tok = tokenHolder[0];
                if (!TextUtils.isEmpty(tok)) {
                    cachedToken = tok;
                    cachedTokenAccount = activeAccount;
                    cachedTokenExpiresAtMs = now + 50L * 60_000L;
                    return tok;
                }
                cachedToken = null;
                cachedTokenAccount = -1;
                cachedTokenExpiresAtMs = 0L;
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "fetchTokenSync", t);
            }
            return null;
        }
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
        submitMediaDownloadWithReservation(ioExecutor, mediaDownloadsInFlight, mediaUrl, () -> {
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
        }, () -> FileLog.w("EveVirtualChatTransport: ioExecutor saturated — media download deferred"));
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
            executeIoSafely(() -> {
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
            executeIoSafely(() -> {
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

        final boolean isInitialLoad = maxId <= 0 && loadType != 1;
        final String swrKey = SWR_PREFIX + state.roomId;

        boolean paintedFromSwrCache = false;
        boolean hasSeqCursor = false;
        if (isInitialLoad) {
            if (state.hasCachedSnapshot) {
                paintedFromSwrCache = true;
                hasSeqCursor = state.hasSeqCursor;
                final ArrayList<MessageObject> memObjects = new ArrayList<>(state.messagesById.values());
                sortMessagesDescending(memObjects);
                final boolean hasMore = state.hasMore;
                final int lastId = !memObjects.isEmpty() ? memObjects.get(0).getId() : 0;
                final int pinnedId = state.pinnedMsgId;
                AndroidUtilities.runOnUIThread(() -> {
                    if (pinnedId > 0) {
                        JSONObject synth = new JSONObject();
                        try {
                            synth.put("pinnedMsgId", pinnedId);
                        } catch (Exception ignored) {
                        }
                        syncPinnedInfoToUi(account, dialogId, state, synth);
                    }
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.messagesDidLoad,
                            dialogId,
                            memObjects.size(),
                            memObjects,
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
                });
            } else {
                try {
                    String cachedRaw = loadRoomCacheJson(swrKey);
                    if (!TextUtils.isEmpty(cachedRaw)) {
                        JSONObject cachedData = new JSONObject(cachedRaw);
                        if (cachedData.optJSONArray("messages") != null) {
                            paintedFromSwrCache = true;
                            state.hasCachedSnapshot = true;
                            hasSeqCursor = cachedData.has("latestSeq");
                            state.hasSeqCursor = hasSeqCursor;
                            ArrayList<MessageObject> cachedObjects = parseAndStorePage(account, dialogId, state, cachedData, false);
                            boolean hasMore = cachedData.optBoolean("hasMore", false);
                            int lastId = !cachedObjects.isEmpty() ? cachedObjects.get(0).getId() : 0;
                            final JSONObject cachedRoomObj = cachedData.optJSONObject("room");
                            final int cachedPinnedId = state.pinnedMsgId;
                            AndroidUtilities.runOnUIThread(() -> {
                                registerRoomOnUi(account, dialogId, cachedRoomObj);
                                if (cachedPinnedId > 0) {
                                    syncPinnedInfoToUi(account, dialogId, state, cachedData);
                                }
                                NotificationCenter.getInstance(account).postNotificationName(
                                        NotificationCenter.messagesDidLoad,
                                        dialogId,
                                        cachedObjects.size(),
                                        cachedObjects,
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
                            });
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        final boolean hadSwrPaint = paintedFromSwrCache;
        final boolean hadSeqCursor = hasSeqCursor;

        executeIoSafely(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) {
                    if (!hadSwrPaint) {
                        postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                    }
                    return;
                }
                if (hadSwrPaint) {
                    if (hadSeqCursor) {
                        fetchAndApplyDelta(account, dialogId, state, token, count, true);
                    } else {
                        fetchFullPageAndDiff(account, dialogId, state, token, count);
                    }
                    return;
                }

                StringBuilder path = new StringBuilder("/api/rooms/")
                        .append(urlEncode(state.roomId))
                        .append("/messages?limit=")
                        .append(Math.max(10, Math.min(100, count > 0 ? count : 50)));
                if (maxId > 0) {
                    if (loadType == 1) {
                        path.append("&afterId=").append(maxId);
                    } else {
                        path.append("&beforeId=").append(maxId);
                    }
                }
                JSONObject root = getJsonWithAuthRetry(path.toString(), token);
                JSONObject data = root.optJSONObject("data");
                if (data == null) {
                    postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                    return;
                }

                if (isInitialLoad) {
                    state.hasCachedSnapshot = true;
                    state.hasSeqCursor = data.has("latestSeq");
                    saveRoomCacheJson(swrKey, data.toString());
                }

                ArrayList<MessageObject> objects = parseAndStorePage(account, dialogId, state, data, true);
                boolean hasMore = data.optBoolean("hasMore", false);
                int lastId = !objects.isEmpty() ? objects.get(0).getId() : 0;
                final JSONObject roomObj = data.optJSONObject("room");

                AndroidUtilities.runOnUIThread(() -> {
                    registerRoomOnUi(account, dialogId, roomObj);
                    if (isInitialLoad || state.pinnedMsgId > 0) {
                        syncPinnedInfoToUi(account, dialogId, state, data);
                    }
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
                });
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "loadMessages", t);
                if (!hadSwrPaint) {
                    postEmptyMessagesLoaded(account, dialogId, count, maxId, classGuid, loadType, loadIndex, mode);
                }
            }
        });
    }

    private JSONObject getJsonWithAuthRetry(@NonNull String path, @NonNull String token) throws Exception {
        try {
            return client.getJsonRoot(path, token);
        } catch (EveBackendClient.BackendException authRetry) {
            if (authRetry.httpStatus == 401) {
                invalidateCachedToken();
                String fresh = fetchTokenSync();
                if (!TextUtils.isEmpty(fresh)) {
                    return client.getJsonRoot(path, fresh);
                }
            }
            throw authRetry;
        }
    }

    private JSONObject postJsonWithAuthRetry(
            @NonNull String path,
            @NonNull String token,
            @NonNull JSONObject payload) throws Exception {
        try {
            return client.postJsonRoot(path, token, payload);
        } catch (EveBackendClient.BackendException authRetry) {
            if (authRetry.httpStatus == 401) {
                invalidateCachedToken();
                String fresh = fetchTokenSync();
                if (!TextUtils.isEmpty(fresh)) {
                    return client.postJsonRoot(path, fresh, payload);
                }
            }
            throw authRetry;
        }
    }

    private void fetchAndApplyDelta(
            int account,
            long dialogId,
            @NonNull RoomSessionState state,
            @NonNull String token,
            int fallbackLimit,
            boolean allowFullFallback) throws Exception {
        String path = "/api/rooms/" + urlEncode(state.roomId) + "/events?after=" + state.latestSeq + "&limit=50";
        JSONObject root = getJsonWithAuthRetry(path, token);
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            return;
        }
        JSONArray events = data.optJSONArray("events");
        long serverLatestSeq = data.optLong("latestSeq", state.latestSeq);
        long nextAfterSeq = data.optLong("nextAfterSeq", serverLatestSeq);
        if (allowFullFallback && ((events != null && events.length() >= 50) || nextAfterSeq < serverLatestSeq)) {
            fetchFullPageAndDiff(account, dialogId, state, token, fallbackLimit);
            return;
        }
        applyDeltaData(account, dialogId, state, data);
    }

    private void fetchFullPageAndDiff(
            int account,
            long dialogId,
            @NonNull RoomSessionState state,
            @NonNull String token,
            int count) throws Exception {
        String path = "/api/rooms/" + urlEncode(state.roomId)
                + "/messages?limit=" + Math.max(10, Math.min(100, count > 0 ? count : 50));
        JSONObject root = getJsonWithAuthRetry(path, token);
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            return;
        }
        HashSet<Integer> prevIds = new HashSet<>(state.messagesById.keySet());
        HashMap<Integer, String> prevRawStrs = new HashMap<>(state.rawById.size());
        int maxPrevId = 0;
        int minPrevId = Integer.MAX_VALUE;
        int maxPrevDate = 0;
        for (Integer pid : prevIds) {
            if (pid == null || pid <= 0) continue;
            if (pid > maxPrevId) maxPrevId = pid;
            if (pid < minPrevId) minPrevId = pid;
            MessageObject prevMo = state.messagesById.get(pid);
            if (prevMo != null && prevMo.messageOwner != null && prevMo.messageOwner.date > maxPrevDate) {
                maxPrevDate = prevMo.messageOwner.date;
            }
            JSONObject prevJson = state.rawById.get(pid);
            if (prevJson != null) {
                prevRawStrs.put(pid, prevJson.toString());
            }
        }
        int prevPinnedId = state.pinnedMsgId;
        state.hasCachedSnapshot = true;
        state.hasSeqCursor = data.has("latestSeq");
        saveRoomCacheJson(SWR_PREFIX + state.roomId, data.toString());

        ArrayList<MessageObject> objects = parseAndStorePage(account, dialogId, state, data, true);
        boolean hasMore = data.optBoolean("hasMore", false);
        int nextPinnedId = data.optInt("pinnedMsgId", 0);
        final JSONObject roomObj = data.optJSONObject("room");

        if (objects.isEmpty() && !prevIds.isEmpty()) {
            state.messagesById.clear();
            state.rawById.clear();
            state.locallySentIds.clear();
            state.pinnedMsgId = 0;
            AndroidUtilities.runOnUIThread(() -> {
                registerRoomOnUi(account, dialogId, roomObj);
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.historyCleared,
                        dialogId,
                        Integer.MAX_VALUE);
            });
            return;
        }

        final HashSet<Integer> networkIds = new HashSet<>();
        int minNetworkId = Integer.MAX_VALUE;
        final ArrayList<MessageObject> newlyArrived = new ArrayList<>();
        final ArrayList<MessageObject> updatedExisting = new ArrayList<>();
        for (MessageObject mo : objects) {
            int mid = mo.getId();
            networkIds.add(mid);
            if (mid < minNetworkId) minNetworkId = mid;
            if (prevIds.contains(mid)) {
                JSONObject newJson = state.rawById.get(mid);
                String newRawStr = newJson != null ? newJson.toString() : null;
                if (!TextUtils.equals(prevRawStrs.get(mid), newRawStr)) {
                    updatedExisting.add(mo);
                }
            } else {
                int d = mo.messageOwner != null ? mo.messageOwner.date : 0;
                if (prevIds.isEmpty() || d > maxPrevDate || (d == maxPrevDate && mid > maxPrevId) || mid >= minPrevId) {
                    newlyArrived.add(mo);
                }
            }
        }
        final ArrayList<Integer> deletedIds = new ArrayList<>();
        for (Integer prevId : prevIds) {
            if (prevId != null && prevId > 0 && !networkIds.contains(prevId) && (!hasMore || prevId >= minNetworkId)) {
                deletedIds.add(prevId);
                state.messagesById.remove(prevId);
                state.rawById.remove(prevId);
            }
        }
        final boolean pinChanged = nextPinnedId != prevPinnedId;
        sortMessagesAscending(newlyArrived);

        if (newlyArrived.isEmpty() && updatedExisting.isEmpty() && deletedIds.isEmpty() && !pinChanged && roomObj == null) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            registerRoomOnUi(account, dialogId, roomObj);
            if (pinChanged) {
                syncPinnedInfoToUi(account, dialogId, state, data);
            }
            if (!deletedIds.isEmpty()) {
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.messagesDeleted,
                        deletedIds,
                        -dialogId,
                        false,
                        false,
                        false,
                        0);
            }
            if (!updatedExisting.isEmpty()) {
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.replaceMessagesObjects,
                        dialogId,
                        updatedExisting);
            }
            if (!newlyArrived.isEmpty()) {
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.didReceiveNewMessages,
                        dialogId,
                        newlyArrived,
                        false,
                        ChatActivity.MODE_DEFAULT);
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
        EveVirtualPeerRegistry.RoomDescriptor prev = EveVirtualPeerRegistry.getCachedRoomDescriptor(
                EveVirtualPeerRegistry.resolveRoomIdForDialog(dialogId));
        EveVirtualPeerRegistry.RoomDescriptor desc = EveVirtualPeerRegistry.RoomDescriptor.fromJson(roomObj);
        boolean settingsChanged = prev == null
                || prev.hideDateHeaders != desc.hideDateHeaders
                || !TextUtils.equals(prev.chatTheme, desc.chatTheme)
                || !TextUtils.equals(prev.wallpaperUrl, desc.wallpaperUrl);
        EveVirtualPeerRegistry.registerVirtualRoom(account, desc);
        if (settingsChanged) {
            long chatId = dialogId < 0 ? -dialogId : dialogId;
            TLRPC.ChatFull full = MessagesController.getInstance(account).getChatFull(chatId);
            if (full != null) {
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.chatInfoDidLoad,
                        full,
                        0,
                        false,
                        false);
            }
        }
    }

    private static void sortMessagesDescending(@NonNull ArrayList<MessageObject> objects) {
        objects.sort((a, b) -> {
            int dateA = a != null && a.messageOwner != null ? a.messageOwner.date : 0;
            int dateB = b != null && b.messageOwner != null ? b.messageOwner.date : 0;
            if (dateA != dateB) {
                return Integer.compare(dateB, dateA);
            }
            int idA = a != null ? a.getId() : 0;
            int idB = b != null ? b.getId() : 0;
            return Integer.compare(idB, idA);
        });
    }

    private static void sortMessagesAscending(@NonNull ArrayList<MessageObject> objects) {
        objects.sort((a, b) -> {
            int dateA = a != null && a.messageOwner != null ? a.messageOwner.date : 0;
            int dateB = b != null && b.messageOwner != null ? b.messageOwner.date : 0;
            if (dateA != dateB) {
                return Integer.compare(dateA, dateB);
            }
            int idA = a != null ? a.getId() : 0;
            int idB = b != null ? b.getId() : 0;
            return Integer.compare(idA, idB);
        });
    }

    private static void updateLatestTimestamp(@NonNull RoomSessionState state, @NonNull JSONObject mJson, @NonNull MessageObject obj) {
        long createdAtMs = mJson.optLong("createdAt", 0L);
        if (createdAtMs > state.latestCreatedAtMs) {
            state.latestCreatedAtMs = createdAtMs;
        }
        if (obj.messageOwner != null) {
            long msFromDate = (long) obj.messageOwner.date * 1000L;
            if (msFromDate > state.latestCreatedAtMs) {
                state.latestCreatedAtMs = msFromDate;
            }
        }
    }

    private void ensureStickerDocumentResolvedAsync(int account, long dialogId, @NonNull JSONObject msgJson, @NonNull MessageObject obj) {
        if (!"sticker".equals(msgJson.optString("mediaType", "")) || ApplicationLoader.applicationContext == null) {
            return;
        }
        try {
            if (!UserConfig.getInstance(account).isClientActivated()) {
                return;
            }
            TLRPC.Document currentDoc = obj.getDocument();
            if (currentDoc != null && !currentDoc.thumbs.isEmpty() && !(currentDoc.thumbs.get(0) instanceof TLRPC.TL_photoSizeEmpty)) {
                return;
            }
            JSONObject meta = msgJson.optJSONObject("mediaMeta");
            if (meta == null) return;
            String setIdStr = meta.optString("setId", meta.optString("stickerSetId", ""));
            String setHashStr = meta.optString("setAccessHash", meta.optString("stickerSetAccessHash", "0"));
            String docIdStr = meta.optString("docId", meta.optString("stickerDocId", "0"));
            final long docId = Long.parseLong(docIdStr);
            if (TextUtils.isEmpty(setIdStr) || docId == 0L) return;
            TLRPC.TL_inputStickerSetID inputSet = new TLRPC.TL_inputStickerSetID();
            inputSet.id = Long.parseLong(setIdStr);
            inputSet.access_hash = TextUtils.isEmpty(setHashStr) ? 0L : Long.parseLong(setHashStr);
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    MediaDataController.getInstance(account).getStickerSet(inputSet, null, false, set -> {
                        if (set == null || set.documents == null) return;
                        TLRPC.Document matched = null;
                        for (int i = 0; i < set.documents.size(); i++) {
                            TLRPC.Document d = set.documents.get(i);
                            if (d != null && d.id == docId) {
                                matched = d;
                                break;
                            }
                        }
                        if (matched != null && obj.messageOwner != null && obj.messageOwner.media instanceof TLRPC.TL_messageMediaDocument) {
                            obj.messageOwner.media.document = matched;
                            obj.setType();
                            ArrayList<MessageObject> arr = new ArrayList<>(1);
                            arr.add(obj);
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.updateMessageMedia, obj.messageOwner);
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.replaceMessagesObjects, dialogId, arr);
                        }
                    });
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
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
        sortMessagesDescending(objects);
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
                updateLatestTimestamp(state, mJson, obj);
                state.messagesById.put(msgId, obj);
                objects.add(obj);
                if (triggerMediaDownloads) {
                    if (localPath == null) {
                        ensureMediaCachedAsync(account, dialogId, mJson);
                    }
                    ensureStickerDocumentResolvedAsync(account, dialogId, mJson, obj);
                }
            }
        }
        sortMessagesDescending(objects);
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
        if (state.hasCachedSnapshot) {
            if (state.pinnedMsgId <= 0) {
                return;
            }
            if (state.messagesById.containsKey(state.pinnedMsgId)) {
                JSONObject synth = new JSONObject();
                try {
                    synth.put("pinnedMsgId", state.pinnedMsgId);
                } catch (Exception ignored) {
                }
                Runnable post = () -> syncPinnedInfoToUi(account, dialogId, state, synth);
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    post.run();
                } else {
                    AndroidUtilities.runOnUIThread(post);
                }
                return;
            }
        }
        executeIoSafely(() -> {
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

        executeIoSafely(() -> {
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
        if (EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID.equals(state.roomId)
                && !EveVirtualPeerRegistry.isCurrentUserRoomAdmin()) {
            return;
        }
        final boolean isScheduled = params.scheduleDate > 0;
        final JSONObject payload = new JSONObject();
        final String localPath = !TextUtils.isEmpty(params.path) ? params.path : null;
        String fileInferredType = null;
        String fileMime = null;
        String fileName = null;
        long fileSizeBytes = 0L;

        try {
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
            if (isScheduled) {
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
                String docIdStr = String.valueOf(params.document.id);
                String accessHashStr = String.valueOf(params.document.access_hash);
                int dcId = Math.max(1, params.document.dc_id);
                String mime = !TextUtils.isEmpty(params.document.mime_type) ? params.document.mime_type : "application/x-tgsticker";
                long docSize = Math.max(4096L, params.document.size);
                int w = 512;
                int h = 512;
                String emoji = "\u2728";
                String setIdStr = "";
                String setHashStr = "";
                for (TLRPC.DocumentAttribute attr : params.document.attributes) {
                    if (attr instanceof TLRPC.TL_documentAttributeSticker) {
                        emoji = attr.alt != null ? attr.alt : "\u2728";
                        if (attr.stickerset instanceof TLRPC.TL_inputStickerSetID) {
                            setIdStr = String.valueOf(attr.stickerset.id);
                            setHashStr = String.valueOf(attr.stickerset.access_hash);
                        }
                    } else if (attr instanceof TLRPC.TL_documentAttributeImageSize) {
                        if (attr.w > 0) w = attr.w;
                        if (attr.h > 0) h = attr.h;
                    }
                }
                String fileRefB64 = params.document.file_reference != null && params.document.file_reference.length > 0
                        ? android.util.Base64.encodeToString(params.document.file_reference, android.util.Base64.NO_WRAP)
                        : "";
                meta.put("docId", docIdStr);
                meta.put("accessHash", accessHashStr);
                meta.put("dcId", dcId);
                meta.put("mimeType", mime);
                meta.put("size", docSize);
                meta.put("w", w);
                meta.put("h", h);
                meta.put("emoji", emoji);
                if (!setIdStr.isEmpty()) {
                    meta.put("setId", setIdStr);
                    meta.put("setAccessHash", setHashStr);
                }
                if (!fileRefB64.isEmpty()) {
                    meta.put("fileReferenceBase64", fileRefB64);
                }
                meta.put("stickerDocId", docIdStr);
                meta.put("stickerAccessHash", accessHashStr);
                meta.put("stickerDcId", dcId);
                meta.put("stickerMimeType", mime);
                meta.put("stickerEmoji", emoji);
                if (!setIdStr.isEmpty()) {
                    meta.put("stickerSetId", setIdStr);
                    meta.put("stickerSetAccessHash", setHashStr);
                }
                payload.put("mediaMeta", meta);
            } else if (!TextUtils.isEmpty(localPath)) {
                File f = new File(localPath);
                if (f.exists() && f.isFile()) {
                    boolean isGif = (params.document != null && isGifDocument(params.document))
                            || localPath.toLowerCase().endsWith(".gif");
                    fileInferredType = params.photo != null ? "photo"
                            : (isGif ? "gif"
                            : (params.videoEditedInfo != null ? "video"
                            : (params.document != null && org.telegram.messenger.MessageObject.isVoiceDocument(params.document) ? "voice" : "file")));
                    fileMime = params.document != null && !TextUtils.isEmpty(params.document.mime_type)
                            ? params.document.mime_type
                            : ("photo".equals(fileInferredType) ? "image/jpeg" : "gif".equals(fileInferredType) ? "image/gif" : "video".equals(fileInferredType) ? "video/mp4" : "voice".equals(fileInferredType) ? "audio/ogg" : "application/octet-stream");
                    fileName = f.getName();
                    fileSizeBytes = f.length();
                    payload.put("mediaType", fileInferredType);
                    JSONObject previewMeta = new JSONObject();
                    previewMeta.put("mimeType", fileMime);
                    previewMeta.put("sizeBytes", fileSizeBytes);
                    previewMeta.put("fileName", fileName);
                    payload.put("mediaMeta", previewMeta);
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
        } catch (Throwable ignored) {
        }

        final int tempId = isScheduled ? 0 : tempIdSeq.decrementAndGet();
        if (tempId < 0) {
            try {
                JSONObject optJson = new JSONObject(payload.toString());
                optJson.put("id", tempId);
                optJson.put("roomId", state.roomId);
                long optCreatedMs = Math.max(System.currentTimeMillis(), state.latestCreatedAtMs);
                optJson.put("createdAt", optCreatedMs);
                String activeUid = EveAuthManager.getInstance().getActiveUidSync();
                if (!TextUtils.isEmpty(activeUid)) {
                    optJson.put("senderUid", activeUid);
                }
                if (params.replyToMsg != null && params.replyToMsg.getId() > 0) {
                    JSONObject rp = new JSONObject();
                    rp.put("id", params.replyToMsg.getId());
                    CharSequence rt = !TextUtils.isEmpty(params.replyToMsg.messageText) ? params.replyToMsg.messageText : params.replyToMsg.caption;
                    rp.put("text", rt != null ? rt.toString() : "");
                    optJson.put("replyPreview", rp);
                }
                MessageObject optObj = EveVirtualMessageMapper.mapJsonToMessageObject(account, dialogId, optJson, localPath);
                optObj.wasJustSent = true;
                optObj.sendAnimationData = params.sendAnimationData;
                if (optObj.messageOwner != null) {
                    optObj.messageOwner.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING;
                }
                state.messagesById.put(tempId, optObj);
                ArrayList<MessageObject> arr = new ArrayList<>(1);
                arr.add(optObj);
                Runnable postOpt = () -> NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.didReceiveNewMessages,
                        dialogId,
                        arr,
                        false,
                        ChatActivity.MODE_DEFAULT);
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    postOpt.run();
                } else {
                    AndroidUtilities.runOnUIThread(postOpt);
                }
            } catch (Throwable ignored) {
            }
        }

        final String finalInferredType = fileInferredType;
        final String finalMime = fileMime;
        executeIoSafely(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) {
                    rollbackOptimisticSend(account, dialogId, state, tempId, null);
                    return;
                }
                if (!TextUtils.isEmpty(localPath) && finalInferredType != null) {
                    File file = new File(localPath);
                    if (file.exists() && file.isFile()) {
                        byte[] bytes = readFileBytes(file);
                        if (bytes != null && bytes.length > 0) {
                            JSONObject uploadPayload = new JSONObject();
                            uploadPayload.put("mediaType", finalInferredType);
                            uploadPayload.put("mimeType", finalMime);
                            uploadPayload.put("fileName", file.getName());
                            uploadPayload.put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
                            JSONObject upRes = client.postJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/media", token, uploadPayload);
                            JSONObject upData = upRes.optJSONObject("data");
                            if (upData != null) {
                                payload.put("mediaType", finalInferredType);
                                payload.put("mediaUrl", upData.optString("url", ""));
                                JSONObject meta = new JSONObject();
                                meta.put("mediaKey", upData.optString("mediaKey", ""));
                                meta.put("mimeType", upData.optString("mimeType", finalMime));
                                meta.put("sizeBytes", upData.optLong("sizeBytes", bytes.length));
                                meta.put("fileName", file.getName());
                                payload.put("mediaMeta", meta);
                            }
                        }
                    }
                }

                String postPath = state.threadTopMsgId > 0
                        ? ("/api/rooms/" + urlEncode(state.roomId) + "/messages/" + state.threadTopMsgId + "/comments")
                        : ("/api/rooms/" + urlEncode(state.roomId) + "/messages");
                JSONObject res;
                try {
                    res = client.postJsonRoot(postPath, token, payload);
                } catch (EveBackendClient.BackendException authRetry) {
                    if (authRetry.httpStatus == 401) {
                        invalidateCachedToken();
                        String fresh = fetchTokenSync();
                        if (TextUtils.isEmpty(fresh)) throw authRetry;
                        res = client.postJsonRoot(postPath, fresh, payload);
                    } else {
                        throw authRetry;
                    }
                }
                JSONObject msgJson = res.optJSONObject("data");
                if (msgJson != null) {
                    int msgId = msgJson.optInt("id", 0);
                    if (tempId < 0) {
                        state.messagesById.remove(tempId);
                        if (state.cancelledTempIds.remove(tempId)) {
                            if (msgId > 0) {
                                try {
                                    client.deleteJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/messages/" + msgId, token);
                                } catch (Throwable ignored) {
                                }
                            }
                            return;
                        }
                    }
                    state.locallySentIds.add(msgId);
                    state.rawById.put(msgId, msgJson);
                    MessageObject obj = EveVirtualMessageMapper.mapJsonToMessageObject(account, dialogId, msgJson, localPath);
                    boolean scheduled = "scheduled".equals(msgJson.optString("status"));
                    if (!scheduled && obj.messageOwner != null) {
                        obj.messageOwner.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
                        int latestSec = (int) (state.latestCreatedAtMs / 1000L);
                        if (obj.messageOwner.date < latestSec) {
                            obj.messageOwner.date = latestSec;
                        }
                        updateLatestTimestamp(state, msgJson, obj);
                    }
                    state.messagesById.put(msgId, obj);
                    if (localPath == null) {
                        ensureMediaCachedAsync(account, dialogId, msgJson);
                    }
                    ensureStickerDocumentResolvedAsync(account, dialogId, msgJson, obj);
                    if (!scheduled) {
                        upsertSwrMessage(state.roomId, msgJson);
                        if (tempId < 0 && obj.messageOwner != null) {
                            AndroidUtilities.runOnUIThread(() ->
                                    NotificationCenter.getInstance(account).postNotificationName(
                                            NotificationCenter.messageReceivedByServer,
                                            tempId,
                                            msgId,
                                            obj.messageOwner,
                                            dialogId,
                                            0L,
                                            0,
                                            false));
                        } else {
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
                } else {
                    rollbackOptimisticSend(account, dialogId, state, tempId, null);
                }
            } catch (EveBackendClient.BackendException be) {
                EveErrorReporter.report("EveVirtualChatTransport", "sendMessage:" + be.httpStatus, be);
                rollbackOptimisticSend(account, dialogId, state, tempId, be);
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "sendMessage", t);
                rollbackOptimisticSend(account, dialogId, state, tempId, null);
            }
        }, () -> {
            // R16: Never let an optimistic send disappear silently when ioExecutor rejects submission.
            FileLog.w("EveVirtualChatTransport: ioExecutor saturated — rolling back optimistic send");
            rollbackOptimisticSend(account, dialogId, state, tempId, null);
        });
    }

    private void rollbackOptimisticSend(
            int account,
            long dialogId,
            @NonNull RoomSessionState state,
            int tempId,
            @Nullable EveBackendClient.BackendException be) {
        if (tempId < 0) {
            state.messagesById.remove(tempId);
            ArrayList<Integer> del = new ArrayList<>(1);
            del.add(tempId);
            AndroidUtilities.runOnUIThread(() ->
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.messagesDeleted,
                            del,
                            -dialogId,
                            false,
                            false,
                            false,
                            0));
        }
        if (be != null && (be.httpStatus == 429 || be.httpStatus == 403)) {
            handleSendRejectedOnUi(account, dialogId, be);
        } else if (be != null || tempId < 0) {
            final String errMsg = be != null && !TextUtils.isEmpty(be.getMessage()) ? be.getMessage() : "Message could not be sent";
            AndroidUtilities.runOnUIThread(() -> showSendErrorBulletin(errMsg));
        }
    }

    private static void showSendErrorBulletin(@NonNull String message) {
        try {
            if (LaunchActivity.getSafeLastFragment() != null) {
                BulletinFactory.global().createErrorBulletin(message).show();
            }
        } catch (Throwable ignored) {
            // Headless JVM/Robolectric tests run without an attached Android window.
        }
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
            showSendErrorBulletin(msg);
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
        org.telegram.ui.eve.admin.EveAdminUiChrome.safePresentFragment(host, new ChatActivity(args));
    }

    public static boolean hasVirtualSourceMessages(@Nullable ArrayList<MessageObject> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        for (int i = 0; i < messages.size(); i++) {
            MessageObject m = messages.get(i);
            if (m != null && EveVirtualPeerRegistry.isVirtualDialogId(m.getDialogId())) {
                return true;
            }
        }
        return false;
    }

    public void forwardVirtualMessagesToRealPeer(
            int account,
            @Nullable ArrayList<MessageObject> messages,
            long targetPeer,
            @Nullable MessageObject replyToTopMsg,
            boolean notify,
            int scheduleDate,
            int scheduleRepeatPeriod,
            long monoForumPeerId,
            @Nullable org.telegram.messenger.MessageSuggestionParams suggestionParams) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        SendMessagesHelper helper = SendMessagesHelper.getInstance(account);
        org.telegram.messenger.AccountInstance accountInstance = org.telegram.messenger.AccountInstance.getInstance(account);
        for (int i = 0; i < messages.size(); i++) {
            MessageObject src = messages.get(i);
            if (src == null || src.messageOwner == null) {
                continue;
            }
            if (EveVirtualPeerRegistry.isVirtualDialogId(src.getDialogId())
                    && EveVirtualUiHelper.isForwardBlockedForMessage(src.getDialogId(), src)) {
                continue;
            }
            String text = src.messageOwner.message != null ? src.messageOwner.message : "";
            ArrayList<TLRPC.MessageEntity> entities = src.messageOwner.entities;
            TLRPC.MessageMedia media = src.messageOwner.media;
            if (media instanceof TLRPC.TL_messageMediaPoll && ((TLRPC.TL_messageMediaPoll) media).poll != null) {
                TLRPC.TL_messageMediaPoll srcPoll = (TLRPC.TL_messageMediaPoll) media;
                TLRPC.TL_messageMediaPoll cleanPoll = new TLRPC.TL_messageMediaPoll();
                TLRPC.TL_poll pollCopy = new TLRPC.TL_poll();
                pollCopy.question = srcPoll.poll.question;
                pollCopy.answers = new ArrayList<>(srcPoll.poll.answers);
                pollCopy.closed = false;
                pollCopy.public_voters = srcPoll.poll.public_voters;
                pollCopy.multiple_choice = srcPoll.poll.multiple_choice;
                pollCopy.quiz = srcPoll.poll.quiz;
                pollCopy.flags = srcPoll.poll.flags & ~1;
                cleanPoll.poll = pollCopy;
                cleanPoll.results = new TLRPC.TL_pollResults();
                SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(
                        cleanPoll, targetPeer, null, replyToTopMsg, null, null, notify, scheduleDate, scheduleRepeatPeriod);
                p.monoForumPeer = monoForumPeerId;
                p.suggestionParams = suggestionParams;
                helper.sendMessage(p);
                continue;
            }
            String localPath = src.messageOwner.attachPath;
            boolean hasLocalFile = !TextUtils.isEmpty(localPath) && new File(localPath).exists();
            if (media instanceof TLRPC.TL_messageMediaPhoto && hasLocalFile) {
                SendMessagesHelper.prepareSendingPhoto(
                        accountInstance, localPath, null, targetPeer, null, replyToTopMsg, null,
                        text, entities, null, null, 0, null, notify, scheduleDate, 0, null);
                continue;
            }
            if (media instanceof TLRPC.TL_messageMediaDocument && hasLocalFile) {
                String mime = media.document != null && !TextUtils.isEmpty(media.document.mime_type)
                        ? media.document.mime_type : "application/octet-stream";
                SendMessagesHelper.prepareSendingDocument(
                        accountInstance, localPath, localPath, null, text, mime, targetPeer,
                        null, replyToTopMsg, null, null, null, notify, scheduleDate, null, null, false);
                continue;
            }
            TLRPC.WebPage webPage = media instanceof TLRPC.TL_messageMediaWebPage ? media.webpage : null;
            String mediaUrl = src.messageOwner.params != null ? src.messageOwner.params.get("eve_media_url") : null;
            if (!hasLocalFile && !TextUtils.isEmpty(mediaUrl)) {
                final boolean isPhoto = media instanceof TLRPC.TL_messageMediaPhoto;
                final String mime = (media instanceof TLRPC.TL_messageMediaDocument && media.document != null && !TextUtils.isEmpty(media.document.mime_type))
                        ? media.document.mime_type : (isPhoto ? "image/jpeg" : "application/octet-stream");
                final String fileName = (media instanceof TLRPC.TL_messageMediaDocument && media.document != null)
                        ? org.telegram.messenger.FileLoader.getDocumentFileName(media.document) : "";
                executeIoSafely(() -> {
                    File downloaded = downloadMediaBlockingForForward(mediaUrl, mime, fileName);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (downloaded != null && downloaded.exists() && downloaded.length() > 0L) {
                            String path = downloaded.getAbsolutePath();
                            if (isPhoto) {
                                SendMessagesHelper.prepareSendingPhoto(
                                        accountInstance, path, null, targetPeer, null, replyToTopMsg, null,
                                        text, entities, null, null, 0, null, notify, scheduleDate, 0, null);
                            } else {
                                SendMessagesHelper.prepareSendingDocument(
                                        accountInstance, path, path, null, text, mime, targetPeer,
                                        null, replyToTopMsg, null, null, null, notify, scheduleDate, null, null, false);
                            }
                        } else {
                            String fallback = TextUtils.isEmpty(text) ? mediaUrl : (text + "\n" + mediaUrl);
                            SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(
                                    fallback, targetPeer, null, replyToTopMsg, webPage, true, entities,
                                    null, null, notify, scheduleDate, scheduleRepeatPeriod, null, false);
                            p.monoForumPeer = monoForumPeerId;
                            p.suggestionParams = suggestionParams;
                            helper.sendMessage(p);
                        }
                    });
                });
                continue;
            }
            if (!TextUtils.isEmpty(text) || webPage != null) {
                SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(
                        text, targetPeer, null, replyToTopMsg, webPage, webPage != null, entities,
                        null, null, notify, scheduleDate, scheduleRepeatPeriod, null, false);
                p.monoForumPeer = monoForumPeerId;
                p.suggestionParams = suggestionParams;
                helper.sendMessage(p);
            }
        }
    }

    @Nullable
    private File downloadMediaBlockingForForward(@NonNull String mediaUrl, @Nullable String mimeType, @Nullable String fileName) {
        File target = resolveCachedMediaFile(mediaUrl, mimeType, fileName);
        if (target == null) {
            return null;
        }
        if (target.exists() && target.length() > 0L) {
            return target;
        }
        HttpURLConnection conn = null;
        File tmp = new File(target.getParentFile(), target.getName() + ".fwd.tmp");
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
            if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                }
                if (tmp.length() > 0L && tmp.renameTo(target)) {
                    return target;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (tmp.exists()) {
                tmp.delete();
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
        return target.exists() && target.length() > 0L ? target : null;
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

        executeIoSafely(() -> {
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
                    persistSwrState(state);
                    ArrayList<MessageObject> arr = new ArrayList<>(1);
                    arr.add(updated);
                    AndroidUtilities.runOnUIThread(() ->
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.replaceMessagesObjects, dialogId, arr));
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "editMessage", t);
            }
        }, () -> AndroidUtilities.runOnUIThread(() -> showSendErrorBulletin("Connection busy — message edit was not saved. Please retry.")));
    }

    public void deleteMessages(int account, long dialogId, @Nullable ArrayList<Integer> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return;
        final RoomSessionState state = stateFor(dialogId);
        final ArrayList<Integer> optimisticDeleted = new ArrayList<>(messageIds.size());
        final ArrayList<Integer> serverIds = new ArrayList<>(messageIds.size());
        for (Integer id : messageIds) {
            if (id == null || id == 0) continue;
            optimisticDeleted.add(id);
            state.messagesById.remove(id);
            state.rawById.remove(id);
            state.locallySentIds.remove(id);
            if (id < 0) {
                state.cancelledTempIds.add(id);
            } else {
                serverIds.add(id);
            }
        }
        if (optimisticDeleted.isEmpty()) return;

        final long channelId = -dialogId;
        Runnable postUi = () -> NotificationCenter.getInstance(account).postNotificationName(
                NotificationCenter.messagesDeleted,
                optimisticDeleted,
                channelId,
                false,
                false,
                false,
                0);
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            postUi.run();
        } else {
            AndroidUtilities.runOnUIThread(postUi);
        }

        if (serverIds.isEmpty()) {
            return;
        }
        executeIoSafely(() -> {
            removeSwrMessages(state.roomId, serverIds);
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                for (Integer id : serverIds) {
                    if (id == null || id <= 0) continue;
                    try {
                        client.deleteJsonRoot(
                                "/api/rooms/" + urlEncode(state.roomId) + "/messages/" + id,
                                token);
                    } catch (EveBackendClient.BackendException authRetry) {
                        if (authRetry.httpStatus == 401) {
                            invalidateCachedToken();
                            token = fetchTokenSync();
                            if (!TextUtils.isEmpty(token)) {
                                client.deleteJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/messages/" + id, token);
                            }
                        } else {
                            EveErrorReporter.report("EveVirtualChatTransport", "deleteMessage:" + id, authRetry);
                        }
                    } catch (Throwable t) {
                        EveErrorReporter.report("EveVirtualChatTransport", "deleteMessage:" + id, t);
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "deleteMessages", t);
            }
        }, () -> AndroidUtilities.runOnUIThread(() -> showSendErrorBulletin("Connection busy — message deletion may not have synced. Refresh to verify.")));
    }

    public void clearRoomMessages(int account, long dialogId) {
        final RoomSessionState state = stateFor(dialogId);
        state.messagesById.clear();
        state.rawById.clear();
        state.locallySentIds.clear();
        state.pinnedMsgId = 0;
        state.hasMore = false;
        state.hasCachedSnapshot = true;

        Runnable postUi = () -> NotificationCenter.getInstance(account).postNotificationName(
                NotificationCenter.historyCleared,
                dialogId,
                Integer.MAX_VALUE);
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            postUi.run();
        } else {
            AndroidUtilities.runOnUIThread(postUi);
        }

        executeIoSafely(() -> {
            clearSwrMessages(state.roomId);
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                try {
                    client.deleteJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/messages", token);
                } catch (EveBackendClient.BackendException authRetry) {
                    if (authRetry.httpStatus == 401) {
                        invalidateCachedToken();
                        String fresh = fetchTokenSync();
                        if (!TextUtils.isEmpty(fresh)) {
                            client.deleteJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/messages", fresh);
                        }
                    } else {
                        throw authRetry;
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "clearRoomMessages", t);
            }
        });
    }

    public void updateRoomSettings(
            int account,
            long dialogId,
            @Nullable Boolean hideDateHeaders,
            @Nullable String chatTheme,
            @Nullable String wallpaperUrl) {
        final RoomSessionState state = stateFor(dialogId);
        EveVirtualPeerRegistry.RoomDescriptor updated = EveVirtualPeerRegistry.updateCachedRoomSettings(
                state.roomId, hideDateHeaders, chatTheme, wallpaperUrl);
        executeIoSafely(() -> {
            patchSwrRoomSettings(state.roomId, updated);
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject settings = new JSONObject();
                if (hideDateHeaders != null) {
                    settings.put("hideDateHeaders", hideDateHeaders.booleanValue());
                }
                if (chatTheme != null) {
                    settings.put("chatTheme", chatTheme.trim());
                }
                if (wallpaperUrl != null) {
                    settings.put("wallpaperUrl", wallpaperUrl.trim());
                }
                JSONObject body = new JSONObject();
                body.put("settings", settings);
                client.putJsonRoot("/api/rooms/" + urlEncode(state.roomId), token, body);
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "updateRoomSettings", t);
            }
        });
    }

    public void uploadAndSetRoomWallpaper(int account, long dialogId, @NonNull File imageFile) {
        final RoomSessionState state = stateFor(dialogId);
        executeIoSafely(() -> {
            try {
                if (!imageFile.exists() || !imageFile.isFile()) return;
                byte[] bytes = readFileBytes(imageFile);
                if (bytes == null || bytes.length == 0) return;
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject uploadPayload = new JSONObject();
                uploadPayload.put("mediaType", "photo");
                uploadPayload.put("mimeType", "image/jpeg");
                uploadPayload.put("fileName", imageFile.getName());
                uploadPayload.put("base64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
                JSONObject upRes = client.postJsonRoot("/api/rooms/" + urlEncode(state.roomId) + "/media", token, uploadPayload);
                JSONObject upData = upRes.optJSONObject("data");
                String rawUrl = upData != null ? upData.optString("url", "").trim() : "";
                if (TextUtils.isEmpty(rawUrl)) return;

                File cachedTarget = resolveWallpaperCacheFile(rawUrl);
                if (cachedTarget != null) {
                    if (cachedTarget.getParentFile() != null) {
                        cachedTarget.getParentFile().mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(cachedTarget)) {
                        fos.write(bytes);
                    } catch (Throwable ignored) {
                    }
                }

                EveVirtualPeerRegistry.RoomDescriptor updated = EveVirtualPeerRegistry.updateCachedRoomSettings(
                        state.roomId, null, "", rawUrl);
                patchSwrRoomSettings(state.roomId, updated);
                JSONObject settings = new JSONObject();
                settings.put("chatTheme", "");
                settings.put("wallpaperUrl", rawUrl);
                JSONObject body = new JSONObject();
                body.put("settings", settings);
                client.putJsonRoot("/api/rooms/" + urlEncode(state.roomId), token, body);
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "uploadAndSetRoomWallpaper", t);
            }
        });
    }

    public void resolveOrFetchWallpaperFile(
            int account,
            long dialogId,
            @NonNull String wallpaperUrl,
            @NonNull Utilities.Callback<File> onReady) {
        if (TextUtils.isEmpty(wallpaperUrl)) {
            return;
        }
        File target = resolveWallpaperCacheFile(wallpaperUrl);
        if (target != null && target.exists() && target.length() > 0L) {
            onReady.run(target);
            return;
        }
        executeIoSafely(() -> {
            try {
                if (target == null) return;
                String resolvedUrl = EveBackendClient.resolveMediaUrl(wallpaperUrl);
                if (TextUtils.isEmpty(resolvedUrl)) return;
                String token = wallpaperUrl.startsWith("/api/rooms/") || resolvedUrl.contains("/api/rooms/") ? fetchTokenSync() : null;
                byte[] bytes = EveBackendClient.executeBinaryGet(resolvedUrl, token);
                if (bytes != null && bytes.length > 0) {
                    if (target.getParentFile() != null) {
                        target.getParentFile().mkdirs();
                    }
                    File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(bytes);
                    }
                    if (tmp.renameTo(target) || target.exists()) {
                        AndroidUtilities.runOnUIThread(() -> onReady.run(target));
                    }
                }
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "resolveOrFetchWallpaperFile", t);
            }
        });
    }

    @Nullable
    private static File resolveWallpaperCacheFile(@NonNull String wallpaperUrl) {
        File baseDir = ApplicationLoader.getFilesDirFixed();
        if (baseDir == null) return null;
        File dir = new File(baseDir, "eve_wallpapers");
        String safeKey = "wp_" + Integer.toHexString(wallpaperUrl.hashCode()) + "_" + Math.abs(wallpaperUrl.length()) + ".jpg";
        return new File(dir, safeKey);
    }

    private static String loadRoomCacheJson(@NonNull String key) {
        return EveStorage.getInstance(UserConfig.selectedAccount).loadKvCache(key);
    }

    private static void saveRoomCacheJson(@NonNull String key, @NonNull String raw) {
        EveStorage.getInstance(UserConfig.selectedAccount).saveKvCache(key, raw, false);
    }

    private void upsertSwrMessage(@NonNull String roomId, @NonNull JSONObject msgJson) {
        try {
            String key = SWR_PREFIX + roomId;
            String raw = loadRoomCacheJson(key);
            if (TextUtils.isEmpty(raw)) return;
            JSONObject cached = new JSONObject(raw);
            JSONArray msgs = cached.optJSONArray("messages");
            JSONArray updated = new JSONArray();
            updated.put(msgJson);
            int addedId = msgJson.optInt("id", 0);
            if (msgs != null) {
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject item = msgs.optJSONObject(i);
                    if (item != null && item.optInt("id", 0) != addedId) {
                        updated.put(item);
                    }
                }
            }
            cached.put("messages", updated);
            saveRoomCacheJson(key, cached.toString());
        } catch (Throwable ignored) {
        }
    }

    private void removeSwrMessages(@NonNull String roomId, @NonNull ArrayList<Integer> ids) {
        if (ids.isEmpty()) return;
        try {
            String key = SWR_PREFIX + roomId;
            String raw = loadRoomCacheJson(key);
            if (TextUtils.isEmpty(raw)) return;
            HashSet<Integer> removeSet = new HashSet<>(ids);
            JSONObject cached = new JSONObject(raw);
            JSONArray msgs = cached.optJSONArray("messages");
            if (msgs == null) return;
            JSONArray updated = new JSONArray();
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject item = msgs.optJSONObject(i);
                if (item != null && !removeSet.contains(item.optInt("id", 0))) {
                    updated.put(item);
                }
            }
            cached.put("messages", updated);
            saveRoomCacheJson(key, cached.toString());
        } catch (Throwable ignored) {
        }
    }

    private void persistSwrState(@NonNull RoomSessionState state) {
        try {
            String key = SWR_PREFIX + state.roomId;
            String raw = loadRoomCacheJson(key);
            JSONObject cached = !TextUtils.isEmpty(raw) ? new JSONObject(raw) : new JSONObject();
            ArrayList<JSONObject> sorted = new ArrayList<>(state.rawById.values());
            sorted.sort((a, b) -> {
                long ca = a != null ? a.optLong("createdAt", 0L) : 0L;
                long cb = b != null ? b.optLong("createdAt", 0L) : 0L;
                if (ca != cb) {
                    return Long.compare(cb, ca);
                }
                int ia = a != null ? a.optInt("id", 0) : 0;
                int ib = b != null ? b.optInt("id", 0) : 0;
                return Integer.compare(ib, ia);
            });
            JSONArray msgsArr = new JSONArray();
            int limit = Math.min(50, sorted.size());
            for (int i = 0; i < limit; i++) {
                JSONObject item = sorted.get(i);
                if (item != null) {
                    msgsArr.put(item);
                }
            }
            cached.put("messages", msgsArr);
            cached.put("hasMore", state.hasMore);
            cached.put("pinnedMsgId", state.pinnedMsgId);
            if (state.hasSeqCursor || state.latestSeq > 0L) {
                cached.put("latestSeq", state.latestSeq);
            }
            JSONObject roomObj = cached.optJSONObject("room");
            if (roomObj != null) {
                roomObj.put("pinnedMsgId", state.pinnedMsgId);
            }
            saveRoomCacheJson(key, cached.toString());
        } catch (Throwable ignored) {
        }
    }

    private void clearSwrMessages(@NonNull String roomId) {
        try {
            String key = SWR_PREFIX + roomId;
            String raw = loadRoomCacheJson(key);
            JSONObject cached = !TextUtils.isEmpty(raw) ? new JSONObject(raw) : new JSONObject();
            cached.put("messages", new JSONArray());
            cached.put("hasMore", false);
            cached.put("pinnedMsgId", 0);
            JSONObject roomObj = cached.optJSONObject("room");
            if (roomObj != null) {
                roomObj.put("pinnedMsgId", 0);
            }
            saveRoomCacheJson(key, cached.toString());
        } catch (Throwable ignored) {
        }
    }

    private void patchSwrRoomSettings(@NonNull String roomId, @NonNull EveVirtualPeerRegistry.RoomDescriptor desc) {
        try {
            String key = SWR_PREFIX + roomId;
            String raw = loadRoomCacheJson(key);
            if (TextUtils.isEmpty(raw)) return;
            JSONObject cached = new JSONObject(raw);
            JSONObject roomObj = cached.optJSONObject("room");
            if (roomObj == null) {
                roomObj = new JSONObject();
            }
            JSONObject settingsObj = new JSONObject();
            settingsObj.put("hideDateHeaders", desc.hideDateHeaders);
            settingsObj.put("chatTheme", desc.chatTheme);
            settingsObj.put("wallpaperUrl", desc.wallpaperUrl);
            roomObj.put("settings", settingsObj);
            cached.put("room", roomObj);
            saveRoomCacheJson(key, cached.toString());
        } catch (Throwable ignored) {
        }
    }

    public void pinMessage(int account, long dialogId, int msgId, boolean unpin) {
        final RoomSessionState state = stateFor(dialogId);
        executeIoSafely(() -> {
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
                persistSwrState(state);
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
        sendReaction(account, messageObject, null, addedReaction, callback);
    }

    public void sendReaction(
            int account,
            @NonNull MessageObject messageObject,
            @Nullable ArrayList<ReactionsLayoutInBubble.VisibleReaction> visibleReactions,
            @Nullable ReactionsLayoutInBubble.VisibleReaction addedReaction,
            @Nullable Runnable callback) {
        final long dialogId = messageObject.getDialogId();
        final RoomSessionState state = stateFor(dialogId);
        final int msgId = messageObject.getId();
        final String addedEmoji = addedReaction != null && !TextUtils.isEmpty(addedReaction.emojicon)
                ? addedReaction.emojicon
                : "";
        final java.util.LinkedHashSet<String> targetMySet = new java.util.LinkedHashSet<>();
        if (visibleReactions != null) {
            for (int i = 0; i < visibleReactions.size(); i++) {
                ReactionsLayoutInBubble.VisibleReaction vr = visibleReactions.get(i);
                if (vr != null && !TextUtils.isEmpty(vr.emojicon)) {
                    targetMySet.add(vr.emojicon);
                }
            }
        }
        if (!addedEmoji.isEmpty()) {
            targetMySet.add(addedEmoji);
        }

        final JSONObject cachedRaw = state.rawById.get(msgId);
        final JSONObject prevReactionsJson = cachedRaw != null ? cachedRaw.optJSONObject("reactions") : null;
        final java.util.LinkedHashSet<String> prevMySet = new java.util.LinkedHashSet<>();
        if (prevReactionsJson != null) {
            JSONArray prevMyArr = prevReactionsJson.optJSONArray("myReactions");
            if (prevMyArr != null) {
                for (int i = 0; i < prevMyArr.length(); i++) {
                    String em = prevMyArr.optString(i, "").trim();
                    if (!em.isEmpty()) {
                        prevMySet.add(em);
                    }
                }
            }
        }

        final ArrayList<String> toRemove = new ArrayList<>();
        if (visibleReactions != null) {
            for (String prevEm : prevMySet) {
                if (!targetMySet.contains(prevEm)) {
                    toRemove.add(prevEm);
                }
            }
        }
        final ArrayList<String> toAdd = new ArrayList<>();
        for (String nextEm : targetMySet) {
            if (!prevMySet.contains(nextEm) || nextEm.equals(addedEmoji)) {
                toAdd.add(nextEm);
            }
        }

        if (msgId <= 0 || (toRemove.isEmpty() && toAdd.isEmpty())) {
            if (callback != null) AndroidUtilities.runOnUIThread(callback);
            return;
        }
        if (cachedRaw != null) {
            try {
                JSONObject updatedReactions = prevReactionsJson != null ? new JSONObject(prevReactionsJson.toString()) : new JSONObject();
                JSONArray nextMyArr = new JSONArray();
                for (String em : targetMySet) {
                    nextMyArr.put(em);
                }
                updatedReactions.put("myReactions", nextMyArr);
                cachedRaw.put("reactions", updatedReactions);
            } catch (Throwable ignored) {
            }
        }
        reactionExecutor.execute(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) {
                    rollbackReactionOnUi(account, dialogId, messageObject, prevReactionsJson, callback);
                    return;
                }
                final String reactPath = "/api/rooms/" + urlEncode(state.roomId) + "/messages/" + msgId + "/react";
                JSONObject latestReactionsObj = null;
                for (String em : toRemove) {
                    JSONObject payload = new JSONObject();
                    payload.put("emoji", em);
                    payload.put("action", "remove");
                    JSONObject res = postJsonWithAuthRetry(reactPath, token, payload);
                    JSONObject data = res.optJSONObject("data");
                    if (data != null && data.optJSONObject("reactions") != null) {
                        latestReactionsObj = data.optJSONObject("reactions");
                    }
                }
                for (String em : toAdd) {
                    JSONObject payload = new JSONObject();
                    payload.put("emoji", em);
                    payload.put("action", "add");
                    JSONObject res = postJsonWithAuthRetry(reactPath, token, payload);
                    JSONObject data = res.optJSONObject("data");
                    if (data != null && data.optJSONObject("reactions") != null) {
                        latestReactionsObj = data.optJSONObject("reactions");
                    }
                }
                if (cachedRaw != null && latestReactionsObj != null) {
                    cachedRaw.put("reactions", latestReactionsObj);
                    persistSwrState(state);
                }
                if (latestReactionsObj != null && messageObject.messageOwner != null) {
                    messageObject.messageOwner.reactions = EveVirtualMessageMapper.mapReactions(latestReactionsObj);
                    if (messageObject.messageOwner.reactions != null) {
                        messageObject.messageOwner.flags |= 1048576;
                    } else {
                        messageObject.messageOwner.flags &= ~1048576;
                    }
                    messageObject.reactionsChanged = true;
                    messageObject.forceUpdate = true;
                }
                state.messagesById.put(msgId, messageObject);
                ArrayList<MessageObject> arr = new ArrayList<>(1);
                arr.add(messageObject);
                AndroidUtilities.runOnUIThread(() -> {
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.replaceMessagesObjects, dialogId, arr);
                    if (callback != null) callback.run();
                });
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "sendReaction", t);
                rollbackReactionOnUi(account, dialogId, messageObject, prevReactionsJson, callback);
            }
        });
    }

    private void rollbackReactionOnUi(
            int account,
            long dialogId,
            @NonNull MessageObject messageObject,
            @Nullable JSONObject prevReactionsJson,
            @Nullable Runnable callback) {
        if (messageObject.messageOwner != null) {
            messageObject.messageOwner.reactions = prevReactionsJson != null
                    ? EveVirtualMessageMapper.mapReactions(prevReactionsJson)
                    : null;
            if (messageObject.messageOwner.reactions != null) {
                messageObject.messageOwner.flags |= 1048576;
            } else {
                messageObject.messageOwner.flags &= ~1048576;
            }
            messageObject.reactionsChanged = true;
            messageObject.forceUpdate = true;
        }
        ArrayList<MessageObject> arr = new ArrayList<>(1);
        arr.add(messageObject);
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter.getInstance(account).postNotificationName(
                    NotificationCenter.replaceMessagesObjects, dialogId, arr);
            if (callback != null) callback.run();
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
        executeIoSafely(() -> {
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
                        persistSwrState(state);
                    }
                    messageObject.messageOwner.media = EveVirtualMessageMapper.mapPollMedia(msgId, pollObj);
                    messageObject.quizExplanation = null;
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
        }, () -> {
            if (finishRunnable != null) {
                AndroidUtilities.runOnUIThread(finishRunnable);
            }
            AndroidUtilities.runOnUIThread(() -> showSendErrorBulletin("Connection busy — please retry your vote."));
        });
    }

    public void markReadAndViews(
            int account,
            long dialogId,
            int maxPositiveId,
            @Nullable ArrayList<Integer> viewedIds) {
        final RoomSessionState state = stateFor(dialogId);
        final boolean isAnnouncements = dialogId == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID
                || EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID.equals(state.roomId);
        if (maxPositiveId <= 0 && (isAnnouncements || viewedIds == null || viewedIds.isEmpty())) {
            return;
        }
        final ArrayList<Integer> viewsCopy = (!isAnnouncements && viewedIds != null)
                ? new ArrayList<>(viewedIds)
                : new ArrayList<>();
        executeIoSafely(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject payload = new JSONObject();
                if (maxPositiveId > 0) {
                    payload.put("lastReadMsgId", maxPositiveId);
                }
                if (!isAnnouncements && !viewsCopy.isEmpty()) {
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
                    JSONObject viewsCounts = !isAnnouncements ? data.optJSONObject("viewsCounts") : null;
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

    public void setRoomNotificationMuted(int account, long dialogId, boolean muted, long mutedUntilMs) {
        if (!EveVirtualPeerRegistry.isVirtualDialogId(dialogId)) {
            return;
        }
        final RoomSessionState state = stateFor(dialogId);
        executeIoSafely(() -> {
            try {
                String token = fetchTokenSync();
                if (TextUtils.isEmpty(token)) return;
                JSONObject payload = new JSONObject();
                payload.put("muted", muted);
                payload.put("mutedUntil", muted ? Math.max(0L, mutedUntilMs) : 0L);
                client.postJsonRoot(
                        "/api/rooms/" + urlEncode(state.roomId) + "/mute",
                        token,
                        payload);
            } catch (Throwable t) {
                EveErrorReporter.report("EveVirtualChatTransport", "setRoomNotificationMuted", t);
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
            fetchAndApplyDelta(account, dialogId, state, token, 50, false);
        } catch (EveBackendClient.BackendException be) {
            if (be.httpStatus == 401) {
                invalidateCachedToken();
            }
        } catch (Throwable ignored) {
        }
    }

    boolean applyDeltaData(
            int account,
            long dialogId,
            @NonNull RoomSessionState state,
            @NonNull JSONObject data) {
        long prevSeq = state.latestSeq;
        long nextSeq = data.optLong("nextAfterSeq", state.latestSeq);
        JSONArray events = data.optJSONArray("events");
        JSONObject messagesById = data.optJSONObject("messagesById");
        int nextPinned = data.optInt("pinnedMsgId", state.pinnedMsgId);
        boolean pinChanged = nextPinned != state.pinnedMsgId;
        if (nextSeq > state.latestSeq) {
            state.latestSeq = nextSeq;
            state.hasSeqCursor = true;
        }
        JSONObject settingsJson = data.optJSONObject("settings");
        boolean settingsChanged = false;
        EveVirtualPeerRegistry.RoomDescriptor updatedDesc = null;
        if (settingsJson != null) {
            boolean nextHide = settingsJson.optBoolean("hideDateHeaders", false);
            String nextTheme = settingsJson.optString("chatTheme", "").trim();
            String nextWallpaper = settingsJson.optString("wallpaperUrl", "").trim();
            EveVirtualPeerRegistry.RoomDescriptor curDesc = EveVirtualPeerRegistry.getCachedRoomDescriptor(state.roomId);
            if (curDesc == null
                    || curDesc.hideDateHeaders != nextHide
                    || !TextUtils.equals(curDesc.chatTheme, nextTheme)
                    || !TextUtils.equals(curDesc.wallpaperUrl, nextWallpaper)) {
                settingsChanged = true;
                updatedDesc = EveVirtualPeerRegistry.updateCachedRoomSettings(
                        state.roomId, nextHide, nextTheme, nextWallpaper);
                patchSwrRoomSettings(state.roomId, updatedDesc);
            }
        }
        if ((events == null || events.length() == 0) && !pinChanged && !settingsChanged) {
            if (state.latestSeq != prevSeq) {
                persistSwrState(state);
            }
            return false;
        }

        ArrayList<MessageObject> created = new ArrayList<>();
        ArrayList<MessageObject> replaced = new ArrayList<>();
        ArrayList<Integer> deleted = new ArrayList<>();
        boolean historyCleared = false;
        boolean stateMutated = pinChanged || state.latestSeq != prevSeq;

        if (events != null) {
            for (int i = 0; i < events.length(); i++) {
                JSONObject ev = events.optJSONObject(i);
                if (ev == null) continue;
                String type = ev.optString("eventType", "");
                if ("clear_history".equals(type)) {
                    boolean hadContent = !state.messagesById.isEmpty() || state.pinnedMsgId != 0;
                    state.messagesById.clear();
                    state.rawById.clear();
                    state.locallySentIds.clear();
                    state.pinnedMsgId = 0;
                    state.hasMore = false;
                    state.hasCachedSnapshot = true;
                    created.clear();
                    replaced.clear();
                    deleted.clear();
                    if (hadContent) {
                        historyCleared = true;
                    }
                    stateMutated = true;
                    continue;
                }
                int msgId = ev.optInt("msgId", 0);
                if (msgId <= 0) continue;

                if ("message_deleted".equals(type)) {
                    boolean existed = state.messagesById.remove(msgId) != null;
                    state.rawById.remove(msgId);
                    if (existed) {
                        deleted.add(msgId);
                    }
                    stateMutated = true;
                    continue;
                }

                JSONObject mJson = messagesById != null ? messagesById.optJSONObject(String.valueOf(msgId)) : null;
                if (mJson == null) continue;
                JSONObject prevRaw = state.rawById.get(msgId);
                boolean rawSame = prevRaw != null && TextUtils.equals(prevRaw.toString(), mJson.toString());
                state.rawById.put(msgId, mJson);
                if ("message_created".equals(type) && state.locallySentIds.remove(msgId)) {
                    stateMutated = true;
                    continue;
                }
                if (rawSame && state.messagesById.containsKey(msgId)) {
                    continue;
                }
                String localPath = getCachedMediaPathIfExists(mJson);
                MessageObject obj = EveVirtualMessageMapper.mapJsonToMessageObject(account, dialogId, mJson, localPath);
                boolean existed = state.messagesById.containsKey(msgId);
                state.messagesById.put(msgId, obj);
                stateMutated = true;
                if (localPath == null) {
                    ensureMediaCachedAsync(account, dialogId, mJson);
                }
                ensureStickerDocumentResolvedAsync(account, dialogId, mJson, obj);
                if ("message_created".equals(type) && !existed) {
                    int latestSec = (int) (state.latestCreatedAtMs / 1000L);
                    if (obj.messageOwner != null && obj.messageOwner.date < latestSec) {
                        obj.messageOwner.date = latestSec;
                    }
                    updateLatestTimestamp(state, mJson, obj);
                    created.add(obj);
                } else {
                    updateLatestTimestamp(state, mJson, obj);
                    replaced.add(obj);
                }
            }
        }
        if (pinChanged) {
            state.pinnedMsgId = nextPinned;
        }
        if (stateMutated) {
            persistSwrState(state);
        }

        final boolean finalHistoryCleared = historyCleared;
        final boolean finalSettingsChanged = settingsChanged;
        final boolean finalPinChanged = pinChanged && !finalHistoryCleared;
        if (!finalHistoryCleared && created.isEmpty() && replaced.isEmpty() && deleted.isEmpty()
                && !finalPinChanged && !finalSettingsChanged) {
            return false;
        }

        sortMessagesAscending(created);
        AndroidUtilities.runOnUIThread(() -> {
            if (finalHistoryCleared) {
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.historyCleared,
                        dialogId,
                        Integer.MAX_VALUE);
            }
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
            if (finalPinChanged) {
                JSONObject synth = new JSONObject();
                try {
                    synth.put("pinnedMsgId", nextPinned);
                } catch (Exception ignored) {
                }
                syncPinnedInfoToUi(account, dialogId, state, synth);
            }
            if (finalSettingsChanged) {
                long chatId = dialogId < 0 ? -dialogId : dialogId;
                TLRPC.ChatFull full = MessagesController.getInstance(account).getChatFull(chatId);
                if (full != null) {
                    NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.chatInfoDidLoad,
                            full,
                            0,
                            false,
                            false);
                }
            }
        });
        return true;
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
