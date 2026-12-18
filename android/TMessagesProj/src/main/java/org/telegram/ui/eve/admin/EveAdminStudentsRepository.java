package org.telegram.ui.eve.admin;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.List;
import java.util.Locale;

/**
 * Domain repository for Student Directory, Student Attempts, and Admin Role/Rights management.
 */
public final class EveAdminStudentsRepository {

    private final EveAdminRepoCore core;

    EveAdminStudentsRepository(EveAdminRepoCore core) {
        this.core = core;
    }

    public EveAdminRepository.StudentsPageResult getCachedStudentsDefault() {
        Object mem = core.parsedMemoryCache.get("parsed:students_all_p1");
        if (mem instanceof EveAdminRepository.StudentsPageResult) {
            return (EveAdminRepository.StudentsPageResult) mem;
        }
        if (EveAdminRepoCore.isMainThread()) {
            core.runOnBackgroundQueue(this::hydrateStudentsDefaultFromDisk);
            return null;
        }
        return hydrateStudentsDefaultFromDisk();
    }

    private EveAdminRepository.StudentsPageResult hydrateStudentsDefaultFromDisk() {
        String raw = core.getSwrJson("students_all_p1");
        if (raw.isEmpty()) return null;
        try {
            EveAdminRepository.StudentsPageResult res = parseStudentsPageResult(new JSONObject(raw));
            if (res != null) {
                core.parsedMemoryCache.put("parsed:students_all_p1", res);
            }
            return res;
        } catch (Throwable t) {
            EveErrorReporter.report("EveAdminStudentsRepository", "getCachedStudentsDefault parse failed", t);
            return null;
        }
    }

    static EveAdminRepository.StudentsPageResult parseStudentsPageResult(JSONObject root) {
        List<EveAdminModels.AdminStudentItem> list = EveAdminModels.AdminStudentItem.parseList(root.optJSONArray("data"));
        JSONObject summary = root.optJSONObject("summary");
        JSONObject pagination = root.optJSONObject("pagination");
        int total = summary != null ? summary.optInt("total", list.size()) : (pagination != null ? pagination.optInt("total", list.size()) : list.size());
        int premium = summary != null ? summary.optInt("premium", 0) : 0;
        int online = summary != null ? summary.optInt("online", 0) : 0;
        int banned = summary != null ? summary.optInt("banned", 0) : 0;
        if (summary == null) {
            for (EveAdminModels.AdminStudentItem s : list) {
                if (s.isPremium) premium++;
                if (s.isOnline) online++;
                if (s.disabled) banned++;
            }
        }
        String nextCursor = root.optString("nextCursor", "");
        if ("null".equalsIgnoreCase(nextCursor)) nextCursor = "";
        if (nextCursor.isEmpty() && pagination != null) {
            String pgCursor = pagination.optString("nextCursor", "");
            if (!"null".equalsIgnoreCase(pgCursor)) nextCursor = pgCursor;
        }
        boolean hasMore = root.has("hasMore")
                ? root.optBoolean("hasMore", false)
                : (pagination != null && pagination.optBoolean("hasMore", pagination.optBoolean("hasNext", false)));
        int matchingTotal = pagination != null ? pagination.optInt("total", total) : total;
        return new EveAdminRepository.StudentsPageResult(list, total, premium, online, banned, nextCursor, hasMore, matchingTotal);
    }

    public EveAdminRepository.StudentsPageResult searchStudentsWithSummary(String token, String query, String filter, int page, int pageSize) throws EveBackendClient.BackendException {
        return searchStudentsWithSummary(token, query, filter, "", "last_active", page, pageSize);
    }

    public EveAdminRepository.StudentsPageResult searchStudentsWithSummary(
            String token, String query, String filter, String category, String sort, int page, int pageSize) throws EveBackendClient.BackendException {
        return searchStudentsCursor(token, query, filter, "", category, "", sort, null, pageSize, page);
    }

    public EveAdminRepository.StudentsPageResult searchStudentsCursor(
            String token,
            String query,
            String filter,
            String segment,
            String category,
            String pwdFilter,
            String sort,
            String cursor,
            int limit) throws EveBackendClient.BackendException {
        return searchStudentsCursor(token, query, filter, segment, category, pwdFilter, sort, cursor, limit, 1);
    }

    private EveAdminRepository.StudentsPageResult searchStudentsCursor(
            String token,
            String query,
            String filter,
            String segment,
            String category,
            String pwdFilter,
            String sort,
            String cursor,
            int limit,
            int legacyPage) throws EveBackendClient.BackendException {
        boolean isDefaultFirstPage = (query == null || query.trim().isEmpty())
                && (filter == null || filter.trim().isEmpty() || "all".equalsIgnoreCase(filter.trim()))
                && (segment == null || segment.trim().isEmpty() || "all".equalsIgnoreCase(segment.trim()))
                && (category == null || category.trim().isEmpty() || "all".equalsIgnoreCase(category.trim()))
                && (pwdFilter == null || pwdFilter.trim().isEmpty() || "all".equalsIgnoreCase(pwdFilter.trim()))
                && (sort == null || sort.trim().isEmpty() || "last_active".equalsIgnoreCase(sort.trim()))
                && (cursor == null || cursor.trim().isEmpty())
                && legacyPage == 1;
        int safeLimit = Math.max(1, Math.min(limit, 100));
        StringBuilder path = new StringBuilder("/api/admin/users?limit=").append(safeLimit);
        if (cursor != null && !cursor.trim().isEmpty()) {
            path.append("&cursor=").append(EveAdminRepoCore.encode(cursor.trim()));
        } else if (legacyPage > 1) {
            path.append("&page=").append(legacyPage);
        }
        if (query != null && !query.trim().isEmpty()) {
            path.append("&q=").append(EveAdminRepoCore.encode(query.trim()));
        }
        if (filter != null && !filter.trim().isEmpty() && !"all".equalsIgnoreCase(filter.trim())) {
            path.append("&filter=").append(EveAdminRepoCore.encode(filter.trim().toLowerCase(Locale.US)));
        }
        if (segment != null && !segment.trim().isEmpty() && !"all".equalsIgnoreCase(segment.trim())) {
            path.append("&segment=").append(EveAdminRepoCore.encode(segment.trim().toLowerCase(Locale.US)));
        }
        if (category != null && !category.trim().isEmpty() && !"all".equalsIgnoreCase(category.trim())) {
            path.append("&category=").append(EveAdminRepoCore.encode(category.trim()));
        }
        if (pwdFilter != null && !pwdFilter.trim().isEmpty() && !"all".equalsIgnoreCase(pwdFilter.trim())) {
            path.append("&pwd=").append(EveAdminRepoCore.encode(pwdFilter.trim().toLowerCase(Locale.US)));
        }
        if (sort != null && !sort.trim().isEmpty()) {
            path.append("&sort=").append(EveAdminRepoCore.encode(sort.trim().toLowerCase(Locale.US)));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        EveAdminRepository.StudentsPageResult res = parseStudentsPageResult(root);
        if (isDefaultFirstPage && root != null) {
            core.putSwrJson("students_all_p1", root.toString());
            if (res != null) {
                core.parsedMemoryCache.put("parsed:students_all_p1", res);
            }
        }
        return res;
    }

    public EveAdminModels.StudentsPresenceResult fetchVisiblePresence(String token, List<String> visibleIds) throws EveBackendClient.BackendException {
        JSONArray arr = new JSONArray();
        if (visibleIds != null) {
            int max = Math.min(visibleIds.size(), 100);
            for (int i = 0; i < max; i++) {
                String id = visibleIds.get(i);
                if (id != null && !id.trim().isEmpty()) arr.put(id.trim());
            }
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("ids", arr);
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/users/presence", token, payload);
        return EveAdminUserModels.parseStudentsPresence(root != null ? root.optJSONObject("data") : null);
    }

    public void setStudentDisabled(String token, String userId, boolean disabled) throws EveBackendClient.BackendException {
        setStudentDisabled(token, userId, disabled, "");
    }

    public void setStudentDisabled(String token, String userId, boolean disabled, String reason) throws EveBackendClient.BackendException {
        setStudentDisabledWithNotify(token, userId, disabled, reason, false, "", "");
    }

    public void setStudentDisabledWithNotify(
            String token,
            String userId,
            boolean disabled,
            String reason,
            boolean notify,
            String notifyTitle,
            String notifyMessage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("disabled", disabled);
            if (reason != null && !reason.trim().isEmpty()) {
                payload.put("reason", reason.trim());
            }
            if (notify) {
                payload.put("notify", true);
                if (notifyTitle != null && !notifyTitle.trim().isEmpty()) {
                    payload.put("notifyTitle", notifyTitle.trim());
                }
                if (notifyMessage != null && !notifyMessage.trim().isEmpty()) {
                    payload.put("notifyMessage", notifyMessage.trim());
                }
            }
        } catch (JSONException ignored) {
        }
        core.client.postJsonRoot("/api/admin/users/" + EveAdminRepoCore.encode(userId) + "/status", token, payload);
        core.invalidateStudentDirectoryCaches();
    }

    public List<EveAdminModels.StudentAttemptItem> fetchStudentAttempts(String token, String userId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/users/" + EveAdminRepoCore.encode(userId) + "/attempts", token);
        return EveAdminModels.StudentAttemptItem.parseList(root.optJSONArray("data"));
    }

    public List<EveAdminModels.AuditLogEntry> fetchStudentAuditActions(String token, String userId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/users/" + EveAdminRepoCore.encode(userId) + "/audit-actions", token);
        return EveAdminModels.AuditLogEntry.parseList(root != null ? root.optJSONArray("data") : null);
    }

    public EveAdminModels.AdminStudentItem fetchStudentById(String token, String userId, String fallbackName) throws EveBackendClient.BackendException {
        if (userId == null || userId.trim().isEmpty()) {
            return null;
        }
        String trimmedId = userId.trim();
        try {
            JSONObject root = core.client.getJsonRoot("/api/admin/users/" + EveAdminRepoCore.encode(trimmedId), token);
            JSONObject data = root != null ? root.optJSONObject("data") : null;
            if (data != null) {
                return EveAdminUserModels.parseStudentObject(data);
            }
            return null;
        } catch (EveBackendClient.BackendException e) {
            if (e.httpStatus == 404) {
                return null;
            }
            throw e;
        }
    }

    public String revealStudentPhone(String token, String userId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/users/" + EveAdminRepoCore.encode(userId) + "/reveal-phone",
                token,
                new JSONObject());
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? EveAdminSystemModels.clean(data, "phone", "") : "";
    }

    public EveAdminModels.AdminStudentItem updateStudentAdminMeta(
            String token,
            String userId,
            String category,
            Boolean pwd,
            boolean updatePwd,
            String adminNote,
            boolean updateAdminNote) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (category != null) {
                payload.put("category", category);
            }
            if (updatePwd) {
                payload.put("pwd", pwd == null ? JSONObject.NULL : pwd.booleanValue());
            }
            if (updateAdminNote) {
                payload.put("adminNote", adminNote != null ? adminNote : "");
            }
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.putJsonRoot(
                "/api/admin/users/" + EveAdminRepoCore.encode(userId) + "/admin-meta",
                token,
                payload);
        core.invalidateStudentDirectoryCaches();
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        if (data == null) return null;
        Boolean respPwd = (data.has("pwd") && !data.isNull("pwd")) ? Boolean.valueOf(data.optBoolean("pwd", false)) : null;
        return new EveAdminModels.AdminStudentItem(
                userId, "", "", "",
                EveAdminSystemModels.clean(data, "category", category != null ? category : "Not set"),
                respPwd, 0L, false, "", "", "", false, "", "", "", "",
                EveAdminSystemModels.clean(data, "adminNote", adminNote != null ? adminNote : ""),
                0L, false, false, "NONE", 0L, false, "", null, null, null, null, null);
    }

    public JSONObject resetOrGrantAttempts(
            String token,
            String userId,
            String examId,
            int bonusAttempts,
            boolean notify,
            String notifyTitle,
            String notifyMessage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (examId != null && !examId.trim().isEmpty()) {
                payload.put("examId", examId.trim());
            }
            if (bonusAttempts > 0) {
                payload.put("bonusAttempts", bonusAttempts);
            }
            if (notify) {
                payload.put("notify", true);
                if (notifyTitle != null && !notifyTitle.trim().isEmpty()) payload.put("notifyTitle", notifyTitle.trim());
                if (notifyMessage != null && !notifyMessage.trim().isEmpty()) payload.put("notifyMessage", notifyMessage.trim());
            }
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/users/" + EveAdminRepoCore.encode(userId) + "/reset-attempt-lock",
                token,
                payload);
        core.invalidateStudentDirectoryCaches();
        return root != null ? root.optJSONObject("data") : new JSONObject();
    }

    public EveAdminModels.BulkPreviewResult previewBulkStudents(
            String token,
            List<String> ids,
            String action,
            JSONObject params) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray idArr = new JSONArray();
            if (ids != null) {
                for (String id : ids) {
                    if (id != null && !id.trim().isEmpty()) idArr.put(id.trim());
                }
            }
            payload.put("ids", idArr);
            payload.put("action", action);
            payload.put("params", params != null ? params : new JSONObject());
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/users/bulk/preview", token, payload);
        return EveAdminUserModels.parseBulkPreview(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminModels.BulkExecuteResult executeBulkStudents(
            String token,
            String previewId,
            String idempotencyKey,
            boolean notify,
            String notifyTitle,
            String notifyMessage,
            boolean confirmLifetime) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("previewId", previewId);
            payload.put("idempotencyKey", idempotencyKey);
            payload.put("notify", notify);
            if (notifyTitle != null) payload.put("notifyTitle", notifyTitle.trim());
            if (notifyMessage != null) payload.put("notifyMessage", notifyMessage.trim());
            if (confirmLifetime) payload.put("confirmLifetime", true);
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/users/bulk/execute", token, payload);
        core.invalidateStudentDirectoryCaches();
        return EveAdminUserModels.parseBulkExecute(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminModels.BulkPushChunkResult dispatchBulkPushChunk(
            String token,
            String batchId,
            List<String> userIds,
            String title,
            String message) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("batchId", batchId);
            JSONArray arr = new JSONArray();
            if (userIds != null) {
                for (String id : userIds) {
                    if (id != null && !id.trim().isEmpty()) arr.put(id.trim());
                }
            }
            payload.put("userIds", arr);
            if (title != null && !title.trim().isEmpty()) payload.put("title", title.trim());
            if (message != null && !message.trim().isEmpty()) payload.put("message", message.trim());
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/users/bulk/push-chunk", token, payload);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return new EveAdminModels.BulkPushChunkResult(
                batchId,
                data != null ? data.optInt("attempted", 0) : 0,
                data != null ? data.optInt("sent", 0) : 0,
                data != null ? data.optInt("failed", 0) : 0
        );
    }

    public EveAdminModels.BulkUndoResult undoBulkBatch(String token, String batchId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/users/bulk/" + EveAdminRepoCore.encode(batchId) + "/undo",
                token,
                new JSONObject());
        core.invalidateStudentDirectoryCaches();
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return new EveAdminModels.BulkUndoResult(
                batchId,
                data != null ? data.optInt("undoneCount", 0) : 0,
                data != null ? data.optInt("skippedCount", 0) : 0
        );
    }

    public List<EveAdminModels.AdminMemberItem> fetchAdmins(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/admins", token);
        return EveAdminModels.AdminMemberItem.parseList(root.optJSONArray("data"));
    }

    public void addAdmin(String token, String email, List<String> rights, String customTitle) throws EveBackendClient.BackendException {
        addAdmin(token, email, rights, customTitle, false, 0L, null);
    }

    public void addAdmin(
            String token,
            String email,
            List<String> rights,
            String customTitle,
            boolean isOwner,
            long expiresAtMs,
            String presetId) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("email", email.trim().toLowerCase(Locale.US));
            payload.put("customTitle", customTitle != null && !customTitle.trim().isEmpty() ? customTitle.trim() : (isOwner ? "Owner" : "Admin"));
            JSONArray arr = new JSONArray();
            if (rights != null) {
                for (String r : rights) arr.put(r);
            }
            payload.put("rights", arr);
            if (isOwner) {
                payload.put("isOwner", true);
            }
            if (expiresAtMs > 0L) {
                payload.put("expiresAt", expiresAtMs);
            }
            if (presetId != null && !presetId.trim().isEmpty()) {
                payload.put("presetId", presetId.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with String/JSONArray values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/admin/admins", token, payload);
    }

    public void updateAdminRights(String token, String email, List<String> rights, String customTitle) throws EveBackendClient.BackendException {
        updateAdminRights(token, email, rights, customTitle, null, null, null);
    }

    public void updateAdminRights(
            String token,
            String email,
            List<String> rights,
            String customTitle,
            Boolean isOwner,
            Long expiresAtMs,
            String presetId) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (customTitle != null && !customTitle.trim().isEmpty()) {
                payload.put("customTitle", customTitle.trim());
            }
            JSONArray arr = new JSONArray();
            if (rights != null) {
                for (String r : rights) arr.put(r);
            }
            payload.put("rights", arr);
            if (isOwner != null) {
                payload.put("isOwner", isOwner.booleanValue());
            }
            if (expiresAtMs != null) {
                payload.put("expiresAt", Math.max(0L, expiresAtMs.longValue()));
            }
            if (presetId != null && !presetId.trim().isEmpty()) {
                payload.put("presetId", presetId.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with String/JSONArray values cannot throw JSONException.
        }
        core.client.putJsonRoot("/api/admin/admins/" + EveAdminRepoCore.encode(email.trim().toLowerCase(Locale.US)) + "/rights", token, payload);
    }

    public void setAdminSuspended(String token, String email, boolean suspended, String reason) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("suspended", suspended);
            if (reason != null && !reason.trim().isEmpty()) {
                payload.put("reason", reason.trim());
            }
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot(
                "/api/admin/admins/" + EveAdminRepoCore.encode(email.trim().toLowerCase(Locale.US)) + "/suspend",
                token,
                payload);
    }

    public void removeAdmin(String token, String email) throws EveBackendClient.BackendException {
        core.client.deleteJsonRoot("/api/admin/admins/" + EveAdminRepoCore.encode(email.trim().toLowerCase(Locale.US)), token);
    }

    public EveAdminModels.AdminProfile fetchAdminMe(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/me", token);
        return EveAdminModels.AdminProfile.fromJson(root.optJSONObject("data"));
    }

    public int bulkSetStudentsDisabled(String token, List<String> userIds, boolean disabled) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (userIds != null) {
                for (String id : userIds) arr.put(id);
            }
            payload.put("ids", arr);
            payload.put("disabled", disabled);
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/users/bulk-status", token, payload);
        core.invalidateStudentDirectoryCaches();
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? data.optInt("updatedCount", userIds != null ? userIds.size() : 0) : 0;
    }

    public JSONObject resetStudentAttemptLock(String token, String userId, String examId) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            if (examId != null && !examId.trim().isEmpty()) {
                payload.put("examId", examId.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot(
                "/api/admin/users/" + EveAdminRepoCore.encode(userId) + "/reset-attempt-lock",
                token,
                payload);
        core.invalidateStudentDirectoryCaches();
        return root != null ? root.optJSONObject("data") : null;
    }
}
