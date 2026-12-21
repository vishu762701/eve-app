package org.telegram.ui.eve.admin;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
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

    @SuppressWarnings("unchecked")
    public List<EveAdminModels.BannerItem> getCachedBanners() {
        Object mem = core.parsedMemoryCache.get("parsed:banners");
        if (mem instanceof List<?>) {
            return (List<EveAdminModels.BannerItem>) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(this::hydrateBannersFromDisk);
            return Collections.emptyList();
        }
        return hydrateBannersFromDisk();
    }

    private List<EveAdminModels.BannerItem> hydrateBannersFromDisk() {
        String raw = core.getSwrJson("banners");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            List<EveAdminModels.BannerItem> parsed =
                    Collections.unmodifiableList(EveAdminModels.BannerItem.parseList(new JSONArray(raw)));
            core.parsedMemoryCache.put("parsed:banners", parsed);
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedBanners parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.BannerItem> fetchBanners(String token) throws EveBackendClient.BackendException {
        return fetchBannersManageResult(token).banners;
    }

    public EveAdminModels.BannersManageResult fetchBannersManageResult(String token) throws EveBackendClient.BackendException {
        try {
            JSONObject root = core.client.getJsonRoot("/api/banners/manage", token);
            JSONArray arr = root.optJSONArray("data");
            List<EveAdminModels.BannerItem> parsed = EveAdminModels.BannerItem.parseList(arr);
            if (arr != null) {
                core.putSwrJson("banners", arr.toString());
                core.parsedMemoryCache.put("parsed:banners", Collections.unmodifiableList(parsed));
            }
            EveAdminModels.BannerKillSwitches switches = EveAdminContentModels.parseBannerKillSwitches(root.optJSONObject("killSwitches"));
            long serverNow = root.optLong("serverNow", System.currentTimeMillis());
            return new EveAdminModels.BannersManageResult(parsed, switches, serverNow);
        } catch (EveBackendClient.BackendException e) {
            if (e.httpStatus != 404) {
                throw e;
            }
        }
        JSONObject root = core.client.getJsonRoot("/api/banners", token);
        List<EveAdminModels.BannerItem> fallback = EveAdminModels.BannerItem.parseList(root.optJSONArray("data"));
        return new EveAdminModels.BannersManageResult(fallback, new EveAdminModels.BannerKillSwitches(false, false), System.currentTimeMillis());
    }

    public List<EveAdminModels.BannerItem> fetchPreviewBanners(
            String token,
            @Nullable String placement,
            @Nullable String examId) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/banners?preview=1");
        if (placement != null && !placement.trim().isEmpty()) {
            path.append("&placement=").append(EveAdminRepoCore.encode(placement.trim()));
        }
        if (examId != null && !examId.trim().isEmpty()) {
            path.append("&examId=").append(EveAdminRepoCore.encode(examId.trim()));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        return EveAdminModels.BannerItem.parseList(root.optJSONArray("data"));
    }

    public EveAdminModels.BannerItem createBanner(
            String token,
            JSONObject metadata,
            @Nullable byte[] mediaBytes,
            @Nullable String fileName,
            @Nullable String mediaMime,
            @Nullable byte[] posterBytes,
            @Nullable String posterMime) throws EveBackendClient.BackendException {
        JSONObject root;
        if ((mediaBytes != null && mediaBytes.length > 0) || (posterBytes != null && posterBytes.length > 0)) {
            root = core.client.executeMultipartRoot(
                    "POST", "/api/banners", token, metadata,
                    mediaBytes, fileName, mediaMime, posterBytes, posterMime);
        } else {
            root = core.client.postJsonRoot("/api/banners", token, metadata != null ? metadata : new JSONObject());
        }
        core.invalidateContentCaches();
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? EveAdminContentModels.parseBannerObject(data, 0) : null;
    }

    public EveAdminModels.BannerItem updateBanner(
            String token,
            String bannerId,
            JSONObject metadata,
            @Nullable byte[] mediaBytes,
            @Nullable String fileName,
            @Nullable String mediaMime,
            @Nullable byte[] posterBytes,
            @Nullable String posterMime) throws EveBackendClient.BackendException {
        String path = "/api/banners/" + EveAdminRepoCore.encode(bannerId);
        JSONObject root;
        if ((mediaBytes != null && mediaBytes.length > 0) || (posterBytes != null && posterBytes.length > 0)) {
            root = core.client.executeMultipartRoot(
                    "PUT", path, token, metadata,
                    mediaBytes, fileName, mediaMime, posterBytes, posterMime);
        } else {
            root = core.client.putJsonRoot(path, token, metadata != null ? metadata : new JSONObject());
        }
        core.invalidateContentCaches();
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? EveAdminContentModels.parseBannerObject(data, 0) : null;
    }

    public EveAdminModels.BannerItem uploadBannerMedia(
            String token,
            byte[] mediaBytes,
            String mimeType,
            String linkUrl,
            String linkLabel) throws EveBackendClient.BackendException {
        return uploadBannerMedia(token, mediaBytes, mimeType, linkUrl, linkLabel, true);
    }

    public EveAdminModels.BannerItem uploadBannerMedia(
            String token,
            byte[] mediaBytes,
            String mimeType,
            String linkUrl,
            String linkLabel,
            boolean active) throws EveBackendClient.BackendException {
        if (mediaBytes == null || mediaBytes.length == 0) {
            throw new IllegalArgumentException("Banner file is empty");
        }
        String effectiveMime = mimeType != null && !mimeType.trim().isEmpty() ? mimeType.trim() : "image/jpeg";
        JSONObject meta = new JSONObject();
        try {
            meta.put("contentKind", "media");
            meta.put("placement", "home");
            meta.put("status", active ? "active" : "paused");
            meta.put("active", active);
            meta.put("linkUrl", linkUrl != null ? linkUrl.trim() : "");
            meta.put("linkLabel", linkLabel != null ? linkLabel.trim() : "");
        } catch (JSONException ignored) {}
        return createBanner(token, meta, mediaBytes, "banner", effectiveMime, null, null);
    }

    public void reorderBanners(String token, List<String> orderedIds) throws EveBackendClient.BackendException {
        reorderBanners(token, orderedIds, null, null);
    }

    public void reorderBanners(
            String token,
            List<String> orderedIds,
            @Nullable String placement,
            @Nullable String targetExamId) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (orderedIds != null) {
                for (String id : orderedIds) arr.put(id);
            }
            payload.put("orderedIds", arr);
            if (placement != null && !placement.trim().isEmpty()) {
                payload.put("placement", placement.trim());
            }
            if (targetExamId != null && !targetExamId.trim().isEmpty()) {
                payload.put("targetExamId", targetExamId.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON key cannot throw.
        }
        core.client.putJsonRoot("/api/banners/reorder", token, payload);
        core.invalidateContentCaches();
    }

    public void setBannerActive(String token, String bannerId, boolean active) throws EveBackendClient.BackendException {
        setBannerStatus(token, bannerId, active ? EveAdminModels.BannerItem.STATUS_ACTIVE : EveAdminModels.BannerItem.STATUS_PAUSED);
    }

    public void setBannerStatus(String token, String bannerId, String status) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("status", status);
            payload.put("active", EveAdminModels.BannerItem.STATUS_ACTIVE.equalsIgnoreCase(status));
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot("/api/banners/" + EveAdminRepoCore.encode(bannerId) + "/status", token, payload);
        core.invalidateContentCaches();
    }

    public int resetBannerCap(String token, String bannerId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot(
                "/api/banners/" + EveAdminRepoCore.encode(bannerId) + "/reset-cap", token, new JSONObject());
        core.invalidateContentCaches();
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? data.optInt("capVersion", 1) : 1;
    }

    public EveAdminModels.BannerItem restoreBanner(String token, String bannerId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot(
                "/api/banners/" + EveAdminRepoCore.encode(bannerId) + "/restore", token, new JSONObject());
        core.invalidateContentCaches();
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? EveAdminContentModels.parseBannerObject(data, 0) : null;
    }

    public EveAdminModels.BannerKillSwitches updateBannerKillSwitches(
            String token,
            @Nullable Boolean bannersDisabled,
            @Nullable Boolean popupsDisabled) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (bannersDisabled != null) payload.put("bannersDisabled", bannersDisabled.booleanValue());
            if (popupsDisabled != null) payload.put("popupsDisabled", popupsDisabled.booleanValue());
        } catch (JSONException ignored) {}
        JSONObject root = core.client.putJsonRoot("/api/banners/kill-switches", token, payload);
        core.invalidateContentCaches();
        return EveAdminContentModels.parseBannerKillSwitches(root != null ? root.optJSONObject("data") : null);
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

    public void deleteBanner(String token, String bannerId) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/banners/" + EveAdminRepoCore.encode(bannerId), token);
        core.invalidateContentCaches();
    }

    public boolean hasCachedPollsSnapshot() {
        return core.parsedMemoryCache.containsKey("parsed:polls")
                || core.swrMemory.containsKey("polls");
    }

    @SuppressWarnings("unchecked")
    public List<EveAdminModels.PollItem> getCachedPolls() {
        Object mem = core.parsedMemoryCache.get("parsed:polls");
        if (mem instanceof List<?>) {
            return (List<EveAdminModels.PollItem>) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(this::hydratePollsFromDisk);
            return Collections.emptyList();
        }
        return hydratePollsFromDisk();
    }

    private List<EveAdminModels.PollItem> hydratePollsFromDisk() {
        String raw = core.getSwrJson("polls");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            List<EveAdminModels.PollItem> parsed =
                    Collections.unmodifiableList(EveAdminModels.PollItem.parseList(new JSONArray(raw)));
            core.parsedMemoryCache.put("parsed:polls", parsed);
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedPolls parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.PollItem> fetchPolls(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/polls", token);
        JSONArray arr = root.optJSONArray("data");
        List<EveAdminModels.PollItem> parsed = EveAdminModels.PollItem.parseList(arr);
        if (arr != null) {
            core.putSwrJson("polls", arr.toString());
            core.parsedMemoryCache.put("parsed:polls", Collections.unmodifiableList(parsed));
        }
        return parsed;
    }

    public void createPoll(
            String token,
            String question,
            List<String> options,
            boolean active,
            boolean isQuiz,
            int correctOptionIndex,
            String explanation) throws EveBackendClient.BackendException {
        createPoll(token, question, options, active, isQuiz, correctOptionIndex, explanation, "All Users", "", false);
    }

    public void createPoll(
            String token,
            String question,
            List<String> options,
            boolean active,
            boolean isQuiz,
            int correctOptionIndex,
            String explanation,
            @Nullable String targetCategory,
            @Nullable String targetExamId,
            boolean isSilent) throws EveBackendClient.BackendException {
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
            String cleanCat = targetCategory != null && !targetCategory.trim().isEmpty() ? targetCategory.trim() : "All Users";
            payload.put("targetCategory", cleanCat);
            if (targetExamId != null && !targetExamId.trim().isEmpty()) {
                payload.put("targetExamId", targetExamId.trim());
            }
            if (isSilent) {
                payload.put("isSilent", true);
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

    public boolean hasCachedBroadcastsSnapshot() {
        return core.parsedMemoryCache.containsKey("parsed:broadcasts")
                || core.swrMemory.containsKey("broadcasts");
    }

    @SuppressWarnings("unchecked")
    public List<EveAdminModels.BroadcastItem> getCachedBroadcasts() {
        Object mem = core.parsedMemoryCache.get("parsed:broadcasts");
        if (mem instanceof List<?>) {
            return (List<EveAdminModels.BroadcastItem>) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(this::hydrateBroadcastsFromDisk);
            return Collections.emptyList();
        }
        return hydrateBroadcastsFromDisk();
    }

    private List<EveAdminModels.BroadcastItem> hydrateBroadcastsFromDisk() {
        String raw = core.getSwrJson("broadcasts");
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            List<EveAdminModels.BroadcastItem> parsed =
                    Collections.unmodifiableList(EveAdminModels.BroadcastItem.parseList(new JSONArray(raw)));
            core.parsedMemoryCache.put("parsed:broadcasts", parsed);
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedBroadcasts parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.BroadcastItem> fetchBroadcasts(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/broadcasts?limit=50", token);
        JSONArray arr = root.optJSONArray("data");
        List<EveAdminModels.BroadcastItem> parsed = EveAdminModels.BroadcastItem.parseList(arr);
        if (arr != null) {
            core.putSwrJson("broadcasts", arr.toString());
            core.parsedMemoryCache.put("parsed:broadcasts", Collections.unmodifiableList(parsed));
        }
        return parsed;
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji) throws EveBackendClient.BackendException {
        sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, 0L);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            long scheduledAtMs) throws EveBackendClient.BackendException {
        sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, scheduledAtMs, false);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            long scheduledAtMs,
            boolean dispatchedToTelegram) throws EveBackendClient.BackendException {
        sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, scheduledAtMs, dispatchedToTelegram, null, null);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            long scheduledAtMs,
            boolean dispatchedToTelegram,
            @Nullable byte[] imageBytes,
            @Nullable String imageMime) throws EveBackendClient.BackendException {
        sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji, "", "", "", scheduledAtMs, dispatchedToTelegram, imageBytes, imageMime);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            @Nullable String stickerSetId,
            @Nullable String stickerSetAccessHash,
            @Nullable String stickerMimeType,
            long scheduledAtMs,
            boolean dispatchedToTelegram,
            @Nullable byte[] imageBytes,
            @Nullable String imageMime) throws EveBackendClient.BackendException {
        sendBroadcast(token, title, message, stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji,
                stickerSetId, stickerSetAccessHash, stickerMimeType, scheduledAtMs, dispatchedToTelegram,
                imageBytes, imageMime, "All Users", "", false, false, 0L);
    }

    public void sendBroadcast(
            String token,
            String title,
            String message,
            String stickerDocId,
            String stickerAccessHash,
            int stickerDcId,
            String stickerEmoji,
            @Nullable String stickerSetId,
            @Nullable String stickerSetAccessHash,
            @Nullable String stickerMimeType,
            long scheduledAtMs,
            boolean dispatchedToTelegram,
            @Nullable byte[] imageBytes,
            @Nullable String imageMime,
            @Nullable String targetCategory,
            @Nullable String targetExamId,
            boolean isSilent,
            boolean pinned,
            long pinnedUntilMs) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title != null ? title.trim() : "");
            payload.put("message", message != null ? message.trim() : "");
            payload.put("type", "general");
            String cleanCat = targetCategory != null && !targetCategory.trim().isEmpty() ? targetCategory.trim() : "All Users";
            payload.put("targetCategory", cleanCat);
            if (targetExamId != null && !targetExamId.trim().isEmpty()) {
                payload.put("targetExamId", targetExamId.trim());
            }
            if (isSilent) {
                payload.put("isSilent", true);
            }
            if (pinned) {
                payload.put("pinned", true);
                if (pinnedUntilMs > 0L) {
                    payload.put("pinnedUntil", pinnedUntilMs);
                }
            }
            if (scheduledAtMs > 0L) {
                payload.put("scheduledAt", scheduledAtMs);
            }
            if (dispatchedToTelegram) {
                payload.put("dispatchedToTelegram", true);
            }
            if (stickerDocId != null && !stickerDocId.trim().isEmpty()) {
                payload.put("stickerDocId", stickerDocId.trim());
                payload.put("stickerAccessHash", stickerAccessHash != null ? stickerAccessHash.trim() : "");
                payload.put("stickerDcId", Math.max(0, stickerDcId));
                payload.put("stickerEmoji", stickerEmoji != null ? stickerEmoji.trim() : "");
                if (stickerSetId != null && !stickerSetId.trim().isEmpty()) {
                    payload.put("stickerSetId", stickerSetId.trim());
                }
                if (stickerSetAccessHash != null && !stickerSetAccessHash.trim().isEmpty()) {
                    payload.put("stickerSetAccessHash", stickerSetAccessHash.trim());
                }
                if (stickerMimeType != null && !stickerMimeType.trim().isEmpty()) {
                    payload.put("stickerMimeType", stickerMimeType.trim());
                }
            }
            if (imageBytes != null && imageBytes.length > 0) {
                payload.put("base64", android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP));
                payload.put("mimeType", imageMime != null && !imageMime.trim().isEmpty() ? imageMime.trim() : "image/jpeg");
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/broadcasts", token, payload);
        core.invalidateContentCaches();
    }

    public void updateScheduledBroadcast(
            String token,
            String id,
            String title,
            String message,
            long scheduledAtMs) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title != null ? title.trim() : "");
            payload.put("message", message != null ? message.trim() : "");
            if (scheduledAtMs > 0L) {
                payload.put("scheduledAt", scheduledAtMs);
            }
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/broadcasts/" + EveAdminRepoCore.encode(id), token, payload);
        core.invalidateContentCaches();
    }

    public void cancelScheduledBroadcast(String token, String id) throws EveBackendClient.BackendException {
        core.client.postJsonRoot("/api/broadcasts/" + EveAdminRepoCore.encode(id) + "/cancel", token, new JSONObject());
        core.invalidateContentCaches();
    }

    public void editBroadcast(String token, String id, String title, String message) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title != null ? title.trim() : "");
            payload.put("message", message != null ? message.trim() : "");
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot("/api/broadcasts/" + EveAdminRepoCore.encode(id), token, payload);
        core.invalidateContentCaches();
    }

    public void pinBroadcast(String token, String id, boolean pinned) throws EveBackendClient.BackendException {
        pinBroadcast(token, id, pinned, 0L);
    }

    public void pinBroadcast(String token, String id, boolean pinned, long pinnedUntilMs) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("pinned", pinned);
            if (pinned && pinnedUntilMs > 0L) {
                payload.put("pinnedUntil", pinnedUntilMs);
            }
        } catch (JSONException ignored) {
        }
        core.client.postJsonRoot("/api/broadcasts/" + EveAdminRepoCore.encode(id) + "/pin", token, payload);
        core.invalidateContentCaches();
    }

    public int bulkDeleteBroadcasts(String token, List<String> ids) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (ids != null) {
                for (String id : ids) arr.put(id);
            }
            payload.put("ids", arr);
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/broadcasts/bulk-delete", token, payload);
        core.invalidateContentCaches();
        return root != null ? root.optInt("count", ids != null ? ids.size() : 0) : 0;
    }

    public void deleteBroadcast(String token, String id) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/broadcasts/" + EveAdminRepoCore.encode(id), token);
        core.invalidateContentCaches();
    }

    @SuppressWarnings("unchecked")
    public List<EveAdminModels.QuestionReportItem> getCachedReports(String type) {
        String cleanType = type != null ? type : "";
        String parsedKey = "parsed:reports:" + cleanType;
        Object mem = core.parsedMemoryCache.get(parsedKey);
        if (mem instanceof List<?>) {
            return (List<EveAdminModels.QuestionReportItem>) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(() -> hydrateReportsFromDisk(cleanType, parsedKey));
            return Collections.emptyList();
        }
        return hydrateReportsFromDisk(cleanType, parsedKey);
    }

    private List<EveAdminModels.QuestionReportItem> hydrateReportsFromDisk(String cleanType, String parsedKey) {
        String raw = core.getSwrJson("reports_" + cleanType);
        if (raw.isEmpty()) return Collections.emptyList();
        try {
            List<EveAdminModels.QuestionReportItem> parsed =
                    Collections.unmodifiableList(EveAdminModels.QuestionReportItem.parseList(new JSONArray(raw)));
            core.parsedMemoryCache.put(parsedKey, parsed);
            return parsed;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminContentRepository", "getCachedReports parse failed", t);
            return Collections.emptyList();
        }
    }

    public List<EveAdminModels.QuestionReportItem> fetchReports(String token, String type) throws EveBackendClient.BackendException {
        String cleanType = type != null ? type : "";
        String path = "/api/admin/reports" + (!cleanType.isEmpty() ? "?type=" + EveAdminRepoCore.encode(cleanType) : "");
        JSONObject root = core.client.getJsonRoot(path, token);
        JSONArray arr = root.optJSONArray("data");
        List<EveAdminModels.QuestionReportItem> parsed = EveAdminModels.QuestionReportItem.parseList(arr);
        if (arr != null) {
            core.putSwrJson("reports_" + cleanType, arr.toString());
            core.parsedMemoryCache.put("parsed:reports:" + cleanType, Collections.unmodifiableList(parsed));
        }
        return parsed;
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

    public EveAdminModels.ReportGroupPage fetchReportedGroups(
            String token, String status, String type, int limit, @androidx.annotation.Nullable String cursor)
            throws EveBackendClient.BackendException {
        String st = status != null && !status.trim().isEmpty() ? status.trim().toLowerCase(Locale.US) : "pending";
        String tp = type != null && !type.trim().isEmpty() ? type.trim().toLowerCase(Locale.US) : "all";
        StringBuilder path = new StringBuilder("/api/admin/reports?status=")
                .append(EveAdminRepoCore.encode(st))
                .append("&type=").append(EveAdminRepoCore.encode(tp))
                .append("&limit=").append(Math.max(1, Math.min(limit, 100)));
        if (cursor != null && !cursor.trim().isEmpty()) {
            path.append("&cursor=").append(EveAdminRepoCore.encode(cursor.trim()));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        String nextCursor = root != null && !root.isNull("nextCursor") ? root.optString("nextCursor", "") : "";
        boolean hasMore = root != null && root.optBoolean("hasMore", false);
        return new EveAdminModels.ReportGroupPage(
                EveAdminModels.QuestionReportItem.parseList(root != null ? root.optJSONArray("data") : null),
                nextCursor.isEmpty() ? null : nextCursor,
                hasMore);
    }

    public void dismissReport(String token, String id) throws EveBackendClient.BackendException {
        dismissReportWithReason(token, id, "verified_correct", "");
    }

    public void dismissReportWithReason(String token, String id, String dismissReason, String resolutionNote)
            throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("dismissReason", dismissReason != null && !dismissReason.trim().isEmpty() ? dismissReason.trim() : "verified_correct");
            if (resolutionNote != null && !resolutionNote.trim().isEmpty()) {
                payload.put("resolutionNote", resolutionNote.trim());
            }
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot("/api/admin/reports/" + EveAdminRepoCore.encode(id) + "/dismiss", token, payload);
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

    private EveAdminModels.AppConfigModel uploadConfigAvatar(
            String endpoint,
            String emptyErrorMessage,
            String token,
            byte[] imageBytes,
            String mimeType,
            String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException(emptyErrorMessage);
        }
        String effectiveMime = mimeType != null && !mimeType.trim().isEmpty() ? mimeType.trim() : "image/jpeg";
        Map<String, String> headers = null;
        if (avatarEmojiDescriptor != null && !avatarEmojiDescriptor.trim().isEmpty()) {
            headers = Collections.singletonMap("X-Eve-Avatar-Emoji", avatarEmojiDescriptor.trim());
        }
        JSONObject root = core.client.postBinaryRoot(endpoint, token, effectiveMime, imageBytes, headers);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        core.invalidateConfigCaches();
        if (data != null) {
            core.putSwrJson("app_config", data.toString());
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().updateCachedAppConfig(data);
        }
        return EveAdminModels.AppConfigModel.fromJson(data);
    }

    private EveAdminModels.AppConfigModel updateConfigAvatarEmoji(
            String endpoint,
            String token,
            String avatarEmojiDescriptor,
            boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("avatarEmoji", avatarEmojiDescriptor != null ? avatarEmojiDescriptor.trim() : "");
            if (preserveAvatarUrl) {
                payload.put("preserveAvatarUrl", true);
            }
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot(endpoint, token, payload);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        core.invalidateConfigCaches();
        if (data != null) {
            core.putSwrJson("app_config", data.toString());
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().updateCachedAppConfig(data);
        }
        return EveAdminModels.AppConfigModel.fromJson(data);
    }

    private EveAdminModels.AppConfigModel deleteConfigAvatar(String endpoint, String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.deleteJsonRoot(endpoint, token);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        core.invalidateConfigCaches();
        if (data != null) {
            core.putSwrJson("app_config", data.toString());
            org.telegram.ui.eve.exams.EveExamRepository.getInstance().updateCachedAppConfig(data);
        }
        return EveAdminModels.AppConfigModel.fromJson(data);
    }

    public EveAdminModels.AppConfigModel uploadAnnouncementChannelAvatar(String token, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        return uploadConfigAvatar("/api/admin/announcement-channel/avatar", "Channel avatar image is empty", token, imageBytes, mimeType, avatarEmojiDescriptor);
    }

    public EveAdminModels.AppConfigModel updateAnnouncementChannelAvatarEmoji(
            String token,
            String avatarEmojiDescriptor,
            boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        return updateConfigAvatarEmoji("/api/admin/announcement-channel/avatar", token, avatarEmojiDescriptor, preserveAvatarUrl);
    }

    public EveAdminModels.AppConfigModel deleteAnnouncementChannelAvatar(String token) throws EveBackendClient.BackendException {
        return deleteConfigAvatar("/api/admin/announcement-channel/avatar", token);
    }

    public EveAdminModels.AppConfigModel uploadMaintenanceAvatar(String token, byte[] imageBytes, String mimeType, String avatarEmojiDescriptor) throws EveBackendClient.BackendException {
        return uploadConfigAvatar("/api/admin/app-config/maintenance-avatar", "Maintenance visual image is empty", token, imageBytes, mimeType, avatarEmojiDescriptor);
    }

    public EveAdminModels.AppConfigModel updateMaintenanceAvatarEmoji(
            String token,
            String avatarEmojiDescriptor,
            boolean preserveAvatarUrl) throws EveBackendClient.BackendException {
        return updateConfigAvatarEmoji("/api/admin/app-config/maintenance-avatar", token, avatarEmojiDescriptor, preserveAvatarUrl);
    }

    public EveAdminModels.AppConfigModel deleteMaintenanceAvatar(String token) throws EveBackendClient.BackendException {
        return deleteConfigAvatar("/api/admin/app-config/maintenance-avatar", token);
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

    public void bulkDismissReports(String token, List<String> ids) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (ids != null) {
                for (String id : ids) arr.put(id);
            }
            payload.put("ids", arr);
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/admin/reports/dismiss-batch", token, payload);
        core.invalidateContentCaches();
    }

    public int bulkDeleteReports(String token, List<String> ids) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (ids != null) {
                for (String id : ids) arr.put(id);
            }
            payload.put("ids", arr);
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/reports/bulk-delete", token, payload);
        core.invalidateContentCaches();
        return root != null ? root.optInt("count", ids != null ? ids.size() : 0) : 0;
    }

    public List<EveAdminModels.ModerationInboxItem> fetchModerationInbox(String token, String status, String kind) throws EveBackendClient.BackendException {
        String st = status != null && !status.trim().isEmpty() ? status.trim() : "all";
        String kd = kind != null && !kind.trim().isEmpty() ? kind.trim() : "all";
        JSONObject root = core.client.getJsonRoot(
                "/api/admin/moderation/inbox?status=" + EveAdminRepoCore.encode(st) + "&kind=" + EveAdminRepoCore.encode(kd),
                token);
        return EveAdminModels.ModerationInboxItem.parseList(root.optJSONArray("data"));
    }

    public void updateModerationItem(String token, String kind, String id, String status, String reply) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (status != null && !status.trim().isEmpty()) {
                payload.put("status", status.trim());
            }
            if (reply != null) {
                payload.put("reply", reply.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        core.client.putJsonRoot(
                "/api/admin/moderation/" + EveAdminRepoCore.encode(kind) + "/" + EveAdminRepoCore.encode(id),
                token,
                payload);
        core.invalidateContentCaches();
    }
}
