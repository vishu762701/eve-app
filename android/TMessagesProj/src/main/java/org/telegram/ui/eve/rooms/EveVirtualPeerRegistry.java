/*
 * Copyright (C) 2026 Eve
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */

package org.telegram.ui.eve.rooms;

import android.os.Bundle;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAnimatedEmojiHelper;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.exams.EveExamRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry and factory for EVE virtual peers backed 100% by EVE's Cloudflare Worker API.
 * Virtual channel/group IDs live in [900_000_000_000L .. 900_999_999_999L], completely disjoint
 * from real Telegram MTProto user/chat/channel IDs.
 * Virtual sender user IDs live in [910_000_000_000L .. 919_999_999_999L].
 */
public final class EveVirtualPeerRegistry {

    public static final long VIRTUAL_CHANNEL_ID_BASE = 900_000_000_000L;
    public static final long VIRTUAL_CHANNEL_ID_MAX = 900_999_999_999L;

    public static final long VIRTUAL_USER_ID_BASE = 910_000_000_000L;
    public static final long VIRTUAL_USER_ID_MAX = 919_999_999_999L;

    public static final long ANNOUNCEMENTS_CHAT_ID = 900_000_000_001L;
    public static final long ANNOUNCEMENTS_DIALOG_ID = -ANNOUNCEMENTS_CHAT_ID;
    public static final String ANNOUNCEMENTS_ROOM_ID = "announcements";

    public static final class RoomPermissions {
        public final boolean canSendMessages;
        public final boolean canSendMedia;
        public final boolean canSendPolls;
        public final boolean canPinMessages;
        public final boolean canInviteUsers;
        public final boolean canDeleteOthers;
        public final boolean canBanUsers;
        public final boolean canChangeInfo;
        public final boolean canManageMembers;

        public RoomPermissions(
                boolean canSendMessages,
                boolean canSendMedia,
                boolean canSendPolls,
                boolean canPinMessages,
                boolean canInviteUsers,
                boolean canDeleteOthers,
                boolean canBanUsers,
                boolean canChangeInfo,
                boolean canManageMembers) {
            this.canSendMessages = canSendMessages;
            this.canSendMedia = canSendMedia;
            this.canSendPolls = canSendPolls;
            this.canPinMessages = canPinMessages;
            this.canInviteUsers = canInviteUsers;
            this.canDeleteOthers = canDeleteOthers;
            this.canBanUsers = canBanUsers;
            this.canChangeInfo = canChangeInfo;
            this.canManageMembers = canManageMembers;
        }

        @NonNull
        public static RoomPermissions all(boolean allowed) {
            return new RoomPermissions(
                    allowed, allowed, allowed, allowed, allowed, allowed, allowed, allowed, allowed);
        }

        @NonNull
        public static RoomPermissions fromJson(@Nullable JSONObject json, boolean defaultAllowSend) {
            if (json == null) {
                return new RoomPermissions(defaultAllowSend, defaultAllowSend, defaultAllowSend,
                        false, defaultAllowSend, false, false, false, false);
            }
            return new RoomPermissions(
                    json.optBoolean("canSendMessages", defaultAllowSend),
                    json.optBoolean("canSendMedia", defaultAllowSend),
                    json.optBoolean("canSendPolls", defaultAllowSend),
                    json.optBoolean("canPinMessages", false),
                    json.optBoolean("canInviteUsers", defaultAllowSend),
                    json.optBoolean("canDeleteOthers", false),
                    json.optBoolean("canBanUsers", false),
                    json.optBoolean("canChangeInfo", false),
                    json.optBoolean("canManageMembers", false));
        }
    }

    public static final class RoomDescriptor {
        @NonNull public final String id;
        @NonNull public final String roomType; // channel | group | direct
        @NonNull public final String title;
        @NonNull public final String description;
        @NonNull public final String avatarUrl;
        @NonNull public final String avatarEmoji;
        public final int pinnedMsgId;
        public final int slowModeSeconds;
        public final int memberCount;
        public final boolean commentsEnabled;
        @NonNull public final String linkedDiscussionRoomId;
        @NonNull public final String myRole;
        public final boolean canSend;
        public final long mutedUntil;
        @NonNull public final RoomPermissions permissions;
        public final int threadTopMsgId;
        public final boolean hideDateHeaders;
        @NonNull public final String chatTheme;
        @NonNull public final String wallpaperUrl;

        public RoomDescriptor(
                @NonNull String id,
                @NonNull String roomType,
                @NonNull String title,
                @NonNull String description,
                @NonNull String avatarUrl,
                @NonNull String avatarEmoji,
                int pinnedMsgId,
                int slowModeSeconds,
                int memberCount,
                boolean commentsEnabled,
                @NonNull String linkedDiscussionRoomId,
                @NonNull String myRole,
                boolean canSend,
                long mutedUntil,
                @NonNull RoomPermissions permissions,
                int threadTopMsgId) {
            this(id, roomType, title, description, avatarUrl, avatarEmoji, pinnedMsgId, slowModeSeconds,
                    memberCount, commentsEnabled, linkedDiscussionRoomId, myRole, canSend, mutedUntil,
                    permissions, threadTopMsgId, false, "", "");
        }

        public RoomDescriptor(
                @NonNull String id,
                @NonNull String roomType,
                @NonNull String title,
                @NonNull String description,
                @NonNull String avatarUrl,
                @NonNull String avatarEmoji,
                int pinnedMsgId,
                int slowModeSeconds,
                int memberCount,
                boolean commentsEnabled,
                @NonNull String linkedDiscussionRoomId,
                @NonNull String myRole,
                boolean canSend,
                long mutedUntil,
                @NonNull RoomPermissions permissions,
                int threadTopMsgId,
                boolean hideDateHeaders,
                @NonNull String chatTheme,
                @NonNull String wallpaperUrl) {
            this.id = id;
            this.roomType = roomType;
            this.title = title;
            this.description = description;
            this.avatarUrl = avatarUrl;
            this.avatarEmoji = avatarEmoji;
            this.pinnedMsgId = Math.max(0, pinnedMsgId);
            this.slowModeSeconds = Math.max(0, slowModeSeconds);
            this.memberCount = Math.max(0, memberCount);
            this.commentsEnabled = commentsEnabled;
            this.linkedDiscussionRoomId = linkedDiscussionRoomId;
            this.myRole = myRole;
            this.canSend = canSend;
            this.mutedUntil = Math.max(0L, mutedUntil);
            this.permissions = permissions;
            this.threadTopMsgId = Math.max(0, threadTopMsgId);
            this.hideDateHeaders = hideDateHeaders;
            this.chatTheme = chatTheme;
            this.wallpaperUrl = wallpaperUrl;
        }

        public boolean isElevatedAdmin() {
            return "creator".equals(myRole) || "admin".equals(myRole) || isCurrentUserRoomAdmin();
        }

        /** Returns a copy of this descriptor with optional room settings overrides applied. */
        @NonNull
        public RoomDescriptor withSettings(
                @Nullable Boolean nextHideDateHeaders,
                @Nullable String nextChatTheme,
                @Nullable String nextWallpaperUrl) {
            return new RoomDescriptor(
                    id,
                    roomType,
                    title,
                    description,
                    avatarUrl,
                    avatarEmoji,
                    pinnedMsgId,
                    slowModeSeconds,
                    memberCount,
                    commentsEnabled,
                    linkedDiscussionRoomId,
                    myRole,
                    canSend,
                    mutedUntil,
                    permissions,
                    threadTopMsgId,
                    nextHideDateHeaders != null ? nextHideDateHeaders : hideDateHeaders,
                    nextChatTheme != null ? nextChatTheme.trim() : chatTheme,
                    nextWallpaperUrl != null ? nextWallpaperUrl.trim() : wallpaperUrl);
        }

        @NonNull
        public static RoomDescriptor fromJson(@NonNull JSONObject json) {
            String id = json.optString("id", ANNOUNCEMENTS_ROOM_ID).trim();
            if (id.isEmpty()) id = ANNOUNCEMENTS_ROOM_ID;
            boolean isAnnouncements = ANNOUNCEMENTS_ROOM_ID.equalsIgnoreCase(id);
            String roomType = isAnnouncements
                    ? "channel"
                    : json.optString("roomType", "channel").trim().toLowerCase(Locale.ROOT);
            if (!"channel".equals(roomType) && !"group".equals(roomType) && !"direct".equals(roomType)) {
                roomType = "channel";
            }
            boolean isChan = "channel".equals(roomType);
            String myRole = json.optString("myRole", isCurrentUserRoomAdmin() ? "admin" : "member");
            if (isAnnouncements && !isCurrentUserRoomAdmin()) {
                myRole = "member";
            }
            boolean canSend = isAnnouncements
                    ? isCurrentUserRoomAdmin()
                    : json.optBoolean("canSend", !isChan || isCurrentUserRoomAdmin());
            JSONObject myPermsObj = json.optJSONObject("myPermissions");
            JSONObject defPermsObj = json.optJSONObject("defaultPermissions");
            RoomPermissions perms = (isAnnouncements && !isCurrentUserRoomAdmin())
                    ? RoomPermissions.all(false)
                    : RoomPermissions.fromJson(myPermsObj != null ? myPermsObj : defPermsObj, !isChan);
            String title = json.optString("title", "Announcements").trim();
            if (title.isEmpty()) title = "Announcements";
            JSONObject settingsObj = json.optJSONObject("settings");
            boolean hideDateHeaders = settingsObj != null && settingsObj.optBoolean("hideDateHeaders", false);
            String chatTheme = settingsObj != null ? settingsObj.optString("chatTheme", "").trim() : "";
            String wallpaperUrl = settingsObj != null ? settingsObj.optString("wallpaperUrl", "").trim() : "";
            return new RoomDescriptor(
                    id,
                    roomType,
                    title,
                    json.optString("description", ""),
                    json.optString("avatarUrl", ""),
                    json.optString("avatarEmoji", ""),
                    json.optInt("pinnedMsgId", 0),
                    json.optInt("slowModeSeconds", 0),
                    json.optInt("memberCount", 0),
                    json.optBoolean("commentsEnabled", false),
                    json.optString("linkedDiscussionRoomId", ""),
                    myRole,
                    canSend,
                    json.optLong("mutedUntil", 0L),
                    perms,
                    0,
                    hideDateHeaders,
                    chatTheme,
                    wallpaperUrl);
        }
    }

    public static final class ThreadTarget {
        @NonNull public final String roomId;
        public final int threadTopMsgId;

        ThreadTarget(@NonNull String roomId, int threadTopMsgId) {
            this.roomId = roomId;
            this.threadTopMsgId = threadTopMsgId;
        }
    }

    private static final String[] DEFAULT_QUICK_REACTIONS = {
            "\uD83D\uDC4D", "\u2764", "\uD83D\uDD25", "\uD83C\uDF89", "\uD83D\uDC4F", "\uD83E\uDD29", "\uD83E\uDD14"
    };

    private static final ConcurrentHashMap<String, Long> roomToChatId = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> chatIdToRoom = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, RoomDescriptor> roomDescriptors = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, ThreadTarget> threadTargetsByChatId = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> threadChatIdByKey = new ConcurrentHashMap<>();

    static {
        roomToChatId.put(ANNOUNCEMENTS_ROOM_ID, ANNOUNCEMENTS_CHAT_ID);
        chatIdToRoom.put(ANNOUNCEMENTS_CHAT_ID, ANNOUNCEMENTS_ROOM_ID);
    }

    private EveVirtualPeerRegistry() {
    }

    public static boolean isVirtualChatId(long chatId) {
        return chatId >= VIRTUAL_CHANNEL_ID_BASE && chatId <= VIRTUAL_CHANNEL_ID_MAX;
    }

    public static boolean isVirtualDialogId(long dialogId) {
        return dialogId < 0L && isVirtualChatId(-dialogId);
    }

    public static long resolveChatIdForRoom(@Nullable String roomId) {
        String key = roomId != null ? roomId.trim() : "";
        if (key.isEmpty()) {
            return 0L;
        }
        if (ANNOUNCEMENTS_ROOM_ID.equalsIgnoreCase(key)) {
            return ANNOUNCEMENTS_CHAT_ID;
        }
        Long existing = roomToChatId.get(key);
        if (existing != null) {
            return existing;
        }
        long candidate = hashToRange(key, VIRTUAL_CHANNEL_ID_BASE + 100L, 499_999_000L);
        while (true) {
            String occupant = chatIdToRoom.get(candidate);
            if (occupant == null || occupant.equals(key)) {
                chatIdToRoom.putIfAbsent(candidate, key);
                if (key.equals(chatIdToRoom.get(candidate))) {
                    roomToChatId.putIfAbsent(key, candidate);
                    return candidate;
                }
            }
            candidate++;
            if (candidate >= VIRTUAL_CHANNEL_ID_BASE + 500_000_000L) {
                candidate = VIRTUAL_CHANNEL_ID_BASE + 100L;
            }
        }
    }

    public static long resolveDialogIdForRoom(@Nullable String roomId) {
        long chatId = resolveChatIdForRoom(roomId);
        return chatId > 0L ? -chatId : 0L;
    }

    public static long resolveThreadDialogId(@NonNull String roomId, int parentMsgId) {
        String key = roomId.trim() + "#thread#" + parentMsgId;
        Long existing = threadChatIdByKey.get(key);
        if (existing != null) {
            return -existing;
        }
        long candidate = hashToRange(key, VIRTUAL_CHANNEL_ID_BASE + 500_000_100L, 499_999_000L);
        while (true) {
            ThreadTarget occ = threadTargetsByChatId.get(candidate);
            if (occ == null || (occ.roomId.equals(roomId.trim()) && occ.threadTopMsgId == parentMsgId)) {
                threadTargetsByChatId.putIfAbsent(candidate, new ThreadTarget(roomId.trim(), parentMsgId));
                threadChatIdByKey.putIfAbsent(key, candidate);
                return -candidate;
            }
            candidate++;
            if (candidate > VIRTUAL_CHANNEL_ID_MAX) {
                candidate = VIRTUAL_CHANNEL_ID_BASE + 500_000_100L;
            }
        }
    }

    @Nullable
    public static ThreadTarget resolveThreadTargetForDialog(long dialogId) {
        if (dialogId >= 0L) return null;
        return threadTargetsByChatId.get(-dialogId);
    }

    @NonNull
    public static String resolveRoomIdForDialog(long dialogId) {
        if (dialogId == ANNOUNCEMENTS_DIALOG_ID) {
            return ANNOUNCEMENTS_ROOM_ID;
        }
        if (dialogId >= 0L) {
            return "";
        }
        long chatId = -dialogId;
        ThreadTarget thread = threadTargetsByChatId.get(chatId);
        if (thread != null) {
            return thread.roomId;
        }
        String mapped = chatIdToRoom.get(chatId);
        return mapped != null ? mapped : "";
    }

    public static long resolveVirtualUserId(@Nullable String senderUid) {
        String clean = senderUid != null ? senderUid.trim() : "";
        if (clean.isEmpty()) {
            return VIRTUAL_USER_ID_BASE + 1L;
        }
        return hashToRange("u:" + clean, VIRTUAL_USER_ID_BASE + 10L, 9_999_999_000L);
    }

    @NonNull
    public static TLRPC.TL_user buildVirtualUser(long virtualUserId, @Nullable String displayName) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = virtualUserId;
        user.first_name = !TextUtils.isEmpty(displayName) ? displayName.trim() : "EVE Member";
        user.last_name = "";
        user.access_hash = 0L;
        user.min = true;
        user.flags |= 2 | 1048576; // first_name + min
        return user;
    }

    @NonNull
    public static TLRPC.TL_user ensureVirtualUser(
            int account,
            @Nullable String senderUid,
            @Nullable String senderName) {
        long uid = resolveVirtualUserId(senderUid);
        TLRPC.TL_user user = buildVirtualUser(uid, senderName);
        try {
            MessagesController.getInstance(account).putUser(user, true);
        } catch (Throwable ignored) {
        }
        return user;
    }

    @Nullable
    public static RoomDescriptor getCachedRoomDescriptor(@Nullable String roomId) {
        if (TextUtils.isEmpty(roomId)) return null;
        return roomDescriptors.get(roomId.trim());
    }

    @NonNull
    public static RoomDescriptor updateCachedRoomSettings(
            @NonNull String roomId,
            @Nullable Boolean hideDateHeaders,
            @Nullable String chatTheme,
            @Nullable String wallpaperUrl) {
        String key = roomId.trim().isEmpty() ? ANNOUNCEMENTS_ROOM_ID : roomId.trim();
        RoomDescriptor prev = roomDescriptors.get(key);
        if (prev == null) {
            boolean isChan = ANNOUNCEMENTS_ROOM_ID.equals(key);
            prev = new RoomDescriptor(
                    key,
                    isChan ? "channel" : "group",
                    isChan ? "Announcements" : "Room",
                    "",
                    "",
                    "",
                    0,
                    0,
                    0,
                    false,
                    "",
                    isCurrentUserRoomAdmin() ? "admin" : "member",
                    !isChan || isCurrentUserRoomAdmin(),
                    0L,
                    RoomPermissions.fromJson(null, !isChan),
                    0,
                    false,
                    "",
                    "");
        }
        RoomDescriptor updated = prev.withSettings(hideDateHeaders, chatTheme, wallpaperUrl);
        roomDescriptors.put(key, updated);
        return updated;
    }

    private static long hashToRange(@NonNull String input, long base, long span) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            long raw = ((long) (d[0] & 0x7F) << 32)
                    | ((long) (d[1] & 0xFF) << 24)
                    | ((long) (d[2] & 0xFF) << 16)
                    | ((long) (d[3] & 0xFF) << 8)
                    | (long) (d[4] & 0xFF);
            return base + (raw % span);
        } catch (Throwable ignored) {
            long fallback = Math.abs((long) input.hashCode());
            return base + (fallback % span);
        }
    }

    public static boolean isCurrentUserRoomAdmin() {
        return EveAdminConfig.isAdminAvailable();
    }

    @NonNull
    public static TLRPC.TL_channel buildVirtualChannel(
            long chatId,
            @Nullable String title,
            boolean isAdmin) {
        RoomDescriptor desc = new RoomDescriptor(
                ANNOUNCEMENTS_ROOM_ID,
                "channel",
                !TextUtils.isEmpty(title) ? title.trim() : "Announcements",
                "",
                "",
                "",
                0,
                0,
                0,
                false,
                "",
                isAdmin ? "creator" : "member",
                isAdmin,
                0L,
                RoomPermissions.all(isAdmin),
                0);
        return buildVirtualChannel(chatId, desc, isAdmin);
    }

    @NonNull
    public static TLRPC.TL_channel buildVirtualChannel(
            long chatId,
            @NonNull RoomDescriptor desc,
            boolean forceAdmin) {
        boolean isAnnouncements = ANNOUNCEMENTS_ROOM_ID.equalsIgnoreCase(desc.id) || chatId == ANNOUNCEMENTS_CHAT_ID;
        boolean isChannel = isAnnouncements || "channel".equals(desc.roomType);
        boolean isElevated = isAnnouncements
                ? (forceAdmin || isCurrentUserRoomAdmin())
                : (forceAdmin || desc.isElevatedAdmin());

        TLRPC.TL_channel channel = new TLRPC.TL_channel();
        channel.id = chatId;
        channel.access_hash = 0L;
        String plainTitle = EveAnimatedEmojiHelper.stripMarkupToPlainText(desc.title).trim();
        channel.title = !TextUtils.isEmpty(plainTitle) ? plainTitle : "EVE Room";
        channel.broadcast = isChannel;
        channel.megagroup = !isChannel;
        channel.verified = isChannel && isAnnouncements;
        channel.left = false;
        channel.kicked = false;
        channel.min = false;
        channel.date = (int) (System.currentTimeMillis() / 1000L);
        if (isChannel) {
            channel.flags |= TLRPC.Chat.FLAG_5; // broadcast
            if (channel.verified) {
                channel.flags |= TLRPC.Chat.FLAG_7;
            }
        } else {
            channel.flags |= TLRPC.Chat.FLAG_8; // megagroup
        }

        applyChannelRights(channel, desc, isChannel, isElevated);
        if (isChannel && !isElevated) {
            TLRPC.TL_chatBannedRights readOnlyRights = buildStrictReadOnlyRights(Integer.MAX_VALUE);
            channel.default_banned_rights = readOnlyRights;
            channel.banned_rights = buildStrictReadOnlyRights(Integer.MAX_VALUE);
            channel.flags |= TLRPC.Chat.FLAG_15;
        } else if (!isChannel) {
            applyGroupBannedRights(channel, desc, isElevated);
        }
        channel.photo = new TLRPC.TL_chatPhotoEmpty();
        return channel;
    }

    @NonNull
    private static TLRPC.TL_chatBannedRights buildStrictReadOnlyRights(int untilDate) {
        TLRPC.TL_chatBannedRights rights = new TLRPC.TL_chatBannedRights();
        rights.send_messages = true;
        rights.send_media = true;
        rights.send_stickers = true;
        rights.send_gifs = true;
        rights.send_games = true;
        rights.send_inline = true;
        rights.embed_links = true;
        rights.send_polls = true;
        rights.send_photos = true;
        rights.send_videos = true;
        rights.send_roundvideos = true;
        rights.send_voices = true;
        rights.send_audios = true;
        rights.send_docs = true;
        rights.send_plain = true;
        rights.pin_messages = true;
        rights.invite_users = true;
        rights.change_info = true;
        rights.manage_topics = true;
        rights.until_date = untilDate;
        return rights;
    }

    private static void applyChannelRights(
            @NonNull TLRPC.TL_channel channel,
            @NonNull RoomDescriptor desc,
            boolean isChannel,
            boolean isElevated) {
        if (isElevated) {
            channel.creator = true;
            channel.flags |= TLRPC.Chat.FLAG_0 | TLRPC.Chat.FLAG_14;
            TLRPC.TL_chatAdminRights rights = new TLRPC.TL_chatAdminRights();
            rights.post_messages = true;
            rights.edit_messages = true;
            rights.delete_messages = true;
            rights.pin_messages = true;
            rights.ban_users = true;
            rights.invite_users = true;
            rights.change_info = true;
            rights.add_admins = true;
            rights.other = true;
            rights.flags = 1 | 4 | 8 | 16 | 32 | 64 | 128 | 512 | 2048;
            channel.admin_rights = rights;
            return;
        }
        channel.creator = false;
        channel.admin_rights = null;
        if (!isChannel && (desc.permissions.canPinMessages || desc.permissions.canDeleteOthers
                || desc.permissions.canBanUsers || desc.permissions.canChangeInfo)) {
            channel.flags |= TLRPC.Chat.FLAG_14;
            TLRPC.TL_chatAdminRights rights = new TLRPC.TL_chatAdminRights();
            rights.delete_messages = desc.permissions.canDeleteOthers;
            rights.pin_messages = desc.permissions.canPinMessages;
            rights.ban_users = desc.permissions.canBanUsers;
            rights.invite_users = desc.permissions.canInviteUsers;
            rights.change_info = desc.permissions.canChangeInfo;
            channel.admin_rights = rights;
        }
    }

    private static void applyGroupBannedRights(
            @NonNull TLRPC.TL_channel channel,
            @NonNull RoomDescriptor desc,
            boolean isElevated) {
        long nowMs = System.currentTimeMillis();
        boolean timeMuted = desc.mutedUntil > nowMs;
        boolean blockedSend = !isElevated && (timeMuted || !desc.canSend || !desc.permissions.canSendMessages);
        TLRPC.TL_chatBannedRights defRights = new TLRPC.TL_chatBannedRights();
        boolean banMessages = !isElevated && !desc.permissions.canSendMessages;
        boolean banMedia = !isElevated && !desc.permissions.canSendMedia;
        defRights.send_messages = banMessages;
        defRights.send_plain = banMessages;
        defRights.send_media = banMedia;
        defRights.send_stickers = banMedia;
        defRights.send_gifs = banMedia;
        defRights.send_games = banMedia;
        defRights.send_inline = banMedia;
        defRights.embed_links = banMessages && banMedia;
        defRights.send_photos = banMedia;
        defRights.send_videos = banMedia;
        defRights.send_roundvideos = banMedia;
        defRights.send_voices = banMedia;
        defRights.send_audios = banMedia;
        defRights.send_docs = banMedia;
        defRights.send_polls = !isElevated && !desc.permissions.canSendPolls;
        defRights.pin_messages = !isElevated && !desc.permissions.canPinMessages;
        defRights.invite_users = !isElevated && !desc.permissions.canInviteUsers;
        channel.default_banned_rights = defRights;

        if (blockedSend) {
            int untilDate = timeMuted ? (int) (desc.mutedUntil / 1000L) : Integer.MAX_VALUE;
            channel.banned_rights = buildStrictReadOnlyRights(untilDate);
            channel.flags |= TLRPC.Chat.FLAG_15;
        }
    }

    @NonNull
    public static TLRPC.TL_channelFull buildVirtualChannelFull(
            long chatId,
            @Nullable String description,
            int pinnedMsgId) {
        RoomDescriptor desc = new RoomDescriptor(
                ANNOUNCEMENTS_ROOM_ID, "channel", "Announcements",
                description != null ? description : "", "", "",
                pinnedMsgId, 0, 0, false, "", "member", false, 0L,
                RoomPermissions.all(false), 0);
        return buildVirtualChannelFull(chatId, desc);
    }

    @NonNull
    public static TLRPC.TL_channelFull buildVirtualChannelFull(
            long chatId,
            @NonNull RoomDescriptor desc) {
        TLRPC.TL_channelFull full = new TLRPC.TL_channelFull();
        full.id = chatId;
        full.about = desc.description;
        full.pinned_msg_id = Math.max(0, desc.pinnedMsgId);
        if (full.pinned_msg_id > 0) {
            full.flags |= 32;
        }
        full.slowmode_seconds = Math.max(0, desc.slowModeSeconds);
        full.participants_count = Math.max(0, desc.memberCount);
        if (full.participants_count > 0) {
            full.flags |= 1;
        }
        full.available_reactions = new TLRPC.TL_chatReactionsAll();
        full.flags2 |= 1024;
        full.can_set_username = false;
        full.can_view_participants = !"channel".equals(desc.roomType);
        return full;
    }

    public static void ensureDefaultReactionsLoaded(int account) {
        Runnable task = () -> {
            try {
                MediaDataController mdc = MediaDataController.getInstance(account);
                if (ApplicationLoader.applicationContext != null && UserConfig.getInstance(account).isClientActivated()) {
                    mdc.checkStickers(MediaDataController.TYPE_EMOJI);
                }
                List<TLRPC.TL_availableReaction> existing = mdc.getEnabledReactionsList();
                if (existing != null && !existing.isEmpty()) {
                    return;
                }
                for (String emoji : DEFAULT_QUICK_REACTIONS) {
                    TLRPC.TL_availableReaction r = new TLRPC.TL_availableReaction();
                    r.reaction = emoji;
                    r.title = emoji;
                    r.inactive = false;
                    if (existing != null) {
                        existing.add(r);
                    }
                }
            } catch (Throwable ignored) {
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            try {
                AndroidUtilities.runOnUIThread(task);
            } catch (Throwable ignored) {
                task.run();
            }
        }
    }

    public static void registerVirtualRoom(int account, @NonNull RoomDescriptor desc) {
        long chatId = desc.threadTopMsgId > 0
                ? -resolveThreadDialogId(desc.id, desc.threadTopMsgId)
                : resolveChatIdForRoom(desc.id);
        if (desc.threadTopMsgId == 0) {
            roomDescriptors.put(desc.id, desc);
        }
        boolean isGlobalAdmin = isCurrentUserRoomAdmin();
        TLRPC.TL_channel channel = buildVirtualChannel(chatId, desc, isGlobalAdmin && "channel".equals(desc.roomType));
        TLRPC.TL_channelFull full = buildVirtualChannelFull(chatId, desc);
        try {
            MessagesController mc = MessagesController.getInstance(account);
            mc.putChat(channel, false);
            mc.putChatFull(full);
            ensureDefaultReactionsLoaded(account);
        } catch (Throwable ignored) {
        }
    }

    public static void registerVirtualAnnouncementsChannel(
            int account,
            @Nullable String titleOverride,
            @Nullable String descriptionOverride,
            int pinnedMsgId) {
        boolean isAdmin = isCurrentUserRoomAdmin();
        EveBackendClient.AppConfigResult cfg = null;
        try {
            cfg = EveExamRepository.getInstance().getCachedAppConfig();
        } catch (Throwable ignored) {
        }
        String resolvedTitle = !TextUtils.isEmpty(titleOverride)
                ? titleOverride
                : (cfg != null && !TextUtils.isEmpty(cfg.announcementChannelName)
                        ? cfg.announcementChannelName
                        : "Announcements");
        RoomDescriptor existing = roomDescriptors.get(ANNOUNCEMENTS_ROOM_ID);
        String resolvedDesc = !TextUtils.isEmpty(descriptionOverride)
                ? descriptionOverride
                : (existing != null && !existing.description.isEmpty()
                        ? existing.description
                        : "Official Eve updates, exam alerts, and polls");

        RoomDescriptor desc = new RoomDescriptor(
                ANNOUNCEMENTS_ROOM_ID,
                "channel",
                resolvedTitle,
                resolvedDesc,
                cfg != null && cfg.announcementChannelAvatarUrl != null ? cfg.announcementChannelAvatarUrl : "",
                cfg != null && cfg.announcementChannelAvatarEmoji != null ? cfg.announcementChannelAvatarEmoji : "",
                pinnedMsgId > 0 ? pinnedMsgId : (existing != null ? existing.pinnedMsgId : 0),
                0,
                existing != null ? existing.memberCount : 0,
                existing != null && existing.commentsEnabled,
                existing != null ? existing.linkedDiscussionRoomId : "",
                isAdmin ? "creator" : "member",
                isAdmin,
                0L,
                RoomPermissions.all(isAdmin),
                0);
        registerVirtualRoom(account, desc);
    }

    public static void registerVirtualRoomFromArgs(int account, long chatId, @Nullable Bundle args) {
        if (chatId == ANNOUNCEMENTS_CHAT_ID) {
            String titleOverride = args != null ? args.getString("eve_channel_name", null) : null;
            registerVirtualAnnouncementsChannel(account, titleOverride, null, 0);
            return;
        }
        ThreadTarget thread = threadTargetsByChatId.get(chatId);
        if (thread != null) {
            String title = args != null ? args.getString("eve_channel_name", "Comments") : "Comments";
            RoomDescriptor desc = new RoomDescriptor(
                    thread.roomId, "group", title, "Discussion thread", "", "",
                    0, 0, 0, true, "", "member", true, 0L,
                    new RoomPermissions(true, true, false, false, false, false, false, false, false),
                    thread.threadTopMsgId);
            registerVirtualRoom(account, desc);
            return;
        }
        String roomId = resolveRoomIdForDialog(-chatId);
        RoomDescriptor cached = !roomId.isEmpty() ? roomDescriptors.get(roomId) : null;
        if (cached != null) {
            registerVirtualRoom(account, cached);
            return;
        }
        String fallbackId = args != null ? args.getString("eve_virtual_room_id", roomId) : roomId;
        String roomType = args != null ? args.getString("eve_room_type", "group") : "group";
        String title = args != null ? args.getString("eve_channel_name", "EVE Room") : "EVE Room";
        String avatarUrl = args != null ? args.getString("eve_channel_avatar_url", "") : "";
        String avatarEmoji = args != null ? args.getString("eve_channel_avatar_emoji", "") : "";
        if (!TextUtils.isEmpty(fallbackId)) {
            roomToChatId.putIfAbsent(fallbackId, chatId);
            chatIdToRoom.putIfAbsent(chatId, fallbackId);
        }
        RoomDescriptor synthetic = new RoomDescriptor(
                !TextUtils.isEmpty(fallbackId) ? fallbackId : ("room-" + chatId),
                roomType != null ? roomType : "group",
                title != null ? title : "EVE Room",
                "",
                avatarUrl != null ? avatarUrl : "",
                avatarEmoji != null ? avatarEmoji : "",
                0, 0, 0, false, "",
                isCurrentUserRoomAdmin() ? "admin" : "member",
                !"channel".equals(roomType) || isCurrentUserRoomAdmin(),
                0L,
                new RoomPermissions(!"channel".equals(roomType) || isCurrentUserRoomAdmin(),
                        !"channel".equals(roomType) || isCurrentUserRoomAdmin(),
                        !"channel".equals(roomType) || isCurrentUserRoomAdmin(),
                        false, true, false, false, false, false),
                0);
        registerVirtualRoom(account, synthetic);
    }

    @NonNull
    public static Bundle buildAnnouncementsVirtualChatArgs(@Nullable EveBackendClient.AppConfigResult cfg) {
        Bundle args = new Bundle();
        args.putLong("chat_id", ANNOUNCEMENTS_CHAT_ID);
        args.putBoolean("eve_announcements_override", true);
        args.putString("eve_virtual_room_id", ANNOUNCEMENTS_ROOM_ID);
        args.putString("eve_room_type", "channel");
        String channelName = cfg != null && !TextUtils.isEmpty(cfg.announcementChannelName)
                ? cfg.announcementChannelName
                : "Announcements";
        args.putString("eve_channel_name", channelName);
        args.putString("eve_channel_avatar_url",
                cfg != null && cfg.announcementChannelAvatarUrl != null ? cfg.announcementChannelAvatarUrl : "");
        args.putString("eve_channel_avatar_emoji",
                cfg != null && cfg.announcementChannelAvatarEmoji != null ? cfg.announcementChannelAvatarEmoji : "");
        return args;
    }

    @NonNull
    public static Bundle buildVirtualRoomChatArgs(@NonNull RoomDescriptor room) {
        long chatId = room.threadTopMsgId > 0
                ? -resolveThreadDialogId(room.id, room.threadTopMsgId)
                : resolveChatIdForRoom(room.id);
        Bundle args = new Bundle();
        args.putLong("chat_id", chatId);
        args.putBoolean("eve_announcements_override", ANNOUNCEMENTS_ROOM_ID.equals(room.id));
        args.putString("eve_virtual_room_id", room.id);
        args.putString("eve_room_type", room.roomType);
        args.putString("eve_channel_name", room.title);
        args.putString("eve_channel_avatar_url", room.avatarUrl);
        args.putString("eve_channel_avatar_emoji", room.avatarEmoji);
        if (room.threadTopMsgId > 0) {
            args.putInt("eve_thread_top_msg_id", room.threadTopMsgId);
        }
        return args;
    }
}
