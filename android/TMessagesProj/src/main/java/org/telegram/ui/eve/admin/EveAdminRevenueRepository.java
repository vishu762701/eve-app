package org.telegram.ui.eve.admin;

import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.List;
import java.util.Locale;

/**
 * Domain repository for Premium Config, Subscribers, and Payment Orders.
 */
public final class EveAdminRevenueRepository {

    private final EveAdminRepoCore core;

    EveAdminRevenueRepository(EveAdminRepoCore core) {
        this.core = core;
    }

    public void grantPremium(String token, String userIdOrEmail, String planName, int durationDays, boolean isLifetime) throws EveBackendClient.BackendException {
        grantPremium(token, userIdOrEmail, planName, durationDays, isLifetime, false, "", "");
    }

    public void grantPremium(String token, String userIdOrEmail, String planName, int durationDays, boolean isLifetime, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("userIdOrEmail", userIdOrEmail);
            payload.put("planName", planName);
            payload.put("isLifetime", isLifetime);
            if (isLifetime) {
                payload.put("confirmLifetime", true);
            } else {
                payload.put("durationDays", durationDays);
            }
            if (notify) {
                payload.put("notify", true);
                if (notifyTitle != null && !notifyTitle.trim().isEmpty()) payload.put("notifyTitle", notifyTitle.trim());
                if (notifyMessage != null && !notifyMessage.trim().isEmpty()) payload.put("notifyMessage", notifyMessage.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/admin/premium/users/grant", token, payload);
        core.invalidateStudentDirectoryCaches();
    }

    public void extendPremium(String token, String userId, int additionalDays) throws EveBackendClient.BackendException {
        extendPremium(token, userId, additionalDays, java.util.UUID.randomUUID().toString(), "");
    }

    public void extendPremium(String token, String userId, int additionalDays, String requestId, String reason) throws EveBackendClient.BackendException {
        extendPremium(token, userId, additionalDays, requestId, reason, false, "", "");
    }

    public void extendPremium(String token, String userId, int additionalDays, String requestId, String reason, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("userId", userId);
            payload.put("additionalDays", additionalDays);
            if (requestId != null && !requestId.trim().isEmpty()) {
                payload.put("requestId", requestId.trim());
            }
            if (reason != null && !reason.trim().isEmpty()) {
                payload.put("reason", reason.trim());
            }
            if (notify) {
                payload.put("notify", true);
                if (notifyTitle != null && !notifyTitle.trim().isEmpty()) payload.put("notifyTitle", notifyTitle.trim());
                if (notifyMessage != null && !notifyMessage.trim().isEmpty()) payload.put("notifyMessage", notifyMessage.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/admin/premium/users/extend", token, payload);
        core.invalidateStudentDirectoryCaches();
    }

    public void revokePremium(String token, String userId) throws EveBackendClient.BackendException {
        revokePremium(token, userId, "");
    }

    public void revokePremium(String token, String userId, String reason) throws EveBackendClient.BackendException {
        revokePremium(token, userId, reason, false, "", "");
    }

    public void revokePremium(String token, String userId, String reason, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("userId", userId);
            if (reason != null && !reason.trim().isEmpty()) {
                payload.put("reason", reason.trim());
            }
            if (notify) {
                payload.put("notify", true);
                if (notifyTitle != null && !notifyTitle.trim().isEmpty()) payload.put("notifyTitle", notifyTitle.trim());
                if (notifyMessage != null && !notifyMessage.trim().isEmpty()) payload.put("notifyMessage", notifyMessage.trim());
            }
        } catch (JSONException ignored) {
            // Literal JSON keys with String values cannot throw JSONException.
        }
        core.client.postJsonRoot("/api/admin/premium/users/revoke", token, payload);
        core.invalidateStudentDirectoryCaches();
    }

    public void resetDemoPlan(String token) throws EveBackendClient.BackendException {
        core.client.postJsonRoot("/api/admin/premium/demo/reset", token, new JSONObject());
    }

    public int clearTestOrders(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot("/api/admin/premium/orders/clear-test", token, new JSONObject());
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? data.optInt("deletedCount", 0) : 0;
    }

    public int clearTestOrdersDryRun(String token) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("dryRun", true);
        } catch (JSONException ignored) {
            // Literal JSON key with boolean value cannot throw JSONException.
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/premium/orders/clear-test", token, payload);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? data.optInt("wouldDeleteCount", 0) : 0;
    }

    public EveAdminModels.PremiumConfigModel fetchPremiumConfig(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/premium/config", token);
        return EveAdminModels.PremiumConfigModel.fromJson(root.optJSONObject("data"));
    }

    public void updatePremiumConfig(String token, EveAdminModels.PremiumConfigModel config) throws EveBackendClient.BackendException {
        core.client.putJsonRoot("/api/admin/premium/config", token, config.toPutJson());
    }

    public List<EveAdminModels.PaymentTransactionItem> fetchTransactions(String token, int limit, String statusFilter) throws EveBackendClient.BackendException {
        return fetchTransactionsWithReconciliation(token, limit, statusFilter).transactions;
    }

    public EveAdminModels.TransactionsResult fetchTransactionsWithReconciliation(String token, int limit, String statusFilter) throws EveBackendClient.BackendException {
        String path = "/api/admin/premium/transactions?limit=" + Math.max(1, Math.min(limit, 200));
        if (statusFilter != null && !statusFilter.trim().isEmpty()) {
            path += "&status=" + EveAdminRepoCore.encode(statusFilter.trim().toUpperCase(Locale.US));
        }
        JSONObject root = core.client.getJsonRoot(path, token);
        List<EveAdminModels.PaymentTransactionItem> items = EveAdminModels.PaymentTransactionItem.parseList(root != null ? root.optJSONArray("data") : null);
        EveAdminModels.TransactionReconciliation rec = EveAdminModels.TransactionReconciliation.fromJson(root != null ? root.optJSONObject("reconciliation") : null);
        return new EveAdminModels.TransactionsResult(items, rec);
    }

    public List<EveAdminModels.PremiumUserItem> fetchPremiumUsers(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/premium/users", token);
        return EveAdminModels.PremiumUserItem.parseList(root.optJSONArray("data"));
    }
}
