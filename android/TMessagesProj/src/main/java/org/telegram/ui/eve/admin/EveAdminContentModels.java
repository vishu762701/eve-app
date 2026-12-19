package org.telegram.ui.eve.admin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Domain JSON parsers for Banners, Polls/Quizzes, Broadcasts, Flagged Reports, and Feedback.
 */
public final class EveAdminContentModels {

    private EveAdminContentModels() {
    }

    public static EveAdminModels.BannerStats parseBannerStats(JSONObject statsObj) {
        if (statsObj == null) return EveAdminModels.BannerStats.EMPTY;
        return new EveAdminModels.BannerStats(
                statsObj.optInt("todayViews", 0),
                statsObj.optInt("todayClicks", 0),
                statsObj.optInt("last7Views", 0),
                statsObj.optInt("last7Clicks", 0),
                statsObj.optInt("totalViews", 0),
                statsObj.optInt("totalClicks", 0),
                statsObj.optDouble("ctrPercent", 0.0));
    }

    public static EveAdminModels.BannerKillSwitches parseBannerKillSwitches(JSONObject obj) {
        if (obj == null) return new EveAdminModels.BannerKillSwitches(false, false);
        return new EveAdminModels.BannerKillSwitches(
                obj.optBoolean("bannersDisabled", obj.optBoolean("banners_disabled", false)),
                obj.optBoolean("popupsDisabled", obj.optBoolean("popups_disabled", false)));
    }

    public static List<EveAdminModels.BannerItem> parseBannerList(JSONArray arr) {
        List<EveAdminModels.BannerItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(parseBannerObject(o, i));
        }
        return out;
    }

    public static EveAdminModels.BannerItem parseBannerObject(JSONObject o, int fallbackOrder) {
        String url = EveAdminSystemModels.clean(o, "imageUrl", EveAdminSystemModels.clean(o, "image_url", ""));
        String sp = EveAdminSystemModels.clean(o, "storagePath", EveAdminSystemModels.clean(o, "storage_path", ""));
        String mType = EveAdminSystemModels.clean(o, "mediaType", EveAdminSystemModels.clean(o, "media_type", ""));
        String linkUrl = EveAdminSystemModels.clean(o, "linkUrl", EveAdminSystemModels.clean(o, "link_url", ""));
        String linkLabel = EveAdminSystemModels.clean(o, "linkLabel", EveAdminSystemModels.clean(o, "link_label", ""));
        boolean active = o.optBoolean("active", o.optInt("active", 1) != 0);
        int sortOrder = o.optInt("order", o.optInt("sortOrder", o.optInt("sort_order", fallbackOrder)));
        String placement = EveAdminSystemModels.clean(o, "placement", "home");
        String targetExamId = EveAdminSystemModels.clean(o, "targetExamId", EveAdminSystemModels.clean(o, "target_exam_id", ""));
        String contentKind = EveAdminSystemModels.clean(o, "contentKind", EveAdminSystemModels.clean(o, "content_kind", "media"));
        String sizePreset = EveAdminSystemModels.clean(o, "sizePreset", EveAdminSystemModels.clean(o, "size_preset", ""));
        int customHeightDp = o.optInt("customHeightDp", o.optInt("custom_height_dp", 0));
        String linkDisplayMode = EveAdminSystemModels.clean(o, "linkDisplayMode", EveAdminSystemModels.clean(o, "link_display_mode", ""));
        String actionType = EveAdminSystemModels.clean(o, "actionType", EveAdminSystemModels.clean(o, "action_type", ""));
        String actionTarget = EveAdminSystemModels.clean(o, "actionTarget", EveAdminSystemModels.clean(o, "action_target", ""));
        String stickerDescriptor = EveAdminSystemModels.clean(o, "stickerDescriptor", EveAdminSystemModels.clean(o, "sticker_descriptor", ""));
        String wishTitle = EveAdminSystemModels.clean(o, "wishTitle", EveAdminSystemModels.clean(o, "wish_title", ""));
        String wishSubtitle = EveAdminSystemModels.clean(o, "wishSubtitle", EveAdminSystemModels.clean(o, "wish_subtitle", ""));
        String wishBgColors = EveAdminSystemModels.clean(o, "wishBgColors", EveAdminSystemModels.clean(o, "wish_bg_colors", ""));
        boolean hideClose = o.optBoolean("hideCloseButton", o.optInt("hide_close_button", 0) != 0);
        int autoDismissSeconds = o.optInt("autoDismissSeconds", o.optInt("auto_dismiss_seconds", 0));
        long targetAt = o.optLong("targetAt", o.optLong("target_at", 0L));
        String timezone = EveAdminSystemModels.clean(o, "timezone", "Asia/Kolkata");
        String expiredMode = EveAdminSystemModels.clean(o, "countdownExpiredMode", EveAdminSystemModels.clean(o, "countdown_expired_mode", "hide"));
        String expiredText = EveAdminSystemModels.clean(o, "countdownExpiredText", EveAdminSystemModels.clean(o, "countdown_expired_text", ""));
        int maxImp = o.optInt("maxImpressionsPerDevice", o.optInt("max_impressions_per_device", 0));
        String freqWin = EveAdminSystemModels.clean(o, "frequencyWindow", EveAdminSystemModels.clean(o, "frequency_window", "lifetime"));
        int capVersion = o.optInt("capVersion", o.optInt("cap_version", 1));
        long startsAt = o.optLong("startsAt", o.optLong("starts_at", 0L));
        long endsAt = o.optLong("endsAt", o.optLong("ends_at", 0L));
        String status = EveAdminSystemModels.clean(o, "status", active ? "active" : "paused");
        String posterUrl = EveAdminSystemModels.clean(o, "posterUrl", EveAdminSystemModels.clean(o, "poster_url", ""));
        String fallbackMediaUrl = EveAdminSystemModels.clean(o, "fallbackMediaUrl", EveAdminSystemModels.clean(o, "fallback_media_url", ""));
        String contentDescription = EveAdminSystemModels.clean(o, "contentDescription", EveAdminSystemModels.clean(o, "content_description", ""));
        long deletedAt = o.isNull("deletedAt") ? o.optLong("deleted_at", 0L) : o.optLong("deletedAt", 0L);
        long updatedAt = o.optLong("updatedAt", o.optLong("updated_at", 0L));
        String targetTier = EveAdminSystemModels.clean(o, "targetTier", EveAdminSystemModels.clean(o, "target_tier", "all"));
        EveAdminModels.BannerStats stats = parseBannerStats(o.optJSONObject("stats"));
        return new EveAdminModels.BannerItem(
                EveAdminSystemModels.clean(o, "id", ""),
                url,
                linkUrl,
                linkLabel,
                sortOrder,
                mType,
                active,
                sp,
                placement,
                targetExamId,
                contentKind,
                sizePreset,
                customHeightDp,
                linkDisplayMode,
                actionType,
                actionTarget,
                stickerDescriptor,
                wishTitle,
                wishSubtitle,
                wishBgColors,
                hideClose,
                autoDismissSeconds,
                targetAt,
                timezone,
                expiredMode,
                expiredText,
                maxImp,
                freqWin,
                capVersion,
                startsAt,
                endsAt,
                status,
                posterUrl,
                fallbackMediaUrl,
                contentDescription,
                deletedAt,
                updatedAt,
                targetTier,
                stats);
    }

    public static List<EveAdminModels.PollItem> parsePollList(JSONArray arr) {
        List<EveAdminModels.PollItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            List<String> opts = new ArrayList<>();
            JSONArray oArr = o.optJSONArray("options");
            if (oArr != null) {
                for (int j = 0; j < oArr.length(); j++) {
                    String s = oArr.optString(j, "").trim();
                    if (!s.isEmpty()) opts.add(s);
                }
            }
            Map<Integer, Integer> countsMap = new HashMap<>();
            int sumVotes = 0;
            JSONObject vc = o.optJSONObject("voteCounts");
            if (vc != null) {
                for (int j = 0; j < opts.size(); j++) {
                    int count = Math.max(0, vc.optInt(String.valueOf(j), 0));
                    countsMap.put(j, count);
                    sumVotes += count;
                }
            } else {
                sumVotes = Math.max(0, o.optInt("totalVotes", 0));
            }
            int total = o.has("totalVotes") && vc == null ? Math.max(0, o.optInt("totalVotes", sumVotes)) : sumVotes;
            boolean isQuiz = o.optBoolean("isQuiz", o.optInt("is_quiz", 1) == 1);
            int correctIdx = (o.has("correctOptionIndex") && !o.isNull("correctOptionIndex"))
                    ? o.optInt("correctOptionIndex", -1)
                    : (o.has("correct_option_index") && !o.isNull("correct_option_index") ? o.optInt("correct_option_index", -1) : -1);
            int accuracyPercent = (o.has("accuracyPercent") && !o.isNull("accuracyPercent"))
                    ? o.optInt("accuracyPercent", -1)
                    : -1;
            out.add(new EveAdminModels.PollItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "question", ""),
                    opts,
                    o.optBoolean("active", o.optBoolean("isActive", o.optInt("is_active", 1) == 1)),
                    total,
                    countsMap,
                    o.optLong("createdAt", o.optLong("created_at", 0L)),
                    o.optLong("endsAt", o.optLong("ends_at", 0L)),
                    EveAdminSystemModels.clean(o, "createdBy", EveAdminSystemModels.clean(o, "created_by", "")),
                    isQuiz,
                    correctIdx,
                    EveAdminSystemModels.clean(o, "explanation", ""),
                    accuracyPercent,
                    EveAdminSystemModels.clean(o, "targetCategory", EveAdminSystemModels.clean(o, "target_category", "All Users")),
                    EveAdminSystemModels.clean(o, "targetExamId", EveAdminSystemModels.clean(o, "target_exam_id", "")),
                    o.optBoolean("isSilent", o.optInt("is_silent", 0) == 1),
                    o.optLong("roomMsgId", o.optLong("room_msg_id", 0L))
            ));
        }
        return out;
    }

    public static List<EveAdminModels.BroadcastItem> parseBroadcastList(JSONArray arr) {
        List<EveAdminModels.BroadcastItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.BroadcastItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "title", ""),
                    EveAdminSystemModels.clean(o, "message", ""),
                    o.optLong("sentAt", o.optLong("sent_at", 0L)),
                    EveAdminSystemModels.clean(o, "sentBy", EveAdminSystemModels.clean(o, "sent_by", "")),
                    EveAdminSystemModels.clean(o, "stickerDocId", EveAdminSystemModels.clean(o, "sticker_doc_id", "")),
                    EveAdminSystemModels.clean(o, "stickerAccessHash", EveAdminSystemModels.clean(o, "sticker_access_hash", "")),
                    o.optInt("stickerDcId", o.optInt("sticker_dc_id", 0)),
                    EveAdminSystemModels.clean(o, "stickerEmoji", EveAdminSystemModels.clean(o, "sticker_emoji", "")),
                    EveAdminSystemModels.clean(o, "status", "sent"),
                    o.optLong("scheduledAt", o.optLong("scheduled_at", 0L)),
                    o.optLong("updatedAt", o.optLong("updated_at", 0L)),
                    EveAdminSystemModels.clean(o, "targetCategory", EveAdminSystemModels.clean(o, "target_category", "All Users")),
                    EveAdminSystemModels.clean(o, "targetExamId", EveAdminSystemModels.clean(o, "target_exam_id", "")),
                    o.optBoolean("isSilent", o.optInt("is_silent", 0) == 1),
                    o.optBoolean("isPinned", o.optInt("is_pinned", 0) == 1),
                    o.optLong("pinnedUntil", o.optLong("pinned_until", 0L)),
                    o.optLong("roomMsgId", o.optLong("room_msg_id", 0L))
            ));
        }
        return out;
    }

    public static List<EveAdminModels.ModerationInboxItem> parseModerationInboxList(JSONArray arr) {
        List<EveAdminModels.ModerationInboxItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.ModerationInboxItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "kind", "report"),
                    EveAdminSystemModels.clean(o, "status", "new"),
                    EveAdminSystemModels.clean(o, "title", ""),
                    EveAdminSystemModels.clean(o, "snippet", ""),
                    EveAdminSystemModels.clean(o, "reason", ""),
                    EveAdminSystemModels.clean(o, "comment", ""),
                    EveAdminSystemModels.clean(o, "studentEmail", ""),
                    EveAdminSystemModels.clean(o, "studentName", ""),
                    EveAdminSystemModels.clean(o, "questionId", ""),
                    EveAdminSystemModels.clean(o, "examId", ""),
                    EveAdminSystemModels.clean(o, "examName", ""),
                    EveAdminSystemModels.clean(o, "adminReply", ""),
                    o.optLong("timestamp", 0L)
            ));
        }
        return out;
    }

    public static List<EveAdminModels.QuestionReportItem> parseQuestionReportList(JSONArray arr) {
        List<EveAdminModels.QuestionReportItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String reasonSummary = "";
            JSONObject rc = o.optJSONObject("reasonCounts");
            if (rc != null) {
                List<java.util.Map.Entry<String, Integer>> pairs = new ArrayList<>();
                java.util.Iterator<String> keys = rc.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    int v = rc.optInt(k, 0);
                    if (v > 0) pairs.add(new java.util.AbstractMap.SimpleEntry<>(k, v));
                }
                pairs.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < Math.min(3, pairs.size()); j++) {
                    if (sb.length() > 0) sb.append(" • ");
                    sb.append(pairs.get(j).getValue()).append(' ').append(pairs.get(j).getKey());
                }
                reasonSummary = sb.toString();
            }
            out.add(new EveAdminModels.QuestionReportItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "questionId", EveAdminSystemModels.clean(o, "question_id", "")),
                    EveAdminSystemModels.clean(o, "examName", ""),
                    EveAdminSystemModels.clean(o, "questionText", ""),
                    EveAdminSystemModels.clean(o, "reason", ""),
                    EveAdminSystemModels.clean(o, "comment", ""),
                    EveAdminSystemModels.clean(o, "studentEmail", ""),
                    EveAdminSystemModels.clean(o, "status", "pending"),
                    o.optLong("latestReportAt", o.optLong("timestamp", 0L)),
                    EveAdminSystemModels.clean(o, "groupKey", ""),
                    EveAdminSystemModels.clean(o, "reportType", "content"),
                    o.optInt("reportCycleId", 1),
                    o.optBoolean("isReopened", false),
                    o.optInt("distinctReporters", 1),
                    o.optInt("totalReports", 1),
                    reasonSummary,
                    o.optLong("oldestPendingAt", o.optLong("timestamp", 0L)),
                    EveAdminSystemModels.clean(o, "dismissReason", ""),
                    EveAdminSystemModels.clean(o, "resolutionNote", ""),
                    o.optLong("resolvedAt", 0L)
            ));
        }
        return out;
    }

    public static List<EveAdminModels.FeedbackMessageItem> parseFeedbackMessageList(JSONArray arr) {
        List<EveAdminModels.FeedbackMessageItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.FeedbackMessageItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "userEmail", EveAdminSystemModels.clean(o, "email", "")),
                    EveAdminSystemModels.clean(o, "message", ""),
                    EveAdminSystemModels.clean(o, "adminReply", EveAdminSystemModels.clean(o, "reply", "")),
                    o.optBoolean("isRead", o.optInt("is_read", 0) == 1),
                    o.optLong("timestamp", o.optLong("createdAt", 0L))
            ));
        }
        return out;
    }

    public static List<EveAdminModels.FeedbackPostItem> parseFeedbackPostList(JSONArray arr) {
        List<EveAdminModels.FeedbackPostItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.FeedbackPostItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "title", ""),
                    EveAdminSystemModels.clean(o, "body", EveAdminSystemModels.clean(o, "message", "")),
                    o.optLong("createdAt", o.optLong("timestamp", 0L))
            ));
        }
        return out;
    }
}
