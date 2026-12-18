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
  isPublicAllAudience,
  isRoomPinActive,
  isUserEligibleForAudience,
  normalizeAudienceInput,
  resolveStudentAudienceContext,
} from "../util/audience";
import { dispatchRoomMessagePush } from "../util/fcmPush";
import {
  MAX_AVATAR_BYTES,
  buildAvatarProxyUrl,
  detectAvatarImage,
  extractStorageAvatarKey,
} from "../util/avatarMedia";
import { serveCachedStorageMedia } from "../util/mediaCache";
import { getActiveEmojiPlacements } from "./emoji";

export const broadcastRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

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

export async function fetchBroadcastsPayload(
  db: D1Database,
  env: Env,
  user: AuthUser | undefined,
  options?: { limit?: number; preloadedPlacements?: Map<string, EmojiPlacementPublic> }
) {
  const limit = Math.min(100, Math.max(1, options?.limit ?? 100));
  const now = Date.now();
  const canSendBroadcasts = user?.isAdmin === true &&
    (await getAdminPermissions(db, user.email, env))?.rights.includes("send_broadcasts") === true;
  const audienceCtx = await resolveStudentAudienceContext(db, user, canSendBroadcasts, now);

  let results: NotificationRow[] | undefined;
  if (canSendBroadcasts) {
    const res = await db
      .prepare("SELECT * FROM notifications ORDER BY CASE WHEN status = 'scheduled' THEN 0 ELSE 1 END ASC, sent_at DESC LIMIT ?")
      .bind(limit)
      .all<NotificationRow>();
    results = res.results;
  } else {
    const tierMatches = audienceCtx.isPremium
      ? ["premium only", "premium users", "premium"]
      : ["free only", "free users", "free"];
    const examIds = Array.from(audienceCtx.examIds).slice(0, 60);
    const examPlaceholders = examIds.map(() => "?").join(", ");
    const specificExamSql =
      examIds.length > 0
        ? `OR (LOWER(TRIM(target_category)) = 'specific exam' AND TRIM(COALESCE(target_exam_id, '')) IN (${examPlaceholders}))`
        : "";
    const studentQuery = `
      SELECT * FROM notifications
      WHERE (status IS NULL OR status = '' OR status = 'sent')
        AND (
          target_category IS NULL
          OR TRIM(target_category) = ''
          OR LOWER(TRIM(target_category)) IN ('all users', 'all students', 'all')
          OR LOWER(TRIM(target_category)) IN (?, ?, ?)
          ${specificExamSql}
        )
      ORDER BY sent_at DESC
      LIMIT ?`;
    try {
      const res = await db
        .prepare(studentQuery)
        .bind(...tierMatches, ...examIds, Math.min(250, limit * 2))
        .all<NotificationRow>();
      results = res.results;
    } catch {
      // Minimal test fixtures missing target_exam_id still filter safely in JS below.
      const res = await db
        .prepare("SELECT * FROM notifications WHERE (status IS NULL OR status = '' OR status = 'sent') ORDER BY sent_at DESC LIMIT ?")
        .bind(Math.min(250, limit * 3))
        .all<NotificationRow>();
      results = res.results;
    }
  }

  // Server-enforced audience targeting: filter strictly before serialization
  const eligible = (canSendBroadcasts
    ? (results || [])
    : (results || []).filter(
        (r: any) => (!r.status || r.status === "sent") && isUserEligibleForAudience(r, audienceCtx)
      )
  ).slice(0, limit);

  let broadcastPlacements = options?.preloadedPlacements ?? new Map<string, EmojiPlacementPublic>();
  if (!options?.preloadedPlacements) {
    try {
      const placements = await getActiveEmojiPlacements(db, env);
      broadcastPlacements = placements.broadcastPlacements;
    } catch {}
  }

  const { countsById, myById } = eligible.length > 0
    ? await loadBroadcastReactionsMap(db, eligible.map((r: any) => String(r.id)), user?.uid)
    : { countsById: new Map<string, Record<string, number>>(), myById: new Map<string, string>() };

  return eligible.map((r: any) => {
    const rawPinned = Boolean(r.is_pinned);
    const pinnedUntil = Number(r.pinned_until || 0);
    const activePinned = rawPinned && isRoomPinActive(1, pinnedUntil, now);
    return {
      id: r.id,
      title: typeof r.title === "string" ? r.title : "",
      message: typeof r.message === "string" ? r.message : "",
      sentAt: r.sent_at,
      ...(canSendBroadcasts ? { sentBy: r.sent_by } : {}),
      type: r.type,
      targetCategory: r.target_category || "All Users",
      targetExamId: r.target_exam_id || "",
      isSilent: Boolean(r.is_silent),
      isPinned: activePinned,
      pinnedUntil: activePinned ? pinnedUntil : 0,
      ...(Number(r.room_msg_id || 0) > 0 ? { roomMsgId: Number(r.room_msg_id) } : {}),
      reactions: countsById.get(String(r.id)) || {},
      myReaction: myById.get(String(r.id)) || "",
      status: r.status || "sent",
      scheduledAt: Number(r.scheduled_at || 0),
      updatedAt: Number(r.updated_at || 0),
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
    };
  });
}

// GET /api/broadcasts - List broadcast notifications
broadcastRoutes.get("/", async (c) => {
  const db = c.env.DB;
  const rawLimit = c.req.query("limit");
  if (rawLimit !== undefined && !/^[1-9][0-9]{0,5}$/.test(rawLimit)) {
    return c.json({ success: false, error: "limit must be a positive integer" }, 400);
  }
  const limit = Math.min(100, rawLimit === undefined ? 100 : Number(rawLimit));
  const list = await fetchBroadcastsPayload(db, c.env, c.get("user"), { limit });
  return c.json({ success: true, data: list });
});

// GET /api/broadcasts/:id/media - Asset reader enforcing audience targeting
broadcastRoutes.get("/:id/media", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const row = await db.prepare("SELECT * FROM notifications WHERE id = ?").bind(id).first<NotificationRow>();
  if (!row) {
    return c.json({ success: false, error: "Broadcast media not found" }, 404);
  }
  const user = c.get("user");
  const canSendBroadcasts = user?.isAdmin === true &&
    (await getAdminPermissions(db, user.email, c.env))?.rights.includes("send_broadcasts") === true;
  if ((row as any).status === "scheduled" && !canSendBroadcasts) {
    return c.json({ success: false, error: "Broadcast media not found" }, 404);
  }
  if (!isPublicAllAudience(row) && !canSendBroadcasts) {
    const audienceCtx = await resolveStudentAudienceContext(db, user, false);
    if (!isUserEligibleForAudience(row, audienceCtx)) {
      return c.json({ success: false, error: "Access denied for targeted announcement media" }, 403);
    }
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

async function getNotificationsTableCols(db: D1Database): Promise<Set<string>> {
  try {
    const { results } = await db.prepare("PRAGMA table_info(notifications)").all<{ name?: string }>();
    return new Set((results || []).map((r) => String(r?.name || "").trim().toLowerCase()).filter(Boolean));
  } catch {
    return new Set<string>();
  }
}

async function hasCanonicalAnnouncementsRoom(db: D1Database): Promise<boolean> {
  try {
    const [tbl, room] = await Promise.all([
      db.prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'eve_room_messages' LIMIT 1").first(),
      db.prepare("SELECT 1 FROM eve_rooms WHERE id = 'announcements' LIMIT 1").first().catch(() => null),
    ]);
    return Boolean(tbl && room);
  } catch {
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
      targetExamId: getStr("targetExamId") ?? getStr("target_exam_id"),
      isSilent: getStr("isSilent") === "true" || getStr("isSilent") === "1",
      pinned: getStr("pinned") === "true" || getStr("pinned") === "1",
      pinnedUntil: getStr("pinnedUntil") ? Number(getStr("pinnedUntil")) : 0,
      scheduledAt: getStr("scheduledAt"),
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
  const targetExamInput = body.targetExamId ?? body.target_exam_id;
  if (targetExamInput !== undefined && targetExamInput !== null && typeof targetExamInput !== "string") {
    return c.json({ success: false, error: "Invalid targetExamId" }, 400);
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
  const audienceCheck = normalizeAudienceInput(rawTarget, targetExamInput);
  if (!audienceCheck.valid) {
    return c.json({ success: false, error: audienceCheck.error || "Invalid audience target" }, 422);
  }
  const targetCategory = audienceCheck.targetCategory;
  const targetExamId = audienceCheck.targetExamId;
  const isSilent = body.isSilent === true || body.isSilent === 1 || body.isSilent === "true" ? 1 : 0;

  const db = c.env.DB;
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
  const status = isScheduledFuture ? "scheduled" : "sent";
  const effectiveSentAt = isScheduledFuture ? scheduledAt : now;

  let pinned = false;
  let pinnedUntil = 0;
  if (!isScheduledFuture && (body.pinned === true || body.pinned === 1 || body.pinned === "true")) {
    pinned = true;
    const rawPinnedUntil = Number(body.pinnedUntil || 0);
    if (body.pinnedUntil !== undefined && body.pinnedUntil !== null && body.pinnedUntil !== 0 && (!Number.isSafeInteger(rawPinnedUntil) || rawPinnedUntil <= now)) {
      return c.json({ success: false, error: "pinnedUntil must be a future timestamp" }, 400);
    }
    if (rawPinnedUntil > now) {
      pinnedUntil = rawPinnedUntil;
    } else if (Number(body.pinDurationHours || 0) > 0) {
      pinnedUntil = now + Math.round(Number(body.pinDurationHours) * 3_600_000);
    }
  }

  let uploadedImageUrl = "";
  let uploadedMediaKey = "";
  const storage = imageBytes !== null ? new AssetStorage(c.env) : null;
  if (imageBytes !== null) {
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

  const [notifCols, hasRooms] = await Promise.all([
    getNotificationsTableCols(db),
    hasCanonicalAnnouncementsRoom(db),
  ]);
  const hasPack2Cols =
    notifCols.has("is_silent") &&
    notifCols.has("pinned_until") &&
    notifCols.has("room_msg_id") &&
    notifCols.has("target_exam_id");
  const cfg = hasRooms ? await readAppConfig(db).catch(() => null) : null;
  const senderName = cfg?.announcementChannelName || "Announcements";

  const combinedText = title && message
    ? `${title}\n\n${message}`
    : (title || message || "");
  const mediaType = uploadedImageUrl
    ? "photo"
    : stickerDocId
      ? "sticker"
      : "";
  const mediaMeta: Record<string, any> = {};
  if (uploadedMediaKey) mediaMeta.mediaKey = uploadedMediaKey;
  if (stickerDocId) {
    mediaMeta.stickerDocId = stickerDocId;
    mediaMeta.stickerAccessHash = stickerAccessHash;
    mediaMeta.stickerDcId = stickerDcId;
    mediaMeta.stickerEmoji = stickerEmoji;
    if (stickerSetId) mediaMeta.stickerSetId = stickerSetId;
    if (stickerSetAccessHash) mediaMeta.stickerSetAccessHash = stickerSetAccessHash;
    if (stickerMimeType) mediaMeta.stickerMimeType = stickerMimeType;
  }

  try {
    const cols = [
      "id",
      "title",
      "message",
      "sent_at",
      "sent_by",
      "type",
      "target_category",
      "sticker_doc_id",
      "sticker_access_hash",
      "sticker_dc_id",
      "sticker_emoji",
      "sticker_set_id",
      "sticker_set_access_hash",
      "sticker_mime_type",
      "scheduled_at",
      "status",
      "updated_at",
      "image_url",
      "media_key",
      ...(hasPack2Cols ? ["is_silent", "is_pinned", "pinned_until", "target_exam_id"] : []),
    ];
    const vals: any[] = [
      id,
      title,
      message,
      effectiveSentAt,
      user.email,
      type,
      targetCategory,
      stickerDocId,
      stickerAccessHash,
      stickerDcId,
      stickerEmoji,
      stickerSetId,
      stickerSetAccessHash,
      stickerMimeType,
      scheduledAt,
      status,
      now,
      uploadedImageUrl,
      uploadedMediaKey,
      ...(hasPack2Cols ? [isSilent, pinned ? 1 : 0, pinnedUntil, targetExamId] : []),
    ];
    const placeholders = cols.map(() => "?").join(", ");
    const stmts: D1PreparedStatement[] = [];
    if (pinned) {
      stmts.push(db.prepare("UPDATE notifications SET is_pinned = 0, pinned_until = 0 WHERE is_pinned = 1"));
    }
    stmts.push(db.prepare(`INSERT INTO notifications (${cols.join(", ")}) VALUES (${placeholders})`).bind(...vals));
    const insertIdx = stmts.length - 1;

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
        targetExamId,
        isSilent: Boolean(isSilent),
        pinned,
        pinnedUntil,
        hasSticker: Boolean(stickerDocId),
        hasImage: Boolean(uploadedImageUrl),
        status,
        scheduledAt,
      },
    });
    stmts.push(auditStmt);
    const auditIdx = stmts.length - 1;

    if (hasRooms) {
      stmts.push(
        db
          .prepare(
            `INSERT INTO eve_room_messages (
               room_id, sender_uid, sender_name, text, entities_json, reply_to_msg_id,
               media_type, media_url, media_meta_json, poll_json,
               views_count, is_silent, scheduled_at, status, edited_at, grouped_id, thread_top_msg_id,
               target_category, target_exam_id, legacy_broadcast_id, created_at
             ) VALUES ('announcements', ?, ?, ?, '[]', 0, ?, ?, ?, '', 0, ?, ?, ?, 0, 0, 0, ?, ?, ?, ?)`
          )
          .bind(
            user.uid || user.email || "admin",
            senderName,
            combinedText,
            mediaType,
            uploadedImageUrl,
            JSON.stringify(mediaMeta),
            isSilent,
            scheduledAt,
            status,
            targetCategory,
            targetExamId,
            id,
            effectiveSentAt
          )
      );
      if (hasPack2Cols) {
        stmts.push(
          db
            .prepare(
              "UPDATE notifications SET room_msg_id = COALESCE((SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? LIMIT 1), 0) WHERE id = ?"
            )
            .bind(id, id)
        );
      }
      if (!isScheduledFuture) {
        stmts.push(
          db
            .prepare(
              "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_created', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? LIMIT 1"
            )
            .bind(
              JSON.stringify({
                mediaType,
                isSilent: Boolean(isSilent),
                targetCategory,
                targetExamId,
                bridgedFromBroadcast: id,
              }),
              now,
              id
            ),
          db.prepare("UPDATE eve_rooms SET updated_at = ? WHERE id = 'announcements'").bind(now)
        );
        if (pinned) {
          stmts.push(
            db
              .prepare(
                "UPDATE eve_rooms SET pinned_msg_id = COALESCE((SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? LIMIT 1), 0), pinned_until = ?, updated_at = ? WHERE id = 'announcements'"
              )
              .bind(id, pinnedUntil, now)
          );
        }
      }
    }

    const results = await db.batch(stmts);
    if (results[insertIdx]?.meta?.changes !== 1 || results[auditIdx]?.meta?.changes !== 1) {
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
    return c.json({
      success: false, error: "Broadcast publication is unconfirmed; refresh before retrying"
    }, 503);
  }

  let roomMsgId = 0;
  if (hasRooms) {
    const bridged = await db
      .prepare("SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? LIMIT 1")
      .bind(id)
      .first<{ id: number }>()
      .catch(() => null);
    roomMsgId = Number(bridged?.id || 0);
    if (!isScheduledFuture && !isSilent && roomMsgId > 0) {
      const pushPromise = dispatchRoomMessagePush(c.env, {
        roomId: "announcements",
        roomTitle: senderName,
        msgId: roomMsgId,
        previewText: combinedText,
        mediaType,
        isSilent: false,
        targetCategory,
        targetExamId,
      }).catch(() => {});
      try {
        if (c.executionCtx && typeof c.executionCtx.waitUntil === "function") {
          c.executionCtx.waitUntil(pushPromise);
        } else {
          await pushPromise;
        }
      } catch {
        await pushPromise;
      }
    }
  }

  return c.json({
    success: true,
    data: {
      id,
      ...(roomMsgId > 0 ? { roomMsgId } : {}),
      title,
      message,
      sentAt: effectiveSentAt,
      status,
      scheduledAt,
      updatedAt: now,
      targetCategory,
      targetExamId,
      isSilent: Boolean(isSilent),
      isPinned: pinned,
      pinnedUntil,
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
  const existing = await db.prepare("SELECT * FROM notifications WHERE id = ?").bind(id).first<any>();
  if (!existing) {
    return c.json({ success: false, error: "Broadcast not found" }, 404);
  }
  const currentStatus = String(existing.status || "sent");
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

  const hasRooms = await hasCanonicalAnnouncementsRoom(db);
  const combinedText = nextTitle && nextMessage
    ? `${nextTitle}\n\n${nextMessage}`
    : (nextTitle || nextMessage || "");

  if (currentStatus === "scheduled") {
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
    const stmts: D1PreparedStatement[] = [updateStmt, auditStmt];
    if (hasRooms) {
      stmts.push(
        db
          .prepare(
            "UPDATE eve_room_messages SET text = ?, scheduled_at = ?, created_at = ?, edited_at = ? WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status = 'scheduled'"
          )
          .bind(combinedText, nextScheduledAt, nextScheduledAt, now, id)
      );
    }
    const results = await db.batch(stmts);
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
  const updateStmt = db
    .prepare("UPDATE notifications SET title = ?, message = ?, updated_at = ? WHERE id = ?")
    .bind(nextTitle, nextMessage, now, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BROADCAST_EDITED",
    description: `Edited broadcast '${nextTitle || nextMessage.slice(0, 40) || id}'`,
    targetType: "broadcast",
    targetId: id,
    metadata: { title: nextTitle, messageLength: nextMessage.length },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const stmts: D1PreparedStatement[] = [updateStmt, auditStmt];
  if (hasRooms) {
    stmts.push(
      db
        .prepare(
          "UPDATE eve_room_messages SET text = ?, edited_at = ? WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status = 'sent'"
        )
        .bind(combinedText, now, id),
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_edited', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status = 'sent' LIMIT 1"
        )
        .bind(JSON.stringify({ editedAt: now }), now, id)
    );
  }
  const results = await db.batch(stmts);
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

// POST /api/broadcasts/:id/pin - Pin or unpin an Announcement post (Admin) with optional expiry
broadcastRoutes.post("/:id/pin", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const body = await c.req.json().catch(() => ({}));
  if (!id || id.length > 128) {
    return c.json({ success: false, error: "Invalid broadcast ID" }, 400);
  }
  const db = c.env.DB;
  const existing = await db.prepare("SELECT id, title, message, is_pinned, status, room_msg_id FROM notifications WHERE id = ?").bind(id).first<any>();
  if (!existing) {
    return c.json({ success: false, error: "Broadcast not found" }, 404);
  }
  if (existing.status && existing.status !== "sent") {
    return c.json({ success: false, error: "Scheduled or cancelled announcements cannot be pinned" }, 409);
  }
  const now = Date.now();
  const nextPinned = typeof (body as any)?.pinned === "boolean"
    ? Boolean((body as any).pinned)
    : !Boolean(existing.is_pinned);

  let pinnedUntil = 0;
  if (nextPinned) {
    if ((body as any)?.pinnedUntil !== undefined && (body as any)?.pinnedUntil !== null && Number((body as any).pinnedUntil) !== 0) {
      const parsedUntil = Number((body as any).pinnedUntil);
      if (!Number.isSafeInteger(parsedUntil) || parsedUntil <= now) {
        return c.json({ success: false, error: "pinnedUntil must be a future timestamp" }, 400);
      }
      pinnedUntil = parsedUntil;
    } else if ((body as any)?.durationHours !== undefined && Number((body as any).durationHours) > 0) {
      pinnedUntil = now + Math.round(Number((body as any).durationHours) * 3_600_000);
    } else if ((body as any)?.durationSeconds !== undefined && Number((body as any).durationSeconds) > 0) {
      pinnedUntil = now + Math.round(Number((body as any).durationSeconds) * 1_000);
    }
  }

  const [cols, hasRooms] = await Promise.all([
    getNotificationsTableCols(db),
    hasCanonicalAnnouncementsRoom(db),
  ]);
  const hasPinnedUntilCol = cols.has("pinned_until");

  const stmts: D1PreparedStatement[] = [];
  if (nextPinned) {
    stmts.push(
      db.prepare(
        hasPinnedUntilCol
          ? "UPDATE notifications SET is_pinned = 0, pinned_until = 0 WHERE is_pinned = 1 AND id != ?"
          : "UPDATE notifications SET is_pinned = 0 WHERE is_pinned = 1 AND id != ?"
      ).bind(id)
    );
  }
  stmts.push(
    hasPinnedUntilCol
      ? db.prepare("UPDATE notifications SET is_pinned = ?, pinned_until = ? WHERE id = ?").bind(nextPinned ? 1 : 0, pinnedUntil, id)
      : db.prepare("UPDATE notifications SET is_pinned = ? WHERE id = ?").bind(nextPinned ? 1 : 0, id)
  );
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: nextPinned ? "BROADCAST_PINNED" : "BROADCAST_UNPINNED",
    description: `${nextPinned ? "Pinned" : "Unpinned"} broadcast '${String(existing.title || existing.message || id).slice(0, 48)}'`,
    targetType: "broadcast",
    targetId: id,
    metadata: { isPinned: nextPinned, pinnedUntil },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  stmts.push(auditStmt);

  if (hasRooms) {
    if (nextPinned) {
      stmts.push(
        db
          .prepare(
            "UPDATE eve_rooms SET pinned_msg_id = COALESCE((SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status = 'sent' LIMIT 1), 0), pinned_until = ?, updated_at = ? WHERE id = 'announcements'"
          )
          .bind(id, pinnedUntil, now),
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_pinned', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status = 'sent' LIMIT 1"
          )
          .bind(JSON.stringify({ pinned: true, pinnedUntil }), now, id)
      );
    } else {
      stmts.push(
        db
          .prepare(
            "UPDATE eve_rooms SET pinned_msg_id = CASE WHEN pinned_msg_id = COALESCE((SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? LIMIT 1), -1) THEN 0 ELSE pinned_msg_id END, pinned_until = 0, updated_at = ? WHERE id = 'announcements'"
          )
          .bind(id, now),
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_pinned', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? LIMIT 1"
          )
          .bind(JSON.stringify({ pinned: false, pinnedUntil: 0 }), now, id)
      );
    }
  }

  await db.batch(stmts);
  return c.json({ success: true, data: { id, isPinned: nextPinned, pinnedUntil } });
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
  const existing = await db.prepare("SELECT * FROM notifications WHERE id = ?").bind(id).first<any>();
  if (!existing || (existing.status && existing.status !== "sent")) {
    return c.json({ success: false, error: "Broadcast not found" }, 404);
  }
  const audienceCtx = await resolveStudentAudienceContext(db, user, user.isAdmin === true);
  if (!isUserEligibleForAudience(existing, audienceCtx)) {
    return c.json({ success: false, error: "You do not have access to this announcement" }, 403);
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
  const now = Date.now();
  const hasRooms = await hasCanonicalAnnouncementsRoom(db);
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
  const stmts: D1PreparedStatement[] = [cancelStmt, auditStmt];
  if (hasRooms) {
    stmts.push(
      db
        .prepare("UPDATE eve_room_messages SET status = 'deleted', edited_at = ? WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status = 'scheduled'")
        .bind(now, id)
    );
  }
  const results = await db.batch(stmts);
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
  const now = Date.now();

  if (!id || id.length > 128) {
    return c.json({ success: false, error: "Invalid broadcast ID" }, 400);
  }
  const [existingMedia, hasRooms] = await Promise.all([
    db
      .prepare("SELECT media_key FROM notifications WHERE id = ?")
      .bind(id)
      .first<{ media_key?: string | null }>(),
    hasCanonicalAnnouncementsRoom(db),
  ]);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BROADCAST_DELETED",
    description: `Deleted broadcast '${id}'`,
    targetType: "broadcast",
    targetId: id,
    condition: { sql: "EXISTS(SELECT 1 FROM notifications WHERE id = ?)", bindings: [id] },
  });
  const deleteStmt = db.prepare("DELETE FROM notifications WHERE id = ?").bind(id);
  const stmts: D1PreparedStatement[] = [auditStmt, deleteStmt];
  if (hasRooms) {
    stmts.push(
      db
        .prepare(
          "UPDATE eve_rooms SET pinned_msg_id = 0, pinned_until = 0, updated_at = ? WHERE id = 'announcements' AND pinned_msg_id IN (SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ?)"
        )
        .bind(now, id),
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_deleted', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status = 'sent'"
        )
        .bind(JSON.stringify({ deletedAt: now }), now, id),
      db
        .prepare("UPDATE eve_room_messages SET status = 'deleted', edited_at = ? WHERE room_id = 'announcements' AND legacy_broadcast_id = ? AND status != 'deleted'")
        .bind(now, id)
    );
  }
  const results = await db.batch(stmts);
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
  const now = Date.now();
  const placeholders = ids.map(() => "?").join(",");
  let mediaKeys: string[] = [];
  try {
    const { results: mediaRows } = await db
      .prepare(`SELECT media_key FROM notifications WHERE id IN (${placeholders}) AND media_key != ''`)
      .bind(...(ids as string[]))
      .all<{ media_key?: string | null }>();
    mediaKeys = (mediaRows || [])
      .map((r) => String(r?.media_key || "").trim())
      .filter(Boolean);
  } catch {}
  const hasRooms = await hasCanonicalAnnouncementsRoom(db);
  const statements = ids.map((id) => db.prepare("DELETE FROM notifications WHERE id = ?").bind(id));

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
  const roomCleanupStmts: D1PreparedStatement[] = hasRooms
    ? [
        db
          .prepare(
            `UPDATE eve_rooms SET pinned_msg_id = 0, pinned_until = 0, updated_at = ?
             WHERE id = 'announcements' AND pinned_msg_id IN (
               SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_broadcast_id IN (${placeholders})
             )`
          )
          .bind(now, ...(ids as string[])),
        db
          .prepare(
            `INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at)
             SELECT 'announcements', 'message_deleted', id, ?, ?
             FROM eve_room_messages
             WHERE room_id = 'announcements' AND legacy_broadcast_id IN (${placeholders}) AND status = 'sent'`
          )
          .bind(JSON.stringify({ deletedAt: now }), now, ...(ids as string[])),
        db
          .prepare(
            `UPDATE eve_room_messages SET status = 'deleted', edited_at = ?
             WHERE room_id = 'announcements' AND legacy_broadcast_id IN (${placeholders}) AND status != 'deleted'`
          )
          .bind(now, ...(ids as string[])),
      ]
    : [];
  const results = await db.batch([auditStmt, ...statements, ...roomCleanupStmts]);
  const deletedCount = results.slice(1, 1 + statements.length).reduce(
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
