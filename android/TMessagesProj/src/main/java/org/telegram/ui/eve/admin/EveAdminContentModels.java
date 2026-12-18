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

    public static List<EveAdminModels.BannerItem> parseBannerList(JSONArray arr) {
        List<EveAdminModels.BannerItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String url = EveAdminSystemModels.clean(o, "imageUrl", EveAdminSystemModels.clean(o, "image_url", ""));
            String sp = EveAdminSystemModels.clean(o, "storagePath", EveAdminSystemModels.clean(o, "storage_path", ""));
            String mType = EveAdminSystemModels.clean(o, "mediaType", EveAdminSystemModels.clean(o, "media_type", ""));
            out.add(new EveAdminModels.BannerItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    url,
                    EveAdminSystemModels.clean(o, "linkUrl", EveAdminSystemModels.clean(o, "link_url", "")),
                    EveAdminSystemModels.clean(o, "linkLabel", EveAdminSystemModels.clean(o, "link_label", "")),
                    o.optInt("order", o.optInt("sortOrder", o.optInt("sort_order", i))),
                    mType,
                    o.optBoolean("active", true),
                    sp
            ));
        }
        return out;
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
            out.add(new EveAdminModels.QuestionReportItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "questionId", EveAdminSystemModels.clean(o, "question_id", "")),
                    EveAdminSystemModels.clean(o, "examName", ""),
                    EveAdminSystemModels.clean(o, "questionText", ""),
                    EveAdminSystemModels.clean(o, "reason", ""),
                    EveAdminSystemModels.clean(o, "comment", ""),
                    EveAdminSystemModels.clean(o, "studentEmail", ""),
                    EveAdminSystemModels.clean(o, "status", "pending"),
                    o.optLong("timestamp", 0L)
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
