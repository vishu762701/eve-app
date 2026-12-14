package org.telegram.ui.eve.admin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Domain JSON parsers and serializers for Premium Config, Payment Transactions, and Subscribers.
 */
public final class EveAdminRevenueModels {

    private EveAdminRevenueModels() {
    }

    public static JSONObject premiumConfigToPutJson(EveAdminModels.PremiumConfigModel m) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("isEnabled", m.isEnabled);
            obj.put("planName", m.planName);
            obj.put("priceInr", m.priceInr);
            obj.put("currency", "INR");
            obj.put("durationDays", m.durationDays);
            obj.put("isLifetime", m.isLifetime);
            obj.put("description", m.description);
            JSONArray b = new JSONArray();
            for (String item : m.benefits) {
                if (item != null && !item.trim().isEmpty()) {
                    b.put(item.trim());
                }
            }
            obj.put("benefits", b);
            obj.put("qrEnabled", m.qrEnabled);
            obj.put("upiEnabled", m.upiEnabled);
            obj.put("sessionExpiryMinutes", m.sessionExpiryMinutes);
            obj.put("merchantVpa", m.merchantVpa);
            obj.put("merchantName", m.merchantName);
        } catch (Exception ignored) {
            // Literal JSON keys with primitive/String values cannot throw JSONException.
        }
        return obj;
    }

    public static EveAdminModels.PremiumConfigModel parsePremiumConfig(JSONObject data) {
        if (data == null) {
            return new EveAdminModels.PremiumConfigModel(true, "Eve Premium", 199, "INR", 30, false,
                    "Unlock eligible mock tests and additional exam practice attempts.", Collections.emptyList(),
                    true, true, 10, "evemocktest@upi", "Eve Mock Test");
        }
        List<String> benefitList = new ArrayList<>();
        JSONArray arr = data.optJSONArray("benefits");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) benefitList.add(s);
            }
        }
        return new EveAdminModels.PremiumConfigModel(
                data.optBoolean("isEnabled", data.optInt("is_enabled", 1) == 1),
                EveAdminSystemModels.clean(data, "planName", EveAdminSystemModels.clean(data, "plan_name", "Eve Premium")),
                data.optInt("priceInr", data.optInt("price_inr", 199)),
                EveAdminSystemModels.clean(data, "currency", "INR"),
                data.optInt("durationDays", data.optInt("duration_days", 30)),
                data.optBoolean("isLifetime", data.optInt("is_lifetime", 0) == 1),
                EveAdminSystemModels.clean(data, "description", ""),
                benefitList,
                data.optBoolean("qrEnabled", data.optInt("qr_enabled", 1) == 1),
                data.optBoolean("upiEnabled", data.optInt("upi_enabled", 1) == 1),
                data.optInt("sessionExpiryMinutes", data.optInt("session_expiry_minutes", 10)),
                EveAdminSystemModels.clean(data, "merchantVpa", EveAdminSystemModels.clean(data, "merchant_vpa", "evemocktest@upi")),
                EveAdminSystemModels.clean(data, "merchantName", EveAdminSystemModels.clean(data, "merchant_name", "Eve Mock Test"))
        );
    }

    public static List<EveAdminModels.PaymentTransactionItem> parsePaymentTransactionList(JSONArray arr) {
        List<EveAdminModels.PaymentTransactionItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EveAdminModels.PaymentTransactionItem(
                    EveAdminSystemModels.clean(o, "orderId", ""),
                    EveAdminSystemModels.clean(o, "userEmail", ""),
                    EveAdminSystemModels.clean(o, "planName", ""),
                    o.optInt("amount", 0),
                    EveAdminSystemModels.clean(o, "currency", "INR"),
                    o.optInt("durationDays", 30),
                    o.optBoolean("isLifetime", false),
                    EveAdminSystemModels.clean(o, "paymentMethod", "UPI"),
                    EveAdminSystemModels.clean(o, "providerOrderId", ""),
                    EveAdminSystemModels.clean(o, "providerPaymentId", ""),
                    EveAdminSystemModels.clean(o, "status", "PENDING"),
                    EveAdminSystemModels.clean(o, "failureReason", ""),
                    o.optLong("createdAt", 0L),
                    o.optLong("expiresAt", 0L),
                    o.optLong("paidAt", 0L)
            ));
        }
        return out;
    }

    public static EveAdminModels.TransactionReconciliation parseTransactionReconciliation(JSONObject o) {
        if (o == null) {
            return new EveAdminModels.TransactionReconciliation(0, 0, 0, 0, 0, 0);
        }
        return new EveAdminModels.TransactionReconciliation(
                o.optInt("paid", 0),
                o.optInt("pending", 0),
                o.optInt("stalePending", 0),
                o.optInt("failed", 0),
                o.optInt("expired", 0),
                o.optInt("refunded", 0)
        );
    }

    public static List<EveAdminModels.PremiumUserItem> parsePremiumUserList(JSONArray arr) {
        List<EveAdminModels.PremiumUserItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String status = EveAdminSystemModels.clean(o, "status", "");
            boolean active = !status.isEmpty()
                    ? "ACTIVE".equalsIgnoreCase(status)
                    : o.optBoolean("isPremium", o.optBoolean("active", false));
            out.add(new EveAdminModels.PremiumUserItem(
                    EveAdminSystemModels.clean(o, "userId", EveAdminSystemModels.clean(o, "id", "")),
                    EveAdminSystemModels.clean(o, "email", ""),
                    EveAdminSystemModels.clean(o, "displayName", "Student"),
                    EveAdminSystemModels.clean(o, "planName", "Eve Premium"),
                    o.optLong("expiresAt", 0L),
                    o.optLong("activatedAt", 0L),
                    o.optBoolean("isLifetime", false),
                    status,
                    EveAdminSystemModels.clean(o, "source", "PAYMENT"),
                    active
            ));
        }
        return out;
    }

    public static EveAdminModels.TransactionReconciliation parseTransactionReconciliation(JSONObject o) {
        if (o == null) {
            return new EveAdminModels.TransactionReconciliation(0, 0, 0, 0, 0, 0);
        }
        return new EveAdminModels.TransactionReconciliation(
                o.optInt("paid", 0),
                o.optInt("pending", 0),
                o.optInt("stalePending", 0),
                o.optInt("failed", 0),
                o.optInt("expired", 0),
                o.optInt("refunded", 0)
        );
    }
}
