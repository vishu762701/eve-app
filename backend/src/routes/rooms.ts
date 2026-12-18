// ============================================================================
// EVE Rooms Engine (Phase A-C: Channels, Groups, Direct, Roles, Slow Mode, Mute,
// Invites, Admin Log, Comments, Albums, Reactions, Pins, Polls, Media, Delta Sync)
// 100% EVE Backend — zero dependency on real Telegram channels/chats.
// ============================================================================

import { Context, Hono } from "hono";
import { getAdminPermissions } from "../auth";
import { requirePermission } from "../middleware/authMiddleware";
import { AssetStorage } from "../storage";
import { MAX_TELEGRAM_MEDIA_BYTES } from "../telegramMediaVault";
import {
  AuthUser,
  Env,
  EveRoomAdminLogRow,
  EveRoomEventRow,
  EveRoomInviteRow,
  EveRoomMemberRow,
  EveRoomMessageRow,
  EveRoomRow,
} from "../types";
import { readAppConfig } from "../util/appConfig";
import {
  isPublicAllAudience,
  isRoomPinActive,
  isUserEligibleForAudience,
  normalizeAudienceInput,
  resolveStudentAudienceContext,
} from "../util/audience";
import { prepareAdminAuditLog } from "../util/auditLog";
import { buildAvatarProxyUrl, detectAvatarImage, extractStorageAvatarKey } from "../util/avatarMedia";
import { getReadDb } from "../util/d1Session";
import { dispatchRoomMessagePush } from "../util/fcmPush";
import { serveCachedStorageMedia } from "../util/mediaCache";

export const roomRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

const VALID_ROOM_TYPES = new Set(["channel", "group", "direct"]);
const VALID_MEMBER_ROLES = new Set(["creator", "admin", "member", "restricted", "banned"]);
const VALID_MEDIA_TYPES = new Set([
  "",
  "photo",
  "video",
  "gif",
  "file",
  "voice",
  "sticker",
  "poll",
  "webpage",
]);

export interface RoomPermissions {
  canSendMessages: boolean;
  canSendMedia: boolean;
  canSendPolls: boolean;
  canPinMessages: boolean;
  canInviteUsers: boolean;
  canDeleteOthers: boolean;
  canBanUsers: boolean;
  canChangeInfo: boolean;
  canManageMembers: boolean;
}

const DEFAULT_GROUP_PERMISSIONS: RoomPermissions = {
  canSendMessages: true,
  canSendMedia: true,
  canSendPolls: true,
  canPinMessages: false,
  canInviteUsers: true,
  canDeleteOthers: false,
  canBanUsers: false,
  canChangeInfo: false,
  canManageMembers: false,
};

const FULL_ADMIN_PERMISSIONS: RoomPermissions = {
  canSendMessages: true,
  canSendMedia: true,
  canSendPolls: true,
  canPinMessages: true,
  canInviteUsers: true,
  canDeleteOthers: true,
  canBanUsers: true,
  canChangeInfo: true,
  canManageMembers: true,
};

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
  if (mediaType === "gif") {
    if (cleanMime === "video/mp4") return { mime: "video/mp4", ext: "mp4" };
    return { mime: "image/gif", ext: "gif" };
  }
  if (mediaType === "video") return { mime: "video/mp4", ext: "mp4" };
  if (mediaType === "voice") return { mime: "audio/ogg", ext: "ogg" };
  if (mediaType === "sticker") return { mime: "application/x-tgsticker", ext: "tgs" };
  return { mime: "application/octet-stream", ext: "bin" };
}

function parseRoomPermissions(raw: unknown, fallback: RoomPermissions = DEFAULT_GROUP_PERMISSIONS): RoomPermissions {
  const src =
    typeof raw === "string"
      ? safeJsonParse<Record<string, any>>(raw, {})
      : raw && typeof raw === "object" && !Array.isArray(raw)
        ? (raw as Record<string, any>)
        : {};
  const boolOr = (k: keyof RoomPermissions) =>
    typeof src[k] === "boolean" ? Boolean(src[k]) : fallback[k];
  return {
    canSendMessages: boolOr("canSendMessages"),
    canSendMedia: boolOr("canSendMedia"),
    canSendPolls: boolOr("canSendPolls"),
    canPinMessages: boolOr("canPinMessages"),
    canInviteUsers: boolOr("canInviteUsers"),
    canDeleteOthers: boolOr("canDeleteOthers"),
    canBanUsers: boolOr("canBanUsers"),
    canChangeInfo: boolOr("canChangeInfo"),
    canManageMembers: boolOr("canManageMembers"),
  };
}

interface RoomAccessContext {
  isGlobalAdmin: boolean;
  isElevated: boolean;
  member: EveRoomMemberRow | null;
  role: string;
  isBanned: boolean;
  isMuted: boolean;
  mutedUntil: number;
  permissions: RoomPermissions;
  canRead: boolean;
  canSend: boolean;
  canSendMedia: boolean;
  canSendPolls: boolean;
  canComment: boolean;
  canCommentMedia: boolean;
  canPin: boolean;
  canInvite: boolean;
  canDeleteOthers: boolean;
  canBan: boolean;
  canChangeInfo: boolean;
  canManageMembers: boolean;
  canViewAdminLog: boolean;
}

async function resolveRoom(db: D1Database, roomIdOrSlug: string): Promise<EveRoomRow | null> {
  const key = String(roomIdOrSlug || "").trim();
  if (!key || key.length > 128) return null;
  return db
    .prepare("SELECT * FROM eve_rooms WHERE id = ? OR slug = ? LIMIT 1")
    .bind(key, key)
    .first<EveRoomRow>();
}

async function canManageRoom(db: D1Database, user: AuthUser | undefined, env: Env): Promise<boolean> {
  if (!user?.isAdmin) return false;
  const perms = await getAdminPermissions(db, user.email, env);
  return perms?.rights.includes("send_broadcasts") === true;
}

async function getRoomMember(db: D1Database, roomId: string, userId: string): Promise<EveRoomMemberRow | null> {
  if (!userId) return null;
  return db
    .prepare("SELECT * FROM eve_room_members WHERE room_id = ? AND user_id = ?")
    .bind(roomId, userId)
    .first<EveRoomMemberRow>();
}

function isAnnouncementsRoom(room: EveRoomRow): boolean {
  return room.id === "announcements" || room.slug === "announcements";
}

function buildAccessFromMember(
  room: EveRoomRow,
  member: EveRoomMemberRow | null,
  isGlobalAdmin: boolean,
  now: number
): RoomAccessContext {
  const isAnnouncements = isAnnouncementsRoom(room);
  const effectiveRoomType = isAnnouncements ? "channel" : room.room_type;
  const roomDefaultPerms = parseRoomPermissions(room.default_permissions_json, DEFAULT_GROUP_PERMISSIONS);
  const memberRole = isAnnouncements
    ? (isGlobalAdmin ? "admin" : "member")
    : (member?.role || (isGlobalAdmin ? "admin" : "member"));
  const isBanned = !isGlobalAdmin && member?.role === "banned";
  const mutedUntil = Number(member?.muted_until || 0);
  const isTimeMuted = mutedUntil > now;
  const isMuted = !isGlobalAdmin && (memberRole === "restricted" || isTimeMuted);
  const isRoomAdmin = !isAnnouncements && (memberRole === "creator" || memberRole === "admin");
  const isElevated = isGlobalAdmin || (!isBanned && isRoomAdmin);

  const memberOverride = member?.permissions_json
    ? parseRoomPermissions(member.permissions_json, roomDefaultPerms)
    : roomDefaultPerms;

  const effectivePerms: RoomPermissions = isElevated
    ? { ...FULL_ADMIN_PERMISSIONS }
    : isBanned || isMuted
      ? {
          ...memberOverride,
          canSendMessages: false,
          canSendMedia: false,
          canSendPolls: false,
          canPinMessages: false,
          canDeleteOthers: false,
          canBanUsers: false,
          canChangeInfo: false,
          canManageMembers: false,
        }
      : effectiveRoomType === "channel"
        ? {
            canSendMessages: false,
            canSendMedia: false,
            canSendPolls: false,
            canPinMessages: false,
            canInviteUsers: false,
            canDeleteOthers: false,
            canBanUsers: false,
            canChangeInfo: false,
            canManageMembers: false,
          }
        : memberOverride;

  const canRead =
    !isBanned && (effectiveRoomType !== "direct" || isGlobalAdmin || member !== null);

  const canSend =
    canRead &&
    !isMuted &&
    (effectiveRoomType === "channel" ? isElevated : effectivePerms.canSendMessages);

  const memberAllowsSend = !member || member.permissions_json === "{}" || memberOverride.canSendMessages !== false;
  const memberAllowsMedia = !member || member.permissions_json === "{}" || memberOverride.canSendMedia !== false;
  const canComment =
    canRead &&
    !isMuted &&
    (isElevated || (Boolean(room.comments_enabled) && (effectiveRoomType === "channel" ? memberAllowsSend : effectivePerms.canSendMessages)));

  return {
    isGlobalAdmin,
    isElevated,
    member,
    role: memberRole,
    isBanned,
    isMuted,
    mutedUntil: isTimeMuted ? mutedUntil : 0,
    permissions: effectivePerms,
    canRead,
    canSend,
    canSendMedia: canSend && (isElevated || effectivePerms.canSendMedia),
    canSendPolls: canSend && (isElevated || effectivePerms.canSendPolls),
    canComment,
    canCommentMedia: canComment && (isElevated || (effectiveRoomType === "channel" ? memberAllowsMedia : effectivePerms.canSendMedia)),
    canPin: !isBanned && (isElevated || (effectiveRoomType !== "channel" && effectivePerms.canPinMessages)),
    canInvite: !isBanned && (isElevated || (effectiveRoomType !== "channel" && effectivePerms.canInviteUsers)),
    canDeleteOthers: !isBanned && (isElevated || effectivePerms.canDeleteOthers),
    canBan: !isBanned && (isElevated || effectivePerms.canBanUsers),
    canChangeInfo: !isBanned && (isElevated || effectivePerms.canChangeInfo),
    canManageMembers: !isBanned && (isElevated || effectivePerms.canManageMembers),
    canViewAdminLog: !isBanned && isElevated,
  };
}

async function resolveRoomAccess(
  db: D1Database,
  user: AuthUser | undefined,
  env: Env,
  room: EveRoomRow
): Promise<RoomAccessContext> {
  const [isGlobalAdmin, member] = await Promise.all([
    canManageRoom(db, user, env),
    user?.uid ? getRoomMember(db, room.id, user.uid) : Promise.resolve(null),
  ]);
  return buildAccessFromMember(room, member, isGlobalAdmin, Date.now());
}

function prepareRoomAdminLogStmt(
  db: D1Database,
  roomId: string,
  user: AuthUser,
  params: {
    action: string;
    targetUserId?: string;
    targetMsgId?: number;
    details?: Record<string, any>;
    now?: number;
  }
) {
  const createdAt = params.now ?? Date.now();
  return db
    .prepare(
      `INSERT INTO eve_room_admin_log (
         room_id, actor_uid, actor_name, action, target_user_id, target_msg_id, details_json, created_at
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)`
    )
    .bind(
      roomId,
      user.uid,
      user.displayName || user.email || user.uid,
      params.action,
      params.targetUserId || "",
      params.targetMsgId || 0,
      JSON.stringify(params.details || {}),
      createdAt
    );
}

function buildSyncedRoomDescriptor(
  room: EveRoomRow,
  appConfig: Awaited<ReturnType<typeof readAppConfig>> | null,
  access?: RoomAccessContext,
  memberCount?: number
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
  const rawPinnedId = Number(room.pinned_msg_id || 0);
  const pinnedUntil = Number(room.pinned_until || 0);
  const activePinnedId = isRoomPinActive(rawPinnedId, pinnedUntil) ? rawPinnedId : 0;
  return {
    id: room.id,
    slug: room.slug,
    roomType: room.room_type,
    title,
    description: room.description || "",
    avatarUrl: avatarUrl || "",
    avatarEmoji: avatarEmoji || "",
    pinnedMsgId: activePinnedId,
    pinnedUntil: activePinnedId > 0 ? pinnedUntil : 0,
    slowModeSeconds: Math.max(0, Number(room.slow_mode_seconds || 0)),
    defaultPermissions: parseRoomPermissions(room.default_permissions_json, DEFAULT_GROUP_PERMISSIONS),
    commentsEnabled: Boolean(room.comments_enabled),
    linkedDiscussionRoomId: room.linked_discussion_room_id || "",
    settings: safeJsonParse<Record<string, any>>(room.settings_json, {}),
    ...(memberCount !== undefined ? { memberCount } : {}),
    ...(access
      ? {
          myRole: access.role,
          myPermissions: access.permissions,
          canSend: access.canSend,
          mutedUntil: access.mutedUntil,
        }
      : {}),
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
  const correctVotes = hasValidCorrect ? Number(optionCounts[rawCorrect] || 0) : 0;
  const accuracyPercent = hasValidCorrect && totalVotes > 0 && canRevealAnswer
    ? Math.round((correctVotes * 100) / totalVotes)
    : null;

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
    ...(canManage && isQuiz ? { accuracyPercent } : {}),
    explanation: canRevealAnswer ? (parsed.explanation || "") : "",
    ...(typeof (parsed as any).pollId === "string" && (parsed as any).pollId ? { pollId: (parsed as any).pollId } : {}),
  };
}

async function hydrateRoomMessages(
  db: D1Database,
  roomId: string,
  rows: EveRoomMessageRow[],
  viewerUid: string,
  canManage: boolean,
  roomType: string = "channel"
) {
  if (rows.length === 0) return [];
  const msgIds = rows.map((r) => Number(r.id));
  const placeholders = msgIds.map(() => "?").join(", ");

  const pollMsgIds = rows.filter((r) => r.media_type === "poll" && r.poll_json).map((r) => Number(r.id));
  const replyIds = Array.from(
    new Set(rows.map((r) => Number(r.reply_to_msg_id || 0)).filter((id) => id > 0))
  );

  const commentCountsPromise = db
    .prepare(
      `SELECT thread_top_msg_id, COUNT(*) as cnt
       FROM eve_room_messages
       WHERE room_id = ? AND thread_top_msg_id IN (${placeholders}) AND status = 'sent'
       GROUP BY thread_top_msg_id`
    )
    .bind(roomId, ...msgIds)
    .all<{ thread_top_msg_id: number; cnt: number }>();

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

  const [reactionCountsRes, myReactionsRes, pollCountsRes, myVotesRes, repliesRes, commentCountsRes] = await Promise.all([
    reactionCountsPromise,
    myReactionsPromise,
    pollCountsPromise,
    myVotesPromise,
    repliesPromise,
    commentCountsPromise,
  ]);

  const commentCountsByMsg = new Map<number, number>();
  for (const r of commentCountsRes.results || []) {
    commentCountsByMsg.set(Number(r.thread_top_msg_id), Number(r.cnt || 0));
  }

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
    const threadTopMsgId = Number(row.thread_top_msg_id || 0);
    const myVote = myVoteByMsg.has(mid) ? (myVoteByMsg.get(mid) ?? null) : null;
    const exposeSenderUid = canManage || roomType !== "channel" || threadTopMsgId > 0;
    return {
      id: mid,
      roomId: row.room_id,
      senderUid: exposeSenderUid ? row.sender_uid : "",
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
      groupedId: Number(row.grouped_id || 0),
      threadTopMsgId,
      commentsCount: threadTopMsgId > 0 ? 0 : (commentCountsByMsg.get(mid) || 0),
      viewsCount: Number(row.views_count || 0),
      isSilent: Boolean(row.is_silent),
      scheduledAt: Number(row.scheduled_at || 0),
      status: row.status,
      editedAt: Number(row.edited_at || 0),
      createdAt: Number(row.created_at || 0),
      targetCategory: row.target_category || "All Users",
      targetExamId: row.target_exam_id || "",
      ...(row.legacy_broadcast_id ? { legacyBroadcastId: row.legacy_broadcast_id } : {}),
      ...(row.legacy_poll_id ? { legacyPollId: row.legacy_poll_id } : {}),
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
  isSilent: boolean,
  targetCategory: string = "All Users",
  targetExamId: string = ""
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
      targetCategory,
      targetExamId,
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
  const now = Date.now();
  const [roomsRes, appConfig, isGlobalAdmin, readStatesRes, membershipsRes] = await Promise.all([
    db.prepare("SELECT * FROM eve_rooms ORDER BY updated_at DESC, created_at ASC").all<EveRoomRow>(),
    readAppConfig(db).catch(() => null),
    canManageRoom(c.env.DB, user, c.env),
    user?.uid
      ? db
          .prepare("SELECT room_id, last_read_msg_id FROM eve_room_read_state WHERE user_id = ?")
          .bind(user.uid)
          .all<{ room_id: string; last_read_msg_id: number }>()
      : Promise.resolve({ results: [] as Array<{ room_id: string; last_read_msg_id: number }> }),
    user?.uid
      ? db
          .prepare("SELECT * FROM eve_room_members WHERE user_id = ?")
          .bind(user.uid)
          .all<EveRoomMemberRow>()
      : Promise.resolve({ results: [] as EveRoomMemberRow[] }),
  ]);

  const rooms = roomsRes.results || [];
  const readByRoom = new Map<string, number>();
  for (const r of readStatesRes.results || []) {
    readByRoom.set(String(r.room_id), Number(r.last_read_msg_id || 0));
  }
  const memberByRoom = new Map<string, EveRoomMemberRow>();
  for (const m of membershipsRes.results || []) {
    memberByRoom.set(String(m.room_id), m);
  }

  const accessible = rooms
    .map((room) => ({
      room,
      access: buildAccessFromMember(room, memberByRoom.get(room.id) || null, isGlobalAdmin, now),
    }))
    .filter(({ access }) => access.canRead);

  const audienceCtx = await resolveStudentAudienceContext(c.env.DB, user, isGlobalAdmin, now);

  const out = await Promise.all(
    accessible.map(async ({ room, access }) => {
      const lastReadMsgId = readByRoom.get(room.id) || 0;
      const roomCanManage = access.isElevated;
      const hasValidPinWindow = isRoomPinActive(Number(room.pinned_msg_id || 0), room.pinned_until, now);
      const [eligibleUnreadRowsRes, recentSentRes, pinnedRow, memberCountRow] = await Promise.all([
        db
          .prepare(
            `SELECT id, COALESCE(target_category, 'All Users') AS target_category, COALESCE(target_exam_id, '') AS target_exam_id
             FROM eve_room_messages
             WHERE room_id = ? AND status = 'sent' AND thread_top_msg_id = 0 AND id > ?`
          )
          .bind(room.id, lastReadMsgId)
          .all<{ id: number; target_category?: string; target_exam_id?: string }>(),
        db
          .prepare(
            `SELECT id, sender_name, text, media_type, is_silent, created_at,
                    COALESCE(target_category, 'All Users') AS target_category,
                    COALESCE(target_exam_id, '') AS target_exam_id
             FROM eve_room_messages
             WHERE room_id = ? AND status = 'sent' AND thread_top_msg_id = 0
             ORDER BY created_at DESC, id DESC LIMIT 20`
          )
          .bind(room.id)
          .all<{
            id: number;
            sender_name: string;
            text: string;
            media_type: string;
            is_silent: number;
            created_at: number;
            target_category?: string;
            target_exam_id?: string;
          }>(),
        hasValidPinWindow
          ? db
              .prepare(
                `SELECT id, text, media_type, status,
                        COALESCE(target_category, 'All Users') AS target_category,
                        COALESCE(target_exam_id, '') AS target_exam_id
                 FROM eve_room_messages
                 WHERE room_id = ? AND id = ? AND status = 'sent'`
              )
              .bind(room.id, Number(room.pinned_msg_id))
              .first<{
                id: number;
                text: string;
                media_type: string;
                status: string;
                target_category?: string;
                target_exam_id?: string;
              }>()
          : Promise.resolve(null),
        db
          .prepare("SELECT COUNT(*) as cnt FROM eve_room_members WHERE room_id = ? AND role != 'banned'")
          .bind(room.id)
          .first<{ cnt: number }>(),
      ]);

      const msgCtx = roomCanManage ? { ...audienceCtx, isElevated: true } : audienceCtx;
      const unreadCount = (eligibleUnreadRowsRes.results || []).filter((r) => isUserEligibleForAudience(r, msgCtx)).length;
      const lastMsgRow = (recentSentRes.results || []).find((r) => isUserEligibleForAudience(r, msgCtx)) || null;
      const visiblePinnedRow = pinnedRow && isUserEligibleForAudience(pinnedRow, msgCtx) ? pinnedRow : null;

      const synced = buildSyncedRoomDescriptor(room, appConfig, access, Number(memberCountRow?.cnt || 0));
      return {
        ...synced,
        pinnedMsgId: visiblePinnedRow ? Number(visiblePinnedRow.id) : 0,
        pinnedUntil: visiblePinnedRow ? Number(room.pinned_until || 0) : 0,
        pinnedPreview: visiblePinnedRow
          ? {
              id: Number(visiblePinnedRow.id),
              text: String(visiblePinnedRow.text || "").slice(0, 140),
              mediaType: String(visiblePinnedRow.media_type || ""),
            }
          : null,
        lastReadMsgId,
        unreadCount,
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
// POST /api/rooms - Create a channel, group, or direct room (Admin-only)
// ============================================================================
roomRoutes.post("/", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  if (!(await canManageRoom(db, user, c.env))) {
    return c.json({ success: false, error: "Admin permissions required to create rooms" }, 403);
  }

  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Invalid room payload" }, 400);
  }
  const b = body as Record<string, any>;

  const roomType = typeof b.roomType === "string" ? b.roomType.trim().toLowerCase() : "group";
  if (!VALID_ROOM_TYPES.has(roomType)) {
    return c.json({ success: false, error: "roomType must be channel, group, or direct" }, 400);
  }

  const title = typeof b.title === "string" ? b.title.trim().slice(0, 120) : "";
  if (!title) {
    return c.json({ success: false, error: "Room title is required" }, 400);
  }

  const description = typeof b.description === "string" ? b.description.trim().slice(0, 500) : "";
  const avatarUrl = typeof b.avatarUrl === "string" ? b.avatarUrl.trim().slice(0, 1000) : "";
  const avatarEmoji = typeof b.avatarEmoji === "string" ? b.avatarEmoji.trim().slice(0, 64) : "";
  const slowModeSecondsRaw = b.slowModeSeconds !== undefined ? Number(b.slowModeSeconds) : 0;
  if (!Number.isSafeInteger(slowModeSecondsRaw) || slowModeSecondsRaw < 0 || slowModeSecondsRaw > 3600) {
    return c.json({ success: false, error: "slowModeSeconds must be between 0 and 3600" }, 400);
  }
  const commentsEnabled = b.commentsEnabled === true ? 1 : 0;
  const linkedDiscussionRoomId = typeof b.linkedDiscussionRoomId === "string"
    ? b.linkedDiscussionRoomId.trim().slice(0, 128)
    : "";
  const defaultPermissions = parseRoomPermissions(b.defaultPermissions, DEFAULT_GROUP_PERMISSIONS);

  const rawSlug = typeof b.slug === "string"
    ? b.slug.trim().toLowerCase().replace(/[^a-z0-9_-]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 64)
    : "";
  const baseSlug =
    rawSlug ||
    title.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 48) ||
    "room";
  const roomId = typeof b.id === "string" && /^[a-z0-9_-]{2,64}$/.test(b.id.trim())
    ? b.id.trim()
    : `${baseSlug}-${crypto.randomUUID().slice(0, 8)}`;
  const slug = rawSlug && rawSlug !== "announcements" ? rawSlug : roomId;

  const existing = await db
    .prepare("SELECT id FROM eve_rooms WHERE id = ? OR slug = ? LIMIT 1")
    .bind(roomId, slug)
    .first<{ id: string }>();
  if (existing) {
    return c.json({ success: false, error: "Room id or slug already exists" }, 409);
  }

  const now = Date.now();
  const memberUserIds: string[] = Array.isArray(b.memberUserIds)
    ? Array.from(new Set(b.memberUserIds.map((u: unknown) => String(u || "").trim()).filter((u: string) => u && u !== user.uid))).slice(0, 200)
    : [];

  const stmts: D1PreparedStatement[] = [
    db
      .prepare(
        `INSERT INTO eve_rooms (
           id, slug, room_type, title, description, avatar_url, avatar_emoji, pinned_msg_id, settings_json,
           slow_mode_seconds, default_permissions_json, comments_enabled, linked_discussion_room_id,
           created_at, updated_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?)`
      )
      .bind(
        roomId,
        slug,
        roomType,
        title,
        description,
        avatarUrl,
        avatarEmoji,
        JSON.stringify(b.settings && typeof b.settings === "object" ? b.settings : {}),
        slowModeSecondsRaw,
        JSON.stringify(defaultPermissions),
        commentsEnabled,
        linkedDiscussionRoomId,
        now,
        now
      ),
    db
      .prepare(
        `INSERT INTO eve_room_members (
           room_id, user_id, display_name, role, permissions_json, muted_until, last_sent_at, joined_at
         ) VALUES (?, ?, ?, 'creator', ?, 0, 0, ?)`
      )
      .bind(roomId, user.uid, user.displayName || user.email || user.uid, JSON.stringify(FULL_ADMIN_PERMISSIONS), now),
    prepareRoomAdminLogStmt(db, roomId, user, {
      action: "ROOM_CREATED",
      details: { roomType, title, slowModeSeconds: slowModeSecondsRaw, commentsEnabled: Boolean(commentsEnabled) },
      now,
    }),
  ];

  for (const targetUid of memberUserIds) {
    stmts.push(
      db
        .prepare(
          `INSERT OR IGNORE INTO eve_room_members (
             room_id, user_id, display_name, role, permissions_json, muted_until, last_sent_at, joined_at
           ) VALUES (?, ?, ?, 'member', '{}', 0, 0, ?)`
        )
        .bind(roomId, targetUid, targetUid, now)
    );
  }

  await db.batch(stmts);
  const created = await resolveRoom(db, roomId);
  if (!created) {
    return c.json({ success: false, error: "Could not create room" }, 503);
  }
  const access = await resolveRoomAccess(db, user, c.env, created);
  return c.json({ success: true, data: buildSyncedRoomDescriptor(created, null, access, 1 + memberUserIds.length) }, 201);
});

// ============================================================================
// POST /api/rooms/join/:code - Join room via valid invite code
// ============================================================================
roomRoutes.post("/join/:code", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const code = String(c.req.param("code") || "").trim();
  if (!code || code.length > 128) {
    return c.json({ success: false, error: "Invalid invite code" }, 400);
  }

  const invite = await db
    .prepare("SELECT * FROM eve_room_invites WHERE code = ?")
    .bind(code)
    .first<EveRoomInviteRow>();
  if (!invite || Number(invite.revoked || 0) === 1) {
    return c.json({ success: false, error: "Invite link is invalid or revoked" }, 404);
  }
  const now = Date.now();
  if (Number(invite.expires_at || 0) > 0 && Number(invite.expires_at) <= now) {
    return c.json({ success: false, error: "Invite link has expired" }, 410);
  }
  if (Number(invite.usage_limit || 0) > 0 && Number(invite.usage_count || 0) >= Number(invite.usage_limit)) {
    return c.json({ success: false, error: "Invite link usage limit reached" }, 409);
  }

  const room = await resolveRoom(db, invite.room_id);
  if (!room) {
    return c.json({ success: false, error: "Target room no longer exists" }, 404);
  }

  const existingMember = await getRoomMember(db, room.id, user.uid);
  if (existingMember?.role === "banned") {
    return c.json({ success: false, error: "You are banned from this room" }, 403);
  }

  if (!existingMember) {
    const consumeRes = await db
      .prepare(
        `UPDATE eve_room_invites
         SET usage_count = usage_count + 1
         WHERE code = ? AND revoked = 0
           AND (expires_at = 0 OR expires_at > ?)
           AND (usage_limit = 0 OR usage_count < usage_limit)`
      )
      .bind(code, now)
      .run();
    if ((consumeRes.meta?.changes ?? 0) !== 1) {
      return c.json({ success: false, error: "Invite link is no longer valid" }, 409);
    }

    await db
      .prepare(
        `INSERT OR IGNORE INTO eve_room_members (
           room_id, user_id, display_name, role, permissions_json, muted_until, last_sent_at, joined_at
         ) VALUES (?, ?, ?, 'member', '{}', 0, 0, ?)`
      )
      .bind(room.id, user.uid, user.displayName || user.email || user.uid, now)
      .run();
  }

  const [member, access, cfg] = await Promise.all([
    getRoomMember(db, room.id, user.uid),
    resolveRoomAccess(db, user, c.env, room),
    room.id === "announcements" ? readAppConfig(db).catch(() => null) : Promise.resolve(null),
  ]);

  return c.json({
    success: true,
    data: {
      room: buildSyncedRoomDescriptor(room, cfg, access),
      member: member
        ? {
            userId: member.user_id,
            displayName: member.display_name,
            role: member.role,
            permissions: parseRoomPermissions(member.permissions_json, parseRoomPermissions(room.default_permissions_json)),
            mutedUntil: Number(member.muted_until || 0),
            joinedAt: Number(member.joined_at || 0),
          }
        : null,
    },
  });
});

// ============================================================================
// GET /api/rooms/:roomId - Single room metadata & permissions
// ============================================================================
roomRoutes.get("/:roomId", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(c.env.DB, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
  }
  const [cfg, memberCountRow] = await Promise.all([
    room.id === "announcements" ? readAppConfig(db).catch(() => null) : Promise.resolve(null),
    db
      .prepare("SELECT COUNT(*) as cnt FROM eve_room_members WHERE room_id = ? AND role != 'banned'")
      .bind(room.id)
      .first<{ cnt: number }>(),
  ]);
  return c.json({
    success: true,
    data: buildSyncedRoomDescriptor(room, cfg, access, Number(memberCountRow?.cnt || 0)),
  });
});

// ============================================================================
// PUT /api/rooms/:roomId - Update room title, description, slow mode, permissions, comments
// ============================================================================
roomRoutes.put("/:roomId", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canChangeInfo) {
    return c.json({ success: false, error: "Missing permission to update room settings" }, 403);
  }

  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Invalid room update payload" }, 400);
  }
  const b = body as Record<string, any>;

  const nextTitle = typeof b.title === "string" && b.title.trim() ? b.title.trim().slice(0, 120) : room.title;
  const nextDesc = typeof b.description === "string" ? b.description.trim().slice(0, 500) : room.description;
  const nextAvatarUrl = typeof b.avatarUrl === "string" ? b.avatarUrl.trim().slice(0, 1000) : room.avatar_url;
  const nextAvatarEmoji = typeof b.avatarEmoji === "string" ? b.avatarEmoji.trim().slice(0, 64) : room.avatar_emoji;
  let nextSlowMode = Number(room.slow_mode_seconds || 0);
  if (b.slowModeSeconds !== undefined) {
    const parsedSlow = Number(b.slowModeSeconds);
    if (!Number.isSafeInteger(parsedSlow) || parsedSlow < 0 || parsedSlow > 3600) {
      return c.json({ success: false, error: "slowModeSeconds must be between 0 and 3600" }, 400);
    }
    nextSlowMode = parsedSlow;
  }
  const currentDefaultPerms = parseRoomPermissions(room.default_permissions_json, DEFAULT_GROUP_PERMISSIONS);
  const nextDefaultPerms = b.defaultPermissions !== undefined
    ? parseRoomPermissions(b.defaultPermissions, currentDefaultPerms)
    : currentDefaultPerms;
  const nextCommentsEnabled =
    b.commentsEnabled !== undefined ? (b.commentsEnabled === true ? 1 : 0) : Number(room.comments_enabled || 0);
  const nextLinkedRoom =
    typeof b.linkedDiscussionRoomId === "string"
      ? b.linkedDiscussionRoomId.trim().slice(0, 128)
      : room.linked_discussion_room_id;

  const currentSettings = safeJsonParse<Record<string, any>>(room.settings_json, {});
  const nextSettings: Record<string, any> = { ...currentSettings };
  let settingsChanged = false;
  if (b.settings && typeof b.settings === "object" && !Array.isArray(b.settings)) {
    const incomingSettings = b.settings as Record<string, any>;
    if (incomingSettings.hideDateHeaders !== undefined) {
      nextSettings.hideDateHeaders = incomingSettings.hideDateHeaders === true;
      settingsChanged = true;
    }
    if (typeof incomingSettings.chatTheme === "string") {
      nextSettings.chatTheme = incomingSettings.chatTheme.trim().slice(0, 64);
      settingsChanged = true;
    }
    if (typeof incomingSettings.wallpaperUrl === "string") {
      const rawUrl = incomingSettings.wallpaperUrl.trim().slice(0, 1000);
      if (rawUrl && !rawUrl.startsWith("/api/rooms/") && !rawUrl.startsWith("https://")) {
        return c.json({ success: false, error: "wallpaperUrl must be an EVE room media URL or https:// URL" }, 400);
      }
      nextSettings.wallpaperUrl = rawUrl;
      settingsChanged = true;
    }
  }

  const now = Date.now();
  const action =
    b.slowModeSeconds !== undefined && nextSlowMode !== Number(room.slow_mode_seconds || 0)
      ? "SLOW_MODE_UPDATED"
      : b.defaultPermissions !== undefined
        ? "PERMISSIONS_UPDATED"
        : settingsChanged
          ? "SETTINGS_UPDATED"
          : "ROOM_UPDATED";

  await db.batch([
    db
      .prepare(
        `UPDATE eve_rooms
         SET title = ?, description = ?, avatar_url = ?, avatar_emoji = ?,
             slow_mode_seconds = ?, default_permissions_json = ?,
             comments_enabled = ?, linked_discussion_room_id = ?,
             settings_json = ?, updated_at = ?
         WHERE id = ?`
      )
      .bind(
        nextTitle,
        nextDesc,
        nextAvatarUrl,
        nextAvatarEmoji,
        nextSlowMode,
        JSON.stringify(nextDefaultPerms),
        nextCommentsEnabled,
        nextLinkedRoom,
        JSON.stringify(nextSettings),
        now,
        room.id
      ),
    db
      .prepare(
        "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'room_updated', 0, ?, ?)"
      )
      .bind(
        room.id,
        JSON.stringify({
          title: nextTitle,
          slowModeSeconds: nextSlowMode,
          commentsEnabled: Boolean(nextCommentsEnabled),
          settings: nextSettings,
        }),
        now
      ),
    prepareRoomAdminLogStmt(db, room.id, user, {
      action,
      details: {
        title: nextTitle,
        slowModeSeconds: nextSlowMode,
        commentsEnabled: Boolean(nextCommentsEnabled),
        settings: nextSettings,
      },
      now,
    }),
  ]);

  const updated = await resolveRoom(db, room.id);
  const cfg = room.id === "announcements" ? await readAppConfig(db).catch(() => null) : null;
  const nextAccess = updated ? await resolveRoomAccess(db, user, c.env, updated) : access;
  return c.json({
    success: true,
    data: updated ? buildSyncedRoomDescriptor(updated, cfg, nextAccess) : null,
  });
});

// ============================================================================
// DELETE /api/rooms/:roomId - Delete custom room (protects default 'announcements')
// ============================================================================
roomRoutes.delete("/:roomId", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  if (!(await canManageRoom(db, user, c.env))) {
    return c.json({ success: false, error: "Admin permissions required" }, 403);
  }
  if (room.id === "announcements" || room.slug === "announcements") {
    return c.json({ success: false, error: "Default announcements room cannot be deleted" }, 403);
  }

  await db.batch([
    db.prepare("DELETE FROM eve_room_reactions WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_room_poll_votes WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_room_read_state WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_room_events WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_room_members WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_room_invites WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_room_admin_log WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_room_messages WHERE room_id = ?").bind(room.id),
    db.prepare("DELETE FROM eve_rooms WHERE id = ?").bind(room.id),
  ]);

  return c.json({ success: true, data: { id: room.id, deleted: true } });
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
  const access = await resolveRoomAccess(c.env.DB, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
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

  const canManage = access.isElevated;
  const includeScheduledReq =
    c.req.query("includeScheduled") === "1" || c.req.query("includeScheduled") === "true";
  const onlyScheduledReq = c.req.query("status") === "scheduled";
  const includeScheduled = (includeScheduledReq || onlyScheduledReq) && canManage;

  const whereParts: string[] = ["room_id = ?", "thread_top_msg_id = 0"];
  const bindings: any[] = [room.id];

  if (onlyScheduledReq && canManage) {
    whereParts.push("status = 'scheduled'");
  } else if (includeScheduled) {
    whereParts.push("status IN ('sent', 'scheduled')");
  } else {
    whereParts.push("status = 'sent'");
  }
  if (beforeId !== null) {
    const beforeRow = await db
      .prepare("SELECT id, created_at FROM eve_room_messages WHERE room_id = ? AND id = ? LIMIT 1")
      .bind(room.id, beforeId)
      .first<{ id: number; created_at: number }>();
    if (beforeRow) {
      whereParts.push("(created_at < ? OR (created_at = ? AND id < ?))");
      bindings.push(Number(beforeRow.created_at), Number(beforeRow.created_at), Number(beforeRow.id));
    } else {
      whereParts.push("id < ?");
      bindings.push(beforeId);
    }
  }
  if (afterId !== null) {
    const afterRow = await db
      .prepare("SELECT id, created_at FROM eve_room_messages WHERE room_id = ? AND id = ? LIMIT 1")
      .bind(room.id, afterId)
      .first<{ id: number; created_at: number }>();
    if (afterRow) {
      whereParts.push("(created_at > ? OR (created_at = ? AND id > ?))");
      bindings.push(Number(afterRow.created_at), Number(afterRow.created_at), Number(afterRow.id));
    } else {
      whereParts.push("id > ?");
      bindings.push(afterId);
    }
  }
  if (q) {
    const likePattern = `%${q.toLowerCase()}%`;
    whereParts.push("(LOWER(text) LIKE ? OR LOWER(poll_json) LIKE ? OR LOWER(sender_name) LIKE ?)");
    bindings.push(likePattern, likePattern, likePattern);
  }
  const tabParam = String(c.req.query("tab") || "").trim().toLowerCase();
  if (tabParam === "quizzes" || tabParam === "polls") {
    whereParts.push("media_type = 'poll'");
  } else if (tabParam === "posts") {
    whereParts.push("media_type != 'poll'");
  }

  const now = Date.now();
  const fetchLimit = canManage ? limit + 1 : Math.min(250, (limit + 1) * 3);
  const query = `SELECT * FROM eve_room_messages WHERE ${whereParts.join(" AND ")} ORDER BY created_at DESC, id DESC LIMIT ?`;
  const [rowsRes, appConfig, readStateRow, latestEventRow, memberCountRow, audienceCtx] = await Promise.all([
    db.prepare(query).bind(...bindings, fetchLimit).all<EveRoomMessageRow>(),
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
    db
      .prepare("SELECT COUNT(*) as cnt FROM eve_room_members WHERE room_id = ? AND role != 'banned'")
      .bind(room.id)
      .first<{ cnt: number }>(),
    resolveStudentAudienceContext(c.env.DB, user, canManage, now),
  ]);

  const rawRows = (rowsRes.results || []).filter((r) => isUserEligibleForAudience(r, audienceCtx));
  const hasMore = rawRows.length > limit;
  const pageRows = hasMore ? rawRows.slice(0, limit) : rawRows;
  const messages = await hydrateRoomMessages(db, room.id, pageRows, user?.uid || "", canManage, room.room_type);
  const nextBeforeId = pageRows.length > 0 ? Number(pageRows[pageRows.length - 1].id) : null;

  const syncedRoom = buildSyncedRoomDescriptor(room, appConfig, access, Number(memberCountRow?.cnt || 0));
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
      if (pinnedRow && isUserEligibleForAudience(pinnedRow, audienceCtx)) {
        const hydratedPinned = await hydrateRoomMessages(db, room.id, [pinnedRow], user?.uid || "", canManage, room.room_type);
        pinnedMessage = hydratedPinned[0] || null;
      } else {
        syncedRoom.pinnedMsgId = 0;
        syncedRoom.pinnedUntil = 0;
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
  const access = await resolveRoomAccess(c.env.DB, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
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

  const [eventsRes, latestSeqRow] = await Promise.all([
    db.prepare(eventsQuery).bind(room.id, afterVal || 0, limit).all<EveRoomEventRow>(),
    db
      .prepare("SELECT MAX(id) as latest_seq FROM eve_room_events WHERE room_id = ?")
      .bind(room.id)
      .first<{ latest_seq: number | null }>(),
  ]);
  const now = Date.now();
  const canManage = access.isElevated;
  const audienceCtx = await resolveStudentAudienceContext(c.env.DB, user, canManage, now);

  const rawEvents = eventsRes.results || [];
  const affectedMsgIds = Array.from(
    new Set(rawEvents.map((e) => Number(e.msg_id || 0)).filter((id) => id > 0))
  );

  let hydratedMessages: any[] = [];
  const hiddenMsgIds = new Set<number>();
  if (affectedMsgIds.length > 0) {
    const placeholders = affectedMsgIds.map(() => "?").join(", ");
    const { results: msgRows } = await db
      .prepare(`SELECT * FROM eve_room_messages WHERE room_id = ? AND id IN (${placeholders})`)
      .bind(room.id, ...affectedMsgIds)
      .all<EveRoomMessageRow>();
    const visibleRows: EveRoomMessageRow[] = [];
    for (const r of msgRows || []) {
      const statusOk = r.status !== "scheduled" || canManage;
      const audienceOk = isUserEligibleForAudience(r, audienceCtx);
      if (statusOk && audienceOk) {
        visibleRows.push(r);
      } else {
        hiddenMsgIds.add(Number(r.id));
      }
    }
    hydratedMessages = await hydrateRoomMessages(db, room.id, visibleRows, user?.uid || "", canManage, room.room_type);
  }

  const visibleEvents = rawEvents.filter((e) => {
    const mid = Number(e.msg_id || 0);
    return mid <= 0 || !hiddenMsgIds.has(mid);
  });

  const messagesById: Record<string, any> = {};
  for (const m of hydratedMessages) {
    messagesById[String(m.id)] = m;
  }

  let pinnedMsgId = isRoomPinActive(Number(room.pinned_msg_id || 0), room.pinned_until, now)
    ? Number(room.pinned_msg_id || 0)
    : 0;
  if (pinnedMsgId > 0) {
    const pinnedRow = await db
      .prepare(
        "SELECT status, COALESCE(target_category, 'All Users') AS target_category, COALESCE(target_exam_id, '') AS target_exam_id FROM eve_room_messages WHERE room_id = ? AND id = ?"
      )
      .bind(room.id, pinnedMsgId)
      .first<{ status: string; target_category?: string; target_exam_id?: string }>();
    if (!pinnedRow || pinnedRow.status !== "sent" || !isUserEligibleForAudience(pinnedRow, audienceCtx)) {
      pinnedMsgId = 0;
    }
  }

  const latestSeq = Number(latestSeqRow?.latest_seq || 0);
  const nextAfterSeq = rawEvents.length > 0 ? Number(rawEvents[rawEvents.length - 1].id) : latestSeq;

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      events: visibleEvents.map((e) => ({
        seq: Number(e.id),
        eventType: e.event_type,
        msgId: Number(e.msg_id || 0),
        payload: safeJsonParse<Record<string, any>>(e.payload_json, {}),
        createdAt: Number(e.created_at || 0),
      })),
      messages: hydratedMessages,
      messagesById,
      pinnedMsgId,
      settings: safeJsonParse<Record<string, any>>(room.settings_json, {}),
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
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (isAnnouncementsRoom(room) && !access.isGlobalAdmin && (!room.comments_enabled || !access.canCommentMedia)) {
    return c.json({ success: false, error: "Media upload not allowed in Announcements" }, 403);
  }
  if (!access.canSendMedia && !access.canCommentMedia) {
    return c.json({ success: false, error: "Media upload not allowed in this room" }, 403);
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
  // Fail-closed: if this asset is attached to a targeted or scheduled message, never serve without eligible viewer
  const linkedMsg = await db
    .prepare(
      `SELECT status, COALESCE(target_category, 'All Users') AS target_category, COALESCE(target_exam_id, '') AS target_exam_id
       FROM eve_room_messages
       WHERE room_id = ? AND status != 'deleted'
         AND (media_meta_json LIKE ? OR media_url LIKE ?)
       ORDER BY id DESC LIMIT 1`
    )
    .bind(room.id, `%${rawKey}%`, `%${rawKey}%`)
    .first<{ status?: string; target_category?: string; target_exam_id?: string }>()
    .catch(() => null);
  if (linkedMsg) {
    const user = c.get("user");
    const canManage = user ? await canManageRoom(c.env.DB, user, c.env) : false;
    if (linkedMsg.status === "scheduled" && !canManage) {
      return c.json({ success: false, error: "Room media not found" }, 404);
    }
    if (!isPublicAllAudience(linkedMsg) && !canManage) {
      if (!user?.uid) {
        return c.json({ success: false, error: "Access denied for targeted media" }, 403);
      }
      const audienceCtx = await resolveStudentAudienceContext(c.env.DB, user, false);
      if (!isUserEligibleForAudience(linkedMsg, audienceCtx)) {
        return c.json({ success: false, error: "Access denied for targeted media" }, 403);
      }
    }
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
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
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
  const canManage = access.isElevated || await canManageRoom(c.env.DB, user, c.env);
  if (msg.status === "scheduled" && !canManage) {
    return c.json({ success: false, error: "Message media not found" }, 404);
  }
  const audienceCtx = await resolveStudentAudienceContext(c.env.DB, user, canManage);
  if (!isUserEligibleForAudience(msg, audienceCtx)) {
    return c.json({ success: false, error: "You do not have access to this targeted media" }, 403);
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
// Shared handler for POST /:roomId/messages and POST /:roomId/messages/:msgId/comments
// ============================================================================
async function handleCreateRoomMessage(
  c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>,
  room: EveRoomRow,
  threadTopMsgId: number
) {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const access = await resolveRoomAccess(db, user, c.env, room);

  if (threadTopMsgId > 0) {
    if (!access.canRead) {
      return c.json({ success: false, error: "You do not have access to this room" }, 403);
    }
    if (!room.comments_enabled && !access.isElevated) {
      return c.json({ success: false, error: "Comments are disabled for this room" }, 403);
    }
    if (!access.canComment) {
      return c.json(
        {
          success: false,
          error: access.isMuted ? "You are muted in this room" : "Commenting is restricted for your account",
        },
        403
      );
    }
    const parentMsg = await db
      .prepare("SELECT id, status, thread_top_msg_id FROM eve_room_messages WHERE room_id = ? AND id = ?")
      .bind(room.id, threadTopMsgId)
      .first<{ id: number; status: string; thread_top_msg_id: number }>();
    if (!parentMsg || parentMsg.status !== "sent" || Number(parentMsg.thread_top_msg_id || 0) !== 0) {
      return c.json({ success: false, error: "Parent post not found" }, 404);
    }
  } else {
    if (!access.canSend) {
      return c.json(
        {
          success: false,
          error: access.isMuted
            ? "You are muted in this room"
            : access.isBanned
              ? "You are banned from this room"
              : "You do not have permission to post in this room",
        },
        403
      );
    }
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
      groupedId: getStr("groupedId") ? Number(getStr("groupedId")) : 0,
      isSilent: getStr("isSilent") === "true" || getStr("isSilent") === "1",
      scheduledAt: getStr("scheduledAt") ? Number(getStr("scheduledAt")) : 0,
      entities: getStr("entities") ? safeJsonParse(getStr("entities"), []) : [],
      mediaMeta: getStr("mediaMeta") ? safeJsonParse(getStr("mediaMeta"), {}) : {},
      poll: getStr("poll") ? safeJsonParse(getStr("poll"), null) : null,
      senderName: getStr("senderName"),
      targetCategory: getStr("targetCategory") ?? getStr("target_category"),
      targetExamId: getStr("targetExamId") ?? getStr("target_exam_id"),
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
    mediaType = declaredMime === "image/gif" ? "gif" : declaredMime.startsWith("image/") ? "photo" : "file";
  }

  if (mediaType === "poll" && threadTopMsgId === 0 && !access.canSendPolls) {
    return c.json({ success: false, error: "Polls are restricted in this room" }, 403);
  }
  if (
    mediaType &&
    mediaType !== "poll" &&
    mediaType !== "webpage" &&
    (threadTopMsgId === 0 ? !access.canSendMedia : !access.canCommentMedia)
  ) {
    return c.json({ success: false, error: "Media messages are restricted in this room" }, 403);
  }

  let groupedId = 0;
  if (body.groupedId !== undefined && body.groupedId !== null && body.groupedId !== 0 && body.groupedId !== "") {
    const parsedGroup = Number(body.groupedId);
    if (!Number.isSafeInteger(parsedGroup) || parsedGroup < 0) {
      return c.json({ success: false, error: "groupedId must be a non-negative integer" }, 400);
    }
    groupedId = parsedGroup;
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
  const isScheduledFuture = threadTopMsgId === 0 && access.isElevated && scheduledAt > now + 5_000;
  const status = isScheduledFuture ? "scheduled" : "sent";
  let effectiveCreatedAt = isScheduledFuture ? scheduledAt : now;
  if (!isScheduledFuture) {
    const latestRow = await db
      .prepare("SELECT MAX(created_at) as max_ts FROM eve_room_messages WHERE room_id = ? AND status = 'sent'")
      .bind(room.id)
      .first<{ max_ts: number | null }>();
    const maxTs = Number(latestRow?.max_ts || 0);
    if (maxTs > effectiveCreatedAt) {
      effectiveCreatedAt = maxTs;
    }
  }
  const isSilent = body.isSilent === true ? 1 : 0;
  const audienceCheck = access.isElevated && threadTopMsgId === 0
    ? normalizeAudienceInput(
        body.targetCategory ?? body.target_category ?? "All Users",
        body.targetExamId ?? body.target_exam_id ?? ""
      )
    : { valid: true, targetCategory: "All Users" as const, targetExamId: "" };
  if (!audienceCheck.valid) {
    return c.json({ success: false, error: audienceCheck.error || "Invalid audience target" }, 400);
  }
  const targetCategory = audienceCheck.targetCategory;
  const targetExamId = audienceCheck.targetExamId;

  // Enforce slow mode for non-admin senders when active on the room
  const slowModeSeconds = Math.max(0, Number(room.slow_mode_seconds || 0));
  if (slowModeSeconds > 0 && !access.isElevated && !isScheduledFuture) {
    let lastSentAt = Number(access.member?.last_sent_at || 0);
    if (lastSentAt <= 0) {
      const lastRow = await db
        .prepare("SELECT MAX(created_at) as last_ts FROM eve_room_messages WHERE room_id = ? AND sender_uid = ? AND status != 'deleted'")
        .bind(room.id, user.uid)
        .first<{ last_ts: number | null }>();
      lastSentAt = Number(lastRow?.last_ts || 0);
    }
    const elapsedMs = now - lastSentAt;
    const windowMs = slowModeSeconds * 1000;
    if (lastSentAt > 0 && elapsedMs < windowMs) {
      const retryAfterSeconds = Math.max(1, Math.ceil((windowMs - elapsedMs) / 1000));
      return c.json(
        {
          success: false,
          code: "SLOW_MODE_ACTIVE",
          error: `Slow mode is active. Wait ${retryAfterSeconds}s before sending another message.`,
          retryAfterSeconds,
        },
        429
      );
    }
  }

  const cfg = room.id === "announcements" ? await readAppConfig(db).catch(() => null) : null;
  const syncedRoom = buildSyncedRoomDescriptor(room, cfg, access);
  const defaultSenderName =
    room.room_type === "channel" && threadTopMsgId === 0
      ? syncedRoom.title
      : (user.displayName || user.email || user.uid);
  const senderName =
    typeof body.senderName === "string" && body.senderName.trim()
      ? body.senderName.trim().slice(0, 80)
      : defaultSenderName;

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
           views_count, is_silent, scheduled_at, status, edited_at, grouped_id, thread_top_msg_id,
           target_category, target_exam_id, created_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 0, ?, ?, ?, ?, ?)`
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
        groupedId,
        threadTopMsgId,
        targetCategory,
        targetExamId,
        effectiveCreatedAt
      );

    const batchStmts: D1PreparedStatement[] = [insertStmt];
    if (!isScheduledFuture) {
      batchStmts.push(
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'message_created', last_insert_rowid(), ?, ?)"
          )
          .bind(
            room.id,
            JSON.stringify({
              mediaType,
              isSilent: Boolean(isSilent),
              groupedId,
              threadTopMsgId,
            }),
            now
          ),
        db.prepare("UPDATE eve_rooms SET updated_at = ? WHERE id = ?").bind(now, room.id)
      );
      if (room.room_type !== "channel" || slowModeSeconds > 0) {
        batchStmts.push(
          db
            .prepare(
              `INSERT INTO eve_room_members (
                 room_id, user_id, display_name, role, permissions_json, muted_until, last_sent_at, joined_at
               ) VALUES (?, ?, ?, ?, '{}', 0, ?, ?)
               ON CONFLICT(room_id, user_id) DO UPDATE SET
                 display_name = CASE WHEN eve_room_members.display_name = '' THEN excluded.display_name ELSE eve_room_members.display_name END,
                 last_sent_at = excluded.last_sent_at`
            )
            .bind(
              room.id,
              user.uid,
              user.displayName || user.email || user.uid,
              access.role || "member",
              now,
              now
            )
        );
      }
    }
    if (user.isAdmin) {
      const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
        actionType: isScheduledFuture ? "ROOM_MESSAGE_SCHEDULED" : "ROOM_MESSAGE_SENT",
        description: isScheduledFuture
          ? `Scheduled ${room.id} message for ${new Date(scheduledAt).toISOString()}`
          : threadTopMsgId > 0
            ? `Posted comment on #${threadTopMsgId} in ${room.id}`
            : `Posted message in ${room.id}`,
        targetType: "eve_room",
        targetId: room.id,
        metadata: {
          roomId: room.id,
          mediaType,
          isSilent: Boolean(isSilent),
          status,
          scheduledAt,
          groupedId,
          threadTopMsgId,
        },
      });
      batchStmts.push(auditStmt);
    }

    const results = await db.batch(batchStmts);
    if ((results[0]?.meta?.changes ?? 0) !== 1) {
      throw new Error("Message insert did not commit");
    }

    let insertedRow = await db
      .prepare(
        "SELECT * FROM eve_room_messages WHERE room_id = ? AND sender_uid = ? AND thread_top_msg_id = ? AND created_at = ? ORDER BY id DESC LIMIT 1"
      )
      .bind(room.id, user.uid, threadTopMsgId, effectiveCreatedAt)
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

    const hydrated = await hydrateRoomMessages(
      db,
      room.id,
      [insertedRow],
      user.uid,
      access.isElevated,
      room.room_type
    );
    if (!isScheduledFuture && !isSilent) {
      schedulePushHook(
        c,
        c.env,
        room,
        Number(insertedRow.id),
        text || normalizedPoll?.question || "",
        mediaType,
        false,
        targetCategory,
        targetExamId
      );
    }

    if (threadTopMsgId > 0) {
      const countRow = await db
        .prepare("SELECT COUNT(*) as cnt FROM eve_room_messages WHERE room_id = ? AND thread_top_msg_id = ? AND status = 'sent'")
        .bind(room.id, threadTopMsgId)
        .first<{ cnt: number }>();
      return c.json({
        success: true,
        data: hydrated[0],
        commentsCount: Number(countRow?.cnt || 0),
      }, 201);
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
}

// ============================================================================
// POST /api/rooms/:roomId/messages - Create text/reply/media/album/gif/poll/scheduled message
// ============================================================================
roomRoutes.post("/:roomId/messages", async (c) => {
  const room = await resolveRoom(c.env.DB, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  return handleCreateRoomMessage(c, room, 0);
});

// ============================================================================
// GET /api/rooms/:roomId/messages/:msgId/comments - List comment thread for a post
// ============================================================================
roomRoutes.get("/:roomId/messages/:msgId/comments", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(c.env.DB, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
  }
  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }
  const parentRow = await db
    .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ? AND status = 'sent'")
    .bind(room.id, msgId)
    .first<EveRoomMessageRow>();
  if (!parentRow) {
    return c.json({ success: false, error: "Parent message not found" }, 404);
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

  const [commentsRes, countRow, hydratedParent] = await Promise.all([
    db
      .prepare(
        "SELECT * FROM eve_room_messages WHERE room_id = ? AND thread_top_msg_id = ? AND status = 'sent' ORDER BY id ASC LIMIT ?"
      )
      .bind(room.id, msgId, limit)
      .all<EveRoomMessageRow>(),
    db
      .prepare("SELECT COUNT(*) as cnt FROM eve_room_messages WHERE room_id = ? AND thread_top_msg_id = ? AND status = 'sent'")
      .bind(room.id, msgId)
      .first<{ cnt: number }>(),
    hydrateRoomMessages(db, room.id, [parentRow], user?.uid || "", access.isElevated, room.room_type),
  ]);

  const comments = await hydrateRoomMessages(
    db,
    room.id,
    commentsRes.results || [],
    user?.uid || "",
    access.isElevated,
    room.room_type
  );

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      msgId,
      commentsEnabled: Boolean(room.comments_enabled),
      commentsCount: Number(countRow?.cnt || 0),
      parentMessage: hydratedParent[0] || null,
      comments,
    },
  });
});

// ============================================================================
// POST /api/rooms/:roomId/messages/:msgId/comments - Post comment under a post
// ============================================================================
roomRoutes.post("/:roomId/messages/:msgId/comments", async (c) => {
  const room = await resolveRoom(c.env.DB, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }
  return handleCreateRoomMessage(c, room, msgId);
});

// ============================================================================
// PUT /api/rooms/:roomId/messages/:msgId - Edit message (Admin-only for channel)
// ============================================================================
roomRoutes.put("/:roomId/messages/:msgId", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);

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

  const isComment = Number(existing.thread_top_msg_id || 0) > 0;
  const isAuthor = existing.sender_uid === user.uid;
  const canEdit = access.isElevated || (isAuthor && !access.isBanned && !access.isMuted && (room.room_type !== "channel" || isComment));
  if (!canEdit) {
    return c.json({ success: false, error: "You do not have permission to edit this message" }, 403);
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
  if (user.isAdmin) {
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "ROOM_MESSAGE_EDITED",
      description: `Edited message #${msgId} in ${room.id}`,
      targetType: "eve_room_message",
      targetId: `${room.id}:${msgId}`,
      metadata: { roomId: room.id, msgId, textLength: nextText.length },
      condition: { sql: "changes() = 1", bindings: [] },
    });
    batchStmts.push(auditStmt);
  }

  const results = await db.batch(batchStmts);
  if ((results[0]?.meta?.changes ?? 0) !== 1) {
    return c.json({ success: false, error: "Message could not be updated" }, 409);
  }

  const updatedRow = await db
    .prepare("SELECT * FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<EveRoomMessageRow>();
  const hydrated = updatedRow
    ? await hydrateRoomMessages(db, room.id, [updatedRow], user.uid, access.isElevated, room.room_type)
    : [];

  return c.json({ success: true, data: hydrated[0] || null });
});

// ============================================================================
// DELETE /api/rooms/:roomId/messages/:msgId - Soft-delete message
// ============================================================================
roomRoutes.delete("/:roomId/messages/:msgId", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);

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

  const isComment = Number(existing.thread_top_msg_id || 0) > 0;
  const isAuthor = existing.sender_uid === user.uid;
  const canDelete =
    access.canDeleteOthers ||
    access.isElevated ||
    (isAuthor && !access.isBanned && (room.room_type !== "channel" || isComment));
  if (!canDelete) {
    return c.json({ success: false, error: "You do not have permission to delete this message" }, 403);
  }

  const now = Date.now();
  const softDeleteStmt = db
    .prepare(
      "UPDATE eve_room_messages SET status = 'deleted', edited_at = ? WHERE room_id = ? AND id = ? AND status != 'deleted'"
    )
    .bind(now, room.id, msgId);
  const clearPinStmt = db
    .prepare(
      `UPDATE eve_rooms
       SET pinned_msg_id = CASE WHEN pinned_msg_id = ? THEN 0 ELSE pinned_msg_id END,
           pinned_until = CASE WHEN pinned_msg_id = ? THEN 0 ELSE pinned_until END,
           updated_at = ?
       WHERE id = ?`
    )
    .bind(msgId, msgId, now, room.id);

  const batchStmts: D1PreparedStatement[] = [softDeleteStmt, clearPinStmt];
  if (existing.legacy_poll_id) {
    batchStmts.push(
      db.prepare("DELETE FROM poll_votes WHERE poll_id = ?").bind(existing.legacy_poll_id),
      db.prepare("DELETE FROM polls WHERE id = ?").bind(existing.legacy_poll_id)
    );
  }
  if (existing.legacy_broadcast_id) {
    batchStmts.push(
      db.prepare("DELETE FROM broadcast_reactions WHERE broadcast_id = ?").bind(existing.legacy_broadcast_id),
      db.prepare("DELETE FROM notifications WHERE id = ?").bind(existing.legacy_broadcast_id)
    );
  }
  if (user.isAdmin) {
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
    batchStmts.push(auditStmt);
  }
  if (access.canDeleteOthers || access.isElevated) {
    batchStmts.push(
      prepareRoomAdminLogStmt(db, room.id, user, {
        action: "MESSAGE_DELETED",
        targetMsgId: msgId,
        targetUserId: existing.sender_uid || "",
        details: { previousStatus: existing.status },
        now,
      })
    );
  }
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
  if ((results[0]?.meta?.changes ?? 0) < 1) {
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
// DELETE /api/rooms/:roomId/messages - Admin clear all messages in room
// ============================================================================
roomRoutes.delete("/:roomId/messages", requirePermission("send_broadcasts"), async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId") || "");
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }

  const now = Date.now();
  const softDeleteAllStmt = db
    .prepare(
      "UPDATE eve_room_messages SET status = 'deleted', edited_at = ? WHERE room_id = ? AND status != 'deleted'"
    )
    .bind(now, room.id);
  const clearPinStmt = db
    .prepare("UPDATE eve_rooms SET pinned_msg_id = 0, updated_at = ? WHERE id = ?")
    .bind(now, room.id);
  const clearEventStmt = db
    .prepare(
      "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'clear_history', 0, ?, ?)"
    )
    .bind(room.id, JSON.stringify({ clearedAt: now, actorUid: user.uid }), now);
  const roomLogStmt = prepareRoomAdminLogStmt(db, room.id, user, {
    action: "HISTORY_CLEARED",
    details: { roomId: room.id },
    now,
  });
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ROOM_HISTORY_CLEARED",
    description: `Cleared chat history in ${room.id}`,
    targetType: "eve_room",
    targetId: room.id,
    metadata: { roomId: room.id },
    condition: {
      sql: "EXISTS(SELECT 1 FROM eve_rooms WHERE id = ?)",
      bindings: [room.id],
    },
  });

  const results = await db.batch([softDeleteAllStmt, clearPinStmt, clearEventStmt, roomLogStmt, auditStmt]);
  const deletedCount = Number(results[0]?.meta?.changes ?? 0);

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      clearedAt: now,
      deletedCount,
    },
  });
});

// ============================================================================
// POST /api/rooms/:roomId/messages/:msgId/pin - Pin or unpin message
// ============================================================================
roomRoutes.post("/:roomId/messages/:msgId/pin", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canPin) {
    return c.json({ success: false, error: "You do not have permission to pin messages in this room" }, 403);
  }

  const msgId = parsePositiveInt(c.req.param("msgId"));
  if (!msgId) {
    return c.json({ success: false, error: "Invalid message ID" }, 400);
  }

  const msg = await db
    .prepare("SELECT id, status, text, legacy_broadcast_id FROM eve_room_messages WHERE room_id = ? AND id = ?")
    .bind(room.id, msgId)
    .first<{ id: number; status: string; text: string; legacy_broadcast_id?: string | null }>();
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
  let pinnedUntil = 0;
  if (shouldPin) {
    if ((body as any)?.pinnedUntil !== undefined && (body as any)?.pinnedUntil !== null && (body as any)?.pinnedUntil !== 0) {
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

  const updateRoomStmt = db
    .prepare("UPDATE eve_rooms SET pinned_msg_id = ?, pinned_until = ?, updated_at = ? WHERE id = ?")
    .bind(nextPinnedMsgId, pinnedUntil, now, room.id);
  const eventStmt = db
    .prepare(
      "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'message_pinned', ?, ?, ?)"
    )
    .bind(room.id, msgId, JSON.stringify({ pinned: shouldPin, pinnedMsgId: nextPinnedMsgId, pinnedUntil }), now);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: shouldPin ? "ROOM_MESSAGE_PINNED" : "ROOM_MESSAGE_UNPINNED",
    description: `${shouldPin ? "Pinned" : "Unpinned"} message #${msgId} in ${room.id}`,
    targetType: "eve_room_message",
    targetId: `${room.id}:${msgId}`,
    metadata: { roomId: room.id, msgId, pinned: shouldPin, pinnedUntil },
    condition: { sql: "changes() = 1", bindings: [] },
  });

  const batchPinStmts: D1PreparedStatement[] = [
    updateRoomStmt,
    eventStmt,
    prepareRoomAdminLogStmt(db, room.id, user, {
      action: shouldPin ? "MESSAGE_PINNED" : "MESSAGE_UNPINNED",
      targetMsgId: msgId,
      details: { pinned: shouldPin, pinnedUntil },
      now,
    }),
  ];
  if (msg.legacy_broadcast_id) {
    if (shouldPin) {
      batchPinStmts.push(
        db.prepare("UPDATE notifications SET is_pinned = 0, pinned_until = 0 WHERE is_pinned = 1 AND id != ?").bind(msg.legacy_broadcast_id),
        db.prepare("UPDATE notifications SET is_pinned = 1, pinned_until = ? WHERE id = ?").bind(pinnedUntil, msg.legacy_broadcast_id)
      );
    } else {
      batchPinStmts.push(
        db.prepare("UPDATE notifications SET is_pinned = 0, pinned_until = 0 WHERE id = ?").bind(msg.legacy_broadcast_id)
      );
    }
  }
  if (user.isAdmin) {
    batchPinStmts.push(auditStmt);
  }
  await db.batch(batchPinStmts);

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      msgId,
      isPinned: shouldPin,
      pinnedMsgId: nextPinnedMsgId,
      pinnedUntil,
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
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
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
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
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

  const now = Date.now();
  const audienceCtx = await resolveStudentAudienceContext(db, user, access.isElevated, now);
  if (!isUserEligibleForAudience(msg, audienceCtx)) {
    return c.json({ success: false, error: "You do not have access to vote on this poll" }, 403);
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

  if (optionIndex === null) {
    if (poll.isQuiz) {
      return c.json({ success: false, error: "Quiz votes cannot be retracted" }, 409);
    }
    const retractStmts: D1PreparedStatement[] = [
      db
        .prepare("DELETE FROM eve_room_poll_votes WHERE room_id = ? AND msg_id = ? AND user_id = ?")
        .bind(room.id, msgId, user.uid),
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'poll_voted', ?, ?, ?)"
        )
        .bind(room.id, msgId, JSON.stringify({ retracted: true }), now),
    ];
    if (msg.legacy_poll_id) {
      retractStmts.push(
        db.prepare("DELETE FROM poll_votes WHERE poll_id = ? AND user_id = ?").bind(msg.legacy_poll_id, user.uid)
      );
    }
    await db.batch(retractStmts);
  } else {
    if (!Number.isSafeInteger(optionIndex) || optionIndex < 0 || optionIndex >= poll.options.length) {
      return c.json({ success: false, error: "Valid optionIndex required" }, 400);
    }

    if (poll.isQuiz) {
      const quizBatch: D1PreparedStatement[] = [
        db
          .prepare(
            "INSERT OR IGNORE INTO eve_room_poll_votes (room_id, msg_id, user_id, option_index, created_at) VALUES (?, ?, ?, ?, ?)"
          )
          .bind(room.id, msgId, user.uid, optionIndex, now),
        db
          .prepare(
            "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT ?, 'poll_voted', ?, ?, ? WHERE changes() = 1"
          )
          .bind(room.id, msgId, JSON.stringify({ isQuiz: true }), now),
      ];
      if (msg.legacy_poll_id) {
        quizBatch.push(
          db
            .prepare(
              "INSERT OR IGNORE INTO poll_votes (poll_id, user_id, option_index, voted_at) VALUES (?, ?, ?, ?)"
            )
            .bind(msg.legacy_poll_id, user.uid, optionIndex, now)
        );
      }
      const batchRes = await db.batch(quizBatch);
      if ((batchRes[0]?.meta?.changes ?? 0) !== 1) {
        return c.json({ success: false, error: "You have already answered this quiz" }, 409);
      }
    } else {
      const pollBatch: D1PreparedStatement[] = [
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
      ];
      if (msg.legacy_poll_id) {
        pollBatch.push(
          db
            .prepare(
              `INSERT INTO poll_votes (poll_id, user_id, option_index, voted_at)
               VALUES (?, ?, ?, ?)
               ON CONFLICT(poll_id, user_id) DO UPDATE SET
                 option_index = excluded.option_index,
                 voted_at = excluded.voted_at`
            )
            .bind(msg.legacy_poll_id, user.uid, optionIndex, now)
        );
      }
      await db.batch(pollBatch);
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
    .prepare("SELECT COUNT(*) as cnt FROM eve_room_messages WHERE room_id = ? AND status = 'sent' AND thread_top_msg_id = 0 AND id > ?")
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

// ============================================================================
// POST /api/rooms/:roomId/mute - Per-student notification mute/unmute (never affects other users)
// ============================================================================
roomRoutes.post("/:roomId/mute", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
  }

  const body = await c.req.json().catch(() => ({}));
  const b = body && typeof body === "object" && !Array.isArray(body) ? (body as Record<string, any>) : {};
  const now = Date.now();
  let muted = typeof b.muted === "boolean" ? b.muted : true;
  let mutedUntil = 0;

  if (b.mutedUntil !== undefined) {
    const val = Number(b.mutedUntil);
    if (!Number.isSafeInteger(val) || val < 0) {
      return c.json({ success: false, error: "mutedUntil must be a non-negative integer" }, 400);
    }
    mutedUntil = val;
    if (b.muted === undefined) {
      muted = mutedUntil === 0 || mutedUntil > now;
    }
  } else if (b.durationSeconds !== undefined) {
    const sec = Number(b.durationSeconds);
    if (!Number.isSafeInteger(sec) || sec < 0) {
      return c.json({ success: false, error: "durationSeconds must be a non-negative integer" }, 400);
    }
    muted = sec > 0;
    mutedUntil = sec > 0 ? now + sec * 1000 : 0;
  }

  if (!muted) {
    mutedUntil = 0;
  }

  await db
    .prepare(
      `INSERT INTO eve_room_notification_mutes (room_id, user_id, muted, muted_until, updated_at)
       VALUES (?, ?, ?, ?, ?)
       ON CONFLICT(room_id, user_id) DO UPDATE SET
         muted = excluded.muted,
         muted_until = excluded.muted_until,
         updated_at = excluded.updated_at`
    )
    .bind(room.id, user.uid, muted ? 1 : 0, mutedUntil, now)
    .run();

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      userId: user.uid,
      muted,
      mutedUntil,
      updatedAt: now,
    },
  });
});

// ============================================================================
// GET /api/rooms/:roomId/members - List room members & roles
// ============================================================================
roomRoutes.get("/:roomId/members", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(c.env.DB, user, c.env, room);
  if (!access.canRead) {
    return c.json({ success: false, error: "You do not have access to this room" }, 403);
  }

  const defaultPerms = parseRoomPermissions(room.default_permissions_json, DEFAULT_GROUP_PERMISSIONS);
  const { results } = await db
    .prepare(
      `SELECT * FROM eve_room_members
       WHERE room_id = ?
       ORDER BY CASE role
         WHEN 'creator' THEN 0
         WHEN 'admin' THEN 1
         WHEN 'member' THEN 2
         WHEN 'restricted' THEN 3
         ELSE 4
       END, joined_at ASC`
    )
    .bind(room.id)
    .all<EveRoomMemberRow>();

  return c.json({
    success: true,
    data: (results || []).map((m) => ({
      roomId: m.room_id,
      userId: m.user_id,
      displayName: m.display_name || m.user_id,
      role: m.role,
      permissions:
        m.role === "creator" || m.role === "admin"
          ? { ...FULL_ADMIN_PERMISSIONS }
          : parseRoomPermissions(m.permissions_json, defaultPerms),
      mutedUntil: Number(m.muted_until || 0),
      lastSentAt: Number(m.last_sent_at || 0),
      joinedAt: Number(m.joined_at || 0),
    })),
  });
});

// ============================================================================
// PUT /api/rooms/:roomId/members/:userId - Promote/demote, permissions, ban
// ============================================================================
roomRoutes.put("/:roomId/members/:userId", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  const targetUid = String(c.req.param("userId") || "").trim();
  if (!targetUid) {
    return c.json({ success: false, error: "userId is required" }, 400);
  }

  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Invalid member update payload" }, 400);
  }
  const b = body as Record<string, any>;

  const nextRole = typeof b.role === "string" ? b.role.trim().toLowerCase() : "member";
  if (!VALID_MEMBER_ROLES.has(nextRole) || nextRole === "creator") {
    return c.json({ success: false, error: "role must be admin, member, restricted, or banned" }, 400);
  }
  if (nextRole === "banned" && !access.canBan && !access.canManageMembers) {
    return c.json({ success: false, error: "Missing ban or member management permission" }, 403);
  }
  if (nextRole !== "banned" && !access.canManageMembers) {
    return c.json({ success: false, error: "Missing member management permission" }, 403);
  }

  const existingMember = await getRoomMember(db, room.id, targetUid);
  if (existingMember?.role === "creator" && !access.isGlobalAdmin) {
    return c.json({ success: false, error: "Room creator cannot be modified" }, 403);
  }

  const defaultPerms = parseRoomPermissions(room.default_permissions_json, DEFAULT_GROUP_PERMISSIONS);
  const nextPerms =
    nextRole === "admin"
      ? { ...FULL_ADMIN_PERMISSIONS }
      : b.permissions !== undefined
        ? parseRoomPermissions(b.permissions, defaultPerms)
        : existingMember
          ? parseRoomPermissions(existingMember.permissions_json, defaultPerms)
          : defaultPerms;
  const displayName =
    typeof b.displayName === "string" && b.displayName.trim()
      ? b.displayName.trim().slice(0, 80)
      : existingMember?.display_name || targetUid;
  const nextMutedUntil =
    b.mutedUntil !== undefined && Number.isSafeInteger(Number(b.mutedUntil)) && Number(b.mutedUntil) >= 0
      ? Number(b.mutedUntil)
      : nextRole === "member" || nextRole === "admin"
        ? 0
        : Number(existingMember?.muted_until || 0);
  const now = Date.now();

  await db.batch([
    db
      .prepare(
        `INSERT INTO eve_room_members (
           room_id, user_id, display_name, role, permissions_json, muted_until, last_sent_at, joined_at
         ) VALUES (?, ?, ?, ?, ?, ?, 0, ?)
         ON CONFLICT(room_id, user_id) DO UPDATE SET
           display_name = excluded.display_name,
           role = excluded.role,
           permissions_json = excluded.permissions_json,
           muted_until = excluded.muted_until`
      )
      .bind(room.id, targetUid, displayName, nextRole, JSON.stringify(nextPerms), nextMutedUntil, now),
    db
      .prepare(
        "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'member_updated', 0, ?, ?)"
      )
      .bind(room.id, JSON.stringify({ userId: targetUid, role: nextRole, mutedUntil: nextMutedUntil }), now),
    prepareRoomAdminLogStmt(db, room.id, user, {
      action: nextRole === "banned" ? "MEMBER_BANNED" : "MEMBER_ROLE_UPDATED",
      targetUserId: targetUid,
      details: { role: nextRole, mutedUntil: nextMutedUntil },
      now,
    }),
  ]);

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      userId: targetUid,
      displayName,
      role: nextRole,
      permissions: nextPerms,
      mutedUntil: nextMutedUntil,
    },
  });
});

// ============================================================================
// POST /api/rooms/:roomId/members/:userId/mute - Timed mute or unmute member
// ============================================================================
roomRoutes.post("/:roomId/members/:userId/mute", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canBan && !access.canManageMembers) {
    return c.json({ success: false, error: "Missing mute/moderation permission" }, 403);
  }
  const targetUid = String(c.req.param("userId") || "").trim();
  if (!targetUid) {
    return c.json({ success: false, error: "userId is required" }, 400);
  }

  const body = await c.req.json().catch(() => ({}));
  const b = body && typeof body === "object" && !Array.isArray(body) ? (body as Record<string, any>) : {};
  const now = Date.now();
  let mutedUntil = 0;
  if (b.mutedUntil !== undefined) {
    const val = Number(b.mutedUntil);
    if (!Number.isSafeInteger(val) || val < 0) {
      return c.json({ success: false, error: "mutedUntil must be a valid epoch ms timestamp" }, 400);
    }
    mutedUntil = val;
  } else if (b.durationSeconds !== undefined) {
    const sec = Number(b.durationSeconds);
    if (!Number.isSafeInteger(sec) || sec < 0) {
      return c.json({ success: false, error: "durationSeconds must be a non-negative integer" }, 400);
    }
    mutedUntil = sec === 0 ? 0 : now + sec * 1000;
  } else {
    mutedUntil = now + 3600 * 1000; // Default 1 hour mute
  }

  const existing = await getRoomMember(db, room.id, targetUid);
  if (existing?.role === "creator") {
    return c.json({ success: false, error: "Room creator cannot be muted" }, 403);
  }

  const isMuting = mutedUntil > now;
  const nextRole = isMuting ? "restricted" : existing?.role === "restricted" ? "member" : (existing?.role || "member");
  const displayName = existing?.display_name || targetUid;

  await db.batch([
    db
      .prepare(
        `INSERT INTO eve_room_members (
           room_id, user_id, display_name, role, permissions_json, muted_until, last_sent_at, joined_at
         ) VALUES (?, ?, ?, ?, '{}', ?, 0, ?)
         ON CONFLICT(room_id, user_id) DO UPDATE SET
           role = excluded.role,
           muted_until = excluded.muted_until`
      )
      .bind(room.id, targetUid, displayName, nextRole, isMuting ? mutedUntil : 0, now),
    db
      .prepare(
        "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) VALUES (?, 'member_updated', 0, ?, ?)"
      )
      .bind(room.id, JSON.stringify({ userId: targetUid, role: nextRole, mutedUntil: isMuting ? mutedUntil : 0 }), now),
    prepareRoomAdminLogStmt(db, room.id, user, {
      action: isMuting ? "MEMBER_MUTED" : "MEMBER_UNMUTED",
      targetUserId: targetUid,
      details: { mutedUntil: isMuting ? mutedUntil : 0 },
      now,
    }),
  ]);

  return c.json({
    success: true,
    data: {
      roomId: room.id,
      userId: targetUid,
      role: nextRole,
      mutedUntil: isMuting ? mutedUntil : 0,
    },
  });
});

// ============================================================================
// DELETE /api/rooms/:roomId/members/:userId - Kick or leave room
// ============================================================================
roomRoutes.delete("/:roomId/members/:userId", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const targetUid = String(c.req.param("userId") || "").trim();
  const isSelfLeave = targetUid === user.uid;
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!isSelfLeave && !access.canManageMembers && !access.canBan) {
    return c.json({ success: false, error: "Missing permission to remove member" }, 403);
  }
  const existing = await getRoomMember(db, room.id, targetUid);
  if (existing?.role === "creator" && !access.isGlobalAdmin) {
    return c.json({ success: false, error: "Room creator cannot be removed" }, 403);
  }

  const now = Date.now();
  await db.batch([
    db.prepare("DELETE FROM eve_room_members WHERE room_id = ? AND user_id = ?").bind(room.id, targetUid),
    prepareRoomAdminLogStmt(db, room.id, user, {
      action: isSelfLeave ? "MEMBER_LEFT" : "MEMBER_REMOVED",
      targetUserId: targetUid,
      now,
    }),
  ]);

  return c.json({ success: true, data: { roomId: room.id, userId: targetUid, removed: true } });
});

// ============================================================================
// GET /api/rooms/:roomId/invites - List invite links
// ============================================================================
roomRoutes.get("/:roomId/invites", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canInvite && !access.isElevated) {
    return c.json({ success: false, error: "Missing invite permission" }, 403);
  }

  const { results } = await db
    .prepare("SELECT * FROM eve_room_invites WHERE room_id = ? ORDER BY created_at DESC LIMIT 100")
    .bind(room.id)
    .all<EveRoomInviteRow>();

  return c.json({
    success: true,
    data: (results || []).map((inv) => ({
      code: inv.code,
      roomId: inv.room_id,
      createdByUid: inv.created_by_uid,
      title: inv.title || "",
      expiresAt: Number(inv.expires_at || 0),
      usageLimit: Number(inv.usage_limit || 0),
      usageCount: Number(inv.usage_count || 0),
      revoked: Boolean(inv.revoked),
      createdAt: Number(inv.created_at || 0),
    })),
  });
});

// ============================================================================
// POST /api/rooms/:roomId/invites - Generate shareable invite code
// ============================================================================
roomRoutes.post("/:roomId/invites", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canInvite && !access.isElevated) {
    return c.json({ success: false, error: "Missing invite permission" }, 403);
  }

  const body = await c.req.json().catch(() => ({}));
  const b = body && typeof body === "object" && !Array.isArray(body) ? (body as Record<string, any>) : {};
  const title = typeof b.title === "string" ? b.title.trim().slice(0, 80) : "";
  const now = Date.now();
  let expiresAt = 0;
  if (b.expiresAt !== undefined && Number(b.expiresAt) > 0) {
    expiresAt = Number(b.expiresAt);
  } else if (b.expiresInSeconds !== undefined && Number(b.expiresInSeconds) > 0) {
    expiresAt = now + Number(b.expiresInSeconds) * 1000;
  }
  const usageLimit =
    b.usageLimit !== undefined && Number.isSafeInteger(Number(b.usageLimit)) && Number(b.usageLimit) > 0
      ? Number(b.usageLimit)
      : 0;
  const code = `eve_${crypto.randomUUID().replace(/-/g, "").slice(0, 14)}`;

  await db.batch([
    db
      .prepare(
        `INSERT INTO eve_room_invites (
           code, room_id, created_by_uid, title, expires_at, usage_limit, usage_count, revoked, created_at
         ) VALUES (?, ?, ?, ?, ?, ?, 0, 0, ?)`
      )
      .bind(code, room.id, user.uid, title, expiresAt, usageLimit, now),
    prepareRoomAdminLogStmt(db, room.id, user, {
      action: "INVITE_CREATED",
      details: { code, usageLimit, expiresAt },
      now,
    }),
  ]);

  return c.json({
    success: true,
    data: {
      code,
      roomId: room.id,
      title,
      expiresAt,
      usageLimit,
      usageCount: 0,
      revoked: false,
      createdAt: now,
    },
  }, 201);
});

// ============================================================================
// DELETE /api/rooms/:roomId/invites/:code - Revoke invite code
// ============================================================================
roomRoutes.delete("/:roomId/invites/:code", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = c.env.DB;
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(db, user, c.env, room);
  if (!access.canInvite && !access.isElevated) {
    return c.json({ success: false, error: "Missing invite permission" }, 403);
  }
  const code = String(c.req.param("code") || "").trim();
  const now = Date.now();
  const res = await db.batch([
    db.prepare("UPDATE eve_room_invites SET revoked = 1 WHERE room_id = ? AND code = ?").bind(room.id, code),
    prepareRoomAdminLogStmt(db, room.id, user, {
      action: "INVITE_REVOKED",
      details: { code },
      now,
    }),
  ]);
  if ((res[0]?.meta?.changes ?? 0) < 1) {
    return c.json({ success: false, error: "Invite not found" }, 404);
  }
  return c.json({ success: true, data: { roomId: room.id, code, revoked: true } });
});

// ============================================================================
// GET /api/rooms/:roomId/admin-log - Recent Actions log (Admin-only)
// ============================================================================
roomRoutes.get("/:roomId/admin-log", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  const db = getReadDb(c.env.DB);
  const room = await resolveRoom(db, c.req.param("roomId"));
  if (!room) {
    return c.json({ success: false, error: "Room not found" }, 404);
  }
  const access = await resolveRoomAccess(c.env.DB, user, c.env, room);
  if (!access.canViewAdminLog) {
    return c.json({ success: false, error: "Admin permissions required to view admin log" }, 403);
  }

  const rawLimit = c.req.query("limit");
  let limit = 50;
  if (rawLimit !== undefined) {
    const parsedLimit = parsePositiveInt(rawLimit);
    if (parsedLimit !== null) limit = Math.min(100, parsedLimit);
  }

  const { results } = await db
    .prepare("SELECT * FROM eve_room_admin_log WHERE room_id = ? ORDER BY id DESC LIMIT ?")
    .bind(room.id, limit)
    .all<EveRoomAdminLogRow>();

  return c.json({
    success: true,
    data: (results || []).map((row) => ({
      id: Number(row.id),
      roomId: row.room_id,
      actorUid: row.actor_uid,
      actorName: row.actor_name || row.actor_uid,
      action: row.action,
      targetUserId: row.target_user_id || "",
      targetMsgId: Number(row.target_msg_id || 0),
      details: safeJsonParse<Record<string, any>>(row.details_json, {}),
      createdAt: Number(row.created_at || 0),
    })),
  });
});
