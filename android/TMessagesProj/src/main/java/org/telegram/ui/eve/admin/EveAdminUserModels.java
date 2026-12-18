package org.telegram.ui.eve.admin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Domain JSON parsers for Admin profiles, Admin members, Students, and Student attempts.
 */
public final class EveAdminUserModels {

    private EveAdminUserModels() {
    }

    public static EveAdminModels.AdminProfile parseAdminProfile(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.AdminProfile("", false, "Admin", Collections.emptySet());
        }
        Set<String> rightsSet = new HashSet<>();
        JSONArray arr = data.optJSONArray("rights");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String r = arr.optString(i, "").trim();
                if (!r.isEmpty()) {
                    rightsSet.add(r);
                }
            }
        }
        return new EveAdminModels.AdminProfile(
                EveAdminSystemModels.clean(data, "email", ""),
                data.optBoolean("isOwner", false),
                EveAdminSystemModels.clean(data, "customTitle", ""),
                rightsSet
        );
    }

    public static List<EveAdminModels.AdminStudentItem> parseStudentList(JSONArray arr) {
        List<EveAdminModels.AdminStudentItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(parseStudentObject(o));
        }
        return out;
    }

    public static EveAdminModels.AdminStudentItem parseStudentObject(JSONObject o) {
        if (o == null) return null;
        long lastAct = o.optLong("lastActive", 0L);
        String maskedPhone = EveAdminSystemModels.clean(o, "maskedPhone", "");
        if (maskedPhone.isEmpty()) {
            String legacyPhone = EveAdminSystemModels.clean(o, "phone", "");
            if (!legacyPhone.isEmpty()) {
                maskedPhone = legacyPhone;
            }
        }
        boolean hasPhone = o.has("hasPhone") ? o.optBoolean("hasPhone", !maskedPhone.isEmpty()) : !maskedPhone.isEmpty();
        Boolean pwdVal = (o.has("pwd") && !o.isNull("pwd")) ? Boolean.valueOf(o.optBoolean("pwd", false)) : null;

        JSONObject ent = o.optJSONObject("entitlement");
        boolean isPremium = o.optBoolean("isPremium", false);
        String premiumStatus = EveAdminSystemModels.clean(o, "premiumStatus",
                ent != null ? EveAdminSystemModels.clean(ent, "status", isPremium ? "ACTIVE" : "NONE") : (isPremium ? "ACTIVE" : "NONE"));
        long premiumExpiresAt = o.has("premiumExpiresAt") ? o.optLong("premiumExpiresAt", 0L)
                : (ent != null ? ent.optLong("expires_at", 0L) : 0L);
        boolean isLifetime = o.optBoolean("isLifetime", o.optBoolean("premiumIsLifetime",
                ent != null && ent.optInt("is_lifetime", 0) == 1));
        String planName = EveAdminSystemModels.clean(o, "premiumPlanName",
                ent != null ? EveAdminSystemModels.clean(ent, "plan_name", "") : "");

        EveAdminModels.FcmTokenStatus fcmStatus = null;
        JSONObject fcmObj = o.optJSONObject("fcmTokenStatus");
        if (fcmObj != null) {
            fcmStatus = new EveAdminModels.FcmTokenStatus(
                    fcmObj.optBoolean("tokenRegistered", false),
                    fcmObj.optLong("tokenUpdatedAt", 0L),
                    fcmObj.optLong("lastFcmAcceptedAt", 0L),
                    fcmObj.optBoolean("tokenInvalid", false),
                    EveAdminSystemModels.clean(fcmObj, "lastPushError", "")
            );
        }

        List<EveAdminModels.ExamAttemptsUsedItem> attemptsUsedList = new ArrayList<>();
        JSONArray aueArr = o.optJSONArray("attemptsUsedByExam");
        if (aueArr != null) {
            for (int i = 0; i < aueArr.length(); i++) {
                JSONObject item = aueArr.optJSONObject(i);
                if (item == null) continue;
                attemptsUsedList.add(new EveAdminModels.ExamAttemptsUsedItem(
                        EveAdminSystemModels.clean(item, "examId", ""),
                        EveAdminSystemModels.clean(item, "examName", ""),
                        item.optInt("totalUsed", 0),
                        item.optInt("usedSinceReset", 0),
                        item.optBoolean("locked", false),
                        item.optInt("bonusRemaining", 0)
                ));
            }
        }

        List<EveAdminModels.EntitlementHistoryItem> entHistory = new ArrayList<>();
        JSONArray ehArr = o.optJSONArray("entitlementHistory");
        if (ehArr != null) {
            for (int i = 0; i < ehArr.length(); i++) {
                JSONObject item = ehArr.optJSONObject(i);
                if (item == null) continue;
                entHistory.add(new EveAdminModels.EntitlementHistoryItem(
                        EveAdminSystemModels.clean(item, "id", ""),
                        EveAdminSystemModels.clean(item, "action", ""),
                        EveAdminSystemModels.clean(item, "planName", ""),
                        item.optInt("durationDays", 0),
                        item.optBoolean("isLifetime", false),
                        item.optLong("previousExpiresAt", 0L),
                        item.optLong("newExpiresAt", 0L),
                        EveAdminSystemModels.clean(item, "batchId", ""),
                        EveAdminSystemModels.clean(item, "actorEmail", ""),
                        EveAdminSystemModels.clean(item, "reason", ""),
                        item.optLong("createdAt", 0L)
                ));
            }
        }

        EveAdminModels.StudentDetailStats detailStats = null;
        JSONObject statsObj = o.optJSONObject("stats");
        if (statsObj != null) {
            detailStats = new EveAdminModels.StudentDetailStats(
                    statsObj.optInt("totalAttempts", 0),
                    statsObj.optInt("completedCount", 0),
                    statsObj.optDouble("avgScore", 0.0),
                    statsObj.optInt("lockedCount", 0)
            );
        }

        List<EveAdminModels.StudentAttemptItem> detailAttempts = parseStudentAttemptList(o.optJSONArray("attempts"));

        return new EveAdminModels.AdminStudentItem(
                EveAdminSystemModels.clean(o, "id", ""),
                EveAdminSystemModels.clean(o, "eveId", ""),
                EveAdminSystemModels.clean(o, "email", ""),
                EveAdminSystemModels.clean(o, "displayName", "Student"),
                EveAdminSystemModels.clean(o, "category", "Not set"),
                pwdVal,
                lastAct,
                o.optBoolean("disabled", false),
                EveAdminSystemModels.clean(o, "suspensionReason", ""),
                EveAdminSystemModels.clean(o, "username", ""),
                maskedPhone,
                hasPhone,
                EveAdminSystemModels.clean(o, "bio", ""),
                EveAdminSystemModels.clean(o, "photoUrl", EveAdminSystemModels.clean(o, "avatarUrl", "")),
                EveAdminSystemModels.clean(o, "dob", ""),
                EveAdminSystemModels.clean(o, "appVersion", ""),
                EveAdminSystemModels.clean(o, "adminNote", ""),
                o.optLong("createdAt", 0L),
                isPremium,
                o.optBoolean("isOnline", false),
                premiumStatus,
                premiumExpiresAt,
                isLifetime,
                planName,
                fcmStatus,
                attemptsUsedList,
                entHistory,
                detailStats,
                detailAttempts
        );
    }

    public static EveAdminModels.StudentsPresenceResult parseStudentsPresence(JSONObject data) {
        Set<String> onlineIds = new HashSet<>();
        if (data != null) {
            JSONArray idsArr = data.optJSONArray("onlineIds");
            if (idsArr != null) {
                for (int i = 0; i < idsArr.length(); i++) {
                    String id = EveAdminSystemModels.clean(idsArr.optString(i, ""));
                    if (!id.isEmpty()) onlineIds.add(id);
                }
            }
            JSONObject summary = data.optJSONObject("summary");
            int total = summary != null ? summary.optInt("total", 0) : 0;
            int online = summary != null ? summary.optInt("online", onlineIds.size()) : onlineIds.size();
            int premium = summary != null ? summary.optInt("premium", 0) : 0;
            int banned = summary != null ? summary.optInt("banned", 0) : 0;
            return new EveAdminModels.StudentsPresenceResult(onlineIds, total, online, premium, banned);
        }
        return new EveAdminModels.StudentsPresenceResult(onlineIds, 0, 0, 0, 0);
    }

    public static EveAdminModels.BulkPreviewResult parseBulkPreview(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.BulkPreviewResult("", 0L, "", 0, 0, 0, false, "", "", Collections.emptyList());
        }
        List<EveAdminModels.BulkPreviewItem> items = new ArrayList<>();
        JSONArray arr = data.optJSONArray("items");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                items.add(new EveAdminModels.BulkPreviewItem(
                        EveAdminSystemModels.clean(o, "userId", ""),
                        EveAdminSystemModels.clean(o, "displayName", ""),
                        o.optBoolean("eligible", false),
                        EveAdminSystemModels.clean(o, "skipReason", ""),
                        o.optLong("previousExpiresAt", 0L),
                        o.optLong("newExpiresAt", 0L),
                        o.optBoolean("previousLifetime", false),
                        o.optBoolean("newLifetime", false),
                        o.optInt("lockCount", 0)
                ));
            }
        }
        return new EveAdminModels.BulkPreviewResult(
                EveAdminSystemModels.clean(data, "previewId", ""),
                data.optLong("expiresAt", 0L),
                EveAdminSystemModels.clean(data, "action", ""),
                data.optInt("totalRequested", 0),
                data.optInt("eligibleCount", 0),
                data.optInt("skippedCount", 0),
                data.optBoolean("notifyDefault", false),
                EveAdminSystemModels.clean(data, "notifyTitle", ""),
                EveAdminSystemModels.clean(data, "notifyMessage", ""),
                items
        );
    }

    public static EveAdminModels.BulkExecuteResult parseBulkExecute(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.BulkExecuteResult("", "", 0L, false, 0, 0, 0, 0, Collections.emptyList(), "", "");
        }
        JSONObject summary = data.optJSONObject("summary");
        List<String> pushIds = new ArrayList<>();
        JSONArray arr = data.optJSONArray("pushPendingIds");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String id = EveAdminSystemModels.clean(arr.optString(i, ""));
                if (!id.isEmpty()) pushIds.add(id);
            }
        }
        return new EveAdminModels.BulkExecuteResult(
                EveAdminSystemModels.clean(data, "batchId", ""),
                EveAdminSystemModels.clean(data, "action", ""),
                data.optLong("undoExpiresAt", 0L),
                data.optBoolean("deduplicated", false),
                summary != null ? summary.optInt("requested", 0) : 0,
                summary != null ? summary.optInt("applied", 0) : 0,
                summary != null ? summary.optInt("skipped", 0) : 0,
                summary != null ? summary.optInt("failed", 0) : 0,
                pushIds,
                EveAdminSystemModels.clean(data, "notifyTitle", ""),
                EveAdminSystemModels.clean(data, "notifyMessage", "")
        );
    }

    public static List<EveAdminModels.StudentAttemptItem> parseStudentAttemptList(JSONArray arr) {
        List<EveAdminModels.StudentAttemptItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.StudentAttemptItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "examId", ""),
                    EveAdminSystemModels.clean(o, "examName", "Mock Test"),
                    o.optDouble("score", 0.0),
                    o.optInt("total", 0),
                    o.optInt("correct", 0),
                    o.optInt("wrong", 0),
                    o.optLong("timestamp", 0L)
            ));
        }
        return out;
    }

    public static List<EveAdminModels.AdminMemberItem> parseAdminMemberList(JSONArray arr) {
        List<EveAdminModels.AdminMemberItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Set<String> rightsSet = new HashSet<>();
            JSONArray rArr = o.optJSONArray("rights");
            if (rArr != null) {
                for (int j = 0; j < rArr.length(); j++) {
                    String right = rArr.optString(j, "").trim();
                    if (!right.isEmpty()) rightsSet.add(right);
                }
            }
            out.add(new EveAdminModels.AdminMemberItem(
                    EveAdminSystemModels.clean(o, "email", ""),
                    EveAdminSystemModels.clean(o, "name", ""),
                    o.optLong("lastActive", 0L),
                    EveAdminSystemModels.clean(o, "addedBy", ""),
                    o.optLong("createdAt", 0L),
                    o.optBoolean("isOwner", false),
                    EveAdminSystemModels.clean(o, "customTitle", "Admin"),
                    rightsSet,
                    o.optLong("expiresAt", 0L),
                    o.optBoolean("isSuspended", false),
                    o.optBoolean("isExpired", false)
            ));
        }
        return out;
    }
}
