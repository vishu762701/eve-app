package org.telegram.ui.eve.auth;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Immutable authenticated EVE user profile synchronized between Firebase Authentication
 * and the EVE Cloudflare Worker / D1 backend.
 */
public final class EveUserProfile {

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_UNVERIFIED = "unverified";

    public static final String[] CANONICAL_CATEGORIES = new String[] {
            "General", "EWS", "OBC (NCL)", "MBC (NCL)", "SC", "ST", "Not set"
    };

    public final String uid;
    public final String eveId;
    public final String displayName;
    public final String email;
    public final String photoUrl;
    public final String authProvider;
    public final boolean emailVerified;
    public final String accountStatus;
    public final boolean isAdmin;
    public final boolean isOwner;
    public final String username;
    public final String category;
    public final Boolean pwd;
    public final String bio;
    public final String dob;
    public final String phone;
    public final String appVersion;
    public final long createdAt;
    public final long updatedAt;
    public final long lastLoginAt;
    public final boolean syncedWithBackend;

    public static String normalizeCategory(String raw) {
        if (raw == null) return "Not set";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "Not set";
        String lower = trimmed.toLowerCase(java.util.Locale.US).replaceAll("\\s+", " ");
        if ("general".equals(lower) || "gen".equals(lower) || "ur".equals(lower) || "unreserved".equals(lower)) {
            return "General";
        }
        if ("ews".equals(lower) || "gen-ews".equals(lower) || "gen ews".equals(lower)) {
            return "EWS";
        }
        if ("obc".equals(lower) || "obc ncl".equals(lower) || "obc-ncl".equals(lower)
                || "obc_ncl".equals(lower) || "obc(ncl)".equals(lower) || "obc (ncl)".equals(lower)) {
            return "OBC (NCL)";
        }
        if ("mbc".equals(lower) || "mbc ncl".equals(lower) || "mbc-ncl".equals(lower)
                || "mbc_ncl".equals(lower) || "mbc(ncl)".equals(lower) || "mbc (ncl)".equals(lower)
                || "sbc".equals(lower) || "sbc (ncl)".equals(lower)) {
            return "MBC (NCL)";
        }
        if ("sc".equals(lower)) return "SC";
        if ("st".equals(lower)) return "ST";
        if ("not set".equals(lower) || "not_set".equals(lower) || "notset".equals(lower)
                || "unset".equals(lower) || "none".equals(lower)) {
            return "Not set";
        }
        return trimmed;
    }

    public static String formatCategoryWithPwd(String category, Boolean pwd) {
        String cat = normalizeCategory(category);
        if (Boolean.TRUE.equals(pwd)) {
            return cat + " • PwD";
        }
        return cat;
    }

    public static boolean isSafePhotoUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(java.util.Locale.US);
        if (lower.contains("api.telegram.org") || lower.contains("/file/bot")) {
            return false;
        }
        return trimmed.startsWith("/api/users/") || lower.startsWith("https://");
    }

    public EveUserProfile(
            String uid,
            String eveId,
            String displayName,
            String email,
            String photoUrl,
            String authProvider,
            boolean emailVerified,
            String accountStatus,
            boolean isAdmin,
            String username,
            String category,
            String bio,
            long createdAt,
            long updatedAt,
            long lastLoginAt,
            boolean syncedWithBackend) {
        this(uid, eveId, displayName, email, photoUrl, authProvider, emailVerified, accountStatus,
                isAdmin, username, category, bio, "", "", createdAt, updatedAt, lastLoginAt, syncedWithBackend);
    }

    public EveUserProfile(
            String uid,
            String eveId,
            String displayName,
            String email,
            String photoUrl,
            String authProvider,
            boolean emailVerified,
            String accountStatus,
            boolean isAdmin,
            String username,
            String category,
            String bio,
            String dob,
            String phone,
            long createdAt,
            long updatedAt,
            long lastLoginAt,
            boolean syncedWithBackend) {
        this(uid, eveId, displayName, email, photoUrl, authProvider, emailVerified, accountStatus,
                isAdmin, false, username, category, bio, dob, phone, createdAt, updatedAt, lastLoginAt, syncedWithBackend);
    }

    public EveUserProfile(
            String uid,
            String eveId,
            String displayName,
            String email,
            String photoUrl,
            String authProvider,
            boolean emailVerified,
            String accountStatus,
            boolean isAdmin,
            boolean isOwner,
            String username,
            String category,
            String bio,
            String dob,
            String phone,
            long createdAt,
            long updatedAt,
            long lastLoginAt,
            boolean syncedWithBackend) {
        this(uid, eveId, displayName, email, photoUrl, authProvider, emailVerified, accountStatus,
                isAdmin, isOwner, username, category, null, bio, dob, phone, "",
                createdAt, updatedAt, lastLoginAt, syncedWithBackend);
    }

    public EveUserProfile(
            String uid,
            String eveId,
            String displayName,
            String email,
            String photoUrl,
            String authProvider,
            boolean emailVerified,
            String accountStatus,
            boolean isAdmin,
            boolean isOwner,
            String username,
            String category,
            Boolean pwd,
            String bio,
            String dob,
            String phone,
            String appVersion,
            long createdAt,
            long updatedAt,
            long lastLoginAt,
            boolean syncedWithBackend) {
        this.uid = uid != null ? uid : "";
        this.eveId = eveId != null ? eveId : "";
        this.displayName = displayName != null && !displayName.trim().isEmpty() ? displayName.trim() : "Student";
        this.email = email != null ? email.trim().toLowerCase() : "";
        this.photoUrl = photoUrl != null ? photoUrl : "";
        this.authProvider = authProvider != null ? authProvider : "password";
        this.emailVerified = emailVerified;
        this.accountStatus = accountStatus != null ? accountStatus : (emailVerified ? STATUS_ACTIVE : STATUS_UNVERIFIED);
        this.isAdmin = isAdmin;
        this.isOwner = isOwner;
        this.username = username != null ? username : "";
        this.category = category != null && !category.trim().isEmpty() ? normalizeCategory(category) : "Not set";
        this.pwd = pwd;
        this.bio = bio != null ? bio : "";
        this.dob = dob != null ? dob : "";
        this.phone = phone != null ? phone : "";
        this.appVersion = appVersion != null ? appVersion : "";
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.lastLoginAt = lastLoginAt;
        this.syncedWithBackend = syncedWithBackend;
    }

    public EveUserProfile withBackendSync(
            String newEveId,
            String newDisplayName,
            String newUsername,
            String newCategory,
            String newBio,
            boolean newIsAdmin,
            long syncTime) {
        return withBackendSync(newEveId, newDisplayName, newUsername, newCategory, newBio, this.dob, this.phone, newIsAdmin, syncTime);
    }

    public EveUserProfile withBackendSync(
            String newEveId,
            String newDisplayName,
            String newUsername,
            String newCategory,
            String newBio,
            String newDob,
            String newPhone,
            boolean newIsAdmin,
            long syncTime) {
        return withBackendSync(newEveId, newDisplayName, newUsername, newCategory, newBio, newDob, newPhone, newIsAdmin, this.isOwner, syncTime);
    }

    public EveUserProfile withBackendSync(
            String newEveId,
            String newDisplayName,
            String newUsername,
            String newCategory,
            String newBio,
            String newDob,
            String newPhone,
            boolean newIsAdmin,
            boolean newIsOwner,
            long syncTime) {
        return withBackendSync(newEveId, newDisplayName, newUsername, newCategory, this.pwd, newBio,
                newDob, newPhone, this.photoUrl, this.appVersion, newIsAdmin, newIsOwner, syncTime);
    }

    public EveUserProfile withBackendSync(
            String newEveId,
            String newDisplayName,
            String newUsername,
            String newCategory,
            Boolean newPwd,
            String newBio,
            String newDob,
            String newPhone,
            String newPhotoUrl,
            String newAppVersion,
            boolean newIsAdmin,
            boolean newIsOwner,
            long syncTime) {
        return new EveUserProfile(
                this.uid,
                newEveId != null && !newEveId.isEmpty() ? newEveId : this.eveId,
                newDisplayName != null && !newDisplayName.trim().isEmpty() ? newDisplayName.trim() : this.displayName,
                this.email,
                newPhotoUrl != null && !newPhotoUrl.isEmpty() ? newPhotoUrl : this.photoUrl,
                this.authProvider,
                this.emailVerified,
                this.emailVerified ? STATUS_ACTIVE : STATUS_UNVERIFIED,
                newIsAdmin,
                newIsOwner,
                newUsername != null ? newUsername : this.username,
                newCategory != null && !newCategory.isEmpty() ? normalizeCategory(newCategory) : this.category,
                newPwd,
                newBio != null ? newBio : this.bio,
                newDob != null ? newDob : this.dob,
                newPhone != null ? newPhone : this.phone,
                newAppVersion != null && !newAppVersion.isEmpty() ? newAppVersion : this.appVersion,
                this.createdAt,
                syncTime,
                syncTime,
                true
        );
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("uid", uid);
            obj.put("eveId", eveId);
            obj.put("displayName", displayName);
            obj.put("email", email);
            obj.put("photoUrl", photoUrl);
            obj.put("authProvider", authProvider);
            obj.put("emailVerified", emailVerified);
            obj.put("accountStatus", accountStatus);
            obj.put("isAdmin", isAdmin);
            obj.put("isOwner", isOwner);
            obj.put("username", username);
            obj.put("category", category);
            obj.put("pwd", pwd == null ? JSONObject.NULL : pwd);
            obj.put("bio", bio);
            obj.put("dob", dob);
            obj.put("phone", phone);
            obj.put("appVersion", appVersion);
            obj.put("createdAt", createdAt);
            obj.put("updatedAt", updatedAt);
            obj.put("lastLoginAt", lastLoginAt);
            obj.put("syncedWithBackend", syncedWithBackend);
        } catch (JSONException ignored) {
        }
        return obj;
    }

    public static EveUserProfile fromJson(String jsonString) {
        if (jsonString == null || jsonString.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(jsonString);
            String uid = obj.optString("uid", "");
            if (uid.isEmpty()) {
                return null;
            }
            Boolean pwdVal = null;
            if (obj.has("pwd") && !obj.isNull("pwd")) {
                pwdVal = obj.optBoolean("pwd", false);
            }
            return new EveUserProfile(
                    uid,
                    obj.optString("eveId", ""),
                    obj.optString("displayName", "Student"),
                    obj.optString("email", ""),
                    obj.optString("photoUrl", ""),
                    obj.optString("authProvider", "password"),
                    obj.optBoolean("emailVerified", false),
                    obj.optString("accountStatus", STATUS_ACTIVE),
                    obj.optBoolean("isAdmin", false),
                    obj.optBoolean("isOwner", false),
                    obj.optString("username", ""),
                    obj.optString("category", "Not set"),
                    pwdVal,
                    obj.optString("bio", ""),
                    obj.optString("dob", ""),
                    obj.optString("phone", ""),
                    obj.optString("appVersion", ""),
                    obj.optLong("createdAt", 0L),
                    obj.optLong("updatedAt", 0L),
                    obj.optLong("lastLoginAt", 0L),
                    obj.optBoolean("syncedWithBackend", false)
            );
        } catch (JSONException e) {
            return null;
        }
    }
}
