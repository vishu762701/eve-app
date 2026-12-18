// ============================================================================
// Admin Exam Presets Routes (/api/admin/exam-presets)
// Server-driven Rajasthan + All-India presets and Preset Bundles (editable without APK release)
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import { mapExamPresetRow, validatePresetMutationPayload } from "../../util/examPresets";
import { AdminAppEnv, adminError } from "./common";

export const adminExamPresetsRoutes = new Hono<AdminAppEnv>();

// GET /api/admin/exam-presets - List server-driven exam presets & bundles
adminExamPresetsRoutes.get("/exam-presets", requirePermission("manage_exams"), async (c) => {
  const db = c.env.DB;
  const regionFilter = String(c.req.query("region") || "").trim().toLowerCase();
  const queryFilter = String(c.req.query("q") || "").trim().toLowerCase();

  let rows: any[] = [];
  try {
    const { results } = await db
      .prepare("SELECT * FROM exam_presets ORDER BY sort_order ASC, name ASC")
      .all<any>();
    rows = results || [];
  } catch {
    return adminError(c, 503, "PRESETS_UNAVAILABLE", "Exam presets table is unavailable. Ensure D1 migration 0058 is applied.");
  }

  const nowMs = Date.now();
  let mapped = rows.map((r) => mapExamPresetRow(r, nowMs));
  if (regionFilter === "rajasthan" || regionFilter === "india") {
    mapped = mapped.filter((p) => p.region.toLowerCase() === regionFilter);
  }
  if (queryFilter) {
    mapped = mapped.filter(
      (p) =>
        p.name.toLowerCase().includes(queryFilter) ||
        p.category.toLowerCase().includes(queryFilter) ||
        p.slug.toLowerCase().includes(queryFilter) ||
        p.region.toLowerCase().includes(queryFilter)
    );
  }

  c.header("Cache-Control", "no-store");
  return c.json({
    success: true,
    data: mapped,
    serverNow: nowMs,
  });
});

// POST /api/admin/exam-presets - Create custom/editable preset or bundle
adminExamPresetsRoutes.post("/exam-presets", requirePermission("manage_exams"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const body = (await c.req.json().catch(() => ({}))) as Record<string, unknown>;

  const validation = validatePresetMutationPayload(body, null);
  if (!validation.valid) {
    return adminError(c, 400, "INVALID_PRESET_PAYLOAD", validation.error);
  }
  const n = validation.normalized;
  const dup = await db
    .prepare("SELECT 1 FROM exam_presets WHERE LOWER(slug) = LOWER(?) LIMIT 1")
    .bind(n.slug)
    .first();
  if (dup) {
    return adminError(c, 409, "PRESET_SLUG_EXISTS", `A preset with slug '${n.slug}' already exists.`);
  }

  const id = `preset_${crypto.randomUUID()}`;
  const nowMs = Date.now();
  const insertStmt = db
    .prepare(
      `INSERT INTO exam_presets (
        id, slug, name, category, region, is_bundle,
        default_time_limit_minutes, default_question_count, default_negative_marking_text,
        default_ai_language, default_avatar_emoji, default_avatar_color,
        official_source_url, verified_on, marking_rules_json, sections_json,
        cutoffs_json, official_cutoff_year, official_cutoffs_json, bundle_sub_exams_json,
        sort_order, updated_at
      ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      id,
      n.slug,
      n.name,
      n.category,
      n.region,
      n.isBundle,
      n.timeLimitMinutes,
      n.questionCount,
      n.negativeMarkingText,
      n.aiLanguage,
      n.avatarEmoji,
      n.avatarColor,
      n.officialSourceUrl,
      n.verifiedOn,
      n.markingRulesJson,
      n.sectionsJson,
      n.cutoffsJson,
      n.officialCutoffYear,
      n.officialCutoffsJson,
      n.bundleSubExamsJson,
      n.sortOrder,
      nowMs
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_PRESET_CREATED",
    description: `Created exam preset '${n.name}' (${n.slug})`,
    targetType: "exam_preset",
    targetId: id,
    metadata: { slug: n.slug, name: n.name, region: n.region, isBundle: Boolean(n.isBundle) },
    condition: { sql: "EXISTS (SELECT 1 FROM exam_presets WHERE id = ?)", bindings: [id] },
  });

  await runBatch(db, [insertStmt, auditStmt]);
  const created = await db.prepare("SELECT * FROM exam_presets WHERE id = ?").bind(id).first<any>();
  return c.json({ success: true, data: mapExamPresetRow(created || {}, nowMs) }, 201);
});

// PUT /api/admin/exam-presets/:id - Update preset rules, official source URL, verified date, or cutoffs
adminExamPresetsRoutes.put("/exam-presets/:id", requirePermission("manage_exams"), async (c) => {
  const db = c.env.DB;
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const existing = await db.prepare("SELECT * FROM exam_presets WHERE id = ?").bind(id).first<any>();
  if (!existing) {
    return adminError(c, 404, "PRESET_NOT_FOUND", "Exam preset not found.");
  }

  const body = (await c.req.json().catch(() => ({}))) as Record<string, unknown>;
  const validation = validatePresetMutationPayload(body, existing);
  if (!validation.valid) {
    return adminError(c, 400, "INVALID_PRESET_PAYLOAD", validation.error);
  }
  const n = validation.normalized;
  if (n.slug.toLowerCase() !== String(existing.slug || "").toLowerCase()) {
    const dup = await db
      .prepare("SELECT 1 FROM exam_presets WHERE LOWER(slug) = LOWER(?) AND id != ? LIMIT 1")
      .bind(n.slug, id)
      .first();
    if (dup) {
      return adminError(c, 409, "PRESET_SLUG_EXISTS", `Another preset already uses slug '${n.slug}'.`);
    }
  }

  const nowMs = Date.now();
  const updateStmt = db
    .prepare(
      `UPDATE exam_presets SET
        slug = ?, name = ?, category = ?, region = ?, is_bundle = ?,
        default_time_limit_minutes = ?, default_question_count = ?, default_negative_marking_text = ?,
        default_ai_language = ?, default_avatar_emoji = ?, default_avatar_color = ?,
        official_source_url = ?, verified_on = ?, marking_rules_json = ?, sections_json = ?,
        cutoffs_json = ?, official_cutoff_year = ?, official_cutoffs_json = ?, bundle_sub_exams_json = ?,
        sort_order = ?, updated_at = ?
       WHERE id = ?`
    )
    .bind(
      n.slug,
      n.name,
      n.category,
      n.region,
      n.isBundle,
      n.timeLimitMinutes,
      n.questionCount,
      n.negativeMarkingText,
      n.aiLanguage,
      n.avatarEmoji,
      n.avatarColor,
      n.officialSourceUrl,
      n.verifiedOn,
      n.markingRulesJson,
      n.sectionsJson,
      n.cutoffsJson,
      n.officialCutoffYear,
      n.officialCutoffsJson,
      n.bundleSubExamsJson,
      n.sortOrder,
      nowMs,
      id
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_PRESET_UPDATED",
    description: `Updated exam preset '${n.name}' (${n.slug})`,
    targetType: "exam_preset",
    targetId: id,
    metadata: { slug: n.slug, name: n.name, verifiedOn: n.verifiedOn },
    condition: { sql: "EXISTS (SELECT 1 FROM exam_presets WHERE id = ?)", bindings: [id] },
  });

  await runBatch(db, [updateStmt, auditStmt]);
  const updated = await db.prepare("SELECT * FROM exam_presets WHERE id = ?").bind(id).first<any>();
  return c.json({ success: true, data: mapExamPresetRow(updated || {}, nowMs) });
});
