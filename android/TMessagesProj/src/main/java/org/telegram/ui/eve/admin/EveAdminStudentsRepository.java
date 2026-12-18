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
        return new EveAdminRepository.StudentsPageResult(list, total, premium, online, banned);
    }

    public EveAdminRepository.StudentsPageResult searchStudentsWithSummary(String token, String query, String filter, int page, int pageSize) throws EveBackendClient.BackendException {
        return searchStudentsWithSummary(token, query, filter, "", "last_active", page, pageSize);
    }

    public EveAdminRepository.StudentsPageResult searchStudentsWithSummary(
            String token, String query, String filter, String category, String sort, int page, int pageSize) throws EveBackendClient.BackendException {
        boolean isDefaultPage = (query == null || query.trim().isEmpty())
                && (filter == null || filter.trim().isEmpty() || "all".equalsIgnoreCase(filter.trim()))
                && (category == null || category.trim().isEmpty() || "all".equalsIgnoreCase(category.trim()))
                && (sort == null || sort.trim().isEmpty() || "last_active".equalsIgnoreCase(sort.trim()))
                && page == 1;
        String path = "/api/admin/users?page=" + page + "&pageSize=" + pageSize;
        if (query != null && !query.trim().isEmpty()) {
            path += "&q=" + EveAdminRepoCore.encode(query.trim());
        }
        if (filter != null && !filter.trim().isEmpty() && !"all".equalsIgnoreCase(filter.trim())) {
            path += "&filter=" + EveAdminRepoCore.encode(filter.trim().toLowerCase(Locale.US));
        }
        if (category != null && !category.trim().isEmpty() && !"all".equalsIgnoreCase(category.trim())) {
            path += "&category=" + EveAdminRepoCore.encode(category.trim());
        }
        if (sort != null && !sort.trim().isEmpty()) {
            path += "&sort=" + EveAdminRepoCore.encode(sort.trim().toLowerCase(Locale.US));
        }
        JSONObject root = core.client.getJsonRoot(path, token);
        EveAdminRepository.StudentsPageResult res = parseStudentsPageResult(root);
        if (isDefaultPage && root != null) {
            core.putSwrJson("students_all_p1", root.toString());
            if (res != null) {
                core.parsedMemoryCache.put("parsed:students_all_p1", res);
            }
        }
        return res;
    }

    public void setStudentDisabled(String token, String userId, boolean disabled) throws EveBackendClient.BackendException {
        setStudentDisabled(token, userId, disabled, "");
    }

    public void setStudentDisabled(String token, String userId, boolean disabled, String reason) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("disabled", disabled);
            if (reason != null && !reason.trim().isEmpty()) {
                payload.put("reason", reason.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with boolean/String values cannot throw JSONException.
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
                JSONArray arr = new JSONArray();
                arr.put(data);
                List<EveAdminModels.AdminStudentItem> parsed = EveAdminModels.AdminStudentItem.parseList(arr);
                if (!parsed.isEmpty()) {
                    return parsed.get(0);
                }
            }
        } catch (EveBackendClient.BackendException e) {
            if (e.httpStatus != 404 && e.httpStatus != 405 && e.httpStatus != 501) {
                throw e;
            }
        }
        if (fallbackName != null && !fallbackName.trim().isEmpty()) {
            for (EveAdminModels.AdminStudentItem item : searchStudentsWithSummary(token, fallbackName.trim(), "all", 1, 50).users) {
                if (trimmedId.equals(item.id)) {
                    return item;
                }
            }
        }
        for (EveAdminModels.AdminStudentItem item : searchStudentsWithSummary(token, "", "all", 1, 200).users) {
            if (trimmedId.equals(item.id)) {
                return item;
            }
        }
        return null;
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
