// ============================================================================
// EVE Rooms Engine (Phase A: Channels, Messages, Reactions, Pins, Polls, Media, Delta Sync)
// 100% EVE Backend — zero dependency on real Telegram channels/chats.
// ============================================================================

import { Context, Hono } from "hono";
import { getAdminPermissions } from "../auth";
import { AssetStorage } from "../storage";
import { MAX_TELEGRAM_MEDIA_BYTES } from "../telegramMediaVault";
import { AuthUser, Env, EveRoomEventRow, EveRoomMessageRow, EveRoomRow } from "../types";
import { readAppConfig } from "../util/appConfig";
import { prepareAdminAuditLog } from "../util/auditLog";
import { buildAvatarProxyUrl, detectAvatarImage, extractStorageAvatarKey } from "../util/avatarMedia";
import { getReadDb } from "../util/d1Session";
import { dispatchRoomMessagePush } from "../util/fcmPush";
import { serveCachedStorageMedia } from "../util/mediaCache";

export const roomRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

const VALID_MEDIA_TYPES = new Set([
  "",
  "photo",
  "video",
  "file",
  "voice",
  "sticker",
  "poll",
  "webpage",
]);

const ALLOWED_GENERIC_MIME_MAP: Record<string, string> = {
  "image/jpeg": "jpg",
  "image/jpg": "jpg",
  "image/png": "png",
  "image/webp": "webp",
  "image/gif": "gif",
  "video/mp4": "mp4",
  "video/webm": "webm",
  "audio/ogg": "ogg",
  "audio/opus": "ogg",
  "audio/mpeg": "mp3",
  "audio/mp4": "m4a",
  "application/pdf": "pdf",
  "application/x-tgsticker": "tgs",
  "application/json": "json",
  "application/octet-stream": "bin",
};

const SEQ_VS_TS_THRESHOLD = 1_000_000_000_000;

export interface NormalizedRoomPoll {
  question: string;
  options: string[];
  isQuiz: boolean;
  correctOptionIndex: number;
  explanation: string;
  anonymous: boolean;
  multipleChoice: boolean;
  closed: boolean;
}

function parsePositiveInt(raw: string | undefined): number | null {
  if (raw === undefined || !/^[1-9][0-9]{0,15}$/.test(raw)) return null;
  const val = Number(raw);
  return Number.isSafeInteger(val) && val > 0 ? val : null;
}

function parseNonNegativeInt(raw: string | undefined): number | null {
  if (raw === undefined || !/^(0|[1-9][0-9]{0,15})$/.test(raw)) return null;
  const val = Number(raw);
  return Number.isSafeInteger(val) && val >= 0 ? val : null;
}

function safeJsonParse<T>(raw: string | undefined | null, fallback: T): T {
  if (!raw || typeof raw !== "string") return fallback;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return fallback;
  }
}

function sanitizeEntities(raw: unknown): any[] {
  if (!Array.isArray(raw)) return [];
  const out: any[] = [];
  for (const item of raw.slice(0, 200)) {
    if (!item || typeof item !== "object" || Array.isArray(item)) continue;
    const type = typeof (item as any).type === "string" ? (item as any).type.trim().slice(0, 40) : "";
    const offset = Number((item as any).offset);
    const length = Number((item as any).length);
    if (!type || !Number.isSafeInteger(offset) || offset < 0 || !Number.isSafeInteger(length) || length <= 0) {
      continue;
    }
    const entry: Record<string, any> = { type, offset, length };
    if (typeof (item as any).url === "string" && (item as any).url.trim()) {
      entry.url = (item as any).url.trim().slice(0, 500);
    }
    if (typeof (item as any).documentId === "string" && (item as any).documentId.trim()) {
      entry.documentId = (item as any).documentId.trim().slice(0, 64);
    }
    out.push(entry);
  }
  return out;
}

function sanitizeMediaMeta(raw: unknown): Record<string, any> {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return {};
  const src = raw as Record<string, any>;
  const out: Record<string, any> = {};
  for (const [k, v] of Object.entries(src)) {
    const key = String(k || "").trim().slice(0, 64);
    if (!key) continue;
    if (typeof v === "string") out[key] = v.slice(0, 1000);
    else if (typeof v === "number" && Number.isFinite(v)) out[key] = v;
    else if (typeof v === "boolean") out[key] = v;
  }
  return out;
}

function publicMediaMeta(meta: Record<string, any>): Record<string, any> {
  if (!meta || typeof meta !== "object") return {};
  const { mediaKey: _ignored, ...rest } = meta;
  return rest;
}

function validateAndNormalizePoll(raw: unknown): {
  valid: boolean;
  poll: NormalizedRoomPoll | null;
  error?: string;
} {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return { valid: false, poll: null, error: "poll payload must be an object" };
  }
  const src = raw as Record<string, any>;
  const question = typeof src.question === "string" ? src.question.trim() : "";
  const rawOptions = Array.isArray(src.options) ? src.options : [];
  const options = rawOptions
    .map((o) => (typeof o === "string" ? o.trim().slice(0, 100) : ""))
    .filter(Boolean);

  if (!question || question.length > 300) {
    return { valid: false, poll: null, error: "Poll question must be 1 to 300 characters" };
  }
  if (options.length < 2 || options.length > 10) {
    return { valid: false, poll: null, error: "Poll must have between 2 and 10 non-empty options" };
  }

  const isQuiz = src.isQuiz === true;
  let correctOptionIndex = -1;
  if (isQuiz && src.correctOptionIndex !== undefined && src.correctOptionIndex !== null && src.correctOptionIndex !== "") {
    const idx = Number(src.correctOptionIndex);
    if (!Number.isSafeInteger(idx) || (idx !== -1 && (idx < 0 || idx >= options.length))) {
      return { valid: false, poll: null, error: "correctOptionIndex must match a valid poll option" };
    }
    correctOptionIndex = idx;
  }

  const explanation = typeof src.explanation === "string" ? src.explanation.trim().slice(0, 500) : "";
  return {
    valid: true,
    poll: {
      question,
      options,
      isQuiz,
      correctOptionIndex,
      explanation,
      anonymous: src.anonymous !== false,
      multipleChoice: src.multipleChoice === true,
      closed: src.closed === true,
    },
  };
}

function detectRoomMediaFile(
  bytes: Uint8Array,
  declaredMime?: string,
  mediaType?: string
): { mime: string; ext: string } | null {
  if (bytes.length === 0 || bytes.length > MAX_TELEGRAM_MEDIA_BYTES) {
    return null;
  }
  if (mediaType === "photo") {
    return detectAvatarImage(bytes, declaredMime);
  }
  const img = detectAvatarImage(bytes, declaredMime);
  if (img) return img;

  const cleanMime = String(declaredMime || "")
    .split(";")[0]
    .trim()
    .toLowerCase();
  if (cleanMime && ALLOWED_GENERIC_MIME_MAP[cleanMime]) {
    return { mime: cleanMime, ext: ALLOWED_GENERIC_MIME_MAP[cleanMime] };
  }
  if (mediaType === "video") return { mime: "video/mp4", ext: "mp4" };
  if (mediaType === "voice") return { mime: "audio/ogg", ext: "ogg" };
  if (mediaType === "sticker") return { mime: "application/x-tgsticker", ext: "tgs" };
  return { mime: "application/octet-stream", ext: "bin" };
}

async function resolveRoom(db: D1Database, roomIdOrSlug: string): Promise<EveRoomRow | null> {
  const key = String(roomIdOrSlug || "").trim();
  if (!key || key.length > 128) return null;
  return db
    .prepare("SELECT * FROM eve_rooms WHERE id = ? OR slug = ? LIMIT 1")
    .bind(key, key)
    .first<EveRoomRow>();
}

async function canWriteRoom(
  db: D1Database,
  user: AuthUser | undefined,
  env: Env,
  room: EveRoomRow
): Promise<{ allowed: boolean; status: 401 | 403; error?: string }> {
  if (!user?.uid) {
    return { allowed: false, status: 401, error: "Authentication required" };
  }
  if (room.room_type === "channel" || room.room_type === "group" || room.room_type === "direct") {
    if (user.isAdmin !== true) {
      return { allowed: false, status: 403, error: "Admin permissions required for this room" };
    }
    const perms = await getAdminPermissions(db, user.email, env);
    if (!perms?.rights.includes("send_broadcasts")) {
      return { allowed: false, status: 403, error: "Missing send_broadcasts permission" };
    }
    return { allowed: true, status: 403 };
  }
  return { allowed: false, status: 403, error: "Unsupported room type" };
}

async function canManageRoom(db: D1Database, user: AuthUser | undefined, env: Env): Promise<boolean> {
  if (!user?.isAdmin) return false;
  const perms = await getAdminPermissions(db, user.email, env);
  return perms?.rights.includes("send_broadcasts") === true;
}

function buildSyncedRoomDescriptor(
  room: EveRoomRow,
  appConfig: Awaited<ReturnType<typeof readAppConfig>> | null
) {
  const isAnnouncements = room.id === "announcements" || room.slug === "announcements";
  const title = isAnnouncements && appConfig?.announcementChannelName
    ? appConfig.announcementChannelName
    : room.title;
  const avatarUrl = isAnnouncements && appConfig?.announcementChannelAvatarUrl
    ? appConfig.announcementChannelAvatarUrl
    : room.avatar_url;
  const avatarEmoji = isAnnouncements && appConfig?.announcementChannelAvatarEmoji
    ? appConfig.announcementChannelAvatarEmoji
    : room.avatar_emoji;
  return {
    id: room.id,
    slug: room.slug,
    roomType: room.room_type,
    title,
    description: room.description || "",
    avatarUrl: avatarUrl || "",
    avatarEmoji: avatarEmoji || "",
    pinnedMsgId: Number(room.pinned_msg_id || 0),
    settings: safeJsonParse<Record<string, any>>(room.settings_json, {}),
    createdAt: Number(room.created_at || 0),
    updatedAt: Number(room.updated_at || 0),
  };
}

function buildPollSummary(
  pollRaw: string,
  countsByOption: Record<number, number>,
  myVote: number | null,
  canManage: boolean
) {
  if (!pollRaw) return null;
  const parsed = safeJsonParse<NormalizedRoomPoll | null>(pollRaw, null);
  if (!parsed || !Array.isArray(parsed.options) || parsed.options.length < 2) return null;

  const optionCounts: number[] = [];
  let totalVotes = 0;
  for (let i = 0; i < parsed.options.length; i++) {
    const cnt = Number(countsByOption[i] || 0);
    optionCounts.push(cnt);
    totalVotes += cnt;
  }

  const isQuiz = Boolean(parsed.isQuiz);
  const rawCorrect = Number.isSafeInteger(Number(parsed.correctOptionIndex))
    ? Number(parsed.correctOptionIndex)
    : -1;
  const hasValidCorrect = isQuiz && rawCorrect >= 0 && rawCorrect < parsed.options.length;
  const hasVoted = myVote !== null;
  const canRevealAnswer = hasVoted || canManage;

  return {
    question: parsed.question,
    options: parsed.options,
    isQuiz,
    anonymous: parsed.anonymous !== false,
    multipleChoice: Boolean(parsed.multipleChoice),
    closed: Boolean(parsed.closed),
    optionCounts,
    totalVotes,
    myVote,
    correctOptionIndex: hasValidCorrect && canRevealAnswer ? rawCorrect : null,
    isCorrect: hasValidCorrect && hasVoted ? myVote === rawCorrect : null,
    explanation: canRevealAnswer ? (parsed.explanation || "") : "",
  };
}

async function hydrateRoomMessages(
  db: D1Database,
  roomId: string,
  rows: EveRoomMessageRow[],
  viewerUid: string,
  canManage: boolean
) {
  if (rows.length === 0) return [];
  const msgIds = rows.map((r) => Number(r.id));
  const placeholders = msgIds.map(() => "?").join(", ");

  const pollMsgIds = rows.filter((r) => r.media_type === "poll" && r.poll_json).map((r) => Number(r.id));
  const replyIds = Array.from(
    new Set(rows.map((r) => Number(r.reply_to_msg_id || 0)).filter((id) => id > 0))
  );

  const reactionCountsPromise = db
    .prepare(
      `SELECT msg_id, emoji, COUNT(*) as cnt
       FROM eve_room_reactions
       WHERE room_id = ? AND msg_id IN (${placeholders})
       GROUP BY msg_id, emoji`
    )
    .bind(roomId, ...msgIds)
    .all<{ msg_id: number; emoji: string; cnt: number }>();

  const myReactionsPromise = viewerUid
    ? db
        .prepare(
          `SELECT msg_id, emoji
           FROM eve_room_reactions
           WHERE room_id = ? AND msg_id IN (${placeholders}) AND user_id = ?
           ORDER BY created_at ASC`
        )
        .bind(roomId, ...msgIds, viewerUid)
        .all<{ msg_id: number; emoji: string }>()
    : Promise.resolve({ results: [] as Array<{ msg_id: number; emoji: string }> });

  const pollCountsPromise =
    pollMsgIds.length > 0
      ? db
          .prepare(
            `SELECT msg_id, option_index, COUNT(*) as cnt
             FROM eve_room_poll_votes
             WHERE room_id = ? AND msg_id IN (${pollMsgIds.map(() => "?").join(", ")})
             GROUP BY msg_id, option_index`
          )
          .bind(roomId, ...pollMsgIds)
          .all<{ msg_id: number; option_index: number; cnt: number }>()
      : Promise.resolve({ results: [] as Array<{ msg_id: number; option_index: number; cnt: number }> });

  const myVotesPromise =
    pollMsgIds.length > 0 && viewerUid
      ? db
          .prepare(
            `SELECT msg_id, option_index
             FROM eve_room_poll_votes
             WHERE room_id = ? AND msg_id IN (${pollMsgIds.map(() => "?").join(", ")}) AND user_id = ?`
          )
          .bind(roomId, ...pollMsgIds, viewerUid)
          .all<{ msg_id: number; option_index: number }>()
      : Promise.resolve({ results: [] as Array<{ msg_id: number; option_index: number }> });

  const repliesPromise =
    replyIds.length > 0
      ? db
          .prepare(
            `SELECT id, sender_name, text, media_type, status
             FROM eve_room_messages
             WHERE room_id = ? AND id IN (${replyIds.map(() => "?").join(", ")})`
          )
          .bind(roomId, ...replyIds)
          .all<{ id: number; sender_name: string; text: string; media_type: string; status: string }>()
      : Promise.resolve({ results: [] as Array<{ id: number; sender_name: string; text: string; media_type: string; status: string }> });

  const [reactionCountsRes, myReactionsRes, pollCountsRes, myVotesRes, repliesRes] = await Promise.all([
    reactionCountsPromise,
    myReactionsPromise,
    pollCountsPromise,
    myVotesPromise,
    repliesPromise,
  ]);

  const countsByMsg = new Map<number, Record<string, number>>();
  for (const r of reactionCountsRes.results || []) {
    const mid = Number(r.msg_id);
    const em = String(r.emoji || "");
    const cnt = Number(r.cnt || 0);
    if (!em || cnt <= 0) continue;
    let map = countsByMsg.get(mid);
    if (!map) {
      map = {};
      countsByMsg.set(mid, map);
    }
    map[em] = cnt;
  }

  const myReactionsByMsg = new Map<number, string[]>();
  for (const r of myReactionsRes.results || []) {
    const mid = Number(r.msg_id);
    const em = String(r.emoji || "");
    if (!em) continue;
    let list = myReactionsByMsg.get(mid);
    if (!list) {
      list = [];
      myReactionsByMsg.set(mid, list);
    }
    if (!list.includes(em)) list.push(em);
  }

  const pollCountsByMsg = new Map<number, Record<number, number>>();
  for (const r of pollCountsRes.results || []) {
    const mid = Number(r.msg_id);
    let map = pollCountsByMsg.get(mid);
    if (!map) {
      map = {};
      pollCountsByMsg.set(mid, map);
    }
    map[Number(r.option_index)] = Number(r.cnt || 0);
  }

  const myVoteByMsg = new Map<number, number>();
  for (const r of myVotesRes.results || []) {
    myVoteByMsg.set(Number(r.msg_id), Number(r.option_index));
  }

  const replyById = new Map<number, { id: number; senderName: string; text: string; mediaType: string }>();
  for (const r of repliesRes.results || []) {
    if (r.status === "deleted") continue;
    replyById.set(Number(r.id), {
      id: Number(r.id),
      senderName: r.sender_name || "",
      text: (r.text || "").slice(0, 160),
      mediaType: r.media_type || "",
    });
  }

  return rows.map((row) => {
    const mid = Number(row.id);
    const meta = sanitizeMediaMeta(safeJsonParse<Record<string, any>>(row.media_meta_json, {}));
    const replyId = Number(row.reply_to_msg_id || 0);
    const myVote = myVoteByMsg.has(mid) ? (myVoteByMsg.get(mid) ?? null) : null;
    return {
      id: mid,
      roomId: row.room_id,
      senderUid: canManage ? row.sender_uid : "",
      senderName: row.sender_name || "",
      text: row.status === "deleted" ? "" : (row.text || ""),
      entities: row.status === "deleted" ? [] : sanitizeEntities(safeJsonParse<any[]>(row.entities_json, [])),
      replyToMsgId: replyId,
      replyPreview: replyId > 0 ? replyById.get(replyId) || null : null,
      mediaType: row.status === "deleted" ? "" : (row.media_type || ""),
      mediaUrl: row.status === "deleted" ? "" : (row.media_url || ""),
      mediaMeta: row.status === "deleted" ? {} : publicMediaMeta(meta),
      poll:
        row.status === "deleted"
          ? null
          : buildPollSummary(row.poll_json, pollCountsByMsg.get(mid) || {}, myVote, canManage),
      reactions: {
        counts: countsByMsg.get(mid) || {},
        myReactions: myReactionsByMsg.get(mid) || [],
      },
      viewsCount: Number(row.views_count || 0),
      isSilent: Boolean(row.is_silent),
      scheduledAt: Number(row.scheduled_at || 0),
      status: row.status,
      editedAt: Number(row.edited_at || 0),
      createdAt: Number(row.created_at || 0),
    };
  });
}

function schedulePushHook(
  c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>,
  env: Env,
  room: EveRoomRow,
  msgId: number,
  previewText: string,
  mediaType: string,
  isSilent: boolean
) {
  if (isSilent) return;
  const run = async () => {
    const cfg = await readAppConfig(env.DB).catch(() => null);
    const synced = buildSyncedRoomDescriptor(room, cfg);
    await dispatchRoomMessagePush(env, {
      roomId: room.id,
      roomTitle: synced.title,
      msgId,
      previewText,
      mediaType,
      isSilent,
    });
  };
  try {
    const ctx = c.executionCtx;
    if (ctx && typeof ctx.waitUntil === "function") {
      ctx.waitUntil(run().catch(() => {}));
      return;
    }
  } catch {}
  void run().catch(() => {});
}

// ============================================================================
// GET /api/rooms - List accessible rooms with unread count, last message, pin & branding
// ============================================================================
roomRoutes.get("/", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const [roomsRes, appConfig, readStatesRes] = await Promise.all([
    db.prepare("SELECT * FROM eve_rooms ORDER BY updated_at DESC, created_at ASC").all<EveRoomRow>(),
    readAppConfig(db).catch(() => null),
    user?.uid
      ? db
          .prepare("SELECT room_id, last_read_msg_id FROM eve_room_read_state WHERE user_id = ?")
          .bind(user.uid)
          .all<{ room_id: string; last_read_msg_id: number }>()
      : Promise.resolve({ results: [] as Array<{ room_id: string; last_read_msg_id: number }> }),
  ]);

  const rooms = roomsRes.results || [];
  const readByRoom = new Map<string, number>();
  for (const r of readStatesRes.results || []) {
    readByRoom.set(String(r.room_id), Number(r.last_read_msg_id || 0));
  }

  const out = await Promise.all(
    rooms.map(async (room) => {
      const lastReadMsgId = readByRoom.get(room.id) || 0;
      const [unreadRow, lastMsgRow, pinnedRow] = await Promise.all([
        db
          .prepare(
            "SELECT COUNT(*) as cnt FROM eve_room_messages WHERE room_id = ? AND status = 'sent' AND id > ?"
          )
          .bind(room.id, lastReadMsgId)
          .first<{ cnt: number }>(),
        db
          .prepare(
            "SELECT id, sender_name, text, media_type, is_silent, created_at FROM eve_room_messages WHERE room_id = ? AND status = 'sent' ORDER BY id DESC LIMIT 1"
          )
          .bind(room.id)
          .first<{
            id: number;
            sender_name: string;
            text: string;
            media_type: string;
            is_silent: number;
            created_at: number;
          }>(),
        Number(room.pinned_msg_id || 0) > 0
          ? db
              .prepare(
                "SELECT id, text, media_type, status FROM eve_room_messages WHERE room_id = ? AND id = ? AND status = 'sent'"
              )
              .bind(room.id, Number(room.pinned_msg_id))
              .first<{ id: number; text: string; media_type: string; status: string }>()
          : Promise.resolve(null),
      ]);

      const synced = buildSyncedRoomDescriptor(room, appConfig);
      return {
        ...synced,
        pinnedMsgId: pinnedRow ? Number(pinnedRow.id) : 0,
        pinnedPreview: pinnedRow
          ? {
              id: Number(pinnedRow.id),
              text: String(pinnedRow.text || "").slice(0, 140),
              mediaType: String(pinnedRow.media_type || ""),
            }
          : null,
        lastReadMsgId,
        unreadCount: Number(unreadRow?.cnt || 0),
        lastMessage: lastMsgRow
          ? {
              id: Number(lastMsgRow.id),
              senderName: lastMsgRow.sender_name || synced.title,
              text: String(lastMsgRow.text || "").slice(0, 160),
              mediaType: String(lastMsgRow.media_type || ""),
              isSilent: Boolean(lastMsgRow.is_silent),
              createdAt: Number(lastMsgRow.created_at || 0),
            }
          : null,
      };
    })
  );

  return c.json({ success: true, data: out });
});

// ============================================================================
// GET /api/rooms/:roomId/messages - Paginated history + search + hydration
// ============================================================================
roomRoutes.get("/:roomId/messages", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }

  const rawLimit = c.req.query("limit");
  let limit = 50;
  if (rawLimit !== undefined) {
    const parsedLimit = parsePositiveInt(rawLimit);
    if (parsedLimit === null) {
      return c.json({ success: false, error: "limit must be a positive integer" }, 400);
    }
    limit = Math.min(100, parsedLimit);
  }

  const rawBeforeId = c.req.query("beforeId");
  const beforeId = rawBeforeId !== undefined ? parsePositiveInt(rawBeforeId) : null;
  if (rawBeforeId !== undefined && beforeId === null) {
    return c.json({ success: false, error: "beforeId must be a positive integer" }, 400);
  }

  const rawAfterId = c.req.query("afterId");
  const afterId = rawAfterId !== undefined ? parseNonNegativeInt(rawAfterId) : null;
  if (rawAfterId !== undefined && afterId === null) {
    return c.json({ success: false, error: "afterId must be a non-negative integer" }, 400);
  }

  const qRaw = c.req.query("q");
  const q = typeof qRaw === "string" ? qRaw.trim().slice(0, 100) : "";

  const canManage = await canManageRoom(c.env.DB, user, c.env);
  const includeScheduledReq =
    c.req.query("includeScheduled") === "1" || c.req.query("includeScheduled") === "true";
  const includeScheduled = includeScheduledReq && canManage;

  const whereParts: string[] = ["room_id = ?"];
  const bindings: any[] = [room.id];

  if (includeScheduled) {
    whereParts.push("status IN ('sent', 'scheduled')");
  } else {
    whereParts.push("status = 'sent'");
  }
  if (beforeId !== null) {
    whereParts.push("id < ?");
    bindings.push(beforeId);
  }
  if (afterId !== null) {
    whereParts.push("id > ?");
    bindings.push(afterId);
  }
  if (q) {
    const likePattern = `%${q.toLowerCase()}%`;
    whereParts.push("(LOWER(text) LIKE ? OR LOWER(poll_json) LIKE ? OR LOWER(sender_name) LIKE ?)");
    bindings.push(likePattern, likePattern, likePattern);
  }

  const query = `SELECT * FROM eve_room_messages WHERE ${whereParts.join(" AND ")} ORDER BY id DESC LIMIT ?`;
  const [rowsRes, appConfig, readStateRow, latestEventRow] = await Promise.all([
    db.prepare(query).bind(...bindings, limit + 1).all<EveRoomMessageRow>(),
    readAppConfig(db).catch(() => null),
    user?.uid
      ? db
          .prepare("SELECT last_read_msg_id FROM eve_room_read_state WHERE room_id = ? AND user_id = ?")
          .bind(room.id, user.uid)
          .first<{ last_read_msg_id: number }>()
      : Promise.resolve(null),
    db
      .prepare("SELECT MAX(id) as latest_seq FROM eve_room_events WHERE room_id = ?")
      .bind(room.id)
      .first<{ latest_seq: number | null }>(),
  ]);

  const rawRows = rowsRes.results || [];
  const hasMore = rawRows.length > limit;
  const pageRows = hasMore ? rawRows.slice(0, limit) : rawRows;
  const messages = await hydrateRoomMessages(db, room.id, pageRows, user?.uid || "", canManage);
  const nextBeforeId = pageRows.length > 0 ? Number(pageRows[pageRows.length - 1].id) : null;

  const syncedRoom = buildSyncedRoomDescriptor(room, appConfig);
  let pinnedMessage: any = null;
  if (syncedRoom.pinnedMsgId > 0) {
    const foundPinned = messages.find((m) => m.id === syncedRoom.pinnedMsgId);
    if (foundPinned) {
      pinnedMessage = foundPinned;
    } else {
      const pinnedRow = await db
        .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ? AND status = 'sent'")
        .bind(room.id, syncedRoom.pinnedMsgId)
        .first<EveRoomMessageRow>();
      if (pinnedRow) {
        const hydratedPinned = await hydrateRoomMessages(db, room.id, [pinnedRow], user?.uid || "", canManage);
        pinnedMessage = hydratedPinned[0] || null;
      } else {
        syncedRoom.pinnedMsgId = 0;
      }
    }
  }

  return c.json({
    success: true,
    data: {
      room: syncedRoom,
      messages,
      hasMore,
      nextBeforeId,
      pinnedMsgId: syncedRoom.pinnedMsgId,
      pinnedMessage,
      lastReadMsgId: Number(readStateRow?.last_read_msg_id || 0),
      latestSeq: Number(latestEventRow?.latest_seq || 0),
      serverTime: Date.now(),
    },
  });
});

// ============================================================================
// GET /api/rooms/:roomId/events?after=<timestampOrSeq> - Lightweight cursor delta sync
// ============================================================================
roomRoutes.get("/:roomId/events", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }

  const rawAfter = c.req.query("after");
  const afterVal = rawAfter !== undefined ? parseNonNegativeInt(rawAfter) : 0;
  if (rawAfter !== undefined && afterVal === null) {
    return c.json({ success: false, error: "after must be a non-negative integer" }, 400);
  }

  const rawLimit = c.req.query("limit");
  let limit = 50;
  if (rawLimit !== undefined) {
    const parsedLimit = parsePositiveInt(rawLimit);
    if (parsedLimit === null) {
      return c.json({ success: false, error: "limit must be a positive integer" }, 400);
    }
    limit = Math.min(100, parsedLimit);
  }

  const useTimestampCursor = (afterVal || 0) >= SEQ_VS_TS_THRESHOLD;
  const eventsQuery = useTimestampCursor
    ? "SELECT * FROM eve_room_events WHERE room_id = ? AND created_at > ? ORDER BY id ASC LIMIT ?"
    : "SELECT * FROM eve_room_events WHERE room_id = ? AND id > ? ORDER BY id ASC LIMIT ?";

  const [eventsRes, latestSeqRow, canManage] = await Promise.all([
    db.prepare(eventsQuery).bind(room.id, afterVal || 0, limit).all<EveRoomEventRow>(),
    db
      .prepare("SELECT MAX(id) as latest_seq FROM eve_room_events WHERE room_id = ?")
      .bind(room.id)
      .first<{ latest_seq: number | null }>(),
    canManageRoom(c.env.DB, user, c.env),
  ]);

  const rawEvents = eventsRes.results || [];
  const affectedMsgIds = Array.from(
    new Set(rawEvents.map((e) => Number(e.msg_id || 0)).filter((id) => id > 0))
  );

  let hydratedMessages: any[] = [];
  if (affectedMsgIds.length > 0) {
    const placeholders = affectedMsgIds.map(() => "?").join(", ");
    const { results: msgRows } = await db
      .prepare(`SELECT * FROM eve_room_messages WHERE room_id = ? AND id IN (${placeholders})`)
      .bind(room.id, ...affectedMsgIds)
      .all<EveRoomMessageRow>();
    const visibleRows = (msgRows || []).filter((r) => r.status !== "scheduled" || canManage);
    hydratedMessages = await hydrateRoomMessages(db, room.id, visibleRows, user?.uid || "", canManage);
  }

  const messagesById: Record<string, any> = {};
  for (const m of hydratedMessages) {
    messagesById[String(m.id)] = m;
  }

  let pinnedMsgId = Number(room.pinned_msg_id || 0);
  if (pinnedMsgId > 0) {
    const pinnedRow = await db
      .prepare("SELECT status FROM eve_room_messages WHERE room_id = ? AND id = ?")
      .bind(room.id, pinnedMsgId)
      .first<{ status: string }>();
    if (!pinnedRow || pinnedRow.status !== "sent") {
      pinnedMsgId = 0;
    }
  }

  const latestSeq = Number(latestSeqRow?.latest_seq || 0);
  const nextAfterSeq = rawEvents.length > 0 ? Number(rawEvents[rawEvents.length - 1].id) : latestSeq;

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      events: rawEvents.map((e) => ({
        seq: Number(e.id),
        eventType: e.event_type,
        msgId: Number(e.msg_id || 0),
        payload: safeJsonParse<Record<string, any>>(e.payload_json, {}),
        createdAt: Number(e.created_at || 0),
      })),
      messages: hydratedMessages,
      messagesById,
      pinnedMsgId,
      latestSeq,
      nextAfterSeq,
      serverTime: Date.now(),
    },
  });
});

// ============================================================================
// POST /api/rooms/:roomId/media - Upload photo/video/file/voice via AssetStorage
// ============================================================================
roomRoutes.post("/:roomId/media", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const perm = await canWriteRoom(db, user, c.env, room);
  if (!perm.allowed) {
    return c.json({ success: false, error: perm.error || "Forbidden" }, perm.status);
  }

  const contentType = (c.req.header("content-type") || "").toLowerCase();
  let uploadBytes: Uint8Array | null = null;
  let declaredMime = "";
  let fileName = "";
  let mediaType = "";

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const rawType = formData.get("mediaType");
    if (typeof rawType === "string") mediaType = rawType.trim().toLowerCase();
    const fileVal: unknown = formData.get("file");
    if (fileVal && typeof fileVal === "object" && "arrayBuffer" in fileVal && typeof fileVal.arrayBuffer === "function") {
      const f = fileVal as File;
      declaredMime = f.type || "";
      fileName = typeof f.name === "string" ? f.name.slice(0, 120) : "";
      uploadBytes = new Uint8Array(await f.arrayBuffer());
    }
  } else {
    const body = await c.req.json().catch(() => null);
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      return c.json({ success: false, error: "Invalid media upload payload" }, 400);
    }
    const b = body as Record<string, any>;
    mediaType = typeof b.mediaType === "string" ? b.mediaType.trim().toLowerCase() : "";
    declaredMime = typeof b.mimeType === "string" ? b.mimeType : "";
    fileName = typeof b.fileName === "string" ? b.fileName.slice(0, 120) : "";
    if (typeof b.base64 === "string" && b.base64.trim()) {
      const rawB64 = b.base64.trim();
      const commaIdx = rawB64.indexOf(",");
      const b64Clean = rawB64.startsWith("data:") && commaIdx > 0 ? rawB64.slice(commaIdx + 1) : rawB64;
      if (b64Clean.length > Math.ceil((MAX_TELEGRAM_MEDIA_BYTES * 4) / 3) + 16) {
        return c.json({ success: false, error: "Attachment exceeds 20MB limit" }, 400);
      }
      try {
        const bin = atob(b64Clean);
        const bytes = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        uploadBytes = bytes;
      } catch {
        return c.json({ success: false, error: "Invalid base64 encoding" }, 400);
      }
    }
  }

  if (uploadBytes === null || uploadBytes.byteLength === 0) {
    return c.json({ success: false, error: "Media file or base64 payload is required" }, 400);
  }
  if (mediaType && !VALID_MEDIA_TYPES.has(mediaType)) {
    return c.json({ success: false, error: "Unsupported mediaType" }, 400);
  }
  const detected = detectRoomMediaFile(uploadBytes, declaredMime, mediaType);
  if (!detected) {
    return c.json({ success: false, error: "Unsupported or oversized media attachment (max 20MB, 5MB for photos)" }, 400);
  }

  const storage = new AssetStorage(c.env);
  const storagePath = `room-media/${room.id}/${crypto.randomUUID()}.${detected.ext}`;
  const storedLocation = await storage.uploadFile(storagePath, uploadBytes, detected.mime);
  const mediaKey = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
  const proxyUrl = buildAvatarProxyUrl(
    `/api/rooms/${encodeURIComponent(room.id)}/media`,
    storagePath,
    storedLocation
  );

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      url: proxyUrl,
      mediaKey,
      mimeType: detected.mime,
      ext: detected.ext,
      sizeBytes: uploadBytes.byteLength,
      fileName,
    },
  }, 201);
});

// ============================================================================
// GET /api/rooms/:roomId/media - Public cached media proxy (supports HTTP Range 206)
// ============================================================================
roomRoutes.get("/:roomId/media", async (c) => {
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const rawKey = (c.req.query("k") || "").trim();
  const expectedPrefix = `room-media/${room.id}/`;
  const isValidKey =
    rawKey.length > 0 &&
    rawKey.length <= 512 &&
    !rawKey.includes("..") &&
    (rawKey.startsWith("tg:") || rawKey.startsWith(expectedPrefix));
  if (!isValidKey) {
    return c.json({ success: false, error: "Invalid or missing media key" }, 400);
  }
  return serveCachedStorageMedia(c, rawKey, {
    notFoundMessage: "Room media not found",
    fallbackContentType: "application/octet-stream",
  });
});

// ============================================================================
// GET /api/rooms/:roomId/messages/:msgId/media - Stream uploaded room media asset
// ============================================================================
roomRoutes.get("/:roomId/messages/:msgId/media", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }
  const msg = await db
    .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<EveRoomMessageRow>();
  if (!msg || msg.status === "deleted") {
    return c.json({ success: false, error: "Message media not found" }, 404);
  }
  if (msg.status === "scheduled" && !(await canManageRoom(c.env.DB, user, c.env))) {
    return c.json({ success: false, error: "Message media not found" }, 404);
  }
  const meta = safeJsonParse<Record<string, any>>(msg.media_meta_json, {});
  const storedKey =
    (typeof meta.mediaKey === "string" ? meta.mediaKey.trim() : "") ||
    extractStorageAvatarKey(String(msg.media_url || ""), "room-media/");
  if (!storedKey) {
    return c.json({ success: false, error: "Message media not found" }, 404);
  }
  return serveCachedStorageMedia(c, storedKey, {
    notFoundMessage: "Message media not found",
    fallbackContentType: typeof meta.mimeType === "string" && meta.mimeType ? meta.mimeType : "application/octet-stream",
  });
});

// ============================================================================
// POST /api/rooms/:roomId/messages - Create text/reply/media/poll/silent/scheduled message
// ============================================================================
roomRoutes.post("/:roomId/messages", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }

  const perm = await canWriteRoom(db, user, c.env, room);
  if (!perm.allowed) {
    return c.json({ success: false, error: perm.error || "Forbidden" }, perm.status);
  }

  const contentType = (c.req.header("content-type") || "").toLowerCase();
  let body: Record<string, any> = {};
  let uploadBytes: Uint8Array | null = null;
  let declaredMime = "";
  let uploadedFileName = "";

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const getStr = (k: string) => {
      const v = formData.get(k);
      return typeof v === "string" ? v : undefined;
    };
    body = {
      text: getStr("text") ?? getStr("message"),
      mediaType: getStr("mediaType"),
      mediaUrl: getStr("mediaUrl"),
      replyToMsgId: getStr("replyToMsgId") ? Number(getStr("replyToMsgId")) : 0,
      isSilent: getStr("isSilent") === "true" || getStr("isSilent") === "1",
      scheduledAt: getStr("scheduledAt") ? Number(getStr("scheduledAt")) : 0,
      entities: getStr("entities") ? safeJsonParse(getStr("entities"), []) : [],
      mediaMeta: getStr("mediaMeta") ? safeJsonParse(getStr("mediaMeta"), {}) : {},
      poll: getStr("poll") ? safeJsonParse(getStr("poll"), null) : null,
      senderName: getStr("senderName"),
    };
    const fileVal: unknown = formData.get("file");
    if (fileVal && typeof fileVal === "object" && "arrayBuffer" in fileVal && typeof fileVal.arrayBuffer === "function") {
      const f = fileVal as File;
      declaredMime = f.type || "";
      uploadedFileName = typeof f.name === "string" ? f.name.slice(0, 120) : "";
      uploadBytes = new Uint8Array(await f.arrayBuffer());
    }
  } else {
    const parsed = await c.req.json().catch(() => null);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return c.json({ success: false, error: "Invalid message payload" }, 400);
    }
    body = parsed as Record<string, any>;
    if (typeof body.base64 === "string" && body.base64.trim()) {
      const rawB64 = body.base64.trim();
      const commaIdx = rawB64.indexOf(",");
      const b64Clean = rawB64.startsWith("data:") && commaIdx > 0 ? rawB64.slice(commaIdx + 1) : rawB64;
      if (b64Clean.length > Math.ceil((MAX_TELEGRAM_MEDIA_BYTES * 4) / 3) + 16) {
        return c.json({ success: false, error: "Attachment exceeds 20MB limit" }, 400);
      }
      try {
        const bin = atob(b64Clean);
        const bytes = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        uploadBytes = bytes;
      } catch {
        return c.json({ success: false, error: "Invalid base64 attachment encoding" }, 400);
      }
      declaredMime = typeof body.mimeType === "string" ? body.mimeType : "";
      uploadedFileName = typeof body.fileName === "string" ? body.fileName.slice(0, 120) : "";
    }
  }

  const rawText = body.text ?? body.message ?? "";
  if (typeof rawText !== "string") {
    return c.json({ success: false, error: "text must be a string" }, 400);
  }
  const text = rawText.trim();
  if (text.length > 4000) {
    return c.json({ success: false, error: "Message text cannot exceed 4000 characters" }, 400);
  }

  let mediaType = typeof body.mediaType === "string" ? body.mediaType.trim().toLowerCase() : "";
  if (!VALID_MEDIA_TYPES.has(mediaType)) {
    return c.json({ success: false, error: "Unsupported mediaType" }, 400);
  }

  if (!mediaType && body.poll) {
    mediaType = "poll";
  } else if (!mediaType && uploadBytes !== null) {
    mediaType = declaredMime.startsWith("image/") ? "photo" : "file";
  }

  let replyToMsgId = 0;
  if (body.replyToMsgId !== undefined && body.replyToMsgId !== null && body.replyToMsgId !== 0 && body.replyToMsgId !== "") {
    const parsedReply = Number(body.replyToMsgId);
    if (!Number.isSafeInteger(parsedReply) || parsedReply < 0) {
      return c.json({ success: false, error: "replyToMsgId must be a non-negative integer" }, 400);
    }
    replyToMsgId = parsedReply;
    if (replyToMsgId > 0) {
      const targetMsg = await db
        .prepare("SELECT id, status FROM eve_room_messages WHERE room_id = ? AND id = ?")
        .bind(room.id, replyToMsgId)
        .first<{ id: number; status: string }>();
      if (!targetMsg || targetMsg.status === "deleted") {
        return c.json({ success: false, error: "Referenced reply message not found" }, 404);
      }
    }
  }

  let pollJson = "";
  let normalizedPoll: NormalizedRoomPoll | null = null;
  if (mediaType === "poll" || body.poll !== undefined && body.poll !== null) {
    const pollCheck = validateAndNormalizePoll(body.poll);
    if (!pollCheck.valid || !pollCheck.poll) {
      return c.json({ success: false, error: pollCheck.error || "Invalid poll payload" }, 400);
    }
    mediaType = "poll";
    normalizedPoll = pollCheck.poll;
    pollJson = JSON.stringify(normalizedPoll);
  }

  let mediaUrl = typeof body.mediaUrl === "string" ? body.mediaUrl.trim().slice(0, 1000) : "";
  const mediaMeta = sanitizeMediaMeta(body.mediaMeta);
  const entities = sanitizeEntities(body.entities);

  if (
    !text &&
    !mediaUrl &&
    uploadBytes === null &&
    !normalizedPoll &&
    !(mediaType === "sticker" && (mediaMeta.stickerDocId || mediaMeta.stickerEmoji))
  ) {
    return c.json({ success: false, error: "Message must contain text, media, sticker, or poll" }, 400);
  }

  const now = Date.now();
  let scheduledAt = 0;
  if (body.scheduledAt !== undefined && body.scheduledAt !== null && body.scheduledAt !== 0 && body.scheduledAt !== "") {
    const parsedSched = Number(body.scheduledAt);
    if (!Number.isSafeInteger(parsedSched) || parsedSched < 0) {
      return c.json({ success: false, error: "scheduledAt must be a valid epoch millisecond timestamp" }, 400);
    }
    scheduledAt = parsedSched;
  }
  const isScheduledFuture = scheduledAt > now + 5_000;
  const status = isScheduledFuture ? "scheduled" : "sent";
  const effectiveCreatedAt = isScheduledFuture ? scheduledAt : now;
  const isSilent = body.isSilent === true ? 1 : 0;

  const cfg = room.id === "announcements" ? await readAppConfig(db).catch(() => null) : null;
  const syncedRoom = buildSyncedRoomDescriptor(room, cfg);
  const senderName =
    typeof body.senderName === "string" && body.senderName.trim()
      ? body.senderName.trim().slice(0, 80)
      : syncedRoom.title;

  let storedMediaKey = "";
  let storedMediaPath = "";
  let storage: AssetStorage | null = null;
  if (uploadBytes !== null) {
    const detected = detectRoomMediaFile(uploadBytes, declaredMime, mediaType);
    if (!detected) {
      return c.json({ success: false, error: "Unsupported or oversized attachment (max 20MB, 5MB for photos)" }, 400);
    }
    storage = new AssetStorage(c.env);
    storedMediaPath = `room-media/${room.id}/${crypto.randomUUID()}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storedMediaPath, uploadBytes, detected.mime);
    storedMediaKey = storedLocation.startsWith("tg:") ? storedLocation : storedMediaPath;
    mediaMeta.mediaKey = storedMediaKey;
    mediaMeta.mimeType = detected.mime;
    mediaMeta.sizeBytes = uploadBytes.byteLength;
    if (uploadedFileName) mediaMeta.fileName = uploadedFileName;
  }

  try {
    const insertStmt = db
      .prepare(
        `INSERT INTO eve_room_messages (
           room_id, sender_uid, sender_name, text, entities_json, reply_to_msg_id,
           media_type, media_url, media_meta_json, poll_json,
           views_count, is_silent, scheduled_at, status, edited_at, created_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 0, ?)`
      )
      .bind(
        room.id,
        user.uid,
        senderName,
        text,
        JSON.stringify(entities),
        replyToMsgId,
        mediaType,
        mediaUrl,
        JSON.stringify(mediaMeta),
        pollJson,
        isSilent,
        scheduledAt,
        status,
        effectiveCreatedAt
      );

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: isScheduledFuture ? "ROOM_MESSAGE_SCHEDULED" : "ROOM_MESSAGE_SENT",
      description: isScheduledFuture
        ? `Scheduled ${room.id} message for ${new Date(scheduledAt).toISOString()}`
        : `Posted message in ${room.id}`,
      targetType: "eve_room",
      targetId: room.id,
      metadata: {
        roomId: room.id,
        mediaType,
        isSilent: Boolean(isSilent),
        status,
        scheduledAt,
      },
    });

    const batchStmts: D1PreparedStatement[] = [insertStmt];
    if (!isScheduledFuture) {
      batchStmts.push(
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'message_created', last_insert_rowid(), ?, ?)"
          )
          .bind(room.id, JSON.stringify({ mediaType, isSilent: Boolean(isSilent) }), now),
        db.prepare("UPDATE eve_rooms SET updated_at = ? WHERE id = ?").bind(now, room.id)
      );
    }
    batchStmts.push(auditStmt);

    const results = await db.batch(batchStmts);
    if ((results[0]?.meta?.changes ?? 0) !== 1) {
      throw new Error("Message insert did not commit");
    }

    let insertedRow = await db
      .prepare(
        "SELECT * FROM eve_room_messages WHERE room_id = ? AND sender_uid = ? AND created_at = ? ORDER BY id DESC LIMIT 1"
      )
      .bind(room.id, user.uid, effectiveCreatedAt)
      .first<EveRoomMessageRow>();

    if (!insertedRow) {
      throw new Error("Inserted message not readable");
    }

    if (storedMediaKey && !mediaUrl) {
      const proxyUrl = buildAvatarProxyUrl(
        `/api/rooms/${encodeURIComponent(room.id)}/messages/${insertedRow.id}/media`,
        storedMediaPath,
        storedMediaKey
      );
      await db
        .prepare("UPDATE eve_room_messages SET media_url = ? WHERE id = ?")
        .bind(proxyUrl, insertedRow.id)
        .run();
      insertedRow = { ...insertedRow, media_url: proxyUrl };
    }

    const hydrated = await hydrateRoomMessages(db, room.id, [insertedRow], user.uid, true);
    if (!isScheduledFuture && !isSilent) {
      schedulePushHook(c, c.env, room, Number(insertedRow.id), text || normalizedPoll?.question || "", mediaType, false);
    }

    return c.json({ success: true, data: hydrated[0] }, 201);
  } catch {
    if (storedMediaKey && storage) {
      try {
        await storage.deleteFiles([storedMediaKey]);
      } catch {}
    }
    return c.json({ success: false, error: "Could not publish room message; please retry" }, 503);
  }
});

// ============================================================================
// PUT /api/rooms/:roomId/messages/:msgId - Edit message (Admin-only for channel)
// ============================================================================
roomRoutes.put("/:roomId/messages/:msgId", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const perm = await canWriteRoom(db, user, c.env, room);
  if (!perm.allowed) {
    return c.json({ success: false, error: perm.error || "Forbidden" }, perm.status);
  }

  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }

  const existing = await db
    .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<EveRoomMessageRow>();
  if (!existing || existing.status === "deleted") {
    return c.json({ success: false, error: "Message not found" }, 404);
  }

  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Invalid edit payload" }, 400);
  }
  const b = body as Record<string, any>;

  const nextText = typeof (b.text ?? b.message) === "string"
    ? String(b.text ?? b.message).trim()
    : String(existing.text || "");
  if (nextText.length > 4000) {
    return c.json({ success: false, error: "Message text cannot exceed 4000 characters" }, 400);
  }

  const nextEntities = b.entities !== undefined
    ? sanitizeEntities(b.entities)
    : sanitizeEntities(safeJsonParse<any[]>(existing.entities_json, []));

  const nextMediaType = typeof b.mediaType === "string" ? b.mediaType.trim().toLowerCase() : existing.media_type;
  if (!VALID_MEDIA_TYPES.has(nextMediaType)) {
    return c.json({ success: false, error: "Unsupported mediaType" }, 400);
  }
  const nextMediaUrl = typeof b.mediaUrl === "string" ? b.mediaUrl.trim().slice(0, 1000) : existing.media_url;

  const existingMeta = sanitizeMediaMeta(safeJsonParse<Record<string, any>>(existing.media_meta_json, {}));
  const nextMeta = b.mediaMeta !== undefined
    ? { ...(existingMeta.mediaKey ? { mediaKey: existingMeta.mediaKey } : {}), ...sanitizeMediaMeta(b.mediaMeta) }
    : existingMeta;

  if (!nextText && !nextMediaUrl && !existing.poll_json && nextMediaType !== "sticker") {
    return c.json({ success: false, error: "Edited message cannot be empty" }, 400);
  }

  const now = Date.now();
  let nextScheduledAt = Number(existing.scheduled_at || 0);
  let nextCreatedAt = Number(existing.created_at || 0);
  if (b.scheduledAt !== undefined && b.scheduledAt !== null) {
    if (existing.status !== "scheduled") {
      return c.json({ success: false, error: "Only pending scheduled messages can change schedule time" }, 409);
    }
    const candidate = Number(b.scheduledAt);
    if (!Number.isSafeInteger(candidate) || candidate <= now) {
      return c.json({ success: false, error: "scheduledAt must be a future epoch millisecond timestamp" }, 400);
    }
    nextScheduledAt = candidate;
    nextCreatedAt = candidate;
  }

  const updateStmt = db
    .prepare(
      `UPDATE eve_room_messages
       SET text = ?, entities_json = ?, media_type = ?, media_url = ?, media_meta_json = ?,
           scheduled_at = ?, created_at = ?, edited_at = ?
       WHERE room_id = ? AND id = ? AND status != 'deleted'`
    )
    .bind(
      nextText,
      JSON.stringify(nextEntities),
      nextMediaType,
      nextMediaUrl,
      JSON.stringify(nextMeta),
      nextScheduledAt,
      nextCreatedAt,
      now,
      room.id,
      msgId
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ROOM_MESSAGE_EDITED",
    description: `Edited message #${msgId} in ${room.id}`,
    targetType: "eve_room_message",
    targetId: `${room.id}:${msgId}`,
    metadata: { roomId: room.id, msgId, textLength: nextText.length },
    condition: { sql: "changes() = 1", bindings: [] },
  });

  const batchStmts: D1PreparedStatement[] = [updateStmt];
  if (existing.status === "sent") {
    batchStmts.push(
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'message_edited', ?, ?, ?)"
        )
        .bind(room.id, msgId, JSON.stringify({ editedAt: now }), now),
      db.prepare("UPDATE eve_rooms SET updated_at = ? WHERE id = ?").bind(now, room.id)
    );
  }
  batchStmts.push(auditStmt);

  const results = await db.batch(batchStmts);
  if ((results[0]?.meta?.changes ?? 0) !== 1) {
    return c.json({ success: false, error: "Message could not be updated" }, 409);
  }

  const updatedRow = await db
    .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<EveRoomMessageRow>();
  const hydrated = updatedRow ? await hydrateRoomMessages(db, room.id, [updatedRow], user.uid, true) : [];

  return c.json({ success: true, data: hydrated[0] || null });
});

// ============================================================================
// DELETE /api/rooms/:roomId/messages/:msgId - Soft-delete message (Admin-only for channel)
// ============================================================================
roomRoutes.delete("/:roomId/messages/:msgId", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const perm = await canWriteRoom(db, user, c.env, room);
  if (!perm.allowed) {
    return c.json({ success: false, error: perm.error || "Forbidden" }, perm.status);
  }

  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }

  const existing = await db
    .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<EveRoomMessageRow>();
  if (!existing || existing.status === "deleted") {
    return c.json({ success: false, error: "Message not found or already deleted" }, 404);
  }

  const now = Date.now();
  const softDeleteStmt = db
    .prepare(
      "UPDATE eve_room_messages SET status = 'deleted', edited_at = ? WHERE room_id = ? AND id = ? AND status != 'deleted'"
    )
    .bind(now, room.id, msgId);
  const clearPinStmt = db
    .prepare("UPDATE eve_rooms SET pinned_msg_id = CASE WHEN pinned_msg_id = ? THEN 0 ELSE pinned_msg_id END, updated_at = ? WHERE id = ?")
    .bind(msgId, now, room.id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ROOM_MESSAGE_DELETED",
    description: `Soft-deleted message #${msgId} in ${room.id}`,
    targetType: "eve_room_message",
    targetId: `${room.id}:${msgId}`,
    metadata: { roomId: room.id, msgId, previousStatus: existing.status },
    condition: {
      sql: "EXISTS(SELECT 1 FROM eve_room_messages WHERE room_id = ? AND id = ? AND status != 'deleted')",
      bindings: [room.id, msgId],
    },
  });

  const batchStmts: D1PreparedStatement[] = [auditStmt, softDeleteStmt, clearPinStmt];
  if (existing.status === "sent") {
    batchStmts.push(
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'message_deleted', ?, ?, ?)"
        )
        .bind(room.id, msgId, JSON.stringify({ deletedAt: now }), now)
    );
  }

  const results = await db.batch(batchStmts);
  if ((results[1]?.meta?.changes ?? 0) < 1) {
    return c.json({ success: false, error: "Message not found or already deleted" }, 404);
  }

  const meta = safeJsonParse<Record<string, any>>(existing.media_meta_json, {});
  const mediaKey = typeof meta.mediaKey === "string" ? meta.mediaKey.trim() : "";
  if (mediaKey) {
    try {
      await new AssetStorage(c.env).deleteFiles([mediaKey]);
    } catch {}
  }

  return c.json({ success: true, data: { roomId: room.id, id: msgId, status: "deleted" } });
});

// ============================================================================
// POST /api/rooms/:roomId/messages/:msgId/pin - Pin or unpin message (Admin-only for channel)
// ============================================================================
roomRoutes.post("/:roomId/messages/:msgId/pin", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const perm = await canWriteRoom(db, user, c.env, room);
  if (!perm.allowed) {
    return c.json({ success: false, error: perm.error || "Forbidden" }, perm.status);
  }

  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }

  const msg = await db
    .prepare("SELECT id, status, text FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<{ id: number; status: string; text: string }>();
  if (!msg || msg.status === "deleted") {
    return c.json({ success: false, error: "Message not found" }, 404);
  }
  if (msg.status !== "sent") {
    return c.json({ success: false, error: "Scheduled messages cannot be pinned" }, 409);
  }

  const body = await c.req.json().catch(() => ({}));
  const shouldPin =
    typeof (body as any)?.pinned === "boolean"
      ? Boolean((body as any).pinned)
      : Number(room.pinned_msg_id || 0) !== msgId;
  const nextPinnedMsgId = shouldPin ? msgId : 0;
  const now = Date.now();

  const updateRoomStmt = db
    .prepare("UPDATE eve_rooms SET pinned_msg_id = ?, updated_at = ? WHERE id = ?")
    .bind(nextPinnedMsgId, now, room.id);
  const eventStmt = db
    .prepare(
      "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'message_pinned', ?, ?, ?)"
    )
    .bind(room.id, msgId, JSON.stringify({ pinned: shouldPin, pinnedMsgId: nextPinnedMsgId }), now);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: shouldPin ? "ROOM_MESSAGE_PINNED" : "ROOM_MESSAGE_UNPINNED",
    description: `${shouldPin ? "Pinned" : "Unpinned"} message #${msgId} in ${room.id}`,
    targetType: "eve_room_message",
    targetId: `${room.id}:${msgId}`,
    metadata: { roomId: room.id, msgId, pinned: shouldPin },
    condition: { sql: "changes() = 1", bindings: [] },
  });

  await db.batch([updateRoomStmt, eventStmt, auditStmt]);

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      msgId,
      isPinned: shouldPin,
      pinnedMsgId: nextPinnedMsgId,
    },
  });
});

// ============================================================================
// POST /api/rooms/:roomId/messages/:msgId/react - Toggle user emoji reaction
// ============================================================================
roomRoutes.post("/:roomId/messages/:msgId/react", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }

  const body = await c.req.json().catch(() => null);
  const rawEmoji = body && typeof body === "object" && !Array.isArray(body) ? (body as any).emoji : undefined;
  const emoji = typeof rawEmoji === "string" ? rawEmoji.trim() : "";
  if (!emoji || emoji.length > 16 || /\s/.test(emoji)) {
    return c.json({ success: false, error: "Provide a valid reaction emoji" }, 400);
  }

  const msg = await db
    .prepare("SELECT id, status FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<{ id: number; status: string }>();
  if (!msg || msg.status !== "sent") {
    return c.json({ success: false, error: "Message not found" }, 404);
  }

  const existing = await db
    .prepare("SELECT 1 FROM eve_room_reactions WHERE room_id = ? AND msg_id = ? AND user_id = ? AND emoji = ?")
    .bind(room.id, msgId, user.uid, emoji)
    .first();

  const now = Date.now();
  const action = (body as any)?.action;
  const shouldRemove = action === "remove" || (action !== "add" && Boolean(existing));

  const mutateStmt = shouldRemove
    ? db
        .prepare("DELETE FROM eve_room_reactions WHERE room_id = ? AND msg_id = ? AND user_id = ? AND emoji = ?")
        .bind(room.id, msgId, user.uid, emoji)
    : db
        .prepare(
          "INSERT OR IGNORE INTO eve_room_reactions (room_id, msg_id, user_id, emoji, created_at) VALUES (?, ?, ?, ?, ?)"
        )
        .bind(room.id, msgId, user.uid, emoji, now);

  const eventStmt = db
    .prepare(
      "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'message_reacted', ?, ?, ?)"
    )
    .bind(room.id, msgId, JSON.stringify({ emoji, active: !shouldRemove }), now);

  await db.batch([mutateStmt, eventStmt]);

  const [countsRes, myRes] = await Promise.all([
    db
      .prepare(
        "SELECT emoji, COUNT(*) as cnt FROM eve_room_reactions WHERE room_id = ? AND msg_id = ? GROUP BY emoji"
      )
      .bind(room.id, msgId)
      .all<{ emoji: string; cnt: number }>(),
    db
      .prepare(
        "SELECT emoji FROM eve_room_reactions WHERE room_id = ? AND msg_id = ? AND user_id = ? ORDER BY created_at ASC"
      )
      .bind(room.id, msgId, user.uid)
      .all<{ emoji: string }>(),
  ]);

  const counts: Record<string, number> = {};
  for (const r of countsRes.results || []) {
    if (r.emoji && Number(r.cnt) > 0) counts[String(r.emoji)] = Number(r.cnt);
  }
  const myReactions = (myRes.results || []).map((r) => String(r.emoji)).filter(Boolean);

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      msgId,
      reactions: {
        counts,
        myReactions,
      },
    },
  });
});

// ============================================================================
// POST /api/rooms/:roomId/messages/:msgId/vote - Vote on a poll or quiz
// ============================================================================
roomRoutes.post("/:roomId/messages/:msgId/vote", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }

  const msg = await db
    .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<EveRoomMessageRow>();
  if (!msg || msg.status !== "sent" || msg.media_type !== "poll" || !msg.poll_json) {
    return c.json({ success: false, error: "Poll message not found" }, 404);
  }

  const poll = safeJsonParse<NormalizedRoomPoll | null>(msg.poll_json, null);
  if (!poll || !Array.isArray(poll.options) || poll.options.length < 2) {
    return c.json({ success: false, error: "Poll data is invalid" }, 409);
  }
  if (poll.closed) {
    return c.json({ success: false, error: "This poll is closed" }, 409);
  }

  const body = await c.req.json().catch(() => ({}));
  const optionIndex = (body as any)?.optionIndex;
  const now = Date.now();

  if (optionIndex === null) {
    if (poll.isQuiz) {
      return c.json({ success: false, error: "Quiz votes cannot be retracted" }, 409);
    }
    await db.batch([
      db
        .prepare("DELETE FROM eve_room_poll_votes WHERE room_id = ? AND msg_id = ? AND user_id = ?")
        .bind(room.id, msgId, user.uid),
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'poll_voted', ?, ?, ?)"
        )
        .bind(room.id, msgId, JSON.stringify({ retracted: true }), now),
    ]);
  } else {
    if (!Number.isSafeInteger(optionIndex) || optionIndex < 0 || optionIndex >= poll.options.length) {
      return c.json({ success: false, error: "Valid optionIndex required" }, 400);
    }

    if (poll.isQuiz) {
      const insertRes = await db
        .prepare(
          "INSERT OR IGNORE INTO eve_room_poll_votes (room_id, msg_id, user_id, option_index, created_at) VALUES (?, ?, ?, ?, ?)"
        )
        .bind(room.id, msgId, user.uid, optionIndex, now)
        .run();
      if ((insertRes.meta?.changes ?? 0) !== 1) {
        return c.json({ success: false, error: "You have already answered this quiz" }, 409);
      }
      await db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'poll_voted', ?, ?, ?)"
        )
        .bind(room.id, msgId, JSON.stringify({ isQuiz: true }), now)
        .run();
    } else {
      await db.batch([
        db
          .prepare(
            `INSERT INTO eve_room_poll_votes (room_id, msg_id, user_id, option_index, created_at)
             VALUES (?, ?, ?, ?, ?)
             ON CONFLICT(room_id, msg_id, user_id) DO UPDATE SET
               option_index = excluded.option_index,
               created_at = excluded.created_at`
          )
          .bind(room.id, msgId, user.uid, optionIndex, now),
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'poll_voted', ?, ?, ?)"
          )
          .bind(room.id, msgId, JSON.stringify({ isQuiz: false }), now),
      ]);
    }
  }

  const [countsRes, myVoteRow, canManage] = await Promise.all([
    db
      .prepare(
        "SELECT option_index, COUNT(*) as cnt FROM eve_room_poll_votes WHERE room_id = ? AND msg_id = ? GROUP BY option_index"
      )
      .bind(room.id, msgId)
      .all<{ option_index: number; cnt: number }>(),
    db
      .prepare("SELECT option_index FROM eve_room_poll_votes WHERE room_id = ? AND msg_id = ? AND user_id = ?")
      .bind(room.id, msgId, user.uid)
      .first<{ option_index: number }>(),
    canManageRoom(db, user, c.env),
  ]);

  const countsMap: Record<number, number> = {};
  for (const r of countsRes.results || []) {
    countsMap[Number(r.option_index)] = Number(r.cnt || 0);
  }
  const myVote = myVoteRow ? Number(myVoteRow.option_index) : null;

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      msgId,
      poll: buildPollSummary(msg.poll_json, countsMap, myVote, canManage),
    },
  });
});

// ============================================================================
// POST /api/rooms/:roomId/read - Update read state & batch-increment message views
// ============================================================================
roomRoutes.post("/:roomId/read", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }

  const body = await c.req.json().catch(() => ({}));
  const rawLastRead = (body as any)?.lastReadMsgId;
  let lastReadMsgId = 0;
  if (rawLastRead !== undefined && rawLastRead !== null) {
    const parsed = Number(rawLastRead);
    if (!Number.isSafeInteger(parsed) || parsed < 0) {
      return c.json({ success: false, error: "lastReadMsgId must be a non-negative integer" }, 400);
    }
    lastReadMsgId = parsed;
  }

  const rawViewed = Array.isArray((body as any)?.viewedMsgIds) ? (body as any).viewedMsgIds : [];
  if (rawViewed.length > 100) {
    return c.json({ success: false, error: "viewedMsgIds cannot exceed 100 items per request" }, 400);
  }
  const viewedMsgIds: number[] = [];
  const seen = new Set<number>();
  for (const item of rawViewed) {
    const mid = Number(item);
    if (!Number.isSafeInteger(mid) || mid <= 0) {
      return c.json({ success: false, error: "viewedMsgIds must contain positive integers" }, 400);
    }
    if (!seen.has(mid)) {
      seen.add(mid);
      viewedMsgIds.push(mid);
    }
  }

  const now = Date.now();
  const stmts: D1PreparedStatement[] = [
    db
      .prepare(
        `INSERT INTO eve_room_read_state (room_id, user_id, last_read_msg_id, updated_at)
         VALUES (?, ?, ?, ?)
         ON CONFLICT(room_id, user_id) DO UPDATE SET
           last_read_msg_id = MAX(eve_room_read_state.last_read_msg_id, excluded.last_read_msg_id),
           updated_at = excluded.updated_at`
      )
      .bind(room.id, user.uid, lastReadMsgId, now),
  ];

  if (viewedMsgIds.length > 0) {
    const placeholders = viewedMsgIds.map(() => "?").join(", ");
    stmts.push(
      db
        .prepare(
          `UPDATE eve_room_messages
           SET views_count = views_count + 1
           WHERE room_id = ? AND status = 'sent' AND id IN (${placeholders})`
        )
        .bind(room.id, ...viewedMsgIds)
    );
  }

  await db.batch(stmts);

  const readStateRow = await db
    .prepare("SELECT last_read_msg_id FROM eve_room_read_state WHERE room_id = ? AND user_id = ?")
    .bind(room.id, user.uid)
    .first<{ last_read_msg_id: number }>();
  const effectiveLastRead = Number(readStateRow?.last_read_msg_id || 0);

  const unreadRow = await db
    .prepare("SELECT COUNT(*) as cnt FROM eve_room_messages WHERE room_id = ? AND status = 'sent' AND id > ?")
    .bind(room.id, effectiveLastRead)
    .first<{ cnt: number }>();

  const viewsCounts: Record<string, number> = {};
  if (viewedMsgIds.length > 0) {
    const placeholders = viewedMsgIds.map(() => "?").join(", ");
    const { results } = await db
      .prepare(`SELECT id, views_count FROM eve_room_messages WHERE room_id = ? AND id IN (${placeholders})`)
      .bind(room.id, ...viewedMsgIds)
      .all<{ id: number; views_count: number }>();
    for (const r of results || []) {
      viewsCounts[String(r.id)] = Number(r.views_count || 0);
    }
  }

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      lastReadMsgId: effectiveLastRead,
      unreadCount: Number(unreadRow?.cnt || 0),
      viewsCounts,
    },
  });
});
