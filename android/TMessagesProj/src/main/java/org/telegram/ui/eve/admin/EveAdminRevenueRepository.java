package org.telegram.ui.eve.admin;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.util.List;
import java.util.Locale;

/**
 * Domain repository for Premium Summary, Plans, Gates, Coupons, Subscribers, and Payment Orders.
 */
public final class EveAdminRevenueRepository {

    private final EveAdminRepoCore core;

    EveAdminRevenueRepository(EveAdminRepoCore core) {
        this.core = core;
    }

    public EveAdminRevenueModels.PremiumSummaryData fetchPremiumSummary(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/premium/summary", token);
        return EveAdminRevenueModels.PremiumSummaryData.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public List<EveAdminRevenueModels.AdminPlanItem> fetchPlans(String token, boolean includeArchived) throws EveBackendClient.BackendException {
        String path = "/api/admin/premium/plans" + (includeArchived ? "?includeArchived=1" : "");
        JSONObject root = core.client.getJsonRoot(path, token);
        return EveAdminRevenueModels.AdminPlanItem.parseList(root != null ? root.optJSONArray("data") : null);
    }

    public EveAdminRevenueModels.AdminPlanItem createPlan(String token, EveAdminRevenueModels.AdminPlanItem plan) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot("/api/admin/premium/plans", token, plan.toPayloadJson());
        return EveAdminRevenueModels.AdminPlanItem.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminRevenueModels.AdminPlanItem updatePlan(String token, EveAdminRevenueModels.AdminPlanItem plan) throws EveBackendClient.BackendException {
        JSONObject root = core.client.putJsonRoot("/api/admin/premium/plans/" + EveAdminRepoCore.encode(plan.id), token, plan.toPayloadJson());
        return EveAdminRevenueModels.AdminPlanItem.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public void archivePlan(String token, String planId, boolean archived) throws EveBackendClient.BackendException {
        JSONObject body = new JSONObject();
        try {
            body.put("archived", archived);
        } catch (JSONException ignored) {
        }
        core.client.postJsonRoot("/api/admin/premium/plans/" + EveAdminRepoCore.encode(planId) + "/archive", token, body);
    }

    public void reorderPlans(String token, List<String> planIds) throws EveBackendClient.BackendException {
        JSONObject body = new JSONObject();
        JSONArray arr = new JSONArray();
        if (planIds != null) {
            for (String id : planIds) {
                if (id != null && !id.trim().isEmpty()) arr.put(id.trim());
            }
        }
        try {
            body.put("planIds", arr);
        } catch (JSONException ignored) {
        }
        core.client.putJsonRoot("/api/admin/premium/plans/reorder", token, body);
    }

    public EveAdminRevenueModels.AdminGatesModel fetchGates(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/premium/gates", token);
        return EveAdminRevenueModels.AdminGatesModel.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminRevenueModels.AdminGatesModel updateGates(String token, EveAdminRevenueModels.AdminGatesModel gates) throws EveBackendClient.BackendException {
        JSONObject root = core.client.putJsonRoot("/api/admin/premium/gates", token, gates.toPutJson());
        return EveAdminRevenueModels.AdminGatesModel.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public List<EveAdminRevenueModels.AdminCouponItem> fetchCoupons(String token, boolean includeArchived) throws EveBackendClient.BackendException {
        String path = "/api/admin/premium/coupons" + (includeArchived ? "?includeArchived=1" : "");
        JSONObject root = core.client.getJsonRoot(path, token);
        return EveAdminRevenueModels.AdminCouponItem.parseList(root != null ? root.optJSONArray("data") : null);
    }

    public EveAdminRevenueModels.AdminCouponItem createCoupon(String token, EveAdminRevenueModels.AdminCouponItem coupon) throws EveBackendClient.BackendException {
        JSONObject root = core.client.postJsonRoot("/api/admin/premium/coupons", token, coupon.toPayloadJson());
        return EveAdminRevenueModels.AdminCouponItem.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public EveAdminRevenueModels.AdminCouponItem updateCoupon(String token, EveAdminRevenueModels.AdminCouponItem coupon) throws EveBackendClient.BackendException {
        JSONObject root = core.client.putJsonRoot("/api/admin/premium/coupons/" + EveAdminRepoCore.encode(coupon.id), token, coupon.toPayloadJson());
        return EveAdminRevenueModels.AdminCouponItem.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public void archiveCoupon(String token, String couponId, boolean archived) throws EveBackendClient.BackendException {
        JSONObject body = new JSONObject();
        try {
            body.put("archived", archived);
        } catch (JSONException ignored) {
        }
        core.client.postJsonRoot("/api/admin/premium/coupons/" + EveAdminRepoCore.encode(couponId) + "/archive", token, body);
    }

    public void grantPremium(String token, String userIdOrEmail, String planName, int durationDays, boolean isLifetime) throws EveBackendClient.BackendException {
        grantPremium(token, userIdOrEmail, planName, durationDays, isLifetime, false, "", "");
    }

    public void grantPremium(String token, String userIdOrEmail, String planName, int durationDays, boolean isLifetime, boolean notify, String notifyTitle, String notifyMessage) throws EveBackendClient.BackendException {
        grantPremiumScoped(token, userIdOrEmail, "", planName, "GLOBAL", "", durationDays, isLifetime, "", notify, notifyTitle, notifyMessage);
    }

    public void grantPremiumScoped(
            String token,
            String identifier,
            String planId,
            String planName,
            String scopeType,
            String scopeExamId,
            int durationDays,
            boolean isLifetime,
            String reason,
            boolean notify,
            String notifyTitle,
            String notifyMessage) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("identifier", identifier);
            payload.put("userIdOrEmail", identifier);
            if (planId != null && !planId.trim().isEmpty()) payload.put("planId", planId.trim());
            if (planName != null && !planName.trim().isEmpty()) payload.put("planName", planName.trim());
            String scope = "EXAM".equalsIgnoreCase(scopeType) ? "EXAM" : "GLOBAL";
            payload.put("scopeType", scope);
            if ("EXAM".equals(scope) && scopeExamId != null && !scopeExamId.trim().isEmpty()) {
                payload.put("scopeExamId", scopeExamId.trim());
            }
            payload.put("isLifetime", isLifetime);
            if (isLifetime) {
                payload.put("confirmLifetime", true);
            } else {
                payload.put("durationDays", durationDays);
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
        }
        core.client.postJsonRoot("/api/admin/premium/users/revoke", token, payload);
        core.invalidateStudentDirectoryCaches();
    }

    public EveAdminRevenueModels.OrderEventsResult fetchOrderEvents(String token, String orderId) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/premium/orders/" + EveAdminRepoCore.encode(orderId) + "/events", token);
        return EveAdminRevenueModels.OrderEventsResult.fromJson(root != null ? root.optJSONObject("data") : null);
    }

    public void refundOrder(String token, String orderId, String reason, boolean notify) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("reason", reason != null ? reason.trim() : "");
            if (notify) payload.put("notify", true);
        } catch (JSONException ignored) {
        }
        core.client.postJsonRoot("/api/admin/premium/orders/" + EveAdminRepoCore.encode(orderId) + "/refund", token, payload);
        core.invalidateStudentDirectoryCaches();
    }

    public void resetDemoPlan(String token) throws EveBackendClient.BackendException {
        core.client.postJsonRoot("/api/admin/premium/demo/reset", token, new JSONObject());
    }

    public int clearTestOrders(String token) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("confirm", true);
        } catch (JSONException ignored) {
        }
        JSONObject root = core.client.postJsonRoot("/api/admin/premium/orders/clear-test", token, payload);
        JSONObject data = root != null ? root.optJSONObject("data") : null;
        return data != null ? data.optInt("deletedCount", 0) : 0;
    }

    public int clearTestOrdersDryRun(String token) throws EveBackendClient.BackendException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("dryRun", true);
        } catch (JSONException ignored) {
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

    public EveAdminRevenueModels.PaginatedTransactionsResult fetchTransactionsPage(
            String token,
            int limit,
            @Nullable String statusFilter,
            @Nullable String planId,
            @Nullable String couponCode,
            @Nullable String query,
            @Nullable String cursor) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/premium/transactions?limit=")
                .append(Math.max(1, Math.min(limit, 100)));
        if (statusFilter != null && !statusFilter.trim().isEmpty() && !"ALL".equalsIgnoreCase(statusFilter.trim())) {
            path.append("&status=").append(EveAdminRepoCore.encode(statusFilter.trim().toUpperCase(Locale.US)));
        }
        if (planId != null && !planId.trim().isEmpty()) {
            path.append("&planId=").append(EveAdminRepoCore.encode(planId.trim()));
        }
        if (couponCode != null && !couponCode.trim().isEmpty()) {
            path.append("&couponCode=").append(EveAdminRepoCore.encode(couponCode.trim().toUpperCase(Locale.US)));
        }
        if (query != null && !query.trim().isEmpty()) {
            path.append("&q=").append(EveAdminRepoCore.encode(query.trim()));
        }
        if (cursor != null && !cursor.trim().isEmpty()) {
            path.append("&cursor=").append(EveAdminRepoCore.encode(cursor.trim()));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        List<EveAdminRevenueModels.EnrichedOrderItem> items =
                EveAdminRevenueModels.parseEnrichedOrderList(root != null ? root.optJSONArray("data") : null);
        EveAdminModels.TransactionReconciliation rec =
                EveAdminModels.TransactionReconciliation.fromJson(root != null ? root.optJSONObject("reconciliation") : null);
        String nextCursor = root != null && !root.isNull("nextCursor") ? root.optString("nextCursor", "") : null;
        boolean hasMore = root != null && root.optBoolean("hasMore", false);
        return new EveAdminRevenueModels.PaginatedTransactionsResult(items, rec, nextCursor, hasMore);
    }

    public List<EveAdminModels.PremiumUserItem> fetchPremiumUsers(String token) throws EveBackendClient.BackendException {
        JSONObject root = core.client.getJsonRoot("/api/admin/premium/users", token);
        return EveAdminModels.PremiumUserItem.parseList(root.optJSONArray("data"));
    }

    public EveAdminRevenueModels.PaginatedSubscribersResult fetchSubscribersPage(
            String token,
            int limit,
            @Nullable String statusFilter,
            @Nullable String sortMode,
            @Nullable String query,
            @Nullable String cursor) throws EveBackendClient.BackendException {
        StringBuilder path = new StringBuilder("/api/admin/premium/users?limit=")
                .append(Math.max(1, Math.min(limit, 100)));
        if (statusFilter != null && !statusFilter.trim().isEmpty()) {
            path.append("&status=").append(EveAdminRepoCore.encode(statusFilter.trim().toUpperCase(Locale.US)));
        }
        if (sortMode != null && !sortMode.trim().isEmpty()) {
            path.append("&sort=").append(EveAdminRepoCore.encode(sortMode.trim().toUpperCase(Locale.US)));
        }
        if (query != null && !query.trim().isEmpty()) {
            path.append("&q=").append(EveAdminRepoCore.encode(query.trim()));
        }
        if (cursor != null && !cursor.trim().isEmpty()) {
            path.append("&cursor=").append(EveAdminRepoCore.encode(cursor.trim()));
        }
        JSONObject root = core.client.getJsonRoot(path.toString(), token);
        List<EveAdminRevenueModels.EnrichedSubscriberItem> items =
                EveAdminRevenueModels.parseEnrichedSubscriberList(root != null ? root.optJSONArray("data") : null);
        String nextCursor = root != null && !root.isNull("nextCursor") ? root.optString("nextCursor", "") : null;
        boolean hasMore = root != null && root.optBoolean("hasMore", false);
        return new EveAdminRevenueModels.PaginatedSubscribersResult(items, nextCursor, hasMore);
    }
}
