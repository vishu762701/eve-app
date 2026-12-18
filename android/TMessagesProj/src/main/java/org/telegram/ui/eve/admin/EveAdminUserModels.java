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
        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            long lastAct = o.optLong("lastActive", 0L);
            boolean onlineDefault = lastAct > 0L && (nowMs - lastAct) <= 5 * 60 * 1000L;
            out.add(new EveAdminModels.AdminStudentItem(
                    EveAdminSystemModels.clean(o, "id", ""),
                    EveAdminSystemModels.clean(o, "eveId", ""),
                    EveAdminSystemModels.clean(o, "email", ""),
                    EveAdminSystemModels.clean(o, "displayName", "Student"),
                    EveAdminSystemModels.clean(o, "category", "General"),
                    lastAct,
                    o.optBoolean("disabled", false),
                    EveAdminSystemModels.clean(o, "username", ""),
                    EveAdminSystemModels.clean(o, "phone", ""),
                    EveAdminSystemModels.clean(o, "bio", ""),
                    EveAdminSystemModels.clean(o, "photoUrl", EveAdminSystemModels.clean(o, "avatarUrl", "")),
                    EveAdminSystemModels.clean(o, "dob", ""),
                    o.optLong("createdAt", 0L),
                    o.optBoolean("isPremium", false),
                    o.optBoolean("isOnline", onlineDefault),
                    EveAdminSystemModels.clean(o, "premiumStatus", o.optBoolean("isPremium", false) ? "ACTIVE" : "NONE"),
                    o.optLong("premiumExpiresAt", 0L),
                    o.optBoolean("premiumIsLifetime", false),
                    EveAdminSystemModels.clean(o, "premiumPlanName", "")
            ));
        }
        return out;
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
