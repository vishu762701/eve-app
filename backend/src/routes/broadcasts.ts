// ============================================================================
// Broadcast Notifications & Push Records
// ============================================================================

import { Hono } from "hono";
import { requireAdmin, requirePermission } from "../middleware/authMiddleware";
import { AssetStorage } from "../storage";
import { AuthUser, EmojiPlacementPublic, Env, NotificationRow } from "../types";
import { prepareAdminAuditLog } from "../util/auditLog";
import { getAdminPermissions } from "../auth";
import { readAppConfig } from "../util/appConfig";
import {
  MAX_AVATAR_BYTES,
  buildAvatarProxyUrl,
  detectAvatarImage,
  extractStorageAvatarKey,
} from "../util/avatarMedia";
import { serveCachedStorageMedia } from "../util/mediaCache";
import { getActiveEmojiPlacements } from "./emoji";

export const broadcastRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

async function getNotificationColumnFlags(
  db: D1Database
): Promise<{
  hasStickers: boolean;
  hasStickerMeta: boolean;
  hasSchedule: boolean;
  hasMedia: boolean;
  hasPinned: boolean;
  hasReactionsTable: boolean;
}> {
  try {
    const [{ results }, reactionsTable] = await Promise.all([
      db.prepare("PRAGMA table_info(notifications)").bind().all<{ name?: string }>(),
      db
        .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'broadcast_reactions' LIMIT 1")
        .bind()
        .first()
        .catch(() => null),
    ]);
    const names = new Set((results || []).map((r) => String(r?.name || "")));
    return {
      hasStickers:
        names.has("sticker_doc_id") &&
        names.has("sticker_access_hash") &&
        names.has("sticker_dc_id") &&
        names.has("sticker_emoji"),
      hasStickerMeta:
        names.has("sticker_set_id") &&
        names.has("sticker_set_access_hash") &&
        names.has("sticker_mime_type"),
      hasSchedule:
        names.has("scheduled_at") &&
        names.has("status") &&
        names.has("updated_at"),
      hasMedia: names.has("image_url") && names.has("media_key"),
      hasPinned: names.has("is_pinned"),
      hasReactionsTable: Boolean(reactionsTable),
    };
  } catch {
    return {
      hasStickers: false,
      hasStickerMeta: false,
      hasSchedule: false,
      hasMedia: false,
      hasPinned: false,
      hasReactionsTable: false,
    };
  }
}

async function loadBroadcastReactionsMap(
  db: D1Database,
  broadcastIds: string[],
  userId?: string
): Promise<{ countsById: Map<string, Record<string, number>>; myById: Map<string, string> }> {
  const countsById = new Map<string, Record<string, number>>();
  const myById = new Map<string, string>();
  if (broadcastIds.length === 0) {
    return { countsById, myById };
  }
  const placeholders = broadcastIds.map(() => "?").join(", ");
  try {
    const countRes = await db
      .prepare(
        `SELECT broadcast_id, emoji, COUNT(*) as cnt
         FROM broadcast_reactions
         WHERE broadcast_id IN (${placeholders})
         GROUP BY broadcast_id, emoji`
      )
      .bind(...broadcastIds)
      .all<{ broadcast_id: string; emoji: string; cnt: number }>();
    for (const row of countRes.results || []) {
      const bid = String(row.broadcast_id || "");
      const em = String(row.emoji || "");
      const cnt = Number(row.cnt || 0);
      if (!bid || !em || cnt <= 0) continue;
      let rec = countsById.get(bid);
      if (!rec) {
        rec = {};
        countsById.set(bid, rec);
      }
      rec[em] = cnt;
    }
    if (userId) {
      const myRes = await db
        .prepare(
          `SELECT broadcast_id, emoji
           FROM broadcast_reactions
           WHERE broadcast_id IN (${placeholders}) AND user_id = ?`
        )
        .bind(...broadcastIds, userId)
        .all<{ broadcast_id: string; emoji: string }>();
      for (const row of myRes.results || []) {
        const bid = String(row.broadcast_id || "");
        const em = String(row.emoji || "");
        if (bid && em) {
          myById.set(bid, em);
        }
      }
    }
  } catch {}
  return { countsById, myById };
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
  const { hasSchedule, hasPinned, hasReactionsTable } = await getNotificationColumnFlags(db);
  const query = canSendBroadcasts
    ? "SELECT * FROM notifications ORDER BY CASE WHEN " +
      (hasSchedule ? "status = 'scheduled'" : "0") +
      " THEN 0 ELSE 1 END ASC, sent_at DESC LIMIT ?"
    : hasSchedule
      ? "SELECT * FROM notifications WHERE (target_category IS NULL OR target_category = '' OR target_category = 'All Users') AND (status IS NULL OR status = '' OR status = 'sent') ORDER BY sent_at DESC LIMIT ?"
      : "SELECT * FROM notifications WHERE target_category IS NULL OR target_category = '' OR target_category = 'All Users' ORDER BY sent_at DESC LIMIT ?";
  const { results } = await db.prepare(query).bind(limit).all<NotificationRow>();

  // Defense in depth: never display an unexpected restricted or un-sent row to students.
  const eligible = canSendBroadcasts ? (results || []) : (results || []).filter(
    (r: any) =>
      (!r.target_category || r.target_category === "All Users") &&
      (!hasSchedule || !r.status || r.status === "sent")
  );

  let broadcastPlacements = new Map<string, EmojiPlacementPublic>();
  try {
    const placements = await getActiveEmojiPlacements(db, c.env);
    broadcastPlacements = placements.broadcastPlacements;
  } catch {}

  const { countsById, myById } = hasReactionsTable && eligible.length > 0
    ? await loadBroadcastReactionsMap(db, eligible.map((r: any) => String(r.id)), user?.uid)
    : { countsById: new Map<string, Record<string, number>>(), myById: new Map<string, string>() };

  const list = eligible.map((r: any) => ({
    id: r.id,
    title: typeof r.title === "string" ? r.title : "",
    message: typeof r.message === "string" ? r.message : "",
    sentAt: r.sent_at,
    ...(canSendBroadcasts ? { sentBy: r.sent_by } : {}),
    type: r.type,
    targetCategory: r.target_category || "All Users",
    isPinned: hasPinned ? Boolean(r.is_pinned) : false,
    reactions: countsById.get(String(r.id)) || {},
    myReaction: myById.get(String(r.id)) || "",
    ...(hasSchedule
      ? {
          status: r.status || "sent",
          scheduledAt: Number(r.scheduled_at || 0),
          updatedAt: Number(r.updated_at || 0),
        }
      : { status: "sent", scheduledAt: 0, updatedAt: 0 }),
    ...(r.sticker_doc_id
      ? {
          stickerDocId: String(r.sticker_doc_id),
          stickerAccessHash: String(r.sticker_access_hash || ""),
          stickerDcId: Number(r.sticker_dc_id || 0),
          stickerEmoji: String(r.sticker_emoji || ""),
          ...(r.sticker_set_id ? { stickerSetId: String(r.sticker_set_id) } : {}),
          ...(r.sticker_set_access_hash ? { stickerSetAccessHash: String(r.sticker_set_access_hash) } : {}),
          ...(r.sticker_mime_type ? { stickerMimeType: String(r.sticker_mime_type) } : {}),
        }
      : {}),
    ...(r.image_url ? { imageUrl: String(r.image_url) } : {}),
    ...(broadcastPlacements.has(r.id) ? { emoji: broadcastPlacements.get(r.id) } : {}),
  }));

  return c.json({ success: true, data: list });
});

// GET /api/broadcasts/:id/media - Public asset reader for Worker/Telegram-Vault broadcast photos
broadcastRoutes.get("/:id/media", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const row = await db.prepare("SELECT * FROM notifications WHERE id = ?").bind(id).first<NotificationRow>();
  if (!row) {
    return c.json({ success: false, error: "Broadcast media not found" }, 404);
  }
  const storedKey =
    String(row.media_key || "").trim() ||
    extractStorageAvatarKey(String(row.image_url || ""), "broadcast-media/") ||
    extractStorageAvatarKey(c.req.url, "broadcast-media/");
  if (!storedKey) {
    return c.json({ success: false, error: "Broadcast media not found" }, 404);
  }
  return serveCachedStorageMedia(c, storedKey, {
    notFoundMessage: "Broadcast media not found",
    fallbackContentType: "image/jpeg",
  });
});

function stripEveMarkupForTelegramText(raw: string): string {
  if (!raw) return "";
  return raw
    .replace(/\[tg_emoji:[^:\]]+:([^\]]*)\]/g, "$1")
    .replace(/\[tg_emoji:[^\]]+\]/g, "")
    .trim();
}

async function dispatchBroadcastToTelegramChannel(
  c: { env: Env; req: { url: string } },
  db: D1Database,
  params: {
    title: string;
    message: string;
    imageBytes: Uint8Array | null;
    imageMime: string;
    poll?: { question?: string; options?: string[]; isQuiz?: boolean; correctOptionId?: number; explanation?: string } | null;
  }
): Promise<boolean> {
  const botToken = String(c.env.TELEGRAM_BOT_TOKEN || "").trim();
  if (!botToken) return false;

  const cfg = await readAppConfig(db).catch(() => null);
  const rawChannel = String(cfg?.officialTelegramChannelUsername || "").trim();
  if (!rawChannel) return false;
  const chatId = rawChannel.startsWith("@") ? rawChannel : `@${rawChannel}`;

  const cleanTitle = stripEveMarkupForTelegramText(params.title);
  const cleanMsg = stripEveMarkupForTelegramText(params.message);
  const fullText = cleanTitle && cleanMsg ? `${cleanTitle}\n\n${cleanMsg}` : (cleanTitle || cleanMsg);

  try {
    if (params.imageBytes && params.imageBytes.length > 0) {
      const form = new FormData();
      form.append("chat_id", chatId);
      const mime = params.imageMime || "image/jpeg";
      const ext = mime.includes("png") ? "png" : mime.includes("webp") ? "webp" : mime.includes("gif") ? "gif" : "jpg";
      const bytesCopy = new Uint8Array(params.imageBytes);
      form.append("photo", new Blob([bytesCopy], { type: mime }), `broadcast.${ext}`);
      if (fullText) {
        form.append("caption", fullText.slice(0, 1024));
      }
      const res = await fetch(`https://api.telegram.org/bot${botToken}/sendPhoto`, {
        method: "POST",
        body: form,
      });
      const json = (await res.json().catch(() => null)) as { ok?: boolean } | null;
      return Boolean(res.ok && json?.ok);
    }

    if (params.poll && typeof params.poll.question === "string" && Array.isArray(params.poll.options) && params.poll.options.length >= 2) {
      const pollPayload: Record<string, any> = {
        chat_id: chatId,
        question: stripEveMarkupForTelegramText(params.poll.question).slice(0, 300),
        options: params.poll.options.slice(0, 10).map((opt) => ({
          text: stripEveMarkupForTelegramText(String(opt || "")).slice(0, 100),
        })),
        is_anonymous: true,
      };
      if (params.poll.isQuiz && typeof params.poll.correctOptionId === "number") {
        pollPayload.type = "quiz";
        pollPayload.correct_option_id = params.poll.correctOptionId;
        if (typeof params.poll.explanation === "string" && params.poll.explanation.trim()) {
          pollPayload.explanation = stripEveMarkupForTelegramText(params.poll.explanation).slice(0, 200);
        }
      }
      const res = await fetch(`https://api.telegram.org/bot${botToken}/sendPoll`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(pollPayload),
      });
      const json = (await res.json().catch(() => null)) as { ok?: boolean } | null;
      return Boolean(res.ok && json?.ok);
    }

    if (!fullText) return false;
    const res = await fetch(`https://api.telegram.org/bot${botToken}/sendMessage`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        chat_id: chatId,
        text: fullText.slice(0, 4096),
      }),
    });
    const json = (await res.json().catch(() => null)) as { ok?: boolean } | null;
    return Boolean(res.ok && json?.ok);
  } catch (err) {
    console.warn("[broadcasts] Telegram Bot API dispatch failed:", err);
    return false;
  }
}

// POST /api/broadcasts - Create broadcast (Admin)
broadcastRoutes.post("/", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const contentType = (c.req.header("content-type") || "").toLowerCase();
  let body: Record<string, any> = {};
  let imageBytes: Uint8Array | null = null;
  let declaredMime = "";

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const getStr = (k: string) => {
      const v = formData.get(k);
      return typeof v === "string" ? v : undefined;
    };
    body = {
      title: getStr("title"),
      message: getStr("message") ?? getStr("body"),
      type: getStr("type"),
      targetCategory: getStr("targetCategory") ?? getStr("target_category"),
      scheduledAt: getStr("scheduledAt"),
      dispatchedToTelegram: getStr("dispatchedToTelegram") === "true",
    };
    const fileVal: unknown = formData.get("file");
    if (fileVal && typeof fileVal === "object" && "arrayBuffer" in fileVal && typeof fileVal.arrayBuffer === "function") {
      declaredMime = (fileVal as File).type || "";
      imageBytes = new Uint8Array(await fileVal.arrayBuffer());
    }
  } else {
    body = (await c.req.json().catch(() => ({}))) || {};
    if (typeof body.base64 === "string" && body.base64.trim()) {
      const rawB64 = body.base64.trim();
      const commaIdx = rawB64.indexOf(",");
      const b64Clean = rawB64.startsWith("data:") && commaIdx > 0 ? rawB64.slice(commaIdx + 1) : rawB64;
      if (b64Clean.length > Math.ceil((MAX_AVATAR_BYTES * 4) / 3) + 16) {
        return c.json({ success: false, error: "Attachment image exceeds 5MB limit" }, 400);
      }
      try {
        const bin = atob(b64Clean);
        const bytes = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        imageBytes = bytes;
      } catch {
        return c.json({ success: false, error: "Invalid base64 image encoding" }, 400);
      }
      declaredMime = typeof body.mimeType === "string" ? body.mimeType : "";
    }
  }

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
  const typeInput = body.type;
  if (typeInput !== undefined && typeInput !== null && typeof typeInput !== "string") {
    return c.json({ success: false, error: "Invalid broadcast title, message, type or audience" }, 400);
  }
  const rawType = typeof typeInput === "string" && typeInput.trim() ? typeInput.trim() : "general";
  const targetInput = body.targetCategory ?? body.target_category;
  if (targetInput !== undefined && targetInput !== null && typeof targetInput !== "string") {
    return c.json({ success: false, error: "Invalid broadcast title, message, type or audience" }, 400);
  }
  const rawTarget = typeof targetInput === "string" && targetInput.trim() ? targetInput.trim() : "All Users";
  const stickerDocId = typeof body.stickerDocId === "string" ? body.stickerDocId.trim() : "";
  const hasContent = Boolean(title || message || stickerDocId || imageBytes !== null);
  if (!hasContent || title.length > 120 || message.length > 4000 ||
      rawType.length > 40 || rawTarget.length > 100) {
    return c.json({ success: false, error: "Invalid broadcast title, message, type or audience" }, 400);
  }
  const stickerAccessHash = typeof body.stickerAccessHash === "string" ? body.stickerAccessHash.trim() : "";
  const stickerDcId = body.stickerDcId === undefined || body.stickerDcId === null ? 0 : Number(body.stickerDcId);
  const stickerEmoji = typeof body.stickerEmoji === "string" ? body.stickerEmoji.trim().slice(0, 32) : "";
  const stickerSetId = typeof body.stickerSetId === "string" ? body.stickerSetId.trim() : "";
  const stickerSetAccessHash = typeof body.stickerSetAccessHash === "string" ? body.stickerSetAccessHash.trim() : "";
  const stickerMimeType = typeof body.stickerMimeType === "string" ? body.stickerMimeType.trim().slice(0, 64) : "";
  if (
    stickerDocId &&
    (!/^-?[0-9]{1,32}$/.test(stickerDocId) ||
      (stickerAccessHash && !/^-?[0-9]{1,32}$/.test(stickerAccessHash)) ||
      (stickerSetId && !/^-?[0-9]{1,32}$/.test(stickerSetId)) ||
      (stickerSetAccessHash && !/^-?[0-9]{1,32}$/.test(stickerSetAccessHash)) ||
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
  const {
    hasStickers: hasStickerColumns,
    hasStickerMeta: hasStickerMetaColumns,
    hasSchedule: hasScheduleColumns,
    hasMedia: hasMediaColumns,
  } = await getNotificationColumnFlags(db);

  const id = crypto.randomUUID();
  const now = Date.now();
  const rawScheduledAt = body.scheduledAt;
  let scheduledAt = 0;
  if (rawScheduledAt !== undefined && rawScheduledAt !== null && rawScheduledAt !== 0 && rawScheduledAt !== "") {
    const parsedSched = Number(rawScheduledAt);
    if (!Number.isSafeInteger(parsedSched) || parsedSched < 0) {
      return c.json({ success: false, error: "scheduledAt must be a valid epoch millisecond timestamp" }, 400);
    }
    scheduledAt = parsedSched;
  }
  const isScheduledFuture = scheduledAt > now + 5_000;
  if (isScheduledFuture && !hasScheduleColumns) {
    return c.json({ success: false, error: "Scheduled broadcasts require database migration 0039" }, 503);
  }
  const status = isScheduledFuture ? "scheduled" : "sent";
  const effectiveSentAt = isScheduledFuture ? scheduledAt : now;

  let uploadedImageUrl = "";
  let uploadedMediaKey = "";
  const storage = imageBytes !== null ? new AssetStorage(c.env) : null;
  if (imageBytes !== null) {
    if (!hasMediaColumns) {
      return c.json({ success: false, error: "Broadcast media attachments require database migration 0042" }, 503);
    }
    const detected = detectAvatarImage(imageBytes, declaredMime);
    if (!detected) {
      return c.json({ success: false, error: "Supported image formats: JPEG, PNG, WebP, GIF (max 5MB)" }, 400);
    }
    const storagePath = `broadcast-media/${id}/${crypto.randomUUID()}.${detected.ext}`;
    const storedLocation = await storage!.uploadFile(storagePath, imageBytes, detected.mime);
    uploadedMediaKey = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    uploadedImageUrl = buildAvatarProxyUrl(
      `/api/broadcasts/${encodeURIComponent(id)}/media`,
      storagePath,
      storedLocation
    );
  }

  // The canonical migrations already define target_category. Never run DDL
  // or try a second INSERT after an arbitrary transactional failure.
  try {
    let cols = ["id", "title", "message", "sent_at", "sent_by", "type", "target_category"];
    let vals: any[] = [id, title, message, effectiveSentAt, user.email, type, targetCategory];
    if (hasStickerColumns) {
      cols = cols.concat(["sticker_doc_id", "sticker_access_hash", "sticker_dc_id", "sticker_emoji"]);
      vals = vals.concat([stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji]);
    }
    if (hasStickerMetaColumns) {
      cols = cols.concat(["sticker_set_id", "sticker_set_access_hash", "sticker_mime_type"]);
      vals = vals.concat([stickerSetId, stickerSetAccessHash, stickerMimeType]);
    }
    if (hasScheduleColumns) {
      cols = cols.concat(["scheduled_at", "status", "updated_at"]);
      vals = vals.concat([scheduledAt, status, now]);
    }
    if (hasMediaColumns) {
      cols = cols.concat(["image_url", "media_key"]);
      vals = vals.concat([uploadedImageUrl, uploadedMediaKey]);
    }
    const placeholders = cols.map(() => "?").join(", ");
    const insertStmt = db.prepare(`INSERT INTO notifications (${cols.join(", ")}) VALUES (${placeholders})`).bind(...vals);
    const auditLabel = title || (uploadedImageUrl ? "Photo Announcement" : stickerDocId ? "Animated Sticker" : "Announcement");
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: isScheduledFuture ? "BROADCAST_SCHEDULED" : "BROADCAST_SENT",
      description: isScheduledFuture
        ? `Scheduled broadcast '${auditLabel}' for ${new Date(scheduledAt).toISOString()}`
        : `Sent broadcast '${auditLabel}'`,
      targetType: "broadcast",
      targetId: id,
      metadata: {
        title,
        type,
        targetCategory,
        hasSticker: Boolean(stickerDocId),
        hasImage: Boolean(uploadedImageUrl),
        status,
        scheduledAt,
      },
    });

    const results = await db.batch([insertStmt, auditStmt]);
    if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
      if (uploadedMediaKey && storage) {
        try { await storage.deleteFiles([uploadedMediaKey]); } catch {}
      }
      return c.json({
        success: false, error: "Broadcast publication was not confirmed; refresh before retrying"
      }, 503);
    }
  } catch {
    if (uploadedMediaKey && storage) {
      try { await storage.deleteFiles([uploadedMediaKey]); } catch {}
    }
    // A timeout may be ambiguous. Do not fabricate success, mutate schema or
    // retry an irreversible broadcast without a stable idempotency contract.
    return c.json({
      success: false, error: "Broadcast publication is unconfirmed; refresh before retrying"
    }, 503);
  }

  const alreadyDispatched = body.dispatchedToTelegram === true;
  const botDispatched = !isScheduledFuture && !alreadyDispatched
    ? await dispatchBroadcastToTelegramChannel(c, db, {
        title,
        message,
        imageBytes,
        imageMime: declaredMime,
        poll: body.poll && typeof body.poll === "object" ? body.poll : null,
      })
    : false;
  const dispatchedToTelegram = alreadyDispatched || botDispatched;

  return c.json({
    success: true,
    data: {
      id,
      title,
      message,
      sentAt: effectiveSentAt,
      status,
      scheduledAt,
      updatedAt: now,
      targetCategory,
      dispatchedToTelegram,
      ...(stickerDocId ? { stickerDocId, stickerAccessHash, stickerDcId, stickerEmoji } : {}),
      ...(uploadedImageUrl ? { imageUrl: uploadedImageUrl } : {}),
    },
  }, 201);
});

// PUT /api/broadcasts/:id - Edit a pending scheduled broadcast OR an already-sent text broadcast (Admin)
broadcastRoutes.put("/:id", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const body = await c.req.json().catch(() => null);
  if (!id || id.length > 128 || !body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Invalid broadcast update payload" }, 400);
  }
  const db = c.env.DB;
  const { hasSchedule } = await getNotificationColumnFlags(db);
  const existing = await db.prepare("SELECT * FROM notifications WHERE id = ?").bind(id).first<any>();
  if (!existing) {
    return c.json({ success: false, error: "Broadcast not found" }, 404);
  }
  const currentStatus = hasSchedule ? String(existing.status || "sent") : "sent";
  if (currentStatus === "cancelled") {
    return c.json({ success: false, error: "Cancelled broadcasts cannot be edited" }, 409);
  }

  const nextTitle = typeof (body as any).title === "string" ? (body as any).title.trim() : String(existing.title || "");
  const nextMessage = typeof (body as any).message === "string"
    ? (body as any).message.trim()
    : (typeof (body as any).body === "string" ? (body as any).body.trim() : String(existing.message || ""));
  if ((!nextTitle && !nextMessage && !existing.sticker_doc_id && !existing.image_url) ||
      nextTitle.length > 120 || nextMessage.length > 4000) {
    return c.json({ success: false, error: "Invalid broadcast title or message" }, 400);
  }
  const now = Date.now();

  if (currentStatus === "scheduled") {
    if (!hasSchedule) {
      return c.json({ success: false, error: "Scheduled broadcasts require migration 0039" }, 503);
    }
    let nextScheduledAt = Number(existing.scheduled_at || existing.sent_at || 0);
    if ((body as any).scheduledAt !== undefined && (body as any).scheduledAt !== null) {
      const candidate = Number((body as any).scheduledAt);
      if (!Number.isSafeInteger(candidate) || candidate <= now) {
        return c.json({ success: false, error: "scheduledAt must be a future epoch millisecond timestamp" }, 400);
      }
      nextScheduledAt = candidate;
    }

    const updateStmt = db
      .prepare(
        "UPDATE notifications SET title = ?, message = ?, scheduled_at = ?, sent_at = ?, updated_at = ? WHERE id = ? AND status = 'scheduled'"
      )
      .bind(nextTitle, nextMessage, nextScheduledAt, nextScheduledAt, now, id);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "BROADCAST_SCHEDULE_UPDATED",
      description: `Updated scheduled broadcast '${nextTitle || id}'`,
      targetType: "broadcast",
      targetId: id,
      metadata: { title: nextTitle, scheduledAt: nextScheduledAt },
      condition: { sql: "changes() = 1", bindings: [] },
    });
    const results = await db.batch([updateStmt, auditStmt]);
    if ((results[0]?.meta?.changes ?? 0) !== 1) {
      return c.json({ success: false, error: "Broadcast could not be updated; it may already have been sent or cancelled" }, 409);
    }
    return c.json({
      success: true,
      data: { id, title: nextTitle, message: nextMessage, scheduledAt: nextScheduledAt, sentAt: nextScheduledAt, status: "scheduled", updatedAt: now },
    });
  }

  // Already-sent broadcast edit (reject schedule time changes on already-sent posts)
  if ((body as any).scheduledAt !== undefined && (body as any).scheduledAt !== null) {
    return c.json({ success: false, error: "Only pending scheduled broadcasts can change schedule time" }, 409);
  }
  const updateStmt = hasSchedule
    ? db
        .prepare("UPDATE notifications SET title = ?, message = ?, updated_at = ? WHERE id = ?")
        .bind(nextTitle, nextMessage, now, id)
    : db
        .prepare("UPDATE notifications SET title = ?, message = ? WHERE id = ?")
        .bind(nextTitle, nextMessage, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BROADCAST_EDITED",
    description: `Edited broadcast '${nextTitle || nextMessage.slice(0, 40) || id}'`,
    targetType: "broadcast",
    targetId: id,
    metadata: { title: nextTitle, messageLength: nextMessage.length },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const results = await db.batch([updateStmt, auditStmt]);
  if ((results[0]?.meta?.changes ?? 0) !== 1) {
    return c.json({ success: false, error: "Broadcast could not be updated" }, 409);
  }
  return c.json({
    success: true,
    data: {
      id,
      title: nextTitle,
      message: nextMessage,
      sentAt: Number(existing.sent_at || 0),
      status: "sent",
      updatedAt: now,
    },
  });
});

// POST /api/broadcasts/:id/pin - Pin or unpin an Announcement post (Admin)
broadcastRoutes.post("/:id/pin", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const body = await c.req.json().catch(() => ({}));
  if (!id || id.length > 128) {
    return c.json({ success: false, error: "Invalid broadcast ID" }, 400);
  }
  const db = c.env.DB;
  const { hasPinned } = await getNotificationColumnFlags(db);
  if (!hasPinned) {
    return c.json({ success: false, error: "Broadcast pinning requires migration 0045" }, 503);
  }
  const existing = await db.prepare("SELECT id, title, message, is_pinned FROM notifications WHERE id = ?").bind(id).first<any>();
  if (!existing) {
    return c.json({ success: false, error: "Broadcast not found" }, 404);
  }
  const nextPinned = typeof (body as any)?.pinned === "boolean"
    ? Boolean((body as any).pinned)
    : !Boolean(existing.is_pinned);

  const stmts: D1PreparedStatement[] = [];
  if (nextPinned) {
    stmts.push(db.prepare("UPDATE notifications SET is_pinned = 0 WHERE is_pinned = 1 AND id != ?").bind(id));
  }
  stmts.push(db.prepare("UPDATE notifications SET is_pinned = ? WHERE id = ?").bind(nextPinned ? 1 : 0, id));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: nextPinned ? "BROADCAST_PINNED" : "BROADCAST_UNPINNED",
    description: `${nextPinned ? "Pinned" : "Unpinned"} broadcast '${String(existing.title || existing.message || id).slice(0, 48)}'`,
    targetType: "broadcast",
    targetId: id,
    metadata: { isPinned: nextPinned },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  stmts.push(auditStmt);
  await db.batch(stmts);

  return c.json({ success: true, data: { id, isPinned: nextPinned } });
});

// POST /api/broadcasts/:id/react - Toggle signed-in user's emoji reaction on a broadcast
broadcastRoutes.post("/:id/react", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const id = c.req.param("id");
  const body = await c.req.json().catch(() => null);
  const rawEmoji = body && typeof body === "object" && !Array.isArray(body) ? (body as any).emoji : undefined;
  const emoji = typeof rawEmoji === "string" ? rawEmoji.trim() : "";
  if (!id || id.length > 128 || !emoji || emoji.length > 16 || /\s/.test(emoji)) {
    return c.json({ success: false, error: "Provide a valid reaction emoji" }, 400);
  }
  const db = c.env.DB;
  const { hasSchedule, hasReactionsTable } = await getNotificationColumnFlags(db);
  if (!hasReactionsTable) {
    return c.json({ success: false, error: "Broadcast reactions require migration 0045" }, 503);
  }
  const existing = await db.prepare("SELECT id, status FROM notifications WHERE id = ?").bind(id).first<any>();
  if (!existing || (hasSchedule && existing.status && existing.status !== "sent")) {
    return c.json({ success: false, error: "Broadcast not found" }, 404);
  }

  const current = await db
    .prepare("SELECT emoji FROM broadcast_reactions WHERE broadcast_id = ? AND user_id = ?")
    .bind(id, user.uid)
    .first<{ emoji?: string }>();

  let myReaction = "";
  if (current && current.emoji === emoji) {
    await db.prepare("DELETE FROM broadcast_reactions WHERE broadcast_id = ? AND user_id = ?").bind(id, user.uid).run();
    myReaction = "";
  } else {
    await db
      .prepare(
        "INSERT OR REPLACE INTO broadcast_reactions (broadcast_id, user_id, emoji, created_at) VALUES (?, ?, ?, ?)"
      )
      .bind(id, user.uid, emoji, Date.now())
      .run();
    myReaction = emoji;
  }

  const { countsById } = await loadBroadcastReactionsMap(db, [id], user.uid);
  return c.json({
    success: true,
    data: {
      id,
      reactions: countsById.get(id) || {},
      myReaction,
    },
  });
});

// POST /api/broadcasts/:id/cancel - Cancel a pending scheduled broadcast before send
broadcastRoutes.post("/:id/cancel", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const db = c.env.DB;
  if (!id || id.length > 128) {
    return c.json({ success: false, error: "Invalid broadcast ID" }, 400);
  }
  const { hasSchedule } = await getNotificationColumnFlags(db);
  if (!hasSchedule) {
    return c.json({ success: false, error: "Scheduled broadcasts require migration 0039" }, 503);
  }
  const now = Date.now();
  const cancelStmt = db
    .prepare("UPDATE notifications SET status = 'cancelled', updated_at = ? WHERE id = ? AND status = 'scheduled'")
    .bind(now, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BROADCAST_CANCELLED",
    description: `Cancelled scheduled broadcast '${id}'`,
    targetType: "broadcast",
    targetId: id,
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const results = await db.batch([cancelStmt, auditStmt]);
  if ((results[0]?.meta?.changes ?? 0) !== 1) {
    return c.json({ success: false, error: "Pending scheduled broadcast not found or already processed" }, 409);
  }
  return c.json({ success: true, data: { id, status: "cancelled", updatedAt: now } });
});

// DELETE /api/broadcasts/:id - Delete single broadcast (Admin)
broadcastRoutes.delete("/:id", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const db = c.env.DB;

  if (!id || id.length > 128) {
    return c.json({ success: false, error: "Invalid broadcast ID" }, 400);
  }
  const { hasMedia } = await getNotificationColumnFlags(db);
  const existingMedia = hasMedia
    ? await db.prepare("SELECT media_key FROM notifications WHERE id = ?").bind(id).first<{ media_key?: string | null }>()
    : null;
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
  const mediaKey = String(existingMedia?.media_key || "").trim();
  if (mediaKey) {
    try { await new AssetStorage(c.env).deleteFiles([mediaKey]); } catch {}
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
  const { hasMedia } = await getNotificationColumnFlags(db);
  const placeholders = ids.map(() => "?").join(",");
  let mediaKeys: string[] = [];
  if (hasMedia) {
    try {
      const { results: mediaRows } = await db
        .prepare(`SELECT media_key FROM notifications WHERE id IN (${placeholders}) AND media_key != ''`)
        .bind(...(ids as string[]))
        .all<{ media_key?: string | null }>();
      mediaKeys = (mediaRows || [])
        .map((r) => String(r?.media_key || "").trim())
        .filter(Boolean);
    } catch {}
  }
  const statements = ids.map((id) => db.prepare("DELETE FROM notifications WHERE id = ?").bind(id));

  // A single D1 batch makes the entire request atomic: no partially deleted
  // chunks, and no successful destructive mutation without a Recent Actions log.
  // The audit describes requested IDs; only the response reports actual changes.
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
  if (mediaKeys.length > 0) {
    try { await new AssetStorage(c.env).deleteFiles(mediaKeys); } catch {}
  }
  return c.json({ success: true, count: deletedCount, data: { count: deletedCount, requested: ids.length } });
});
