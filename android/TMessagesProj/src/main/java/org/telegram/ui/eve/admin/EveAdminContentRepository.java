package org.telegram.ui.eve.admin;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Domain repository for Home Banners, Quizzes/Polls, Broadcasts, Announcement Channel,
 * Flagged Question Reports, Feedback, and Legal/App Content.
 */
public final class EveAdminContentRepository {

    private final EveAdminRepoCore core;

    EveAdminContentRepository(EveAdminRepoCore core) {
        this.core = core;
    }

    public List<EveAdminModels.BannerItem> getCachedBanners() {
        String raw = core.getSwrJson("banners");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            return EveAdminModels.BannerItem.parseList(new JSONArray(raw));
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedBanners parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.BannerItem> fetchBanners(String token) throws EveBackendClient.BackendException {
        try {
            JSONObject root = core.client.getJsonRoot("/api/banners/manage", token);
            JSONArray arr = root.optJSONArray("data");
            if (arr != null) core.putSwrJson("banners", arr.toString());
            return EveAdminModels.BannerItem.parseList(arr);
        } catch (EveBackendClient.BackendException e) {
            if (e.httpStatus != 404) {
                throw e;
            }
        }
        JSONObject root = core.client.getJsonRoot("/api/banners", token);
        return EveAdminModels.BannerItem.parseList(root.optJSONArray("data"));
    }

    public EveAdminModels.BannerItem uploadBannerMedia(
            String token,
            byte[] mediaBytes,
            String mimeType,
            String linkUrl,
            String linkLabel) throws EveBackendClient.BackendException {
        if (mediaBytes == null || mediaBytes.length == 0) {
            throw new IllegalArgumentException("Banner file is empty");
        }
        String effectiveMime = mimeType != null && !mimeType.trim().isEmpty() ? mimeType.trim() : "image/jpeg";
        JSONObject root = core.client.postBinaryRoot("/api/banners", token, effectiveMime, mediaBytes);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        String id = data != null ? data.optString("id", "") : "";
        String cleanLink = linkUrl != null ? linkUrl.trim() : "";
        String cleanLabel = linkLabel != null ? linkLabel.trim() : "";
        if (!id.isEmpty() && (!cleanLink.isEmpty() || !cleanLabel.isEmpty())) {
            updateBannerLink(token, id, cleanLink, cleanLabel);
        }
        core.invalidateContentCaches();
        if (data == null) {
            return null;
        }
        return new EveAdminModels.BannerItem(
                id,
                data.optString("imageUrl", ""),
                cleanLink,
                cleanLabel,
                data.optInt("order", 0),
                data.optString("mediaType", effectiveMime.startsWith("video/") ? "video" : "image"),
                data.optBoolean("active", true),
                data.optString("storagePath", "")
        );
    }

    public void setBannerActive(String token, String bannerId, boolean active) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("active", active);
        } catch (JSONException ignored) {
            // Literal JSON keys with boolean values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/banners/" + EveAdminRepoCore.encode(bannerId) + "/status", token, payload);
        core.invalidateContentCaches();
    }

    public void updateBannerLink(String token, String bannerId, String linkUrl, String linkLabel) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("linkUrl", linkUrl != null ? linkUrl : "");
            payload.put("linkLabel", linkLabel != null ? linkLabel : "");
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/banners/" + EveAdminRepoCore.encode(bannerId) + "/link", token, payload);
        core.invalidateContentCaches();
    }

    public void reorderBanner(String token, String bannerId, boolean moveUp) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("moveUp", moveUp);
        } catch (JSONException ignored) {
            // Literal JSON keys with boolean values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/banners/" + EveAdminRepoCore.encode(bannerId) + "/reorder", token, payload);
        core.invalidateContentCaches();
    }

    public void deleteBanner(String token, String bannerId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/banners/" + EveAdminRepoCore.encode(bannerId), token);
        core.invalidateContentCaches();
    }

    public JSONObject fetchFloatingLink(String token) throws EveBackendClient.BackendException {
        return core.client.getJsonRoot("/api/admin/floating-link", token);
    }

    public void updateFloatingLink(String token, String url) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("url", url != null ? url.trim() : "");
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/admin/floating-link", token, payload);
    }

    public List<EveAdminModels.PollItem> getCachedPolls() {
        String raw = core.getSwrJson("polls");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            return EveAdminModels.PollItem.parseList(new JSONArray(raw));
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedPolls parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.PollItem> fetchPolls(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/polls", token);
        JSONArray arr = root.optJSONArray("data");
        if (arr != null) core.putSwrJson("polls", arr.toString());
        return EveAdminModels.PollItem.parseList(arr);
    }

    public void createPoll(
            String token,
            String question,
            List<String> options,
            boolean active,
            boolean isQuiz,
            int correctOptionIndex,
            String explanation) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("question", question);
            JSONArray arr = new JSONArray();
            if (options != null) {
                for (String opt : options) {
                    if (opt != null && !opt.trim().isEmpty()) {
                        arr.put(opt.trim());
                    }
                }
            }
            payload.put("options", arr);
            payload.put("active", active);
            payload.put("isQuiz", isQuiz);
            payload.put("correctOptionIndex", correctOptionIndex);
            if (explanation != null && !explanation.trim().isEmpty()) {
                payload.put("explanation", explanation.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String/JSONArray values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/polls", token, payload);
        core.invalidateContentCaches();
    }

    public void setPollActive(String token, String pollId, boolean active) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("active", active);
        } catch (JSONException ignored) {
            // Literal JSON keys with boolean values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/polls/" + EveAdminRepoCore.encode(pollId) + "/status", token, payload);
        core.invalidateContentCaches();
    }

    public void deletePoll(String token, String pollId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/polls/" + EveAdminRepoCore.encode(pollId), token);
        core.invalidateContentCaches();
    }

    public List<EveAdminModels.BroadcastItem> getCachedBroadcasts() {
        String raw = core.getSwrJson("broadcasts");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            return EveAdminModels.BroadcastItem.parseList(new JSONArray(raw));
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedBroadcasts parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.BroadcastItem> fetchBroadcasts(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/broadcasts?limit=50", token);
        JSONArray arr = root.optJSONArray("data");
        if (arr != null) core.putSwrJson("broadcasts", arr.toString());
        return EveAdminModels.BroadcastItem.parseList(arr);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title);
            payload.put("message", message);
            if (stickerDocId != null && !stickerDocId.trim().isEmpty()) {
                payload.put("stickerDocId", stickerDocId.trim());
                payload.put("stickerAccessHash", stickerAccessHash != null ? stickerAccessHash.trim() : "");
                payload.put("stickerDcId", Math.max(0, stickerDcId));
                payload.put("stickerEmoji", stickerEmoji != null ? stickerEmoji.trim() : "");
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/broadcasts", token, payload);
        core.invalidateContentCaches();
    }

    public void deleteBroadcast(String token, String id) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/broadcasts/" + EveAdminRepoCore.encode(id), token);
        core.invalidateContentCaches();
    }

    public List<EveAdminModels.QuestionReportItem> getCachedReports(String type) {
        String raw = core.getSwrJson("reports_" + (type != null ? type : ""));
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            return EveAdminModels.QuestionReportItem.parseList(new JSONArray(raw));
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedReports parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.QuestionReportItem> fetchReports(String token, String type) throws EveBackendClient.BackendException {
        String path = "/api/admin/reports" + (type != null && !type.isEmpty() ? "?type=" + EveAdminRepoCore.encode(type) : "");
        JSONObject root = core.client.getJsonRoot(path, token);
        JSONArray arr = root.optJSONArray("data");
        if (arr != null) core.putSwrJson("reports_" + (type != null ? type : ""), arr.toString());
        return EveAdminModels.QuestionReportItem.parseList(arr);
    }

    public EveAdminModels.AdminQuestionItem fetchQuestionById(String token, String questionId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/questions/" + EveAdminRepoCore.encode(questionId), token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        if (data == null) return null;
        JSONArray arr = new JSONArray();
        arr.put(data);
        List<EveAdminModels.AdminQuestionItem> list = EveAdminModels.AdminQuestionItem.parseList(arr);
        return list.isEmpty() ? null : list.get(0);
    }

    public void fixFlaggedQuestion(
            String token,
            String reportId,
            String questionText,
            String optionA,
            String optionB,
            String optionC,
            String optionD,
            String correctAnswer,
            String explanation,
            String topic) throws EveBackendClient.BackendException {
        JSONObject payload = EveAdminRepoCore.buildQuestionPayload("", questionText, optionA, optionB, optionC, optionD, correctAnswer, explanation, topic);
        core.client.putJsonRoot("/api/admin/reports/" + EveAdminRepoCore.encode(reportId) + "/fix-question", token, payload);
        core.invalidateContentCaches();
        core.invalidateExamAndTestCaches(null);
    }

    public void deleteFlaggedQuestion(String token, String reportId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/admin/reports/" + EveAdminRepoCore.encode(reportId) + "/question", token);
        core.invalidateContentCaches();
        core.invalidateExamAndTestCaches(null);
    }

    public void dismissReport(String token, String id) throws EveBackendClient.BackendException {
        core.client.putJsonRoot("/api/admin/reports/" + EveAdminRepoCore.encode(id) + "/dismiss", token, new JSONObject());
        core.invalidateContentCaches();
    }

    public void deleteReport(String token, String id) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/admin/reports/" + EveAdminRepoCore.encode(id), token);
        core.invalidateContentCaches();
    }

    public EveAdminModels.AppConfigModel updateAnnouncementChannelName(String token, String channelName) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("announcementChannelName", channelName != null ? channelName.trim() : "Announcements");
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        JSONObject root = core.client.putJsonRoot("/api/admin/announcement-channel", token, payload);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        core.invalidateConfigCaches();
        if (data != null) core.putSwrJson("app_config", data.toString());
        return EveAdminModels.AppConfigModel.fromJson(data);
    }

    public EveAdminModels.AppConfigModel uploadAnnouncementChannelAvatar(String token, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("Channel avatar image is empty");
        }
        String effectiveMime = mimeType != null && !mimeType.trim().isEmpty() ? mimeType.trim() : "image/jpeg";
        Map<String, String> headers = null;
        if (avatarEmojiDescriptor != null && !avatarEmojiDescriptor.trim().isEmpty()) {
            headers = Collections.singletonMap("X-Eve-Avatar-Emoji", avatarEmojiDescriptor.trim());
        }
        JSONObject root = core.client.postBinaryRoot("/api/admin/announcement-channel/avatar", token, effectiveMime, imageBytes, headers);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        core.invalidateConfigCaches();
        if (data != null) core.putSwrJson("app_config", data.toString());
        return EveAdminModels.AppConfigModel.fromJson(data);
    }

    public EveAdminModels.AppConfigModel deleteAnnouncementChannelAvatar(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.deleteJsonRoot("/api/admin/announcement-channel/avatar", token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        core.invalidateConfigCaches();
        if (data != null) core.putSwrJson("app_config", data.toString());
        return EveAdminModels.AppConfigModel.fromJson(data);
    }

    public List<EveAdminModels.FeedbackMessageItem> fetchFeedbackMessages(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/feedback/messages", token);
        return EveAdminModels.FeedbackMessageItem.parseList(root.optJSONArray("data"));
    }

    public void replyFeedbackMessage(String token, String id, String reply) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("reply", reply);
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/feedback/messages/" + EveAdminRepoCore.encode(id) + "/reply", token, payload);
    }

    public void markFeedbackRead(String token, String id) throws EveBackendClient.BackendException {
        core.client.putJsonRoot("/api/feedback/messages/" + EveAdminRepoCore.encode(id) + "/read", token, new JSONObject());
    }

    public void deleteFeedbackMessage(String token, String id) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/feedback/messages/" + EveAdminRepoCore.encode(id), token);
    }

    public List<EveAdminModels.FeedbackPostItem> fetchFeedbackPosts(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/feedback/posts", token);
        return EveAdminModels.FeedbackPostItem.parseList(root.optJSONArray("data"));
    }

    public void createFeedbackPost(String token, String title, String message) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title);
            payload.put("body", message);
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/feedback/posts", token, payload);
    }

    public void deleteFeedbackPost(String token, String id) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/feedback/posts/" + EveAdminRepoCore.encode(id), token);
    }

    public JSONObject fetchAppContent(String token, String type) throws EveBackendClient.BackendException {
        return core.client.getJsonRoot("/api/app-content/" + EveAdminRepoCore.encode(type), token).optJSONObject("data");
    }

    public void updateAppContent(String token, String type, String title, String body) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title);
            payload.put("body", body);
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/app-content/" + EveAdminRepoCore.encode(type), token, payload);
    }
}
