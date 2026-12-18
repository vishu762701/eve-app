// ============================================================================
// Community Polls & Single-Vote Logic
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../middleware/authMiddleware";
import { AuthUser, Env, EveRoomMessageRow, PollRow } from "../types";
import { readAppConfig } from "../util/appConfig";
import {
  isUserEligibleForAudience,
  normalizeAudienceInput,
  resolveStudentAudienceContext,
} from "../util/audience";
import { prepareAdminAuditLog } from "../util/auditLog";
import { batchReadRows, getReadDb } from "../util/d1Session";
import { dispatchRoomMessagePush } from "../util/fcmPush";

export const pollRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

async function getPollsTableColumns(db: D1Database): Promise<Set<string>> {
  try {
    const { results } = await db.prepare("PRAGMA table_info(polls)").all<{ name?: string }>();
    return new Set((results || []).map((r) => String(r?.name || "").trim().toLowerCase()).filter(Boolean));
  } catch {
    return new Set<string>();
  }
}

async function hasAnnouncementsRoomTable(db: D1Database): Promise<boolean> {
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

function buildPollResponse(
  p: {
    id: string;
    question: string;
    created_at: number;
    ends_at: number;
    active: number;
    created_by: string;
    is_quiz?: number | null;
    correct_option_index?: number | null;
    explanation?: string | null;
    room_msg_id?: number | null;
    target_category?: string | null;
    target_exam_id?: string | null;
    is_silent?: number | null;
  },
  options: string[],
  voteCounts: Record<string, number>,
  userVote: number | null,
  isAdmin: boolean
) {
  const isQuiz = p.is_quiz === undefined || p.is_quiz === null ? true : Boolean(p.is_quiz);
  const rawCorrect = Number.isSafeInteger(Number(p.correct_option_index))
    ? Number(p.correct_option_index)
    : -1;
  const hasValidCorrect = isQuiz && rawCorrect >= 0 && rawCorrect < options.length;
  const hasVoted = userVote !== null;
  const canRevealAnswer = hasVoted || isAdmin;
  const correctOptionIndex = hasValidCorrect && canRevealAnswer ? rawCorrect : null;
  const isCorrect = hasValidCorrect && hasVoted ? userVote === rawCorrect : null;
  const rawExplanation = typeof p.explanation === "string" ? p.explanation : "";
  const explanation = canRevealAnswer ? rawExplanation : "";
  let totalVotes = 0;
  for (let i = 0; i < options.length; i++) {
    totalVotes += Number(voteCounts[String(i)] || 0);
  }
  const correctVotes = hasValidCorrect ? Number(voteCounts[String(rawCorrect)] || 0) : 0;
  const accuracyPercent = hasValidCorrect && totalVotes > 0 && canRevealAnswer
    ? Math.round((correctVotes * 100) / totalVotes)
    : 0;

  return {
    id: p.id,
    question: p.question,
    options,
    createdAt: p.created_at,
    endsAt: p.ends_at,
    active: Boolean(p.active),
    createdBy: p.created_by,
    voteCounts,
    totalVotes,
    userVote,
    isQuiz,
    correctOptionIndex,
    isCorrect,
    explanation,
    ...(isAdmin ? { accuracyPercent } : {}),
    targetCategory: p.target_category || "All Users",
    targetExamId: p.target_exam_id || "",
    isSilent: Boolean(p.is_silent),
    ...(Number(p.room_msg_id || 0) > 0 ? { roomMsgId: Number(p.room_msg_id) } : {}),
  };
}

async function getVoteCountsForPoll(
  db: D1Database,
  pollId: string,
  optionsCount: number,
  roomMsgId: number = 0
): Promise<Record<string, number>> {
  const counts: Record<string, number> = {};
  for (let i = 0; i < optionsCount; i++) {
    counts[String(i)] = 0;
  }

  let results: Array<{ option_index: number; vote_count: number }> = [];
  if (roomMsgId > 0) {
    try {
      const roomRes = await db
        .prepare(
          "SELECT option_index, COUNT(*) as vote_count FROM eve_room_poll_votes WHERE room_id = 'announcements' AND msg_id = ? GROUP BY option_index"
        )
        .bind(roomMsgId)
        .all<{ option_index: number; vote_count: number }>();
      results = roomRes.results || [];
    } catch {
      results = [];
    }
  }
  if (results.length === 0) {
    const legacyRes = await db
      .prepare("SELECT option_index, COUNT(*) as vote_count FROM poll_votes WHERE poll_id = ? GROUP BY option_index")
      .bind(pollId)
      .all<{ option_index: number; vote_count: number }>();
    results = legacyRes.results || [];
  }

  for (const r of results || []) {
    // Legacy invalid votes remain on disk for audit, never invent UI options.
    const index = Number(r.option_index);
    if (Number.isSafeInteger(index) && index >= 0 && index < optionsCount) {
      counts[String(index)] = r.vote_count;
    }
  }

  return counts;
}

export async function fetchPollsPayload(db: D1Database, user: AuthUser | undefined) {
  const isAdmin = user?.isAdmin === true;
  const [cols, hasRooms] = await Promise.all([
    getPollsTableColumns(db),
    hasAnnouncementsRoomTable(db),
  ]);
  const hasRoomMsgCol = cols.has("room_msg_id");

  const pollsStmt = db.prepare("SELECT * FROM polls ORDER BY created_at DESC");
  const countsStmt = db.prepare(
    "SELECT poll_id, option_index, COUNT(*) as vote_count FROM poll_votes GROUP BY poll_id, option_index"
  );
  const stmts: D1PreparedStatement[] = [pollsStmt, countsStmt];
  if (user?.uid) {
    stmts.push(db.prepare("SELECT poll_id, option_index FROM poll_votes WHERE user_id = ?").bind(user.uid));
  }

  const batchOut = await batchReadRows<any>(db, stmts);
  const legacyPolls = (batchOut[0] || []) as PollRow[];
  const legacyCounts = (batchOut[1] || []) as Array<{ poll_id: string; option_index: number; vote_count: number }>;
  const legacyMyVotes = (batchOut[2] || []) as Array<{ poll_id: string; option_index: number }>;

  let roomPolls: EveRoomMessageRow[] = [];
  let roomCounts: Array<{ msg_id: number; option_index: number; vote_count: number }> = [];
  let roomMyVotes: Array<{ msg_id: number; option_index: number }> = [];
  if (hasRooms) {
    const roomBatch = await batchReadRows<any>(db, [
      db.prepare(
        "SELECT * FROM eve_room_messages WHERE room_id = 'announcements' AND media_type = 'poll' AND status = 'sent' AND thread_top_msg_id = 0 ORDER BY created_at DESC, id DESC"
      ),
      db.prepare(
        "SELECT msg_id, option_index, COUNT(*) as vote_count FROM eve_room_poll_votes WHERE room_id = 'announcements' GROUP BY msg_id, option_index"
      ),
      ...(user?.uid
        ? [
            db
              .prepare(
                "SELECT msg_id, option_index FROM eve_room_poll_votes WHERE room_id = 'announcements' AND user_id = ?"
              )
              .bind(user.uid),
          ]
        : []),
    ]);
    roomPolls = (roomBatch[0] || []) as EveRoomMessageRow[];
    roomCounts = (roomBatch[1] || []) as Array<{ msg_id: number; option_index: number; vote_count: number }>;
    roomMyVotes = (roomBatch[2] || []) as Array<{ msg_id: number; option_index: number }>;
  }

  const audienceCtx = await resolveStudentAudienceContext(db, user, isAdmin);

  const legacyCountsByPoll = new Map<string, Record<number, number>>();
  for (const r of legacyCounts || []) {
    let map = legacyCountsByPoll.get(r.poll_id);
    if (!map) {
      map = {};
      legacyCountsByPoll.set(r.poll_id, map);
    }
    map[Number(r.option_index)] = Number(r.vote_count || 0);
  }

  const legacyVoteByPoll = new Map<string, number>();
  for (const v of legacyMyVotes || []) {
    legacyVoteByPoll.set(v.poll_id, Number(v.option_index));
  }

  const roomCountsByMsg = new Map<number, Record<number, number>>();
  for (const r of roomCounts || []) {
    const mid = Number(r.msg_id);
    let map = roomCountsByMsg.get(mid);
    if (!map) {
      map = {};
      roomCountsByMsg.set(mid, map);
    }
    map[Number(r.option_index)] = Number(r.vote_count || 0);
  }

  const roomVoteByMsg = new Map<number, number>();
  for (const v of roomMyVotes || []) {
    roomVoteByMsg.set(Number(v.msg_id), Number(v.option_index));
  }

  const legacyPollById = new Map<string, PollRow>();
  for (const p of legacyPolls) {
    legacyPollById.set(p.id, p);
  }

  const seenLegacyPollIds = new Set<string>();
  const list: any[] = [];

  // 1. Canonical source of truth: announcements room poll messages
  for (const msg of roomPolls) {
    if (!isUserEligibleForAudience(msg, audienceCtx)) continue;
    let parsed: Record<string, any> | null = null;
    try {
      parsed = JSON.parse(msg.poll_json);
    } catch {
      parsed = null;
    }
    if (!parsed || !Array.isArray(parsed.options) || parsed.options.length < 2) continue;

    const linkedPollId = String(msg.legacy_poll_id || parsed.pollId || "").trim();
    const linkedLegacy = linkedPollId ? legacyPollById.get(linkedPollId) : undefined;
    if (linkedPollId) seenLegacyPollIds.add(linkedPollId);

    const mid = Number(msg.id);
    const rawCountsRoom = roomCountsByMsg.get(mid) || {};
    const rawCountsLegacy = linkedPollId ? (legacyCountsByPoll.get(linkedPollId) || {}) : {};
    const useRoomCounts = Object.keys(rawCountsRoom).length > 0 || !linkedPollId;
    const rawCounts = useRoomCounts ? rawCountsRoom : rawCountsLegacy;

    const options = parsed.options.map((o: unknown) => String(o));
    const voteCounts: Record<string, number> = {};
    for (let i = 0; i < options.length; i++) {
      voteCounts[String(i)] = rawCounts[i] || 0;
    }
    const userVote = roomVoteByMsg.has(mid)
      ? (roomVoteByMsg.get(mid) ?? null)
      : (linkedPollId && legacyVoteByPoll.has(linkedPollId) ? (legacyVoteByPoll.get(linkedPollId) ?? null) : null);

    list.push(
      buildPollResponse(
        {
          id: linkedPollId || `room_${mid}`,
          question: String(parsed.question || ""),
          created_at: Number(linkedLegacy?.created_at || msg.created_at || 0),
          ends_at: Number(linkedLegacy?.ends_at || 0),
          active: parsed.closed ? 0 : (linkedLegacy ? linkedLegacy.active : 1),
          created_by: String(linkedLegacy?.created_by || msg.sender_uid || ""),
          is_quiz: parsed.isQuiz === false ? 0 : 1,
          correct_option_index:
            parsed.correctOptionIndex !== undefined ? Number(parsed.correctOptionIndex) : (linkedLegacy?.correct_option_index ?? -1),
          explanation:
            typeof parsed.explanation === "string" ? parsed.explanation : (linkedLegacy?.explanation ?? ""),
          room_msg_id: mid,
          target_category: msg.target_category || linkedLegacy?.target_category || "All Users",
          target_exam_id: msg.target_exam_id || linkedLegacy?.target_exam_id || "",
          is_silent: Number(msg.is_silent || linkedLegacy?.is_silent || 0),
        },
        options,
        voteCounts,
        userVote,
        isAdmin
      )
    );
  }

  // 2. Fallback for unbridged rows inserted directly in tests/legacy fixtures
  for (const p of legacyPolls) {
    if (seenLegacyPollIds.has(p.id)) continue;
    if (!isUserEligibleForAudience(p, audienceCtx)) continue;
    let options: string[] = [];
    try {
      options = JSON.parse(p.options_json);
    } catch (_e) {}

    const linkedRoomId = hasRoomMsgCol ? Number(p.room_msg_id || 0) : 0;
    const rawCounts = linkedRoomId > 0 && roomCountsByMsg.has(linkedRoomId)
      ? (roomCountsByMsg.get(linkedRoomId) || {})
      : (legacyCountsByPoll.get(p.id) || {});
    const voteCounts: Record<string, number> = {};
    for (let i = 0; i < options.length; i++) {
      voteCounts[String(i)] = rawCounts[i] || 0;
    }
    const userVote = linkedRoomId > 0 && roomVoteByMsg.has(linkedRoomId)
      ? (roomVoteByMsg.get(linkedRoomId) ?? null)
      : (legacyVoteByPoll.has(p.id) ? (legacyVoteByPoll.get(p.id) ?? null) : null);
    list.push(buildPollResponse(p, options, voteCounts, userVote, isAdmin));
  }

  return list;
}

// GET /api/polls - List all polls (with caller vote included to avoid N+1 fetches)
pollRoutes.get("/", async (c) => {
  const db = getReadDb(c.env.DB);
  const list = await fetchPollsPayload(db, c.get("user"));
  return c.json({ success: true, data: list });
});

// GET /api/polls/active - Get current active poll
pollRoutes.get("/active", async (c) => {
  const db = getReadDb(c.env.DB);
  const user = c.get("user");
  const now = Date.now();
  const list = await fetchPollsPayload(db, user);
  for (const item of list) {
    if (!item.active) continue;
    if (item.endsAt > 0 && now > item.endsAt) continue;
    return c.json({ success: true, data: item });
  }
  return c.json({ success: true, data: null });
});

// POST /api/polls - Create poll / quiz (Admin)
pollRoutes.post("/", requirePermission("moderate_feedback"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const question = String(body.question || "").trim();
  const optionsRaw: string[] = Array.isArray(body.options) ? body.options : [];
  const options = optionsRaw.map((o) => String(o).trim()).filter(Boolean);
  const endsAt = Number(body.endsAt) || 0;
  const active = body.active !== false ? 1 : 0;
  const isQuiz = body.isQuiz !== false;
  const explanation = typeof body.explanation === "string" ? body.explanation.trim().slice(0, 500) : "";
  const isSilent = body.isSilent === true || body.isSilent === 1 || body.isSilent === "true" ? 1 : 0;

  if (!question || options.length < 2) {
    return c.json({ success: false, error: "Question and at least 2 options are required" }, 400);
  }

  const audience = normalizeAudienceInput(
    body.targetCategory ?? body.target_category ?? "All Users",
    body.targetExamId ?? body.target_exam_id ?? ""
  );
  if (!audience.valid) {
    return c.json({ success: false, error: audience.error || "Invalid audience target" }, 400);
  }

  let correctOptionIndex = -1;
  if (
    isQuiz &&
    body.correctOptionIndex !== undefined &&
    body.correctOptionIndex !== null &&
    body.correctOptionIndex !== ""
  ) {
    if (!Number.isSafeInteger(body.correctOptionIndex) ||
        (body.correctOptionIndex !== -1 &&
          (body.correctOptionIndex < 0 || body.correctOptionIndex >= options.length))) {
      return c.json({
        success: false,
        error: "correctOptionIndex must match one of the options",
      }, 400);
    }
    correctOptionIndex = body.correctOptionIndex;
  }

  const id = crypto.randomUUID();
  const now = Date.now();
  const db = c.env.DB;
  const [cols, hasRooms] = await Promise.all([
    getPollsTableColumns(db),
    hasAnnouncementsRoomTable(db),
  ]);
  const hasQuizCols = cols.has("is_quiz") && cols.has("correct_option_index") && cols.has("explanation");
  const hasPack2Cols = cols.has("room_msg_id") && cols.has("target_category") && cols.has("target_exam_id") && cols.has("is_silent");

  const stmts: D1PreparedStatement[] = [];
  let senderName = "Announcements";
  if (hasRooms) {
    const cfg = await readAppConfig(db).catch(() => null);
    if (cfg?.announcementChannelName) {
      senderName = cfg.announcementChannelName;
    }
    const roomPollPayload = {
      question,
      options,
      isQuiz,
      anonymous: true,
      multipleChoice: false,
      closed: active === 0,
      correctOptionIndex,
      explanation,
      pollId: id,
    };
    stmts.push(
      db
        .prepare(
          `INSERT INTO eve_room_messages (
             room_id, sender_uid, sender_name, text, entities_json, reply_to_msg_id,
             media_type, media_url, media_meta_json, poll_json,
             views_count, is_silent, scheduled_at, status, edited_at, grouped_id, thread_top_msg_id,
             target_category, target_exam_id, legacy_poll_id, created_at
           ) VALUES ('announcements', ?, ?, '', '[]', 0, 'poll', '', '{}', ?, 0, ?, 0, 'sent', 0, 0, 0, ?, ?, ?, ?)`
        )
        .bind(
          user.uid || user.email || "admin",
          senderName,
          JSON.stringify(roomPollPayload),
          isSilent,
          audience.targetCategory,
          audience.targetExamId,
          id,
          now
        )
    );
  }

  if (hasQuizCols && hasPack2Cols) {
    stmts.push(
      hasRooms
        ? db
            .prepare(
              `INSERT INTO polls (id, question, options_json, created_at, ends_at, active, created_by, is_quiz, correct_option_index, explanation, room_msg_id, target_category, target_exam_id, is_silent)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, COALESCE((SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_poll_id = ? LIMIT 1), 0), ?, ?, ?)`
            )
            .bind(
              id,
              question,
              JSON.stringify(options),
              now,
              endsAt,
              active,
              user.email,
              isQuiz ? 1 : 0,
              correctOptionIndex,
              explanation,
              id,
              audience.targetCategory,
              audience.targetExamId,
              isSilent
            )
        : db
            .prepare(
              "INSERT INTO polls (id, question, options_json, created_at, ends_at, active, created_by, is_quiz, correct_option_index, explanation, room_msg_id, target_category, target_exam_id, is_silent) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)"
            )
            .bind(
              id,
              question,
              JSON.stringify(options),
              now,
              endsAt,
              active,
              user.email,
              isQuiz ? 1 : 0,
              correctOptionIndex,
              explanation,
              audience.targetCategory,
              audience.targetExamId,
              isSilent
            )
    );
  } else if (hasQuizCols) {
    stmts.push(
      db
        .prepare(
          "INSERT INTO polls (id, question, options_json, created_at, ends_at, active, created_by, is_quiz, correct_option_index, explanation) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        )
        .bind(id, question, JSON.stringify(options), now, endsAt, active, user.email, isQuiz ? 1 : 0, correctOptionIndex, explanation)
    );
  } else {
    stmts.push(
      db
        .prepare(
          "INSERT INTO polls (id, question, options_json, created_at, ends_at, active, created_by) VALUES (?, ?, ?, ?, ?, ?, ?)"
        )
        .bind(id, question, JSON.stringify(options), now, endsAt, active, user.email)
    );
  }

  if (hasRooms) {
    stmts.push(
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_created', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_poll_id = ? LIMIT 1"
        )
        .bind(
          JSON.stringify({
            mediaType: "poll",
            isSilent: Boolean(isSilent),
            targetCategory: audience.targetCategory,
            targetExamId: audience.targetExamId,
            bridgedFromPoll: id,
          }),
          now,
          id
        ),
      db.prepare("UPDATE eve_rooms SET updated_at = ? WHERE id = 'announcements'").bind(now)
    );
  }

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "POLL_CREATED",
    description: `Created ${isQuiz ? "quiz" : "poll"} '${question}'`,
    targetType: "poll",
    targetId: id,
    metadata: {
      question,
      isQuiz,
      hasCorrectOption: correctOptionIndex >= 0,
      targetCategory: audience.targetCategory,
      targetExamId: audience.targetExamId,
      isSilent: Boolean(isSilent),
    },
  });
  stmts.push(auditStmt);

  await db.batch(stmts);

  let createdRoomMsgId = 0;
  if (hasRooms) {
    const msgRow = await db
      .prepare("SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_poll_id = ? LIMIT 1")
      .bind(id)
      .first<{ id: number }>();
    createdRoomMsgId = Number(msgRow?.id || 0);
    if (active === 1 && !isSilent && createdRoomMsgId > 0) {
      const pushPromise = dispatchRoomMessagePush(c.env, {
        roomId: "announcements",
        roomTitle: senderName,
        msgId: createdRoomMsgId,
        previewText: question,
        mediaType: "poll",
        isSilent: false,
        targetCategory: audience.targetCategory,
        targetExamId: audience.targetExamId,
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
      roomMsgId: createdRoomMsgId,
      isQuiz,
      correctOptionIndex,
      explanation,
      targetCategory: audience.targetCategory,
      targetExamId: audience.targetExamId,
      isSilent: Boolean(isSilent),
    },
  }, 201);
});

// PUT /api/polls/:id/status - Toggle poll active status (Admin)
pollRoutes.put("/:id/status", requirePermission("moderate_feedback"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const body = await c.req.json().catch(() => ({}));
  if (typeof body?.active !== "boolean") {
    return c.json({ success: false, error: "active must be a boolean" }, 400);
  }
  const active = body.active ? 1 : 0;
  const closed = active === 0;
  const db = c.env.DB;
  const now = Date.now();
  const hasRooms = await hasAnnouncementsRoomTable(db);

  const stmts: D1PreparedStatement[] = [
    db.prepare("UPDATE polls SET active = ? WHERE id = ?").bind(active, id),
  ];
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "POLL_STATUS_UPDATED",
    description: `${active ? "Activated" : "Deactivated"} poll '${id}'`,
    targetType: "poll",
    targetId: id,
    metadata: { active: Boolean(active) },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  stmts.push(auditStmt);

  if (hasRooms) {
    stmts.push(
      db
        .prepare(
          `UPDATE eve_room_messages
           SET poll_json = json_set(poll_json, '$.closed', CASE WHEN ? = 1 THEN json('true') ELSE json('false') END),
               edited_at = ?
           WHERE room_id = 'announcements' AND legacy_poll_id = ? AND status != 'deleted'`
        )
        .bind(closed ? 1 : 0, now, id),
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_edited', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_poll_id = ? AND status = 'sent' LIMIT 1"
        )
        .bind(JSON.stringify({ editedAt: now, pollClosed: closed }), now, id)
    );
  }

  const results = await db.batch(stmts);
  if (results[0].meta.changes !== 1) {
    return c.json({ success: false, error: "Poll not found" }, 404);
  }
  return c.json({ success: true });
});

// DELETE /api/polls/:id - Delete poll & votes (Admin)
pollRoutes.delete("/:id", requirePermission("moderate_feedback"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id");
  const db = c.env.DB;
  const now = Date.now();
  const hasRooms = await hasAnnouncementsRoomTable(db);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "POLL_DELETED",
    description: `Deleted poll '${id}'`,
    targetType: "poll",
    targetId: id,
  });

  const stmts: D1PreparedStatement[] = [];
  if (hasRooms) {
    stmts.push(
      db
        .prepare(
          "DELETE FROM eve_room_poll_votes WHERE room_id = 'announcements' AND msg_id IN (SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_poll_id = ?)"
        )
        .bind(id),
      db
        .prepare(
          `UPDATE eve_rooms
           SET pinned_msg_id = 0, pinned_until = 0, updated_at = ?
           WHERE id = 'announcements' AND pinned_msg_id IN (SELECT id FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_poll_id = ?)`
        )
        .bind(now, id),
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) SELECT 'announcements', 'message_deleted', id, ?, ? FROM eve_room_messages WHERE room_id = 'announcements' AND legacy_poll_id = ? AND status = 'sent'"
        )
        .bind(JSON.stringify({ deletedAt: now }), now, id),
      db
        .prepare(
          "UPDATE eve_room_messages SET status = 'deleted', edited_at = ? WHERE room_id = 'announcements' AND legacy_poll_id = ? AND status != 'deleted'"
        )
        .bind(now, id)
    );
  }
  stmts.push(
    db.prepare("DELETE FROM poll_votes WHERE poll_id = ?").bind(id),
    db.prepare("DELETE FROM polls WHERE id = ?").bind(id),
    auditStmt
  );

  await db.batch(stmts);
  return c.json({ success: true });
});

// GET /api/polls/:id/vote - Get current user vote
pollRoutes.get("/:id/vote", async (c) => {
  const user = c.get("user");
  const pollId = c.req.param("id");
  const db = c.env.DB;

  const row = await db
    .prepare("SELECT option_index FROM poll_votes WHERE poll_id = ? AND user_id = ?")
    .bind(pollId, user.uid)
    .first<{ option_index: number }>();

  return c.json({ success: true, data: { optionIndex: row ? row.option_index : null } });
});

// POST /api/polls/:id/vote - Submit vote (1 vote per user)
pollRoutes.post("/:id/vote", async (c) => {
  const user = c.get("user");
  const pollId = c.req.param("id");
  const body = await c.req.json().catch(() => ({}));
  const optionIndex = body?.optionIndex;
  const db = c.env.DB;
  const now = Date.now();

  if (!Number.isSafeInteger(optionIndex) || optionIndex < 0) {
    return c.json({ success: false, error: "Valid optionIndex required" }, 400);
  }

  const poll = await db.prepare("SELECT * FROM polls WHERE id = ?").bind(pollId).first<PollRow>();
  if (!poll) {
    return c.json({ success: false, error: "Poll not found" }, 404);
  }
  const audienceCtx = await resolveStudentAudienceContext(db, user, user?.isAdmin === true, now);
  if (!isUserEligibleForAudience(poll, audienceCtx)) {
    return c.json({ success: false, error: "You do not have access to vote on this poll" }, 403);
  }
  if (!poll.active || (poll.ends_at > 0 && now > poll.ends_at)) {
    return c.json({ success: false, error: "This poll is closed or has expired." }, 400);
  }

  let options: unknown;
  try { options = JSON.parse(poll.options_json); } catch { options = null; }
  if (!Array.isArray(options) || options.length < 2 ||
      !options.every((o: unknown) => typeof o === "string" && o.trim().length > 0)) {
    return c.json({ success: false, error: "Poll options require administrator repair." }, 409);
  }
  if (optionIndex >= options.length) {
    return c.json({ success: false, error: "Option does not belong to this poll." }, 400);
  }

  const roomMsgId = Number(poll.room_msg_id || 0);
  const hasRooms = roomMsgId > 0 && await hasAnnouncementsRoomTable(db);
  if (hasRooms) {
    const batchRes = await db.batch([
      db
        .prepare(
          "INSERT OR IGNORE INTO poll_votes (poll_id, user_id, option_index, voted_at) " +
          "SELECT ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM polls WHERE id = ? AND active = 1 " +
          "AND (ends_at = 0 OR ends_at >= ?))"
        )
        .bind(pollId, user.uid, optionIndex, now, pollId, now),
      db
        .prepare(
          "INSERT INTO eve_room_events (room_id, event_type, msg_id, payload_json, created_at) " +
          "SELECT 'announcements', 'poll_voted', ?, ?, ? WHERE changes() = 1"
        )
        .bind(roomMsgId, JSON.stringify({ isQuiz: poll.is_quiz !== 0 }), now),
      db
        .prepare(
          "INSERT OR IGNORE INTO eve_room_poll_votes (room_id, msg_id, user_id, option_index, created_at) " +
          "SELECT 'announcements', ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM poll_votes WHERE poll_id = ? AND user_id = ?)"
        )
        .bind(roomMsgId, user.uid, optionIndex, now, pollId, user.uid),
    ]);
    if ((batchRes[0]?.meta?.changes ?? 0) !== 1) {
      return c.json({ success: false, error: "This poll is closed or you have already voted." }, 409);
    }
  } else {
    const inserted = await db.prepare(
      "INSERT OR IGNORE INTO poll_votes (poll_id, user_id, option_index, voted_at) " +
      "SELECT ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM polls WHERE id = ? AND active = 1 " +
      "AND (ends_at = 0 OR ends_at >= ?))"
    ).bind(pollId, user.uid, optionIndex, now, pollId, now).run();
    if (inserted.meta.changes !== 1) {
      return c.json({ success: false, error: "This poll is closed or you have already voted." }, 409);
    }
  }

  const isQuiz = poll.is_quiz === undefined || poll.is_quiz === null ? true : Boolean(poll.is_quiz);
  const rawCorrect = Number.isSafeInteger(Number(poll.correct_option_index))
    ? Number(poll.correct_option_index)
    : -1;
  const hasValidCorrect = isQuiz && rawCorrect >= 0 && rawCorrect < options.length;
  const correctOptionIndex = hasValidCorrect ? rawCorrect : null;
  const isCorrect = hasValidCorrect ? optionIndex === rawCorrect : null;
  const explanation = typeof poll.explanation === "string" ? poll.explanation : "";

  return c.json({
    success: true,
    data: {
      optionIndex,
      isQuiz,
      correctOptionIndex,
      isCorrect,
      explanation,
    },
  });
});

