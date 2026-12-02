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
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.eve.admin.EveAdminConfig;
import org.telegram.ui.eve.admin.EveAdminModels;
import org.telegram.ui.eve.admin.EveAdminUiChrome;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.ui.eve.exams.EveExamRepository;

import java.util.List;

/**
 * Registry and factory for EVE virtual peers backed 100% by EVE's Cloudflare Worker API.
 * Virtual channel IDs live in [900_000_000_000L .. 900_999_999_999L], completely disjoint
 * from real Telegram MTProto user/chat/channel IDs.
 */
public final class EveVirtualPeerRegistry {

    public static final long VIRTUAL_CHANNEL_ID_BASE = 900_000_000_000L;
    public static final long VIRTUAL_CHANNEL_ID_MAX = 900_999_999_999L;

    public static final long ANNOUNCEMENTS_CHAT_ID = 900_000_000_001L;
    public static final long ANNOUNCEMENTS_DIALOG_ID = -ANNOUNCEMENTS_CHAT_ID;
    public static final String ANNOUNCEMENTS_ROOM_ID = "announcements";

    private static final String[] DEFAULT_QUICK_REACTIONS = {
            "\uD83D\uDC4D", "\u2764", "\uD83D\uDD25", "\uD83C\uDF89", "\uD83D\uDC4F", "\uD83E\uDD29", "\uD83E\uDD14"
    };

    private EveVirtualPeerRegistry() {
    }

    public static boolean isVirtualChatId(long chatId) {
        return chatId >= VIRTUAL_CHANNEL_ID_BASE && chatId <= VIRTUAL_CHANNEL_ID_MAX;
    }

    public static boolean isVirtualDialogId(long dialogId) {
        return dialogId < 0L && isVirtualChatId(-dialogId);
    }

    @NonNull
    public static String resolveRoomIdForDialog(long dialogId) {
        if (dialogId == ANNOUNCEMENTS_DIALOG_ID) {
            return ANNOUNCEMENTS_ROOM_ID;
        }
        return "";
    }

    public static long resolveDialogIdForRoom(@Nullable String roomId) {
        if (ANNOUNCEMENTS_ROOM_ID.equalsIgnoreCase(roomId != null ? roomId.trim() : "")) {
            return ANNOUNCEMENTS_DIALOG_ID;
        }
        return 0L;
    }

    public static boolean isCurrentUserRoomAdmin() {
        return EveAdminConfig.isAdminAvailable()
                && EveAdminUiChrome.hasCachedAdminRight(EveAdminModels.RIGHT_SEND_BROADCASTS);
    }

    @NonNull
    public static TLRPC.TL_channel buildVirtualChannel(
            long chatId,
            @Nullable String title,
            boolean isAdmin) {
        TLRPC.TL_channel channel = new TLRPC.TL_channel();
        channel.id = chatId;
        channel.access_hash = 0L;
        channel.title = !TextUtils.isEmpty(title) ? title.trim() : "Announcements";
        channel.broadcast = true;
        channel.megagroup = false;
        channel.verified = true;
        channel.left = false;
        channel.kicked = false;
        channel.min = false;
        channel.date = (int) (System.currentTimeMillis() / 1000L);
        channel.flags |= TLRPC.Chat.FLAG_5 | TLRPC.Chat.FLAG_7; // broadcast + verified
        if (isAdmin) {
            channel.creator = true;
            channel.flags |= TLRPC.Chat.FLAG_0 | TLRPC.Chat.FLAG_14; // creator + admin_rights
            TLRPC.TL_chatAdminRights rights = new TLRPC.TL_chatAdminRights();
            rights.post_messages = true;
            rights.edit_messages = true;
            rights.delete_messages = true;
            rights.pin_messages = true;
            rights.flags = 8 | 16 | 32 | 128;
            channel.admin_rights = rights;
        } else {
            channel.creator = false;
            channel.admin_rights = null;
        }
        channel.photo = new TLRPC.TL_chatPhotoEmpty();
        return channel;
    }

    @NonNull
    public static TLRPC.TL_channelFull buildVirtualChannelFull(
            long chatId,
            @Nullable String description,
            int pinnedMsgId) {
        TLRPC.TL_channelFull full = new TLRPC.TL_channelFull();
        full.id = chatId;
        full.about = description != null ? description : "";
        full.pinned_msg_id = Math.max(0, pinnedMsgId);
        if (full.pinned_msg_id > 0) {
            full.flags |= 32;
        }
        full.available_reactions = new TLRPC.TL_chatReactionsAll();
        full.flags2 |= 1024;
        full.can_set_username = false;
        full.can_view_participants = false;
        return full;
    }

    public static void ensureDefaultReactionsLoaded(int account) {
        try {
            MediaDataController mdc = MediaDataController.getInstance(account);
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
        String resolvedDesc = !TextUtils.isEmpty(descriptionOverride)
                ? descriptionOverride
                : "Official Eve updates, exam alerts, and polls";

        TLRPC.TL_channel channel = buildVirtualChannel(ANNOUNCEMENTS_CHAT_ID, resolvedTitle, isAdmin);
        TLRPC.TL_channelFull full = buildVirtualChannelFull(ANNOUNCEMENTS_CHAT_ID, resolvedDesc, pinnedMsgId);
        try {
            MessagesController mc = MessagesController.getInstance(account);
            mc.putChat(channel, true);
            mc.putChatFull(full);
            ensureDefaultReactionsLoaded(account);
        } catch (Throwable ignored) {
            // Safe no-op in pure JVM tests where ApplicationLoader is absent.
        }
    }

    @NonNull
    public static Bundle buildAnnouncementsVirtualChatArgs(@Nullable EveBackendClient.AppConfigResult cfg) {
        Bundle args = new Bundle();
        args.putLong("chat_id", ANNOUNCEMENTS_CHAT_ID);
        args.putBoolean("eve_announcements_override", true);
        args.putString("eve_virtual_room_id", ANNOUNCEMENTS_ROOM_ID);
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
}
