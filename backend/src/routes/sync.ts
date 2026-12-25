// ============================================================================
// Unified Delta-Sync Endpoint (GET /api/sync)
// Single-roundtrip catalog + user attempt/session state with version fast-path.
// Strictly omits questions_json and answer keys to preserve answer secrecy.
// ============================================================================

import { Hono } from "hono";
import { getAdminPermissions } from "../auth";
import {
  AttemptAnswerRow,
  AttemptRow,
  AttemptSessionRow,
  AuthUser,
  EmojiPlacementPublic,
  Env,
  ExamRow,
  GeneratedTestRow,
} from "../types";
import { batchReadRows, getReadDb } from "../util/d1Session";
import { runSingleFlight } from "../util/performanceMetrics";
import { isMaintenanceWindowActive, normalizeAppConfigObject, readAppConfig, toPublicAppConfig } from "../util/appConfig";
import { isRoomPinActive, isUserEligibleForAudience, resolveStudentAudienceContext } from "../util/audience";
import { normalizeTestKind } from "../util/questionValidation";
import { fetchActiveBannersPayload } from "./banners";
import { fetchBookmarksPayload } from "./bookmarks";
import { fetchBroadcastsPayload } from "./broadcasts";
import { getActiveEmojiPlacements } from "./emoji";
import { canViewExamPrompts, loadExamGroupedCounts, mapExamRow } from "./exams";
import { loadExplanationEntitlementChecker } from "../services/attemptAuthorization";
import { filterVisibleExamsForStudents } from "../util/publishMode";
import { resolveTestAvatar } from "../util/avatarInheritance";
import { fetchPollsPayload } from "./polls";

export const syncRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

async function sha256Hex(input: string): Promise<string> {
  const bytes = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

async function computeSyncVersion(
  db: D1Database,
  userId: string,
  isStaff: boolean,
  canManageTests: boolean,
  includeAdminPrompts: boolean,
  canSendBroadcasts: boolean,
  appConfig: ReturnType<typeof normalizeAppConfigObject>
): Promise<string> {
  const now = Date.now();
  const testsWhere = canManageTests ? "" : "WHERE status IN ('live', 'published')";
  const notificationsSql = canSendBroadcasts
    ? `SELECT id, title, message, sent_at, type, COALESCE(target_category, 'All Users') AS target_category,
              COALESCE(target_exam_id, '') AS target_exam_id, COALESCE(is_silent, 0) AS isl,
              COALESCE(is_pinned, 0) AS ip, COALESCE(pinned_until, 0) AS pu, COALESCE(status, 'sent') AS st,
              COALESCE(scheduled_at, 0) AS sa, COALESCE(updated_at, 0) AS ua,
              COALESCE(image_url, '') AS iu, COALESCE(sticker_doc_id, '') AS sdi
       FROM notifications
       ORDER BY id ASC`
    : `SELECT id, title, message, sent_at, type, COALESCE(target_category, 'All Users') AS target_category,
              COALESCE(target_exam_id, '') AS target_exam_id, COALESCE(is_silent, 0) AS isl,
              COALESCE(is_pinned, 0) AS ip, COALESCE(pinned_until, 0) AS pu, COALESCE(status, 'sent') AS st,
              COALESCE(scheduled_at, 0) AS sa, COALESCE(updated_at, 0) AS ua,
              COALESCE(image_url, '') AS iu, COALESCE(sticker_doc_id, '') AS sdi
       FROM notifications
       WHERE (status IS NULL OR status = '' OR status = 'sent')
       ORDER BY id ASC`;

  const sharedRoleKey = canManageTests ? "mgr" : canSendBroadcasts ? "bc" : "stu";
  const [
    audienceCtx,
    sharedData,
    userData,
  ] = await Promise.all([
    resolveStudentAudienceContext(
      db,
      { uid: userId, email: "", displayName: "", isAdmin: canSendBroadcasts },
      canSendBroadcasts,
      now
    ),
    runSingleFlight(`sync-shared-ver:${sharedRoleKey}`, async () => {
      const [
        examsRows,
        testsRows,
        emojiRows,
        topicsRows,
        broadcastsRows,
        broadcastReactionsRows,
        pollsRows,
        roomPollsRows,
        pollVotesRows,
        roomPollVotesRows,
        bannersRows,
      ] = await batchReadRows<Record<string, unknown>>(db, [
        db.prepare(
          `SELECT id, exam_name, COALESCE(publish_mode, 'inherit') AS pm, test_number,
                  question_count, time_limit_minutes, COALESCE(negative_marking_text, '0') AS nm,
                  COALESCE(parent_exam_id, '') AS pid, COALESCE(display_order, 0) AS dord,
                  COALESCE(last_generation_time, 0) AS lgt,
                  COALESCE(avatar_url, image_url, '') AS av, COALESCE(avatar_emoji, '') AS aem,
                  COALESCE(avatar_color, -1) AS ac, COALESCE(ai_difficulty, 'mixed') AS aid,
                  COALESCE(custom_prompt_notes, '') AS cpn,
                  COALESCE(ai_language, '') AS ail, COALESCE(official_syllabus_url, '') AS osu,
                  COALESCE(syllabus_hash, '') AS sh,
                  COALESCE(deleted_at, 0) AS da,
                  COALESCE(access_rule, 'free') AS ar,
                  COALESCE(free_mock_limit, 0) AS fml,
                  COALESCE(target_exam_date, '') AS ted,
                  COALESCE(enable_full_tests, 1) AS eft,
                  COALESCE(enable_topic_tests, 1) AS ett,
                  COALESCE(enable_pyq_tests, 1) AS ept,
                  COALESCE(enable_leaderboard, 1) AS elb,
                  COALESCE(cutoff_mode, 'off') AS cm,
                  COALESCE(official_cutoff_year, 0) AS ocy,
                  COALESCE(marking_rules_json, '{}') AS mr,
                  COALESCE(sections_json, '[]') AS sec,
                  COALESCE(official_cutoffs_json, '{}') AS oc
           FROM exams
           ORDER BY id ASC`
        ),
        db.prepare(
          `SELECT id, exam_id, status, COALESCE(test_kind, 'full') AS tk,
                  COALESCE(topic_id, '') AS tid, COALESCE(review_status, '') AS rs,
                  generated_at, question_count, COALESCE(title, '') AS title,
                  COALESCE(available_from, 0) AS af, COALESCE(time_limit_minutes, 0) AS tlm,
                  COALESCE(avatar_url, '') AS av, COALESCE(avatar_emoji, '') AS aem,
                  COALESCE(avatar_color, -1) AS ac, COALESCE(difficulty, '') AS diff,
                  COALESCE(difficulty_mode, '') AS dm, COALESCE(validation_status, '') AS vs
           FROM generated_tests ${testsWhere}
           ORDER BY id ASC`
        ),
        db.prepare("SELECT id, slot_type, target_id, item_id, updated_at FROM emoji_placements ORDER BY id ASC"),
        db.prepare("SELECT id, exam_id, title FROM exam_topics ORDER BY id ASC"),
        db.prepare(notificationsSql),
        db.prepare(
          `SELECT broadcast_id, emoji, COUNT(*) AS cnt
           FROM broadcast_reactions
           GROUP BY broadcast_id, emoji
           ORDER BY broadcast_id ASC, emoji ASC`
        ),
        db.prepare(
          `SELECT id, question, options_json, created_at, ends_at, active, COALESCE(is_quiz, 1) AS iq,
                  COALESCE(target_category, 'All Users') AS target_category, COALESCE(target_exam_id, '') AS target_exam_id
           FROM polls
           ORDER BY id ASC`
        ),
        db.prepare(
          `SELECT id, poll_json, edited_at, created_at,
                  COALESCE(target_category, 'All Users') AS target_category, COALESCE(target_exam_id, '') AS target_exam_id
           FROM eve_room_messages
           WHERE room_id = 'announcements' AND media_type = 'poll' AND status = 'sent' AND thread_top_msg_id = 0
           ORDER BY id ASC`
        ),
        db.prepare(
          `SELECT poll_id, option_index, COUNT(*) AS cnt
           FROM poll_votes
           GROUP BY poll_id, option_index
           ORDER BY poll_id ASC, option_index ASC`
        ),
        db.prepare(
          `SELECT msg_id, option_index, COUNT(*) AS cnt
           FROM eve_room_poll_votes
           WHERE room_id = 'announcements'
           GROUP BY msg_id, option_index
           ORDER BY msg_id ASC, option_index ASC`
        ),
        db.prepare(
          `SELECT id, image_url, COALESCE(storage_path, '') AS sp, COALESCE(media_type, 'image') AS mt,
                  order_index, active, COALESCE(link_url, '') AS lu, COALESCE(link_label, '') AS ll,
                  COALESCE(placement, 'home') AS pl, COALESCE(content_kind, 'media') AS ck,
                  COALESCE(status, 'active') AS st, COALESCE(cap_version, 1) AS cv,
                  COALESCE(starts_at, 0) AS sa, COALESCE(ends_at, 0) AS ea,
                  COALESCE(updated_at, 0) AS ua, COALESCE(size_preset, '') AS sz,
                  COALESCE(custom_height_dp, 0) AS ch, COALESCE(link_display_mode, 'hidden') AS dm,
                  COALESCE(action_type, 'none') AS at, COALESCE(action_target, '') AS atg,
                  COALESCE(target_exam_id, '') AS tei, COALESCE(target_tier, 'all') AS tt
           FROM home_banners
           WHERE active = 1 AND deleted_at IS NULL
           ORDER BY order_index ASC, id ASC`
        ),
      ]);
      return {
        examsRows,
        testsRows,
        emojiRows,
        topicsRows,
        broadcastsRows,
        broadcastReactionsRows,
        pollsRows,
        roomPollsRows,
        pollVotesRows,
        roomPollVotesRows,
        bannersRows,
      };
    }, db),
    batchReadRows<Record<string, unknown>>(db, [
      db.prepare("SELECT exam_id, COALESCE(pinned_at, 0) AS pa FROM pinned_exams WHERE user_id = ? ORDER BY exam_id ASC").bind(userId),
      db.prepare("SELECT id, exam_id, timestamp, score, COALESCE(counted, 1) AS c FROM attempts WHERE user_id = ? ORDER BY id ASC").bind(userId),
      db.prepare(
        `SELECT exam_key, COALESCE(status, 'RUNNING') AS st, started_at,
                COALESCE(last_resumed_at, 0) AS lra,
                COALESCE(accumulated_active_seconds, 0) AS aas
         FROM attempt_sessions
         WHERE user_id = ? AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
         ORDER BY exam_key ASC`
      ).bind(userId),
      db.prepare("SELECT broadcast_id, emoji FROM broadcast_reactions WHERE user_id = ? ORDER BY broadcast_id ASC").bind(userId),
      db.prepare("SELECT poll_id, option_index FROM poll_votes WHERE user_id = ? ORDER BY poll_id ASC").bind(userId),
      db.prepare("SELECT msg_id, option_index FROM eve_room_poll_votes WHERE room_id = 'announcements' AND user_id = ? ORDER BY msg_id ASC").bind(userId),
      db.prepare(
        `SELECT id, question_id, exam_id, bookmarked_at, COALESCE(personal_note, '') AS pn, COALESCE(note_updated_at, 0) AS nua
         FROM bookmarks
         WHERE user_id = ?
         ORDER BY id ASC`
      ).bind(userId),
      db.prepare(
        `SELECT id, is_read, created_at
         FROM student_notifications
         WHERE user_id = ?
         ORDER BY created_at DESC
         LIMIT 30`
      ).bind(userId),
    ]),
  ]);

  const examsRes = { results: sharedData.examsRows };
  const testsRes = { results: sharedData.testsRows };
  const emojiRes = { results: sharedData.emojiRows };
  const topicsRes = { results: sharedData.topicsRows };
  const broadcastsRes = { results: sharedData.broadcastsRows };
  const broadcastReactionsRes = { results: sharedData.broadcastReactionsRows };
  const pollsRes = { results: sharedData.pollsRows };
  const roomPollsRes = { results: sharedData.roomPollsRows };
  const pollVotesRes = { results: sharedData.pollVotesRows };
  const roomPollVotesRes = { results: sharedData.roomPollVotesRows };
  const bannersRes = { results: sharedData.bannersRows };

  const pinsRes = { results: userData[0] };
  const attemptsRes = { results: userData[1] };
  const sessionsRes = { results: userData[2] };
  const myBroadcastReactionsRes = { results: userData[3] };
  const myPollVotesRes = { results: userData[4] };
  const myRoomPollVotesRes = { results: userData[5] };
  const bookmarksRes = { results: userData[6] };
  const studentNotifsRes = { results: userData[7] };

  const publicCfg = toPublicAppConfig(appConfig);
  const { server_time: _st1, serverTime: _st2, ...stablePublicCfg } = publicCfg;

  const eligibleBroadcasts = (broadcastsRes.results || [])
    .filter((r) => isUserEligibleForAudience(r as any, audienceCtx))
    .map((r) => ({
      ...r,
      ip: r.ip && isRoomPinActive(1, Number((r as any).pu || 0), now) ? 1 : 0,
    }));
  const eligiblePolls = (pollsRes.results || []).filter((r) => isUserEligibleForAudience(r as any, audienceCtx));
  const eligibleRoomPolls = (roomPollsRes.results || []).filter((r) => isUserEligibleForAudience(r as any, audienceCtx));

  const fingerprint = JSON.stringify({
    role: canManageTests ? "mgr" : includeAdminPrompts ? "adm" : isStaff ? "stf" : "stu",
    e: examsRes.results || [],
    t: testsRes.results || [],
    p: pinsRes.results || [],
    a: attemptsRes.results || [],
    s: sessionsRes.results || [],
    em: emojiRes.results || [],
    tp: topicsRes.results || [],
    bc: eligibleBroadcasts,
    br: broadcastReactionsRes.results || [],
    bmr: myBroadcastReactionsRes.results || [],
    pl: eligiblePolls,
    rpl: eligibleRoomPolls,
    pvc: pollVotesRes.results || [],
    rpvc: roomPollVotesRes.results || [],
    pvm: myPollVotesRes.results || [],
    rpvm: myRoomPollVotesRes.results || [],
    bn: bannersRes.results || [],
    bk: bookmarksRes.results || [],
    sn: studentNotifsRes.results || [],
    ac: {
      updatedAt: appConfig.updatedAt,
      maint: isMaintenanceWindowActive(appConfig) ? 1 : 0,
      cfg: stablePublicCfg,
    },
  });

  const hash = await sha256Hex(fingerprint);
  return `v2:${hash.slice(0, 32)}`;
}

// GET /api/sync?sinceVersion=...
syncRoutes.get("/", async (c) => {
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const sinceVersion = String(c.req.query("sinceVersion") || "").trim();

  const [includeAdminPrompts, adminPerms, appConfig] = await Promise.all([
    canViewExamPrompts(db, user, c.env),
    user.isAdmin && user.email
      ? getAdminPermissions(db, user.email, c.env).catch(() => null)
      : Promise.resolve(null),
    readAppConfig(db).catch(() => normalizeAppConfigObject({})),
  ]);
  const isStaff = Boolean(user?.isAdmin);
  const canManageTests = Boolean(
    isStaff && adminPerms?.rights.includes("manage_generated_tests")
  );
  const canSendBroadcasts = Boolean(
    isStaff && adminPerms?.rights.includes("send_broadcasts")
  );

  const version = await computeSyncVersion(
    db,
    user.uid,
    isStaff,
    canManageTests,
    includeAdminPrompts,
    canSendBroadcasts,
    appConfig
  );
  if (sinceVersion && sinceVersion === version) {
    return c.json({
      success: true,
      unchanged: true,
      version,
    });
  }

  const testsWhere = canManageTests ? "" : "WHERE status IN ('live', 'published')";

  const [
    examsResult,
    placementsResult,
    bankCountsResult,
    topicCountsResult,
    testsResult,
    topicsResult,
    pinsResult,
    attemptsResult,
    answersResult,
    sessionsResult,
    polls,
    banners,
    allBanners,
    bookmarks,
    studentNotificationsRes,
  ] = await Promise.all([
    db.prepare("SELECT * FROM exams ORDER BY display_order ASC, exam_name ASC").all<ExamRow>(),
    getActiveEmojiPlacements(db, c.env).catch(() => ({
      examPlacements: new Map<string, EmojiPlacementPublic>(),
      broadcastPlacements: new Map<string, EmojiPlacementPublic>(),
      categoryPlacements: {} as Record<string, EmojiPlacementPublic>,
    })),
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM questions GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .catch(() => ({ results: [] as Array<{ exam_id: string; cnt: number }> })),
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM exam_topics GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .catch(() => ({ results: [] as Array<{ exam_id: string; cnt: number }> })),
    // Strictly select metadata columns only — NEVER select questions_json.
    db
      .prepare(
        `SELECT id, exam_id, exam_name, test_number, title, generated_at, status,
                question_count, available_from, avatar_url, avatar_emoji, avatar_color,
                test_kind, topic_id, cycle_tag, review_status, review_note, time_limit_minutes,
                difficulty, difficulty_mode, generation_run_id, prompt_fingerprint,
                validation_status, validation_report_json
         FROM generated_tests ${testsWhere}
         ORDER BY generated_at ASC`
      )
      .all<Omit<GeneratedTestRow, "questions_json">>(),
    db
      .prepare("SELECT id, title FROM exam_topics")
      .all<{ id: string; title: string }>()
      .catch(() => ({ results: [] as Array<{ id: string; title: string }> })),
    db
      .prepare("SELECT exam_id FROM pinned_exams WHERE user_id = ?")
      .bind(user.uid)
      .all<{ exam_id: string }>(),
    db
      .prepare("SELECT * FROM attempts WHERE user_id = ? ORDER BY timestamp DESC")
      .bind(user.uid)
      .all<AttemptRow>(),
    db
      .prepare(
        `SELECT aa.*
         FROM attempt_answers aa
         JOIN attempts a ON a.id = aa.attempt_id
         WHERE a.user_id = ?
         ORDER BY aa.question_number ASC`
      )
      .bind(user.uid)
      .all<AttemptAnswerRow>(),
    // Strictly select session metadata only — NEVER select attempt_sessions.questions_json.
    db
      .prepare(
        `SELECT exam_key, started_at, time_limit_seconds, accumulated_active_seconds,
                status, last_resumed_at, session_instance_id
         FROM attempt_sessions
         WHERE user_id = ?
           AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
         ORDER BY COALESCE(NULLIF(last_resumed_at, 0), started_at) DESC`
      )
      .bind(user.uid)
      .all<AttemptSessionRow>(),
    fetchPollsPayload(db, user).catch(() => []),
    fetchActiveBannersPayload(db, { legacyHomeMediaOnly: true }).catch(() => []),
    (async () => {
      const ent = await db
        .prepare(
          `SELECT 1 AS ok FROM premium_entitlements
           WHERE user_id = ? AND status = 'ACTIVE' AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ?)
           LIMIT 1`
        )
        .bind(user.uid, Date.now())
        .first<{ ok: number }>()
        .catch(() => null);
      const tier: "free" | "premium" = ent?.ok === 1 ? "premium" : "free";
      return fetchActiveBannersPayload(db, { placement: "all", tier });
    })().catch(() => []),
    fetchBookmarksPayload(db, user.uid, { isAdmin: isStaff }).catch(() => []),
    db
      .prepare(
        `SELECT id, title, message, type, batch_id, is_read, read_at, created_at
         FROM student_notifications
         WHERE user_id = ?
         ORDER BY created_at DESC
         LIMIT 30`
      )
      .bind(user.uid)
      .all<any>()
      .catch(() => ({ results: [] as any[] })),
  ]);

  const broadcasts = await fetchBroadcastsPayload(db, c.env, user, {
    limit: 100,
    preloadedPlacements: placementsResult.broadcastPlacements,
  }).catch(() => []);

  const bankCountMap = new Map<string, number>();
  for (const qRow of bankCountsResult.results || []) {
    if (qRow?.exam_id) bankCountMap.set(qRow.exam_id, Number(qRow.cnt || 0));
  }
  const topicCountMap = new Map<string, number>();
  const topicTitleMap = new Map<string, string>();
  for (const tRow of topicCountsResult.results || []) {
    if (tRow?.exam_id) topicCountMap.set(tRow.exam_id, Number(tRow.cnt || 0));
  }
  for (const tr of topicsResult.results || []) {
    if (tr?.id) topicTitleMap.set(tr.id, String(tr.title || ""));
  }

  const rawExamRows = (examsResult.results || []).filter((r) => Number(r.deleted_at || 0) === 0);
  const visibleExamRows = isStaff ? rawExamRows : filterVisibleExamsForStudents(rawExamRows);
  const visibleExamIds = new Set(visibleExamRows.map((e) => e.id));
  const examById = new Map(rawExamRows.map((e) => [e.id, e]));
  const groupedCounts = await loadExamGroupedCounts(db, rawExamRows);
  const exams = visibleExamRows.map((r) =>
    mapExamRow(
      r,
      placementsResult.examPlacements.get(r.id),
      groupedCounts.get(r.id) ?? {
        liveTestCount: 0,
        totalTestCount: 0,
        subExamCount: 0,
        questionBankCount: bankCountMap.get(r.id) ?? 0,
        topicCount: topicCountMap.get(r.id) ?? 0,
      },
      undefined,
      includeAdminPrompts
    )
  );

  const rawTestRows = testsResult.results || [];
  const visibleTestRows = isStaff
    ? rawTestRows
    : rawTestRows.filter((t) => {
        if (!visibleExamIds.has(t.exam_id)) return false;
        const parentExam = examById.get(t.exam_id);
        if (!parentExam) return false;
        const tk = normalizeTestKind(t.test_kind, t.topic_id);
        if (tk === "pyq") return parentExam.enable_pyq_tests === undefined || Boolean(parentExam.enable_pyq_tests);
        if (tk === "topic") return parentExam.enable_topic_tests === undefined || Boolean(parentExam.enable_topic_tests);
        return parentExam.enable_full_tests === undefined || Boolean(parentExam.enable_full_tests);
      });
  const examAvatarLookup = new Map(
    rawExamRows.map((e) => [
      e.id,
      {
        id: e.id,
        parent_exam_id: e.parent_exam_id,
        image_url: e.image_url,
        avatar_url: e.avatar_url,
        avatar_emoji: e.avatar_emoji,
        avatar_color: e.avatar_color,
      },
    ])
  );
  const tests = visibleTestRows.map((r) => {
    const topicId = String(r.topic_id || "").trim();
    const testKind = normalizeTestKind(r.test_kind, topicId);
    const resolvedAvatar = resolveTestAvatar(r, examAvatarLookup);
    return {
      validationError: "",
      id: r.id,
      examId: r.exam_id,
      examName: r.exam_name,
      testNumber: r.test_number,
      title: r.title,
      generatedAt: r.generated_at,
      status: r.status,
      questionCount: Number(r.question_count || 0),
      availableFrom: r.available_from || 0,
      avatarUrl: resolvedAvatar.avatarUrl,
      avatarEmoji: resolvedAvatar.avatarEmoji,
      avatarColor: resolvedAvatar.avatarColor,
      hasCustomAvatar: resolvedAvatar.hasCustomAvatar,
      avatarSource: resolvedAvatar.avatarSource,
      difficulty: String(r.difficulty || "").trim(),
      difficultyMode: String(r.difficulty_mode || "").trim(),
      generationRunId: String(r.generation_run_id || "").trim(),
      promptFingerprint: String(r.prompt_fingerprint || "").trim(),
      validationStatus: String(r.validation_status || "").trim(),
      validationReportJson: String(r.validation_report_json || "").trim(),
      testKind,
      topicId,
      topicTitle: topicId ? topicTitleMap.get(topicId) || "" : "",
      cycleTag: String(r.cycle_tag || ""),
      reviewStatus: String(r.review_status || ""),
      reviewNote: String(r.review_note || ""),
      timeLimitMinutes: Number(r.time_limit_minutes || 0),
      questions: [],
    };
  });

  const pinnedExamIds = (pinsResult.results || []).map((r) => r.exam_id);

  const attemptExamIds = Array.from(
    new Set((attemptsResult.results || []).map((a) => String(a.exam_id || "").trim()).filter(Boolean))
  );
  const expChecker = await loadExplanationEntitlementChecker(db, user.uid, {
    isAdmin: isStaff,
    examIds: attemptExamIds,
  });
  const attemptLockedMap = new Map<string, boolean>();
  for (const a of attemptsResult.results || []) {
    attemptLockedMap.set(a.id, expChecker.lockEnabled && expChecker.isLockedForExam(String(a.exam_id || "")));
  }

  const answersByAttempt = new Map<string, any[]>();
  for (const ans of answersResult.results || []) {
    let list = answersByAttempt.get(ans.attempt_id);
    if (!list) {
      list = [];
      answersByAttempt.set(ans.attempt_id, list);
    }
    const hideExp = attemptLockedMap.get(ans.attempt_id) === true;
    list.push({
      questionId: ans.question_id || "",
      number: ans.question_number || 0,
      questionText: ans.question_text || "",
      selected: ans.selected || "",
      selectedText: ans.selected_text || "",
      correct: ans.correct || "",
      correctText: ans.correct_text || "",
      explanation: hideExp ? "" : ans.explanation || "",
      isBookmarked: Boolean(ans.is_bookmarked),
      topic: ans.topic || "",
      questionTextHi: ans.question_text_hi || "",
      selectedTextHi: ans.selected_text_hi || "",
      correctTextHi: ans.correct_text_hi || "",
      explanationHi: hideExp ? "" : ans.explanation_hi || "",
      timeTakenSeconds: ans.time_taken_seconds || 0,
      optionA: "",
      optionB: "",
      optionC: "",
      optionD: "",
      optionAHi: "",
      optionBHi: "",
      optionCHi: "",
      optionDHi: "",
    });
  }

  const attempts = (attemptsResult.results || []).map((a) => {
    let markingRulesSnapshot: Record<string, unknown> | null = null;
    if (a.marking_rules_snapshot_json) {
      try {
        const parsed = JSON.parse(String(a.marking_rules_snapshot_json));
        if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
          markingRulesSnapshot = parsed;
        }
      } catch {}
    }
    const explanationsLocked = attemptLockedMap.get(a.id) === true;
    return {
      id: a.id,
      userId: a.user_id,
      displayName: a.display_name,
      examId: a.exam_id,
      examName: a.exam_name,
      category: a.category,
      score: a.score,
      total: a.total,
      correct: a.correct,
      wrong: a.wrong,
      unattempted: a.unattempted,
      blankPenaltyTotal: Number(a.blank_penalty_total || 0),
      unmarkedCount: Number(a.unmarked_count || 0),
      disqualifiedBlankRule: Boolean(a.disqualified_blank_rule),
      ...(markingRulesSnapshot ? { markingRulesSnapshot } : {}),
      timestamp: a.timestamp,
      timeTakenSeconds: a.time_taken_seconds || 0,
      counted: a.counted !== undefined ? a.counted : 1,
      explanationsLocked,
      answers: answersByAttempt.get(a.id) || [],
    };
  });

  const sessions = (sessionsResult.results || []).map((row) => {
    const startedAt = Number(row.started_at || 0);
    const lastResumedAt = Number(row.last_resumed_at || 0);
    const rawStatus = String(row.status || "RUNNING").trim().toUpperCase();
    const status = rawStatus === "PAUSED" ? "PAUSED" : "RUNNING";
    return {
      examId: row.exam_key,
      status,
      startedAt,
      timeLimitSeconds: Number(row.time_limit_seconds || 0),
      accumulatedActiveSeconds: Number(row.accumulated_active_seconds || 0),
      lastResumedAt,
      updatedAt: Math.max(startedAt, lastResumedAt),
      clientAttemptId: row.session_instance_id || "",
    };
  });

  const studentNotifications = (studentNotificationsRes?.results || []).map((r: any) => ({
    id: r.id,
    title: r.title || "",
    message: r.message || "",
    type: r.type || "system",
    batchId: r.batch_id || null,
    isRead: Boolean(r.is_read),
    readAt: r.read_at || null,
    createdAt: Number(r.created_at || 0),
  }));
  const unreadNotificationCount = studentNotifications.filter((n: any) => !n.isRead).length;

  return c.json({
    success: true,
    unchanged: false,
    version,
    serverNow: Date.now(),
    exams,
    tests,
    pinnedExamIds,
    attempts,
    sessions,
    broadcasts,
    polls,
    banners,
    allBanners,
    bookmarks,
    studentNotifications,
    unreadNotificationCount,
    appConfig: toPublicAppConfig(appConfig),
  });
});
