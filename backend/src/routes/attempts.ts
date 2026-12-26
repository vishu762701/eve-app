// ============================================================================
// Attempt Submission, Results History, Mistakes, Streak, and Anti-Cheat Locking
// ============================================================================

import { parseAndValidateQuestions, normalizeTestKind, EXAM_MIN_QUESTIONS, EXAM_MAX_QUESTIONS } from "../util/questionValidation";
import { Hono } from "hono";

// Safe ceiling below Cloudflare D1's 2 MB max string/BLOB/row limit.
export const MAX_D1_BOUND_UTF8_BYTES = 1_800_000;
const utf8Encoder = new TextEncoder();
export function utf8ByteLength(value: string): number {
  return utf8Encoder.encode(value).byteLength;
}
import { AttemptAnswerRow, AttemptRow, AttemptSessionRow, AuthUser, Env, ExamRow, GeneratedTestRow, QuestionRow } from "../types";
import { hideAnswers } from "../util/clientProtocol";
import { getReadDb } from "../util/d1Session";
import { purgeEdgeCache } from "../util/edgeCache";
import { runSingleFlight } from "../util/performanceMetrics";
import { isExamRowVisibleToStudents } from "../util/publishMode";
import { getCachedTableColumns as getTableColumns } from "../util/avatarMedia";
import {
  AccessRule,
  CanonicalMarkingRules,
  evaluateAttemptRational,
  extractQuestionsListFromJson,
  parseRationalInput,
  resolveCanonicalMarkingRules,
  resolveEffectiveMarkingRulesWithStatus,
  resolveEffectiveTestDuration,
} from "../util/examScoring";
import { getPremiumAccess } from "../services/premiumAccess";
import {
  buildPremiumRequiredPayload,
  DEFAULT_PREMIUM_GATES,
  getPremiumGates,
  PremiumGateFeature,
  PremiumGatesView,
  PremiumRequiredPayload,
} from "../services/premiumGates";
import {
  hasAuthorizedBookmarkRevisionAccess,
  isActiveSessionStatus,
  loadExplanationEntitlementChecker,
  parseEveClientVersion,
  resolveSessionInstanceBinding,
  stripLockedExplanationFields,
  stripPreSubmitQuestionAnswers,
} from "../services/attemptAuthorization";

export const attemptRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

function isTutorAssistedRow(row: unknown): boolean {
  return Number((row as { tutor_assisted?: number | boolean } | null)?.tutor_assisted || 0) === 1;
}

function computeActiveElapsedSeconds(
  session: Pick<AttemptSessionRow, "accumulated_active_seconds" | "status" | "last_resumed_at" | "started_at">,
  now: number
): number {
  let activeElapsedSeconds = session.accumulated_active_seconds || 0;
  const lastResumedAt = session.last_resumed_at || 0;
  if (session.status === "RUNNING" && lastResumedAt > 0) {
    activeElapsedSeconds += Math.max(0, Math.floor((now - lastResumedAt) / 1000));
  } else if (!lastResumedAt && session.started_at > 0 && !session.accumulated_active_seconds) {
    activeElapsedSeconds = Math.max(0, Math.floor((now - session.started_at) / 1000));
  }
  return activeElapsedSeconds;
}

function safeJsonParseObject(raw: unknown): Record<string, unknown> | null {
  if (!raw) return null;
  try {
    const parsed = JSON.parse(String(raw));
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

function resolveExamAccessRule(row: Partial<ExamRow> | null | undefined): AccessRule {
  const raw = String(row?.access_rule || "free").trim().toLowerCase();
  if (raw === "premium" || raw === "first_n_free") return raw;
  return "free";
}

export const ATTEMPT_KEY_SEP = "__";

export function parseAttemptKey(key: string): { sourceExamId: string; generatedTestId: string | null } {
  const trimmed = (key || "").trim();
  if (trimmed.includes(ATTEMPT_KEY_SEP)) {
    const parts = trimmed.split(ATTEMPT_KEY_SEP);
    const sourceExamId = parts[0] || trimmed;
    const generatedTestId = parts.slice(1).join(ATTEMPT_KEY_SEP).trim();
    return { sourceExamId, generatedTestId: generatedTestId || null };
  }
  return { sourceExamId: trimmed, generatedTestId: null };
}

export function canonicalGeneratedQuestionId(testId: string, index: number): string {
  return `${testId.trim()}_${index}`;
}

export function parseGeneratedQuestionId(questionId: string): { testId: string; index: number } | null {
  const trimmed = (questionId || "").trim();
  const lastUnderscore = trimmed.lastIndexOf("_");
  if (lastUnderscore <= 0) return null;
  const testId = trimmed.substring(0, lastUnderscore);
  const idxStr = trimmed.substring(lastUnderscore + 1);
  const index = parseInt(idxStr, 10);
  if (!/^\d+$/.test(idxStr) || !Number.isSafeInteger(index) || index < 0) return null;
  return { testId, index };
}

const VALID_CORRECT_OPTIONS = new Set(["A", "B", "C", "D"]);
const VALID_OMR_OPTIONS = new Set(["A", "B", "C", "D", "E"]);

interface AttemptAllowanceState {
  isPremium: boolean;
  resetAfter: number;
  completedSinceReset: number;
  baseFreeAttemptLimit: number;
  bonusRemaining: number;
  nextBonusId: string | null;
  allowed: boolean;
  remainingBeforeSubmit: number;
  denyStatus?: 403 | 409;
  denyCode?: string;
  denyError?: string;
  denyFeature?: PremiumGateFeature;
  denyPayload?: PremiumRequiredPayload;
  gates?: PremiumGatesView;
}

async function evaluateStudentAttemptAllowance(
  db: D1Database,
  uid: string,
  examId: string,
  bypassLimits: boolean,
  accessRule: AccessRule = "free",
  freeMockLimit: number = 0,
  sourceExamId: string = examId,
  testKind: string = "full",
  allowActiveSession: boolean = false
): Promise<AttemptAllowanceState> {
  if (bypassLimits) {
    return {
      isPremium: true,
      resetAfter: 0,
      completedSinceReset: 0,
      baseFreeAttemptLimit: DEFAULT_PREMIUM_GATES.freeAttemptsPerTest,
      bonusRemaining: 0,
      nextBonusId: null,
      allowed: true,
      remainingBeforeSubmit: Number.MAX_SAFE_INTEGER,
    };
  }
  const [gates, premiumAccess] = await Promise.all([
    getPremiumGates(db),
    getPremiumAccess(db, uid, sourceExamId, "attempt"),
  ]);
  const baseFreeAttemptLimit = gates.freeAttemptsPerTest;
  const isPremium = premiumAccess.hasAccess;
  if (isPremium) {
    return {
      isPremium: true,
      resetAfter: 0,
      completedSinceReset: 0,
      baseFreeAttemptLimit,
      bonusRemaining: 0,
      nextBonusId: null,
      allowed: true,
      remainingBeforeSubmit: Number.MAX_SAFE_INTEGER,
      gates,
    };
  }

  let resetAfter = 0;
  try {
    const resetRow = await db
      .prepare(
        "SELECT MAX(reset_at) AS last_reset FROM attempt_lock_resets WHERE user_id = ? AND (exam_id = ? OR exam_id = '')"
      )
      .bind(uid, examId)
      .first<{ last_reset: number | null }>();
    resetAfter = Number(resetRow?.last_reset || 0);
  } catch {
    resetAfter = 0;
  }

  const countRow =
    resetAfter > 0
      ? await db
          .prepare(
            "SELECT COUNT(*) AS count FROM attempts WHERE user_id = ? AND exam_id = ? AND timestamp > ? AND tutor_assisted = 0"
          )
          .bind(uid, examId, resetAfter)
          .first<{ count: number }>()
      : await db
          .prepare(
            "SELECT COUNT(*) AS count FROM attempts WHERE user_id = ? AND exam_id = ? AND tutor_assisted = 0"
          )
          .bind(uid, examId)
          .first<{ count: number }>();
  const completedSinceReset = Number(countRow?.count || 0);

  let bonusRemaining = 0;
  let nextBonusId: string | null = null;
  try {
    const bonusRes = await db
      .prepare(
        `SELECT id, delta, consumed_count, created_at
         FROM user_bonus_attempts
         WHERE user_id = ?
           AND (exam_id = ? OR exam_id = '')
           AND reversed_at IS NULL
           AND delta > consumed_count
           AND (? = 0 OR created_at >= ?)
         ORDER BY CASE WHEN exam_id = ? THEN 0 ELSE 1 END ASC, created_at ASC`
      )
      .bind(uid, examId, resetAfter, resetAfter, examId)
      .all<{ id: string; delta: number; consumed_count: number }>();
    for (const row of bonusRes.results || []) {
      const rem = Math.max(0, Number(row.delta || 0) - Number(row.consumed_count || 0));
      if (rem > 0) {
        if (!nextBonusId) nextBonusId = row.id;
        bonusRemaining += rem;
      }
    }
  } catch {
    bonusRemaining = 0;
    nextBonusId = null;
  }

  // Precedence step 4: Explicit exam-level access_rule / free_mock_limit
  if (!allowActiveSession && accessRule === "premium" && bonusRemaining <= 0) {
    const denyPayload = await buildPremiumRequiredPayload(db, {
      feature: "exam",
      examId: sourceExamId,
      error: "This exam requires EVE Premium.",
    });
    return {
      isPremium: false,
      resetAfter,
      completedSinceReset,
      baseFreeAttemptLimit,
      bonusRemaining,
      nextBonusId,
      allowed: false,
      remainingBeforeSubmit: 0,
      denyStatus: 403,
      denyCode: "PREMIUM_REQUIRED",
      denyError: denyPayload.error,
      denyFeature: "exam",
      denyPayload,
    };
  }

  if (accessRule === "first_n_free") {
    const limit = Math.max(0, freeMockLimit);
    const { results: unlockedRows } = await db
      .prepare(
        `SELECT DISTINCT exam_id FROM attempts
         WHERE user_id = ? AND (exam_id = ? OR substr(exam_id, 1, length(?) + 2) = ? || '__')`
      )
      .bind(uid, sourceExamId, sourceExamId, sourceExamId)
      .all<{ exam_id: string }>();
    const unlockedTests = new Set((unlockedRows || []).map((r) => String(r.exam_id || "")));
    const alreadyUnlockedThisTest = unlockedTests.has(examId);
    if (!allowActiveSession && !alreadyUnlockedThisTest && unlockedTests.size >= limit && bonusRemaining <= 0) {
      const denyPayload = await buildPremiumRequiredPayload(db, {
        feature: "free_mock_limit",
        examId: sourceExamId,
        error: `Free limit reached (${limit} free mock${limit === 1 ? "" : "s"} used). Upgrade to Premium to unlock all tests.`,
      });
      return {
        isPremium: false,
        resetAfter,
        completedSinceReset,
        baseFreeAttemptLimit,
        bonusRemaining,
        nextBonusId,
        allowed: false,
        remainingBeforeSubmit: 0,
        denyStatus: 403,
        denyCode: "PREMIUM_REQUIRED",
        denyError: denyPayload.error,
        denyFeature: "free_mock_limit",
        denyPayload,
      };
    }
  }

  // Precedence step 6: Global premium_gates (topic / pyq / free_attempts_per_test)
  const normalizedKind = String(testKind || "full").trim().toLowerCase();
  if (!allowActiveSession && normalizedKind === "topic" && gates.lockTopicTests && bonusRemaining <= 0) {
    const denyPayload = await buildPremiumRequiredPayload(db, {
      feature: "topic_tests",
      examId: sourceExamId,
      error: "Topic tests require EVE Premium.",
    });
    return {
      isPremium: false,
      resetAfter,
      completedSinceReset,
      baseFreeAttemptLimit,
      bonusRemaining,
      nextBonusId,
      allowed: false,
      remainingBeforeSubmit: 0,
      denyStatus: 403,
      denyCode: "PREMIUM_REQUIRED",
      denyError: denyPayload.error,
      denyFeature: "topic_tests",
      denyPayload,
    };
  }
  if (!allowActiveSession && normalizedKind === "pyq" && gates.lockPyqTests && bonusRemaining <= 0) {
    const denyPayload = await buildPremiumRequiredPayload(db, {
      feature: "pyq_tests",
      examId: sourceExamId,
      error: "PYQ tests require EVE Premium.",
    });
    return {
      isPremium: false,
      resetAfter,
      completedSinceReset,
      baseFreeAttemptLimit,
      bonusRemaining,
      nextBonusId,
      allowed: false,
      remainingBeforeSubmit: 0,
      denyStatus: 403,
      denyCode: "PREMIUM_REQUIRED",
      denyError: denyPayload.error,
      denyFeature: "pyq_tests",
      denyPayload,
    };
  }

  const baseRemaining = Math.max(0, baseFreeAttemptLimit - completedSinceReset);
  const remainingBeforeSubmit = baseRemaining + bonusRemaining;
  if (!allowActiveSession && remainingBeforeSubmit <= 0 && baseFreeAttemptLimit === 0) {
    const denyPayload = await buildPremiumRequiredPayload(db, {
      feature: "exam",
      examId: sourceExamId,
      error: "Starting this test requires EVE Premium.",
    });
    return {
      isPremium: false,
      resetAfter,
      completedSinceReset,
      baseFreeAttemptLimit,
      bonusRemaining,
      nextBonusId,
      allowed: false,
      remainingBeforeSubmit: 0,
      denyStatus: 403,
      denyCode: "PREMIUM_REQUIRED",
      denyError: denyPayload.error,
      denyFeature: "exam",
      denyPayload,
    };
  }

  return {
    isPremium: false,
    resetAfter,
    completedSinceReset,
    baseFreeAttemptLimit,
    bonusRemaining,
    nextBonusId,
    allowed: allowActiveSession ? true : remainingBeforeSubmit > 0,
    remainingBeforeSubmit,
    gates,
  };
}

function questionOptionText(q: any, letter: string): string {
  switch (letter) {
    case "A": return q.option_a || q.optionA || "";
    case "B": return q.option_b || q.optionB || "";
    case "C": return q.option_c || q.optionC || "";
    case "D": return q.option_d || q.optionD || "";
    default: return "";
  }
}

function questionOptionTextHi(q: any, letter: string): string {
  switch (letter) {
    case "A": return q.option_a_hi || q.optionAHi || "";
    case "B": return q.option_b_hi || q.optionBHi || "";
    case "C": return q.option_c_hi || q.optionCHi || "";
    case "D": return q.option_d_hi || q.optionDHi || "";
    default: return "";
  }
}

const WORST_CASE_UUID_PLACEHOLDER = "00000000-0000-4000-8000-000000000000";

/**
 * Splits an array of JSON-serializable records into chunks whose serialized UTF-8 byte length
 * is strictly <= maxBytes. Returns null if any single item alone exceeds maxBytes.
 */
export function buildChunkedJsonPayloads(items: any[], maxBytes: number = MAX_D1_BOUND_UTF8_BYTES): string[] | null {
  if (!Array.isArray(items) || items.length === 0) return [];
  const full = JSON.stringify(items);
  if (utf8ByteLength(full) <= maxBytes) {
    return [full];
  }
  const chunks: string[] = [];
  let current: string[] = [];
  let currentBytes = 2; // "[]"
  for (const item of items) {
    const serialized = JSON.stringify(item);
    const itemBytes = utf8ByteLength(serialized);
    if (itemBytes + 2 > maxBytes) {
      return null;
    }
    const separatorBytes = current.length > 0 ? 1 : 0;
    if (current.length > 0 && currentBytes + separatorBytes + itemBytes > maxBytes) {
      chunks.push("[" + current.join(",") + "]");
      current = [serialized];
      currentBytes = 2 + itemBytes;
    } else {
      current.push(serialized);
      currentBytes += separatorBytes + itemBytes;
    }
  }
  if (current.length > 0) {
    chunks.push("[" + current.join(",") + "]");
  }
  return chunks;
}

/**
 * Measures worst-case expanded UTF-8 byte lengths of submit-time D1-bound JSON payloads
 * (storedAnswers duplicating longest selected option + correct option text in EN/HI, and
 * trimmed analytics questionStats) so admission at /start implies /submit can fit cleanly.
 */
export function measureWorstCaseSubmitBoundBytes(
  snapshotQuestions: any[],
  rules: Pick<CanonicalMarkingRules, "omrFifthOptionEnabled">,
  attemptKey: string,
  generatedTestId?: string | null
): { worstAnswersBytes: number; worstStatsBytes: number } {
  const longestText = (candidates: string[]): string => {
    let best = "";
    let bestBytes = 0;
    for (const raw of candidates) {
      const val = String(raw || "");
      const len = utf8ByteLength(val);
      if (len > bestBytes) {
        best = val;
        bestBytes = len;
      }
    }
    return best;
  };
  const worstAnswers: any[] = [];
  const worstStats: any[] = [];
  for (let i = 0; i < snapshotQuestions.length; i++) {
    const q = snapshotQuestions[i] || {};
    const qId = String(q.id || (generatedTestId ? canonicalGeneratedQuestionId(generatedTestId, i) : `q_${i}`));
    const correct = String(q.correct_answer || q.correctAnswer || "A").toUpperCase();
    const optEn = [
      q.option_a || q.optionA || "",
      q.option_b || q.optionB || "",
      q.option_c || q.optionC || "",
      q.option_d || q.optionD || "",
      ...(rules.omrFifthOptionEnabled ? ["Question Not Attempted"] : []),
    ];
    const optHi = [
      q.option_a_hi || q.optionAHi || "",
      q.option_b_hi || q.optionBHi || "",
      q.option_c_hi || q.optionCHi || "",
      q.option_d_hi || q.optionDHi || "",
      ...(rules.omrFifthOptionEnabled ? ["प्रश्न अनुत्तरित"] : []),
    ];
    const qText = String(q.question_text || q.questionText || "");
    const topic = String(q.topic || "");
    worstAnswers.push({
      questionId: qId,
      number: i + 1,
      questionText: qText,
      selected: rules.omrFifthOptionEnabled ? "E" : "D",
      selectedText: longestText(optEn),
      correct,
      correctText: questionOptionText(q, correct),
      explanation: String(q.explanation || ""),
      isBookmarked: 1,
      topic,
      questionTextHi: String(q.question_text_hi || q.questionTextHi || ""),
      selectedTextHi: longestText(optHi),
      correctTextHi: questionOptionTextHi(q, correct),
      explanationHi: String(q.explanation_hi || q.explanationHi || ""),
      timeTakenSeconds: 7200,
      id: WORST_CASE_UUID_PLACEHOLDER,
    });
    worstStats.push({
      key: `${attemptKey}_${qId}`,
      questionId: qId,
      number: i + 1,
      questionText: qText,
      topic,
      isCorrect: 1,
      isWrong: 1,
      isUnattempted: 1,
      timeTakenSeconds: 7200,
    });
  }
  return {
    worstAnswersBytes: utf8ByteLength(JSON.stringify(worstAnswers)),
    worstStatsBytes: utf8ByteLength(JSON.stringify(worstStats)),
  };
}

// POST /api/attempts/start - Begin test attempt session & fetch generated questions
attemptRoutes.post("/start", async (c) => {
  const user = c.get("user");
  const uid = user.uid;
  const db = c.env.DB;
  const body = await c.req.json().catch(() => ({}));
  let examId = String(body.examId || "").trim();

  if (!examId) {
    return c.json({ success: false, error: "examId is required" }, 400);
  }

  if (!examId.includes(ATTEMPT_KEY_SEP)) {
    const direct = await db.prepare("SELECT exam_id FROM generated_tests WHERE id = ?").bind(examId).first<{ exam_id: string }>();
    if (direct) examId = `${direct.exam_id}${ATTEMPT_KEY_SEP}${examId}`;
  }
  let { sourceExamId, generatedTestId } = parseAttemptKey(examId);
  const resumeAttemptId = String(body.resumeAttemptId || '').trim();
  if (resumeAttemptId) {
    const confirmed = await db.prepare("SELECT id, exam_id, timestamp FROM attempts WHERE user_id = ? AND (client_attempt_id = ? OR server_session_id = ?)").bind(uid, resumeAttemptId, resumeAttemptId).first<{ id: string; exam_id: string; timestamp: number }>();
    if (confirmed) {
      if (confirmed.exam_id !== examId) return c.json({ success: false, error: "Saved session belongs to another test" }, 409);
      return c.json({ success: true, data: { alreadySubmitted: true, completedAttemptId: confirmed.id, startedAt: confirmed.timestamp, serverNow: Date.now(), timeLimitSeconds: 0, clientAttemptId: resumeAttemptId, questions: [] } });
    }
  }


  // Read full exam row for time limit, visibility, access rule, module toggles, and marking rules
  const examRow = await db
    .prepare("SELECT * FROM exams WHERE id = ?")
    .bind(sourceExamId)
    .first<ExamRow>();

  if (!examRow) return c.json({ success: false, error: "Exam not found" }, 404);
  const accessRule = String(examRow.access_rule || "free").trim().toLowerCase() === "premium"
    ? "premium"
    : String(examRow.access_rule || "free").trim().toLowerCase() === "first_n_free"
    ? "first_n_free"
    : "free";
  const freeMockLimit = Math.max(0, Number(examRow.free_mock_limit || 0));

  // Precedence: (1) Exam publish & module enabled -> (2) Admin/Owner -> (3) Existing in-progress session -> (4..6) Premium gates
  const activeSession = await db.prepare("SELECT * FROM attempt_sessions WHERE id = ?").bind(`${uid}_${examId}`).first<AttemptSessionRow>();
  if (!user.isAdmin && !activeSession && !(await isExamRowVisibleToStudents(db, examRow))) {
    return c.json({ success: false, error: "Exam is not available" }, 403);
  }
  let generatedTestRow: GeneratedTestRow | null = null;
  if (generatedTestId) {
    generatedTestRow = await db
      .prepare("SELECT * FROM generated_tests WHERE id = ?")
      .bind(generatedTestId)
      .first<GeneratedTestRow>();

    if (!generatedTestRow) {
      return c.json({ success: false, error: "Test not found" }, 404);
    }

    if (generatedTestRow.exam_id !== sourceExamId) {
      return c.json({ success: false, error: "Test does not belong to specified exam" }, 400);
    }

    if (!user.isAdmin && !activeSession && generatedTestRow.status !== "live" && generatedTestRow.status !== "published") {
      return c.json({ success: false, error: "Test is not available" }, 403);
    }

    const availableFrom = generatedTestRow.available_from || 0;
    if (!activeSession && availableFrom > Date.now()) {
      return c.json({ success: false, error: "Test not open yet", availableFrom }, 403);
    }
  } else {
    // Check if sourceExamId is directly a generated test ID
    const directTest = await db
      .prepare("SELECT * FROM generated_tests WHERE id = ?")
      .bind(sourceExamId)
      .first<GeneratedTestRow>();
    if (directTest) {
      generatedTestRow = directTest;
      sourceExamId = directTest.exam_id;
      generatedTestId = directTest.id;
    }
  }

  const startTestKind = generatedTestRow
    ? normalizeTestKind(generatedTestRow.test_kind, generatedTestRow.topic_id)
    : "full";

  // Enforce access rule & attempt limit (module toggle checked right below for precedence #1)
  if (!user.isAdmin && !activeSession) {
    if (
      (startTestKind === "full" && examRow.enable_full_tests === 0) ||
      (startTestKind === "topic" && examRow.enable_topic_tests === 0) ||
      (startTestKind === "pyq" && examRow.enable_pyq_tests === 0)
    ) {
      return c.json({ success: false, code: "MODULE_DISABLED", error: "This test module is disabled for this exam." }, 403);
    }
  }

  // Enforce access rule & attempt limit (never interrupt an existing in-progress attempt session)
  const allowance = await evaluateStudentAttemptAllowance(
    db,
    uid,
    examId,
    Boolean(user.isAdmin),
    accessRule,
    freeMockLimit,
    sourceExamId,
    startTestKind,
    Boolean(activeSession)
  );
  if (!allowance.allowed) {
    if (allowance.denyPayload) {
      return c.json(allowance.denyPayload, allowance.denyStatus || 403);
    }
    return c.json(
      {
        success: false,
        code: allowance.denyCode || "ATTEMPT_LIMIT_REACHED",
        error: allowance.denyError || `You have reached the maximum limit of ${allowance.baseFreeAttemptLimit} attempts for this test.`,
      },
      allowance.denyStatus || 409
    );
  }

  const testKind = startTestKind;
  const moduleEnabled =
    testKind === "pyq"
      ? examRow.enable_pyq_tests === undefined || Boolean(examRow.enable_pyq_tests)
      : testKind === "topic"
      ? examRow.enable_topic_tests === undefined || Boolean(examRow.enable_topic_tests)
      : examRow.enable_full_tests === undefined || Boolean(examRow.enable_full_tests);
  if (!user.isAdmin && !activeSession && !moduleEnabled) {
    return c.json(
      {
        success: false,
        code: "MODULE_DISABLED",
        error: "This test module is disabled for this exam.",
      },
      403
    );
  }

  const hasFrozenSnapshot = Boolean(
    activeSession?.marking_rules_snapshot_json && activeSession.marking_rules_snapshot_json.trim() !== ""
  );
  let effectiveRulesStart: CanonicalMarkingRules;
  if (hasFrozenSnapshot) {
    const parsedFrozen = safeJsonParseObject(activeSession!.marking_rules_snapshot_json);
    if (!parsedFrozen) {
      return c.json(
        {
          success: false,
          code: "INVALID_SESSION_MARKING_SNAPSHOT",
          error: "Saved test session marking rules require administrator repair.",
        },
        409
      );
    }
    effectiveRulesStart = resolveCanonicalMarkingRules(parsedFrozen, {
      questionCount: Number(generatedTestRow?.question_count || examRow.question_count || 100),
    });
  } else {
    const rulesRes = resolveEffectiveMarkingRulesWithStatus(
      examRow,
      generatedTestRow,
      Number(generatedTestRow?.question_count || examRow.question_count || 100)
    );
    if (!rulesRes.ok) {
      return c.json({ success: false, code: rulesRes.code, error: rulesRes.error }, 409);
    }
    effectiveRulesStart = rulesRes.rules;
  }
  const startDuration = resolveEffectiveTestDuration(
    examRow?.time_limit_minutes,
    generatedTestRow?.time_limit_minutes,
    effectiveRulesStart
  );
  const effectiveLimitSeconds = startDuration.effectiveTimeLimitSeconds;

  let snapshotQuestions: any[];
  if (activeSession?.questions_json && activeSession.questions_json !== '[]') {
    try {
      snapshotQuestions = JSON.parse(activeSession.questions_json);
      if (!Array.isArray(snapshotQuestions)) throw new Error();
    } catch { return c.json({ success: false, error: "Saved test session requires administrator repair" }, 409); }
  } else if (generatedTestRow) {
    try {
      const valid = parseAndValidateQuestions(generatedTestRow.questions_json);
      if (
        valid.length < EXAM_MIN_QUESTIONS ||
        valid.length > EXAM_MAX_QUESTIONS ||
        valid.length !== generatedTestRow.question_count
      ) {
        throw new Error();
      }
      const list = extractQuestionsListFromJson(generatedTestRow.questions_json);
      if (!list || list.length !== valid.length) {
        throw new Error();
      }
      snapshotQuestions = list.map((q: any, index: number) => ({ ...q, ...valid[index], id: canonicalGeneratedQuestionId(generatedTestId!, index) }));
    } catch { return c.json({ success: false, error: "Test questions require administrator repair" }, 409); }
  } else {
    const rawConfigured = examRow.question_count;
    const targetCount = typeof rawConfigured === "number" ? rawConfigured : Number(rawConfigured);
    if (!Number.isInteger(targetCount) || targetCount < EXAM_MIN_QUESTIONS || targetCount > EXAM_MAX_QUESTIONS) {
      return c.json(
        {
          success: false,
          code: "INVALID_EXAM_QUESTION_COUNT",
          error: `Test question count configuration is invalid and requires administrator repair.`,
        },
        409
      );
    }
    const idRows = (
      await db
        .prepare("SELECT id FROM questions WHERE exam_id = ? AND (is_pyq = 0 OR is_pyq IS NULL)")
        .bind(sourceExamId)
        .all<{ id: string }>()
    ).results || [];
    if (idRows.length < targetCount) {
      return c.json(
        {
          success: false,
          code: "INSUFFICIENT_BANK_QUESTIONS",
          error: `Not enough questions in the bank to start this test (${idRows.length}/${targetCount}).`,
        },
        409
      );
    }
    const candidateIds = idRows.map((r) => r.id);
    const randBuf = new Uint32Array(targetCount);
    crypto.getRandomValues(randBuf);
    for (let i = 0; i < targetCount; i++) {
      const j = i + (randBuf[i] % (candidateIds.length - i));
      const tmp = candidateIds[i];
      candidateIds[i] = candidateIds[j];
      candidateIds[j] = tmp;
    }
    const selectedIds = candidateIds.slice(0, targetCount);
    const fetchedRows = (
      await db
        .prepare("SELECT * FROM questions WHERE exam_id = ? AND id IN (SELECT value FROM json_each(?))")
        .bind(sourceExamId, JSON.stringify(selectedIds))
        .all<QuestionRow>()
    ).results || [];
    const byId = new Map<string, QuestionRow>();
    for (const q of fetchedRows) byId.set(q.id, q);
    snapshotQuestions = selectedIds.map((id) => byId.get(id)).filter((q): q is QuestionRow => Boolean(q));
    if (snapshotQuestions.length < targetCount) {
      return c.json(
        {
          success: false,
          code: "INSUFFICIENT_BANK_QUESTIONS",
          error: `Not enough questions in the bank to start this test (${snapshotQuestions.length}/${targetCount}).`,
        },
        409
      );
    }
  }

  const snapshotQuestionsJson = JSON.stringify(snapshotQuestions);
  if (utf8ByteLength(snapshotQuestionsJson) > MAX_D1_BOUND_UTF8_BYTES) {
    return c.json(
      {
        success: false,
        code: "PAPER_TOO_LARGE",
        error: "This test paper exceeds safe storage limits and requires administrator review.",
      },
      409
    );
  }

  const sessionRules =
    hasFrozenSnapshot || snapshotQuestions.length === effectiveRulesStart.questionCount
      ? effectiveRulesStart
      : (() => {
          const r = resolveEffectiveMarkingRulesWithStatus(
            examRow,
            generatedTestRow,
            snapshotQuestions.length || effectiveRulesStart.questionCount
          );
          return r.ok ? r.rules : effectiveRulesStart;
        })();
  // Enforce worst-case expanded submit bound check before admitting a NEW session
  // so an accepted paper cannot pass /start and then become unsubmitable at /submit.
  if (!activeSession) {
    const worstBounds = measureWorstCaseSubmitBoundBytes(
      snapshotQuestions,
      sessionRules,
      examId,
      generatedTestId
    );
    if (
      worstBounds.worstAnswersBytes > MAX_D1_BOUND_UTF8_BYTES ||
      worstBounds.worstStatsBytes > MAX_D1_BOUND_UTF8_BYTES
    ) {
      return c.json(
        {
          success: false,
          code: "PAPER_TOO_LARGE",
          error: "This test paper exceeds safe expanded submission storage limits and requires administrator review.",
        },
        409
      );
    }
  }
  const sessionSnapshotJson = JSON.stringify(sessionRules);

  // Idempotent: INSERT OR IGNORE then SELECT (freezes both questions_json & marking_rules_snapshot_json)
  const sessionId = `${uid}_${examId}`;
  const now = Date.now();
  const sessionCols = await getTableColumns(db, "attempt_sessions");
  const hasSnapshotSessionCol = sessionCols.has("marking_rules_snapshot_json");
  const hasTutorSessionCol = sessionCols.has("tutor_assisted");
  if (hasSnapshotSessionCol && hasTutorSessionCol) {
    await db
      .prepare(
        `INSERT OR IGNORE INTO attempt_sessions (
           id, user_id, exam_key, started_at, time_limit_seconds, accumulated_active_seconds, status, last_resumed_at,
           questions_json, negative_marking_value, session_instance_id, marking_rules_snapshot_json,
           tutor_assisted, tutor_assisted_at
         ) SELECT ?, ?, ?, ?, ?, 0, 'RUNNING', ?, ?, ?, ?, ?,
                  CASE WHEN EXISTS (SELECT 1 FROM tutor_assistance_records WHERE user_id = ? AND exam_key = ?) THEN 1 ELSE 0 END,
                  COALESCE((SELECT first_assisted_at FROM tutor_assistance_records WHERE user_id = ? AND exam_key = ? LIMIT 1), 0)
           WHERE EXISTS (SELECT 1 FROM exams WHERE id = ?) AND (? = '' OR EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?))`
      )
      .bind(
        sessionId,
        uid,
        examId,
        now,
        effectiveLimitSeconds,
        now,
        snapshotQuestionsJson,
        examRow.negative_marking_value ?? 0,
        crypto.randomUUID(),
        sessionSnapshotJson,
        uid,
        examId,
        uid,
        examId,
        sourceExamId,
        generatedTestId || "",
        generatedTestId || "",
        sourceExamId
      )
      .run();
  } else if (hasSnapshotSessionCol) {
    await db
      .prepare(
        `INSERT OR IGNORE INTO attempt_sessions (
           id, user_id, exam_key, started_at, time_limit_seconds, accumulated_active_seconds, status, last_resumed_at, questions_json, negative_marking_value, session_instance_id, marking_rules_snapshot_json
         ) SELECT ?, ?, ?, ?, ?, 0, 'RUNNING', ?, ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM exams WHERE id = ?) AND (? = '' OR EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?))`
      )
      .bind(sessionId, uid, examId, now, effectiveLimitSeconds, now, snapshotQuestionsJson, examRow.negative_marking_value ?? 0, crypto.randomUUID(), sessionSnapshotJson, sourceExamId, generatedTestId || '', generatedTestId || '', sourceExamId)
      .run();
  } else {
    await db
      .prepare(
        `INSERT OR IGNORE INTO attempt_sessions (
           id, user_id, exam_key, started_at, time_limit_seconds, accumulated_active_seconds, status, last_resumed_at, questions_json, negative_marking_value, session_instance_id
         ) SELECT ?, ?, ?, ?, ?, 0, 'RUNNING', ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM exams WHERE id = ?) AND (? = '' OR EXISTS (SELECT 1 FROM generated_tests WHERE id = ? AND exam_id = ?))`
      )
      .bind(sessionId, uid, examId, now, effectiveLimitSeconds, now, snapshotQuestionsJson, examRow.negative_marking_value ?? 0, crypto.randomUUID(), sourceExamId, generatedTestId || '', generatedTestId || '', sourceExamId)
      .run();
  }

  await db.prepare("UPDATE attempt_sessions SET session_instance_id = ? WHERE id = ? AND session_instance_id = ''").bind(crypto.randomUUID(), sessionId).run();

  const session = await db
    .prepare("SELECT * FROM attempt_sessions WHERE id = ?")
    .bind(sessionId)
    .first<AttemptSessionRow>();

  if (!session) return c.json({ success: false, code: 'TEST_REMOVED', error: 'This test was removed before the attempt could start. Refresh the exam list.' }, 404);

  let frozenRules: CanonicalMarkingRules;
  if (session.marking_rules_snapshot_json && session.marking_rules_snapshot_json.trim() !== "") {
    const parsedSnapshot = safeJsonParseObject(session.marking_rules_snapshot_json);
    if (!parsedSnapshot) {
      return c.json(
        {
          success: false,
          code: "INVALID_SESSION_MARKING_SNAPSHOT",
          error: "Saved test session marking rules require administrator repair.",
        },
        409
      );
    }
    frozenRules = resolveCanonicalMarkingRules(parsedSnapshot, {
      questionCount: snapshotQuestions.length || sessionRules.questionCount,
    });
  } else {
    frozenRules = sessionRules;
  }

  let startedAt = now;
  let timeLimitSeconds = effectiveLimitSeconds;
  let accumulatedActiveSeconds = 0;
  let status = "RUNNING";
  let lastResumedAt = now;

  if (session) {
    startedAt = session.started_at;
    timeLimitSeconds = session.time_limit_seconds;
    accumulatedActiveSeconds = session.accumulated_active_seconds || 0;
    status = session.status || "RUNNING";
    lastResumedAt = session.last_resumed_at || 0;

    // If session was paused, auto-resume on start
    if (status === "PAUSED") {
      status = "RUNNING";
      lastResumedAt = now;
      await db
        .prepare("UPDATE attempt_sessions SET status = 'RUNNING', last_resumed_at = ? WHERE id = ?")
        .bind(now, sessionId)
        .run();
    } else if (lastResumedAt === 0) {
      lastResumedAt = startedAt;
      await db
        .prepare("UPDATE attempt_sessions SET last_resumed_at = ? WHERE id = ?")
        .bind(lastResumedAt, sessionId)
        .run();
    }
  }

  const activeSeconds =
    accumulatedActiveSeconds +
    (status === "RUNNING" && lastResumedAt > 0 ? Math.max(0, Math.floor((now - lastResumedAt) / 1000)) : 0);
  const remainingSeconds =
    timeLimitSeconds > 0 ? Math.max(0, timeLimitSeconds - activeSeconds) : 0;

  let questions: any[] | undefined = undefined;
  if (session?.questions_json && session.questions_json !== "[]") {
    let parsedQuestions: any[] = [];
    try {
      parsedQuestions = JSON.parse(session.questions_json);
    } catch (_e) {}

    const shouldHide = hideAnswers(c);
    questions = parsedQuestions.map((q, idx) => {
      const mapped = {
        id: q.id || canonicalGeneratedQuestionId(generatedTestId!, idx),
        examId: sourceExamId,
        questionText: q.question_text || q.questionText || "",
        optionA: q.option_a || q.optionA || "",
        optionB: q.option_b || q.optionB || "",
        optionC: q.option_c || q.optionC || "",
        optionD: q.option_d || q.optionD || "",
        correctAnswer: shouldHide ? "" : String(q.correct_answer || q.correctAnswer || "").toUpperCase(),
        explanation: shouldHide ? "" : String(q.explanation || ""),
        topic: String(q.topic || ""),
        questionTextHi: q.question_text_hi || q.questionTextHi || "",
        optionAHi: q.option_a_hi || q.optionAHi || "",
        optionBHi: q.option_b_hi || q.optionBHi || "",
        optionCHi: q.option_c_hi || q.optionCHi || "",
        optionDHi: q.option_d_hi || q.optionDHi || "",
        explanationHi: shouldHide ? "" : String(q.explanation_hi || q.explanationHi || ""),
        ...(q.image_url || q.imageUrl ? { imageUrl: String(q.image_url || q.imageUrl) } : {}),
        ...(!shouldHide && (q.explanation_image_url || q.explanationImageUrl)
          ? { explanationImageUrl: String(q.explanation_image_url || q.explanationImageUrl) }
          : {}),
      };
      return shouldHide ? stripPreSubmitQuestionAnswers(mapped) : mapped;
    });
  }

  const effectiveTimeLimitMinutes = timeLimitSeconds > 0 ? Math.round((timeLimitSeconds / 60) * 100) / 100 : 0;
  const frozenExtraMinutesForE = frozenRules.omrFifthOptionEnabled ? frozenRules.extraMinutesForE : 0;
  const baseTimeLimitMinutes =
    effectiveTimeLimitMinutes > 0
      ? Math.max(0, Math.round((effectiveTimeLimitMinutes - frozenExtraMinutesForE) * 100) / 100)
      : 0;

  c.header("Cache-Control", "no-store");
  return c.json({
    success: true,
    data: {
      startedAt,
      clientAttemptId: session?.session_instance_id || "",
      serverNow: Date.now(),
      timeLimitSeconds,
      baseTimeLimitMinutes,
      effectiveTimeLimitMinutes,
      effectiveTimeLimitSeconds: timeLimitSeconds,
      remainingSeconds,
      activeSeconds,
      omrFifthOptionEnabled: frozenRules.omrFifthOptionEnabled,
      extraMinutesForE: frozenExtraMinutesForE,
      markingRules: frozenRules,
      ...(questions !== undefined ? { questions } : {}),
    },
  });
});

// POST /api/attempts/tutor-check - Instant explanation check strictly for authorized Topic-Wise & PYQ tests (never Full Mocks)
attemptRoutes.post("/tutor-check", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  if (!user || !user.uid) {
    return c.json({ success: false, code: "AUTH_REQUIRED", error: "Unauthorized" }, 401);
  }
  c.header("Cache-Control", "no-store");
  const uid = user.uid;
  const db = c.env.DB;
  const body = await c.req.json().catch(() => ({} as Record<string, any>));
  const rawExamId = String(body.examId || "").trim();
  const parsedKey = rawExamId ? parseAttemptKey(rawExamId) : { sourceExamId: "", generatedTestId: null };
  const generatedTestId = String(body.generatedTestId || parsedKey.generatedTestId || "").trim();
  const questionId = String(body.questionId || "").trim();
  const selectedAnswer = String(body.selectedAnswer || "").trim().toUpperCase();
  const clientVersion = parseEveClientVersion(c.req.header("X-Eve-Client"));

  if (!generatedTestId || !questionId) {
    return c.json({ success: false, error: "generatedTestId and questionId are required" }, 400);
  }
  if (!["A", "B", "C", "D"].includes(selectedAnswer)) {
    return c.json({ success: false, error: "selectedAnswer must be A, B, C, or D" }, 400);
  }
  if (rawExamId && parsedKey.generatedTestId && parsedKey.generatedTestId !== generatedTestId) {
    return c.json(
      { success: false, code: "EXAM_TEST_MISMATCH", error: "examId does not match generatedTestId." },
      400
    );
  }

  const instCheck = resolveSessionInstanceBinding(
    body.sessionInstanceId,
    c.req.header("X-Eve-Session-Instance")
  );
  if (!instCheck.ok) {
    return c.json(
      { success: false, code: instCheck.code, error: instCheck.error },
      instCheck.code === "SESSION_INSTANCE_MISMATCH" ? 409 : 400
    );
  }
  const requestedSessionInstanceId = instCheck.value;

  const testRow = await db
    .prepare("SELECT * FROM generated_tests WHERE id = ? LIMIT 1")
    .bind(generatedTestId)
    .first<GeneratedTestRow>();
  if (!testRow) {
    return c.json({ success: false, error: "Test not found" }, 404);
  }

  if (rawExamId) {
    if (parsedKey.generatedTestId && parsedKey.sourceExamId !== testRow.exam_id) {
      return c.json(
        { success: false, code: "EXAM_TEST_MISMATCH", error: "Test does not belong to the specified exam." },
        400
      );
    }
    if (!parsedKey.generatedTestId && rawExamId !== testRow.exam_id && rawExamId !== testRow.id) {
      return c.json(
        { success: false, code: "EXAM_TEST_MISMATCH", error: "Test does not belong to the specified exam." },
        400
      );
    }
  }

  const testKind = normalizeTestKind(testRow.test_kind, testRow.topic_id);
  if (testKind !== "topic" && testKind !== "pyq") {
    return c.json(
      {
        success: false,
        code: "TUTOR_MODE_FORBIDDEN",
        error: "Tutor Mode is only available for Topic-Wise and PYQ tests.",
      },
      403
    );
  }

  const sourceExamId = testRow.exam_id;
  const canonicalAttemptKey = `${sourceExamId}${ATTEMPT_KEY_SEP}${testRow.id}`;
  const [examRow, activeSession] = await Promise.all([
    db
      .prepare(
        `SELECT id, parent_exam_id, access_rule, free_mock_limit, enable_topic_tests, enable_pyq_tests, publish_mode, COALESCE(deleted_at, 0) AS deleted_at
         FROM exams WHERE id = ? LIMIT 1`
      )
      .bind(sourceExamId)
      .first<any>(),
    db
      .prepare(
        `SELECT id, status, session_instance_id, questions_json, tutor_assisted, tutor_assisted_at
         FROM attempt_sessions WHERE id = ? AND user_id = ? LIMIT 1`
      )
      .bind(`${uid}_${canonicalAttemptKey}`, uid)
      .first<{
        id: string;
        status?: string;
        session_instance_id?: string;
        questions_json?: string;
        tutor_assisted?: number;
        tutor_assisted_at?: number;
      }>(),
  ]);

  if (!examRow || Number(examRow.deleted_at || 0) > 0) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  let serverSessInst = "";
  if (activeSession) {
    if (!isActiveSessionStatus(activeSession.status)) {
      return c.json(
        { success: false, code: "SESSION_INVALID", error: "This test session is no longer active." },
        409
      );
    }
    serverSessInst = String(activeSession.session_instance_id || "").trim();
    if (serverSessInst) {
      if (requestedSessionInstanceId && requestedSessionInstanceId !== serverSessInst) {
        return c.json(
          {
            success: false,
            code: "SESSION_INSTANCE_MISMATCH",
            error: "This tutor request does not match the active test session instance.",
          },
          409
        );
      }
      if (clientVersion >= 3 && !requestedSessionInstanceId) {
        return c.json(
          {
            success: false,
            code: "SESSION_INSTANCE_REQUIRED",
            error: "Explicit sessionInstanceId is required for tutor checks on an active session.",
          },
          409
        );
      }
    }
  } else if (requestedSessionInstanceId) {
    return c.json(
      {
        success: false,
        code: "SESSION_INSTANCE_MISMATCH",
        error: "This tutor request does not match any active test session.",
      },
      409
    );
  }

  // R6: Session presence ALONE must NEVER bypass visibility, status, availability, module, or entitlement checks.
  // Because `completedSinceReset` counts only submitted attempts, allowActiveSession=false does NOT double-charge an active session.
  let tutorAllowanceGates: PremiumGatesView | null = null;
  if (!user.isAdmin) {
    if (!(await isExamRowVisibleToStudents(db, examRow))) {
      return c.json({ success: false, code: "EXAM_UNAVAILABLE", error: "Exam is not available." }, 403);
    }
    if (testRow.status !== "live" && testRow.status !== "published") {
      return c.json({ success: false, error: "Test is not available" }, 403);
    }
    if ((testRow.available_from || 0) > Date.now()) {
      return c.json({ success: false, error: "Test not open yet" }, 403);
    }
    if ((testKind === "topic" && examRow.enable_topic_tests === 0) || (testKind === "pyq" && examRow.enable_pyq_tests === 0)) {
      return c.json({ success: false, code: "MODULE_DISABLED", error: "This test module is disabled for this exam." }, 403);
    }
    const allowance = await evaluateStudentAttemptAllowance(
      db,
      uid,
      canonicalAttemptKey,
      false,
      resolveExamAccessRule(examRow),
      Number(examRow.free_mock_limit ?? 0),
      sourceExamId,
      testKind,
      false
    );
    tutorAllowanceGates = allowance.gates ?? null;
    if (!allowance.allowed) {
      if (allowance.denyPayload) {
        return c.json(allowance.denyPayload, allowance.denyStatus || 403);
      }
      return c.json(
        { success: false, code: allowance.denyCode || "PREMIUM_REQUIRED", error: allowance.denyError || "Access denied" },
        allowance.denyStatus || 403
      );
    }
  }

  // Authorize question membership strictly against frozen active session snapshot when present.
  let parsedQuestions: any[] = [];
  const rawQuestionsSource =
    activeSession?.questions_json && activeSession.questions_json !== "[]"
      ? activeSession.questions_json
      : String(testRow.questions_json || "[]");
  try {
    const raw = JSON.parse(rawQuestionsSource);
    parsedQuestions = Array.isArray(raw) ? raw : Array.isArray(raw?.questions) ? raw.questions : [];
    if (!Array.isArray(parsedQuestions)) throw new Error();
  } catch {
    return c.json({ success: false, error: "Invalid test questions payload" }, 500);
  }

  const matched = parsedQuestions.find((q, idx) => {
    const qId = String(q?.id || canonicalGeneratedQuestionId(testRow.id, idx)).trim();
    return qId === questionId;
  });
  if (!matched) {
    return c.json({ success: false, error: "Question not found in authorized test snapshot" }, 404);
  }

  const correctAnswer = String(matched.correct_answer || matched.correctAnswer || "").trim().toUpperCase();
  if (!VALID_CORRECT_OPTIONS.has(correctAnswer)) {
    return c.json({ success: false, error: "Question answer key requires administrator repair" }, 409);
  }
  const isCorrect = selectedAnswer === correctAnswer;

  // Strictly honor Pack 6B premium explanation gate (reuse request-scoped gates loaded during allowance check).
  const gates = user.isAdmin ? null : (tutorAllowanceGates ?? (await getPremiumGates(db)));
  let explanationsLocked = false;
  let paywall: PremiumRequiredPayload | undefined;
  if (!user.isAdmin && gates?.lockExplanations) {
    const access = await getPremiumAccess(db, uid, sourceExamId, "explanations");
    if (!access.hasAccess) {
      explanationsLocked = true;
      paywall = await buildPremiumRequiredPayload(db, {
        feature: "explanations",
        examId: sourceExamId,
      });
    }
  }

  // Durably record tutor assistance BEFORE disclosing any answer (even if explanations are locked).
  const tutorAssistedAt = Date.now();
  if (activeSession) {
    if (!isTutorAssistedRow(activeSession)) {
      try {
        const updRes = serverSessInst
          ? await db
              .prepare(
                `UPDATE attempt_sessions
                 SET tutor_assisted = 1, tutor_assisted_at = ?
                 WHERE id = ? AND user_id = ? AND session_instance_id = ?
                   AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
                   AND tutor_assisted = 0`
              )
              .bind(tutorAssistedAt, activeSession.id, uid, serverSessInst)
              .run()
          : await db
              .prepare(
                `UPDATE attempt_sessions
                 SET tutor_assisted = 1, tutor_assisted_at = ?
                 WHERE id = ? AND user_id = ?
                   AND (session_instance_id = '' OR session_instance_id IS NULL)
                   AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
                   AND tutor_assisted = 0`
              )
              .bind(tutorAssistedAt, activeSession.id, uid)
              .run();
        if (Number(updRes?.meta?.changes ?? 0) === 0) {
          const reread = await db
            .prepare(
              `SELECT status, session_instance_id, tutor_assisted
               FROM attempt_sessions WHERE id = ? AND user_id = ? LIMIT 1`
            )
            .bind(activeSession.id, uid)
            .first<{ status?: string; session_instance_id?: string; tutor_assisted?: number }>();
          if (!reread || !isActiveSessionStatus(reread.status)) {
            return c.json(
              { success: false, code: "SESSION_INVALID", error: "This test session is no longer active." },
              409
            );
          }
          if (String(reread.session_instance_id || "").trim() !== serverSessInst) {
            return c.json(
              {
                success: false,
                code: "SESSION_INSTANCE_MISMATCH",
                error: "This tutor request does not match the active test session instance.",
              },
              409
            );
          }
          if (!isTutorAssistedRow(reread)) {
            return c.json(
              {
                success: false,
                code: "TUTOR_CLASSIFICATION_FAILED",
                error: "Unable to record Tutor Mode state safely. Please try again.",
              },
              500
            );
          }
        }
      } catch {
        return c.json(
          {
            success: false,
            code: "TUTOR_CLASSIFICATION_FAILED",
            error: "Unable to record Tutor Mode state safely. Please try again.",
          },
          500
        );
      }
    }
  } else {
    // Legacy sessionless tutor-check: durably record owner+test assistance so a subsequent
    // /start cannot gain competitive credit using already-disclosed answers, and taint any
    // session that raced into existence after our initial read.
    // Never write persistent tutor_assistance_records without a live owning users row, and
    // bind the write atomically to that exact account instance (id + created_at) so stale
    // post-deletion or in-flight requests cannot recreate deleted-owner rows or taint a
    // recreated account. (Broader post-deletion JWT revocation and same-ms delete+recreate
    // require a dedicated account_generation / revocation tombstone schema change.)
    try {
      const sessionId = `${uid}_${canonicalAttemptKey}`;
      const ownerRow = await db
        .prepare("SELECT created_at FROM users WHERE id = ? LIMIT 1")
        .bind(uid)
        .first<{ created_at: number }>();
      if (!ownerRow) {
        return c.json(
          {
            success: false,
            code: "ACCOUNT_DELETED",
            error: "An active account is required to use Tutor Mode.",
          },
          409
        );
      }
      const ownerCreatedAt = Number(ownerRow.created_at);
      const batchRes = await db.batch([
        db
          .prepare(
            `INSERT OR IGNORE INTO tutor_assistance_records (user_id, exam_key, first_assisted_at)
             SELECT ?, ?, ?
             WHERE EXISTS (SELECT 1 FROM users WHERE id = ? AND created_at = ?)`
          )
          .bind(uid, canonicalAttemptKey, tutorAssistedAt, uid, ownerCreatedAt),
        db
          .prepare(
            `UPDATE attempt_sessions
             SET tutor_assisted = 1, tutor_assisted_at = ?
             WHERE id = ? AND user_id = ?
               AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
               AND tutor_assisted = 0
               AND EXISTS (SELECT 1 FROM users WHERE id = ? AND created_at = ?)`
          )
          .bind(tutorAssistedAt, sessionId, uid, uid, ownerCreatedAt),
      ]);
      if (Number(batchRes?.[0]?.meta?.changes ?? 0) === 0) {
        const stillSameOwner = await db
          .prepare("SELECT 1 AS ok FROM users WHERE id = ? AND created_at = ? LIMIT 1")
          .bind(uid, ownerCreatedAt)
          .first<{ ok: number }>();
        if (!stillSameOwner) {
          return c.json(
            {
              success: false,
              code: "ACCOUNT_DELETED",
              error: "This account was deleted before the request completed.",
            },
            409
          );
        }
      }
    } catch {
      return c.json(
        {
          success: false,
          code: "TUTOR_CLASSIFICATION_FAILED",
          error: "Unable to record Tutor Mode state safely. Please try again.",
        },
        500
      );
    }
  }

  const responsePayload = {
    questionId,
    selectedAnswer,
    correctAnswer,
    isCorrect,
    explanationsLocked,
    tutorAssisted: true,
    explanation: String(matched.explanation || ""),
    explanationHi: String(matched.explanation_hi || matched.explanationHi || ""),
    explanationImageUrl: String(matched.explanation_image_url || matched.explanationImageUrl || ""),
  };

  return c.json({
    success: true,
    data: {
      ...(explanationsLocked ? stripLockedExplanationFields(responsePayload) : responsePayload),
      ...(paywall ? { paywall } : {}),
    },
  });
});

// POST /api/attempts/pause - Pause an active test session
attemptRoutes.post("/pause", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const uid = user.uid;
  const db = c.env.DB;
  const body = await c.req.json().catch(() => ({}));
  const examId = String(body.examId || "").trim();
  const clientVersion = parseEveClientVersion(c.req.header("X-Eve-Client"));

  if (!examId) {
    return c.json({ success: false, error: "Missing examId" }, 400);
  }
  if (body.expectedUid !== undefined && body.expectedUid !== null) {
    if (typeof body.expectedUid !== "string") {
      return c.json({ success: false, error: "Invalid expectedUid" }, 400);
    }
    if (body.expectedUid.trim() && body.expectedUid.trim() !== uid) {
      return c.json({ success: false, error: "Sign in as the student who owns this session" }, 403);
    }
  }

  const instCheck = resolveSessionInstanceBinding(
    body.sessionInstanceId,
    c.req.header("X-Eve-Session-Instance")
  );
  if (!instCheck.ok) {
    return c.json(
      { success: false, code: instCheck.code, error: instCheck.error },
      instCheck.code === "SESSION_INSTANCE_MISMATCH" ? 409 : 400
    );
  }
  const requestedSessionInstanceId = instCheck.value;

  const sessionId = `${uid}_${examId}`;
  const session = await db
    .prepare("SELECT * FROM attempt_sessions WHERE id = ? AND user_id = ?")
    .bind(sessionId, uid)
    .first<AttemptSessionRow>();

  if (!session) {
    return c.json({ success: true, data: { status: "PAUSED", accumulatedActiveSeconds: 0 } });
  }

  const serverSessInst = String(session.session_instance_id || "").trim();
  if (serverSessInst) {
    if (requestedSessionInstanceId && requestedSessionInstanceId !== serverSessInst) {
      return c.json(
        {
          success: false,
          code: "SESSION_INSTANCE_MISMATCH",
          error: "Pause request does not match the active server test session instance.",
        },
        409
      );
    }
    if (clientVersion >= 3 && !requestedSessionInstanceId) {
      return c.json(
        {
          success: false,
          code: "SESSION_INSTANCE_REQUIRED",
          error: "Explicit sessionInstanceId is required to pause this session.",
        },
        409
      );
    }
  }

  const now = Date.now();
  let accumulated = session.accumulated_active_seconds || 0;
  if (session.status !== "PAUSED") {
    const lastResumed = session.last_resumed_at || session.started_at || now;
    accumulated += Math.max(0, Math.floor((now - lastResumed) / 1000));
    const updRes = serverSessInst
      ? await db
          .prepare(
            "UPDATE attempt_sessions SET status = 'PAUSED', accumulated_active_seconds = ?, last_resumed_at = 0 WHERE id = ? AND session_instance_id = ?"
          )
          .bind(accumulated, sessionId, serverSessInst)
          .run()
      : await db
          .prepare(
            "UPDATE attempt_sessions SET status = 'PAUSED', accumulated_active_seconds = ?, last_resumed_at = 0 WHERE id = ?"
          )
          .bind(accumulated, sessionId)
          .run();
    if (Number(updRes?.meta?.changes ?? 0) === 0) {
      return c.json(
        {
          success: false,
          code: "SESSION_INSTANCE_MISMATCH",
          error: "Session changed concurrently and was not paused.",
        },
        409
      );
    }
  }

  return c.json({
    success: true,
    data: {
      status: "PAUSED",
      accumulatedActiveSeconds: accumulated,
    },
  });
});

// POST /api/attempts/resume - Resume a paused test session
attemptRoutes.post("/resume", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const uid = user.uid;
  const db = c.env.DB;
  const body = await c.req.json().catch(() => ({}));
  const examId = String(body.examId || "").trim();
  const clientVersion = parseEveClientVersion(c.req.header("X-Eve-Client"));

  if (!examId) {
    return c.json({ success: false, error: "Missing examId" }, 400);
  }
  if (body.expectedUid !== undefined && body.expectedUid !== null) {
    if (typeof body.expectedUid !== "string") {
      return c.json({ success: false, error: "Invalid expectedUid" }, 400);
    }
    if (body.expectedUid.trim() && body.expectedUid.trim() !== uid) {
      return c.json({ success: false, error: "Sign in as the student who owns this session" }, 403);
    }
  }

  const instCheck = resolveSessionInstanceBinding(
    body.sessionInstanceId,
    c.req.header("X-Eve-Session-Instance")
  );
  if (!instCheck.ok) {
    return c.json(
      { success: false, code: instCheck.code, error: instCheck.error },
      instCheck.code === "SESSION_INSTANCE_MISMATCH" ? 409 : 400
    );
  }
  const requestedSessionInstanceId = instCheck.value;

  const sessionId = `${uid}_${examId}`;
  const session = await db
    .prepare("SELECT * FROM attempt_sessions WHERE id = ? AND user_id = ?")
    .bind(sessionId, uid)
    .first<AttemptSessionRow>();

  if (!session) {
    return c.json({ success: false, error: "Session not found" }, 404);
  }

  const serverSessInst = String(session.session_instance_id || "").trim();
  if (serverSessInst) {
    if (requestedSessionInstanceId && requestedSessionInstanceId !== serverSessInst) {
      return c.json(
        {
          success: false,
          code: "SESSION_INSTANCE_MISMATCH",
          error: "Resume request does not match the active server test session instance.",
        },
        409
      );
    }
    if (clientVersion >= 3 && !requestedSessionInstanceId) {
      return c.json(
        {
          success: false,
          code: "SESSION_INSTANCE_REQUIRED",
          error: "Explicit sessionInstanceId is required to resume this session.",
        },
        409
      );
    }
  }

  const now = Date.now();
  if (session.status === "PAUSED") {
    const updRes = serverSessInst
      ? await db
          .prepare("UPDATE attempt_sessions SET status = 'RUNNING', last_resumed_at = ? WHERE id = ? AND session_instance_id = ?")
          .bind(now, sessionId, serverSessInst)
          .run()
      : await db
          .prepare("UPDATE attempt_sessions SET status = 'RUNNING', last_resumed_at = ? WHERE id = ?")
          .bind(now, sessionId)
          .run();
    if (Number(updRes?.meta?.changes ?? 0) === 0) {
      return c.json(
        {
          success: false,
          code: "SESSION_INSTANCE_MISMATCH",
          error: "Session changed concurrently and was not resumed.",
        },
        409
      );
    }
  }

  const accumulated = session.accumulated_active_seconds || 0;
  const remainingSeconds =
    session.time_limit_seconds > 0 ? Math.max(0, session.time_limit_seconds - accumulated) : 0;

  return c.json({
    success: true,
    data: {
      status: "RUNNING",
      activeSeconds: accumulated,
      remainingSeconds,
      clientAttemptId: serverSessInst,
    },
  });
});

const MIN_PERCENTILE_PEERS = 10;
const MAX_PERCENTILE_SCORES_PER_QUERY = 25;
const MAX_PERCENTILE_CONCURRENCY = 4;

export interface PeerPercentileResult {
  percentile: number | null;
  peerCount: number;
  percentileReady: boolean;
}

const UNAVAILABLE_PERCENTILE: PeerPercentileResult = {
  percentile: null,
  peerCount: 0,
  percentileReady: false,
};

function normalizePercentileScore(score: number): number | null {
  const num = Number(score);
  if (!Number.isFinite(num)) return null;
  return num === 0 ? 0 : num;
}

function finalizePercentile(
  peerCount: number,
  strictlyBelow: number,
  equalCount: number
): PeerPercentileResult {
  const safePeers = Math.max(0, peerCount);
  if (safePeers < MIN_PERCENTILE_PEERS) {
    return { percentile: null, peerCount: safePeers, percentileReady: false };
  }
  const raw = ((Math.max(0, strictlyBelow) + 0.5 * Math.max(0, equalCount)) / safePeers) * 100;
  const percentile = Math.max(0, Math.min(100, Math.round(raw * 10) / 10));
  return { percentile, peerCount: safePeers, percentileReady: true };
}

async function queryPercentileSegmentChunk(
  db: Env["DB"],
  cleanExamId: string,
  sortedScores: number[]
): Promise<Map<number, PeerPercentileResult>> {
  const out = new Map<number, PeerPercentileResult>();
  if (sortedScores.length === 0) return out;

  // Disjoint range-partitioned COUNT(*) scans idx_attempts_exam_counted_score(exam_id, counted, score)
  // exactly once (1.0N index entries regardless of target-score count K) with pure C-level COUNT(*).
  const segParts: string[] = [
    `(SELECT COUNT(*) FROM attempts WHERE exam_id = ?1 AND counted = 1 AND score < ?2) AS seg_0`,
    `(SELECT COUNT(*) FROM attempts WHERE exam_id = ?1 AND counted = 1 AND score = ?2) AS eq_0`,
  ];
  for (let i = 1; i < sortedScores.length; i++) {
    const prevParam = i + 1;
    const currParam = i + 2;
    segParts.push(
      `(SELECT COUNT(*) FROM attempts WHERE exam_id = ?1 AND counted = 1 AND score > ?${prevParam} AND score < ?${currParam}) AS seg_${i}`
    );
    segParts.push(
      `(SELECT COUNT(*) FROM attempts WHERE exam_id = ?1 AND counted = 1 AND score = ?${currParam}) AS eq_${i}`
    );
  }
  const lastParam = sortedScores.length + 1;
  segParts.push(
    `(SELECT COUNT(*) FROM attempts WHERE exam_id = ?1 AND counted = 1 AND score > ?${lastParam}) AS seg_tail`
  );

  const row = await db
    .prepare(`SELECT ${segParts.join(", ")}`)
    .bind(cleanExamId, ...sortedScores)
    .first<Record<string, number>>();

  const parsed: Array<{ score: number; below: number; equal: number }> = [];
  let running = 0;
  for (let i = 0; i < sortedScores.length; i++) {
    const below = running + Math.max(0, Number(row?.[`seg_${i}`] || 0));
    const equal = Math.max(0, Number(row?.[`eq_${i}`] || 0));
    parsed.push({ score: sortedScores[i], below, equal });
    running = below + equal;
  }
  const peerCount = running + Math.max(0, Number(row?.seg_tail || 0));
  for (const item of parsed) {
    out.set(item.score, finalizePercentile(peerCount, item.below, item.equal));
  }
  return out;
}

/**
 * Computes exact peer percentiles for one or more scores in the same exam using
 * chunked disjoint-segment COUNT(*) scans over `idx_attempts_exam_counted_score`.
 * Read-only callers coalesce concurrent identical lookups within the isolate;
 * fresh committed submissions MUST pass `bypassCoalesce: true`.
 */
export async function computePeerPercentilesForExam(
  db: Env["DB"],
  examId: string,
  scores: number[],
  options?: { bypassCoalesce?: boolean }
): Promise<Map<number, PeerPercentileResult>> {
  const result = new Map<number, PeerPercentileResult>();
  const cleanExamId = String(examId || "").trim();
  if (!cleanExamId || !Array.isArray(scores) || scores.length === 0) {
    return result;
  }
  const uniqueSet = new Set<number>();
  for (const raw of scores) {
    const norm = normalizePercentileScore(raw);
    if (norm !== null) uniqueSet.add(norm);
  }
  const sortedScores = Array.from(uniqueSet).sort((a, b) => a - b);
  if (sortedScores.length === 0) {
    return result;
  }

  const runChunk = (chunk: number[]): Promise<Map<number, PeerPercentileResult>> => {
    if (options?.bypassCoalesce) {
      return queryPercentileSegmentChunk(db, cleanExamId, chunk);
    }
    const key = `pct:${cleanExamId}:${chunk.join(",")}`;
    return runSingleFlight(key, () => queryPercentileSegmentChunk(db, cleanExamId, chunk), db);
  };

  const chunks: number[][] = [];
  for (let i = 0; i < sortedScores.length; i += MAX_PERCENTILE_SCORES_PER_QUERY) {
    chunks.push(sortedScores.slice(i, i + MAX_PERCENTILE_SCORES_PER_QUERY));
  }

  for (let i = 0; i < chunks.length; i += MAX_PERCENTILE_CONCURRENCY) {
    const slice = chunks.slice(i, i + MAX_PERCENTILE_CONCURRENCY);
    const sliceMaps = await Promise.all(slice.map((ch) => runChunk(ch)));
    for (const m of sliceMaps) {
      for (const [k, v] of m) {
        result.set(k, v);
      }
    }
  }
  return result;
}

export async function computePeerPercentile(
  db: Env["DB"],
  examId: string,
  score: number,
  options?: { bypassCoalesce?: boolean }
): Promise<PeerPercentileResult> {
  const normScore = normalizePercentileScore(score);
  if (normScore === null) {
    return { ...UNAVAILABLE_PERCENTILE };
  }
  const map = await computePeerPercentilesForExam(db, examId, [normScore], options);
  return map.get(normScore) || { ...UNAVAILABLE_PERCENTILE };
}

async function safeComputePostSettlementPercentile(
  db: Env["DB"],
  examId: string,
  score: number,
  options?: { bypassCoalesce?: boolean }
): Promise<PeerPercentileResult> {
  try {
    return await computePeerPercentile(db, examId, score, options);
  } catch (err: any) {
    console.warn("Post-settlement percentile computation failed", { name: err?.name || "error" });
    return { ...UNAVAILABLE_PERCENTILE };
  }
}

// POST /api/attempts/submit - Server-side trusted test grading & atomic submission
attemptRoutes.post("/submit", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const uid = user.uid;
  const db = c.env.DB;
  const body = await c.req.json().catch(() => ({}));

  const examId = String(body.examId || "").trim();
  const requestedExamName = String(body.examName || "Test").trim();
  const requestedCategory = String(body.category || "").trim();
  const displayName = String(body.displayName || user.displayName || "Student").trim();
  const clientAttemptId = String(
    body.clientAttemptId || body.sessionInstanceId || body.submitIdempotencyKey || ""
  ).trim();
  const rawAnswers: any[] = Array.isArray(body.answers) ? body.answers : [];

  const clientVersion = parseEveClientVersion(c.req.header("X-Eve-Client"));
  const isStrictClient = clientVersion >= 2;

  if (!examId || !Array.isArray(body.answers) || rawAnswers.length > EXAM_MAX_QUESTIONS || clientAttemptId.length > 100 || (isStrictClient && !clientAttemptId)) {
    return c.json({ success: false, error: "Invalid attempt payload" }, 400);
  }

  for (const item of rawAnswers) {
    if (!item || typeof item !== "object" || Array.isArray(item)) {
      return c.json({ success: false, error: "Each answer entry must be an object" }, 400);
    }
    if (typeof item.questionId !== "string" || !item.questionId.trim()) {
      return c.json({ success: false, error: "Each answer entry requires a non-empty questionId" }, 400);
    }
    if (item.selected !== undefined && item.selected !== null && typeof item.selected !== "string") {
      return c.json({ success: false, error: "Answer option must be a string" }, 400);
    }
  }

  if (body.expectedUid !== undefined && body.expectedUid !== null && typeof body.expectedUid !== "string") {
    return c.json({ success: false, error: "Invalid expectedUid" }, 400);
  }
  const expectedUid = typeof body.expectedUid === "string" ? body.expectedUid.trim() : "";
  if (expectedUid && expectedUid !== uid) {
    return c.json({ success: false, error: "Sign in as the student who started this attempt" }, 403);
  }

  const instCheck = resolveSessionInstanceBinding(
    body.sessionInstanceId,
    c.req.header("X-Eve-Session-Instance")
  );
  if (!instCheck.ok) {
    return c.json(
      { success: false, code: instCheck.code, error: instCheck.error },
      instCheck.code === "SESSION_INSTANCE_MISMATCH" ? 409 : 400
    );
  }
  const requestedSessionInstanceId = instCheck.value;

  let serverSessionId = "";
  // 1. Idempotency Check: if clientAttemptId (or exact requestedSessionInstanceId) exists, return cached result
  const cachedResult = async () => {
  if (clientAttemptId) {
    const existing = await db
      .prepare("SELECT * FROM attempts WHERE user_id = ? AND (client_attempt_id = ? OR (server_session_id != '' AND server_session_id = ?))")
      .bind(uid, clientAttemptId, requestedSessionInstanceId || serverSessionId || clientAttemptId)
      .first<AttemptRow>();

    if (existing) {
      if (existing.exam_id !== examId) return c.json({ success: false, error: "Attempt ID belongs to another test" }, 409);
      const existingServerSessionId = String(
        (existing as { server_session_id?: string | null }).server_session_id || ""
      ).trim();
      if (requestedSessionInstanceId && existingServerSessionId && existingServerSessionId !== requestedSessionInstanceId) {
        return c.json(
          {
            success: false,
            code: "SESSION_INSTANCE_MISMATCH",
            error: "Submitted session instance does not match the recorded attempt session.",
          },
          409
        );
      }
      const isExactClientMatch = existing.client_attempt_id === clientAttemptId;
      const isExactSessionReplay =
        Boolean(requestedSessionInstanceId) &&
        Boolean(existingServerSessionId) &&
        existingServerSessionId === requestedSessionInstanceId;
      const isLegacyEchoMatch =
        Boolean(existingServerSessionId) &&
        clientAttemptId === existingServerSessionId;
      const isActiveSessionPeer =
        !requestedSessionInstanceId &&
        Boolean(serverSessionId) &&
        Boolean(existingServerSessionId) &&
        serverSessionId === existingServerSessionId;
      if (!isExactClientMatch && !isExactSessionReplay && !isLegacyEchoMatch && !isActiveSessionPeer) {
        return c.json(
          {
            success: false,
            code: "ATTEMPT_PAYLOAD_CONFLICT",
            error: "Replay identity does not match the recorded attempt.",
          },
          409
        );
      }
      const { results: answers } = await db
        .prepare("SELECT * FROM attempt_answers WHERE attempt_id = ? ORDER BY question_number ASC")
        .bind(existing.id)
        .all<AttemptAnswerRow>();

      // Detect conflicting payloads sent under the exact same reused clientAttemptId.
      // Never overwrite or re-score the authoritative original result.
      // Note: concurrent devices sharing only server_session_id still receive the winner's result.
      if (existing.client_attempt_id === clientAttemptId && Array.isArray(answers)) {
        const storedMap = new Map<string, string>();
        let hasStoredNonBlank = false;
        for (const row of answers) {
          const qId = String(row.question_id || "").trim();
          const sel = String(row.selected || "").trim().toUpperCase();
          if (sel !== "") hasStoredNonBlank = true;
          storedMap.set(qId, sel);
        }
        const incomingMap = new Map<string, string>();
        let payloadConflict = false;
        const isLegacyEmptyLookup = rawAnswers.length === 0 && clientVersion < 2;
        if (!isLegacyEmptyLookup) {
          if (rawAnswers.length === 0 && hasStoredNonBlank) {
            payloadConflict = true;
          }
          if (!payloadConflict) {
            for (const item of rawAnswers) {
              const qId = String(item.questionId).trim();
              const sel = item.selected !== undefined && item.selected !== null ? String(item.selected).trim().toUpperCase() : "";
              if (incomingMap.has(qId) || !storedMap.has(qId) || storedMap.get(qId) !== sel) {
                payloadConflict = true;
                break;
              }
              incomingMap.set(qId, sel);
            }
          }
          if (!payloadConflict) {
            for (const [storedQid, storedSel] of storedMap.entries()) {
              // Omitted blanks are equivalent to ""; any omitted non-blank selection is a conflict.
              if (storedSel !== "" && incomingMap.get(storedQid) !== storedSel) {
                payloadConflict = true;
                break;
              }
            }
          }
        }
        if (payloadConflict) {
          return c.json(
            {
              success: false,
              code: "ATTEMPT_PAYLOAD_CONFLICT",
              error: "Attempt ID was already finalized with different answers.",
            },
            409
          );
        }
      }

      const cachedRules = existing.marking_rules_snapshot_json
        ? safeJsonParseObject(existing.marking_rules_snapshot_json)
        : null;
      const gatesForCached = user.isAdmin ? null : await getPremiumGates(db);
      let cachedExplanationsLocked = false;
      let cachedPaywall: PremiumRequiredPayload | undefined;
      if (!user.isAdmin && gatesForCached?.lockExplanations) {
        const cachedSourceExamId = parseAttemptKey(existing.exam_id).sourceExamId;
        const cachedAccess = await getPremiumAccess(db, uid, cachedSourceExamId, "explanations");
        if (!cachedAccess.hasAccess) {
          cachedExplanationsLocked = true;
          cachedPaywall = await buildPremiumRequiredPayload(db, {
            feature: "explanations",
            examId: cachedSourceExamId,
          });
        }
      }
      const cachedTutorAssisted = isTutorAssistedRow(existing);
      const cachedCounted = cachedTutorAssisted ? 0 : (existing.counted !== undefined ? existing.counted : 1);
      const cachedPercentile = cachedTutorAssisted
        ? { ...UNAVAILABLE_PERCENTILE }
        : await safeComputePostSettlementPercentile(db, existing.exam_id, existing.score);
      const cachedExplicitECount = (answers || []).reduce(
        (acc, a) => acc + (String(a.selected || "").trim().toUpperCase() === "E" ? 1 : 0),
        0
      );
      const cachedResolvedRules = cachedRules
        ? resolveCanonicalMarkingRules(cachedRules, { questionCount: existing.total || (answers || []).length || 1 })
        : null;
      const cachedEval = cachedResolvedRules
        ? evaluateAttemptRational(
            (answers || []).map((a) => ({ correctAnswer: a.correct, selected: a.selected })),
            cachedResolvedRules
          )
        : null;
      return c.json({
        success: true,
        data: {
          attemptId: existing.id,
          examId: existing.exam_id,
          examName: existing.exam_name,
          category: existing.category,
          displayName: existing.display_name,
          timestamp: existing.timestamp,
          score: existing.score,
          ...(cachedEval
            ? {
                maxScore: cachedEval.maxScore,
                positiveTotal: cachedEval.positiveTotal,
                wrongPenaltyTotal: cachedEval.wrongPenaltyTotal,
                explicitEPenaltyTotal: cachedEval.explicitEPenaltyTotal,
              }
            : {}),
          total: existing.total,
          correct: existing.correct,
          wrong: existing.wrong,
          unattempted: existing.unattempted,
          explicitECount: cachedExplicitECount,
          blankPenaltyTotal: Number(existing.blank_penalty_total || 0),
          unmarkedCount: Number(existing.unmarked_count || 0),
          disqualifiedBlankRule: Boolean(existing.disqualified_blank_rule),
          ...(cachedRules ? { markingRulesSnapshot: cachedRules } : {}),
          timeTakenSeconds: existing.time_taken_seconds || 0,
          counted: cachedCounted,
          tutorAssisted: cachedTutorAssisted,
          percentile: cachedPercentile.percentile,
          peerCount: cachedPercentile.peerCount,
          percentileReady: cachedPercentile.percentileReady,
          explanationsLocked: cachedExplanationsLocked,
          replayed: true,
          clientAttemptId: existing.client_attempt_id || "",
          serverSessionId: existingServerSessionId,
          ...(cachedPaywall ? { paywall: cachedPaywall } : {}),
          answers: (answers || []).map((a) => {
            const ansObj = {
              questionId: a.question_id,
              number: a.question_number,
              questionText: a.question_text,
              selected: a.selected,
              selectedText: a.selected_text,
              correct: a.correct,
              correctText: a.correct_text,
              explanation: a.explanation,
              isBookmarked: Boolean(a.is_bookmarked),
              topic: a.topic,
              questionTextHi: a.question_text_hi,
              selectedTextHi: a.selected_text_hi,
              correctTextHi: a.correct_text_hi,
              explanationHi: a.explanation_hi,
              timeTakenSeconds: a.time_taken_seconds || 0,
            };
            return cachedExplanationsLocked ? stripLockedExplanationFields(ansObj) : ansObj;
          }),
        },
      });
    }
  }

    return null;
  };
  const cached = await cachedResult();
  if (cached) return cached;

  const isPractice = Boolean(body.practice);
  const lockKey = `${uid}_${examId}`;

  const { sourceExamId, generatedTestId } = parseAttemptKey(examId);

  const sessionId = `${uid}_${examId}`;
  const session = !isPractice
    ? await db.prepare("SELECT * FROM attempt_sessions WHERE id = ?").bind(sessionId).first<AttemptSessionRow>()
    : null;
  serverSessionId = !isPractice ? (session?.session_instance_id || "") : "";
  if (serverSessionId) {
    const confirmed = await cachedResult();
    if (confirmed) return confirmed;
  }

  // R5: Strictly bind non-practice submissions to the active server session instance.
  if (!isPractice && session) {
    if (!isActiveSessionStatus(session.status)) {
      return c.json(
        {
          success: false,
          code: "SESSION_INVALID",
          error: "This test session is no longer active.",
        },
        409
      );
    }
    if (serverSessionId) {
      if (requestedSessionInstanceId && requestedSessionInstanceId !== serverSessionId) {
        return c.json(
          {
            success: false,
            code: "SESSION_INSTANCE_MISMATCH",
            error: "This submission does not match the active server test session instance. Your answers were preserved and not applied to any other session.",
          },
          409
        );
      }
      if (clientVersion >= 3 && !requestedSessionInstanceId) {
        return c.json(
          {
            success: false,
            code: "SESSION_INSTANCE_REQUIRED",
            error: "Explicit sessionInstanceId is required to submit this session.",
          },
          409
        );
      }
      if (clientVersion < 3 && !requestedSessionInstanceId && clientAttemptId !== serverSessionId) {
        return c.json(
          {
            success: false,
            code: "SESSION_INSTANCE_REQUIRED",
            error: "Explicit sessionInstanceId is required to submit this session.",
          },
          409
        );
      }
    }
  }

  const examRow = await db
    .prepare("SELECT * FROM exams WHERE id = ?")
    .bind(sourceExamId)
    .first<ExamRow>();

  if (!user.isAdmin && examRow && Number((examRow as any).deleted_at || 0) > 0 && (isPractice || !session)) {
    return c.json({ success: false, error: "Exam is not available" }, 403);
  }
  if (!user.isAdmin && (isPractice || !session) && examRow && !(await isExamRowVisibleToStudents(db, examRow))) {
    return c.json({ success: false, error: "Exam is not available" }, 403);
  }

  const accessRule = resolveExamAccessRule(examRow);
  const freeMockLimit = Math.max(0, Number(examRow?.free_mock_limit || 0));

  const submitGeneratedRow = generatedTestId
    ? await db
        .prepare("SELECT * FROM generated_tests WHERE id = ? LIMIT 1")
        .bind(generatedTestId)
        .first<GeneratedTestRow>()
    : null;
  if (generatedTestId && !submitGeneratedRow) {
    return c.json({ success: false, error: "Generated test not found" }, 400);
  }
  if (submitGeneratedRow && submitGeneratedRow.exam_id !== sourceExamId) {
    return c.json({ success: false, error: "Test does not belong to specified exam" }, 400);
  }

  const submitTestKind = submitGeneratedRow
    ? normalizeTestKind(submitGeneratedRow.test_kind, submitGeneratedRow.topic_id)
    : isPractice && body.pyqYear
    ? "pyq"
    : isPractice && body.topic
    ? "topic"
    : "full";

  // Authoritative exam name & category (never blindly trust caller-supplied metadata when DB rows exist)
  const examName = String(
    submitGeneratedRow?.title || (examRow as any)?.name || (examRow as any)?.title || requestedExamName || "Test"
  ).trim();
  const category = String(
    (examRow as any)?.category || requestedCategory || ""
  ).trim();

  // R4: Enforce visibility, module toggle, and entitlement rules for ALL practice requests
  // (session presence must never bypass authorization for practice).
  if (isPractice) {
    if (!generatedTestId) {
      const hasTopic = typeof body.topic === "string" && body.topic.trim().length > 0;
      const parsedYear = body.pyqYear !== undefined && body.pyqYear !== null ? parseInt(String(body.pyqYear), 10) : NaN;
      const hasPyqYear = Number.isInteger(parsedYear) && parsedYear > 0;
      if (!hasTopic && !hasPyqYear) {
        return c.json(
          {
            success: false,
            code: "PRACTICE_SCOPE_REQUIRED",
            error: "Practice requests require an authorized generated test, topic, or PYQ year.",
          },
          400
        );
      }
      if (rawAnswers.length === 0) {
        return c.json({ success: false, error: "Practice submission requires at least one answer." }, 400);
      }
      if (!examRow && !user.isAdmin) {
        return c.json({ success: false, error: "Exam not found" }, 404);
      }
    }
    if (!user.isAdmin) {
      if (!examRow || !(await isExamRowVisibleToStudents(db, examRow))) {
        return c.json({ success: false, error: "Exam is not available" }, 403);
      }
      if (submitGeneratedRow) {
        if (
          !["live", "published"].includes(submitGeneratedRow.status) ||
          (submitGeneratedRow.available_from || 0) > Date.now()
        ) {
          return c.json({ success: false, error: "Test is not available" }, 403);
        }
      }
      if (
        (submitTestKind === "full" && examRow.enable_full_tests === 0) ||
        (submitTestKind === "topic" && examRow.enable_topic_tests === 0) ||
        (submitTestKind === "pyq" && examRow.enable_pyq_tests === 0)
      ) {
        return c.json({ success: false, code: "MODULE_DISABLED", error: "This test module is disabled for this exam." }, 403);
      }
      // Full mock practice is allowed ONLY for authorized bookmark/mistake revision of
      // questions the student both bookmarked and previously submitted.
      if (submitGeneratedRow && submitTestKind === "full") {
        const submittedQuestionIds = rawAnswers.map((a) => String(a?.questionId || "").trim()).filter(Boolean);
        const authorizedRevision = await hasAuthorizedBookmarkRevisionAccess(
          db,
          uid,
          examId,
          sourceExamId,
          submittedQuestionIds
        );
        if (!authorizedRevision) {
          return c.json(
            {
              success: false,
              code: "PRACTICE_UNAUTHORIZED",
              error: "Practice mode is not authorized for these questions.",
            },
            403
          );
        }
      }
    }
  }

  // Enforce access rule & attempt limit (never block submission of an existing in-progress non-practice session)
  const submitAllowance = await evaluateStudentAttemptAllowance(
    db,
    uid,
    examId,
    Boolean(user.isAdmin),
    accessRule,
    freeMockLimit,
    sourceExamId,
    submitTestKind,
    Boolean(!isPractice && session)
  );
  if (!submitAllowance.allowed) {
    if (submitAllowance.denyPayload) {
      return c.json(submitAllowance.denyPayload, submitAllowance.denyStatus || 403);
    }
    return c.json(
      {
        success: false,
        code: submitAllowance.denyCode || "ATTEMPT_LIMIT_REACHED",
        error: submitAllowance.denyError || `You have reached the maximum limit of ${submitAllowance.baseFreeAttemptLimit} attempts for this test.`,
      },
      submitAllowance.denyStatus || 409
    );
  }


  // 3. Build EXPECTED question set
  type ExpectedQ = {
    id: string;
    questionText: string;
    questionTextHi: string;
    optionA: string;
    optionB: string;
    optionC: string;
    optionD: string;
    optionAHi: string;
    optionBHi: string;
    optionCHi: string;
    optionDHi: string;
    correctAnswer: string;
    explanation: string;
    explanationHi: string;
    topic: string;
    defaultNumber: number;
  };

  const expectedQuestions: ExpectedQ[] = [];
  const expectedMap = new Map<string, ExpectedQ>();

  if (!isPractice && session?.questions_json && session.questions_json !== '[]') {
    let snapshot: any[];
    try { snapshot = JSON.parse(session.questions_json); if (!Array.isArray(snapshot)) throw new Error(); }
    catch { return c.json({ success: false, error: "The saved test session needs administrator repair" }, 409); }
    snapshot.forEach((q, index) => {
      const entry: ExpectedQ = {
        id: q.id, defaultNumber: index + 1,
        questionText: q.questionText || q.question_text || '', questionTextHi: q.questionTextHi || q.question_text_hi || '',
        optionA: q.optionA || q.option_a || '', optionB: q.optionB || q.option_b || '',
        optionC: q.optionC || q.option_c || '', optionD: q.optionD || q.option_d || '',
        optionAHi: q.optionAHi || q.option_a_hi || '', optionBHi: q.optionBHi || q.option_b_hi || '',
        optionCHi: q.optionCHi || q.option_c_hi || '', optionDHi: q.optionDHi || q.option_d_hi || '',
        correctAnswer: String(q.correctAnswer || q.correct_answer || '').toUpperCase(),
        explanation: q.explanation || '', explanationHi: q.explanationHi || q.explanation_hi || '', topic: q.topic || '',
      };
      expectedQuestions.push(entry); expectedMap.set(entry.id, entry);
    });
  } else if (submitGeneratedRow) {
    if (!user.isAdmin && (isPractice || !session) && (!['live', 'published'].includes(submitGeneratedRow.status) || (submitGeneratedRow.available_from || 0) > Date.now())) {
      return c.json({ success: false, error: "Test is not available" }, 403);
    }

    let parsedQuestions: any[] = [];
    try {
      parseAndValidateQuestions(submitGeneratedRow.questions_json);
      const extracted = extractQuestionsListFromJson(submitGeneratedRow.questions_json);
      if (!extracted) throw new Error();
      parsedQuestions = extracted;
    } catch { return c.json({ success: false, error: "Test questions require administrator repair" }, 409); }

    parsedQuestions.forEach((q, idx) => {
      const qId = canonicalGeneratedQuestionId(generatedTestId!, idx);
      const entry: ExpectedQ = {
        id: qId,
        questionText: q.question_text || q.questionText || "",
        questionTextHi: q.question_text_hi || q.questionTextHi || "",
        optionA: q.option_a || q.optionA || "",
        optionB: q.option_b || q.optionB || "",
        optionC: q.option_c || q.optionC || "",
        optionD: q.option_d || q.optionD || "",
        optionAHi: q.option_a_hi || q.optionAHi || "",
        optionBHi: q.option_b_hi || q.optionBHi || "",
        optionCHi: q.option_c_hi || q.optionCHi || "",
        optionDHi: q.option_d_hi || q.optionDHi || "",
        correctAnswer: String(q.correct_answer || q.correctAnswer || "").toUpperCase(),
        explanation: String(q.explanation || ""),
        explanationHi: String(q.explanation_hi || q.explanationHi || ""),
        topic: String(q.topic || ""),
        defaultNumber: idx + 1,
      };
      expectedQuestions.push(entry);
      expectedMap.set(qId, entry);
    });
  } else if (isPractice) {
    const requestedQuestionIds = Array.from(
      new Set(rawAnswers.map((a) => String(a?.questionId || "").trim()).filter(Boolean))
    ).slice(0, EXAM_MAX_QUESTIONS);
    let qSql = "SELECT * FROM questions WHERE exam_id = ? AND id IN (SELECT value FROM json_each(?))";
    const qParams: any[] = [sourceExamId, JSON.stringify(requestedQuestionIds)];

    if (body.topic) {
      qSql += " AND (is_pyq = 0 OR is_pyq IS NULL) AND LOWER(TRIM(topic)) = LOWER(TRIM(?))";
      qParams.push(String(body.topic).trim());
    } else if (body.pyqYear) {
      qSql += " AND is_pyq = 1 AND pyq_year = ?";
      qParams.push(parseInt(String(body.pyqYear), 10));
      if (body.pyqPaper) {
        qSql += " AND LOWER(TRIM(pyq_paper)) = LOWER(TRIM(?))";
        qParams.push(String(body.pyqPaper).trim());
      }
    }
    qSql += ` LIMIT ${EXAM_MAX_QUESTIONS}`;

    const { results: dbQs } = await db.prepare(qSql).bind(...qParams).all<QuestionRow>();
    (dbQs || []).forEach((q, idx) => {
      const entry: ExpectedQ = {
        id: q.id,
        questionText: q.question_text,
        questionTextHi: q.question_text_hi || "",
        optionA: q.option_a,
        optionB: q.option_b,
        optionC: q.option_c,
        optionD: q.option_d,
        optionAHi: q.option_a_hi || "",
        optionBHi: q.option_b_hi || "",
        optionCHi: q.option_c_hi || "",
        optionDHi: q.option_d_hi || "",
        correctAnswer: String(q.correct_answer || "").toUpperCase(),
        explanation: q.explanation || "",
        explanationHi: q.explanation_hi || "",
        topic: q.topic || "",
        defaultNumber: idx + 1,
      };
      expectedQuestions.push(entry);
      expectedMap.set(q.id, entry);
    });
  } else {
    // Plain non-practice mock test with no frozen session snapshot:
    // Never infer historical paper membership from cardinality (dbQs.length === target)
    // or from caller-supplied generated question IDs (e.g. lq_0) or latest generated test.
    const rawFallbackTarget = examRow?.question_count;
    const fallbackTarget = typeof rawFallbackTarget === "number" ? rawFallbackTarget : Number(rawFallbackTarget);
    if (!Number.isInteger(fallbackTarget) || fallbackTarget < EXAM_MIN_QUESTIONS || fallbackTarget > EXAM_MAX_QUESTIONS) {
      return c.json(
        {
          success: false,
          code: "INVALID_EXAM_QUESTION_COUNT",
          error: "Test question count configuration is invalid and requires administrator repair.",
        },
        409
      );
    }
    return c.json(
      {
        success: false,
        code: "SESSION_SNAPSHOT_MISSING",
        error: session
          ? "Saved test session is missing its authoritative question snapshot and cannot be scored safely. Your answers are preserved for administrator repair."
          : "No active test session snapshot was found for this paper. Your answers are preserved and require administrator review.",
      },
      409
    );
  }

  if (expectedQuestions.some((q) => !VALID_CORRECT_OPTIONS.has(q.correctAnswer))) return c.json({ success: false, error: "Test has an invalid answer key. Contact an administrator." }, 409);

  // Resolve immutable marking rules snapshot:
  // If session already froze marking_rules_snapshot_json at /start, honor that exact snapshot.
  // Else preserve legacy session.negative_marking_value (while still applying generated-test rules)
  // or compute canonically from current exam + generated-test config.
  let effectiveRules: CanonicalMarkingRules;
  if (session?.marking_rules_snapshot_json && session.marking_rules_snapshot_json.trim() !== "") {
    const parsedSnapshot = safeJsonParseObject(session.marking_rules_snapshot_json);
    if (!parsedSnapshot) {
      return c.json(
        {
          success: false,
          code: "INVALID_SESSION_MARKING_SNAPSHOT",
          error: "Saved test session marking rules could not be read safely and require administrator repair.",
        },
        409
      );
    }
    effectiveRules = resolveCanonicalMarkingRules(parsedSnapshot, {
      questionCount: expectedQuestions.length || Number(examRow?.question_count || 100),
    });
  } else if (session && typeof session.negative_marking_value === "number") {
    const legacyRes = resolveEffectiveMarkingRulesWithStatus(
      examRow,
      submitGeneratedRow,
      expectedQuestions.length || Number(examRow?.question_count || 100)
    );
    if (!legacyRes.ok) {
      return c.json({ success: false, code: legacyRes.code, error: legacyRes.error }, 409);
    }
    effectiveRules = legacyRes.rules;
    const resolvedWrongVal = effectiveRules.wrongPenaltyDen > 0
      ? effectiveRules.wrongPenaltyNum / effectiveRules.wrongPenaltyDen
      : 0;
    if (Math.abs(resolvedWrongVal - session.negative_marking_value) > 0.001) {
      const legacyParsed = parseRationalInput(Math.max(0, session.negative_marking_value), { allowZero: true, maxRatio: 5 });
      if (!legacyParsed) {
        return c.json(
          {
            success: false,
            code: "INVALID_SESSION_MARKING_SNAPSHOT",
            error: "Historical session negative marking value is invalid and requires administrator repair.",
          },
          409
        );
      }
      effectiveRules = {
        ...effectiveRules,
        wrongPenaltyNum: legacyParsed.num,
        wrongPenaltyDen: legacyParsed.den,
        wrongPenaltyText: legacyParsed.num === 0 ? "0" : legacyParsed.text,
      };
    }
  } else {
    const rulesRes = resolveEffectiveMarkingRulesWithStatus(
      examRow,
      submitGeneratedRow,
      expectedQuestions.length || 100
    );
    if (!rulesRes.ok) {
      return c.json({ success: false, code: rulesRes.code, error: rulesRes.error }, 409);
    }
    effectiveRules = rulesRes.rules;
  }
  const markingRulesSnapshotJson = JSON.stringify(effectiveRules);
  const allowedStudentOptions = effectiveRules.omrFifthOptionEnabled ? VALID_OMR_OPTIONS : VALID_CORRECT_OPTIONS;

  // Filter student picks against expected question set
  const submittedPicksMap = new Map<
    string,
    { number: number; selected: string; isBookmarked: boolean; timeTakenSeconds: number }
  >();

  for (const a of rawAnswers) {
    const qId = String(a?.questionId || "").trim();
    if (!qId || !expectedMap.has(qId) || submittedPicksMap.has(qId)) return c.json({ success: false, error: "Unknown or duplicate question ID" }, 400);

    const selectedRaw = String(a?.selected || "").trim().toUpperCase();
    if (selectedRaw) {
      if (selectedRaw === "E" && !effectiveRules.omrFifthOptionEnabled) {
        return c.json({ success: false, error: "Option E is only enabled for OMR 5th-option exams" }, 400);
      }
      if (!allowedStudentOptions.has(selectedRaw)) {
        return c.json({ success: false, error: "Invalid answer option" }, 400);
      }
    }
    const timeTaken = Math.max(0, Math.min(7200, parseInt(a?.timeTakenSeconds, 10) || 0));

    submittedPicksMap.set(qId, {
      number: expectedMap.get(qId)!.defaultNumber,
      selected: allowedStudentOptions.has(selectedRaw) ? selectedRaw : "",
      isBookmarked: Boolean(a?.isBookmarked),
      timeTakenSeconds: timeTaken,
    });
  }

  if (expectedMap.size === 0) {
    return c.json({ success: false, error: "No questions found for this exam" }, 400);
  }

  if (rawAnswers.length > 0 && submittedPicksMap.size === 0) {
    return c.json({ success: false, error: "No valid answers in payload" }, 400);
  }

  if (!isPractice && !user.isAdmin && !session) return c.json({ success: false, error: "No active session. Reopen the test before submitting." }, 409);

  // 4. Timing & Counted logic

  const limitSeconds = session
    ? session.time_limit_seconds
    : resolveEffectiveTestDuration(
        examRow?.time_limit_minutes,
        submitGeneratedRow?.time_limit_minutes,
        effectiveRules
      ).effectiveTimeLimitSeconds;

  const clampTimeMax = limitSeconds > 0 ? limitSeconds : 7200;

  let tutorAssisted = !isPractice && isTutorAssistedRow(session);
  let counted = 1;
  let attemptTimeTakenSeconds = 0;
  const now = Date.now();

  if (isPractice) {
    counted = 0;
    // Practice: sum of individual pick times clamped
    let totalPicksTime = 0;
    for (const pick of submittedPicksMap.values()) {
      totalPicksTime += Math.min(clampTimeMax, pick.timeTakenSeconds);
    }
    attemptTimeTakenSeconds = totalPicksTime;
  } else if (tutorAssisted) {
    counted = 0;
    attemptTimeTakenSeconds = session
      ? Math.max(0, Math.min(clampTimeMax, computeActiveElapsedSeconds(session, now)))
      : 0;
  } else if (user.isAdmin) {
    counted = 1;
    if (session) {
      attemptTimeTakenSeconds = Math.max(0, Math.min(clampTimeMax, computeActiveElapsedSeconds(session, now)));
    } else {
      let totalPicksTime = 0;
      for (const pick of submittedPicksMap.values()) {
        totalPicksTime += Math.min(clampTimeMax, pick.timeTakenSeconds);
      }
      attemptTimeTakenSeconds = totalPicksTime;
    }
  } else {
    // Non-practice student
    if (!session) {
      counted = 0;
      let totalPicksTime = 0;
      for (const pick of submittedPicksMap.values()) {
        totalPicksTime += Math.min(clampTimeMax, pick.timeTakenSeconds);
      }
      attemptTimeTakenSeconds = totalPicksTime;
    } else {
      const activeElapsedSeconds = computeActiveElapsedSeconds(session, now);
      attemptTimeTakenSeconds = Math.max(0, Math.min(clampTimeMax, activeElapsedSeconds));

      if (session.time_limit_seconds > 0 && activeElapsedSeconds > session.time_limit_seconds + 60) {
        counted = 0; // Exceeded grace period on active test time
      } else {
        counted = 1;
      }
    }
  }

  // 5. Evaluate answers
  // For non-practice: total = size of EXPECTED set (missing questions count as unattempted)
  // For practice: total = number of valid picks submitted
  const questionsToEvaluate: Array<{ q: ExpectedQ; pick?: { number: number; selected: string; isBookmarked: boolean; timeTakenSeconds: number } }> = [];

  if (isPractice) {
    for (const [qId, pick] of submittedPicksMap.entries()) {
      const q = expectedMap.get(qId)!;
      questionsToEvaluate.push({ q, pick });
    }
  } else {
    for (const q of expectedQuestions) {
      const pick = submittedPicksMap.get(q.id);
      questionsToEvaluate.push({ q, pick });
    }
  }

  const answersData: Array<{
    questionId: string;
    number: number;
    questionText: string;
    selected: string;
    selectedText: string;
    correct: string;
    correctText: string;
    explanation: string;
    isBookmarked: boolean;
    topic: string;
    questionTextHi: string;
    selectedTextHi: string;
    correctTextHi: string;
    explanationHi: string;
    timeTakenSeconds: number;
  }> = [];

  for (let i = 0; i < questionsToEvaluate.length; i++) {
    const { q, pick } = questionsToEvaluate[i];
    const selected = pick ? pick.selected : "";
    const isBookmarked = pick ? pick.isBookmarked : false;
    const timeTaken = pick ? Math.min(clampTimeMax, pick.timeTakenSeconds) : 0;
    const number = pick && pick.number > 0 ? pick.number : i + 1;

    const isExplicitE = selected === "E";
    const selectedTextVal = isExplicitE
      ? "Question Not Attempted"
      : selected
      ? questionOptionText(q, selected)
      : "";
    const selectedTextHiVal = isExplicitE
      ? "प्रश्न अनुत्तरित"
      : selected
      ? questionOptionTextHi(q, selected)
      : "";

    answersData.push({
      questionId: q.id,
      number,
      questionText: q.questionText,
      selected,
      selectedText: selectedTextVal,
      correct: q.correctAnswer,
      correctText: questionOptionText(q, q.correctAnswer),
      explanation: q.explanation,
      isBookmarked,
      topic: q.topic,
      questionTextHi: q.questionTextHi,
      selectedTextHi: selectedTextHiVal,
      correctTextHi: questionOptionTextHi(q, q.correctAnswer),
      explanationHi: q.explanationHi,
      timeTakenSeconds: timeTaken,
    });
  }

  const rationalEval = evaluateAttemptRational(
    answersData.map((a) => ({ correctAnswer: a.correct, selected: a.selected })),
    effectiveRules
  );
  const total = rationalEval.total;
  const correct = rationalEval.correct;
  const wrong = rationalEval.wrong;
  const unattempted = rationalEval.unattempted;
  const score = rationalEval.score;
  const maxScore = rationalEval.maxScore;
  const blankPenaltyTotal = rationalEval.blankPenaltyTotal;
  const unmarkedCount = rationalEval.unmarkedCount;
  const explicitECount = rationalEval.explicitECount;
  const disqualifiedBlankRule = rationalEval.disqualifiedBlankRule;
  const storedAnswers = answersData.map((answer) => ({ ...answer, id: crypto.randomUUID(), isBookmarked: answer.isBookmarked ? 1 : 0 }));
  const storedAnswerChunks = buildChunkedJsonPayloads(storedAnswers, MAX_D1_BOUND_UTF8_BYTES);
  if (storedAnswerChunks === null) {
    return c.json(
      {
        success: false,
        code: "PAPER_TOO_LARGE",
        error: "Submission payload exceeds safe storage limits. Your answers remain preserved for review.",
      },
      409
    );
  }
  const questionStats = answersData.map((answer) => {
    const isExplE = answer.selected === "E";
    return {
      key: `${examId}_${answer.questionId}`,
      questionId: answer.questionId,
      number: answer.number,
      questionText: answer.questionText,
      topic: answer.topic,
      isCorrect: answer.selected !== "" && !isExplE && answer.selected === answer.correct ? 1 : 0,
      isWrong: answer.selected !== "" && !isExplE && answer.selected !== answer.correct ? 1 : 0,
      isUnattempted: answer.selected === "" || isExplE ? 1 : 0,
      timeTakenSeconds: answer.timeTakenSeconds,
    };
  });
  let questionStatsChunks: string[] | null = null;
  if (counted === 1) {
    questionStatsChunks = buildChunkedJsonPayloads(questionStats, MAX_D1_BOUND_UTF8_BYTES);
    if (questionStatsChunks === null) {
      return c.json(
        {
          success: false,
          code: "PAPER_TOO_LARGE",
          error: "Analytics payload exceeds safe storage limits. Your answers remain preserved for review.",
        },
        409
      );
    }
  }

  const attemptCols = await getTableColumns(db, "attempts");
  const sessionColsForSubmit = await getTableColumns(db, "attempt_sessions");
  const hasSnapshotAttempts = attemptCols.has("marking_rules_snapshot_json");
  const hasTutorAttempts = attemptCols.has("tutor_assisted");
  const hasTutorSession = sessionColsForSubmit.has("tutor_assisted");
  const attemptInsertedGuardSql = "EXISTS (SELECT 1 FROM attempts WHERE id = ?)";
  const sessionStillMatchesBinds = session
    ? serverSessionId
      ? [sessionId, serverSessionId]
      : [sessionId]
    : [];

  let attemptId = "";
  let insertedRow: { id: string } | null = null;
  for (let attemptPass = 0; attemptPass < 2; attemptPass++) {
    attemptId = crypto.randomUUID();
    const tutorGuardClause = hasTutorSession ? ` AND tutor_assisted = ${tutorAssisted ? 1 : 0}` : "";
    const sessionStillMatchesSql = session
      ? serverSessionId
        ? `EXISTS (SELECT 1 FROM attempt_sessions WHERE id = ? AND session_instance_id = ?${tutorGuardClause})`
        : `EXISTS (SELECT 1 FROM attempt_sessions WHERE id = ? AND (session_instance_id = '' OR session_instance_id IS NULL)${tutorGuardClause})`
      : "1 = 1";
    const batchStatements: D1PreparedStatement[] = [];

    // 1. Insert attempt FIRST, atomically gated on the exact session instance AND tutor_assisted state.
    // If the session was reset/replaced/consumed or flipped to tutor_assisted=1 between read and batch,
    // 0 rows are inserted and every downstream side effect below is gated on attemptInsertedGuardSql.
    const tutorVal = tutorAssisted ? 1 : 0;
    batchStatements.push(
      hasSnapshotAttempts && hasTutorAttempts
        ? db
            .prepare(
              `INSERT INTO attempts (
                 id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted,
                 timestamp, time_taken_seconds, client_attempt_id, counted, server_session_id,
                 marking_rules_snapshot_json, blank_penalty_total, unmarked_count, disqualified_blank_rule, tutor_assisted
               ) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                 FROM (SELECT 1) WHERE ${sessionStillMatchesSql}`
            )
            .bind(
              attemptId,
              uid,
              displayName,
              examId,
              examName,
              category,
              score,
              total,
              correct,
              wrong,
              unattempted,
              now,
              attemptTimeTakenSeconds,
              clientAttemptId,
              counted,
              serverSessionId,
              markingRulesSnapshotJson,
              blankPenaltyTotal,
              unmarkedCount,
              disqualifiedBlankRule ? 1 : 0,
              tutorVal,
              ...sessionStillMatchesBinds
            )
        : hasSnapshotAttempts
        ? db
            .prepare(
              `INSERT INTO attempts (
                 id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted,
                 timestamp, time_taken_seconds, client_attempt_id, counted, server_session_id,
                 marking_rules_snapshot_json, blank_penalty_total, unmarked_count, disqualified_blank_rule
               ) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                 FROM (SELECT 1) WHERE ${sessionStillMatchesSql}`
            )
            .bind(
              attemptId,
              uid,
              displayName,
              examId,
              examName,
              category,
              score,
              total,
              correct,
              wrong,
              unattempted,
              now,
              attemptTimeTakenSeconds,
              clientAttemptId,
              counted,
              serverSessionId,
              markingRulesSnapshotJson,
              blankPenaltyTotal,
              unmarkedCount,
              disqualifiedBlankRule ? 1 : 0,
              ...sessionStillMatchesBinds
            )
        : db
            .prepare(
              `INSERT INTO attempts (id, user_id, display_name, exam_id, exam_name, category, score, total, correct, wrong, unattempted, timestamp, time_taken_seconds, client_attempt_id, counted, server_session_id)
               SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
               FROM (SELECT 1) WHERE ${sessionStillMatchesSql}`
            )
            .bind(
              attemptId,
              uid,
              displayName,
              examId,
              examName,
              category,
              score,
              total,
              correct,
              wrong,
              unattempted,
              now,
              attemptTimeTakenSeconds,
              clientAttemptId,
              counted,
              serverSessionId,
              ...sessionStillMatchesBinds
            )
    );

    // 2. Consume bonus attempt / write lock ONLY for non-practice, non-assisted submissions
    if (!isPractice && !tutorAssisted && !user.isAdmin && !submitAllowance.isPremium) {
      if ((accessRule !== "free" || submitAllowance.completedSinceReset >= submitAllowance.baseFreeAttemptLimit) && submitAllowance.nextBonusId) {
        batchStatements.push(
          db
            .prepare(
              `UPDATE user_bonus_attempts SET consumed_count = consumed_count + 1
               WHERE id = ? AND reversed_at IS NULL AND consumed_count < delta AND ${attemptInsertedGuardSql}`
            )
            .bind(submitAllowance.nextBonusId, attemptId)
        );
      }
      if (submitAllowance.remainingBeforeSubmit - 1 <= 0) {
        batchStatements.push(
          db
            .prepare(
              `INSERT INTO attempt_locks (id, user_id, exam_id, timestamp, source)
               SELECT ?, ?, ?, ?, ? FROM (SELECT 1) WHERE ${attemptInsertedGuardSql}
               ON CONFLICT(id) DO UPDATE SET timestamp = excluded.timestamp, source = excluded.source`
            )
            .bind(lockKey, uid, examId, now, "submit", attemptId)
        );
      }
    }

    // 3. Remove session row strictly matching the session instance we scored against (and only if attempt inserted)
    if (session) {
      if (serverSessionId) {
        batchStatements.push(
          db
            .prepare(`DELETE FROM attempt_sessions WHERE id = ? AND session_instance_id = ? AND ${attemptInsertedGuardSql}`)
            .bind(sessionId, serverSessionId, attemptId)
        );
      } else {
        batchStatements.push(
          db
            .prepare(`DELETE FROM attempt_sessions WHERE id = ? AND (session_instance_id = '' OR session_instance_id IS NULL) AND ${attemptInsertedGuardSql}`)
            .bind(sessionId, attemptId)
        );
      }
    }

    // 4. Chunked JSON set inserts stay strictly under D1's 2MB bound-string limit inside the SAME atomic batch.
    for (const chunkJson of storedAnswerChunks) {
      batchStatements.push(db.prepare(`INSERT INTO attempt_answers (
        id, attempt_id, question_id, question_number, question_text, selected, selected_text,
        correct, correct_text, explanation, is_bookmarked, topic,
        question_text_hi, selected_text_hi, correct_text_hi, explanation_hi, time_taken_seconds
      ) SELECT json_extract(value, '$.id'), ?, json_extract(value, '$.questionId'),
        json_extract(value, '$.number'), json_extract(value, '$.questionText'), json_extract(value, '$.selected'),
        json_extract(value, '$.selectedText'), json_extract(value, '$.correct'), json_extract(value, '$.correctText'),
        json_extract(value, '$.explanation'), json_extract(value, '$.isBookmarked'), json_extract(value, '$.topic'),
        json_extract(value, '$.questionTextHi'), json_extract(value, '$.selectedTextHi'), json_extract(value, '$.correctTextHi'),
        json_extract(value, '$.explanationHi'), json_extract(value, '$.timeTakenSeconds') FROM json_each(?)
        WHERE ${attemptInsertedGuardSql}`).bind(attemptId, chunkJson, attemptId));
    }

    // 5. Leaderboard, overall, and analytics ONLY when counted = 1 AND attempt row was inserted
    if (counted === 1 && questionStatsChunks) {
      const lbKey = `${examId}_${uid}`;
      batchStatements.push(
        db
          .prepare(
            `INSERT INTO leaderboard (id, user_id, exam_id, exam_name, category, display_name, score, total, timestamp, time_taken_seconds)
             SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ? FROM (SELECT 1) WHERE ${attemptInsertedGuardSql}
             ON CONFLICT(id) DO UPDATE SET
               time_taken_seconds = CASE
                 WHEN excluded.score > leaderboard.score THEN excluded.time_taken_seconds
                 WHEN excluded.score = leaderboard.score AND (leaderboard.time_taken_seconds = 0 OR excluded.time_taken_seconds < leaderboard.time_taken_seconds) THEN excluded.time_taken_seconds
                 ELSE leaderboard.time_taken_seconds END,
               score = CASE WHEN excluded.score > leaderboard.score THEN excluded.score ELSE leaderboard.score END,
               total = CASE
                 WHEN excluded.score > leaderboard.score THEN excluded.total
                 WHEN excluded.score = leaderboard.score AND (leaderboard.time_taken_seconds = 0 OR excluded.time_taken_seconds < leaderboard.time_taken_seconds) THEN excluded.total
                 ELSE leaderboard.total END,
               display_name = excluded.display_name,
               timestamp = CASE
                 WHEN excluded.score > leaderboard.score THEN excluded.timestamp
                 WHEN excluded.score = leaderboard.score AND (leaderboard.time_taken_seconds = 0 OR excluded.time_taken_seconds < leaderboard.time_taken_seconds) THEN excluded.timestamp
                 ELSE leaderboard.timestamp END`
          )
          .bind(lbKey, uid, examId, examName, category, displayName, score, total, now, attemptTimeTakenSeconds, attemptId)
      );

      batchStatements.push(
        db
          .prepare(
            `INSERT INTO overall_leaderboard (user_id, display_name, score, total_score, total, tests_taken, total_correct, accuracy, timestamp)
             SELECT ?, ?, ?, ?, ?, 1, ?, ?, ? FROM (SELECT 1) WHERE ${attemptInsertedGuardSql}
             ON CONFLICT(user_id) DO UPDATE SET
               display_name = excluded.display_name,
               score = ROUND(overall_leaderboard.score + excluded.score, 2),
               total_score = ROUND(overall_leaderboard.total_score + excluded.score, 2),
               total = overall_leaderboard.total + excluded.total,
               tests_taken = overall_leaderboard.tests_taken + 1,
               total_correct = overall_leaderboard.total_correct + excluded.total_correct,
               accuracy = CASE WHEN (overall_leaderboard.total + excluded.total) > 0
                               THEN ROUND(((overall_leaderboard.total_correct + excluded.total_correct) * 100.0) / (overall_leaderboard.total + excluded.total))
                               ELSE 0 END,
               timestamp = excluded.timestamp`
          )
          .bind(uid, displayName, score, score, total, correct, total > 0 ? Math.round((correct * 100) / total) : 0, now, attemptId)
      );

      const examUserMarker = `${examId}_${uid}`;
      batchStatements.push(
        db
          .prepare(
            `INSERT INTO admin_analytics_exams (exam_id, exam_name, category, attempt_count, unique_users, last_attempt_at)
             SELECT ?, ?, ?, 1, 1, ? FROM (SELECT 1) WHERE ${attemptInsertedGuardSql}
             ON CONFLICT(exam_id) DO UPDATE SET
               attempt_count = admin_analytics_exams.attempt_count + 1,
               last_attempt_at = excluded.last_attempt_at`
          )
          .bind(examId, examName, category, now, attemptId)
      );

      batchStatements.push(
        db
          .prepare(
            `INSERT INTO admin_analytics_exam_users (id, exam_id, user_id, created_at)
             SELECT ?, ?, ?, ? FROM (SELECT 1) WHERE ${attemptInsertedGuardSql}
             ON CONFLICT(id) DO NOTHING`
          )
          .bind(examUserMarker, examId, uid, now, attemptId)
      );

      for (const statsChunkJson of questionStatsChunks) {
        batchStatements.push(db.prepare(`INSERT INTO admin_analytics_questions (
          id, exam_id, exam_name, question_id, question_number, question_text, topic,
          attempts, correct, wrong, unattempted, total_time_seconds
        ) SELECT json_extract(value, '$.key'), ?, ?, json_extract(value, '$.questionId'),
          json_extract(value, '$.number'), json_extract(value, '$.questionText'), json_extract(value, '$.topic'),
          1, json_extract(value, '$.isCorrect'), json_extract(value, '$.isWrong'), json_extract(value, '$.isUnattempted'),
          json_extract(value, '$.timeTakenSeconds') FROM json_each(?) WHERE ${attemptInsertedGuardSql}
        ON CONFLICT(id) DO UPDATE SET
          exam_name = excluded.exam_name, question_number = excluded.question_number,
          question_text = excluded.question_text, topic = excluded.topic,
          attempts = admin_analytics_questions.attempts + 1,
          correct = admin_analytics_questions.correct + excluded.correct,
          wrong = admin_analytics_questions.wrong + excluded.wrong,
          unattempted = admin_analytics_questions.unattempted + excluded.unattempted,
          total_time_seconds = admin_analytics_questions.total_time_seconds + excluded.total_time_seconds
        `).bind(examId, examName, statsChunkJson, attemptId));
      }
    }

    // D1 batch is one transaction: a failed answer/stat write rolls back the attempt too.
    // The existing unique (user_id, client_attempt_id) index serializes racing retries.
    try {
      await db.batch(batchStatements);
    } catch (err) {
      const winner = await cachedResult();
      if (winner) return winner;
      throw err;
    }

    // Confirm atomic claim actually succeeded (if session vanished/replaced/flipped to tutor between read and batch,
    // zero rows were inserted or mutated across attempts, answers, allowance, leaderboard, and analytics).
    insertedRow = await db
      .prepare("SELECT id FROM attempts WHERE id = ?")
      .bind(attemptId)
      .first<{ id: string }>();
    if (insertedRow) break;

    const winner = await cachedResult();
    if (winner) return winner;

    // Single bounded re-evaluation when a concurrent tutor-check flipped this exact active session
    // to tutor_assisted = 1 between our read and batch. Prevents competitive credit AND avoids leaving
    // Android pending submits stuck in NON_RETRYABLE_REJECTED (409).
    if (session && !tutorAssisted && hasTutorSession && attemptPass === 0) {
      const currentSession = await db
        .prepare("SELECT session_instance_id, status, tutor_assisted FROM attempt_sessions WHERE id = ? LIMIT 1")
        .bind(sessionId)
        .first<{ session_instance_id?: string; status?: string; tutor_assisted?: number }>();
      if (
        currentSession &&
        String(currentSession.session_instance_id || "").trim() === serverSessionId &&
        isActiveSessionStatus(currentSession.status) &&
        isTutorAssistedRow(currentSession)
      ) {
        tutorAssisted = true;
        counted = 0;
        continue;
      }
    }

    return c.json(
      {
        success: false,
        code: "SESSION_INSTANCE_MISMATCH",
        error: "This test session was replaced, reset, or already completed before submission finished. Your answers were preserved and not applied to any newer session.",
      },
      409
    );
  }

  if (counted === 1) {
    const leaderboardPurgePrefixes = [
      `/api/leaderboard?examId=${encodeURIComponent(examId)}`,
      "/api/leaderboard?examId=overall",
    ];
    if (sourceExamId && sourceExamId !== examId) {
      leaderboardPurgePrefixes.push(`/api/leaderboard?examId=${encodeURIComponent(sourceExamId)}`);
    }
    await purgeEdgeCache(c, leaderboardPurgePrefixes);
  }

  let explanationsLocked = false;
  let paywall: PremiumRequiredPayload | undefined;
  if (!user.isAdmin) {
    // Reuse request-scoped premium_gates loaded during evaluateStudentAttemptAllowance.
    // Retain the fresh post-settlement getPremiumAccess recheck below when explanations are locked
    // so a concurrent revocation, refund, or expiry between admission and response cannot expose answers.
    const submitGates = submitAllowance.gates ?? (await getPremiumGates(db));
    if (submitGates.lockExplanations) {
      const expAccess = await getPremiumAccess(db, uid, sourceExamId, "explanations");
      if (!expAccess.hasAccess) {
        explanationsLocked = true;
        paywall = await buildPremiumRequiredPayload(db, {
          feature: "explanations",
          examId: sourceExamId,
        });
      }
    }
  }

  // Bypass single-flight coalescing so a freshly committed attempt never reads a pre-commit percentile.
  // Assisted attempts never receive a misleading competitive percentile.
  const freshPercentile = tutorAssisted
    ? { ...UNAVAILABLE_PERCENTILE }
    : await safeComputePostSettlementPercentile(db, examId, score, {
        bypassCoalesce: true,
      });

  return c.json({
    success: true,
    data: {
      attemptId,
      examId,
      examName,
      category,
      displayName,
      timestamp: now,
      score,
      maxScore,
      total,
      correct,
      wrong,
      unattempted,
      explicitECount,
      unmarkedCount,
      blankPenaltyTotal,
      disqualifiedBlankRule,
      positiveTotal: rationalEval.positiveTotal,
      wrongPenaltyTotal: rationalEval.wrongPenaltyTotal,
      explicitEPenaltyTotal: rationalEval.explicitEPenaltyTotal,
      markingRulesSnapshot: effectiveRules,
      leaderboardEnabled: examRow?.enable_leaderboard === undefined ? true : Boolean(examRow.enable_leaderboard),
      timeTakenSeconds: attemptTimeTakenSeconds,
      counted,
      tutorAssisted,
      percentile: freshPercentile.percentile,
      peerCount: freshPercentile.peerCount,
      percentileReady: freshPercentile.percentileReady,
      explanationsLocked,
      replayed: false,
      clientAttemptId,
      serverSessionId,
      ...(paywall ? { paywall } : {}),
      answers: explanationsLocked
        ? answersData.map((a) => stripLockedExplanationFields(a))
        : answersData,
    },
  });
});

// GET /api/attempts - List test attempts for user (backward-compatible bounded cursor pagination & summaryOnly mode)
attemptRoutes.get("/", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const db = c.env.DB;
  const rawLimit = c.req.query("limit");
  const rawCursor = c.req.query("cursor");
  const summaryOnly = c.req.query("summaryOnly") === "1" || c.req.query("summaryOnly") === "true";
  const isPaginated = Boolean(rawLimit || rawCursor);

  let attempts: AttemptRow[] = [];
  let hasMore = false;
  let nextCursor: string | null = null;

  if (isPaginated) {
    const pageLimit = Math.max(1, Math.min(Number.parseInt(String(rawLimit || "25"), 10) || 25, 100));
    const cursorParts = rawCursor ? String(rawCursor).trim().split(":") : null;
    const cursorTs = cursorParts && cursorParts.length === 2 && /^\d{1,16}$/.test(cursorParts[0]) ? Number(cursorParts[0]) : null;
    const cursorId = cursorParts && cursorParts.length === 2 ? cursorParts[1].trim() : "";

    if (rawCursor && (cursorTs === null || !Number.isSafeInteger(cursorTs) || !cursorId || /\s/.test(cursorId))) {
      return c.json({ success: false, code: "INVALID_CURSOR", error: "Invalid history pagination cursor." }, 400);
    }

    const res = cursorTs !== null && cursorId
      ? await db
          .prepare(
            `SELECT * FROM attempts
             WHERE user_id = ?1 AND (timestamp < ?2 OR (timestamp = ?2 AND id < ?3))
             ORDER BY timestamp DESC, id DESC
             LIMIT ?4`
          )
          .bind(user.uid, cursorTs, cursorId, pageLimit + 1)
          .all<AttemptRow>()
      : await db
          .prepare(
            `SELECT * FROM attempts
             WHERE user_id = ?1
             ORDER BY timestamp DESC, id DESC
             LIMIT ?2`
          )
          .bind(user.uid, pageLimit + 1)
          .all<AttemptRow>();

    const rows = res.results || [];
    hasMore = rows.length > pageLimit;
    attempts = hasMore ? rows.slice(0, pageLimit) : rows;
    if (hasMore && attempts.length > 0) {
      const last = attempts[attempts.length - 1];
      nextCursor = `${Math.floor(Number(last.timestamp || 0))}:${last.id}`;
    }
  } else {
    const res = await db
      .prepare("SELECT * FROM attempts WHERE user_id = ? ORDER BY timestamp DESC, id DESC")
      .bind(user.uid)
      .all<AttemptRow>();
    attempts = res.results || [];
  }

  if (!attempts || attempts.length === 0) {
    return c.json({
      success: true,
      data: [],
      ...(isPaginated ? { pagination: { hasMore: false, nextCursor: null, complete: true } } : {}),
    });
  }

  const answersByAttempt = new Map<string, any[]>();
  const entitlementChecker = await loadExplanationEntitlementChecker(db, user.uid, {
    isAdmin: user.isAdmin,
    examIds: attempts.map((a) => String(a.exam_id || "")),
  });
  const attemptLockedMap = new Map<string, boolean>();
  for (const a of attempts) {
    attemptLockedMap.set(a.id, entitlementChecker.isLockedForExam(String(a.exam_id || "")));
  }

  if (!summaryOnly) {
    const attemptIds = attempts.map((a) => a.id);
    const allAnswers: AttemptAnswerRow[] = [];
    if (isPaginated && attemptIds.length <= 100) {
      const res = await db
        .prepare(
          `SELECT * FROM attempt_answers
           WHERE attempt_id IN (SELECT value FROM json_each(?))
           ORDER BY question_number ASC`
        )
        .bind(JSON.stringify(attemptIds))
        .all<AttemptAnswerRow>();
      allAnswers.push(...(res.results || []));
    } else {
      const res = await db
        .prepare(`SELECT aa.* FROM attempt_answers aa JOIN attempts a ON a.id = aa.attempt_id WHERE a.user_id = ? ORDER BY aa.question_number ASC`)
        .bind(user.uid)
        .all<AttemptAnswerRow>();
      allAnswers.push(...(res.results || []));
    }

    for (const ans of allAnswers) {
      if (!answersByAttempt.has(ans.attempt_id)) {
        answersByAttempt.set(ans.attempt_id, []);
      }
      const hideExp = attemptLockedMap.get(ans.attempt_id) === true;
      answersByAttempt.get(ans.attempt_id)!.push({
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
  }

  // Compute exact percentiles per unique exam in bounded disjoint-segment covering-index queries.
  const percentileByAttemptId = new Map<string, PeerPercentileResult>();
  if (attempts.length > 0 && attempts.length <= 200) {
    const scoresByExam = new Map<string, number[]>();
    for (const a of attempts) {
      if (isTutorAssistedRow(a)) continue;
      const exId = String(a.exam_id || "").trim();
      if (!exId) continue;
      const list = scoresByExam.get(exId) || [];
      list.push(Number(a.score || 0));
      scoresByExam.set(exId, list);
    }
    const examIds = Array.from(scoresByExam.keys());
    const resultByExam = new Map<string, Map<number, PeerPercentileResult>>();
    for (let i = 0; i < examIds.length; i += MAX_PERCENTILE_CONCURRENCY) {
      const batchExamIds = examIds.slice(i, i + MAX_PERCENTILE_CONCURRENCY);
      const batchMaps = await Promise.all(
        batchExamIds.map(async (exId) => ({
          exId,
          scoresMap: await computePeerPercentilesForExam(db, exId, scoresByExam.get(exId) || []),
        }))
      );
      for (const entry of batchMaps) {
        resultByExam.set(entry.exId, entry.scoresMap);
      }
    }
    for (const a of attempts) {
      if (isTutorAssistedRow(a)) {
        percentileByAttemptId.set(a.id, { ...UNAVAILABLE_PERCENTILE });
        continue;
      }
      const exId = String(a.exam_id || "").trim();
      const normScore = normalizePercentileScore(Number(a.score || 0));
      const pct = normScore !== null ? resultByExam.get(exId)?.get(normScore) : undefined;
      percentileByAttemptId.set(a.id, pct || { ...UNAVAILABLE_PERCENTILE });
    }
  }

  const list = attempts.map((a) => {
    const snapshot = a.marking_rules_snapshot_json ? safeJsonParseObject(a.marking_rules_snapshot_json) : null;
    const explanationsLocked = attemptLockedMap.get(a.id) === true;
    const isTutor = isTutorAssistedRow(a);
    const pct = isTutor
      ? { ...UNAVAILABLE_PERCENTILE }
      : percentileByAttemptId.get(a.id) || { percentile: null, peerCount: 0, percentileReady: false };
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
      ...(snapshot ? { markingRulesSnapshot: snapshot } : {}),
      timestamp: a.timestamp,
      timeTakenSeconds: a.time_taken_seconds || 0,
      counted: isTutor ? 0 : (a.counted !== undefined ? a.counted : 1),
      tutorAssisted: isTutor,
      percentile: pct.percentile,
      peerCount: pct.peerCount,
      percentileReady: pct.percentileReady,
      explanationsLocked,
      answers: summaryOnly ? [] : answersByAttempt.get(a.id) || [],
    };
  });

  return c.json({
    success: true,
    data: list,
    ...(isPaginated ? { pagination: { hasMore, nextCursor, complete: !hasMore } } : {}),
  });
});

// GET /api/attempts/detail/:attemptId - Owner-scoped single-attempt detail without loading full history
attemptRoutes.get("/detail/:attemptId", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const db = c.env.DB;
  const attemptId = String(c.req.param("attemptId") || "").trim();
  if (!attemptId) {
    return c.json({ success: false, error: "Attempt ID is required" }, 400);
  }
  const attempt = await db
    .prepare("SELECT * FROM attempts WHERE id = ? AND user_id = ? LIMIT 1")
    .bind(attemptId, user.uid)
    .first<AttemptRow>();
  if (!attempt) {
    return c.json({ success: false, error: "Attempt not found" }, 404);
  }
  const isTutor = isTutorAssistedRow(attempt);
  const [{ results: answers }, entitlementChecker, pct] = await Promise.all([
    db
      .prepare("SELECT * FROM attempt_answers WHERE attempt_id = ? ORDER BY question_number ASC")
      .bind(attempt.id)
      .all<AttemptAnswerRow>(),
    loadExplanationEntitlementChecker(db, user.uid, {
      isAdmin: user.isAdmin,
      examIds: [String(attempt.exam_id || "")],
    }),
    isTutor
      ? Promise.resolve({ ...UNAVAILABLE_PERCENTILE })
      : computePeerPercentile(db, String(attempt.exam_id || ""), Number(attempt.score || 0)),
  ]);
  const hideExp = entitlementChecker.isLockedForExam(String(attempt.exam_id || ""));
  const snapshot = attempt.marking_rules_snapshot_json ? safeJsonParseObject(attempt.marking_rules_snapshot_json) : null;
  return c.json({
    success: true,
    data: {
      id: attempt.id,
      userId: attempt.user_id,
      displayName: attempt.display_name,
      examId: attempt.exam_id,
      examName: attempt.exam_name,
      category: attempt.category,
      score: attempt.score,
      total: attempt.total,
      correct: attempt.correct,
      wrong: attempt.wrong,
      unattempted: attempt.unattempted,
      blankPenaltyTotal: Number(attempt.blank_penalty_total || 0),
      unmarkedCount: Number(attempt.unmarked_count || 0),
      disqualifiedBlankRule: Boolean(attempt.disqualified_blank_rule),
      ...(snapshot ? { markingRulesSnapshot: snapshot } : {}),
      timestamp: attempt.timestamp,
      timeTakenSeconds: attempt.time_taken_seconds || 0,
      counted: isTutor ? 0 : (attempt.counted !== undefined ? attempt.counted : 1),
      tutorAssisted: isTutor,
      percentile: pct.percentile,
      peerCount: pct.peerCount,
      percentileReady: pct.percentileReady,
      explanationsLocked: hideExp,
      answers: (answers || []).map((ans) => ({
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
      })),
    },
  });
});

// GET /api/attempts/locks - Get all completed exam IDs for user
attemptRoutes.get("/locks", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;

  if (user.isAdmin) {
    return c.json({ success: true, data: [] });
  }

  const gates = await getPremiumGates(db);
  const limit = Math.max(1, gates.freeAttemptsPerTest);
  const { results } = await db
    .prepare("SELECT exam_id FROM attempts WHERE user_id = ? AND tutor_assisted = 0 GROUP BY exam_id HAVING COUNT(*) >= ?")
    .bind(user.uid, limit)
    .all<{ exam_id: string }>();

  const examIds = (results || []).map((r) => r.exam_id);
  return c.json({ success: true, data: examIds });
});

// GET /api/attempts/locks/:examId - Check lock for single exam
attemptRoutes.get("/locks/:examId", async (c) => {
  const user = c.get("user");
  const examId = c.req.param("examId");
  const db = c.env.DB;

  if (user.isAdmin) {
    return c.json({
      success: true,
      data: {
        hasLock: false,
        timestamp: null,
      },
    });
  }

  const countRow = await db
    .prepare(
      "SELECT COUNT(*) as count, MAX(timestamp) as lastTimestamp FROM attempts WHERE user_id = ? AND exam_id = ? AND tutor_assisted = 0"
    )
    .bind(user.uid, examId)
    .first<{ count: number; lastTimestamp: number | null }>();

  const gates = await getPremiumGates(db);
  const count = countRow ? countRow.count : 0;
  const hasLock = count >= Math.max(1, gates.freeAttemptsPerTest);

  return c.json({
    success: true,
    data: {
      hasLock,
      timestamp: hasLock && countRow ? countRow.lastTimestamp : null,
    },
  });
});

// GET /api/attempts/sessions - Lightweight list of user's non-submitted (RUNNING / PAUSED) attempt sessions
attemptRoutes.get("/sessions", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;

  const { results } = await db
    .prepare(
      `SELECT exam_key, started_at, time_limit_seconds, accumulated_active_seconds, status, last_resumed_at, session_instance_id
       FROM attempt_sessions
       WHERE user_id = ?
         AND UPPER(COALESCE(status, 'RUNNING')) IN ('RUNNING', 'ACTIVE', 'PAUSED')
       ORDER BY COALESCE(NULLIF(last_resumed_at, 0), started_at) DESC`
    )
    .bind(user.uid)
    .all<AttemptSessionRow>();

  const sessions = (results || []).map((row) => {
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

  return c.json({ success: true, data: sessions });
});

// GET /api/attempts/mistakes - Mistake Notebook with mastery tracking & filter facets
attemptRoutes.get("/mistakes", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const db = c.env.DB;

  const limit = Math.min(200, Math.max(1, parseInt(c.req.query("limit") || "100", 10)));
  const filter = (c.req.query("filter") || "all").trim().toLowerCase();
  const examFilterRaw = (c.req.query("examId") || "").trim();
  const topicFilterRaw = (c.req.query("topic") || "").trim().toLowerCase();
  const includeMastered = c.req.query("includeMastered") === "1" || c.req.query("includeMastered") === "true";

  // Retrieve most recent answer per question_id for this user + miss count + mastery + options for drill
  const { results } = await db
    .prepare(
      `WITH miss_counts AS (
        SELECT aa.question_id AS questionId, COUNT(*) AS timesMissed
        FROM attempt_answers aa
        JOIN attempts a ON aa.attempt_id = a.id
        WHERE a.user_id = ?
          AND (aa.selected = '' OR aa.selected != aa.correct)
        GROUP BY aa.question_id
      ),
      ranked_answers AS (
        SELECT
          aa.question_id as questionId,
          aa.question_text as questionText,
          aa.question_text_hi as questionTextHi,
          aa.selected as selected,
          aa.selected_text as selectedText,
          aa.selected_text_hi as selectedTextHi,
          aa.correct as correct,
          aa.correct_text as correctText,
          aa.correct_text_hi as correctTextHi,
          aa.explanation as explanation,
          aa.explanation_hi as explanationHi,
          aa.topic as topic,
          a.exam_id as examId,
          a.exam_name as examName,
          a.timestamp as timestamp,
          ROW_NUMBER() OVER (PARTITION BY aa.question_id ORDER BY a.timestamp DESC) as rn
        FROM attempt_answers aa
        JOIN attempts a ON aa.attempt_id = a.id
        WHERE a.user_id = ?
      )
      SELECT
        r.questionId, r.questionText, r.questionTextHi,
        r.selected, r.selectedText, r.selectedTextHi,
        r.correct, r.correctText, r.correctTextHi,
        r.explanation, r.explanationHi, r.topic,
        r.examId, r.examName, r.timestamp,
        COALESCE(mc.timesMissed, 1) as timesMissed,
        CASE WHEN smm.question_id IS NOT NULL THEN 1 ELSE 0 END as mastered,
        smm.mastered_at as masteredAt,
        COALESCE(q.option_a, '') as optionA,
        COALESCE(q.option_b, '') as optionB,
        COALESCE(q.option_c, '') as optionC,
        COALESCE(q.option_d, '') as optionD,
        COALESCE(q.option_a_hi, '') as optionAHi,
        COALESCE(q.option_b_hi, '') as optionBHi,
        COALESCE(q.option_c_hi, '') as optionCHi,
        COALESCE(q.option_d_hi, '') as optionDHi
      FROM ranked_answers r
      LEFT JOIN miss_counts mc ON mc.questionId = r.questionId
      LEFT JOIN student_mistake_mastery smm ON smm.user_id = ? AND smm.question_id = r.questionId
      LEFT JOIN questions q ON q.id = r.questionId
        AND (q.exam_id = r.examId OR q.exam_id = CASE WHEN instr(r.examId, '__') > 0 THEN substr(r.examId, 1, instr(r.examId, '__') - 1) ELSE r.examId END)
      WHERE r.rn = 1
        AND (
          (? = 'all' AND (r.selected = '' OR r.selected != r.correct))
          OR (? = 'wrong' AND r.selected != '' AND r.selected != r.correct)
          OR (? = 'skipped' AND r.selected = '')
        )
      ORDER BY r.timestamp DESC`
    )
    .bind(user.uid, user.uid, user.uid, filter, filter, filter)
    .all<any>();

  const allMistakeRows = (results || []).map((r) => ({
    ...r,
    timesMissed: Math.max(1, Number(r.timesMissed || 1)),
    mastered: Boolean(r.mastered),
    masteredAt: r.masteredAt ? Number(r.masteredAt) : null,
  }));

  let masteredCount = 0;
  const examFacetMap = new Map<string, { examId: string; examName: string; count: number }>();
  const topicFacetMap = new Map<string, { topic: string; count: number }>();

  for (const r of allMistakeRows) {
    if (r.mastered) {
      masteredCount++;
    }
    if (!includeMastered && r.mastered) continue;
    const baseExamId = parseAttemptKey(String(r.examId || "")).sourceExamId;
    const eKey = baseExamId || String(r.examId || "");
    if (eKey) {
      const existingExam = examFacetMap.get(eKey);
      if (existingExam) {
        existingExam.count++;
      } else {
        examFacetMap.set(eKey, {
          examId: eKey,
          examName: String(r.examName || "Exam").split("•")[0].trim() || "Exam",
          count: 1,
        });
      }
    }
    const matchesExamForTopic =
      !examFilterRaw || String(r.examId || "") === examFilterRaw || baseExamId === examFilterRaw;
    if (matchesExamForTopic) {
      const tLabel = String(r.topic || "").trim();
      if (tLabel) {
        const tKey = tLabel.toLowerCase();
        const existingTopic = topicFacetMap.get(tKey);
        if (existingTopic) {
          existingTopic.count++;
        } else {
          topicFacetMap.set(tKey, { topic: tLabel, count: 1 });
        }
      }
    }
  }

  const totalMistakes = allMistakeRows.filter((r) => !r.mastered).length;

  let filteredRows = allMistakeRows.filter((r) => {
    if (!includeMastered && r.mastered) return false;
    if (examFilterRaw) {
      const baseExamId = parseAttemptKey(String(r.examId || "")).sourceExamId;
      if (String(r.examId || "") !== examFilterRaw && baseExamId !== examFilterRaw) {
        return false;
      }
    }
    if (topicFilterRaw && String(r.topic || "").trim().toLowerCase() !== topicFilterRaw) {
      return false;
    }
    return true;
  });

  filteredRows = filteredRows.slice(0, limit);

  const mistakeEntitlements = await loadExplanationEntitlementChecker(db, user.uid, {
    isAdmin: user.isAdmin,
    examIds: filteredRows.map((r) => String(r.examId || "")),
  });
  if (mistakeEntitlements.lockEnabled && filteredRows.length > 0) {
    filteredRows = filteredRows.map((r) =>
      mistakeEntitlements.isLockedForExam(String(r.examId || ""))
        ? { ...stripLockedExplanationFields(r), explanationsLocked: true }
        : r
    );
  }

  const exams = Array.from(examFacetMap.values()).sort((a, b) => b.count - a.count);
  const topics = Array.from(topicFacetMap.values()).sort((a, b) => b.count - a.count);

  return c.json({
    success: true,
    data: filteredRows,
    totalMistakes,
    masteredCount,
    exams,
    topics,
  });
});

// POST /api/attempts/mistakes/master - Mark/unmark mistakes mastered (from drill or manual toggle)
attemptRoutes.post("/mistakes/master", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const body = await c.req.json().catch(() => ({}));

  const rawIds: unknown[] = Array.isArray(body?.questionIds) ? body.questionIds : [];
  const questionIds = Array.from(
    new Set(
      rawIds
        .map((id) => String(id || "").trim())
        .filter((id) => id.length > 0 && id.length <= 160)
    )
  ).slice(0, 100);

  if (questionIds.length === 0 || typeof body?.mastered !== "boolean") {
    return c.json(
      { success: false, error: "questionIds (1..100 strings) and mastered (boolean) are required" },
      400
    );
  }

  const mastered = body.mastered;
  const source = body.source === "manual" ? "manual" : "drill";
  const now = Date.now();

  if (mastered) {
    await db
      .prepare(
        `INSERT OR REPLACE INTO student_mistake_mastery (user_id, question_id, mastered_at, source)
         SELECT ?, value, ?, ? FROM json_each(?)`
      )
      .bind(user.uid, now, source, JSON.stringify(questionIds))
      .run();
  } else {
    await db
      .prepare(
        `DELETE FROM student_mistake_mastery
         WHERE user_id = ? AND question_id IN (SELECT value FROM json_each(?))`
      )
      .bind(user.uid, JSON.stringify(questionIds))
      .run();
  }

  return c.json({
    success: true,
    data: {
      updatedCount: questionIds.length,
      mastered,
      source,
      masteredAt: mastered ? now : null,
    },
  });
});

async function computeStreakStats(db: Env["DB"], userId: string, tzOffsetMinutes: number) {
  const tz = isNaN(tzOffsetMinutes) ? 0 : Math.max(-840, Math.min(840, tzOffsetMinutes));
  const { results } = await db
    .prepare(
      `SELECT date((timestamp / 1000) + ? * 60, 'unixepoch') AS local_date, COUNT(*) AS count
       FROM attempts
       WHERE user_id = ?
       GROUP BY local_date
       ORDER BY local_date DESC`
    )
    .bind(tz, userId)
    .all<{ local_date: string; count: number }>();

  const dateList = (results || []).map((r) => ({
    date: r.local_date,
    count: Number(r.count || 0),
  }));

  const now = Date.now();
  const todayDateStr = new Date(now + tz * 60000).toISOString().slice(0, 10);
  const yesterdayDateStr = new Date(now + tz * 60000 - 86400000).toISOString().slice(0, 10);

  const todayRow = dateList.find((d) => d.date === todayDateStr);
  const todayCount = todayRow ? todayRow.count : 0;
  const lastActiveDate = dateList.length > 0 ? dateList[0].date : null;

  let currentStreak = 0;
  if (dateList.length > 0) {
    const firstDate = dateList[0].date;
    if (firstDate === todayDateStr || firstDate === yesterdayDateStr) {
      let expectedEpochDay = Math.floor(new Date(firstDate + "T00:00:00Z").getTime() / 86400000);
      for (const entry of dateList) {
        const entryEpochDay = Math.floor(new Date(entry.date + "T00:00:00Z").getTime() / 86400000);
        if (entryEpochDay === expectedEpochDay) {
          currentStreak++;
          expectedEpochDay--;
        } else {
          break;
        }
      }
    }
  }

  let longestStreak = 0;
  let tempStreak = 0;
  let prevEpochDay: number | null = null;
  for (const entry of dateList) {
    const entryEpochDay = Math.floor(new Date(entry.date + "T00:00:00Z").getTime() / 86400000);
    if (prevEpochDay === null || entryEpochDay === prevEpochDay - 1) {
      tempStreak++;
    } else {
      tempStreak = 1;
    }
    prevEpochDay = entryEpochDay;
    if (tempStreak > longestStreak) {
      longestStreak = tempStreak;
    }
  }

  return { currentStreak, longestStreak, todayCount, lastActiveDate, todayDateStr, tz };
}

// GET /api/attempts/streak - Study streak & daily goal calculation
attemptRoutes.get("/streak", async (c) => {
  const user = c.get("user");
  const rawTz = parseInt(c.req.query("tzOffsetMinutes") || "0", 10);
  const stats = await computeStreakStats(getReadDb(c.env.DB), user.uid, rawTz);

  return c.json({
    success: true,
    data: {
      currentStreak: stats.currentStreak,
      longestStreak: stats.longestStreak,
      todayCount: stats.todayCount,
      lastActiveDate: stats.lastActiveDate,
    },
  });
});

// GET /api/attempts/study-summary - Student Study Hub (IST streak, daily goal, weak topics, wrong revision queue)
attemptRoutes.get("/study-summary", async (c) => {
  c.header("Cache-Control", "no-store");
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const rawTz = parseInt(c.req.query("tzOffsetMinutes") || "330", 10);

  const [streak, goalRow, todayAttemptAnsRow, todayRowCountRes, weakTopicsRes, wrongQueueRes, bookmarkCountRow] =
    await Promise.all([
      computeStreakStats(db, user.uid, rawTz),
      db
        .prepare("SELECT daily_question_goal, updated_at FROM student_study_goals WHERE user_id = ?")
        .bind(user.uid)
        .first<{ daily_question_goal: number; updated_at: number }>(),
      db
        .prepare(
          `SELECT COALESCE(SUM(correct + wrong), 0) as answered
           FROM attempts
           WHERE user_id = ? AND date((timestamp / 1000) + ? * 60, 'unixepoch') = ?`
        )
        .bind(user.uid, isNaN(rawTz) ? 330 : Math.max(-840, Math.min(840, rawTz)), new Date(Date.now() + (isNaN(rawTz) ? 330 : Math.max(-840, Math.min(840, rawTz))) * 60000).toISOString().slice(0, 10))
        .first<{ answered: number }>(),
      db
        .prepare(
          `SELECT COUNT(*) as answered
           FROM attempt_answers aa
           JOIN attempts a ON aa.attempt_id = a.id
           WHERE a.user_id = ?
             AND date((a.timestamp / 1000) + ? * 60, 'unixepoch') = ?
             AND TRIM(COALESCE(aa.selected, '')) != ''`
        )
        .bind(user.uid, isNaN(rawTz) ? 330 : Math.max(-840, Math.min(840, rawTz)), new Date(Date.now() + (isNaN(rawTz) ? 330 : Math.max(-840, Math.min(840, rawTz))) * 60000).toISOString().slice(0, 10))
        .first<{ answered: number }>(),
      db
        .prepare(
          `SELECT TRIM(aa.topic) as topic,
                  COUNT(*) as totalCount,
                  SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) != '' THEN 1 ELSE 0 END) as attemptedCount,
                  SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) != '' AND aa.selected = aa.correct THEN 1 ELSE 0 END) as correctCount,
                  SUM(CASE WHEN TRIM(COALESCE(aa.selected, '')) != '' AND aa.selected != aa.correct THEN 1 ELSE 0 END) as wrongCount
           FROM attempt_answers aa
           JOIN attempts a ON aa.attempt_id = a.id
           WHERE a.user_id = ?
             AND TRIM(COALESCE(aa.topic, '')) != ''
           GROUP BY TRIM(aa.topic)`
        )
        .bind(user.uid)
        .all<{ topic: string; totalCount: number; attemptedCount: number; correctCount: number; wrongCount: number }>(),
      db
        .prepare(
          `WITH ranked_answers AS (
             SELECT
               aa.question_id as questionId,
               aa.question_text as questionText,
               aa.question_text_hi as questionTextHi,
               aa.selected as selected,
               aa.selected_text as selectedText,
               aa.selected_text_hi as selectedTextHi,
               aa.correct as correct,
               aa.correct_text as correctText,
               aa.correct_text_hi as correctTextHi,
               aa.explanation as explanation,
               aa.explanation_hi as explanationHi,
               aa.topic as topic,
               a.exam_id as examId,
               a.exam_name as examName,
               a.timestamp as timestamp,
               q.option_a as optionA,
               q.option_b as optionB,
               q.option_c as optionC,
               q.option_d as optionD,
               q.option_a_hi as optionAHi,
               q.option_b_hi as optionBHi,
               q.option_c_hi as optionCHi,
               q.option_d_hi as optionDHi,
               COALESCE(q.is_pyq, 0) as isPyq,
               COALESCE(q.pyq_year, 0) as pyqYear,
               COALESCE(q.pyq_paper, '') as pyqPaper,
               ROW_NUMBER() OVER (PARTITION BY aa.question_id ORDER BY a.timestamp DESC) as rn
             FROM attempt_answers aa
             JOIN attempts a ON aa.attempt_id = a.id
             LEFT JOIN questions q ON q.id = aa.question_id
               AND (q.exam_id = a.exam_id OR q.exam_id = CASE WHEN instr(a.exam_id, '__') > 0 THEN substr(a.exam_id, 1, instr(a.exam_id, '__') - 1) ELSE a.exam_id END)
             WHERE a.user_id = ?
           )
           SELECT questionId, questionText, questionTextHi,
                  optionA, optionB, optionC, optionD,
                  optionAHi, optionBHi, optionCHi, optionDHi,
                  selected, selectedText, selectedTextHi,
                  correct, correctText, correctTextHi,
                  explanation, explanationHi, topic, examId, examName, timestamp,
                  isPyq, pyqYear, pyqPaper
           FROM ranked_answers
           WHERE rn = 1
             AND TRIM(COALESCE(selected, '')) != ''
             AND selected != correct
           ORDER BY timestamp DESC
           LIMIT 30`
        )
        .bind(user.uid)
        .all<any>(),
      db
        .prepare("SELECT COUNT(*) as cnt FROM bookmarks WHERE user_id = ?")
        .bind(user.uid)
        .first<{ cnt: number }>(),
    ]);

  const dailyQuestionGoal = goalRow && Number(goalRow.daily_question_goal) >= 5
    ? Math.min(200, Number(goalRow.daily_question_goal))
    : 20;
  const todayQuestionsAnswered = Math.max(
    Number(todayAttemptAnsRow?.answered || 0),
    Number(todayRowCountRes?.answered || 0)
  );

  const weakTopics = (weakTopicsRes.results || [])
    .map((row) => {
      const totalCount = Number(row.totalCount || 0);
      const attemptedCount = Number(row.attemptedCount || 0);
      const correctCount = Number(row.correctCount || 0);
      const wrongCount = Number(row.wrongCount || 0);
      const denom = attemptedCount > 0 ? attemptedCount : Math.max(1, totalCount);
      const accuracyPercent = Math.round((correctCount * 100) / denom);
      return {
        topic: String(row.topic || ""),
        totalCount,
        attemptedCount,
        correctCount,
        wrongCount,
        accuracyPercent,
      };
    })
    .filter((item) => item.attemptedCount > 0)
    .sort((a, b) => a.accuracyPercent - b.accuracyPercent || b.wrongCount - a.wrongCount || b.totalCount - a.totalCount)
    .slice(0, 12);

  const wrongRows = wrongQueueRes.results || [];
  const hubEntitlements = await loadExplanationEntitlementChecker(db, user.uid, {
    isAdmin: user.isAdmin,
    examIds: wrongRows.map((r: any) => String(r.examId || "")),
  });
  const wrongRevisionQueue: any[] = [];
  for (const r of wrongRows) {
    const expAllowed = !hubEntitlements.isLockedForExam(String(r.examId || ""));
    wrongRevisionQueue.push({
      questionId: String(r.questionId || ""),
      questionText: String(r.questionText || ""),
      questionTextHi: String(r.questionTextHi || ""),
      optionA: String(r.optionA || ""),
      optionB: String(r.optionB || ""),
      optionC: String(r.optionC || ""),
      optionD: String(r.optionD || ""),
      optionAHi: String(r.optionAHi || ""),
      optionBHi: String(r.optionBHi || ""),
      optionCHi: String(r.optionCHi || ""),
      optionDHi: String(r.optionDHi || ""),
      selected: String(r.selected || ""),
      selectedText: String(r.selectedText || ""),
      selectedTextHi: String(r.selectedTextHi || ""),
      correct: String(r.correct || ""),
      correctText: String(r.correctText || ""),
      correctTextHi: String(r.correctTextHi || ""),
      explanation: expAllowed ? String(r.explanation || "") : "",
      explanationHi: expAllowed ? String(r.explanationHi || "") : "",
      ...(expAllowed ? {} : { explanationsLocked: true }),
      topic: String(r.topic || ""),
      examId: String(r.examId || ""),
      examName: String(r.examName || ""),
      timestamp: Number(r.timestamp || 0),
      isPyq: Boolean(r.isPyq),
      pyqYear: Number(r.pyqYear || 0),
      pyqPaper: String(r.pyqPaper || ""),
    });
  }

  return c.json({
    success: true,
    data: {
      dailyStreak: streak.currentStreak,
      longestStreak: streak.longestStreak,
      lastActiveDate: streak.lastActiveDate,
      todayDate: streak.todayDateStr,
      todayAttemptCount: streak.todayCount,
      todayQuestionsAnswered,
      dailyQuestionGoal,
      goalUpdatedAt: Number(goalRow?.updated_at || 0),
      bookmarksCount: Number(bookmarkCountRow?.cnt || 0),
      weakTopics,
      wrongRevisionQueue,
    },
  });
});

// PUT /api/attempts/study-goal - Set daily question goal (5..200)
attemptRoutes.put("/study-goal", async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => ({}));
  const goalNum = Number(body.dailyQuestionGoal);
  if (!Number.isInteger(goalNum) || goalNum < 5 || goalNum > 200) {
    return c.json({ success: false, error: "dailyQuestionGoal must be an integer between 5 and 200" }, 400);
  }
  const now = Date.now();
  await c.env.DB
    .prepare(
      `INSERT INTO student_study_goals (user_id, daily_question_goal, updated_at)
       VALUES (?, ?, ?)
       ON CONFLICT(user_id) DO UPDATE SET
         daily_question_goal = excluded.daily_question_goal,
         updated_at = excluded.updated_at`
    )
    .bind(user.uid, goalNum, now)
    .run();

  return c.json({
    success: true,
    data: {
      dailyQuestionGoal: goalNum,
      updatedAt: now,
    },
  });
});

// Reattempt releases only the legacy completion lock. Confirmed results and
// derived statistics stay intact; /start enforces limits and creates a new UUID.
async function prepareReattempt(c: any, examId: string) {
  const uid = c.get('user').uid;
  if (!examId) return c.json({ success: false, error: 'Exam ID is required' }, 400);
  const db = c.env.DB;
  const session = await db.prepare('SELECT 1 FROM attempt_sessions WHERE user_id = ? AND exam_key = ?').bind(uid, examId).first();
  if (session) return c.json({ success: false, code: 'REATTEMPT_ACTIVE_SESSION', error: 'An unfinished attempt exists. Resume it before starting another.' }, 409);
  await db.prepare('DELETE FROM attempt_locks WHERE user_id = ? AND exam_id = ?').bind(uid, examId).run();
  return c.json({ success: true, data: { historyPreserved: true } });
}
attemptRoutes.post('/reset', async (c) => {
  const body = await c.req.json().catch(() => ({}));
  return prepareReattempt(c, String(body.examId || '').trim());
});
// Legacy clients receive the same non-destructive semantics.
attemptRoutes.delete('/exam/:examId', async (c) => prepareReattempt(c, c.req.param('examId').trim()));
