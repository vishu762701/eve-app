// ============================================================================
// Broadcast Notifications & Push Records
// ============================================================================

import { Hono } from "hono";
import { requireAdmin, requirePermission } from "../middleware/authMiddleware";
import { AuthUser, EmojiPlacementPublic, Env, NotificationRow } from "../types";
import { prepareAdminAuditLog } from "../util/auditLog";
import { getAdminPermissions } from "../auth";
import { getActiveEmojiPlacements } from "./emoji";

export const broadcastRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

async function hasNotificationStickerColumns(db: D1Database): Promise<boolean> {
  try {
    const { results } = await db
      .prepare("PRAGMA table_info(notifications)")
      .all<{ name?: string }>();
    const names = new Set((results || []).map((r) => String(r?.name || "")));
    return (
      names.has("sticker_doc_id") &&
      names.has("sticker_access_hash") &&
      names.has("sticker_dc_id") &&
      names.has("sticker_emoji")
    );
  } catch {
    return false;
  }
}

// GET /api/broadcasts - List broadcast notifications
broadcastRoutes.get("/", async (c) => {
  const db = c.env.DB;
  const rawLimit = c.req.query("limit");
  if (rawLimit !== undefined && !/^[1-9][0-9]{0,5}$/.test(rawLimit)) {
    return c.json({ success: false, error: "limit must be a positive integer" }, 400);
  }
  const limit = Math.min(100, rawLimit === undefined ? 100 : Number(rawLimit));

  // Determine the authorized audience before LIMIT. Filtering a shared
  // page afterwards can hide older eligible broadcasts behind legacy targeted rows.
  const user = c.get("user");
  const canSendBroadcasts = user?.isAdmin === true &&
    (await getAdminPermissions(db, user.email, c.env))?.rights.includes("send_broadcasts") === true;
  const query = canSendBroadcasts
    ? "SELECT * FROM notifications ORDER BY sent_at DESC LIMIT ?"
    : "SELECT * FROM notifications WHERE target_category IS NULL OR target_category = '' OR target_category = 'All Users' ORDER BY sent_at DESC LIMIT ?";
  const { results } = await db.prepare(query).bind(limit).all<NotificationRow>();

  // Defense in depth: never display an unexpected restricted row to students.
  const eligible = canSendBroadcasts ? (results || []) : (results || []).filter(
    (r: any) => !r.target_category || r.target_category === "All Users"
  );

  let broadcastPlacements = new Map<string, EmojiPlacementPublic>();
  try {
    const placements = await getActiveEmojiPlacements(db, c.env);
    broadcastPlacements = placements.broadcastPlacements;
  } catch {}

  const list = eligible.map((r: any) => ({
    id: r.id,
    title: typeof r.title === "string" ? r.title : "",
    message: typeof r.message === "string" ? r.message : "",
    sentAt: r.sent_at,
    ...(canSendBroadcasts ? { sentBy: r.sent_by } : {}),
    type: r.type,
    targetCategory: r.target_category || "All Users",
    ...(r.sticker_doc_id
      ? {
          stickerDocId: String(r.sticker_doc_id),
          stickerAccessHash: String(r.sticker_access_hash || ""),
          stickerDcId: Number(r.sticker_dc_id || 0),
          stickerEmoji: String(r.sticker_emoji || ""),
        }
      : {}),
    ...(broadcastPlacements.has(r.id) ? { emoji: broadcastPlacements.get(r.id) } : {}),
  }));

  return c.json({ success: true, data: list });
});

// POST /api/broadcasts - Create broadcast (Admin)
broadcastRoutes.post("/", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const rawTitle = body.title;
  if (rawTitle !== undefined && rawTitle !== null && typeof rawTitle !== "string") {
    return c.json({ success: false, error: "Invalid broadcast title, message, type or audience" }, 400);
  }
  const title = typeof rawTitle === "string" ? rawTitle.trim() : "";
  const rawMessage = body.message ?? body.body;
  if (rawMessage !== undefined && rawMessage !== null && typeof rawMessage !== "string") {
    return c.json({ success: false, error: "Invalid broadcast title, message, type or audience" }, 400);
  }
  const message = typeof rawMessage === "string" ? rawMessage.trim() : "";
  const rawType = body.type ?? "general";
  const rawTarget = body.targetCategory ?? body.target_category ?? "All Users";
  const stickerDocId = typeof body.stickerDocId === "string" ? body.stickerDocId.trim() : "";
  const hasContent = Boolean(title || message || stickerDocId);
  if (!hasContent || title.length > 120 || message.length > 4000 ||
      typeof rawType !== "string" || !rawType.trim() || rawType.length > 40 ||
      typeof rawTarget !== "string" || !rawTarget.trim() || rawTarget.length > 100) {
    return c.json({ success: false, error: "Invalid broadcast title, message, type or audience" }, 400);
  }
  const stickerAccessHash = typeof body.stickerAccessHash === "string" ? body.stickerAccessHash.trim() : "";
  const stickerDcId = body.stickerDcId === undefined || body.stickerDcId === null ? 0 : Number(body.stickerDcId);
  const stickerEmoji = typeof body.stickerEmoji === "string" ? body.stickerEmoji.trim().slice(0, 32) : "";
  if (
    stickerDocId &&
    (!/^-?[0-9]{1,32}$/.test(stickerDocId) ||
      (stickerAccessHash && !/^-?[0-9]{1,32}$/.test(stickerAccessHash)) ||
      !Number.isSafeInteger(stickerDcId) ||
      stickerDcId < 0)
  ) {
    return c.json({ success: false, error: "Invalid Telegram sticker reference" }, 400);
  }
  const type = rawType.trim();
  const targetCategory = rawTarget.trim();
  if (targetCategory !== "All Users") {
    return c.json({ success: false, error: "Category-targeted delivery is unavailable. Only All Users is supported." }, 422);
  }
  const db = c.env.DB;
  const hasStickerColumns = await hasNotificationStickerColumns(db);

  const id = crypto.randomUUID();
  const now = Date.now();

  // The canonical migrations already define target_category. Never run DDL
  // or try a second INSERT after an arbitrary transactional failure.
  try {
    const insertStmt = hasStickerColumns
      ? db
          .prepare(
            "INSERT INTO notifications (id, title, message, sent_at, sent_by, type, target_category, sticker_doc_id, sticker_access_hash, sticker_dc_id, sticker_emoji) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
          )
          .bind(
            id,
            title,
            message,
            now,
            user.email,
            type,
            targetCategory,
            stickerDocId,
            stickerAccessHash,
            stickerDcId,
            stickerEmoji
          )
      : db
          .prepare(
            "INSERT INTO notifications (id, title, message, sent_at, sent_by, type, target_category) VALUES (?, ?, ?, ?, ?, ?, ?)"
          )
          .bind(id, title, message, now, user.email, type, targetCategory);
    const auditLabel = title || (stickerDocId ? "Animated Sticker" : "Announcement");
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "BROADCAST_SENT",
      description: `Sent broadcast '${auditLabel}'`,
      targetType: "broadcast",
      targetId: id,
      metadata: { title, type, targetCategory, hasSticker: Boolean(stickerDocId) },
    });

    const results = await db.batch([insertStmt, auditStmt]);
    if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
      return c.json({
        success: false, error: "Broadcast publication was not confirmed; refresh before retrying"
      }, 503);
    }
  } catch {
    // A timeout may be ambiguous. Do not fabricate success, mutate schema or
    // retry an irreversible broadcast without a stable idempotency contract.
    return c.json({
      success: false, error: "Broadcast publication is unconfirmed; refresh before retrying"
    }, 503);
  }

  return c.json({
    success: true,
    data: {
      id,
      title,
      message,
      sentAt: now,
      targetCategory,
      ...(stickerDocId ? { stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji } : {}),
    },
  }, 201);
});

// DELETE /api/broadcasts/:id - Delete single broadcast (Admin)
broadcastRoutes.delete("/:id", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const db = c.env.DB;

  if (!id || id.length > 128) {
    return c.json({ success: false, error: "Invalid broadcast ID" }, 400);
  }
  // Insert an audit entry only if the row exists, then delete it in the same
  // D1 transaction. Stale IDs produce neither a deletion nor a fake log.
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BROADCAST_DELETED",
    description: `Deleted broadcast '${id}'`,
    targetType: "broadcast",
    targetId: id,
    condition: { sql: "EXISTS(SELECT 1 FROM notifications WHERE id = ?)", bindings: [id] },
  });
  const deleteStmt = db.prepare("DELETE FROM notifications WHERE id = ?").bind(id);
  const results = await db.batch([auditStmt, deleteStmt]);
  if ((results[1]?.meta?.changes ?? 0) < 1) {
    return c.json({ success: false, error: "Broadcast not found or already deleted" }, 404);
  }
  return c.json({ success: true });
});

// POST /api/broadcasts/bulk-delete - Multi-select bulk delete (Admin)
broadcastRoutes.post("/bulk-delete", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const ids: unknown[] = Array.isArray(body.ids) ? body.ids : [];
  if (ids.length < 1 || ids.length > 100 ||
      ids.some(id => typeof id !== "string" || id.length < 1 || id.length > 128) ||
      new Set(ids).size !== ids.length) {
    return c.json({ success: false, error: "Provide 1 to 100 distinct valid broadcast IDs" }, 400);
  }

  const db = c.env.DB;
  const statements = ids.map((id) => db.prepare("DELETE FROM notifications WHERE id = ?").bind(id));

  // A single D1 batch makes the entire request atomic: no partially deleted
  // chunks, and no successful destructive mutation without a Recent Actions log.
  // The audit describes requested IDs; only the response reports actual changes.
  const placeholders = ids.map(() => "?").join(",");
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BROADCAST_BULK_DELETED",
    description: `Bulk broadcast deletion requested for ${ids.length} IDs`,
    targetType: "broadcast",
    targetId: "batch",
    metadata: { requested: ids.length },
    condition: {
      sql: `EXISTS(SELECT 1 FROM notifications WHERE id IN (${placeholders}))`,
      bindings: ids as string[],
    },
  });
  const results = await db.batch([auditStmt, ...statements]);
  const deletedCount = results.slice(1).reduce(
    (sum, result) => sum + (result.meta?.changes ?? 0), 0
  );

  if (deletedCount < 1) {
    return c.json({ success: false, error: "No matching broadcasts remain" }, 404);
  }
  return c.json({ success: true, count: deletedCount, data: { count: deletedCount, requested: ids.length } });
});
