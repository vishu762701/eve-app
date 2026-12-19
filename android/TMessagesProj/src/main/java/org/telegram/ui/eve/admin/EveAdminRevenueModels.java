package org.telegram.ui.eve.admin;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Domain JSON parsers, serializers, and Pack 6B/6C commercial models for
 * Plans, Coupons, Gates, IST Summary, Subscribers, and Payment Orders.
 */
public final class EveAdminRevenueModels {

    private EveAdminRevenueModels() {
    }

    public static final class GrantSummaryItem {
        public final String id;
        public final String planId;
        public final String planName;
        public final String scopeType;
        public final String scopeExamId;
        public final long startsAt;
        public final Long expiresAt;
        public final boolean isLifetime;
        public final String status;
        public final String effectiveStatus;
        public final String source;
        public final String orderId;

        public GrantSummaryItem(
                String id,
                String planId,
                String planName,
                String scopeType,
                String scopeExamId,
                long startsAt,
                @Nullable Long expiresAt,
                boolean isLifetime,
                String status,
                String effectiveStatus,
                String source,
                String orderId) {
            this.id = id != null ? id : "";
            this.planId = planId != null ? planId : "default";
            this.planName = planName != null ? planName : "Premium Pro";
            this.scopeType = "EXAM".equalsIgnoreCase(scopeType) ? "EXAM" : "GLOBAL";
            this.scopeExamId = scopeExamId != null ? scopeExamId : "";
            this.startsAt = Math.max(0L, startsAt);
            this.expiresAt = expiresAt;
            this.isLifetime = isLifetime;
            this.status = status != null ? status.toUpperCase(Locale.US) : "ACTIVE";
            this.effectiveStatus = effectiveStatus != null ? effectiveStatus.toUpperCase(Locale.US) : this.status;
            this.source = source != null ? source : "";
            this.orderId = orderId != null ? orderId : "";
        }

        public static GrantSummaryItem fromJson(@Nullable JSONObject o) {
            if (o == null) return null;
            Long exp = o.isNull("expiresAt") ? null : o.optLong("expiresAt", 0L);
            return new GrantSummaryItem(
                    o.optString("id", ""),
                    o.optString("planId", "default"),
                    o.optString("planName", "Premium Pro"),
                    o.optString("scopeType", "GLOBAL"),
                    o.optString("scopeExamId", ""),
                    o.optLong("startsAt", 0L),
                    exp,
                    o.optBoolean("isLifetime", false),
                    o.optString("status", "ACTIVE"),
                    o.optString("effectiveStatus", o.optString("status", "ACTIVE")),
                    o.optString("source", ""),
                    o.optString("orderId", "")
            );
        }

        public static List<GrantSummaryItem> parseList(@Nullable JSONArray arr) {
            List<GrantSummaryItem> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                GrantSummaryItem item = fromJson(arr.optJSONObject(i));
                if (item != null) out.add(item);
            }
            return out;
        }
    }

    public static final class DailyRevenuePoint {
        public final String date;
        public final int paidOrders;
        public final long revenuePaise;
        public final double revenueInr;
        public final long discountPaise;

        public DailyRevenuePoint(String date, int paidOrders, long revenuePaise, double revenueInr, long discountPaise) {
            this.date = date != null ? date : "";
            this.paidOrders = Math.max(0, paidOrders);
            this.revenuePaise = Math.max(0L, revenuePaise);
            this.revenueInr = Math.max(0.0, revenueInr);
            this.discountPaise = Math.max(0L, discountPaise);
        }
    }

    public static final class SalesByPlanItem {
        public final String planId;
        public final String planName;
        public final int ordersCount;
        public final long revenuePaise;
        public final double revenueInr;
        public final long discountPaise;

        public SalesByPlanItem(String planId, String planName, int ordersCount, long revenuePaise, double revenueInr, long discountPaise) {
            this.planId = planId != null ? planId : "default";
            this.planName = planName != null ? planName : "Premium Pro";
            this.ordersCount = Math.max(0, ordersCount);
            this.revenuePaise = Math.max(0L, revenuePaise);
            this.revenueInr = Math.max(0.0, revenueInr);
            this.discountPaise = Math.max(0L, discountPaise);
        }
    }

    public static final class AdminGatesModel {
        public final int freeAttemptsPerTest;
        public final boolean lockTopicTests;
        public final boolean lockPyqTests;
        public final boolean lockExplanations;
        public final boolean lockRankAnalytics;
        public final boolean lockCutoffAnalytics;
        public final long updatedAt;
        public final String updatedBy;

        public AdminGatesModel(
                int freeAttemptsPerTest,
                boolean lockTopicTests,
                boolean lockPyqTests,
                boolean lockExplanations,
                boolean lockRankAnalytics,
                boolean lockCutoffAnalytics,
                long updatedAt,
                String updatedBy) {
            this.freeAttemptsPerTest = Math.max(0, Math.min(100, freeAttemptsPerTest));
            this.lockTopicTests = lockTopicTests;
            this.lockPyqTests = lockPyqTests;
            this.lockExplanations = lockExplanations;
            this.lockRankAnalytics = lockRankAnalytics;
            this.lockCutoffAnalytics = lockCutoffAnalytics;
            this.updatedAt = Math.max(0L, updatedAt);
            this.updatedBy = updatedBy != null ? updatedBy : "admin";
        }

        public static AdminGatesModel defaults() {
            return new AdminGatesModel(3, false, false, false, false, false, 0L, "admin");
        }

        public static AdminGatesModel fromJson(@Nullable JSONObject o) {
            if (o == null) return defaults();
            return new AdminGatesModel(
                    o.optInt("freeAttemptsPerTest", 3),
                    o.optBoolean("lockTopicTests", false),
                    o.optBoolean("lockPyqTests", false),
                    o.optBoolean("lockExplanations", false),
                    o.optBoolean("lockRankAnalytics", false),
                    o.optBoolean("lockCutoffAnalytics", false),
                    o.optLong("updatedAt", 0L),
                    o.optString("updatedBy", "admin")
            );
        }

        public JSONObject toPutJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("freeAttemptsPerTest", freeAttemptsPerTest);
                obj.put("lockTopicTests", lockTopicTests);
                obj.put("lockPyqTests", lockPyqTests);
                obj.put("lockExplanations", lockExplanations);
                obj.put("lockRankAnalytics", lockRankAnalytics);
                obj.put("lockCutoffAnalytics", lockCutoffAnalytics);
            } catch (Exception ignored) {
            }
            return obj;
        }
    }

    public static final class PremiumSummaryData {
        public final String timezone;
        public final int activeSubscribers;
        public final int expiring7d;
        public final int expiredSubscribers;
        public final int revokedSubscribers;
        public final long grossCollectionsPaise;
        public final long discountTotalPaise;
        public final long refundTotalPaise;
        public final long netCollectionsPaise;
        public final long last7dRevenuePaise;
        public final long last30dRevenuePaise;
        public final double grossCollectionsInr;
        public final double discountTotalInr;
        public final double refundTotalInr;
        public final double netCollectionsInr;
        public final double last7dRevenueInr;
        public final double last30dRevenueInr;
        public final double orderSuccessRatePct;
        public final int paidOrders;
        public final int pendingOrders;
        public final int failedOrders;
        public final int refundedOrders;
        public final int activePlansCount;
        public final int activeCouponsCount;
        public final List<SalesByPlanItem> salesByPlan;
        public final List<DailyRevenuePoint> daily14dBreakdown;
        public final AdminGatesModel gates;

        public PremiumSummaryData(
                String timezone,
                int activeSubscribers,
                int expiring7d,
                int expiredSubscribers,
                int revokedSubscribers,
                long grossCollectionsPaise,
                long discountTotalPaise,
                long refundTotalPaise,
                long netCollectionsPaise,
                long last7dRevenuePaise,
                long last30dRevenuePaise,
                double grossCollectionsInr,
                double discountTotalInr,
                double refundTotalInr,
                double netCollectionsInr,
                double last7dRevenueInr,
                double last30dRevenueInr,
                double orderSuccessRatePct,
                int paidOrders,
                int pendingOrders,
                int failedOrders,
                int refundedOrders,
                int activePlansCount,
                int activeCouponsCount,
                List<SalesByPlanItem> salesByPlan,
                List<DailyRevenuePoint> daily14dBreakdown,
                AdminGatesModel gates) {
            this.timezone = timezone != null ? timezone : "Asia/Kolkata";
            this.activeSubscribers = Math.max(0, activeSubscribers);
            this.expiring7d = Math.max(0, expiring7d);
            this.expiredSubscribers = Math.max(0, expiredSubscribers);
            this.revokedSubscribers = Math.max(0, revokedSubscribers);
            this.grossCollectionsPaise = Math.max(0L, grossCollectionsPaise);
            this.discountTotalPaise = Math.max(0L, discountTotalPaise);
            this.refundTotalPaise = Math.max(0L, refundTotalPaise);
            this.netCollectionsPaise = Math.max(0L, netCollectionsPaise);
            this.last7dRevenuePaise = Math.max(0L, last7dRevenuePaise);
            this.last30dRevenuePaise = Math.max(0L, last30dRevenuePaise);
            this.grossCollectionsInr = grossCollectionsInr;
            this.discountTotalInr = discountTotalInr;
            this.refundTotalInr = refundTotalInr;
            this.netCollectionsInr = netCollectionsInr;
            this.last7dRevenueInr = last7dRevenueInr;
            this.last30dRevenueInr = last30dRevenueInr;
            this.orderSuccessRatePct = orderSuccessRatePct;
            this.paidOrders = Math.max(0, paidOrders);
            this.pendingOrders = Math.max(0, pendingOrders);
            this.failedOrders = Math.max(0, failedOrders);
            this.refundedOrders = Math.max(0, refundedOrders);
            this.activePlansCount = Math.max(0, activePlansCount);
            this.activeCouponsCount = Math.max(0, activeCouponsCount);
            this.salesByPlan = salesByPlan != null ? salesByPlan : Collections.emptyList();
            this.daily14dBreakdown = daily14dBreakdown != null ? daily14dBreakdown : Collections.emptyList();
            this.gates = gates != null ? gates : AdminGatesModel.defaults();
        }

        public double getLast14dRevenueInr() {
            double total = 0.0;
            for (DailyRevenuePoint p : daily14dBreakdown) {
                total += p.revenueInr;
            }
            return total;
        }

        public static PremiumSummaryData fromJson(@Nullable JSONObject d) {
            if (d == null) {
                return new PremiumSummaryData("Asia/Kolkata", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                        Collections.emptyList(), Collections.emptyList(), AdminGatesModel.defaults());
            }
            JSONObject subs = d.optJSONObject("subscribers");
            List<SalesByPlanItem> sales = new ArrayList<>();
            JSONArray sArr = d.optJSONArray("salesByPlan");
            if (sArr != null) {
                for (int i = 0; i < sArr.length(); i++) {
                    JSONObject o = sArr.optJSONObject(i);
                    if (o == null) continue;
                    sales.add(new SalesByPlanItem(
                            o.optString("planId", "default"),
                            o.optString("planName", "Premium Pro"),
                            o.optInt("ordersCount", 0),
                            o.optLong("revenuePaise", 0L),
                            o.optDouble("revenueInr", 0.0),
                            o.optLong("discountPaise", 0L)
                    ));
                }
            }
            List<DailyRevenuePoint> daily = new ArrayList<>();
            JSONArray dArr = d.optJSONArray("daily14dBreakdown");
            if (dArr != null) {
                for (int i = 0; i < dArr.length(); i++) {
                    JSONObject o = dArr.optJSONObject(i);
                    if (o == null) continue;
                    daily.add(new DailyRevenuePoint(
                            o.optString("date", ""),
                            o.optInt("paidOrders", o.optInt("paidCount", 0)),
                            o.optLong("revenuePaise", Math.round(o.optDouble("revenueInr", 0.0) * 100.0)),
                            o.optDouble("revenueInr", 0.0),
                            o.optLong("discountPaise", 0L)
                    ));
                }
            }
            return new PremiumSummaryData(
                    d.optString("timezone", "Asia/Kolkata"),
                    subs != null ? subs.optInt("active", 0) : 0,
                    subs != null ? subs.optInt("expiring7d", 0) : 0,
                    subs != null ? subs.optInt("expired", 0) : 0,
                    subs != null ? subs.optInt("revoked", 0) : 0,
                    d.optLong("grossCollectionsPaise", 0L),
                    d.optLong("discountTotalPaise", 0L),
                    d.optLong("refundTotalPaise", 0L),
                    d.optLong("netCollectionsPaise", 0L),
                    d.optLong("last7dRevenuePaise", 0L),
                    d.optLong("last30dRevenuePaise", 0L),
                    d.optDouble("grossCollectionsInr", 0.0),
                    d.optDouble("discountTotalInr", 0.0),
                    d.optDouble("refundTotalInr", 0.0),
                    d.optDouble("netCollectionsInr", 0.0),
                    d.optDouble("last7dRevenueInr", 0.0),
                    d.optDouble("last30dRevenueInr", 0.0),
                    d.optDouble("orderSuccessRatePct", 0.0),
                    d.optInt("paidOrders", 0),
                    d.optInt("pendingOrders", 0),
                    d.optInt("failedOrders", 0),
                    d.optInt("refundedOrders", 0),
                    d.optInt("activePlansCount", 0),
                    d.optInt("activeCouponsCount", 0),
                    sales,
                    daily,
                    AdminGatesModel.fromJson(d.optJSONObject("gates"))
            );
        }
    }

    public static final class AdminPlanItem {
        public final String id;
        public final String slug;
        public final String name;
        public final String description;
        public final long pricePaise;
        @Nullable public final Long compareAtPricePaise;
        public final int priceInr;
        public final int discountPct;
        public final String currency;
        public final int durationDays;
        public final boolean isLifetime;
        @Nullable public final Long validUntil;
        public final String scopeType;
        public final String scopeExamId;
        public final String googlePlayProductId;
        public final String googlePlayBasePlanId;
        public final String badgeText;
        public final List<String> benefits;
        public final int sortOrder;
        public final boolean isActive;
        public final boolean isArchived;

        public AdminPlanItem(
                String id,
                String slug,
                String name,
                String description,
                long pricePaise,
                @Nullable Long compareAtPricePaise,
                int priceInr,
                int discountPct,
                String currency,
                int durationDays,
                boolean isLifetime,
                @Nullable Long validUntil,
                String scopeType,
                String scopeExamId,
                String googlePlayProductId,
                String googlePlayBasePlanId,
                String badgeText,
                List<String> benefits,
                int sortOrder,
                boolean isActive,
                boolean isArchived) {
            this.id = id != null ? id : "";
            this.slug = slug != null ? slug : "";
            this.name = name != null ? name : "";
            this.description = description != null ? description : "";
            this.pricePaise = pricePaise;
            this.compareAtPricePaise = compareAtPricePaise;
            this.priceInr = priceInr;
            this.discountPct = discountPct;
            this.currency = currency != null ? currency : "INR";
            this.durationDays = durationDays;
            this.isLifetime = isLifetime;
            this.validUntil = validUntil;
            this.scopeType = "EXAM".equalsIgnoreCase(scopeType) ? "EXAM" : "GLOBAL";
            this.scopeExamId = scopeExamId != null ? scopeExamId : "";
            this.googlePlayProductId = googlePlayProductId != null ? googlePlayProductId : "";
            this.googlePlayBasePlanId = googlePlayBasePlanId != null ? googlePlayBasePlanId : "";
            this.badgeText = badgeText != null ? badgeText : "";
            this.benefits = benefits != null ? new ArrayList<>(benefits) : new ArrayList<>();
            this.sortOrder = sortOrder;
            this.isActive = isActive;
            this.isArchived = isArchived;
        }

        public JSONObject toPayloadJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("slug", slug);
                obj.put("name", name);
                obj.put("description", description);
                obj.put("pricePaise", pricePaise);
                if (compareAtPricePaise != null && compareAtPricePaise > pricePaise) {
                    obj.put("compareAtPricePaise", compareAtPricePaise.longValue());
                } else {
                    obj.put("compareAtPricePaise", JSONObject.NULL);
                }
                obj.put("currency", currency);
                obj.put("durationDays", durationDays);
                obj.put("isLifetime", isLifetime);
                if (validUntil != null && validUntil > 0L) {
                    obj.put("validUntil", validUntil.longValue());
                } else {
                    obj.put("validUntil", JSONObject.NULL);
                }
                obj.put("scopeType", scopeType);
                obj.put("scopeExamId", "EXAM".equals(scopeType) ? scopeExamId : "");
                obj.put("googlePlayProductId", googlePlayProductId);
                obj.put("googlePlayBasePlanId", googlePlayBasePlanId);
                obj.put("badgeText", badgeText);
                JSONArray b = new JSONArray();
                for (String s : benefits) {
                    if (s != null && !s.trim().isEmpty()) b.put(s.trim());
                }
                obj.put("benefits", b);
                obj.put("sortOrder", sortOrder);
                obj.put("isActive", isActive);
            } catch (Exception ignored) {
            }
            return obj;
        }

        public static AdminPlanItem fromJson(@Nullable JSONObject o) {
            if (o == null) return null;
            List<String> benefits = new ArrayList<>();
            JSONArray bArr = o.optJSONArray("benefits");
            if (bArr != null) {
                for (int i = 0; i < bArr.length(); i++) {
                    String s = bArr.optString(i, "").trim();
                    if (!s.isEmpty()) benefits.add(s);
                }
            }
            Long compareAt = o.isNull("compareAtPricePaise") ? null : o.optLong("compareAtPricePaise", 0L);
            if (compareAt != null && compareAt <= 0L) compareAt = null;
            Long validUntil = o.isNull("validUntil") ? null : o.optLong("validUntil", 0L);
            if (validUntil != null && validUntil <= 0L) validUntil = null;
            return new AdminPlanItem(
                    o.optString("id", ""),
                    o.optString("slug", ""),
                    o.optString("name", ""),
                    o.optString("description", ""),
                    o.optLong("pricePaise", o.optLong("priceInr", 0L) * 100L),
                    compareAt,
                    o.optInt("priceInr", 0),
                    o.optInt("discountPct", 0),
                    o.optString("currency", "INR"),
                    o.optInt("durationDays", 30),
                    o.optBoolean("isLifetime", false),
                    validUntil,
                    o.optString("scopeType", "GLOBAL"),
                    o.optString("scopeExamId", ""),
                    o.optString("googlePlayProductId", ""),
                    o.optString("googlePlayBasePlanId", ""),
                    o.optString("badgeText", ""),
                    benefits,
                    o.optInt("sortOrder", 0),
                    o.optBoolean("isActive", true),
                    o.optBoolean("isArchived", false)
            );
        }

        public static List<AdminPlanItem> parseList(@Nullable JSONArray arr) {
            List<AdminPlanItem> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                AdminPlanItem item = fromJson(arr.optJSONObject(i));
                if (item != null) out.add(item);
            }
            return out;
        }
    }

    public static final class AdminCouponItem {
        public final String id;
        public final String code;
        public final String description;
        public final String discountType;
        public final long discountValue;
        @Nullable public final Long maxDiscountPaise;
        public final long minOrderPaise;
        public final List<String> planIds;
        public final long startsAt;
        @Nullable public final Long expiresAt;
        @Nullable public final Integer maxUses;
        public final int perUserLimit;
        public final int usedCount;
        public final int reservedCount;
        public final boolean isActive;
        public final boolean isArchived;

        public AdminCouponItem(
                String id,
                String code,
                String description,
                String discountType,
                long discountValue,
                @Nullable Long maxDiscountPaise,
                long minOrderPaise,
                List<String> planIds,
                long startsAt,
                @Nullable Long expiresAt,
                @Nullable Integer maxUses,
                int perUserLimit,
                int usedCount,
                int reservedCount,
                boolean isActive,
                boolean isArchived) {
            this.id = id != null ? id : "";
            this.code = code != null ? code.toUpperCase(Locale.US) : "";
            this.description = description != null ? description : "";
            this.discountType = "FLAT_PAISE".equalsIgnoreCase(discountType) ? "FLAT_PAISE" : "PERCENT";
            this.discountValue = discountValue;
            this.maxDiscountPaise = maxDiscountPaise;
            this.minOrderPaise = Math.max(0L, minOrderPaise);
            this.planIds = planIds != null ? new ArrayList<>(planIds) : new ArrayList<>();
            this.startsAt = Math.max(0L, startsAt);
            this.expiresAt = expiresAt;
            this.maxUses = maxUses;
            this.perUserLimit = Math.max(1, perUserLimit);
            this.usedCount = Math.max(0, usedCount);
            this.reservedCount = Math.max(0, reservedCount);
            this.isActive = isActive;
            this.isArchived = isArchived;
        }

        public JSONObject toPayloadJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("code", code);
                obj.put("description", description);
                obj.put("discountType", discountType);
                obj.put("discountValue", discountValue);
                if (maxDiscountPaise != null && maxDiscountPaise > 0L) {
                    obj.put("maxDiscountPaise", maxDiscountPaise.longValue());
                } else {
                    obj.put("maxDiscountPaise", JSONObject.NULL);
                }
                obj.put("minOrderPaise", minOrderPaise);
                JSONArray p = new JSONArray();
                for (String id : planIds) {
                    if (id != null && !id.trim().isEmpty()) p.put(id.trim());
                }
                obj.put("planIds", p);
                obj.put("startsAt", startsAt);
                if (expiresAt != null && expiresAt > 0L) {
                    obj.put("expiresAt", expiresAt.longValue());
                } else {
                    obj.put("expiresAt", JSONObject.NULL);
                }
                if (maxUses != null && maxUses > 0) {
                    obj.put("maxUses", maxUses.intValue());
                } else {
                    obj.put("maxUses", JSONObject.NULL);
                }
                obj.put("perUserLimit", perUserLimit);
                obj.put("isActive", isActive);
            } catch (Exception ignored) {
            }
            return obj;
        }

        public static AdminCouponItem fromJson(@Nullable JSONObject o) {
            if (o == null) return null;
            List<String> pIds = new ArrayList<>();
            JSONArray pArr = o.optJSONArray("planIds");
            if (pArr != null) {
                for (int i = 0; i < pArr.length(); i++) {
                    String s = pArr.optString(i, "").trim();
                    if (!s.isEmpty()) pIds.add(s);
                }
            }
            Long maxDisc = o.isNull("maxDiscountPaise") ? null : o.optLong("maxDiscountPaise", 0L);
            if (maxDisc != null && maxDisc <= 0L) maxDisc = null;
            Long expAt = o.isNull("expiresAt") ? null : o.optLong("expiresAt", 0L);
            if (expAt != null && expAt <= 0L) expAt = null;
            Integer maxU = o.isNull("maxUses") ? null : o.optInt("maxUses", 0);
            if (maxU != null && maxU <= 0) maxU = null;
            return new AdminCouponItem(
                    o.optString("id", ""),
                    o.optString("code", ""),
                    o.optString("description", ""),
                    o.optString("discountType", "PERCENT"),
                    o.optLong("discountValue", 0L),
                    maxDisc,
                    o.optLong("minOrderPaise", 0L),
                    pIds,
                    o.optLong("startsAt", 0L),
                    expAt,
                    maxU,
                    o.optInt("perUserLimit", 1),
                    o.optInt("usedCount", 0),
                    o.optInt("reservedCount", 0),
                    o.optBoolean("isActive", true),
                    o.optBoolean("isArchived", false)
            );
        }

        public static List<AdminCouponItem> parseList(@Nullable JSONArray arr) {
            List<AdminCouponItem> out = new ArrayList<>();
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                AdminCouponItem item = fromJson(arr.optJSONObject(i));
                if (item != null) out.add(item);
            }
            return out;
        }
    }

    public static final class EnrichedSubscriberItem {
        public final EveAdminModels.PremiumUserItem base;
        public final String maskedPhone;
        public final boolean hasPhone;
        public final String eveId;
        public final String publicId;
        public final String username;
        public final String photoUrl;
        public final String scopeType;
        public final String scopeExamId;
        public final List<GrantSummaryItem> grants;

        public EnrichedSubscriberItem(
                EveAdminModels.PremiumUserItem base,
                String maskedPhone,
                boolean hasPhone,
                String eveId,
                String publicId,
                String username,
                String photoUrl,
                String scopeType,
                String scopeExamId,
                List<GrantSummaryItem> grants) {
            this.base = base;
            this.maskedPhone = maskedPhone != null ? maskedPhone : "";
            this.hasPhone = hasPhone;
            this.eveId = eveId != null ? eveId : "";
            this.publicId = publicId != null ? publicId : "";
            this.username = username != null ? username : "";
            this.photoUrl = photoUrl != null ? photoUrl : "";
            this.scopeType = scopeType != null ? scopeType : "GLOBAL";
            this.scopeExamId = scopeExamId != null ? scopeExamId : "";
            this.grants = grants != null ? grants : Collections.emptyList();
        }

        public String bestIdentityLabel() {
            if (!maskedPhone.isEmpty()) return maskedPhone;
            if (!eveId.isEmpty()) return eveId;
            if (!username.isEmpty()) return "@" + username;
            if (!base.email.isEmpty()) return base.email;
            return base.userId;
        }

        public String grantBadgesSummary() {
            int g = 0;
            int e = 0;
            for (GrantSummaryItem item : grants) {
                if ("ACTIVE".equalsIgnoreCase(item.effectiveStatus)) {
                    if ("EXAM".equalsIgnoreCase(item.scopeType)) e++;
                    else g++;
                }
            }
            if (g == 0 && e == 0) {
                return "EXAM".equalsIgnoreCase(scopeType) ? "Exam" : "Global";
            }
            StringBuilder sb = new StringBuilder();
            if (g > 0) sb.append(g > 1 ? g + " Global" : "Global");
            if (e > 0) {
                if (sb.length() > 0) sb.append(" • ");
                sb.append(e > 1 ? e + " Exam" : "Exam");
            }
            return sb.toString();
        }
    }

    public static final class PaginatedSubscribersResult {
        public final List<EnrichedSubscriberItem> items;
        @Nullable public final String nextCursor;
        public final boolean hasMore;

        public PaginatedSubscribersResult(List<EnrichedSubscriberItem> items, @Nullable String nextCursor, boolean hasMore) {
            this.items = items != null ? items : Collections.emptyList();
            this.nextCursor = nextCursor != null && !nextCursor.isEmpty() ? nextCursor : null;
            this.hasMore = hasMore;
        }
    }

    public static final class EnrichedOrderItem {
        public final EveAdminModels.PaymentTransactionItem base;
        public final String userId;
        public final String displayName;
        public final String maskedPhone;
        public final boolean hasPhone;
        public final String publicId;
        public final String eveId;
        public final String username;
        public final String photoUrl;
        public final String planId;
        public final long amountPaise;
        public final long originalAmountPaise;
        public final long discountPaise;
        public final String couponCode;
        public final String googlePlayProductId;
        public final boolean isTest;

        public EnrichedOrderItem(
                EveAdminModels.PaymentTransactionItem base,
                String userId,
                String displayName,
                String maskedPhone,
                boolean hasPhone,
                String publicId,
                String eveId,
                String username,
                String photoUrl,
                String planId,
                long amountPaise,
                long originalAmountPaise,
                long discountPaise,
                String couponCode,
                String googlePlayProductId,
                boolean isTest) {
            this.base = base;
            this.userId = userId != null ? userId : "";
            this.displayName = displayName != null && !displayName.isEmpty() ? displayName : "Student";
            this.maskedPhone = maskedPhone != null ? maskedPhone : "";
            this.hasPhone = hasPhone;
            this.publicId = publicId != null ? publicId : "";
            this.eveId = eveId != null ? eveId : "";
            this.username = username != null ? username : "";
            this.photoUrl = photoUrl != null ? photoUrl : "";
            this.planId = planId != null ? planId : "";
            this.amountPaise = amountPaise;
            this.originalAmountPaise = originalAmountPaise;
            this.discountPaise = discountPaise;
            this.couponCode = couponCode != null ? couponCode : "";
            this.googlePlayProductId = googlePlayProductId != null ? googlePlayProductId : "";
            this.isTest = isTest;
        }

        public String studentDisplayTitle() {
            if (!displayName.isEmpty() && !"Student".equals(displayName)) return displayName;
            if (!maskedPhone.isEmpty()) return maskedPhone;
            if (!eveId.isEmpty()) return eveId;
            if (!base.userEmail.isEmpty()) return base.userEmail;
            return "Student";
        }

        public String studentIdentitySubtitle() {
            if (!maskedPhone.isEmpty()) return maskedPhone;
            if (!eveId.isEmpty()) return eveId;
            if (!username.isEmpty()) return "@" + username;
            if (!base.userEmail.isEmpty()) return base.userEmail;
            return userId;
        }
    }

    public static final class PaginatedTransactionsResult {
        public final List<EnrichedOrderItem> items;
        public final EveAdminModels.TransactionReconciliation reconciliation;
        @Nullable public final String nextCursor;
        public final boolean hasMore;

        public PaginatedTransactionsResult(
                List<EnrichedOrderItem> items,
                EveAdminModels.TransactionReconciliation reconciliation,
                @Nullable String nextCursor,
                boolean hasMore) {
            this.items = items != null ? items : Collections.emptyList();
            this.reconciliation = reconciliation != null
                    ? reconciliation
                    : new EveAdminModels.TransactionReconciliation(0, 0, 0, 0, 0, 0);
            this.nextCursor = nextCursor != null && !nextCursor.isEmpty() ? nextCursor : null;
            this.hasMore = hasMore;
        }
    }

    public static final class OrderEventItem {
        public final String id;
        public final String provider;
        public final String eventType;
        public final String statusFrom;
        public final String statusTo;
        public final long createdAt;
        public final String payloadSummary;

        public OrderEventItem(String id, String provider, String eventType, String statusFrom, String statusTo, long createdAt, String payloadSummary) {
            this.id = id != null ? id : "";
            this.provider = provider != null ? provider : "";
            this.eventType = eventType != null ? eventType : "";
            this.statusFrom = statusFrom != null ? statusFrom : "";
            this.statusTo = statusTo != null ? statusTo : "";
            this.createdAt = Math.max(0L, createdAt);
            this.payloadSummary = payloadSummary != null ? payloadSummary : "";
        }
    }

    public static final class OrderEventsResult {
        public final String orderId;
        @Nullable public final GrantSummaryItem grant;
        public final String couponCode;
        public final String couponStatus;
        public final List<OrderEventItem> events;

        public OrderEventsResult(String orderId, @Nullable GrantSummaryItem grant, String couponCode, String couponStatus, List<OrderEventItem> events) {
            this.orderId = orderId != null ? orderId : "";
            this.grant = grant;
            this.couponCode = couponCode != null ? couponCode : "";
            this.couponStatus = couponStatus != null ? couponStatus : "";
            this.events = events != null ? events : Collections.emptyList();
        }

        public static OrderEventsResult fromJson(@Nullable JSONObject d) {
            if (d == null) {
                return new OrderEventsResult("", null, "", "", Collections.emptyList());
            }
            GrantSummaryItem grant = GrantSummaryItem.fromJson(d.optJSONObject("grant"));
            JSONObject couponObj = d.optJSONObject("couponRedemption");
            String cCode = couponObj != null ? couponObj.optString("couponCode", "") : "";
            String cStatus = couponObj != null ? couponObj.optString("status", "") : "";
            List<OrderEventItem> events = new ArrayList<>();
            JSONArray eArr = d.optJSONArray("events");
            if (eArr != null) {
                for (int i = 0; i < eArr.length(); i++) {
                    JSONObject ev = eArr.optJSONObject(i);
                    if (ev == null) continue;
                    JSONObject payload = ev.optJSONObject("payload");
                    String reason = payload != null ? payload.optString("reason", "") : "";
                    events.add(new OrderEventItem(
                            ev.optString("id", ""),
                            ev.optString("provider", ""),
                            ev.optString("eventType", ""),
                            ev.optString("statusFrom", ""),
                            ev.optString("statusTo", ""),
                            ev.optLong("createdAt", 0L),
                            reason
                    ));
                }
            }
            return new OrderEventsResult(d.optString("orderId", ""), grant, cCode, cStatus, events);
        }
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
            out.add(parseSingleTransaction(o));
        }
        return out;
    }

    private static EveAdminModels.PaymentTransactionItem parseSingleTransaction(JSONObject o) {
        return new EveAdminModels.PaymentTransactionItem(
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
        );
    }

    public static List<EnrichedOrderItem> parseEnrichedOrderList(@Nullable JSONArray arr) {
        List<EnrichedOrderItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            EveAdminModels.PaymentTransactionItem base = parseSingleTransaction(o);
            out.add(new EnrichedOrderItem(
                    base,
                    EveAdminSystemModels.clean(o, "userId", ""),
                    EveAdminSystemModels.clean(o, "displayName", "Student"),
                    EveAdminSystemModels.clean(o, "maskedPhone", ""),
                    o.optBoolean("hasPhone", false),
                    EveAdminSystemModels.clean(o, "publicId", ""),
                    EveAdminSystemModels.clean(o, "eveId", ""),
                    EveAdminSystemModels.clean(o, "username", ""),
                    EveAdminSystemModels.clean(o, "photoUrl", ""),
                    EveAdminSystemModels.clean(o, "planId", ""),
                    o.optLong("amountPaise", o.optLong("amount", 0L) * 100L),
                    o.optLong("originalAmountPaise", o.optLong("amountPaise", o.optLong("amount", 0L) * 100L)),
                    o.optLong("discountPaise", 0L),
                    EveAdminSystemModels.clean(o, "couponCode", ""),
                    EveAdminSystemModels.clean(o, "googlePlayProductId", ""),
                    o.optBoolean("isTest", false)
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
            out.add(parseSinglePremiumUser(o));
        }
        return out;
    }

    private static EveAdminModels.PremiumUserItem parseSinglePremiumUser(JSONObject o) {
        String status = EveAdminSystemModels.clean(o, "status", "");
        boolean active = !status.isEmpty()
                ? "ACTIVE".equalsIgnoreCase(status)
                : o.optBoolean("isPremium", o.optBoolean("active", false));
        return new EveAdminModels.PremiumUserItem(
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
        );
    }

    public static List<EnrichedSubscriberItem> parseEnrichedSubscriberList(@Nullable JSONArray arr) {
        List<EnrichedSubscriberItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            out.add(new EnrichedSubscriberItem(
                    parseSinglePremiumUser(o),
                    EveAdminSystemModels.clean(o, "maskedPhone", ""),
                    o.optBoolean("hasPhone", false),
                    EveAdminSystemModels.clean(o, "eveId", ""),
                    EveAdminSystemModels.clean(o, "publicId", ""),
                    EveAdminSystemModels.clean(o, "username", ""),
                    EveAdminSystemModels.clean(o, "photoUrl", ""),
                    EveAdminSystemModels.clean(o, "scopeType", "GLOBAL"),
                    EveAdminSystemModels.clean(o, "scopeExamId", ""),
                    GrantSummaryItem.parseList(o.optJSONArray("grants"))
            ));
        }
        return out;
    }
}
