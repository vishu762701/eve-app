/*
 * Copyright (C) 2026 Eve
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 */

package org.telegram.ui.eve.rooms;

import android.text.TextUtils;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.eve.auth.EveAuthManager;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bidirectional mapper between EVE Backend Room Message JSON and native Telegram
 * {@link TLRPC.TL_message} / {@link MessageObject} structures.
 */
public final class EveVirtualMessageMapper {

    private static final Pattern CUSTOM_EMOJI_TAG = Pattern.compile("\\[tg_emoji:(-?[0-9]+):([^\\]]*)\\]");

    public static final class DecodedTextResult {
        public final String text;
        public final ArrayList<TLRPC.MessageEntity> entities;

        public DecodedTextResult(String text, ArrayList<TLRPC.MessageEntity> entities) {
            this.text = text;
            this.entities = entities;
        }
    }

    private EveVirtualMessageMapper() {
    }

    @NonNull
    public static DecodedTextResult decodeTextAndEntities(
            @Nullable String rawText,
            @Nullable JSONArray entitiesArray) {
        String source = rawText != null ? rawText : "";
        StringBuilder sb = new StringBuilder();
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();

        Matcher m = CUSTOM_EMOJI_TAG.matcher(source);
        int last = 0;
        while (m.find()) {
            sb.append(source, last, m.start());
            String idStr = m.group(1);
            String fallback = m.group(2);
            if (fallback == null || fallback.isEmpty()) {
                fallback = "\u2728";
            }
            int offset = sb.length();
            sb.append(fallback);
            try {
                long docId = Long.parseLong(idStr);
                if (docId != 0L) {
                    TLRPC.TL_messageEntityCustomEmoji custom = new TLRPC.TL_messageEntityCustomEmoji();
                    custom.offset = offset;
                    custom.length = fallback.length();
                    custom.document_id = docId;
                    entities.add(custom);
                }
            } catch (NumberFormatException ignored) {
            }
            last = m.end();
        }
        sb.append(source, last, source.length());
        String plain = sb.toString();

        if (entitiesArray != null) {
            for (int i = 0; i < entitiesArray.length(); i++) {
                JSONObject e = entitiesArray.optJSONObject(i);
                if (e == null) continue;
                String type = e.optString("type", "").trim();
                int offset = e.optInt("offset", -1);
                int length = e.optInt("length", 0);
                if (type.isEmpty() || offset < 0 || length <= 0 || offset + length > plain.length()) {
                    continue;
                }
                TLRPC.MessageEntity entity = createEntityFromJson(type, offset, length, e);
                if (entity != null) {
                    entities.add(entity);
                }
            }
        }
        return new DecodedTextResult(plain, entities);
    }

    @Nullable
    private static TLRPC.MessageEntity createEntityFromJson(
            @NonNull String type,
            int offset,
            int length,
            @NonNull JSONObject e) {
        TLRPC.MessageEntity entity;
        switch (type) {
            case "bold":
                entity = new TLRPC.TL_messageEntityBold();
                break;
            case "italic":
                entity = new TLRPC.TL_messageEntityItalic();
                break;
            case "underline":
                entity = new TLRPC.TL_messageEntityUnderline();
                break;
            case "strike":
                entity = new TLRPC.TL_messageEntityStrike();
                break;
            case "code":
                entity = new TLRPC.TL_messageEntityCode();
                break;
            case "pre":
                entity = new TLRPC.TL_messageEntityPre();
                break;
            case "spoiler":
                entity = new TLRPC.TL_messageEntitySpoiler();
                break;
            case "blockquote":
                entity = new TLRPC.TL_messageEntityBlockquote();
                break;
            case "url":
                entity = new TLRPC.TL_messageEntityUrl();
                break;
            case "text_url": {
                TLRPC.TL_messageEntityTextUrl tu = new TLRPC.TL_messageEntityTextUrl();
                tu.url = e.optString("url", "");
                entity = tu;
                break;
            }
            case "custom_emoji": {
                long docId = 0L;
                try {
                    String docStr = e.optString("documentId", "0");
                    docId = Long.parseLong(docStr);
                } catch (NumberFormatException ignored) {
                }
                if (docId == 0L) return null;
                TLRPC.TL_messageEntityCustomEmoji ce = new TLRPC.TL_messageEntityCustomEmoji();
                ce.document_id = docId;
                entity = ce;
                break;
            }
            default:
                return null;
        }
        entity.offset = offset;
        entity.length = length;
        return entity;
    }

    @NonNull
    public static String encodeCustomEmojiMarkup(
            @Nullable String plainText,
            @Nullable ArrayList<TLRPC.MessageEntity> entities) {
        if (plainText == null) return "";
        if (entities == null || entities.isEmpty()) return plainText;
        ArrayList<TLRPC.TL_messageEntityCustomEmoji> customs = new ArrayList<>();
        for (TLRPC.MessageEntity e : entities) {
            if (e instanceof TLRPC.TL_messageEntityCustomEmoji && e.offset >= 0 && e.length > 0 && e.offset + e.length <= plainText.length()) {
                customs.add((TLRPC.TL_messageEntityCustomEmoji) e);
            }
        }
        if (customs.isEmpty()) return plainText;
        customs.sort((a, b) -> Integer.compare(a.offset, b.offset));
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        for (TLRPC.TL_messageEntityCustomEmoji ce : customs) {
            if (ce.offset < cursor) continue;
            out.append(plainText, cursor, ce.offset);
            String fallback = plainText.substring(ce.offset, ce.offset + ce.length);
            out.append("[tg_emoji:").append(ce.document_id).append(":").append(fallback).append("]");
            cursor = ce.offset + ce.length;
        }
        if (cursor < plainText.length()) {
            out.append(plainText, cursor, plainText.length());
        }
        return out.toString();
    }

    @NonNull
    public static JSONArray serializeNonCustomEntities(@Nullable ArrayList<TLRPC.MessageEntity> entities) {
        JSONArray arr = new JSONArray();
        if (entities == null) return arr;
        for (TLRPC.MessageEntity e : entities) {
            if (e == null || e instanceof TLRPC.TL_messageEntityCustomEmoji) continue;
            String type = entityTypeName(e);
            if (type == null) continue;
            try {
                JSONObject obj = new JSONObject();
                obj.put("type", type);
                obj.put("offset", e.offset);
                obj.put("length", e.length);
                if (e instanceof TLRPC.TL_messageEntityTextUrl && !TextUtils.isEmpty(e.url)) {
                    obj.put("url", e.url);
                }
                arr.put(obj);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    @Nullable
    private static String entityTypeName(@NonNull TLRPC.MessageEntity e) {
        if (e instanceof TLRPC.TL_messageEntityBold) return "bold";
        if (e instanceof TLRPC.TL_messageEntityItalic) return "italic";
        if (e instanceof TLRPC.TL_messageEntityUnderline) return "underline";
        if (e instanceof TLRPC.TL_messageEntityStrike) return "strike";
        if (e instanceof TLRPC.TL_messageEntityCode) return "code";
        if (e instanceof TLRPC.TL_messageEntityPre) return "pre";
        if (e instanceof TLRPC.TL_messageEntitySpoiler) return "spoiler";
        if (e instanceof TLRPC.TL_messageEntityBlockquote) return "blockquote";
        if (e instanceof TLRPC.TL_messageEntityTextUrl) return "text_url";
        if (e instanceof TLRPC.TL_messageEntityUrl) return "url";
        return null;
    }

    @NonNull
    public static TLRPC.TL_message mapJsonToTLMessage(
            long dialogId,
            @NonNull JSONObject json,
            @Nullable String localMediaAttachPath) {
        return mapJsonToTLMessage(UserConfig.selectedAccount, dialogId, json, localMediaAttachPath);
    }

    @NonNull
    public static TLRPC.TL_message mapJsonToTLMessage(
            int account,
            long dialogId,
            @NonNull JSONObject json,
            @Nullable String localMediaAttachPath) {
        TLRPC.TL_message msg = new TLRPC.TL_message();
        long chatId = dialogId < 0 ? -dialogId : dialogId;
        int msgId = json.optInt("id", 0);

        msg.id = msgId;
        msg.dialog_id = dialogId;
        msg.peer_id = new TLRPC.TL_peerChannel();
        msg.peer_id.channel_id = chatId;

        String roomId = EveVirtualPeerRegistry.resolveRoomIdForDialog(dialogId);
        EveVirtualPeerRegistry.RoomDescriptor roomDesc = EveVirtualPeerRegistry.getCachedRoomDescriptor(roomId);
        boolean isThread = EveVirtualPeerRegistry.resolveThreadTargetForDialog(dialogId) != null;
        boolean isChannel = !isThread && (roomDesc == null || "channel".equals(roomDesc.roomType));
        boolean isAnnouncementsChannel = dialogId == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID
                || (isChannel && EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID.equals(roomId));
        String senderUid = json.optString("senderUid", "").trim();

        DecodedTextResult decoded = decodeTextAndEntities(
                json.optString("text", ""),
                json.optJSONArray("entities"));
        msg.message = decoded.text;
        msg.entities = decoded.entities;
        if (!msg.entities.isEmpty()) {
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }

        String mediaType = json.optString("mediaType", "").trim();
        String mediaUrl = EveBackendClient.resolveMediaUrl(json.optString("mediaUrl", ""));
        JSONObject mediaMeta = json.optJSONObject("mediaMeta");
        JSONObject pollObj = json.optJSONObject("poll");

        boolean hasStructuredMedia = ("poll".equals(mediaType) && pollObj != null)
                || ("sticker".equals(mediaType) && mediaMeta != null)
                || ("photo".equals(mediaType) && !mediaUrl.isEmpty())
                || (("video".equals(mediaType) || "gif".equals(mediaType) || "voice".equals(mediaType) || "file".equals(mediaType)) && !mediaUrl.isEmpty())
                || ("webpage".equals(mediaType) && (!mediaUrl.isEmpty() || mediaMeta != null));
        boolean isAnnouncementsRightAligned = isAnnouncementsChannel
                && ("sticker".equals(mediaType) || (!hasStructuredMedia && isEmojiOnlyText(decoded.text, decoded.entities)));

        if (isAnnouncementsRightAligned) {
            TLRPC.TL_peerUser fromUser = new TLRPC.TL_peerUser();
            fromUser.user_id = EveVirtualPeerRegistry.resolveVirtualUserId(
                    !senderUid.isEmpty() ? senderUid : "announcements_self");
            msg.from_id = fromUser;
            msg.post = false;
            msg.out = true;
        } else if (!isChannel && !senderUid.isEmpty()) {
            TLRPC.TL_peerUser fromUser = new TLRPC.TL_peerUser();
            fromUser.user_id = EveVirtualPeerRegistry.resolveVirtualUserId(senderUid);
            msg.from_id = fromUser;
            msg.post = false;
            msg.out = isCurrentEveUser(senderUid);
        } else {
            msg.from_id = new TLRPC.TL_peerChannel();
            msg.from_id.channel_id = chatId;
            msg.post = true;
            msg.out = false;
        }
        msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        msg.silent = json.optBoolean("isSilent", false);
        msg.from_scheduled = "scheduled".equals(json.optString("status", "sent"));

        long groupedId = json.optLong("groupedId", 0L);
        if (groupedId > 0L) {
            msg.grouped_id = groupedId;
            msg.flags |= 131072; // grouped_id
        }

        int commentsCount = Math.max(0, json.optInt("commentsCount", 0));
        int threadTopMsgId = json.optInt("threadTopMsgId", 0);
        boolean commentsEnabled = roomDesc != null && roomDesc.commentsEnabled;
        if (threadTopMsgId == 0 && (commentsCount > 0 || (isChannel && commentsEnabled))) {
            TLRPC.TL_messageReplies replies = new TLRPC.TL_messageReplies();
            replies.comments = true;
            replies.replies = commentsCount;
            replies.channel_id = chatId;
            replies.flags |= 1;
            msg.replies = replies;
            msg.flags |= 8388608; // replies
        }

        long createdAtMs = json.optLong("createdAt", System.currentTimeMillis());
        msg.date = (int) Math.max(1L, createdAtMs / 1000L);

        long editedAtMs = json.optLong("editedAt", 0L);
        if (editedAtMs > 0L) {
            msg.edit_date = (int) (editedAtMs / 1000L);
            msg.flags |= TLRPC.MESSAGE_FLAG_EDITED;
        }

        if (dialogId != EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID
                && !EveVirtualPeerRegistry.ANNOUNCEMENTS_ROOM_ID.equals(roomId)) {
            int viewsCount = json.optInt("viewsCount", 0);
            if (viewsCount > 0) {
                msg.views = viewsCount;
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_VIEWS;
            }
        }

        int replyToMsgId = json.optInt("replyToMsgId", 0);
        if (replyToMsgId > 0) {
            TLRPC.TL_messageReplyHeader replyHeader = new TLRPC.TL_messageReplyHeader();
            replyHeader.reply_to_msg_id = replyToMsgId;
            replyHeader.flags |= 16;
            msg.reply_to = replyHeader;
            msg.flags |= TLRPC.MESSAGE_FLAG_REPLY;
        }

        JSONObject reactionsObj = json.optJSONObject("reactions");
        if (reactionsObj != null) {
            msg.reactions = mapReactions(reactionsObj);
            if (msg.reactions != null) {
                msg.flags |= 1048576; // FLAG_20 (reactions)
            }
        }

        if ("poll".equals(mediaType) && pollObj != null) {
            msg.media = mapPollMedia(msgId, pollObj);
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        } else if ("sticker".equals(mediaType) && mediaMeta != null) {
            msg.media = mapStickerMedia(account, msgId, mediaMeta);
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        } else if ("photo".equals(mediaType) && !mediaUrl.isEmpty()) {
            msg.media = mapPhotoMedia(msgId, mediaMeta);
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        } else if (("video".equals(mediaType) || "gif".equals(mediaType) || "voice".equals(mediaType) || "file".equals(mediaType)) && !mediaUrl.isEmpty()) {
            msg.media = mapDocumentMedia(msgId, mediaType, mediaMeta);
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        } else if ("webpage".equals(mediaType) && (!mediaUrl.isEmpty() || mediaMeta != null)) {
            msg.media = mapWebPageMedia(msgId, mediaUrl, mediaMeta);
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        } else {
            msg.media = new TLRPC.TL_messageMediaEmpty();
        }

        if (!TextUtils.isEmpty(localMediaAttachPath)) {
            msg.attachPath = localMediaAttachPath;
        }
        if (!mediaUrl.isEmpty()) {
            msg.params = new java.util.HashMap<>();
            msg.params.put("eve_media_url", mediaUrl);
            msg.params.put("eve_media_type", mediaType);
        }

        return msg;
    }

    public static boolean shouldHideOutgoingChecks(@Nullable MessageObject msg) {
        return msg != null
                && msg.getDialogId() == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID
                && !EveVirtualPeerRegistry.isCurrentUserRoomAdmin();
    }

    private static boolean isCurrentEveUser(@NonNull String senderUid) {
        try {
            String currentUid = EveAuthManager.getInstance().getActiveUidSync();
            return !TextUtils.isEmpty(currentUid) && currentUid.equals(senderUid);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @NonNull
    public static MessageObject mapJsonToMessageObject(
            int account,
            long dialogId,
            @NonNull JSONObject json,
            @Nullable String localMediaAttachPath) {
        TLRPC.TL_message msg = mapJsonToTLMessage(account, dialogId, json, localMediaAttachPath);
        HashMap<Long, TLRPC.User> usersMap = null;
        if (msg.from_id instanceof TLRPC.TL_peerUser) {
            String senderUid = json.optString("senderUid", "").trim();
            if (senderUid.isEmpty()) {
                senderUid = "announcements_self";
            }
            String senderName = json.optString("senderName", "");
            TLRPC.TL_user senderUser = EveVirtualPeerRegistry.ensureVirtualUser(account, senderUid, senderName);
            usersMap = new HashMap<>(1);
            usersMap.put(senderUser.id, senderUser);
        }
        MessageObject obj = new MessageObject(account, msg, usersMap, null, false, false);
        if (dialogId == EveVirtualPeerRegistry.ANNOUNCEMENTS_DIALOG_ID) {
            boolean shouldAlignRight = obj.isSticker()
                    || obj.isAnimatedSticker()
                    || obj.type == MessageObject.TYPE_EMOJIS
                    || obj.type == MessageObject.TYPE_STICKER
                    || obj.type == MessageObject.TYPE_ANIMATED_STICKER
                    || ((msg.media == null || msg.media instanceof TLRPC.TL_messageMediaEmpty)
                            && isEmojiOnlyText(msg.message, msg.entities));
            if (shouldAlignRight && !obj.isOutOwner()) {
                msg.out = true;
                msg.post = false;
                String senderUid = json.optString("senderUid", "").trim();
                if (senderUid.isEmpty()) {
                    senderUid = "announcements_self";
                }
                TLRPC.TL_peerUser fromUser = new TLRPC.TL_peerUser();
                fromUser.user_id = EveVirtualPeerRegistry.resolveVirtualUserId(senderUid);
                msg.from_id = fromUser;
                TLRPC.TL_user senderUser = EveVirtualPeerRegistry.ensureVirtualUser(
                        account, senderUid, json.optString("senderName", ""));
                usersMap = new HashMap<>(1);
                usersMap.put(senderUser.id, senderUser);
                obj = new MessageObject(account, msg, usersMap, null, false, false);
            } else if (!shouldAlignRight && obj.isOutOwner()) {
                long chatId = dialogId < 0 ? -dialogId : dialogId;
                msg.from_id = new TLRPC.TL_peerChannel();
                msg.from_id.channel_id = chatId;
                msg.post = true;
                msg.out = false;
                obj = new MessageObject(account, msg, false, false);
            }
        }
        if (!TextUtils.isEmpty(localMediaAttachPath)) {
            obj.mediaExists = new java.io.File(localMediaAttachPath).exists();
        }

        JSONObject replyPreview = json.optJSONObject("replyPreview");
        if (replyPreview != null && msg.reply_to != null && msg.reply_to.reply_to_msg_id > 0) {
            TLRPC.TL_message replyOwner = new TLRPC.TL_message();
            replyOwner.id = replyPreview.optInt("id", msg.reply_to.reply_to_msg_id);
            replyOwner.dialog_id = dialogId;
            replyOwner.peer_id = msg.peer_id;
            replyOwner.from_id = msg.from_id;
            replyOwner.post = true;
            replyOwner.date = msg.date;
            DecodedTextResult decodedReply = decodeTextAndEntities(replyPreview.optString("text", ""), null);
            replyOwner.message = decodedReply.text;
            replyOwner.entities = decodedReply.entities;
            replyOwner.media = new TLRPC.TL_messageMediaEmpty();
            obj.replyMessageObject = new MessageObject(account, replyOwner, false, false);
        }
        return obj;
    }

    @Nullable
    public static TLRPC.TL_messageReactions mapReactions(@NonNull JSONObject reactionsObj) {
        JSONObject counts = reactionsObj.optJSONObject("counts");
        JSONArray myArr = reactionsObj.optJSONArray("myReactions");
        if (counts == null || counts.length() == 0) {
            return null;
        }
        HashSet<String> mySet = new HashSet<>();
        if (myArr != null) {
            for (int i = 0; i < myArr.length(); i++) {
                String em = myArr.optString(i, "").trim();
                if (!em.isEmpty()) mySet.add(em);
            }
        }
        TLRPC.TL_messageReactions reactions = new TLRPC.TL_messageReactions();
        reactions.can_see_list = false;
        Iterator<String> keys = counts.keys();
        int order = 0;
        while (keys.hasNext()) {
            String emoji = keys.next();
            int cnt = counts.optInt(emoji, 0);
            if (TextUtils.isEmpty(emoji) || cnt <= 0) continue;
            TLRPC.TL_reactionCount rc = new TLRPC.TL_reactionCount();
            TLRPC.TL_reactionEmoji re = new TLRPC.TL_reactionEmoji();
            re.emoticon = emoji;
            rc.reaction = re;
            rc.count = cnt;
            if (mySet.contains(emoji)) {
                rc.chosen = true;
                rc.chosen_order = order++;
                rc.flags |= 1;
            }
            reactions.results.add(rc);
        }
        return reactions.results.isEmpty() ? null : reactions;
    }

    /**
     * Compares reaction counts and current-user {@code chosen} flags between two messages.
     */
    public static boolean haveReactionsChanged(@Nullable MessageObject oldMsg, @Nullable MessageObject newMsg) {
        TLRPC.TL_messageReactions rOld = oldMsg != null && oldMsg.messageOwner != null ? oldMsg.messageOwner.reactions : null;
        TLRPC.TL_messageReactions rNew = newMsg != null && newMsg.messageOwner != null ? newMsg.messageOwner.reactions : null;
        ArrayList<TLRPC.ReactionCount> oldList = rOld != null ? rOld.results : null;
        ArrayList<TLRPC.ReactionCount> newList = rNew != null ? rNew.results : null;
        int oldSize = oldList != null ? oldList.size() : 0;
        int newSize = newList != null ? newList.size() : 0;
        if (oldSize == 0 && newSize == 0) {
            return false;
        }
        if (oldSize != newSize) {
            return true;
        }
        HashMap<String, String> oldMap = new HashMap<>(oldSize);
        for (int i = 0; i < oldSize; i++) {
            TLRPC.ReactionCount rc = oldList.get(i);
            if (rc == null) continue;
            oldMap.put(reactionKey(rc.reaction), rc.count + ":" + (rc.chosen ? 1 : 0));
        }
        for (int i = 0; i < newSize; i++) {
            TLRPC.ReactionCount rc = newList.get(i);
            if (rc == null) continue;
            String expected = rc.count + ":" + (rc.chosen ? 1 : 0);
            if (!expected.equals(oldMap.get(reactionKey(rc.reaction)))) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    private static String reactionKey(@Nullable TLRPC.Reaction r) {
        if (r instanceof TLRPC.TL_reactionEmoji && ((TLRPC.TL_reactionEmoji) r).emoticon != null) {
            return "e:" + ((TLRPC.TL_reactionEmoji) r).emoticon;
        }
        if (r instanceof TLRPC.TL_reactionCustomEmoji) {
            return "c:" + ((TLRPC.TL_reactionCustomEmoji) r).document_id;
        }
        if (r instanceof TLRPC.TL_reactionPaid) {
            return "paid";
        }
        return "";
    }

    @NonNull
    public static TLRPC.TL_messageMediaPoll mapPollMedia(int msgId, @NonNull JSONObject pollObj) {
        TLRPC.TL_messageMediaPoll mediaPoll = new TLRPC.TL_messageMediaPoll();
        TLRPC.TL_poll poll = new TLRPC.TL_poll();
        poll.id = msgId;
        poll.quiz = pollObj.optBoolean("isQuiz", false);
        poll.closed = pollObj.optBoolean("closed", false);
        poll.multiple_choice = pollObj.optBoolean("multipleChoice", false);
        poll.public_voters = !pollObj.optBoolean("anonymous", true);
        poll.flags |= (poll.closed ? 1 : 0) | (poll.public_voters ? 2 : 0) | (poll.multiple_choice ? 4 : 0) | (poll.quiz ? 8 : 0);

        TLRPC.TL_textWithEntities qText = new TLRPC.TL_textWithEntities();
        qText.text = pollObj.optString("question", "");
        poll.question = qText;

        JSONArray options = pollObj.optJSONArray("options");
        int optionCount = options != null ? options.length() : 0;
        for (int i = 0; i < optionCount; i++) {
            TLRPC.TL_pollAnswer ans = new TLRPC.TL_pollAnswer();
            TLRPC.TL_textWithEntities ansText = new TLRPC.TL_textWithEntities();
            ansText.text = options.optString(i, "");
            ans.text = ansText;
            ans.option = new byte[] { (byte) i };
            poll.answers.add(ans);
        }

        TLRPC.TL_pollResults results = new TLRPC.TL_pollResults();
        results.total_voters = pollObj.optInt("totalVotes", 0);
        results.flags |= 4; // total_voters

        int myVote = pollObj.isNull("myVote") ? -1 : pollObj.optInt("myVote", -1);
        int correctIdx = pollObj.isNull("correctOptionIndex") ? -1 : pollObj.optInt("correctOptionIndex", -1);
        JSONArray countsArr = pollObj.optJSONArray("optionCounts");
        boolean hasAnyCounts = countsArr != null && countsArr.length() > 0 && (myVote >= 0 || poll.closed || correctIdx >= 0);

        if (hasAnyCounts) {
            results.flags |= 2; // results
            for (int i = 0; i < optionCount; i++) {
                TLRPC.TL_pollAnswerVoters pav = new TLRPC.TL_pollAnswerVoters();
                pav.option = new byte[] { (byte) i };
                pav.chosen = (myVote == i);
                pav.correct = (correctIdx == i);
                pav.voters = countsArr.optInt(i, 0);
                pav.flags = (pav.chosen ? 1 : 0) | (pav.correct ? 2 : 0) | 4;
                results.results.add(pav);
            }
        }
        String explanation = pollObj.optString("explanation", "");
        if (!TextUtils.isEmpty(explanation)) {
            results.solution = explanation;
            results.flags |= 16;
        }

        mediaPoll.poll = poll;
        mediaPoll.results = results;
        return mediaPoll;
    }

    private static boolean isEmojiOnlyText(
            @Nullable String text,
            @Nullable ArrayList<TLRPC.MessageEntity> entities) {
        return isEmojiOnlyTextWithLimit(text, entities, 3);
    }

    /**
     * Returns true when {@code text} contains only Unicode or custom emojis (any count >= 1),
     * with no regular text or non-emoji formatting entities.
     */
    public static boolean isPureEmojiMessage(
            @Nullable String text,
            @Nullable ArrayList<TLRPC.MessageEntity> entities) {
        return isEmojiOnlyTextWithLimit(text, entities, Integer.MAX_VALUE);
    }

    private static boolean isEmojiOnlyTextWithLimit(
            @Nullable String text,
            @Nullable ArrayList<TLRPC.MessageEntity> entities,
            int maxEmojiCount) {
        if (TextUtils.isEmpty(text)) {
            return false;
        }
        boolean[] coveredByCustom = new boolean[text.length()];
        int customCount = 0;
        if (entities != null) {
            for (TLRPC.MessageEntity e : entities) {
                if (e == null) continue;
                if (!(e instanceof TLRPC.TL_messageEntityCustomEmoji)) {
                    return false;
                }
                if (e.offset >= 0 && e.length > 0 && e.offset + e.length <= text.length()) {
                    customCount++;
                    for (int i = e.offset; i < e.offset + e.length; i++) {
                        coveredByCustom[i] = true;
                    }
                }
            }
        }
        StringBuilder remaining = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            if (!coveredByCustom[i]) {
                char c = text.charAt(i);
                if (!Character.isWhitespace(c) && c != '\uFE0F' && c != '\u200D') {
                    remaining.append(c);
                }
            }
        }
        if (remaining.length() == 0) {
            return customCount >= 1 && customCount <= maxEmojiCount;
        }
        if (Emoji.isValidEmoji(remaining.toString())) {
            return customCount + 1 <= maxEmojiCount;
        }
        ArrayList<Emoji.EmojiSpanRange> parsed = Emoji.parseEmojis(remaining);
        if (parsed == null || parsed.isEmpty()) {
            return false;
        }
        int coveredChars = 0;
        for (Emoji.EmojiSpanRange r : parsed) {
            coveredChars += Math.max(0, r.end - r.start);
        }
        return coveredChars >= remaining.length() && (customCount + parsed.size()) <= maxEmojiCount;
    }

    @NonNull
    private static TLRPC.TL_messageMediaDocument mapStickerMedia(int account, int msgId, @NonNull JSONObject meta) {
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        long docId = msgId;
        String rawDocId = meta.optString("docId", meta.optString("stickerDocId", ""));
        if (!TextUtils.isEmpty(rawDocId)) {
            try {
                docId = Long.parseLong(rawDocId);
            } catch (NumberFormatException ignored) {
            }
        }
        long accessHash = 0L;
        String rawAccessHash = meta.optString("accessHash", meta.optString("stickerAccessHash", "0"));
        if (!TextUtils.isEmpty(rawAccessHash)) {
            try {
                accessHash = Long.parseLong(rawAccessHash);
            } catch (NumberFormatException ignored) {
            }
        }
        String setId = meta.optString("setId", meta.optString("stickerSetId", ""));
        String setHash = meta.optString("setAccessHash", meta.optString("stickerSetAccessHash", ""));

        TLRPC.Document resolvedDoc = tryResolveRealStickerDocument(account, docId, setId, setHash);
        if (resolvedDoc != null) {
            media.document = resolvedDoc;
            media.flags |= 1;
            return media;
        }

        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = docId;
        doc.access_hash = accessHash;
        doc.dc_id = meta.has("dcId")
                ? Math.max(1, meta.optInt("dcId", 2))
                : Math.max(1, meta.optInt("stickerDcId", 2));
        String mimeType = meta.optString("mimeType", meta.optString("stickerMimeType", "application/x-tgsticker"));
        if (!"application/x-tgsticker".equals(mimeType)
                && !"video/webm".equals(mimeType)
                && !"image/webp".equals(mimeType)) {
            mimeType = "application/x-tgsticker";
        }
        doc.mime_type = mimeType;

        long docSize = meta.has("size")
                ? meta.optLong("size", 0L)
                : meta.optLong("sizeBytes", 0L);
        doc.size = Math.max(4096L, docSize);

        String fileRefB64 = meta.optString("fileReferenceBase64", "");
        if (!TextUtils.isEmpty(fileRefB64)) {
            try {
                doc.file_reference = Base64.decode(fileRefB64, Base64.DEFAULT);
            } catch (Throwable ignored) {
                doc.file_reference = new byte[0];
            }
        } else {
            doc.file_reference = new byte[0];
        }

        // Ensure thumbs is non-empty so MessageObject.isAnimatedStickerDocument(doc, true) returns true for .tgs
        TLRPC.TL_photoSizeEmpty thumb = new TLRPC.TL_photoSizeEmpty();
        thumb.type = "s";
        thumb.w = 128;
        thumb.h = 128;
        doc.thumbs.add(thumb);

        TLRPC.TL_documentAttributeSticker stickerAttr = new TLRPC.TL_documentAttributeSticker();
        stickerAttr.alt = meta.optString("emoji", meta.optString("stickerEmoji", "\u2728"));
        if (!TextUtils.isEmpty(setId)) {
            try {
                TLRPC.TL_inputStickerSetID set = new TLRPC.TL_inputStickerSetID();
                set.id = Long.parseLong(setId);
                set.access_hash = TextUtils.isEmpty(setHash) ? 0L : Long.parseLong(setHash);
                stickerAttr.stickerset = set;
            } catch (NumberFormatException ignored) {
                stickerAttr.stickerset = new TLRPC.TL_inputStickerSetEmpty();
            }
        } else {
            stickerAttr.stickerset = new TLRPC.TL_inputStickerSetEmpty();
        }
        TLRPC.TL_documentAttributeImageSize sizeAttr = new TLRPC.TL_documentAttributeImageSize();
        sizeAttr.w = Math.max(64, meta.optInt("w", 512));
        sizeAttr.h = Math.max(64, meta.optInt("h", 512));
        doc.attributes.add(stickerAttr);
        doc.attributes.add(sizeAttr);
        media.document = doc;
        media.flags |= 1;
        return media;
    }

    @Nullable
    private static TLRPC.Document tryResolveRealStickerDocument(
            int account,
            long docId,
            @Nullable String setIdStr,
            @Nullable String setAccessHashStr) {
        if (docId == 0L || ApplicationLoader.applicationContext == null) {
            return null;
        }
        try {
            TLRPC.Document fetched = AnimatedEmojiDrawable.findDocument(account, docId);
            if (fetched != null && (MessageObject.isStickerDocument(fetched)
                    || MessageObject.isAnimatedStickerDocument(fetched, true))) {
                return fetched;
            }
            MediaDataController mdc = MediaDataController.getInstance(account);
            if (mdc == null) {
                return null;
            }
            int[] types = new int[] {
                    MediaDataController.TYPE_IMAGE,
                    MediaDataController.TYPE_EMOJI,
                    MediaDataController.TYPE_MASK,
                    MediaDataController.TYPE_EMOJIPACKS
            };
            for (int type : types) {
                ArrayList<TLRPC.Document> recent = mdc.getRecentStickers(type);
                if (recent != null) {
                    for (int i = 0; i < recent.size(); i++) {
                        TLRPC.Document d = recent.get(i);
                        if (d != null && d.id == docId) {
                            return d;
                        }
                    }
                }
                ArrayList<TLRPC.TL_messages_stickerSet> sets = mdc.getStickerSets(type);
                if (sets != null) {
                    for (int s = 0; s < sets.size(); s++) {
                        TLRPC.TL_messages_stickerSet set = sets.get(s);
                        if (set == null || set.documents == null) continue;
                        for (int j = 0; j < set.documents.size(); j++) {
                            TLRPC.Document d = set.documents.get(j);
                            if (d != null && d.id == docId) {
                                return d;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @NonNull
    private static TLRPC.TL_messageMediaPhoto mapPhotoMedia(int msgId, @Nullable JSONObject meta) {
        TLRPC.TL_messageMediaPhoto media = new TLRPC.TL_messageMediaPhoto();
        TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.id = msgId;
        TLRPC.TL_photoSize size = new TLRPC.TL_photoSize();
        size.type = "y";
        size.w = meta != null ? Math.max(320, meta.optInt("width", 1080)) : 1080;
        size.h = meta != null ? Math.max(240, meta.optInt("height", 720)) : 720;
        size.size = meta != null ? meta.optInt("sizeBytes", 0) : 0;
        photo.sizes.add(size);
        media.photo = photo;
        media.flags |= 1;
        return media;
    }

    @NonNull
    private static TLRPC.TL_messageMediaDocument mapDocumentMedia(
            int msgId,
            @NonNull String mediaType,
            @Nullable JSONObject meta) {
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = msgId;
        doc.size = meta != null ? meta.optLong("sizeBytes", 0L) : 0L;
        doc.mime_type = meta != null && !TextUtils.isEmpty(meta.optString("mimeType", ""))
                ? meta.optString("mimeType", "")
                : ("video".equals(mediaType) ? "video/mp4" : "voice".equals(mediaType) ? "audio/ogg" : "application/octet-stream");

        if ("voice".equals(mediaType)) {
            TLRPC.TL_documentAttributeAudio audioAttr = new TLRPC.TL_documentAttributeAudio();
            audioAttr.voice = true;
            audioAttr.duration = meta != null ? Math.max(1, meta.optInt("duration", 5)) : 5;
            doc.attributes.add(audioAttr);
        } else if ("gif".equals(mediaType)) {
            doc.mime_type = meta != null && !TextUtils.isEmpty(meta.optString("mimeType", ""))
                    ? meta.optString("mimeType", "")
                    : "video/mp4";
            TLRPC.TL_documentAttributeAnimated animAttr = new TLRPC.TL_documentAttributeAnimated();
            TLRPC.TL_documentAttributeVideo videoAttr = new TLRPC.TL_documentAttributeVideo();
            videoAttr.w = meta != null ? Math.max(240, meta.optInt("width", 480)) : 480;
            videoAttr.h = meta != null ? Math.max(180, meta.optInt("height", 360)) : 360;
            videoAttr.duration = meta != null ? Math.max(1, meta.optInt("duration", 3)) : 3;
            doc.attributes.add(animAttr);
            doc.attributes.add(videoAttr);
        } else if ("video".equals(mediaType)) {
            TLRPC.TL_documentAttributeVideo videoAttr = new TLRPC.TL_documentAttributeVideo();
            videoAttr.w = meta != null ? Math.max(320, meta.optInt("width", 1280)) : 1280;
            videoAttr.h = meta != null ? Math.max(240, meta.optInt("height", 720)) : 720;
            videoAttr.duration = meta != null ? Math.max(1, meta.optInt("duration", 10)) : 10;
            doc.attributes.add(videoAttr);
        } else {
            TLRPC.TL_documentAttributeFilename fnAttr = new TLRPC.TL_documentAttributeFilename();
            fnAttr.file_name = meta != null && !TextUtils.isEmpty(meta.optString("fileName", ""))
                    ? meta.optString("fileName", "")
                    : ("attachment_" + msgId);
            doc.attributes.add(fnAttr);
        }
        media.document = doc;
        media.flags |= 1;
        return media;
    }

    @NonNull
    private static TLRPC.TL_messageMediaWebPage mapWebPageMedia(
            int msgId,
            @NonNull String mediaUrl,
            @Nullable JSONObject meta) {
        TLRPC.TL_messageMediaWebPage media = new TLRPC.TL_messageMediaWebPage();
        TLRPC.TL_webPage wp = new TLRPC.TL_webPage();
        wp.id = msgId;
        wp.url = meta != null && !TextUtils.isEmpty(meta.optString("webpageUrl", ""))
                ? meta.optString("webpageUrl", "")
                : mediaUrl;
        wp.display_url = wp.url;
        wp.title = meta != null ? meta.optString("webpageTitle", "") : "";
        wp.description = meta != null ? meta.optString("webpageDescription", "") : "";
        if (!TextUtils.isEmpty(wp.title)) wp.flags |= 4;
        if (!TextUtils.isEmpty(wp.description)) wp.flags |= 8;
        media.webpage = wp;
        return media;
    }
}
