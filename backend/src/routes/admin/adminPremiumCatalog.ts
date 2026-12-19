// ============================================================================
// Admin Premium Catalog Routes: Multi-Tier Plans, Coupons & Global Gates CRUD
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import {
  COUPON_CODE_REGEX,
  normalizeCouponCode,
  toCouponApiView,
} from "../../services/premiumCoupons";
import { getPremiumGates, toPremiumGatesView } from "../../services/premiumGates";
import { PremiumCouponRow, PremiumGatesRow, PremiumPlanRow } from "../../types";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { purgeEdgeCache } from "../../util/edgeCache";
import { AdminAppEnv, adminError } from "./common";

const SLUG_REGEX = /^[a-z0-9][a-z0-9_-]{1,63}$/;
const PLAY_ID_REGEX = /^[a-zA-Z0-9._-]{0,128}$/;

const BLOCKED_TEXT_PATTERNS = [
  /\blorem\s+ipsum\b/i,
  /\basdf+\b/i,
  /\bqwerty+\b/i,
  /\bplaceholder\b/i,
  /\bsample\s+description\b/i,
  /\bdummy\b/i,
  /\btest123\b/i,
  /\b(fuck|shit|bitch|asshole|bastard)\b/i,
];

function containsBlockedText(value: string): boolean {
  const normalized = value.trim();
  if (!normalized) return false;
  return BLOCKED_TEXT_PATTERNS.some((re) => re.test(normalized));
}

function parseJsonArrayStrings(raw: string | undefined | null): string[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed.map((x) => String(x || "")) : [];
  } catch {
    return [];
  }
}

export function toPlanApiView(row: PremiumPlanRow) {
  const pricePaise = Number(row.price_paise || Number(row.price_inr || 0) * 100);
  const compareAt =
    row.compare_at_price_paise === null || row.compare_at_price_paise === undefined
      ? null
      : Number(row.compare_at_price_paise);
  const discountPct =
    compareAt !== null && compareAt > pricePaise && compareAt > 0
      ? Math.round(((compareAt - pricePaise) * 100) / compareAt)
      : 0;
  return {
    id: row.id,
    slug: row.slug,
    name: row.name,
    description: row.description || "",
    pricePaise,
    compareAtPricePaise: compareAt,
    priceInr: Number(row.price_inr || Math.round(pricePaise / 100)),
    discountPct,
    currency: row.currency || "INR",
    durationDays: Number(row.duration_days || 30),
    isLifetime: Boolean(row.is_lifetime),
    validUntil: row.valid_until === null || row.valid_until === undefined ? null : Number(row.valid_until),
    scopeType: String(row.scope_type || "GLOBAL").toUpperCase() === "EXAM" ? "EXAM" : "GLOBAL",
    scopeExamId: row.scope_exam_id || "",
    googlePlayProductId: row.google_play_product_id || "",
    googlePlayBasePlanId: row.google_play_base_plan_id || "",
    badgeText: row.badge_text || "",
    benefits: parseJsonArrayStrings(row.benefits_json),
    sortOrder: Number(row.sort_order || 0),
    isActive: Boolean(row.is_active),
    isArchived: Boolean(row.is_archived),
    createdAt: Number(row.created_at || 0),
    updatedAt: Number(row.updated_at || 0),
  };
}

interface NormalizedPlanInput {
  slug: string;
  name: string;
  description: string;
  pricePaise: number;
  compareAtPricePaise: number | null;
  priceInr: number;
  currency: string;
  durationDays: number;
  isLifetime: number;
  validUntil: number | null;
  scopeType: "GLOBAL" | "EXAM";
  scopeExamId: string;
  googlePlayProductId: string;
  googlePlayBasePlanId: string;
  badgeText: string;
  benefitsJson: string;
  sortOrder: number;
  isActive: number;
}

function validatePlanPayload(
  body: Record<string, unknown>,
  existing?: PremiumPlanRow
): { ok: true; data: NormalizedPlanInput } | { ok: false; code: string; error: string } {
  const rawSlug =
    body.slug !== undefined
      ? String(body.slug || "").trim().toLowerCase()
      : existing?.slug || "";
  if (!SLUG_REGEX.test(rawSlug)) {
    return {
      ok: false,
      code: "INVALID_PLAN_SLUG",
      error: "slug must be 2-64 lowercase letters, numbers, hyphens, or underscores",
    };
  }

  const name =
    body.name !== undefined ? String(body.name || "").trim() : existing?.name || "";
  if (!name || name.length > 100) {
    return { ok: false, code: "INVALID_PLAN_NAME", error: "Plan name is required (max 100 chars)" };
  }

  const description =
    body.description !== undefined
      ? String(body.description || "").trim()
      : existing?.description || "";
  if (description.length > 500) {
    return { ok: false, code: "INVALID_PLAN_DESCRIPTION", error: "Description cannot exceed 500 chars" };
  }

  let pricePaise: number;
  if (body.pricePaise !== undefined) {
    pricePaise = Number(body.pricePaise);
  } else if (body.priceInr !== undefined) {
    pricePaise = Math.round(Number(body.priceInr) * 100);
  } else if (existing) {
    pricePaise = Number(existing.price_paise || existing.price_inr * 100);
  } else {
    pricePaise = NaN;
  }
  if (!Number.isSafeInteger(pricePaise) || pricePaise < 100 || pricePaise > 100_000_000) {
    return {
      ok: false,
      code: "INVALID_PLAN_PRICE",
      error: "pricePaise must be an integer >= 100 (at least ₹1)",
    };
  }

  let compareAtPricePaise: number | null =
    existing?.compare_at_price_paise === undefined ? null : existing.compare_at_price_paise;
  if (body.compareAtPricePaise !== undefined) {
    if (body.compareAtPricePaise === null || body.compareAtPricePaise === "") {
      compareAtPricePaise = null;
    } else {
      const parsedCompare = Number(body.compareAtPricePaise);
      if (!Number.isSafeInteger(parsedCompare) || parsedCompare <= pricePaise || parsedCompare > 100_000_000) {
        return {
          ok: false,
          code: "INVALID_COMPARE_AT_PRICE",
          error: "compareAtPricePaise must be strictly greater than pricePaise",
        };
      }
      compareAtPricePaise = parsedCompare;
    }
  } else if (compareAtPricePaise !== null && compareAtPricePaise <= pricePaise) {
    compareAtPricePaise = null;
  }

  const currency =
    body.currency !== undefined
      ? String(body.currency || "INR").trim().toUpperCase()
      : existing?.currency || "INR";
  if (currency !== "INR") {
    return { ok: false, code: "INVALID_CURRENCY", error: "Only INR currency is supported" };
  }

  const isLifetime =
    body.isLifetime !== undefined
      ? body.isLifetime === true ? 1 : 0
      : Number(existing?.is_lifetime || 0);

  let validUntil: number | null =
    existing?.valid_until === undefined ? null : existing.valid_until;
  if (body.validUntil !== undefined) {
    if (body.validUntil === null || body.validUntil === "" || body.validUntil === 0) {
      validUntil = null;
    } else {
      const parsedValidUntil = Number(body.validUntil);
      if (!Number.isSafeInteger(parsedValidUntil) || parsedValidUntil <= 0) {
        return {
          ok: false,
          code: "INVALID_VALID_UNTIL",
          error: "validUntil must be a positive epoch millisecond timestamp or null",
        };
      }
      validUntil = parsedValidUntil;
    }
  }

  let durationDays =
    body.durationDays !== undefined
      ? Number(body.durationDays)
      : existing
      ? Number(existing.duration_days || 30)
      : 30;
  if (isLifetime === 1) {
    durationDays = 0;
  } else if (validUntil === null) {
    if (!Number.isSafeInteger(durationDays) || durationDays < 1 || durationDays > 3650) {
      return {
        ok: false,
        code: "INVALID_DURATION",
        error: "durationDays must be an integer between 1 and 3650 when not lifetime and validUntil is unset",
      };
    }
  } else if (!Number.isSafeInteger(durationDays) || durationDays < 0 || durationDays > 3650) {
    return {
      ok: false,
      code: "INVALID_DURATION",
      error: "durationDays must be an integer between 0 and 3650",
    };
  }

  const rawScope =
    body.scopeType !== undefined
      ? String(body.scopeType || "GLOBAL").trim().toUpperCase()
      : existing?.scope_type || "GLOBAL";
  if (rawScope !== "GLOBAL" && rawScope !== "EXAM") {
    return { ok: false, code: "INVALID_SCOPE_TYPE", error: "scopeType must be GLOBAL or EXAM" };
  }
  const scopeType: "GLOBAL" | "EXAM" = rawScope;

  const scopeExamId =
    scopeType === "EXAM"
      ? String(body.scopeExamId !== undefined ? body.scopeExamId : existing?.scope_exam_id || "").trim()
      : "";
  if (scopeType === "EXAM" && !scopeExamId) {
    return { ok: false, code: "EXAM_ID_REQUIRED", error: "scopeExamId is required for EXAM-scoped plans" };
  }

  const googlePlayProductId =
    body.googlePlayProductId !== undefined
      ? String(body.googlePlayProductId || "").trim()
      : existing?.google_play_product_id || "";
  const googlePlayBasePlanId =
    body.googlePlayBasePlanId !== undefined
      ? String(body.googlePlayBasePlanId || "").trim()
      : existing?.google_play_base_plan_id || "";
  if (!PLAY_ID_REGEX.test(googlePlayProductId) || !PLAY_ID_REGEX.test(googlePlayBasePlanId)) {
    return {
      ok: false,
      code: "INVALID_PLAY_SKU",
      error: "Google Play product/base plan IDs may contain only letters, numbers, '.', '_', and '-'",
    };
  }

  const badgeText =
    body.badgeText !== undefined
      ? String(body.badgeText || "").trim()
      : existing?.badge_text || "";
  if (badgeText.length > 40) {
    return { ok: false, code: "INVALID_BADGE_TEXT", error: "badgeText cannot exceed 40 chars" };
  }

  let benefitsArr = existing ? parseJsonArrayStrings(existing.benefits_json) : [];
  if (body.benefits !== undefined) {
    if (
      !Array.isArray(body.benefits) ||
      body.benefits.length > 20 ||
      !body.benefits.every((item) => typeof item === "string" && item.trim().length > 0 && item.trim().length <= 160)
    ) {
      return {
        ok: false,
        code: "INVALID_BENEFITS",
        error: "benefits must be an array of up to 20 non-empty strings (max 160 chars each)",
      };
    }
    benefitsArr = body.benefits.map((item) => item.trim());
  }

  const sortOrder =
    body.sortOrder !== undefined
      ? Number(body.sortOrder)
      : existing
      ? Number(existing.sort_order || 0)
      : 0;
  if (!Number.isSafeInteger(sortOrder) || sortOrder < -10000 || sortOrder > 10000) {
    return { ok: false, code: "INVALID_SORT_ORDER", error: "sortOrder must be an integer between -10000 and 10000" };
  }

  const isActive =
    body.isActive !== undefined
      ? body.isActive === true ? 1 : 0
      : existing
      ? Number(existing.is_active ?? 1)
      : 1;

  const textFields = [name, description, badgeText, ...benefitsArr];
  if (textFields.some(containsBlockedText)) {
    return {
      ok: false,
      code: "BLOCKED_PLACEHOLDER_TEXT",
      error: "Remove placeholder, dummy, or inappropriate words before saving",
    };
  }

  return {
    ok: true,
    data: {
      slug: rawSlug,
      name,
      description,
      pricePaise,
      compareAtPricePaise,
      priceInr: Math.round(pricePaise / 100),
      currency,
      durationDays,
      isLifetime,
      validUntil,
      scopeType,
      scopeExamId,
      googlePlayProductId,
      googlePlayBasePlanId,
      badgeText,
      benefitsJson: JSON.stringify(benefitsArr),
      sortOrder,
      isActive,
    },
  };
}

export function registerAdminPremiumCatalogRoutes(router: Hono<AdminAppEnv>) {
  // --------------------------------------------------------------------------
  // PLANS CRUD
  // --------------------------------------------------------------------------

  // GET /api/admin/premium/plans?includeArchived=1
  router.get("/premium/plans", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const includeArchived =
      c.req.query("includeArchived") === "1" ||
      String(c.req.query("includeArchived") || "").toLowerCase() === "true";

    const sql = includeArchived
      ? "SELECT * FROM premium_plans ORDER BY is_archived ASC, sort_order ASC, created_at ASC"
      : "SELECT * FROM premium_plans WHERE COALESCE(is_archived, 0) = 0 ORDER BY sort_order ASC, created_at ASC";
    const { results } = await db.prepare(sql).all<PremiumPlanRow>();
    return c.json({
      success: true,
      data: (results || []).map(toPlanApiView),
    });
  });

  // PUT /api/admin/premium/plans/reorder (registered before :id)
  router.put("/premium/plans/reorder", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    const rawIds = body && Array.isArray(body.planIds) ? body.planIds : body && Array.isArray(body.ids) ? body.ids : null;
    if (
      !rawIds ||
      rawIds.length === 0 ||
      rawIds.length > 100 ||
      !rawIds.every((id) => typeof id === "string" && id.trim().length > 0 && id.trim().length <= 128)
    ) {
      return adminError(c, 400, "INVALID_PLAN_IDS", "Provide a non-empty array of valid planIds");
    }

    const ids = Array.from(new Set(rawIds.map((id) => String(id).trim())));
    const now = Date.now();
    const stmts: D1PreparedStatement[] = ids.map((id, idx) =>
      db
        .prepare("UPDATE premium_plans SET sort_order = ?, updated_at = ? WHERE id = ?")
        .bind(idx, now, id)
    );
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "PREMIUM_PLANS_REORDERED",
      description: `Reordered ${ids.length} premium plans`,
      targetType: "premium_plans",
      targetId: "reorder",
      metadata: { planIds: ids },
    });
    stmts.push(auditStmt);
    await runBatch(db, stmts);
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
    return c.json({ success: true, data: { planIds: ids } });
  });

  // POST /api/admin/premium/plans
  router.post("/premium/plans", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_REQUEST", "JSON object body is required");
    }

    const validated = validatePlanPayload(body);
    if (!validated.ok) {
      return adminError(c, 400, validated.code, validated.error);
    }
    const data = validated.data;

    if (data.scopeType === "EXAM") {
      const examRow = await db
        .prepare("SELECT id FROM exams WHERE id = ? LIMIT 1")
        .bind(data.scopeExamId)
        .first<{ id: string }>()
        .catch(() => null);
      if (!examRow) {
        return adminError(c, 404, "EXAM_NOT_FOUND", `Exam '${data.scopeExamId}' not found`);
      }
    }

    const dupSlug = await db
      .prepare("SELECT id FROM premium_plans WHERE slug = ? LIMIT 1")
      .bind(data.slug)
      .first<{ id: string }>()
      .catch(() => null);
    if (dupSlug) {
      return adminError(c, 409, "DUPLICATE_PLAN_SLUG", `A plan with slug '${data.slug}' already exists`);
    }

    const now = Date.now();
    const id =
      typeof body.id === "string" && SLUG_REGEX.test(body.id.trim().toLowerCase())
        ? body.id.trim().toLowerCase()
        : `plan_${crypto.randomUUID().slice(0, 12)}`;

    const insertStmt = db
      .prepare(
        `INSERT INTO premium_plans (
           id, slug, name, description, price_paise, compare_at_price_paise, price_inr, currency,
           duration_days, is_lifetime, valid_until, scope_type, scope_exam_id,
           google_play_product_id, google_play_base_plan_id, badge_text, benefits_json,
           sort_order, is_active, is_archived, created_at, updated_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)`
      )
      .bind(
        id,
        data.slug,
        data.name,
        data.description,
        data.pricePaise,
        data.compareAtPricePaise,
        data.priceInr,
        data.currency,
        data.durationDays,
        data.isLifetime,
        data.validUntil,
        data.scopeType,
        data.scopeExamId,
        data.googlePlayProductId,
        data.googlePlayBasePlanId,
        data.badgeText,
        data.benefitsJson,
        data.sortOrder,
        data.isActive,
        now,
        now
      );

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "PREMIUM_PLAN_CREATED",
      description: `Created premium plan '${data.name}' (₹${data.priceInr}, ${data.scopeType}${data.scopeExamId ? `:${data.scopeExamId}` : ""})`,
      targetType: "premium_plan",
      targetId: id,
      metadata: {
        slug: data.slug,
        pricePaise: data.pricePaise,
        scopeType: data.scopeType,
        scopeExamId: data.scopeExamId,
        googlePlayProductId: data.googlePlayProductId,
      },
    });

    try {
      await runBatch(db, [insertStmt, auditStmt]);
    } catch (err: any) {
      if (String(err?.message || "").toLowerCase().includes("unique")) {
        return adminError(c, 409, "DUPLICATE_PLAN", "Plan ID or slug already exists");
      }
      throw err;
    }

    const created = await db.prepare("SELECT * FROM premium_plans WHERE id = ?").bind(id).first<PremiumPlanRow>();
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
    return c.json({ success: true, data: created ? toPlanApiView(created) : { id } }, 201);
  });

  // PUT /api/admin/premium/plans/:id
  router.put("/premium/plans/:id", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const id = (c.req.param("id") || "").trim();
    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_REQUEST", "JSON object body is required");
    }

    const existing = await db
      .prepare("SELECT * FROM premium_plans WHERE id = ? LIMIT 1")
      .bind(id)
      .first<PremiumPlanRow>();
    if (!existing) {
      return adminError(c, 404, "PLAN_NOT_FOUND", `Plan '${id}' not found`);
    }

    const validated = validatePlanPayload(body, existing);
    if (!validated.ok) {
      return adminError(c, 400, validated.code, validated.error);
    }
    const data = validated.data;

    if (data.scopeType === "EXAM") {
      const examRow = await db
        .prepare("SELECT id FROM exams WHERE id = ? LIMIT 1")
        .bind(data.scopeExamId)
        .first<{ id: string }>()
        .catch(() => null);
      if (!examRow) {
        return adminError(c, 404, "EXAM_NOT_FOUND", `Exam '${data.scopeExamId}' not found`);
      }
    }

    if (data.slug !== existing.slug) {
      const dupSlug = await db
        .prepare("SELECT id FROM premium_plans WHERE slug = ? AND id != ? LIMIT 1")
        .bind(data.slug, id)
        .first<{ id: string }>()
        .catch(() => null);
      if (dupSlug) {
        return adminError(c, 409, "DUPLICATE_PLAN_SLUG", `A plan with slug '${data.slug}' already exists`);
      }
    }

    const now = Date.now();
    const updateStmt = db
      .prepare(
        `UPDATE premium_plans
         SET slug = ?, name = ?, description = ?, price_paise = ?, compare_at_price_paise = ?,
             price_inr = ?, currency = ?, duration_days = ?, is_lifetime = ?, valid_until = ?,
             scope_type = ?, scope_exam_id = ?, google_play_product_id = ?, google_play_base_plan_id = ?,
             badge_text = ?, benefits_json = ?, sort_order = ?, is_active = ?, updated_at = ?
         WHERE id = ?`
      )
      .bind(
        data.slug,
        data.name,
        data.description,
        data.pricePaise,
        data.compareAtPricePaise,
        data.priceInr,
        data.currency,
        data.durationDays,
        data.isLifetime,
        data.validUntil,
        data.scopeType,
        data.scopeExamId,
        data.googlePlayProductId,
        data.googlePlayBasePlanId,
        data.badgeText,
        data.benefitsJson,
        data.sortOrder,
        data.isActive,
        now,
        id
      );

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "PREMIUM_PLAN_UPDATED",
      description: `Updated premium plan '${data.name}' (${id})`,
      targetType: "premium_plan",
      targetId: id,
      metadata: {
        slug: data.slug,
        pricePaise: data.pricePaise,
        isActive: Boolean(data.isActive),
        scopeType: data.scopeType,
        scopeExamId: data.scopeExamId,
      },
    });

    await runBatch(db, [updateStmt, auditStmt]);
    const updated = await db.prepare("SELECT * FROM premium_plans WHERE id = ?").bind(id).first<PremiumPlanRow>();
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
    return c.json({ success: true, data: updated ? toPlanApiView(updated) : { id } });
  });

  // POST /api/admin/premium/plans/:id/archive (soft archive; supports { archived: false } to restore)
  router.post("/premium/plans/:id/archive", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const id = (c.req.param("id") || "").trim();
    const body = (await c.req.json().catch(() => ({}))) as Record<string, unknown>;
    const archived = body?.archived === false ? 0 : 1;

    const existing = await db
      .prepare("SELECT * FROM premium_plans WHERE id = ? LIMIT 1")
      .bind(id)
      .first<PremiumPlanRow>();
    if (!existing) {
      return adminError(c, 404, "PLAN_NOT_FOUND", `Plan '${id}' not found`);
    }

    const now = Date.now();
    const archiveStmt = db
      .prepare(
        `UPDATE premium_plans
         SET is_archived = ?, is_active = CASE WHEN ? = 1 THEN 0 ELSE is_active END, updated_at = ?
         WHERE id = ?`
      )
      .bind(archived, archived, now, id);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: archived ? "PREMIUM_PLAN_ARCHIVED" : "PREMIUM_PLAN_RESTORED",
      description: `${archived ? "Archived" : "Restored"} premium plan '${existing.name}' (${id})`,
      targetType: "premium_plan",
      targetId: id,
    });

    await runBatch(db, [archiveStmt, auditStmt]);
    const updated = await db.prepare("SELECT * FROM premium_plans WHERE id = ?").bind(id).first<PremiumPlanRow>();
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
    return c.json({ success: true, data: updated ? toPlanApiView(updated) : { id, isArchived: Boolean(archived) } });
  });

  // --------------------------------------------------------------------------
  // COUPONS CRUD
  // --------------------------------------------------------------------------

  // GET /api/admin/premium/coupons?includeArchived=1
  router.get("/premium/coupons", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const now = Date.now();
    const includeArchived =
      c.req.query("includeArchived") === "1" ||
      String(c.req.query("includeArchived") || "").toLowerCase() === "true";

    const sql = includeArchived
      ? "SELECT * FROM premium_coupons ORDER BY is_archived ASC, created_at DESC"
      : "SELECT * FROM premium_coupons WHERE COALESCE(is_archived, 0) = 0 ORDER BY created_at DESC";

    const [{ results: coupons }, { results: ledgerStats }] = await Promise.all([
      db.prepare(sql).all<PremiumCouponRow>(),
      db
        .prepare(
          `SELECT coupon_id,
                  COALESCE(SUM(CASE WHEN status = 'REDEEMED' THEN 1 ELSE 0 END), 0) AS redeemed_cnt,
                  COALESCE(SUM(CASE WHEN status = 'RESERVED' AND expires_at > ? THEN 1 ELSE 0 END), 0) AS reserved_cnt
           FROM premium_coupon_redemptions
           GROUP BY coupon_id`
        )
        .bind(now)
        .all<{ coupon_id: string; redeemed_cnt: number; reserved_cnt: number }>()
        .catch(() => ({ results: [] as { coupon_id: string; redeemed_cnt: number; reserved_cnt: number }[] })),
    ]);

    const statsMap = new Map<string, { redeemed: number; reserved: number }>();
    for (const s of ledgerStats || []) {
      statsMap.set(s.coupon_id, {
        redeemed: Number(s.redeemed_cnt || 0),
        reserved: Number(s.reserved_cnt || 0),
      });
    }

    return c.json({
      success: true,
      data: (coupons || []).map((row) => {
        const st = statsMap.get(row.id);
        return toCouponApiView(row, st ? Math.max(st.redeemed, Number(row.used_count || 0)) : row.used_count, st?.reserved || 0);
      }),
    });
  });

  function validateCouponPayload(body: Record<string, unknown>, existing?: PremiumCouponRow) {
    const code =
      body.code !== undefined ? normalizeCouponCode(body.code) : existing?.code || "";
    if (!COUPON_CODE_REGEX.test(code)) {
      return {
        ok: false as const,
        code: "INVALID_COUPON_CODE",
        error: "Coupon code must be 3-32 uppercase alphanumeric characters (hyphens/underscores allowed)",
      };
    }

    const description =
      body.description !== undefined
        ? String(body.description || "").trim()
        : existing?.description || "";
    if (description.length > 240 || containsBlockedText(description)) {
      return {
        ok: false as const,
        code: "INVALID_COUPON_DESCRIPTION",
        error: "Description must be <= 240 chars and contain no placeholder/inappropriate text",
      };
    }

    const discountType =
      body.discountType !== undefined
        ? String(body.discountType || "").trim().toUpperCase()
        : existing?.discount_type || "PERCENT";
    if (discountType !== "PERCENT" && discountType !== "FLAT_PAISE") {
      return {
        ok: false as const,
        code: "INVALID_DISCOUNT_TYPE",
        error: "discountType must be PERCENT or FLAT_PAISE",
      };
    }

    const discountValue =
      body.discountValue !== undefined
        ? Number(body.discountValue)
        : existing
        ? Number(existing.discount_value)
        : NaN;
    if (!Number.isSafeInteger(discountValue) || discountValue <= 0) {
      return {
        ok: false as const,
        code: "INVALID_DISCOUNT_VALUE",
        error: "discountValue must be a positive integer",
      };
    }
    if (discountType === "PERCENT" && discountValue > 100) {
      return {
        ok: false as const,
        code: "INVALID_DISCOUNT_VALUE",
        error: "PERCENT discountValue must be between 1 and 100",
      };
    }

    let maxDiscountPaise: number | null =
      existing?.max_discount_paise === undefined ? null : existing.max_discount_paise;
    if (body.maxDiscountPaise !== undefined) {
      if (body.maxDiscountPaise === null || body.maxDiscountPaise === "") {
        maxDiscountPaise = null;
      } else {
        const parsed = Number(body.maxDiscountPaise);
        if (!Number.isSafeInteger(parsed) || parsed <= 0) {
          return {
            ok: false as const,
            code: "INVALID_MAX_DISCOUNT",
            error: "maxDiscountPaise must be a positive integer or null",
          };
        }
        maxDiscountPaise = parsed;
      }
    }

    const minOrderPaise =
      body.minOrderPaise !== undefined
        ? Number(body.minOrderPaise)
        : existing
        ? Number(existing.min_order_paise || 0)
        : 0;
    if (!Number.isSafeInteger(minOrderPaise) || minOrderPaise < 0) {
      return {
        ok: false as const,
        code: "INVALID_MIN_ORDER",
        error: "minOrderPaise must be a non-negative integer",
      };
    }

    let planIds: string[] = existing ? parseJsonArrayStrings(existing.plan_ids_json) : [];
    if (body.planIds !== undefined) {
      if (!Array.isArray(body.planIds) || body.planIds.length > 50) {
        return { ok: false as const, code: "INVALID_PLAN_IDS", error: "planIds must be an array of up to 50 IDs" };
      }
      planIds = Array.from(new Set(body.planIds.map((p) => String(p || "").trim()).filter(Boolean)));
    }

    const startsAt =
      body.startsAt !== undefined
        ? Number(body.startsAt || 0)
        : existing
        ? Number(existing.starts_at || 0)
        : 0;
    if (!Number.isSafeInteger(startsAt) || startsAt < 0) {
      return { ok: false as const, code: "INVALID_STARTS_AT", error: "startsAt must be a non-negative integer" };
    }

    let expiresAt: number | null = existing?.expires_at === undefined ? null : existing.expires_at;
    if (body.expiresAt !== undefined) {
      if (body.expiresAt === null || body.expiresAt === "" || body.expiresAt === 0) {
        expiresAt = null;
      } else {
        const parsed = Number(body.expiresAt);
        if (!Number.isSafeInteger(parsed) || parsed <= startsAt) {
          return {
            ok: false as const,
            code: "INVALID_EXPIRES_AT",
            error: "expiresAt must be greater than startsAt (or null)",
          };
        }
        expiresAt = parsed;
      }
    }

    let maxUses: number | null = existing?.max_uses === undefined ? null : existing.max_uses;
    if (body.maxUses !== undefined) {
      if (body.maxUses === null || body.maxUses === "") {
        maxUses = null;
      } else {
        const parsed = Number(body.maxUses);
        if (!Number.isSafeInteger(parsed) || parsed < 1) {
          return { ok: false as const, code: "INVALID_MAX_USES", error: "maxUses must be an integer >= 1 or null" };
        }
        maxUses = parsed;
      }
    }

    const perUserLimit =
      body.perUserLimit !== undefined
        ? Number(body.perUserLimit)
        : existing
        ? Number(existing.per_user_limit ?? 1)
        : 1;
    if (!Number.isSafeInteger(perUserLimit) || perUserLimit < 1 || perUserLimit > 1000) {
      return {
        ok: false as const,
        code: "INVALID_PER_USER_LIMIT",
        error: "perUserLimit must be an integer between 1 and 1000",
      };
    }

    const isActive =
      body.isActive !== undefined
        ? body.isActive === true ? 1 : 0
        : existing
        ? Number(existing.is_active ?? 1)
        : 1;

    return {
      ok: true as const,
      data: {
        code,
        description,
        discountType: discountType as "PERCENT" | "FLAT_PAISE",
        discountValue,
        maxDiscountPaise,
        minOrderPaise,
        planIdsJson: JSON.stringify(planIds),
        startsAt,
        expiresAt,
        maxUses,
        perUserLimit,
        isActive,
      },
    };
  }

  // POST /api/admin/premium/coupons
  router.post("/premium/coupons", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_REQUEST", "JSON object body is required");
    }

    const validated = validateCouponPayload(body);
    if (!validated.ok) {
      return adminError(c, 400, validated.code, validated.error);
    }
    const data = validated.data;

    const dup = await db
      .prepare("SELECT id FROM premium_coupons WHERE code = ? LIMIT 1")
      .bind(data.code)
      .first<{ id: string }>()
      .catch(() => null);
    if (dup) {
      return adminError(c, 409, "DUPLICATE_COUPON_CODE", `Coupon code '${data.code}' already exists`);
    }

    const id = `CPN_${crypto.randomUUID().slice(0, 12)}`;
    const now = Date.now();
    const insertStmt = db
      .prepare(
        `INSERT INTO premium_coupons (
           id, code, description, discount_type, discount_value, max_discount_paise,
           min_order_paise, plan_ids_json, starts_at, expires_at, max_uses, per_user_limit,
           used_count, is_active, is_archived, created_at, updated_at, created_by
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 0, ?, ?, ?)`
      )
      .bind(
        id,
        data.code,
        data.description,
        data.discountType,
        data.discountValue,
        data.maxDiscountPaise,
        data.minOrderPaise,
        data.planIdsJson,
        data.startsAt,
        data.expiresAt,
        data.maxUses,
        data.perUserLimit,
        data.isActive,
        now,
        now,
        user?.email || "admin"
      );

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "PREMIUM_COUPON_CREATED",
      description: `Created coupon '${data.code}' (${data.discountType}:${data.discountValue})`,
      targetType: "premium_coupon",
      targetId: id,
      metadata: {
        code: data.code,
        discountType: data.discountType,
        discountValue: data.discountValue,
        maxUses: data.maxUses,
        perUserLimit: data.perUserLimit,
      },
    });

    await runBatch(db, [insertStmt, auditStmt]);
    const created = await db.prepare("SELECT * FROM premium_coupons WHERE id = ?").bind(id).first<PremiumCouponRow>();
    return c.json({ success: true, data: created ? toCouponApiView(created, 0, 0) : { id, code: data.code } }, 201);
  });

  // PUT /api/admin/premium/coupons/:id
  router.put("/premium/coupons/:id", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const id = (c.req.param("id") || "").trim();
    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_REQUEST", "JSON object body is required");
    }

    const existing = await db
      .prepare("SELECT * FROM premium_coupons WHERE id = ? LIMIT 1")
      .bind(id)
      .first<PremiumCouponRow>();
    if (!existing) {
      return adminError(c, 404, "COUPON_NOT_FOUND", `Coupon '${id}' not found`);
    }

    const validated = validateCouponPayload(body, existing);
    if (!validated.ok) {
      return adminError(c, 400, validated.code, validated.error);
    }
    const data = validated.data;

    if (data.code !== existing.code) {
      const dup = await db
        .prepare("SELECT id FROM premium_coupons WHERE code = ? AND id != ? LIMIT 1")
        .bind(data.code, id)
        .first<{ id: string }>()
        .catch(() => null);
      if (dup) {
        return adminError(c, 409, "DUPLICATE_COUPON_CODE", `Coupon code '${data.code}' already exists`);
      }
    }

    const now = Date.now();
    const updateStmt = db
      .prepare(
        `UPDATE premium_coupons
         SET code = ?, description = ?, discount_type = ?, discount_value = ?, max_discount_paise = ?,
             min_order_paise = ?, plan_ids_json = ?, starts_at = ?, expires_at = ?, max_uses = ?,
             per_user_limit = ?, is_active = ?, updated_at = ?
         WHERE id = ?`
      )
      .bind(
        data.code,
        data.description,
        data.discountType,
        data.discountValue,
        data.maxDiscountPaise,
        data.minOrderPaise,
        data.planIdsJson,
        data.startsAt,
        data.expiresAt,
        data.maxUses,
        data.perUserLimit,
        data.isActive,
        now,
        id
      );

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "PREMIUM_COUPON_UPDATED",
      description: `Updated coupon '${data.code}' (${id})`,
      targetType: "premium_coupon",
      targetId: id,
      metadata: {
        code: data.code,
        isActive: Boolean(data.isActive),
        discountType: data.discountType,
        discountValue: data.discountValue,
        maxUses: data.maxUses,
      },
    });

    await runBatch(db, [updateStmt, auditStmt]);
    const updated = await db.prepare("SELECT * FROM premium_coupons WHERE id = ?").bind(id).first<PremiumCouponRow>();
    return c.json({ success: true, data: updated ? toCouponApiView(updated) : { id } });
  });

  // POST /api/admin/premium/coupons/:id/archive
  router.post("/premium/coupons/:id/archive", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const id = (c.req.param("id") || "").trim();
    const body = (await c.req.json().catch(() => ({}))) as Record<string, unknown>;
    const archived = body?.archived === false ? 0 : 1;

    const existing = await db
      .prepare("SELECT * FROM premium_coupons WHERE id = ? LIMIT 1")
      .bind(id)
      .first<PremiumCouponRow>();
    if (!existing) {
      return adminError(c, 404, "COUPON_NOT_FOUND", `Coupon '${id}' not found`);
    }

    const now = Date.now();
    const stmt = db
      .prepare(
        `UPDATE premium_coupons
         SET is_archived = ?, is_active = CASE WHEN ? = 1 THEN 0 ELSE is_active END, updated_at = ?
         WHERE id = ?`
      )
      .bind(archived, archived, now, id);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: archived ? "PREMIUM_COUPON_ARCHIVED" : "PREMIUM_COUPON_RESTORED",
      description: `${archived ? "Archived" : "Restored"} coupon '${existing.code}' (${id})`,
      targetType: "premium_coupon",
      targetId: id,
    });

    await runBatch(db, [stmt, auditStmt]);
    const updated = await db.prepare("SELECT * FROM premium_coupons WHERE id = ?").bind(id).first<PremiumCouponRow>();
    return c.json({ success: true, data: updated ? toCouponApiView(updated) : { id, isArchived: Boolean(archived) } });
  });

  // --------------------------------------------------------------------------
  // GATES CRUD
  // --------------------------------------------------------------------------

  // GET /api/admin/premium/gates
  router.get("/premium/gates", requirePermission("manage_premium"), async (c) => {
    const gates = await getPremiumGates(c.env.DB);
    return c.json({ success: true, data: gates });
  });

  // PUT /api/admin/premium/gates
  router.put("/premium/gates", requirePermission("manage_premium"), async (c) => {
    const db = c.env.DB;
    const user = c.get("user");
    const body = (await c.req.json().catch(() => null)) as Record<string, unknown> | null;
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return adminError(c, 400, "INVALID_REQUEST", "JSON object body is required");
    }

    const current = await getPremiumGates(db);
    const freeAttemptsPerTest =
      body.freeAttemptsPerTest !== undefined
        ? Number(body.freeAttemptsPerTest)
        : current.freeAttemptsPerTest;
    if (!Number.isSafeInteger(freeAttemptsPerTest) || freeAttemptsPerTest < 0 || freeAttemptsPerTest > 100) {
      return adminError(
        c,
        400,
        "INVALID_FREE_ATTEMPTS",
        "freeAttemptsPerTest must be an integer between 0 and 100"
      );
    }

    const boolField = (key: string, fallback: boolean): boolean | null => {
      if (body[key] === undefined) return fallback;
      if (typeof body[key] === "boolean") return body[key] as boolean;
      return null;
    };

    const lockTopicTests = boolField("lockTopicTests", current.lockTopicTests);
    const lockPyqTests = boolField("lockPyqTests", current.lockPyqTests);
    const lockExplanations = boolField("lockExplanations", current.lockExplanations);
    const lockRankAnalytics = boolField("lockRankAnalytics", current.lockRankAnalytics);
    const lockCutoffAnalytics = boolField("lockCutoffAnalytics", current.lockCutoffAnalytics);
    if (
      lockTopicTests === null ||
      lockPyqTests === null ||
      lockExplanations === null ||
      lockRankAnalytics === null ||
      lockCutoffAnalytics === null
    ) {
      return adminError(c, 400, "INVALID_GATES_PAYLOAD", "Gate lock flags must be booleans");
    }

    const now = Date.now();
    const updatedBy = user?.email || "admin";
    const upsertStmt = db
      .prepare(
        `INSERT INTO premium_gates (
           id, free_attempts_per_test, lock_topic_tests, lock_pyq_tests,
           lock_explanations, lock_rank_analytics, lock_cutoff_analytics, updated_at, updated_by
         ) VALUES ('default', ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(id) DO UPDATE SET
           free_attempts_per_test = excluded.free_attempts_per_test,
           lock_topic_tests = excluded.lock_topic_tests,
           lock_pyq_tests = excluded.lock_pyq_tests,
           lock_explanations = excluded.lock_explanations,
           lock_rank_analytics = excluded.lock_rank_analytics,
           lock_cutoff_analytics = excluded.lock_cutoff_analytics,
           updated_at = excluded.updated_at,
           updated_by = excluded.updated_by`
      )
      .bind(
        freeAttemptsPerTest,
        lockTopicTests ? 1 : 0,
        lockPyqTests ? 1 : 0,
        lockExplanations ? 1 : 0,
        lockRankAnalytics ? 1 : 0,
        lockCutoffAnalytics ? 1 : 0,
        now,
        updatedBy
      );

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "PREMIUM_GATES_UPDATED",
      description: `Updated global premium gates (freeAttempts=${freeAttemptsPerTest}, topic=${lockTopicTests}, pyq=${lockPyqTests}, explanations=${lockExplanations}, rank=${lockRankAnalytics}, cutoff=${lockCutoffAnalytics})`,
      targetType: "premium_gates",
      targetId: "default",
      metadata: {
        previous: current,
        next: {
          freeAttemptsPerTest,
          lockTopicTests,
          lockPyqTests,
          lockExplanations,
          lockRankAnalytics,
          lockCutoffAnalytics,
        },
      },
    });

    await runBatch(db, [upsertStmt, auditStmt]);
    await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
    const saved = await db
      .prepare("SELECT * FROM premium_gates WHERE id = 'default'")
      .first<PremiumGatesRow>()
      .catch(() => null);
    return c.json({ success: true, data: toPremiumGatesView(saved) });
  });
}
