import { cleanupMedia } from '../services/mediaCleanup';
import { cascadeDeleteRecord, deletionInfo } from '../services/deletion';
// ============================================================================
// Exam Management Routes
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../middleware/authMiddleware";
import { AssetStorage } from "../storage";
import { AuthUser, EmojiPlacementPublic, Env, ExamRow } from "../types";
import { prepareAdminAuditLog, runBatch } from "../util/auditLog";
import {
  buildAvatarProxyUrl,
  detectAvatarImage,
  extractAvatarEmojiFromRequest,
  extractStorageAvatarKey,
  getTableColumns,
  parseAvatarUploadPayload,
  serveStoredAvatarResponse,
} from "../util/avatarMedia";
import { serveCachedStorageMedia } from "../util/mediaCache";
import { matchStudentEdgeCache, purgeEdgeCache, storeStudentEdgeCache } from "../util/edgeCache";
import { getReadDb } from "../util/d1Session";
import { getActiveEmojiPlacements } from "./emoji";
import { hasCustomLeaderboardTheme, normalizeLeaderboardTheme, serializeLeaderboardTheme } from "../util/appConfig";
import { getAdminPermissions } from "../auth";
import {
  EXAM_MAX_QUESTIONS,
  EXAM_MIN_QUESTIONS,
  normalizeDiscoveredTopics,
  normalizeTestKind,
  parseAndValidateQuestions,
  parseExplicitQuestionCount,
  parseNegativeMarking,
} from "../util/questionValidation";
import { GeneratedTestRow } from "../types";
import { extractTextFromPdfBytes } from "../util/pdfText";
import { filterVisibleExamsForStudents, isExamRowVisibleToStudents } from "../util/publishMode";
import { loadExamAvatarMap, resolveTestAvatar } from "../util/avatarInheritance";
import { VALID_EXAM_DIFFICULTIES } from "../util/difficultyEngine";
import { computeStoredSyllabusHash, validateOfficialSyllabusUrl } from "../util/syllabusSync";
import { isSpamOrCoachingUrl, MAX_PDF_BYTES, sha256Hex } from "../services/adminAiCopilot";
import {
  buildExamSyllabusVaultPath,
  buildOfficialAssociationScope,
  checkScopedDocumentCompatibility,
  deleteCachedVaultSyllabusByHash,
  extractCleanManualSyllabusOutline,
  extractSyllabusStorageRef,
  hasReasonablePdfStructure,
  hasReviewSigningSecret,
  isAdminStagePreviewUrl,
  isApprovedOfficialDocument,
  isAttachableSyllabusDocument,
  isPendingReviewStorageRef,
  isReadableSyllabusDocument,
  isReviewedUnverifiedDocument,
  isReviewedUnverifiedForScope,
  isStagedOrDraftStorageRef,
  computeEditionRank,
  lookupOfficialDocumentByHashStrict,
  lookupOfficialDocumentByStorageRef,
  lookupOfficialDocumentByStorageRefStrict,
  lookupOfficialDocumentsForExam,
  normalizePaperRole,
  OfficialCaptureMethod,
  OfficialDocumentRecord,
  PaperRole,
  uploadOrReuseVaultSyllabusPdf,
  verifySyllabusReviewToken,
} from "../services/adminSyllabusCopilot";
import { invalidateBlueprintsForExam } from "../services/examGenerationBlueprint";
import {
  bindReviewVerifyJsonToExamId,
  buildPerLinkReviewVerifyJson,
  computeCanonicalReviewScopeKey,
} from "../services/syllabusReviewPolicy";
import { runOfficialDocGate } from "../services/officialDocGate";
import { syncCatalogEligibilityForDocument } from "../services/officialExamCatalog";
import {
  AccessRule,
  CanonicalMarkingRules,
  CutoffMode,
  ExamSectionRule,
  normalizeFlexibleCutoffs,
  resolveCanonicalMarkingRules,
  resolveEffectiveMarkingRulesWithStatus,
  resolveEffectiveTestDuration,
  safeStoredCutoffs,
  validateAndNormalizeSections,
  validateMarkingRulesInput,
} from "../util/examScoring";

export { parseNegativeMarking };

const VALID_AI_LANGUAGES = new Set(["english", "hindi", "bilingual"]);
const VALID_AI_DIFFICULTIES = VALID_EXAM_DIFFICULTIES;

export function parseEasyEveryNTests(raw: unknown): { provided: boolean; value: number; valid: boolean } {
  if (raw === undefined || raw === null || raw === "") {
    return { provided: false, value: 0, valid: true };
  }
  const num = Number(raw);
  if (!Number.isInteger(num) || (num !== 0 && (num < 2 || num > 10))) {
    return { provided: true, value: 0, valid: false };
  }
  return { provided: true, value: num, valid: true };
}

function normalizeAiLanguage(raw: unknown): string {
  const value = String(raw ?? "bilingual").trim().toLowerCase();
  return VALID_AI_LANGUAGES.has(value) ? value : "bilingual";
}

function normalizeAiDifficulty(raw: unknown): string {
  const value = String(raw ?? "mixed").trim().toLowerCase();
  return VALID_AI_DIFFICULTIES.has(value) ? value : "mixed";
}

function parseAutoGenCount(raw: unknown): { provided: boolean; value: number; valid: boolean } {
  if (raw === undefined || raw === null || raw === "") {
    return { provided: false, value: 1, valid: true };
  }
  const num = Number(raw);
  if (!Number.isInteger(num) || num < 1 || num > 10) {
    return { provided: true, value: 1, valid: false };
  }
  return { provided: true, value: num, valid: true };
}

export const examRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

/** Same bounded PDF header/trailer contract as the Android picker (15 MiB cap for new uploads). */
export function validSyllabusPdf(bytes: Uint8Array): boolean {
  if (bytes.length < 12 || bytes.length > MAX_PDF_BYTES) return false;
  return hasReasonablePdfStructure(bytes);
}

export function safeSyllabusFilename(value: unknown): string {
  const clean = String(value || "syllabus.pdf").replace(/[\\/\x00-\x1f\x7f]/g, "_").trim().slice(0, 180);
  return clean || "syllabus.pdf";
}

const BASE64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
const BASE64_DECODE_TABLE = new Int8Array(128).fill(-1);
for (let i = 0; i < BASE64_CHARS.length; i++) {
  BASE64_DECODE_TABLE[BASE64_CHARS.charCodeAt(i)] = i;
}

/**
 * Decodes base64 directly into a single bounded Uint8Array without calling atob(),
 * avoiding large intermediate binary string allocations in Cloudflare Workers.
 */
export function decodeBase64Bounded(
  raw: string,
  maxBytes: number = MAX_PDF_BYTES
): { ok: true; bytes: Uint8Array } | { ok: false; error: string } {
  if (typeof raw !== "string") return { ok: false, error: "Invalid PDF encoding" };
  let start = 0;
  while (start < raw.length && raw.charCodeAt(start) <= 32) start++;
  if (raw.startsWith("data:", start)) {
    const commaIdx = raw.indexOf(",", start);
    if (commaIdx < 0) return { ok: false, error: "Invalid PDF encoding" };
    start = commaIdx + 1;
  }
  const maxEncodedChars = Math.ceil(maxBytes / 3) * 4 + 4;
  if (raw.length - start > maxEncodedChars + 1024) {
    return { ok: false, error: "Invalid or oversized PDF payload" };
  }

  let validCount = 0;
  let padCount = 0;
  let sawPad = false;
  for (let i = start; i < raw.length; i++) {
    const code = raw.charCodeAt(i);
    if (code <= 32) continue;
    if (code === 61 /* '=' */) {
      sawPad = true;
      padCount++;
      if (padCount > 2) return { ok: false, error: "Invalid PDF encoding" };
      validCount++;
      continue;
    }
    if (sawPad || code >= 128 || BASE64_DECODE_TABLE[code] < 0) {
      return { ok: false, error: "Invalid PDF encoding" };
    }
    validCount++;
  }
  if (validCount === 0 || validCount % 4 !== 0) {
    return { ok: false, error: "Invalid PDF encoding" };
  }
  const decodedLength = (validCount / 4) * 3 - padCount;
  if (decodedLength <= 0 || decodedLength > maxBytes) {
    return { ok: false, error: "Invalid or oversized PDF payload" };
  }

  const out = new Uint8Array(decodedLength);
  let outPos = 0;
  let buf = 0;
  let bits = 0;
  for (let i = start; i < raw.length; i++) {
    const code = raw.charCodeAt(i);
    if (code <= 32 || code === 61) continue;
    buf = (buf << 6) | BASE64_DECODE_TABLE[code];
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      if (outPos < decodedLength) {
        out[outPos++] = (buf >>> bits) & 0xff;
      }
    }
  }
  return { ok: true, bytes: out };
}

function normalizeCutoffs(value: unknown): Record<string, number> | null {
  return normalizeFlexibleCutoffs(value);
}

function storedCutoffs(raw: string | undefined): Record<string, number> {
  return safeStoredCutoffs(raw);
}

function normalizeAccessRule(raw: unknown, fallback: AccessRule = "free"): AccessRule | null {
  if (raw === undefined || raw === null || raw === "") return fallback;
  const val = String(raw).trim().toLowerCase();
  if (val === "free" || val === "premium" || val === "first_n_free") return val;
  return null;
}

function normalizeCutoffMode(raw: unknown, fallback: CutoffMode = "off"): CutoffMode | null {
  if (raw === undefined || raw === null || raw === "") return fallback;
  const val = String(raw).trim().toLowerCase();
  if (val === "off" || val === "manual" || val === "auto") return val;
  return null;
}

function normalizeTargetExamDate(raw: unknown, fallback: string = ""): { valid: boolean; value: string } {
  if (raw === undefined) return { valid: true, value: fallback };
  if (raw === null) return { valid: true, value: "" };
  const val = String(raw).trim();
  if (!val) return { valid: true, value: "" };
  if (!/^\d{4}-\d{2}-\d{2}$/.test(val) || !Number.isFinite(Date.parse(val))) {
    return { valid: false, value: "" };
  }
  return { valid: true, value: val };
}

function normalizeAvatarUrlInput(raw: unknown, fallback: string = ""): { valid: boolean; value: string } {
  if (raw === undefined) return { valid: true, value: fallback };
  if (raw === null) return { valid: true, value: "" };
  const val = String(raw).trim();
  if (!val) return { valid: true, value: "" };
  if (val.length > 500) return { valid: false, value: "" };
  if (val.startsWith("/api/exams/") || val.startsWith("https://") || val.startsWith("http://")) {
    return { valid: true, value: val };
  }
  return { valid: false, value: "" };
}

function parseJsonObjectSafe(raw: unknown): Record<string, unknown> {
  if (!raw) return {};
  if (typeof raw === "object" && !Array.isArray(raw)) return raw as Record<string, unknown>;
  try {
    const parsed = JSON.parse(String(raw));
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
  } catch {
    return {};
  }
}

function parseJsonSectionsSafe(raw: unknown): ExamSectionRule[] {
  if (!raw) return [];
  if (Array.isArray(raw)) return raw as ExamSectionRule[];
  try {
    const parsed = JSON.parse(String(raw));
    return Array.isArray(parsed) ? (parsed as ExamSectionRule[]) : [];
  } catch {
    return [];
  }
}

export interface ExamGroupedCounts {
  liveTestCount: number;
  totalTestCount: number;
  subExamCount: number;
  questionBankCount: number;
  topicCount: number;
}

export async function loadExamGroupedCounts(
  db: D1Database,
  examRows: ReadonlyArray<Pick<ExamRow, "id" | "parent_exam_id" | "deleted_at">>
): Promise<Map<string, ExamGroupedCounts>> {
  const bankCountMap = new Map<string, number>();
  const topicCountMap = new Map<string, number>();
  const subCountMap = new Map<string, number>();
  const directTestCounts = new Map<string, { live: number; total: number }>();

  await Promise.all([
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM questions GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .then(({ results }) => {
        for (const r of results || []) {
          if (r?.exam_id) bankCountMap.set(r.exam_id, Number(r.cnt || 0));
        }
      })
      .catch(() => {}),
    db
      .prepare("SELECT exam_id, COUNT(*) AS cnt FROM exam_topics GROUP BY exam_id")
      .all<{ exam_id: string; cnt: number }>()
      .then(({ results }) => {
        for (const r of results || []) {
          if (r?.exam_id) topicCountMap.set(r.exam_id, Number(r.cnt || 0));
        }
      })
      .catch(() => {}),
    db
      .prepare(
        `SELECT exam_id,
                COUNT(*) AS total_cnt,
                COALESCE(SUM(CASE WHEN LOWER(COALESCE(status, '')) IN ('live', 'published') THEN 1 ELSE 0 END), 0) AS live_cnt
         FROM generated_tests
         GROUP BY exam_id`
      )
      .all<{ exam_id: string; total_cnt: number; live_cnt: number }>()
      .then(({ results }) => {
        for (const r of results || []) {
          if (r?.exam_id) {
            directTestCounts.set(r.exam_id, {
              live: Number(r.live_cnt || 0),
              total: Number(r.total_cnt || 0),
            });
          }
        }
      })
      .catch(() => {}),
    db
      .prepare(
        `SELECT parent_exam_id, COUNT(*) AS cnt
         FROM exams
         WHERE COALESCE(deleted_at, 0) = 0 AND COALESCE(parent_exam_id, '') != ''
         GROUP BY parent_exam_id`
      )
      .all<{ parent_exam_id: string; cnt: number }>()
      .then(({ results }) => {
        for (const r of results || []) {
          if (r?.parent_exam_id) subCountMap.set(r.parent_exam_id, Number(r.cnt || 0));
        }
      })
      .catch(async () => {
        try {
          const { results } = await db
            .prepare(
              `SELECT parent_exam_id, COUNT(*) AS cnt
               FROM exams
               WHERE COALESCE(parent_exam_id, '') != ''
               GROUP BY parent_exam_id`
            )
            .all<{ parent_exam_id: string; cnt: number }>();
          for (const r of results || []) {
            if (r?.parent_exam_id) subCountMap.set(r.parent_exam_id, Number(r.cnt || 0));
          }
        } catch {}
      }),
  ]);

  const childLiveSum = new Map<string, number>();
  const childTotalSum = new Map<string, number>();
  for (const row of examRows) {
    if (!row || Number(row.deleted_at || 0) > 0) continue;
    const pid = String(row.parent_exam_id || "").trim();
    if (!pid) continue;
    const direct = directTestCounts.get(row.id);
    if (direct) {
      childLiveSum.set(pid, (childLiveSum.get(pid) || 0) + direct.live);
      childTotalSum.set(pid, (childTotalSum.get(pid) || 0) + direct.total);
    }
  }

  const out = new Map<string, ExamGroupedCounts>();
  for (const row of examRows) {
    if (!row?.id) continue;
    const direct = directTestCounts.get(row.id) || { live: 0, total: 0 };
    const subCount = subCountMap.get(row.id) ?? 0;
    const liveTestCount = direct.live + (childLiveSum.get(row.id) || 0);
    const totalTestCount = direct.total + (childTotalSum.get(row.id) || 0);
    out.set(row.id, {
      liveTestCount,
      totalTestCount,
      subExamCount: subCount,
      questionBankCount: bankCountMap.get(row.id) ?? 0,
      topicCount: topicCountMap.get(row.id) ?? 0,
    });
  }
  return out;
}

/** Shared destination guard for both name-edit entry points. Values remain bound. */
function examDestinationGuard(name?: string, parent?: string): { sql: string; bindings: string[] } {
  if (name === undefined && parent === undefined) return { sql: "1", bindings: [] };
  const nameSql = name === undefined ? "exams.exam_name" : "?";
  const parentSql = parent === undefined ? "exams.parent_exam_id" : "?";
  const pair = [...(name === undefined ? [] : [name]), ...(parent === undefined ? [] : [parent])];
  return {
    sql: `((LOWER(exams.exam_name) = LOWER(${nameSql}) AND COALESCE(exams.parent_exam_id, '') = COALESCE(${parentSql}, ''))
      OR NOT EXISTS (SELECT 1 FROM exams AS sibling WHERE LOWER(sibling.exam_name) = LOWER(${nameSql})
      AND COALESCE(sibling.parent_exam_id, '') = COALESCE(${parentSql}, '') AND sibling.id != exams.id))`,
    bindings: [...pair, ...pair],
  };
}
const MAX_CANONICAL_SYLLABUS_URL_LEN = 2048;
const MAX_STAGING_TOKEN_URL_LEN = 8192;

function maxAllowedSyllabusUrlLength(rawUrl: string): number {
  return rawUrl.startsWith("/api/admin/ai/syllabus-stage/preview?") && rawUrl.includes("reviewToken=")
    ? MAX_STAGING_TOKEN_URL_LEN
    : MAX_CANONICAL_SYLLABUS_URL_LEN;
}

function extractReviewTokenFromPayloadOrUrl(bodyToken: unknown, rawUrl: string): string {
  const fromBody = String(bodyToken ?? "").trim();
  if (fromBody) return fromBody;
  if (!rawUrl || !rawUrl.includes("reviewToken=")) return "";
  try {
    return String(new URL(rawUrl, "https://eve.local").searchParams.get("reviewToken") || "").trim();
  } catch {
    return "";
  }
}

function hasManageExamsPermissionForUser(user: AuthUser | undefined): boolean {
  const u = user as unknown as { isAdmin?: boolean; isOwner?: boolean; rights?: string[] } | undefined;
  return Boolean(
    u?.isOwner ||
      (Array.isArray(u?.rights) ? u.rights.includes("manage_exams") : u?.isAdmin)
  );
}

/** Shared create/edit attachment association, optionally gated by the edit audit witness. */
function buildExamAttachmentLinkStmt(
  db: D1Database,
  linkCols: Set<string>,
  nowMs: number,
  doc: OfficialDocumentRecord,
  target: {
    examId: string;
    examName: string;
    boardName?: string;
    post?: string;
    department?: string;
    subject?: string;
    paper?: string;
    paperRole?: PaperRole;
    stage?: string;
    level?: string;
    officialYear?: number | null;
    pageRange?: string;
    sectionLabel?: string;
    sourceUrl?: string;
    fileName?: string;
    reviewVerifyJson?: string;
    captureMethod?: OfficialCaptureMethod;
    forceAdminUploaded?: boolean;
  },
  auditId?: string
): D1PreparedStatement | null {
  if (linkCols.size === 0) return null;
  const scope = buildOfficialAssociationScope({
    examId: target.examId,
    examName: target.examName,
    boardName: target.boardName || doc.boardName,
    post: target.post,
    department: target.department || doc.department,
    subject: target.subject || doc.subject,
    paper: target.paper || doc.paper,
    paperRole: target.paperRole,
    stage: target.stage,
    level: target.level,
  });
  const effYear = target.officialYear ?? doc.officialYear ?? null;
  const rank = computeEditionRank({ officialYear: effYear, editionLabel: doc.editionLabel, fileName: doc.fileName });
  const guard = auditId ? " WHERE EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)" : "";
  const guardBinds = auditId ? [auditId] : [];
  const compat = checkScopedDocumentCompatibility(doc, {
    examName: target.examName,
    boardName: target.boardName,
    post: target.post,
    department: target.department,
    subject: target.subject,
    paper: target.paper,
    stage: target.stage,
    level: target.level,
    paperRole: target.paperRole,
    officialYear: target.officialYear,
    pageRange: target.pageRange,
  });
  // S2C R2 + Batch 1.7 R2 + Batch 2.0 R8 + Mission 1 R1: Client-supplied custom page ranges,
  // manual uploads, and reviewed per-link attachments never establish verified_official (even
  // when SHA-deduplicated with a verified_official document row from another exam).
  const linkVerStatus =
    !target.forceAdminUploaded &&
    !target.reviewVerifyJson &&
    !isReviewedUnverifiedDocument(doc) &&
    isApprovedOfficialDocument(doc) &&
    compat.compatible &&
    !compat.hasCustomUnverifiedPageRange &&
    doc.verificationStatus === "verified_official" &&
    doc.captureMethod === "worker_fetch"
      ? "verified_official"
      : "admin_uploaded";
  const linkCaptureMethod: OfficialCaptureMethod =
    linkVerStatus === "verified_official"
      ? doc.captureMethod
      : (target.captureMethod === "webview_capture" ? "webview_capture" : (target.captureMethod || (doc.captureMethod === "worker_fetch" && target.forceAdminUploaded ? "admin_upload" : doc.captureMethod)));
  const linkVerifyJson =
    linkVerStatus === "verified_official"
      ? doc.verifyJson
      : bindReviewVerifyJsonToExamId(target.reviewVerifyJson || "", scope.examId);
  const linkPageRange = compat.hasCustomUnverifiedPageRange ? (target.pageRange || "") : (doc.syllabusPageRange || target.pageRange || "");
  const linkId = `odlnk_${doc.id.slice(0, 12)}_${crypto.randomUUID().slice(0, 12)}`;
  if (linkCols.has("cycle_year_key")) {
    return db
      .prepare(
        `INSERT INTO official_document_links (
           id, document_id, exam_id, exam_key, board_key, post_key,
           department_key, subject_key, paper_key, level_key,
           stage_key, paper_role, cycle_year_key, syllabus_page_range, section_label,
           verify_json, verification_status, capture_method, source_url, file_name,
           official_year, edition_rank, is_latest, superseded_at, superseded_by_doc_id,
           created_at, updated_at
         ) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, NULL, '', ?, ?${guard || " WHERE 1=1"}
         ON CONFLICT(document_id, exam_id, exam_key, board_key, post_key, department_key, subject_key, paper_key, level_key, stage_key, paper_role, cycle_year_key) DO UPDATE SET
           syllabus_page_range = excluded.syllabus_page_range,
           section_label = excluded.section_label,
           verify_json = excluded.verify_json, verification_status = excluded.verification_status,
           capture_method = excluded.capture_method, source_url = excluded.source_url, file_name = excluded.file_name,
           is_latest = 1, superseded_at = NULL, superseded_by_doc_id = '',
           updated_at = excluded.updated_at`
      )
      .bind(
        linkId, doc.id, scope.examId, scope.examKey, scope.boardKey, scope.postKey,
        scope.departmentKey, scope.subjectKey, scope.paperKey, scope.levelKey,
        scope.stageKey, scope.paperRole, effYear ?? 0, linkPageRange, target.sectionLabel || "",
        linkVerifyJson, linkVerStatus, linkCaptureMethod, target.sourceUrl || doc.sourceUrl, target.fileName || doc.fileName,
        effYear, rank, nowMs, nowMs, ...guardBinds
      );
  }
  if (linkCols.has("paper_role") && linkCols.has("syllabus_page_range")) {
    return db
      .prepare(
        `INSERT INTO official_document_links (
           id, document_id, exam_id, exam_key, board_key, post_key,
           department_key, subject_key, paper_key, level_key,
           stage_key, paper_role, syllabus_page_range, section_label,
           verify_json, verification_status, capture_method, source_url, file_name,
           official_year, edition_rank, is_latest, superseded_at, superseded_by_doc_id,
           created_at, updated_at
         ) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, NULL, '', ?, ?${guard || " WHERE 1=1"}
         ON CONFLICT(document_id, exam_key, department_key, subject_key, paper_key, level_key, exam_id) DO UPDATE SET
           syllabus_page_range = excluded.syllabus_page_range,
           section_label = excluded.section_label,
           verify_json = excluded.verify_json, verification_status = excluded.verification_status,
           capture_method = excluded.capture_method, source_url = excluded.source_url, file_name = excluded.file_name,
           is_latest = 1, superseded_at = NULL, superseded_by_doc_id = '',
           updated_at = excluded.updated_at`
      )
      .bind(
        linkId, doc.id, scope.examId, scope.examKey, scope.boardKey, scope.postKey,
        scope.departmentKey, scope.subjectKey, scope.paperKey, scope.levelKey,
        scope.stageKey, scope.paperRole, linkPageRange, target.sectionLabel || "",
        linkVerifyJson, linkVerStatus, linkCaptureMethod, target.sourceUrl || doc.sourceUrl, target.fileName || doc.fileName,
        effYear, rank, nowMs, nowMs, ...guardBinds
      );
  }
  return db
    .prepare(
      `INSERT INTO official_document_links (
         id, document_id, exam_id, exam_key, board_key, post_key,
         department_key, subject_key, paper_key, level_key,
         official_year, edition_rank, is_latest, superseded_at, superseded_by_doc_id,
         created_at, updated_at
       ) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, NULL, '', ?, ?${guard || " WHERE 1=1"}
       ON CONFLICT(document_id, exam_key, department_key, subject_key, paper_key, level_key, exam_id) DO UPDATE SET
         is_latest = 1, superseded_at = NULL, superseded_by_doc_id = '',
           updated_at = excluded.updated_at`
    )
    .bind(
      linkId, doc.id, scope.examId, scope.examKey, scope.boardKey, scope.postKey,
      scope.departmentKey, scope.subjectKey, scope.paperKey, scope.levelKey,
      effYear, rank, nowMs, nowMs, ...guardBinds
    );
}

async function buildClearExamAttachmentStatements(db: D1Database, id: string, auditId: string, nowMs: number): Promise<D1PreparedStatement[]> {
  const linkCols = await getTableColumns(db, "official_document_links");
  if (!linkCols.size) return [];
  const guard = "EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)";
  return [
    db.prepare(`UPDATE official_document_links SET is_latest=0, superseded_at=?,
      superseded_by_doc_id='', updated_at=? WHERE exam_id=? AND is_latest=1 AND ${guard}`)
      .bind(nowMs, nowMs, id, auditId),
    db.prepare(`UPDATE official_documents SET is_latest=0, superseded_at=?, superseded_by_doc_id='', updated_at=?
      WHERE ${guard} AND id IN (SELECT document_id FROM official_document_links WHERE exam_id=?
        AND is_latest=0 AND superseded_at=? AND superseded_by_doc_id='')
      AND NOT EXISTS (SELECT 1 FROM official_document_links l WHERE l.document_id=official_documents.id AND l.is_latest=1)`)
      .bind(nowMs, nowMs, auditId, id, nowMs),
  ];
}

async function buildReplaceExamAttachmentStatements(
  db: D1Database, id: string, auditId: string, nowMs: number, previousUrl: string,
  doc: OfficialDocumentRecord, target: Parameters<typeof buildExamAttachmentLinkStmt>[4]
): Promise<D1PreparedStatement[]> {
  const linkCols = await getTableColumns(db, "official_document_links");
  const link = buildExamAttachmentLinkStmt(db, linkCols, nowMs, doc, target, auditId);
  if (!link) throw new Error("Official attachment link schema unavailable");
  const guard = "EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)";
  const previousRef = extractSyllabusStorageRef(previousUrl);
  // Retire the former primary and replace any association for the same bytes;
  // independent alternate-paper associations remain available.
  return [
    db.prepare(`UPDATE official_document_links SET is_latest=0, superseded_at=?, superseded_by_doc_id=?, updated_at=?
      WHERE exam_id=? AND is_latest=1 AND ${guard}
        AND (document_id=? OR document_id IN (SELECT id FROM official_documents WHERE storage_ref=?))`)
      .bind(nowMs, doc.id, nowMs, id, auditId, doc.id, previousRef),
    link,
    db.prepare(`UPDATE official_documents SET is_latest=1, superseded_at=NULL, superseded_by_doc_id=''
      WHERE id=? AND revoked_at IS NULL AND ${guard}`).bind(doc.id, auditId),
    db.prepare(`UPDATE official_documents SET is_latest=0, superseded_at=?, superseded_by_doc_id=?, updated_at=?
      WHERE id != ? AND ${guard}
        AND id IN (SELECT document_id FROM official_document_links WHERE exam_id=? AND is_latest=0
          AND superseded_at=? AND superseded_by_doc_id=?)
        AND NOT EXISTS (SELECT 1 FROM official_document_links l WHERE l.document_id=official_documents.id AND l.is_latest=1)`)
      .bind(nowMs, doc.id, nowMs, doc.id, auditId, id, nowMs, doc.id),
  ];
}

/** A fresh audit witness gates the existing denormalized-name updates. */
function examNameCascades(db: D1Database, id: string, name: string, auditId: string): D1PreparedStatement[] {
  return [
    db.prepare("UPDATE generated_tests SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
    db.prepare("UPDATE attempts SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
    db.prepare("UPDATE leaderboard SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
    db.prepare("UPDATE bookmarks SET exam_name = ? WHERE exam_id = ? AND EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)").bind(name, id, auditId),
  ];
}

function resolveSyllabusUploadedAt(row: ExamRow): number {
  const direct = Number(row.syllabus_uploaded_at || 0);
  if (direct > 0) return direct;
  const rawUrl = String(row.syllabus_url || "");
  const match = rawUrl.match(/[?&]v=(\d{10,16})/);
  if (match) {
    const parsed = Number(match[1]);
    if (Number.isFinite(parsed) && parsed > 0) return parsed;
  }
  return 0;
}

export async function canViewExamPrompts(
  db: D1Database,
  user: AuthUser | undefined,
  env: Env
): Promise<boolean> {
  if (!user?.isAdmin || !user.email) return false;
  try {
    const perms = await getAdminPermissions(db, user.email, env);
    return Boolean(
      perms &&
        (perms.rights.includes("manage_exams") ||
          perms.rights.includes("manage_generated_tests"))
    );
  } catch {
    return false;
  }
}

export interface OfficialSyllabusMeta {
  documentId: string;
  linkId: string;
  sha256: string;
  boardName: string;
  department: string;
  post: string;
  subject: string;
  paper: string;
  paperRole: PaperRole;
  stage: string;
  level: string;
  sectionLabel: string;
  officialYear: number | null;
  syllabusPageRange: string;
  sourceUrl: string;
  fileName: string;
  captureMethod: string;
  verificationStatus: string;
  officialVerified: boolean;
  revoked: boolean;
  revokedAt: number | null;
  revokeReason: string;
  isLatest: boolean;
  sourceMirrorHost?: string;
  blueprintStatus?: string;
  historicalPatternStatus?: string;
}

export function computeServerOfficialVerified(
  doc: OfficialDocumentRecord | null | undefined,
  compat?: { compatible: boolean; hasCustomUnverifiedPageRange?: boolean } | null
): boolean {
  if (!doc) return false;
  if (!isApprovedOfficialDocument(doc)) return false;
  if (doc.revokedAt !== null && doc.revokedAt !== undefined) return false;
  if (doc.verificationStatus !== "verified_official") return false;
  if (doc.captureMethod !== "worker_fetch") return false;
  if (compat && (!compat.compatible || compat.hasCustomUnverifiedPageRange)) return false;
  return true;
}

export function buildOfficialSyllabusMeta(
  doc: OfficialDocumentRecord,
  options?: {
    linkId?: string;
    boardName?: string;
    department?: string;
    post?: string;
    subject?: string;
    paper?: string;
    paperRole?: PaperRole;
    stage?: string;
    level?: string;
    sectionLabel?: string;
    officialYear?: number | null;
    syllabusPageRange?: string;
    sourceUrl?: string;
    fileName?: string;
    captureMethod?: string;
    verificationStatus?: string;
    isLatest?: boolean;
    sourceMirrorHost?: string;
    blueprintStatus?: string;
    historicalPatternStatus?: string;
    compat?: { compatible: boolean; hasCustomUnverifiedPageRange?: boolean } | null;
  }
): OfficialSyllabusMeta {
  const revoked = doc.revokedAt !== null && doc.revokedAt !== undefined;
  let mirrorHost = String(options?.sourceMirrorHost || "").trim().toLowerCase();
  if (!mirrorHost && doc.verifyJson) {
    try {
      const parsed = JSON.parse(doc.verifyJson);
      mirrorHost = String(parsed?.sourceMirrorHost || "").trim().toLowerCase();
      if (!mirrorHost && (parsed?.sourceIsMirror || parsed?.mirrorSourceUrl)) {
        mirrorHost = "mirror";
      }
    } catch {
      // ignore malformed verify_json
    }
  }
  const effCap = options?.captureMethod !== undefined ? options.captureMethod : (doc.captureMethod || "admin_upload");
  const effVer = revoked
    ? "unverified"
    : (options?.verificationStatus !== undefined ? options.verificationStatus : (doc.verificationStatus || "admin_uploaded"));
  const isLatest = options?.isLatest !== undefined ? options.isLatest : doc.isLatest;
  const serverVerified =
    isLatest &&
    !revoked &&
    !mirrorHost &&
    effVer === "verified_official" &&
    effCap === "worker_fetch" &&
    computeServerOfficialVerified(doc, options?.compat);
  return {
    documentId: doc.id,
    linkId: options?.linkId || "",
    sha256: doc.sha256,
    boardName: options?.boardName || doc.boardName || "",
    department: options?.department || doc.department || "",
    post: options?.post || "",
    subject: options?.subject || doc.subject || "",
    paper: options?.paper || doc.paper || "",
    paperRole: normalizePaperRole(options?.paperRole || doc.paperRole || ""),
    stage: options?.stage || doc.stageKey || "",
    level: options?.level || "",
    sectionLabel: options?.sectionLabel || doc.sectionLabel || "",
    officialYear: options?.officialYear ?? doc.officialYear ?? null,
    syllabusPageRange: options?.syllabusPageRange || doc.syllabusPageRange || "",
    sourceUrl: options?.sourceUrl || doc.sourceUrl || "",
    fileName: options?.fileName || doc.fileName || "",
    captureMethod: effCap,
    verificationStatus: serverVerified ? effVer : effVer === "verified_official" ? "unverified" : effVer,
    officialVerified: serverVerified,
    revoked,
    revokedAt: revoked ? Number(doc.revokedAt) : null,
    revokeReason: revoked ? String(doc.revokeReason || "") : "",
    isLatest,
    ...(mirrorHost ? { sourceMirrorHost: mirrorHost } : {}),
    ...(options?.blueprintStatus ? { blueprintStatus: options.blueprintStatus } : {}),
    historicalPatternStatus: options?.historicalPatternStatus || "unavailable",
  };
}

async function loadExamOfficialSyllabusMetaMap(
  db: D1Database,
  rows: ExamRow[]
): Promise<Map<string, OfficialSyllabusMeta>> {
  const out = new Map<string, OfficialSyllabusMeta>();
  if (!rows.length) return out;
  const examIds = rows.map((r) => r.id).filter(Boolean);
  if (!examIds.length) return out;

  const linkCols = await getTableColumns(db, "official_document_links").catch(() => new Set<string>());
  const hasDocTable = linkCols.size > 0;
  const hasStageCol = linkCols.has("stage_key");
  const hasRoleCol = linkCols.has("paper_role");
  const hasRangeCol = linkCols.has("syllabus_page_range");
  const hasSectionCol = linkCols.has("section_label");
  const hasCapCol = linkCols.has("capture_method");
  const hasVerCol = linkCols.has("verification_status");
  const hasSrcCol = linkCols.has("source_url");
  const hasFileCol = linkCols.has("file_name");

  if (hasDocTable) {
    const bpStatusByExam = new Map<string, string>();
    const bpCols = await getTableColumns(db, "exam_generation_blueprints").catch(() => new Set<string>());
    const CHUNK = 80;
    for (let i = 0; i < examIds.length; i += CHUNK) {
      const slice = examIds.slice(i, i + CHUNK);
      const placeholders = slice.map(() => "?").join(", ");
      if (bpCols.size > 0) {
        try {
          const bpRes = await db
            .prepare(
              `SELECT exam_id, status, document_id, link_id, invalidated_at
               FROM exam_generation_blueprints
               WHERE exam_id IN (${placeholders})
               ORDER BY updated_at DESC`
            )
            .bind(...slice)
            .all<any>();
          for (const br of bpRes.results || []) {
            const beid = String(br.exam_id || "");
            if (!beid || bpStatusByExam.has(beid)) continue;
            const st = br.invalidated_at !== null && br.invalidated_at !== undefined
              ? "invalidated"
              : String(br.status || "").trim().toLowerCase();
            bpStatusByExam.set(beid, `${String(br.document_id || "")}|${String(br.link_id || "")}|${st}`);
          }
        } catch {
          // ignore missing blueprint table
        }
      }
      try {
        const { results } = await db
          .prepare(
            `SELECT l.id AS link_id, l.exam_id, l.board_key, l.post_key, l.department_key, l.subject_key,
                    l.paper_key, l.level_key, l.official_year AS link_year, l.is_latest AS link_is_latest,
                    ${hasStageCol ? "l.stage_key," : "'' AS stage_key,"}
                    ${hasRoleCol ? "l.paper_role," : "'' AS paper_role,"}
                    ${hasRangeCol ? "l.syllabus_page_range AS link_page_range," : "'' AS link_page_range,"}
                    ${hasSectionCol ? "l.section_label," : "'' AS section_label,"}
                    ${hasCapCol ? "l.capture_method AS link_capture_method," : "'' AS link_capture_method,"}
                    ${hasVerCol ? "l.verification_status AS link_verification_status," : "'' AS link_verification_status,"}
                    ${hasSrcCol ? "l.source_url AS link_source_url," : "'' AS link_source_url,"}
                    ${hasFileCol ? "l.file_name AS link_file_name," : "'' AS link_file_name,"}
                    d.id AS doc_id, d.sha256, d.board_name, d.exam_key, d.exam_name, d.official_year AS doc_year,
                    d.source_url AS doc_source_url, d.source_host, d.capture_method AS doc_capture_method,
                    d.verification_status AS doc_verification_status, d.syllabus_page_range AS doc_page_range,
                    d.file_name AS doc_file_name, d.file_size_bytes, d.vault_file_id, d.vault_message_id,
                    d.storage_ref, d.doc_type, d.verify_json, d.verifier_version, d.approved_at,
                    d.revoked_at, d.revoke_reason, d.is_latest AS doc_is_latest, d.superseded_at,
                    d.superseded_by_doc_id, d.edition_label, d.department, d.subject, d.paper,
                    d.created_at, d.updated_at
             FROM official_document_links l
             JOIN official_documents d ON d.id = l.document_id
             WHERE l.exam_id IN (${placeholders})
               AND LOWER(COALESCE(d.doc_type, '')) IN ('syllabus', 'notification_with_syllabus')
             ORDER BY l.is_latest DESC,
                      (CASE WHEN l.superseded_at IS NULL THEN 1 ELSE 0 END) DESC,
                      (CASE WHEN d.revoked_at IS NULL THEN 1 ELSE 0 END) DESC,
                      l.edition_rank DESC,
                      l.updated_at DESC`
          )
          .bind(...slice)
          .all<any>();
        for (const r of results || []) {
          const eid = String(r.exam_id || "");
          if (!eid || out.has(eid)) continue;
          const linkedExam = rows.find(er => er.id === eid);
          const primaryRef = extractSyllabusStorageRef(String(linkedExam?.syllabus_url || ""));
          if (!primaryRef || primaryRef !== String(r.storage_ref || "") || Number(r.link_is_latest) !== 1) continue;
          const docRec: OfficialDocumentRecord = {
            id: String(r.doc_id || ""),
            sha256: String(r.sha256 || "").toLowerCase(),
            boardName: String(r.board_name || ""),
            examKey: String(r.exam_key || ""),
            examName: String(r.exam_name || ""),
            officialYear: r.doc_year === null || r.doc_year === undefined ? null : Number(r.doc_year),
            sourceUrl: String(r.doc_source_url || ""),
            sourceHost: String(r.source_host || ""),
            captureMethod: String(r.doc_capture_method || "admin_upload") as any,
            verificationStatus: String(r.doc_verification_status || "admin_uploaded") as any,
            syllabusPageRange: String(r.doc_page_range || ""),
            fileName: String(r.doc_file_name || ""),
            fileSizeBytes: Number(r.file_size_bytes || 0),
            vaultFileId: String(r.vault_file_id || ""),
            vaultMessageId: String(r.vault_message_id || ""),
            storageRef: String(r.storage_ref || ""),
            docType: String(r.doc_type || "unchecked"),
            verifyJson: String(r.verify_json || ""),
            verifierVersion: String(r.verifier_version || ""),
            approvedAt: r.approved_at === null || r.approved_at === undefined ? null : Number(r.approved_at),
            revokedAt: r.revoked_at === null || r.revoked_at === undefined ? null : Number(r.revoked_at),
            revokeReason: String(r.revoke_reason || ""),
            isLatest: Number(r.doc_is_latest ?? 1) === 1,
            supersededAt: r.superseded_at === null || r.superseded_at === undefined ? null : Number(r.superseded_at),
            supersededByDocId: String(r.superseded_by_doc_id || ""),
            editionLabel: String(r.edition_label || ""),
            department: String(r.department || ""),
            subject: String(r.subject || ""),
            paper: String(r.paper || ""),
            createdAt: Number(r.created_at || 0),
            updatedAt: Number(r.updated_at || 0),
          };
          const examRow = rows.find((er) => er.id === eid);
          const linkYear = r.link_year === null || r.link_year === undefined ? docRec.officialYear : Number(r.link_year);
          const linkPost = String(r.post_key || "").trim();
          const linkVer = hasVerCol
            ? String(r.link_verification_status || "unverified").trim().toLowerCase()
            : docRec.verificationStatus;
          const linkCap = hasCapCol
            ? String(r.link_capture_method || "").trim().toLowerCase()
            : docRec.captureMethod;
          const compat = checkScopedDocumentCompatibility(docRec, {
            examName: examRow?.exam_name || docRec.examName,
            boardName: String(r.board_key || docRec.boardName || ""),
            department: String(r.department_key || docRec.department || ""),
            post: linkPost,
            subject: String(r.subject_key || docRec.subject || ""),
            paper: String(r.paper_key || docRec.paper || ""),
            stage: String(r.stage_key || ""),
            level: String(r.level_key || ""),
            paperRole: normalizePaperRole(String(r.paper_role || "")),
            officialYear: linkYear,
            pageRange: String(r.link_page_range || docRec.syllabusPageRange || ""),
          });
          const rawBp = bpStatusByExam.get(eid) || "";
          let matchedBpStatus = "";
          if (rawBp) {
            const [bpDocId, bpLinkId, bpSt] = rawBp.split("|");
            if (bpDocId === docRec.id && (!bpLinkId || bpLinkId === String(r.link_id || ""))) {
              matchedBpStatus = bpSt;
            }
          }
          out.set(
            eid,
            buildOfficialSyllabusMeta(docRec, {
              linkId: String(r.link_id || ""),
              boardName: String(r.board_key || docRec.boardName || ""),
              department: String(r.department_key || docRec.department || ""),
              post: linkPost,
              subject: String(r.subject_key || docRec.subject || ""),
              paper: String(r.paper_key || docRec.paper || ""),
              paperRole: normalizePaperRole(String(r.paper_role || "")),
              stage: String(r.stage_key || ""),
              level: String(r.level_key || ""),
              sectionLabel: String(r.section_label || ""),
              officialYear: linkYear,
              syllabusPageRange: String(r.link_page_range || docRec.syllabusPageRange || ""),
              sourceUrl: String(r.link_source_url || docRec.sourceUrl || ""),
              fileName: String(r.link_file_name || docRec.fileName || ""),
              captureMethod: linkCap,
              verificationStatus: linkVer,
              isLatest: Number(r.link_is_latest ?? 1) === 1 && docRec.isLatest,
              blueprintStatus: matchedBpStatus,
              compat,
            })
          );
        }
      } catch {
        // Older DBs without official_documents/official_document_links degrade cleanly
      }
    }
  }

  return out;
}

export function mapExamRow(
  row: ExamRow,
  emojiPlacement?: EmojiPlacementPublic,
  bankQuestionCountOrCounts?: number | Partial<ExamGroupedCounts>,
  topicCount?: number,
  includeAdminPrompts: boolean = false,
  officialSyllabusMeta?: OfficialSyllabusMeta | null
) {
  const countsObj: Partial<ExamGroupedCounts> =
    typeof bankQuestionCountOrCounts === "object" && bankQuestionCountOrCounts !== null
      ? bankQuestionCountOrCounts
      : {
          questionBankCount: bankQuestionCountOrCounts,
          topicCount,
        };
  const bankQCount = countsObj.questionBankCount;
  const effectiveTopicCount = countsObj.topicCount;
  const baseMarkingRules = resolveCanonicalMarkingRules(parseJsonObjectSafe(row.marking_rules_json), {
    questionCount: row.question_count,
    negativeMarkingText: row.negative_marking_text,
    negativeMarkingValue: row.negative_marking_value,
  });
  // S2C R8: officialVerified on GET is strictly derived from authoritative official_documents/links state.
  // Never emit a stale stored true if the document is absent, revoked, superseded, or unverified.
  const markingRules: CanonicalMarkingRules =
    officialSyllabusMeta !== undefined
      ? {
          ...baseMarkingRules,
          officialVerified: Boolean(officialSyllabusMeta?.officialVerified),
        }
      : {
          ...baseMarkingRules,
          ...(baseMarkingRules.officialVerified !== undefined ? { officialVerified: false } : {}),
        };
  const sections = parseJsonSectionsSafe(row.sections_json);
  const accessRule = normalizeAccessRule(row.access_rule, "free") || "free";
  const cutoffMode = normalizeCutoffMode(row.cutoff_mode, "off") || "off";

  return {
    id: row.id,
    examName: row.exam_name,
    timeLimitMinutes: row.time_limit_minutes,
    category: row.category,
    syllabus: row.syllabus || "",
    questionCount: row.question_count,
    ...(typeof bankQCount === "number" ? { bankQuestionCount: bankQCount, questionBankCount: bankQCount } : {}),
    ...(typeof effectiveTopicCount === "number" ? { topicCount: effectiveTopicCount } : {}),
    ...(typeof countsObj.liveTestCount === "number" ? { liveTestCount: countsObj.liveTestCount } : {}),
    ...(typeof countsObj.totalTestCount === "number" ? { totalTestCount: countsObj.totalTestCount } : {}),
    ...(typeof countsObj.subExamCount === "number" ? { subExamCount: countsObj.subExamCount } : {}),
    cutoffs: storedCutoffs(row.cutoffs_json),
    officialCutoffs: storedCutoffs(row.official_cutoffs_json),
    officialCutoffYear: Math.max(0, Number(row.official_cutoff_year || 0)),
    cutoffMode,
    autoCutoffMinSample: Math.max(5, Math.min(500, Number(row.auto_cutoff_min_sample ?? 30) || 30)),
    accessRule,
    freeMockLimit: Math.max(0, Number(row.free_mock_limit || 0)),
    targetExamDate: String(row.target_exam_date || ""),
    enableFullTests: row.enable_full_tests === undefined ? true : Boolean(row.enable_full_tests),
    enableTopicTests: row.enable_topic_tests === undefined ? true : Boolean(row.enable_topic_tests),
    enablePyqTests: row.enable_pyq_tests === undefined ? true : Boolean(row.enable_pyq_tests),
    enableLeaderboard: row.enable_leaderboard === undefined ? true : Boolean(row.enable_leaderboard),
    deletedAt: Number(row.deleted_at || 0),
    markingRules,
    sections,
    ...(includeAdminPrompts ? { customPromptNotes: row.custom_prompt_notes || "" } : {}),
    autoGenerationEnabled: Boolean(row.auto_generation_enabled),
    autoGenTime: row.auto_gen_time,
    autoGenCount: Math.max(1, Math.min(10, Number(row.auto_gen_count ?? 1) || 1)),
    timezone: row.timezone,
    testNumber: row.test_number,
    syllabusUrl: isPublicSyllabusUrl(String(row.syllabus_url || "")) ? String(row.syllabus_url || "").trim() : "",
    syllabusFileName: isPublicSyllabusUrl(String(row.syllabus_url || "")) ? (row.syllabus_file_name || "") : "",
    syllabusSizeBytes: Number(row.syllabus_size_bytes || 0),
    syllabusUploadedAt: resolveSyllabusUploadedAt(row),
    ...(includeAdminPrompts
      ? {
          generationPrompt: row.generation_prompt || "",
          aiPrompt: String(row.ai_prompt ?? row.generation_prompt ?? "").trim(),
        }
      : {}),
    aiLanguage: normalizeAiLanguage(row.ai_language),
    aiDifficulty: normalizeAiDifficulty(row.ai_difficulty),
    difficultyMode: normalizeAiDifficulty(row.ai_difficulty),
    imageUrl: row.image_url || "",
    avatarUrl: String(row.avatar_url || row.image_url || "").trim(),
    avatarEmoji: String(row.avatar_emoji || "").trim(),
    avatarColor: typeof row.avatar_color === "number" ? row.avatar_color : null,
    lastGeneratedDate: row.last_generated_date || "",
    lastFullGeneratedDate: row.last_full_generated_date || "",
    lastTopicGeneratedDate: row.last_topic_generated_date || "",
    lastManualGeneratedAt: Number(row.last_manual_generated_at || 0),
    topicTestCounter: Number(row.topic_test_counter || 0),
    consecutiveGenFailures: Number(row.consecutive_gen_failures || 0),
    nextRetryAfter: Number(row.next_retry_after || 0),
    topicConsecutiveGenFailures: Number(row.topic_consecutive_gen_failures || 0),
    topicNextRetryAfter: Number(row.topic_next_retry_after || 0),
    topicAutoGenEnabled: Boolean(row.topic_auto_gen_enabled),
    topicQuestionsPerTest: Math.max(5, Math.min(50, Number(row.topic_questions_per_test ?? 20) || 20)),
    topicTargetSetsPerTopic: Math.max(1, Math.min(10, Number(row.topic_target_sets_per_topic ?? 3) || 3)),
    topicDailyCount: Math.max(1, Math.min(5, Number(row.topic_daily_count ?? 1) || 1)),
    lastGenerationStatus: row.last_generation_status || "",
    lastGenerationError: row.last_generation_error || "",
    lastGenerationTime: row.last_generation_time || 0,
    negativeMarkingText: row.negative_marking_text || "0",
    negativeMarkingValue: row.negative_marking_value ?? 0,
    parentExamId: row.parent_exam_id || "",
    publishMode: row.publish_mode || "inherit",
    displayOrder: Number(row.display_order || 0),
    easyEveryNTests: Number(row.easy_every_n_tests || 0),
    syllabusOutline: String(row.syllabus_outline || ""),
    officialSyllabusUrl: String(row.official_syllabus_url || ""),
    syllabusHash: String(row.syllabus_hash || ""),
    syllabusCheckedAt: Number(row.syllabus_checked_at || 0),
    leaderboardTheme: normalizeLeaderboardTheme(row.leaderboard_theme),
    ...(officialSyllabusMeta ? { officialSyllabusMeta } : {}),
    ...(emojiPlacement ? { emoji: emojiPlacement } : {}),
  };
}

// GET /api/exams - List all exams with SQL grouped test & sub-exam counts
examRoutes.get("/", async (c) => {
  const isStaff = Boolean(c.get("user")?.isAdmin);
  // R5: Staff/admin list read uses primary DB so edit/create/reopen never sees a stale replica.
  const db = isStaff ? c.env.DB : getReadDb(c.env.DB);
  const includeDeleted = isStaff && c.req.query("includeDeleted") === "1";
  const includeAdminPrompts = await canViewExamPrompts(db, c.get("user"), c.env);
  if (!isStaff) {
    const cached = await matchStudentEdgeCache(c);
    if (cached) return cached;
  }
  const { results } = await db
    .prepare("SELECT * FROM exams ORDER BY display_order ASC, exam_name ASC")
    .all<ExamRow>();
  const allRows = results || [];
  const activeRows = includeDeleted ? allRows : allRows.filter((r) => Number(r.deleted_at || 0) === 0);
  const visibleRows = isStaff ? activeRows : filterVisibleExamsForStudents(activeRows);

  let examPlacements = new Map<string, EmojiPlacementPublic>();
  let categoryPlacements: Record<string, EmojiPlacementPublic> = {};
  try {
    const placements = await getActiveEmojiPlacements(db, c.env);
    examPlacements = placements.examPlacements;
    categoryPlacements = placements.categoryPlacements;
  } catch {}

  const [groupedCounts, officialMetaMap] = await Promise.all([
    loadExamGroupedCounts(db, activeRows),
    loadExamOfficialSyllabusMetaMap(db, visibleRows),
  ]);

  const list = visibleRows.map((r) =>
    mapExamRow(
      r,
      examPlacements.get(r.id),
      groupedCounts.get(r.id) ?? {
        liveTestCount: 0,
        totalTestCount: 0,
        subExamCount: 0,
        questionBankCount: 0,
        topicCount: 0,
      },
      undefined,
      includeAdminPrompts,
      officialMetaMap.get(r.id) ?? null
    )
  );
  if (!isStaff) {
    return storeStudentEdgeCache(c, c.json({ success: true, data: list, categoryEmoji: categoryPlacements }));
  }
  c.header("Cache-Control", "no-store");
  return c.json({ success: true, data: list, categoryEmoji: categoryPlacements });
});

// GET /api/exams/:id - Single exam details
examRoutes.get("/:id", async (c) => {
  const id = c.req.param("id") || "";
  const isStaff = Boolean(c.get("user")?.isAdmin);
  // R5: Admin/staff read-after-write uses primary DB so edit/reopen never reads a stale replica.
  const db = isStaff ? c.env.DB : getReadDb(c.env.DB);
  const row = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();

  if (!row || (!isStaff && Number(row.deleted_at || 0) > 0)) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  if (!isStaff && !(await isExamRowVisibleToStudents(db, row))) {
    return c.json({ success: false, error: "Exam is not available" }, 403);
  }

  let emojiPlacement: EmojiPlacementPublic | undefined;
  try {
    const { examPlacements } = await getActiveEmojiPlacements(db, c.env);
    emojiPlacement = examPlacements.get(id);
  } catch {}

  const { results: treeRows } = await db
    .prepare("SELECT id, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at FROM exams WHERE id = ? OR parent_exam_id = ?")
    .bind(id, id)
    .all<ExamRow>()
    .catch(() => ({ results: [row] }));
  const [groupedCounts, officialMetaMap] = await Promise.all([
    loadExamGroupedCounts(db, treeRows || [row]),
    loadExamOfficialSyllabusMetaMap(db, [row]),
  ]);

  const includeAdminPrompts = await canViewExamPrompts(db, c.get("user"), c.env);
  if (isStaff) {
    c.header("Cache-Control", "no-store");
  }
  return c.json({
    success: true,
    data: mapExamRow(
      row,
      emojiPlacement,
      groupedCounts.get(id),
      undefined,
      includeAdminPrompts,
      officialMetaMap.get(id) ?? null
    ),
  });
});

// GET /api/exams/:id/tests - Student-safe tests list for a single exam (enforces module toggles & visibility)
examRoutes.get("/:id/tests", async (c) => {
  const id = c.req.param("id") || "";
  const user = c.get("user");
  const db = getReadDb(c.env.DB);
  const isStaff = Boolean(user?.isAdmin);
  const examRow = await db
    .prepare(
      `SELECT id, publish_mode, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at,
              COALESCE(enable_full_tests, 1) AS enable_full_tests,
              COALESCE(enable_topic_tests, 1) AS enable_topic_tests,
              COALESCE(enable_pyq_tests, 1) AS enable_pyq_tests,
              time_limit_minutes, question_count, negative_marking_text,
              negative_marking_value, marking_rules_json
       FROM exams WHERE id = ?`
    )
    .bind(id)
    .first<ExamRow>();
  if (!examRow || (!isStaff && Number(examRow.deleted_at || 0) > 0)) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  if (!isStaff && !(await isExamRowVisibleToStudents(db, examRow))) {
    return c.json({ success: false, error: "Exam is not available" }, 403);
  }
  const canManage = isStaff && (await getAdminPermissions(db, user.email, c.env))?.rights.includes("manage_generated_tests") === true;

  const selectCols = canManage
    ? "*"
    : `id, exam_id, exam_name, test_number, title, generated_at, status,
       question_count, available_from, avatar_url, avatar_emoji, avatar_color,
       test_kind, topic_id, cycle_tag, review_status, review_note, time_limit_minutes,
       marking_rules_json, difficulty, difficulty_mode, generation_run_id,
       prompt_fingerprint, validation_status, validation_report_json`;
  let query = `SELECT ${selectCols} FROM generated_tests WHERE exam_id = ?`;
  if (!canManage) {
    query += " AND status IN ('live', 'published')";
  }
  query += " ORDER BY generated_at ASC";

  const { results } = await db.prepare(query).bind(id).all<GeneratedTestRow>();
  const topicTitleMap = new Map<string, string>();
  try {
    const { results: topicRows } = await db
      .prepare("SELECT id, title FROM exam_topics WHERE exam_id = ?")
      .bind(id)
      .all<{ id: string; title: string }>();
    for (const tr of topicRows || []) {
      if (tr?.id) topicTitleMap.set(tr.id, String(tr.title || ""));
    }
  } catch {}

  const allowFull = examRow.enable_full_tests === undefined || Boolean(examRow.enable_full_tests);
  const allowTopic = examRow.enable_topic_tests === undefined || Boolean(examRow.enable_topic_tests);
  const allowPyq = examRow.enable_pyq_tests === undefined || Boolean(examRow.enable_pyq_tests);
  const examAvatarMap = await loadExamAvatarMap(db, [id]);

  const list = (results || [])
    .filter((r) => {
      if (isStaff) return true;
      const tk = normalizeTestKind(r.test_kind, r.topic_id);
      if (tk === "pyq") return allowPyq;
      if (tk === "topic") return allowTopic;
      return allowFull;
    })
    .map((r) => {
    let questionCount = r.question_count;
    if (!questionCount && r.questions_json) {
      try {
        questionCount = JSON.parse(r.questions_json).length;
      } catch {}
    }
    let validationError = "";
    if (canManage) {
      try { if (parseAndValidateQuestions(r.questions_json).length !== questionCount) throw new Error(); }
      catch { validationError = "Invalid questions, duplicate options, answer keys or question count"; }
    }
    const rulesResult = resolveEffectiveMarkingRulesWithStatus(
      examRow,
      {
        question_count: questionCount || r.question_count,
        marking_rules_json: r.marking_rules_json,
      },
      questionCount || examRow.question_count || 100
    );
    if (!rulesResult.ok && canManage) {
      validationError = validationError
        ? `${validationError}; ${rulesResult.error}`
        : rulesResult.error;
    }
    const effectiveRules = rulesResult.ok ? rulesResult.rules : null;
    const effectiveDuration = effectiveRules
      ? resolveEffectiveTestDuration(examRow.time_limit_minutes, r.time_limit_minutes, effectiveRules)
      : null;
    const topicId = String(r.topic_id || "").trim();
    const testKind = normalizeTestKind(r.test_kind, topicId);
    const resolvedAvatar = resolveTestAvatar(r, examAvatarMap);
    return {
      validationError,
      id: r.id,
      examId: r.exam_id,
      examName: r.exam_name,
      testNumber: r.test_number,
      title: r.title,
      generatedAt: r.generated_at,
      status: r.status,
      questionCount: questionCount || 0,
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
      topicTitle: topicId ? (topicTitleMap.get(topicId) || "") : "",
      cycleTag: String(r.cycle_tag || ""),
      reviewStatus: String(r.review_status || ""),
      reviewNote: String(r.review_note || ""),
      timeLimitMinutes: Number(r.time_limit_minutes || 0),
      ...(effectiveDuration
        ? {
            baseTimeLimitMinutes: effectiveDuration.baseTimeLimitMinutes,
            extraMinutesForE: effectiveDuration.extraMinutesForE,
            effectiveTimeLimitMinutes: effectiveDuration.effectiveTimeLimitMinutes,
            effectiveTimeLimitSeconds: effectiveDuration.effectiveTimeLimitSeconds,
          }
        : {}),
      ...(effectiveRules
        ? {
            omrFifthOptionEnabled: effectiveRules.omrFifthOptionEnabled,
            markingRules: effectiveRules,
          }
        : {
            markingRulesError: rulesResult.ok ? undefined : rulesResult.code,
          }),
      questions: [],
    };
  });

  return c.json({ success: true, serverNow: Date.now(), data: list });
});

// POST /api/exams - Create exam (Admin)
examRoutes.post("/", requirePermission("manage_exams"), async (c) => {
  const body = await c.req.json().catch(() => ({}));
  const name = String(body.examName || "").trim();
  const rawMetadataStatus = String(body.metadataStatus ?? body.metadata_status ?? "").trim().toLowerCase();
  const metadataUnresolved =
    body.metadataReviewRequired === true ||
    body.metadata_review_required === true ||
    rawMetadataStatus === "review_required" ||
    rawMetadataStatus === "unavailable" ||
    rawMetadataStatus === "partial";
  const requestedPublishMode = String(body.publishMode ?? "").trim().toLowerCase();
  const isDraftCreate = requestedPublishMode === "draft";
  const metadataConfirmed = body.confirmMetadata === true || body.confirm_metadata === true;
  const hasExplicitMinutes =
    body.timeLimitMinutes !== undefined &&
    body.timeLimitMinutes !== null &&
    String(body.timeLimitMinutes).trim() !== "";
  const hasExplicitQuestionCount =
    body.questionCount !== undefined &&
    body.questionCount !== null &&
    String(body.questionCount).trim() !== "";

  // EVE-4B R5: Never silently manufacture 20 questions / 30 min defaults when metadata is unresolved/review-required.
  if (!isDraftCreate && metadataUnresolved && !metadataConfirmed && (!hasExplicitMinutes || !hasExplicitQuestionCount)) {
    return c.json(
      {
        success: false,
        code: "METADATA_CONFIRMATION_REQUIRED",
        error: "Metadata is incomplete or needs review. Save as Draft or explicitly confirm question count and duration before publishing live.",
      },
      400
    );
  }

  let minutes: number;
  if (hasExplicitMinutes) {
    minutes = Number(body.timeLimitMinutes);
    if (!Number.isFinite(minutes) || minutes < 0 || minutes > 600 || (minutes === 0 && !isDraftCreate)) {
      return c.json(
        {
          success: false,
          code: minutes === 0 ? "UNTIMED_NOT_SUPPORTED" : "INVALID_DURATION",
          error: minutes === 0
            ? "Untimed exams are not supported by server-authoritative timing. Enter a duration between 1 and 600 minutes."
            : "Enter minutes between 1 and 600",
        },
        400
      );
    }
  } else if (isDraftCreate || metadataUnresolved) {
    minutes = 0;
  } else {
    minutes = 30;
  }
  const category = String(body.category || "Other").trim();
  const testNumber = String(body.testNumber || "Test 1").trim();
  let questionCount: number;
  if (hasExplicitQuestionCount) {
    const rawQ = Number(body.questionCount);
    if (isDraftCreate && Number.isInteger(rawQ) && rawQ === 0) {
      questionCount = 0;
    } else {
      const parsedQuestionCount = parseExplicitQuestionCount(body.questionCount, 0);
      if (parsedQuestionCount === null) {
        return c.json(
          { success: false, error: `questionCount must be an integer between ${EXAM_MIN_QUESTIONS} and ${EXAM_MAX_QUESTIONS}` },
          400
        );
      }
      questionCount = parsedQuestionCount;
    }
  } else if (isDraftCreate || metadataUnresolved) {
    questionCount = 0;
  } else {
    questionCount = 20;
  }
  const autoGenEnabled = body.autoGenEnabled !== false && body.autoGenerationEnabled !== false ? 1 : 0;
  const autoGenTime = String(body.autoGenTime || "00:00").trim();
  const parsedAutoGenCount = parseAutoGenCount(body.autoGenCount ?? body.auto_gen_count);
  if (!parsedAutoGenCount.valid) {
    return c.json({ success: false, error: "autoGenCount must be an integer between 1 and 10" }, 400);
  }
  const autoGenCount = parsedAutoGenCount.value;
  const parsedEasyCycle = parseEasyEveryNTests(body.easyEveryNTests ?? body.easy_every_n_tests);
  if (!parsedEasyCycle.valid) {
    return c.json({ success: false, error: "easyEveryNTests must be 0 or an integer between 2 and 10" }, 400);
  }
  const easyEveryNTests = parsedEasyCycle.value;
  const syllabusOutline = String(body.syllabusOutline ?? body.syllabus_outline ?? "").trim();
  if (syllabusOutline.length > 4000) {
    return c.json({ success: false, error: "syllabusOutline cannot exceed 4000 characters" }, 400);
  }
  const syllabusText = String(body.syllabus ?? "").trim();
  if (syllabusText.length > 10_000) {
    return c.json({ success: false, error: "syllabus cannot exceed 10000 characters" }, 400);
  }
  const rawSyllabusUrlInput = String(body.syllabusUrl ?? body.syllabus_url ?? "").trim();
  const maxParentUrlLen = maxAllowedSyllabusUrlLength(rawSyllabusUrlInput);
  if (rawSyllabusUrlInput.length > maxParentUrlLen) {
    return c.json({ success: false, code: "INVALID_SYLLABUS_URL", error: `syllabusUrl cannot exceed ${maxParentUrlLen} characters` }, 400);
  }
  const officialUrlRaw = body.officialSyllabusUrl ?? body.official_syllabus_url;
  const fallbackOfficialUrl =
    (officialUrlRaw === undefined || String(officialUrlRaw || "").trim() === "") &&
    rawSyllabusUrlInput !== "" &&
    !isValidStoredSyllabusRef(rawSyllabusUrlInput) &&
    !rawSyllabusUrlInput.startsWith("/api/admin/ai/syllabus-stage/preview?")
      ? rawSyllabusUrlInput
      : undefined;
  const resolvedOfficialInput = fallbackOfficialUrl !== undefined ? fallbackOfficialUrl : officialUrlRaw;
  const officialUrlCheck = validateOfficialSyllabusUrl(resolvedOfficialInput);
  if (fallbackOfficialUrl === undefined && !officialUrlCheck.valid) {
    return c.json({ success: false, error: officialUrlCheck.error || "Invalid officialSyllabusUrl" }, 400);
  }
  const officialSyllabusUrl = officialUrlCheck.url;
  const initialSyllabusHash = await computeStoredSyllabusHash(syllabusText, syllabusOutline);
  const timezone = String(body.timezone || "Asia/Kolkata").trim();
  const rawAiPrompt = body.aiPrompt !== undefined ? String(body.aiPrompt).trim() : "";
  const rawGenPrompt = body.generationPrompt !== undefined ? String(body.generationPrompt).trim() : "";
  const effectivePrompt = rawGenPrompt || rawAiPrompt;
  if (effectivePrompt.length > 4000) {
    return c.json({ success: false, error: "AI prompt cannot exceed 4000 characters" }, 400);
  }
  const customPromptNotes = String(body.customPromptNotes ?? body.custom_prompt_notes ?? "").trim().slice(0, 4000);
  let aiLanguage = "bilingual";
  if (body.aiLanguage !== undefined && body.aiLanguage !== null && String(body.aiLanguage).trim() !== "") {
    const lang = String(body.aiLanguage).trim().toLowerCase();
    if (!VALID_AI_LANGUAGES.has(lang)) {
      return c.json({ success: false, error: "aiLanguage must be 'english', 'hindi', or 'bilingual'" }, 400);
    }
    aiLanguage = lang;
  }
  let aiDifficulty = "mixed";
  const rawDiffInput = body.aiDifficulty !== undefined ? body.aiDifficulty : body.difficultyMode;
  if (rawDiffInput !== undefined && rawDiffInput !== null && String(rawDiffInput).trim() !== "") {
    const diff = String(rawDiffInput).trim().toLowerCase();
    if (!VALID_AI_DIFFICULTIES.has(diff)) {
      return c.json({ success: false, error: "aiDifficulty must be 'easy', 'medium', 'hard', 'extra_hard', 'mixed', 'random', or 'adaptive'" }, 400);
    }
    aiDifficulty = diff;
  }
  const imageUrlInput = normalizeAvatarUrlInput(body.imageUrl, "");
  if (!imageUrlInput.valid) {
    return c.json({ success: false, error: "Invalid imageUrl" }, 400);
  }
  const avatarUrlInput = normalizeAvatarUrlInput(body.avatarUrl ?? body.imageUrl, "");
  if (!avatarUrlInput.valid) {
    return c.json({ success: false, error: "Invalid avatarUrl" }, 400);
  }
  const imageUrl = imageUrlInput.value || avatarUrlInput.value;
  const avatarUrl = avatarUrlInput.value;
  const avatarEmoji = String(body.avatarEmoji ?? body.avatar_emoji ?? "").trim().slice(0, 64);
  const rawAvatarColor = body.avatarColor ?? body.avatar_color;
  const hasAvatarColor = rawAvatarColor !== undefined && rawAvatarColor !== null && String(rawAvatarColor).trim() !== "";
  const avatarColor = hasAvatarColor ? Math.round(Number(rawAvatarColor)) : -1;
  if (hasAvatarColor && (!Number.isInteger(avatarColor) || avatarColor < -1 || avatarColor > 30)) {
    return c.json({ success: false, error: "avatarColor must be an integer between -1 and 30" }, 400);
  }

  const syllabusFileName = String(body.syllabusFileName ?? body.syllabus_file_name ?? "").trim().slice(0, 180);
  const sizeCheck = validateSyllabusSizeBytesInput(body.syllabusSizeBytes ?? body.syllabus_size_bytes);
  if (!sizeCheck.valid) {
    return c.json({ success: false, code: "INVALID_SYLLABUS_SIZE", error: sizeCheck.error }, 400);
  }
  const hashCheck = validateSyllabusHashInput(body.syllabusHash ?? body.syllabus_hash ?? body.sha256);
  if (!hashCheck.valid) {
    return c.json({ success: false, code: "INVALID_SYLLABUS_HASH", error: hashCheck.error }, 400);
  }
  const syllabusSizeBytesInput = sizeCheck.value;
  const stagedSyllabusShaInput = hashCheck.value;

  const accessRule = normalizeAccessRule(body.accessRule ?? body.access_rule, "free");
  if (!accessRule) {
    return c.json({ success: false, error: "accessRule must be 'free', 'premium', or 'first_n_free'" }, 400);
  }
  const freeMockLimitRaw = body.freeMockLimit ?? body.free_mock_limit;
  const freeMockLimit = freeMockLimitRaw !== undefined && freeMockLimitRaw !== null && String(freeMockLimitRaw).trim() !== ""
    ? Number(freeMockLimitRaw)
    : (accessRule === "first_n_free" ? 1 : 0);
  if (!Number.isInteger(freeMockLimit) || freeMockLimit < 0 || freeMockLimit > 1000) {
    return c.json({ success: false, error: "freeMockLimit must be an integer between 0 and 1000" }, 400);
  }

  const targetDateCheck = normalizeTargetExamDate(body.targetExamDate ?? body.target_exam_date, "");
  if (!targetDateCheck.valid) {
    return c.json({ success: false, error: "targetExamDate must use YYYY-MM-DD format" }, 400);
  }
  const targetExamDate = targetDateCheck.value;

  const enableFullTests = (body.enableFullTests ?? body.enable_full_tests ?? true) ? 1 : 0;
  const enableTopicTests = (body.enableTopicTests ?? body.enable_topic_tests ?? true) ? 1 : 0;
  const enablePyqTests = (body.enablePyqTests ?? body.enable_pyq_tests ?? true) ? 1 : 0;
  const enableLeaderboard = (body.enableLeaderboard ?? body.enable_leaderboard ?? true) ? 1 : 0;

  const parentExamId = String(body.parentExamId || "").trim();

  let publishMode = "inherit";
  if (body.publishMode !== undefined && body.publishMode !== null) {
    const mode = String(body.publishMode).trim().toLowerCase();
    if (mode !== "inherit" && mode !== "live" && mode !== "paused" && mode !== "draft" && mode !== "archived") {
      return c.json({ success: false, error: "publishMode must be 'inherit', 'live', 'paused', 'draft', or 'archived'" }, 400);
    }
    publishMode = mode;
  }

  let cutoffsObj: Record<string, number> = {};
  let cutoffsJson = "{}";
  if (body.cutoffs !== undefined) {
    const cutoffs = normalizeCutoffs(body.cutoffs);
    if (!cutoffs) {
      return c.json({ success: false, error: "Cutoffs must map valid category names to non-negative numeric values" }, 400);
    }
    cutoffsObj = cutoffs;
    cutoffsJson = JSON.stringify(cutoffs);
  }

  let officialCutoffsObj: Record<string, number> = {};
  let officialCutoffsJson = "{}";
  if ((body.officialCutoffs ?? body.official_cutoffs) !== undefined) {
    const offCutoffs = normalizeCutoffs(body.officialCutoffs ?? body.official_cutoffs);
    if (!offCutoffs) {
      return c.json({ success: false, error: "officialCutoffs must map valid category names to non-negative numeric values" }, 400);
    }
    officialCutoffsObj = offCutoffs;
    officialCutoffsJson = JSON.stringify(offCutoffs);
  }

  const officialYearRaw = body.officialCutoffYear ?? body.official_cutoff_year ?? 0;
  const officialCutoffYear = Math.round(Number(officialYearRaw) || 0);
  if (officialYearRaw !== undefined && officialYearRaw !== null && officialCutoffYear !== 0 &&
      (!Number.isInteger(officialCutoffYear) || officialCutoffYear < 1990 || officialCutoffYear > 2100)) {
    return c.json({ success: false, error: "officialCutoffYear must be 0 or between 1990 and 2100" }, 400);
  }

  const cutoffModeDefault: CutoffMode = Object.keys(cutoffsObj).length > 0 ? "manual" : "off";
  const cutoffMode = normalizeCutoffMode(body.cutoffMode ?? body.cutoff_mode, cutoffModeDefault);
  if (!cutoffMode) {
    return c.json({ success: false, error: "cutoffMode must be 'off', 'manual', or 'auto'" }, 400);
  }

  const minSampleRaw = body.autoCutoffMinSample ?? body.auto_cutoff_min_sample;
  const autoCutoffMinSample = minSampleRaw !== undefined && minSampleRaw !== null && String(minSampleRaw).trim() !== ""
    ? Number(minSampleRaw)
    : 30;
  if (!Number.isInteger(autoCutoffMinSample) || autoCutoffMinSample < 5 || autoCutoffMinSample > 500) {
    return c.json({ success: false, error: "autoCutoffMinSample must be an integer between 5 and 500" }, 400);
  }

  if (!name) {
    return c.json({ success: false, error: "Exam name cannot be empty" }, 400);
  }
  if (!isDraftCreate && (!Number.isInteger(questionCount) || questionCount < 1 || questionCount > 500)) {
    return c.json({ success: false, code: metadataUnresolved ? "METADATA_CONFIRMATION_REQUIRED" : "INVALID_QUESTION_COUNT", error: "questionCount must be an integer between 1 and 500" }, 400);
  }
  if (!isDraftCreate && (isNaN(minutes) || minutes < 1 || minutes > 600)) {
    return c.json({ success: false, code: metadataUnresolved ? "METADATA_CONFIRMATION_REQUIRED" : "INVALID_DURATION", error: "Enter minutes between 1 and 600" }, 400);
  }

  let negText = "0";
  let negValue = 0;
  const hasExplicitNegText = body.negativeMarkingText !== undefined && body.negativeMarkingText !== null;
  if (hasExplicitNegText) {
    const parsed = parseNegativeMarking(String(body.negativeMarkingText));
    if (!parsed) {
      return c.json({ success: false, error: "Enter like 1/3, 1/4, 0.25 or 0" }, 400);
    }
    negText = parsed.text;
    negValue = parsed.value;
  }

  const rawMarkingInput =
    body.markingRules && typeof body.markingRules === "object" && !Array.isArray(body.markingRules)
      ? { ...(body.markingRules as Record<string, unknown>) }
      : {};
  if (hasExplicitNegText && rawMarkingInput.wrongPenalty === undefined && rawMarkingInput.wrongPenaltyNum === undefined) {
    rawMarkingInput.wrongPenalty = negText;
  }
  const clientSentOfficialVerified = rawMarkingInput.officialVerified !== undefined || rawMarkingInput.official_verified !== undefined;
  delete rawMarkingInput.officialVerified;
  delete rawMarkingInput.official_verified;
  let markingRules: ReturnType<typeof validateMarkingRulesInput> extends { valid: true; rules: infer R } ? R : any = null;
  let markingRulesJson = "{}";
  let sectionsList: ExamSectionRule[] = [];
  let sectionsJson = "[]";
  if (questionCount >= 1) {
    const markingCheck = validateMarkingRulesInput(rawMarkingInput, questionCount);
    if (!markingCheck.valid) {
      return c.json({ success: false, error: markingCheck.error }, 400);
    }
    markingRules = markingCheck.rules;
    if (!hasExplicitNegText && (markingRules.wrongPenaltyNum > 0 || markingRules.wrongPenaltyText !== "0")) {
      negText = markingRules.wrongPenaltyText;
      negValue = markingRules.wrongPenaltyNum / markingRules.wrongPenaltyDen;
    }
    markingRulesJson = JSON.stringify(markingRules);

    const sectionsCheck = validateAndNormalizeSections(body.sections, questionCount);
    if (!sectionsCheck.valid) {
      return c.json({ success: false, error: sectionsCheck.error }, 400);
    }
    sectionsList = sectionsCheck.sections;
    sectionsJson = JSON.stringify(sectionsList);
  }

  const db = c.env.DB;
  const examCols = await getTableColumns(db, "exams");

  if (parentExamId) {
    const parent = await db.prepare("SELECT id, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at FROM exams WHERE id = ?").bind(parentExamId).first<ExamRow>();
    if (!parent || Number(parent.deleted_at || 0) > 0) {
      return c.json({ success: false, error: "Parent exam not found" }, 400);
    }
    if (parent.parent_exam_id && parent.parent_exam_id.trim() !== "") {
      return c.json({ success: false, error: "Parent exam cannot be a sub-exam (only one level of nesting allowed)" }, 400);
    }
  }

  // Validate optional atomic subExams[] bundle creation (<= 10 sub-exams)
  interface PreparedSubExam {
    id: string;
    name: string;
    category: string;
    minutes: number;
    questionCount: number;
    negText: string;
    negValue: number;
    publishMode: string;
    syllabusText: string;
    syllabusOutline: string;
    syllabusUrl: string;
    syllabusFileName: string;
    syllabusSizeBytes: number;
    syllabusUploadedAt: number;
    officialSyllabusUrl: string;
    syllabusHash: string;
    vaultDoc: OfficialDocumentRecord | null;
    reviewVerifyJson?: string;
    captureMethod?: OfficialCaptureMethod;
    forceAdminUploaded?: boolean;
    pageRange: string;
    sectionLabel: string;
    boardName: string;
    post: string;
    department: string;
    subject: string;
    paper: string;
    paperRole: PaperRole;
    stage: string;
    level: string;
    officialYear: number | null;
    aiLanguage: string;
    aiDifficulty: string;
    effectivePrompt: string;
    avatarUrl: string;
    avatarEmoji: string;
    avatarColor: number;
    cutoffsJson: string;
    officialCutoffsJson: string;
    officialCutoffYear: number;
    cutoffMode: CutoffMode;
    autoCutoffMinSample: number;
    accessRule: AccessRule;
    freeMockLimit: number;
    targetExamDate: string;
    enableFullTests: number;
    enableTopicTests: number;
    enablePyqTests: number;
    enableLeaderboard: number;
    markingRules: CanonicalMarkingRules;
    markingRulesJson: string;
    sections: ExamSectionRule[];
    sectionsJson: string;
  }
  const preparedSubExams: PreparedSubExam[] = [];
  if (body.subExams !== undefined && body.subExams !== null) {
    if (!Array.isArray(body.subExams)) {
      return c.json({ success: false, error: "subExams must be an array" }, 400);
    }
    if (parentExamId) {
      return c.json({ success: false, error: "Sub-exams cannot themselves contain nested subExams" }, 400);
    }
    if (body.subExams.length > 10) {
      return c.json({ success: false, code: "SUB_EXAM_LIMIT_EXCEEDED", error: "At most 10 sub-exams can be created atomically in one batch" }, 400);
    }
    const seenSubNames = new Set<string>();
    for (let i = 0; i < body.subExams.length; i++) {
      const sub = body.subExams[i];
      if (!sub || typeof sub !== "object" || Array.isArray(sub)) {
        return c.json({ success: false, error: `subExams[${i}] must be an object` }, 400);
      }
      const sObj = sub as Record<string, unknown>;
      const sName = String(sObj.examName ?? sObj.name ?? "").trim();
      if (!sName) {
        return c.json({ success: false, error: `subExams[${i}].examName cannot be empty` }, 400);
      }
      if (seenSubNames.has(sName.toLowerCase())) {
        return c.json({ success: false, error: `Duplicate sub-exam name '${sName}' in bundle` }, 409);
      }
      seenSubNames.add(sName.toLowerCase());
      const sCat = String(sObj.category || category).trim() || category;
      const sMetaStatus = String(sObj.metadataStatus ?? sObj.metadata_status ?? "").trim().toLowerCase();
      const sMetaUnresolved =
        sObj.metadataReviewRequired === true ||
        sObj.metadata_review_required === true ||
        sMetaStatus === "review_required" ||
        sMetaStatus === "unavailable" ||
        sMetaStatus === "partial";
      const sPublishDraft = String(sObj.publishMode || publishMode).trim().toLowerCase() === "draft";
      const sHasMinutes =
        sObj.timeLimitMinutes !== undefined && sObj.timeLimitMinutes !== null && String(sObj.timeLimitMinutes).trim() !== "";
      const sHasQs =
        sObj.questionCount !== undefined && sObj.questionCount !== null && String(sObj.questionCount).trim() !== "";
      if (!sPublishDraft && sMetaUnresolved && (!sHasMinutes || !sHasQs)) {
        return c.json(
          {
            success: false,
            code: "METADATA_CONFIRMATION_REQUIRED",
            error: `Sub-exam '${sName}' has unresolved metadata. Save as Draft or explicitly confirm question count and duration.`,
          },
          400
        );
      }
      const sMins = sHasMinutes
        ? Number(sObj.timeLimitMinutes)
        : (sPublishDraft || sMetaUnresolved ? 0 : minutes);
      if (!Number.isInteger(sMins) || sMins < 0 || sMins > 600 || (sMins === 0 && !sPublishDraft)) {
        return c.json(
          {
            success: false,
            code: sMins === 0 ? "UNTIMED_NOT_SUPPORTED" : "INVALID_DURATION",
            error: sMins === 0
              ? `Sub-exam '${sName}': untimed exams are not supported. Enter a duration between 1 and 600 minutes.`
              : `Sub-exam '${sName}' minutes must be 1..600`,
          },
          400
        );
      }
      const sQs = sHasQs
        ? (sPublishDraft && Number(sObj.questionCount) === 0 ? 0 : parseExplicitQuestionCount(sObj.questionCount, 0))
        : (sPublishDraft || sMetaUnresolved ? 0 : questionCount);
      if (sQs === null) {
        return c.json(
          { success: false, error: `Sub-exam '${sName}' questionCount must be ${EXAM_MIN_QUESTIONS}..${EXAM_MAX_QUESTIONS}` },
          400
        );
      }
      let sNegText = negText;
      let sNegVal = negValue;
      const hasSubNeg = sObj.negativeMarkingText !== undefined && sObj.negativeMarkingText !== null;
      if (hasSubNeg) {
        const pNeg = parseNegativeMarking(String(sObj.negativeMarkingText));
        if (!pNeg) return c.json({ success: false, error: `Sub-exam '${sName}' has invalid negativeMarkingText` }, 400);
        sNegText = pNeg.text;
        sNegVal = pNeg.value;
      }
      const sRulesInput = sObj.markingRules && typeof sObj.markingRules === "object" && !Array.isArray(sObj.markingRules)
        ? { ...(sObj.markingRules as Record<string, unknown>) }
        : { ...rawMarkingInput };
      const sClientSentOfficialVerified =
        (sRulesInput as any).officialVerified !== undefined || (sRulesInput as any).official_verified !== undefined;
      delete (sRulesInput as any).officialVerified;
      delete (sRulesInput as any).official_verified;
      if (hasSubNeg && (sRulesInput as any).wrongPenalty === undefined && (sRulesInput as any).wrongPenaltyNum === undefined) {
        (sRulesInput as any).wrongPenalty = sNegText;
      }
      let sRulesObj: CanonicalMarkingRules | null = null;
      let sSectionsList: ExamSectionRule[] = [];
      let sMarkRulesJson = "{}";
      if (sQs >= 1) {
        const mv = validateMarkingRulesInput(sRulesInput, sQs);
        if (!mv.valid) return c.json({ success: false, error: `Sub-exam '${sName}': ${mv.error}` }, 400);
        if (!hasSubNeg) {
          sNegText = mv.rules.wrongPenaltyText;
          sNegVal = mv.rules.wrongPenaltyNum / mv.rules.wrongPenaltyDen;
        }
        sRulesObj = mv.rules;
        sMarkRulesJson = JSON.stringify(mv.rules);
        const sv = validateAndNormalizeSections(sObj.sections !== undefined ? sObj.sections : [], sQs);
        if (!sv.valid) return c.json({ success: false, error: `Sub-exam '${sName}': ${sv.error}` }, 400);
        sSectionsList = sv.sections;
      }
      const sPublish = sObj.publishMode !== undefined ? String(sObj.publishMode).trim().toLowerCase() : "inherit";
      if (!["inherit", "live", "paused", "draft", "archived"].includes(sPublish)) {
        return c.json({ success: false, error: `Sub-exam '${sName}' has invalid publishMode` }, 400);
      }
      const sAccess = normalizeAccessRule(sObj.accessRule ?? accessRule, accessRule);
      if (!sAccess) return c.json({ success: false, error: `Sub-exam '${sName}' has invalid accessRule` }, 400);
      const sFreeLim = sObj.freeMockLimit !== undefined ? Number(sObj.freeMockLimit) : freeMockLimit;
      if (!Number.isInteger(sFreeLim) || sFreeLim < 0 || sFreeLim > 1000) {
        return c.json({ success: false, error: `Sub-exam '${sName}' has invalid freeMockLimit` }, 400);
      }
      const sDate = normalizeTargetExamDate(sObj.targetExamDate, targetExamDate);
      if (!sDate.valid) return c.json({ success: false, error: `Sub-exam '${sName}' has invalid targetExamDate` }, 400);
      const sCutoffs = sObj.cutoffs !== undefined ? normalizeCutoffs(sObj.cutoffs) : cutoffsObj;
      if (!sCutoffs) return c.json({ success: false, error: `Sub-exam '${sName}' has invalid cutoffs` }, 400);
      const sOffCutoffs = sObj.officialCutoffs !== undefined ? normalizeCutoffs(sObj.officialCutoffs) : officialCutoffsObj;
      if (!sOffCutoffs) return c.json({ success: false, error: `Sub-exam '${sName}' has invalid officialCutoffs` }, 400);
      const sCutoffMode = normalizeCutoffMode(sObj.cutoffMode, cutoffMode) || cutoffMode;
      const sLang = sObj.aiLanguage ? normalizeAiLanguage(sObj.aiLanguage) : aiLanguage;
      const sDiff = sObj.aiDifficulty ? normalizeAiDifficulty(sObj.aiDifficulty) : aiDifficulty;
      // S2A R3: Sub-exams NEVER silently inherit unrelated parent syllabus text, outline, PDF, URL, hash, or timestamps!
      const sSyl = sObj.syllabus !== undefined ? String(sObj.syllabus || "").trim().slice(0, 10_000) : "";
      const sOut = sObj.syllabusOutline !== undefined ? String(sObj.syllabusOutline || "").trim().slice(0, 4000) : "";
      const sRawUrl = String(sObj.syllabusUrl ?? sObj.syllabus_url ?? "").trim();
      const maxSubUrlLen = maxAllowedSyllabusUrlLength(sRawUrl);
      if (sRawUrl.length > maxSubUrlLen) {
        return c.json({ success: false, code: "INVALID_SYLLABUS_URL", error: `Sub-exam '${sName}': syllabusUrl cannot exceed ${maxSubUrlLen} characters` }, 400);
      }
      const sRawOffUrl = sObj.officialSyllabusUrl !== undefined ? sObj.officialSyllabusUrl : sObj.official_syllabus_url;
      const sOffUrlCheck = validateOfficialSyllabusUrl(sRawOffUrl);
      if (!sOffUrlCheck.valid) return c.json({ success: false, error: `Sub-exam '${sName}': ${sOffUrlCheck.error}` }, 400);
      if (sOffUrlCheck.url && isSpamOrCoachingUrl(sOffUrlCheck.url)) {
        return c.json({ success: false, code: "DOC_GATE_REJECTED", error: `Sub-exam '${sName}': Coaching or aggregator URLs cannot be attached.` }, 400);
      }
      const sSizeCheck = validateSyllabusSizeBytesInput(sObj.syllabusSizeBytes ?? sObj.syllabus_size_bytes);
      if (!sSizeCheck.valid) return c.json({ success: false, code: "INVALID_SYLLABUS_SIZE", error: `Sub-exam '${sName}': ${sSizeCheck.error}` }, 400);
      const sHashCheck = validateSyllabusHashInput(sObj.syllabusHash ?? sObj.syllabus_hash ?? sObj.sha256);
      if (!sHashCheck.valid) return c.json({ success: false, code: "INVALID_SYLLABUS_HASH", error: `Sub-exam '${sName}': ${sHashCheck.error}` }, 400);
      const sFileName = String(sObj.syllabusFileName ?? sObj.syllabus_file_name ?? "").trim().slice(0, 180);
      const sStagedRef = sRawUrl.startsWith("/api/admin/ai/syllabus-stage/preview?") ? extractSyllabusStorageRef(sRawUrl) : "";
      const sDirectRef = !sStagedRef && isValidStoredSyllabusRef(sRawUrl) ? extractSyllabusStorageRef(sRawUrl) : "";
      const sRef = sStagedRef || sDirectRef;
      const sReviewToken = extractReviewTokenFromPayloadOrUrl(sObj.reviewToken, sRawUrl);
      if (sRef && isStagedOrDraftStorageRef(sRef) && !sReviewToken) {
        return c.json({ success: false, code: "REVIEW_CONFIRMATION_REQUIRED", error: `Sub-exam '${sName}': pending review document must be confirmed before attaching.` }, 400);
      }
      if (sRef && isPendingReviewStorageRef(sRef)) {
        return c.json({ success: false, code: "REVIEW_CONFIRMATION_REQUIRED", error: `Sub-exam '${sName}': pending review document must be confirmed before attaching.` }, 400);
      }
      let sVaultDoc: OfficialDocumentRecord | null = null;
      if (sRef) {
        const sLookup = await lookupOfficialDocumentByStorageRefStrict(db, sRef);
        if (sLookup.status === "error") {
          return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: `Sub-exam '${sName}': could not verify syllabus document authorization.` }, 503);
        }
        if (sLookup.status === "missing") {
          return c.json({ success: false, code: "DOC_GATE_REQUIRED", error: `Sub-exam '${sName}': syllabus reference must point to a registered, authorized document.` }, 400);
        }
        sVaultDoc = sLookup.doc;
      }
      const sNowMs = Date.now();
      const sBoardIn = String(sObj.boardName ?? body.boardName ?? "").trim();
      const sPostIn = String(sObj.post ?? body.post ?? "").trim();
      const sDeptIn = String(sObj.department ?? body.department ?? "").trim();
      const sSubIn = String(sObj.subject || "").trim();
      const sPaperIn = String(sObj.paper || "").trim();
      const sStageIn = String(sObj.stage || "").trim();
      const sLevelIn = String(sObj.level || "").trim();
      const sRoleIn = normalizePaperRole(String(sObj.paperRole ?? sObj.paper_role ?? ""));
      const sYearIn = Number.isInteger(Number(sObj.officialYear)) && Number(sObj.officialYear) >= 1990 ? Number(sObj.officialYear) : null;
      let sTokenVerified = false;
      let sTokenVerifyJson = "";
      let sTokenCaptureMethod: OfficialCaptureMethod | undefined;
      if (sReviewToken && sVaultDoc) {
        const sTokCheck = await verifySyllabusReviewToken(c.env, sReviewToken, {
          uid: String(c.get("user")?.uid || ""),
          hasManageExamsPermission: hasManageExamsPermissionForUser(c.get("user")),
          nowMs: sNowMs,
          storageRef: sRef,
          sha256: sVaultDoc.sha256,
          examId: "",
          examName: sName,
          boardName: sBoardIn,
          post: sPostIn,
          department: sDeptIn,
          subject: sSubIn,
          paper: sPaperIn,
          stage: sStageIn,
          level: sLevelIn,
          paperRole: sRoleIn,
          officialYear: sYearIn,
          enforceScopeMatch: true,
        });
        if (!sTokCheck.ok) {
          return c.json(
            {
              success: false,
              code: sTokCheck.code,
              error: `Sub-exam '${sName}': ${sTokCheck.reason}`,
            },
            sTokCheck.code === "REVIEW_TOKEN_FORBIDDEN" ? 403 : 400
          );
        }
        if (sVaultDoc.revokedAt !== null) {
          return c.json({ success: false, code: "DOC_REVOKED", error: `Sub-exam '${sName}': attached syllabus PDF has been revoked.` }, 400);
        }
        const sScopeObj = buildOfficialAssociationScope({
          examId: "", examName: sName, boardName: sBoardIn, post: sPostIn, department: sDeptIn,
          subject: sSubIn, paper: sPaperIn, stage: sStageIn, level: sLevelIn, paperRole: sRoleIn,
        });
        sTokenVerified = true;
        sTokenCaptureMethod = sTokCheck.payload.captureMethod === "webview_capture" ? "webview_capture" : "admin_upload";
        sTokenVerifyJson = buildPerLinkReviewVerifyJson({
          reviewedByUid: sTokCheck.payload.uid,
          reviewedAt: sTokCheck.payload.iat || sNowMs,
          reviewOpId: sTokCheck.payload.opId,
          reviewedPdfSha256: sVaultDoc.sha256,
          boundExamId: "",
          boundScopeKey: computeCanonicalReviewScopeKey({ ...sScopeObj, officialYear: sYearIn }),
          boundStorageRef: sRef,
          sourceKind: sTokCheck.payload.sourceKind,
          sourceUrl: sTokCheck.payload.sourceUrl,
          reviewReason: sTokCheck.payload.reviewReason,
        });
      }
      const sReviewAuth = sVaultDoc && !sTokenVerified
        ? await isReviewedUnverifiedForScope(db, sVaultDoc, {
            examId: "",
            examName: sName,
            boardName: sBoardIn,
            post: sPostIn,
            department: sDeptIn,
            subject: sSubIn,
            paper: sPaperIn,
            stage: sStageIn,
            level: sLevelIn,
            paperRole: sRoleIn,
            officialYear: sYearIn,
            uid: String(c.get("user")?.uid || ""),
            storageRef: sRef,
            nowMs: sNowMs,
            enforceActorMatch: true,
            enforceExpiry: true,
          })
        : { authorized: sTokenVerified, linkVerifyJson: sTokenVerifyJson, captureMethod: sTokenCaptureMethod, requiresReviewToken: false };
      if (!sTokenVerified && sReviewAuth.authorized && sReviewAuth.requiresReviewToken && hasReviewSigningSecret(c.env)) {
        return c.json(
          { success: false, code: "REVIEW_TOKEN_REQUIRED", error: `Sub-exam '${sName}': a signed review token is required to attach this staged PDF.` },
          400
        );
      }
      const sIsReviewedUnverified = sTokenVerified || sReviewAuth.authorized;
      if (sVaultDoc && !isAttachableSyllabusDocument(sVaultDoc) && !sIsReviewedUnverified) {
        return c.json(
          {
            success: false,
            code: sVaultDoc.revokedAt !== null ? "DOC_REVOKED" : "DOC_GATE_REJECTED",
            error: `Sub-exam '${sName}': ${sVaultDoc.revokedAt !== null ? "attached syllabus PDF has been revoked." : "attached syllabus PDF has not passed official verification."}`,
          },
          400
        );
      }
      let sCompat: ReturnType<typeof checkScopedDocumentCompatibility> | null = null;
      if (sVaultDoc && !sIsReviewedUnverified) {
        sCompat = checkScopedDocumentCompatibility(sVaultDoc, {
          examName: sName,
          boardName: sBoardIn,
          post: sPostIn,
          department: sDeptIn,
          subject: sSubIn,
          paper: sPaperIn,
          stage: sStageIn,
          level: sLevelIn,
          paperRole: sRoleIn,
          officialYear: sYearIn,
          pageRange: String(sObj.syllabusPageRange ?? sObj.syllabus_page_range ?? "").trim().slice(0, 64),
        });
        if (!sCompat.compatible) {
          return c.json(
            {
              success: false,
              code: "SCOPED_VERIFICATION_MISMATCH",
              mismatchCode: sCompat.mismatchCode,
              error: `Sub-exam '${sName}': ${sCompat.reason || "Attached PDF verification does not match this paper scope."}`,
            },
            400
          );
        }
      }
      const sServerVerified = sIsReviewedUnverified ? false : computeServerOfficialVerified(sVaultDoc, sCompat);
      if (sRulesObj && (sVaultDoc || sClientSentOfficialVerified)) {
        sRulesObj.officialVerified = sServerVerified;
        sMarkRulesJson = JSON.stringify(sRulesObj);
      }
      const sId = crypto.randomUUID();
      const sUploadedAt = sStagedRef ? Date.now() : (sDirectRef ? Number(sObj.syllabusUploadedAt ?? sObj.syllabus_uploaded_at ?? Date.now()) || Date.now() : 0);
      const sFinalUrl = sStagedRef
        ? `/api/exams/${encodeURIComponent(sId)}/syllabus?k=${encodeURIComponent(sStagedRef)}&v=${sUploadedAt}`
        : sDirectRef;
      const sFinalFileName = sRef ? (sFileName || sVaultDoc?.fileName || "syllabus.pdf") : "";
      const sFinalSizeBytes = sRef ? (sVaultDoc && sVaultDoc.fileSizeBytes > 0 ? sVaultDoc.fileSizeBytes : sSizeCheck.value) : 0;
      if (sVaultDoc && !sIsReviewedUnverified && sOffUrlCheck.url && sVaultDoc.sourceUrl && sOffUrlCheck.url !== sVaultDoc.sourceUrl) {
        return c.json(
          {
            success: false,
            code: "OFFICIAL_SOURCE_MISMATCH",
            error: `Sub-exam '${sName}': officialSyllabusUrl conflicts with verified document source.`,
          },
          400
        );
      }
      const sFinalOffUrl = sVaultDoc ? (sIsReviewedUnverified ? (sOffUrlCheck.url || sVaultDoc.sourceUrl || "") : (sVaultDoc.sourceUrl || "")) : sOffUrlCheck.url;
      const sHash = sVaultDoc?.sha256 || (sRef ? sHashCheck.value : await computeStoredSyllabusHash(sSyl, sOut));
      preparedSubExams.push({
        id: sId,
        name: sName,
        category: sCat,
        minutes: sMins,
        questionCount: sQs,
        negText: sNegText,
        negValue: sNegVal,
        publishMode: sPublish,
        syllabusText: sSyl,
        syllabusOutline: sOut,
        syllabusUrl: sFinalUrl,
        syllabusFileName: sFinalFileName,
        syllabusSizeBytes: sFinalSizeBytes,
        syllabusUploadedAt: sUploadedAt,
        officialSyllabusUrl: sFinalOffUrl,
        syllabusHash: sHash,
        vaultDoc: sVaultDoc,
        pageRange: String(sObj.syllabusPageRange ?? sObj.syllabus_page_range ?? "").trim().slice(0, 64),
        sectionLabel: String(sObj.sectionLabel ?? sObj.section_label ?? "").trim().slice(0, 160),
        boardName: String(sObj.boardName ?? body.boardName ?? "").trim().slice(0, 180),
        post: String(sObj.post ?? body.post ?? "").trim().slice(0, 160),
        department: String(sObj.department ?? "").trim().slice(0, 160),
        subject: String(sObj.subject ?? "").trim().slice(0, 160),
        paper: String(sObj.paper ?? "").trim().slice(0, 100),
        paperRole: normalizePaperRole(String(sObj.paperRole ?? sObj.paper_role ?? "")),
        stage: String(sObj.stage ?? "").trim().slice(0, 100),
        level: String(sObj.level ?? "").trim().slice(0, 100),
        officialYear: sYearIn,
        reviewVerifyJson: sReviewAuth.linkVerifyJson || undefined,
        ...(sIsReviewedUnverified ? { captureMethod: sReviewAuth.captureMethod || "admin_upload", forceAdminUploaded: true } : {}),
        aiLanguage: sLang,
        aiDifficulty: sDiff,
        effectivePrompt: String(sObj.aiPrompt ?? sObj.generationPrompt ?? effectivePrompt).trim().slice(0, 4000),
        avatarUrl: normalizeAvatarUrlInput(sObj.avatarUrl ?? avatarUrl, avatarUrl).value,
        avatarEmoji: String(sObj.avatarEmoji ?? avatarEmoji).trim().slice(0, 64),
        avatarColor: sObj.avatarColor !== undefined ? Number(sObj.avatarColor) : avatarColor,
        cutoffsJson: JSON.stringify(sCutoffs),
        officialCutoffsJson: JSON.stringify(sOffCutoffs),
        officialCutoffYear: sObj.officialCutoffYear !== undefined ? Number(sObj.officialCutoffYear) : officialCutoffYear,
        cutoffMode: sCutoffMode,
        autoCutoffMinSample: sObj.autoCutoffMinSample !== undefined ? Number(sObj.autoCutoffMinSample) : autoCutoffMinSample,
        accessRule: sAccess,
        freeMockLimit: sFreeLim,
        targetExamDate: sDate.value,
        enableFullTests: (sObj.enableFullTests ?? (enableFullTests === 1)) ? 1 : 0,
        enableTopicTests: (sObj.enableTopicTests ?? (enableTopicTests === 1)) ? 1 : 0,
        enablePyqTests: (sObj.enablePyqTests ?? (enablePyqTests === 1)) ? 1 : 0,
        enableLeaderboard: (sObj.enableLeaderboard ?? (enableLeaderboard === 1)) ? 1 : 0,
        markingRules: sRulesObj as CanonicalMarkingRules,
        markingRulesJson: sMarkRulesJson,
        sections: sSectionsList,
        sectionsJson: JSON.stringify(sSectionsList),
      });
    }
  }

  const dupSql = examCols.has("deleted_at")
    ? "SELECT 1 FROM exams WHERE LOWER(exam_name) = LOWER(?) AND COALESCE(parent_exam_id, '') = ? AND COALESCE(deleted_at, 0) = 0"
    : "SELECT 1 FROM exams WHERE LOWER(exam_name) = LOWER(?) AND COALESCE(parent_exam_id, '') = ?";
  const duplicate = await db
    .prepare(dupSql)
    .bind(name, parentExamId)
    .first();
  if (duplicate) {
    return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
  }

  const id = crypto.randomUUID();
  const stagedRef = rawSyllabusUrlInput.startsWith("/api/admin/ai/syllabus-stage/preview?")
    ? extractSyllabusStorageRef(rawSyllabusUrlInput)
    : "";
  const directVaultRef = !stagedRef && isValidStoredSyllabusRef(rawSyllabusUrlInput)
    ? extractSyllabusStorageRef(rawSyllabusUrlInput)
    : "";
  const parentRef = stagedRef || directVaultRef;
  const parentReviewToken = extractReviewTokenFromPayloadOrUrl(body.reviewToken, rawSyllabusUrlInput);
  if (officialSyllabusUrl && isSpamOrCoachingUrl(officialSyllabusUrl)) {
    return c.json({ success: false, code: "DOC_GATE_REJECTED", error: "Coaching or aggregator URLs cannot be attached." }, 400);
  }
  if (parentRef && isPendingReviewStorageRef(parentRef)) {
    return c.json({ success: false, code: "REVIEW_CONFIRMATION_REQUIRED", error: "Pending review document must be confirmed before attaching." }, 400);
  }
  if (parentRef && isStagedOrDraftStorageRef(parentRef) && !parentReviewToken) {
    return c.json({ success: false, code: "REVIEW_CONFIRMATION_REQUIRED", error: "Staged document authorization token is required before attaching." }, 400);
  }
  let parentVaultDoc: OfficialDocumentRecord | null = null;
  if (parentRef) {
    const parentLookup = await lookupOfficialDocumentByStorageRefStrict(db, parentRef);
    if (parentLookup.status === "error") {
      return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Could not verify syllabus document authorization." }, 503);
    }
    if (parentLookup.status === "missing") {
      return c.json({ success: false, code: "DOC_GATE_REQUIRED", error: "Syllabus reference must point to a registered, authorized document." }, 400);
    }
    parentVaultDoc = parentLookup.doc;
  }
  const parentYearInput =
    Number.isInteger(Number(body.officialYear)) && Number(body.officialYear) >= 1990
      ? Number(body.officialYear)
      : null;
  const parentPageRangeInput = String(body.syllabusPageRange ?? body.syllabus_page_range ?? "").trim().slice(0, 64);
  const parentSectionLabelInput = String(body.sectionLabel ?? body.section_label ?? "").trim().slice(0, 160);
  const parentBoardInput = String(body.boardName || "").trim();
  const parentPostInput = String(body.post || "").trim();
  const parentDeptInput = String(body.department || "").trim();
  const parentSubjectInput = String(body.subject || "").trim();
  const parentPaperInput = String(body.paper || "").trim();
  const parentStageInput = String(body.stage || "").trim();
  const parentLevelInput = String(body.level || "").trim();
  const parentPaperRoleInput = normalizePaperRole(String(body.paperRole ?? body.paper_role ?? ""));
  const nowCreateCheckMs = Date.now();
  let parentTokenVerified = false;
  let parentTokenVerifyJson = "";
  let parentTokenCaptureMethod: OfficialCaptureMethod | undefined;
  if (parentReviewToken && parentVaultDoc) {
    const pTokCheck = await verifySyllabusReviewToken(c.env, parentReviewToken, {
      uid: String(c.get("user")?.uid || ""),
      hasManageExamsPermission: hasManageExamsPermissionForUser(c.get("user")),
      nowMs: nowCreateCheckMs,
      storageRef: parentRef,
      sha256: parentVaultDoc.sha256,
      examId: "",
      examName: name,
      boardName: parentBoardInput,
      post: parentPostInput,
      department: parentDeptInput,
      subject: parentSubjectInput,
      paper: parentPaperInput,
      stage: parentStageInput,
      level: parentLevelInput,
      paperRole: parentPaperRoleInput,
      officialYear: parentYearInput,
      enforceScopeMatch: true,
    });
    if (!pTokCheck.ok) {
      return c.json(
        { success: false, code: pTokCheck.code, error: pTokCheck.reason },
        pTokCheck.code === "REVIEW_TOKEN_FORBIDDEN" ? 403 : 400
      );
    }
    if (parentVaultDoc.revokedAt !== null) {
      return c.json(
        { success: false, code: "DOC_REVOKED", error: parentVaultDoc.revokeReason || "Attached syllabus PDF has been revoked." },
        400
      );
    }
    const pScopeObj = buildOfficialAssociationScope({
      examId: "", examName: name, boardName: parentBoardInput, post: parentPostInput, department: parentDeptInput,
      subject: parentSubjectInput, paper: parentPaperInput, stage: parentStageInput, level: parentLevelInput, paperRole: parentPaperRoleInput,
    });
    parentTokenVerified = true;
    parentTokenCaptureMethod = pTokCheck.payload.captureMethod === "webview_capture" ? "webview_capture" : "admin_upload";
    parentTokenVerifyJson = buildPerLinkReviewVerifyJson({
      reviewedByUid: pTokCheck.payload.uid,
      reviewedAt: pTokCheck.payload.iat || nowCreateCheckMs,
      reviewOpId: pTokCheck.payload.opId,
      reviewedPdfSha256: parentVaultDoc.sha256,
      boundExamId: "",
      boundScopeKey: computeCanonicalReviewScopeKey({ ...pScopeObj, officialYear: parentYearInput }),
      boundStorageRef: parentRef,
      sourceKind: pTokCheck.payload.sourceKind,
      sourceUrl: pTokCheck.payload.sourceUrl,
      reviewReason: pTokCheck.payload.reviewReason,
    });
  }
  const parentReviewAuth = parentVaultDoc && !parentTokenVerified
    ? await isReviewedUnverifiedForScope(db, parentVaultDoc, {
        examId: "",
        examName: name,
        boardName: parentBoardInput,
        post: parentPostInput,
        department: parentDeptInput,
        subject: parentSubjectInput,
        paper: parentPaperInput,
        stage: parentStageInput,
        level: parentLevelInput,
        paperRole: parentPaperRoleInput,
        officialYear: parentYearInput,
        uid: String(c.get("user")?.uid || ""),
        storageRef: parentRef,
        nowMs: nowCreateCheckMs,
        enforceActorMatch: true,
        enforceExpiry: true,
      })
    : { authorized: parentTokenVerified, linkVerifyJson: parentTokenVerifyJson, captureMethod: parentTokenCaptureMethod, requiresReviewToken: false };
  if (!parentTokenVerified && parentReviewAuth.authorized && parentReviewAuth.requiresReviewToken && hasReviewSigningSecret(c.env)) {
    return c.json(
      { success: false, code: "REVIEW_TOKEN_REQUIRED", error: "A signed review token is required to attach this staged PDF." },
      400
    );
  }
  const parentIsReviewedUnverified = parentTokenVerified || parentReviewAuth.authorized;
  if (parentVaultDoc && !isAttachableSyllabusDocument(parentVaultDoc) && !parentIsReviewedUnverified) {
    return c.json(
      {
        success: false,
        code: parentVaultDoc.revokedAt !== null ? "DOC_REVOKED" : "DOC_GATE_REJECTED",
        error: parentVaultDoc.revokedAt !== null
          ? (parentVaultDoc.revokeReason || "Attached syllabus PDF has been revoked.")
          : "Attached syllabus PDF has not passed official verification.",
      },
      400
    );
  }
  let parentCompat: ReturnType<typeof checkScopedDocumentCompatibility> | null = null;
  if (parentVaultDoc && !parentIsReviewedUnverified) {
    parentCompat = checkScopedDocumentCompatibility(parentVaultDoc, {
      examName: name,
      boardName: parentBoardInput,
      post: parentPostInput,
      department: parentDeptInput,
      subject: parentSubjectInput,
      paper: parentPaperInput,
      stage: parentStageInput,
      level: parentLevelInput,
      paperRole: parentPaperRoleInput,
      officialYear: parentYearInput,
      pageRange: parentPageRangeInput,
    });
    if (!parentCompat.compatible) {
      return c.json(
        {
          success: false,
          code: "SCOPED_VERIFICATION_MISMATCH",
          mismatchCode: parentCompat.mismatchCode,
          error: parentCompat.reason || "Attached PDF verification does not match this exam paper scope.",
        },
        400
      );
    }
  }
  const serverParentVerified = parentIsReviewedUnverified ? false : computeServerOfficialVerified(parentVaultDoc, parentCompat);
  if (markingRules && (parentVaultDoc || clientSentOfficialVerified)) {
    markingRules.officialVerified = serverParentVerified;
    markingRulesJson = JSON.stringify(markingRules);
  }
  const nowCreateMs = Date.now();
  const syllabusUploadedAt = stagedRef ? nowCreateMs : (directVaultRef ? Number(body.syllabusUploadedAt ?? body.syllabus_uploaded_at ?? nowCreateMs) || nowCreateMs : 0);
  const syllabusUrl = stagedRef
    ? `/api/exams/${encodeURIComponent(id)}/syllabus?k=${encodeURIComponent(stagedRef)}&v=${syllabusUploadedAt}`
    : directVaultRef;
  const resolvedParentFileName = parentRef ? (syllabusFileName || parentVaultDoc?.fileName || "syllabus.pdf") : syllabusFileName;
  const resolvedParentSizeBytes = parentRef
    ? (parentVaultDoc && parentVaultDoc.fileSizeBytes > 0 ? parentVaultDoc.fileSizeBytes : syllabusSizeBytesInput)
    : syllabusSizeBytesInput;
  if (parentVaultDoc && !parentIsReviewedUnverified && officialSyllabusUrl && parentVaultDoc.sourceUrl && officialSyllabusUrl !== parentVaultDoc.sourceUrl) {
    return c.json(
      {
        success: false,
        code: "OFFICIAL_SOURCE_MISMATCH",
        error: "officialSyllabusUrl conflicts with verified document source.",
      },
      400
    );
  }
  const resolvedParentOfficialUrl = parentVaultDoc
    ? (parentIsReviewedUnverified ? (officialSyllabusUrl || parentVaultDoc.sourceUrl || "") : (parentVaultDoc.sourceUrl || ""))
    : officialSyllabusUrl;
  const effectiveSyllabusHash = parentVaultDoc?.sha256 || (parentRef ? stagedSyllabusShaInput : initialSyllabusHash);
  const parentOfficialSyllabusMeta = parentVaultDoc
    ? buildOfficialSyllabusMeta(parentVaultDoc, {
        boardName: parentBoardInput || parentVaultDoc.boardName,
        department: parentDeptInput || parentVaultDoc.department,
        subject: parentSubjectInput || parentVaultDoc.subject,
        paper: parentPaperInput || parentVaultDoc.paper,
        paperRole: parentPaperRoleInput || parentVaultDoc.paperRole,
        stage: parentStageInput || parentVaultDoc.stageKey,
        level: parentLevelInput,
        sectionLabel: parentSectionLabelInput || parentVaultDoc.sectionLabel,
        officialYear: parentYearInput ?? parentVaultDoc.officialYear,
        syllabusPageRange: parentPageRangeInput || parentVaultDoc.syllabusPageRange,
        sourceUrl: resolvedParentOfficialUrl,
        fileName: resolvedParentFileName,
        compat: parentCompat,
      })
    : null;
  const maxOrder = await db.prepare("SELECT MAX(display_order) as m FROM exams").first<{ m: number | null }>();
  const baseOrder = (maxOrder?.m ?? -1) + 1;
  const insertCols = [
    "id",
    "exam_name",
    "time_limit_minutes",
    "category",
    "syllabus",
    "test_number",
    "question_count",
    "auto_generation_enabled",
    "auto_gen_time",
    "timezone",
    "generation_prompt",
    "image_url",
    "negative_marking_text",
    "negative_marking_value",
    "parent_exam_id",
    "publish_mode",
    "ai_prompt",
    "ai_language",
    "ai_difficulty",
    "cutoffs_json",
    "auto_gen_count",
    "display_order",
    ...(examCols.has("avatar_url") ? ["avatar_url"] : []),
    ...(examCols.has("avatar_emoji") ? ["avatar_emoji"] : []),
    ...(examCols.has("avatar_color") ? ["avatar_color"] : []),
    ...(examCols.has("syllabus_url") ? ["syllabus_url"] : []),
    ...(examCols.has("syllabus_file_name") ? ["syllabus_file_name"] : []),
    ...(examCols.has("syllabus_size_bytes") ? ["syllabus_size_bytes"] : []),
    ...(examCols.has("syllabus_uploaded_at") ? ["syllabus_uploaded_at"] : []),
    ...(examCols.has("easy_every_n_tests") ? ["easy_every_n_tests"] : []),
    ...(examCols.has("syllabus_outline") ? ["syllabus_outline"] : []),
    ...(examCols.has("official_syllabus_url") ? ["official_syllabus_url"] : []),
    ...(examCols.has("syllabus_hash") ? ["syllabus_hash"] : []),
    ...(examCols.has("access_rule") ? ["access_rule"] : []),
    ...(examCols.has("free_mock_limit") ? ["free_mock_limit"] : []),
    ...(examCols.has("target_exam_date") ? ["target_exam_date"] : []),
    ...(examCols.has("enable_full_tests") ? ["enable_full_tests"] : []),
    ...(examCols.has("enable_topic_tests") ? ["enable_topic_tests"] : []),
    ...(examCols.has("enable_pyq_tests") ? ["enable_pyq_tests"] : []),
    ...(examCols.has("enable_leaderboard") ? ["enable_leaderboard"] : []),
    ...(examCols.has("cutoff_mode") ? ["cutoff_mode"] : []),
    ...(examCols.has("official_cutoff_year") ? ["official_cutoff_year"] : []),
    ...(examCols.has("auto_cutoff_min_sample") ? ["auto_cutoff_min_sample"] : []),
    ...(examCols.has("marking_rules_json") ? ["marking_rules_json"] : []),
    ...(examCols.has("sections_json") ? ["sections_json"] : []),
    ...(examCols.has("official_cutoffs_json") ? ["official_cutoffs_json"] : []),
    ...(examCols.has("custom_prompt_notes") ? ["custom_prompt_notes"] : []),
  ];
  const insertVals: Array<string | number> = [
    id,
    name,
    minutes,
    category,
    syllabusText,
    testNumber,
    questionCount,
    autoGenEnabled,
    autoGenTime,
    timezone,
    effectivePrompt,
    imageUrl,
    negText,
    negValue,
    parentExamId,
    publishMode,
    effectivePrompt,
    aiLanguage,
    aiDifficulty,
    cutoffsJson,
    autoGenCount,
    baseOrder,
    ...(examCols.has("avatar_url") ? [avatarUrl] : []),
    ...(examCols.has("avatar_emoji") ? [avatarEmoji] : []),
    ...(examCols.has("avatar_color") ? [avatarColor] : []),
    ...(examCols.has("syllabus_url") ? [syllabusUrl] : []),
    ...(examCols.has("syllabus_file_name") ? [resolvedParentFileName] : []),
    ...(examCols.has("syllabus_size_bytes") ? [resolvedParentSizeBytes] : []),
    ...(examCols.has("syllabus_uploaded_at") ? [syllabusUploadedAt] : []),
    ...(examCols.has("easy_every_n_tests") ? [easyEveryNTests] : []),
    ...(examCols.has("syllabus_outline") ? [syllabusOutline] : []),
    ...(examCols.has("official_syllabus_url") ? [resolvedParentOfficialUrl] : []),
    ...(examCols.has("syllabus_hash") ? [effectiveSyllabusHash] : []),
    ...(examCols.has("access_rule") ? [accessRule] : []),
    ...(examCols.has("free_mock_limit") ? [freeMockLimit] : []),
    ...(examCols.has("target_exam_date") ? [targetExamDate] : []),
    ...(examCols.has("enable_full_tests") ? [enableFullTests] : []),
    ...(examCols.has("enable_topic_tests") ? [enableTopicTests] : []),
    ...(examCols.has("enable_pyq_tests") ? [enablePyqTests] : []),
    ...(examCols.has("enable_leaderboard") ? [enableLeaderboard] : []),
    ...(examCols.has("cutoff_mode") ? [cutoffMode] : []),
    ...(examCols.has("official_cutoff_year") ? [officialCutoffYear] : []),
    ...(examCols.has("auto_cutoff_min_sample") ? [autoCutoffMinSample] : []),
    ...(examCols.has("marking_rules_json") ? [markingRulesJson] : []),
    ...(examCols.has("sections_json") ? [sectionsJson] : []),
    ...(examCols.has("official_cutoffs_json") ? [officialCutoffsJson] : []),
    ...(examCols.has("custom_prompt_notes") ? [customPromptNotes] : []),
  ];

  const insertSql = `INSERT INTO exams (${insertCols.join(", ")}) VALUES (${insertCols.map(() => "?").join(", ")})`;
  const insertStmt = db.prepare(insertSql).bind(...insertVals);

  const subStmts: D1PreparedStatement[] = preparedSubExams.map((sub, idx) => {
    const subVals: Array<string | number> = [
      sub.id,
      sub.name,
      sub.minutes,
      sub.category,
      sub.syllabusText,
      testNumber,
      sub.questionCount,
      autoGenEnabled,
      autoGenTime,
      timezone,
      sub.effectivePrompt,
      sub.avatarUrl,
      sub.negText,
      sub.negValue,
      id,
      sub.publishMode,
      sub.effectivePrompt,
      sub.aiLanguage,
      sub.aiDifficulty,
      sub.cutoffsJson,
      autoGenCount,
      baseOrder + idx + 1,
      ...(examCols.has("avatar_url") ? [sub.avatarUrl] : []),
      ...(examCols.has("avatar_emoji") ? [sub.avatarEmoji] : []),
      ...(examCols.has("avatar_color") ? [sub.avatarColor] : []),
      ...(examCols.has("syllabus_url") ? [sub.syllabusUrl] : []),
      ...(examCols.has("syllabus_file_name") ? [sub.syllabusFileName] : []),
      ...(examCols.has("syllabus_size_bytes") ? [sub.syllabusSizeBytes] : []),
      ...(examCols.has("syllabus_uploaded_at") ? [sub.syllabusUploadedAt] : []),
      ...(examCols.has("easy_every_n_tests") ? [easyEveryNTests] : []),
      ...(examCols.has("syllabus_outline") ? [sub.syllabusOutline] : []),
      ...(examCols.has("official_syllabus_url") ? [sub.officialSyllabusUrl] : []),
      ...(examCols.has("syllabus_hash") ? [sub.syllabusHash] : []),
      ...(examCols.has("access_rule") ? [sub.accessRule] : []),
      ...(examCols.has("free_mock_limit") ? [sub.freeMockLimit] : []),
      ...(examCols.has("target_exam_date") ? [sub.targetExamDate] : []),
      ...(examCols.has("enable_full_tests") ? [sub.enableFullTests] : []),
      ...(examCols.has("enable_topic_tests") ? [sub.enableTopicTests] : []),
      ...(examCols.has("enable_pyq_tests") ? [sub.enablePyqTests] : []),
      ...(examCols.has("enable_leaderboard") ? [sub.enableLeaderboard] : []),
      ...(examCols.has("cutoff_mode") ? [sub.cutoffMode] : []),
      ...(examCols.has("official_cutoff_year") ? [sub.officialCutoffYear] : []),
      ...(examCols.has("auto_cutoff_min_sample") ? [sub.autoCutoffMinSample] : []),
      ...(examCols.has("marking_rules_json") ? [sub.markingRulesJson] : []),
      ...(examCols.has("sections_json") ? [sub.sectionsJson] : []),
      ...(examCols.has("official_cutoffs_json") ? [sub.officialCutoffsJson] : []),
      ...(examCols.has("custom_prompt_notes") ? [customPromptNotes] : []),
    ];
    return db.prepare(insertSql).bind(...subVals);
  });

  // Atomically link verified official_documents inside the SAME db.batch() so failures roll back everything.
  const linkStmts: D1PreparedStatement[] = [];
  const linkCols = await getTableColumns(db, "official_document_links");


  if (parentVaultDoc) {
    const pLink = buildExamAttachmentLinkStmt(db, linkCols, nowCreateMs, parentVaultDoc, {
      examId: id,
      examName: name,
      boardName: parentBoardInput,
      post: parentPostInput,
      department: parentDeptInput,
      subject: parentSubjectInput,
      paper: parentPaperInput,
      paperRole: parentPaperRoleInput,
      stage: parentStageInput,
      level: parentLevelInput,
      officialYear: parentYearInput,
      pageRange: parentPageRangeInput,
      sectionLabel: parentSectionLabelInput,
      sourceUrl: resolvedParentOfficialUrl,
      fileName: resolvedParentFileName,
      reviewVerifyJson: parentReviewAuth.linkVerifyJson || undefined,
      ...(parentIsReviewedUnverified ? { captureMethod: parentReviewAuth.captureMethod || "admin_upload", forceAdminUploaded: true } : {}),
    });
    if (pLink) linkStmts.push(pLink);
  }
  for (const sub of preparedSubExams) {
    if (sub.vaultDoc) {
      const sLink = buildExamAttachmentLinkStmt(db, linkCols, nowCreateMs, sub.vaultDoc, {
        examId: sub.id,
        examName: sub.name,
        boardName: sub.boardName,
        post: sub.post,
        department: sub.department,
        subject: sub.subject,
        paper: sub.paper,
        paperRole: sub.paperRole,
        stage: sub.stage,
        level: sub.level,
        officialYear: sub.officialYear,
        pageRange: sub.pageRange,
        sectionLabel: sub.sectionLabel,
        sourceUrl: sub.officialSyllabusUrl,
        fileName: sub.syllabusFileName,
        reviewVerifyJson: sub.reviewVerifyJson,
        ...(sub.forceAdminUploaded ? { captureMethod: sub.captureMethod || "admin_upload", forceAdminUploaded: true } : {}),
      });
      if (sLink) linkStmts.push(sLink);
    }
  }

  const user = c.get("user");
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: preparedSubExams.length > 0 ? "EXAM_BUNDLE_CREATED" : "EXAM_CREATED",
    description: preparedSubExams.length > 0
      ? `Created exam bundle '${name}' (${category}) with ${preparedSubExams.length} sub-exam(s)`
      : `Created exam '${name}' (${category})`,
    targetType: "exam",
    targetId: id,
    metadata: {
      examName: name,
      category,
      parentExamId,
      accessRule,
      cutoffMode,
      omrFifthOptionEnabled: Boolean(markingRules?.omrFifthOptionEnabled),
      subExamCount: preparedSubExams.length,
    },
  });

  const suppliedTopics = normalizeDiscoveredTopics(body.topics, 30);
  const topicStmts: D1PreparedStatement[] = [];
  if (suppliedTopics.length > 0) {
    try {
      const hasTopicsTable = await db
        .prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'exam_topics' LIMIT 1")
        .first();
      if (hasTopicsTable) {
        const nowIso = new Date().toISOString();
        suppliedTopics.forEach((t, idx) => {
          topicStmts.push(
            db
              .prepare(
                `INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active, created_at, updated_at)
                 VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)`
              )
              .bind(crypto.randomUUID(), id, t.title, t.unitName, t.weight, idx, nowIso, nowIso)
          );
        });
      }
    } catch {}
  }

  await db.batch([insertStmt, ...subStmts, ...linkStmts, auditStmt, ...topicStmts]);
  await purgeEdgeCache(c, ["/api/exams"]);

  const topicAutoGenScheduled = false;

  return c.json(
    {
      success: true,
      data: {
        id,
        examName: name,
        category,
        timeLimitMinutes: minutes,
        questionCount,
        negativeMarkingText: negText,
        negativeMarkingValue: negValue,
        parentExamId,
        publishMode,
        aiLanguage,
        avatarUrl,
        avatarEmoji,
        avatarColor: hasAvatarColor ? avatarColor : null,
        syllabusUrl,
        syllabusFileName: resolvedParentFileName,
        syllabusSizeBytes: resolvedParentSizeBytes,
        syllabusUploadedAt,
        accessRule,
        freeMockLimit,
        targetExamDate,
        enableFullTests: enableFullTests === 1,
        enableTopicTests: enableTopicTests === 1,
        enablePyqTests: enablePyqTests === 1,
        enableLeaderboard: enableLeaderboard === 1,
        cutoffMode,
        officialCutoffYear,
        officialCutoffs: officialCutoffsObj,
        autoCutoffMinSample,
        markingRules,
        sections: sectionsList,
        cutoffs: cutoffsObj,
        subExamCount: preparedSubExams.length,
        liveTestCount: 0,
        totalTestCount: 0,
        subExams: preparedSubExams.map((s) => ({
          id: s.id,
          examName: s.name,
          category: s.category,
          parentExamId: id,
          timeLimitMinutes: s.minutes,
          questionCount: s.questionCount,
          negativeMarkingText: s.negText,
          publishMode: s.publishMode,
          markingRules: s.markingRules,
          sections: s.sections,
          accessRule: s.accessRule,
          syllabusUrl: s.syllabusUrl,
          syllabusFileName: s.syllabusFileName,
          syllabusSizeBytes: s.syllabusSizeBytes,
          syllabusUploadedAt: s.syllabusUploadedAt,
          officialSyllabusUrl: s.officialSyllabusUrl,
          syllabusHash: s.syllabusHash,
        })),
        autoGenerationEnabled: autoGenEnabled === 1,
        autoGenTime,
        autoGenCount,
        easyEveryNTests,
        syllabusOutline,
        officialSyllabusUrl: resolvedParentOfficialUrl,
        syllabusHash: effectiveSyllabusHash,
        syllabusCheckedAt: 0,
        topicAutoGenScheduled,
        ...(parentOfficialSyllabusMeta ? { officialSyllabusMeta: parentOfficialSyllabusMeta } : {}),
      },
    },
    201
  );
});

// PUT /api/exams/reorder - Persist Home & Admin exam display order (Admin)
examRoutes.put("/reorder", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  const rawIds = body && !Array.isArray(body) ? body.orderedIds : null;
  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 200 ||
    rawIds.some((id) => typeof id !== "string" || !id.trim() || id.length > 128) ||
    new Set(rawIds.map((id) => String(id).trim())).size !== rawIds.length
  ) {
    return c.json({ success: false, error: "Provide 1 to 200 unique exam IDs in orderedIds" }, 400);
  }
  const orderedIds = rawIds.map((id) => String(id).trim());
  const db = c.env.DB;
  const { results: existing } = await db.prepare("SELECT id FROM exams").all<{ id: string }>();
  const existingSet = new Set((existing || []).map((r) => r.id));
  if (orderedIds.some((id) => !existingSet.has(id))) {
    return c.json({ success: false, error: "One or more exams do not exist" }, 404);
  }

  const updateStmts = orderedIds.map((examId, idx) =>
    db.prepare("UPDATE exams SET display_order = ? WHERE id = ?").bind(idx, examId)
  );
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAMS_REORDERED",
    description: `Reordered ${orderedIds.length} exam(s)`,
    targetType: "exam",
    targetId: "batch",
    metadata: { count: orderedIds.length },
  });
  await db.batch([...updateStmts, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({ success: true, data: { orderedIds } });
});

// PUT /api/exams/:id - Full settings update (Admin)
examRoutes.put("/:id", requirePermission("manage_exams"), async (c) => {
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) return c.json({ success: false, error: "Provide exam settings" }, 400);
  if (body.examName !== undefined && typeof body.examName !== "string") return c.json({ success: false, error: "Provide a nonempty exam name" }, 400);
  const db = c.env.DB;

  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const examName = body.examName !== undefined ? String(body.examName).trim() : existing.exam_name;
  if (!examName) {
    return c.json({ success: false, error: "Exam name cannot be empty" }, 400);
  }

  let minutes = existing.time_limit_minutes;
  if (body.timeLimitMinutes !== undefined && body.timeLimitMinutes !== null) {
    const parsed = Number(body.timeLimitMinutes);
    if (isNaN(parsed) || parsed < 1 || parsed > 600) {
      return c.json(
        {
          success: false,
          code: parsed === 0 ? "UNTIMED_NOT_SUPPORTED" : "INVALID_DURATION",
          error: parsed === 0
            ? "Untimed exams are not supported by server-authoritative timing. Enter a duration between 1 and 600 minutes."
            : "Enter minutes between 1 and 600",
        },
        400
      );
    }
    minutes = parsed;
  }

  let negText = existing.negative_marking_text || "0";
  let negValue = existing.negative_marking_value ?? 0;
  if (body.negativeMarkingText !== undefined && body.negativeMarkingText !== null) {
    const parsed = parseNegativeMarking(String(body.negativeMarkingText));
    if (!parsed) {
      return c.json({ success: false, error: "Enter like 1/3, 1/4, 0.25 or 0" }, 400);
    }
    negText = parsed.text;
    negValue = parsed.value;
  }

  const testNumber = body.testNumber !== undefined ? String(body.testNumber).trim() : existing.test_number;
  const questionCount = parseExplicitQuestionCount(body.questionCount, existing.question_count);
  if (questionCount === null) {
    return c.json(
      { success: false, error: `questionCount must be an integer between ${EXAM_MIN_QUESTIONS} and ${EXAM_MAX_QUESTIONS}` },
      400
    );
  }
  const hasMarkingRulesUpdate = body.markingRules !== undefined;
  let putClientSentOfficialVerified = false;
  let putMarkingRulesObj: CanonicalMarkingRules | null = null;
  let markingRulesJson = String(existing.marking_rules_json || "{}");
  if (hasMarkingRulesUpdate || body.negativeMarkingText !== undefined || body.questionCount !== undefined) {
    const existingParsedRules = parseJsonObjectSafe(existing.marking_rules_json);
    const baseRules = hasMarkingRulesUpdate
      ? (body.markingRules && typeof body.markingRules === "object" && !Array.isArray(body.markingRules)
          ? { ...(body.markingRules as Record<string, unknown>) }
          : null)
      : existingParsedRules;
    if (!baseRules) {
      return c.json({ success: false, error: "markingRules must be a JSON object" }, 400);
    }
    putClientSentOfficialVerified =
      hasMarkingRulesUpdate &&
      (baseRules.officialVerified !== undefined || baseRules.official_verified !== undefined);
    delete baseRules.officialVerified;
    delete baseRules.official_verified;
    if (hasMarkingRulesUpdate && existingParsedRules) {
      if (baseRules.officialName === undefined && existingParsedRules.officialName) {
        baseRules.officialName = existingParsedRules.officialName;
      }
      if (baseRules.conductingBoard === undefined && existingParsedRules.conductingBoard) {
        baseRules.conductingBoard = existingParsedRules.conductingBoard;
      }
    }
    if (body.negativeMarkingText !== undefined && baseRules.wrongPenalty === undefined && baseRules.wrongPenaltyNum === undefined) {
      baseRules.wrongPenalty = negText;
    }
    const markVal = validateMarkingRulesInput(baseRules, questionCount);
    if (!markVal.valid) {
      return c.json({ success: false, error: markVal.error }, 400);
    }
    putMarkingRulesObj = markVal.rules;
    markingRulesJson = JSON.stringify(markVal.rules);
    if (hasMarkingRulesUpdate && body.negativeMarkingText === undefined) {
      negText = markVal.rules.wrongPenaltyText;
      negValue = markVal.rules.wrongPenaltyNum / markVal.rules.wrongPenaltyDen;
    }
  }

  const hasSectionsUpdate = body.sections !== undefined;
  const rawSectionsCandidate = hasSectionsUpdate
    ? body.sections
    : parseJsonSectionsSafe(existing.sections_json);
  let sectionsJson = String(existing.sections_json || "[]");
  if (hasSectionsUpdate || (body.questionCount !== undefined && Array.isArray(rawSectionsCandidate) && rawSectionsCandidate.length > 0)) {
    const secVal = validateAndNormalizeSections(rawSectionsCandidate, questionCount);
    if (!secVal.valid) {
      return c.json({ success: false, error: secVal.error }, 400);
    }
    sectionsJson = JSON.stringify(secVal.sections);
  }

  let cutoffsJson = existing.cutoffs_json || "{}";
  if (body.cutoffs !== undefined) {
    const cutoffs = normalizeCutoffs(body.cutoffs);
    if (!cutoffs) return c.json({ success: false, error: "Cutoffs must map valid category names to non-negative numeric values" }, 400);
    cutoffsJson = JSON.stringify(cutoffs);
  }
  const hasOfficialCutoffsUpdate = body.officialCutoffs !== undefined || body.official_cutoffs !== undefined;
  let officialCutoffsJson = String(existing.official_cutoffs_json || "{}");
  if (hasOfficialCutoffsUpdate) {
    const offCutoffs = normalizeCutoffs(body.officialCutoffs ?? body.official_cutoffs);
    if (!offCutoffs) return c.json({ success: false, error: "officialCutoffs must map valid category names to non-negative numeric values" }, 400);
    officialCutoffsJson = JSON.stringify(offCutoffs);
  }

  const hasOfficialYearUpdate = body.officialCutoffYear !== undefined || body.official_cutoff_year !== undefined;
  const officialCutoffYear = hasOfficialYearUpdate
    ? Math.round(Number(body.officialCutoffYear ?? body.official_cutoff_year ?? 0) || 0)
    : Number(existing.official_cutoff_year || 0);
  if (hasOfficialYearUpdate && officialCutoffYear !== 0 && (officialCutoffYear < 1990 || officialCutoffYear > 2100)) {
    return c.json({ success: false, error: "officialCutoffYear must be 0 or between 1990 and 2100" }, 400);
  }

  const hasCutoffModeUpdate = body.cutoffMode !== undefined || body.cutoff_mode !== undefined;
  const cutoffMode = hasCutoffModeUpdate
    ? normalizeCutoffMode(body.cutoffMode ?? body.cutoff_mode, "off")
    : normalizeCutoffMode(existing.cutoff_mode, "off");
  if (!cutoffMode) {
    return c.json({ success: false, error: "cutoffMode must be 'off', 'manual', or 'auto'" }, 400);
  }

  const hasMinSampleUpdate = body.autoCutoffMinSample !== undefined || body.auto_cutoff_min_sample !== undefined;
  const autoCutoffMinSample = hasMinSampleUpdate
    ? Number(body.autoCutoffMinSample ?? body.auto_cutoff_min_sample)
    : Number(existing.auto_cutoff_min_sample ?? 30);
  if (hasMinSampleUpdate && (!Number.isInteger(autoCutoffMinSample) || autoCutoffMinSample < 5 || autoCutoffMinSample > 500)) {
    return c.json({ success: false, error: "autoCutoffMinSample must be an integer between 5 and 500" }, 400);
  }

  const hasAccessRuleUpdate = body.accessRule !== undefined || body.access_rule !== undefined;
  const accessRule = hasAccessRuleUpdate
    ? normalizeAccessRule(body.accessRule ?? body.access_rule, "free")
    : normalizeAccessRule(existing.access_rule, "free");
  if (!accessRule) {
    return c.json({ success: false, error: "accessRule must be 'free', 'premium', or 'first_n_free'" }, 400);
  }

  const hasFreeLimitUpdate = body.freeMockLimit !== undefined || body.free_mock_limit !== undefined;
  const freeMockLimit = hasFreeLimitUpdate
    ? Number(body.freeMockLimit ?? body.free_mock_limit)
    : Number(existing.free_mock_limit || 0);
  if (hasFreeLimitUpdate && (!Number.isInteger(freeMockLimit) || freeMockLimit < 0 || freeMockLimit > 1000)) {
    return c.json({ success: false, error: "freeMockLimit must be an integer between 0 and 1000" }, 400);
  }

  const hasTargetDateUpdate = body.targetExamDate !== undefined || body.target_exam_date !== undefined;
  const targetDateCheck = normalizeTargetExamDate(
    hasTargetDateUpdate ? (body.targetExamDate ?? body.target_exam_date) : undefined,
    String(existing.target_exam_date || "")
  );
  if (!targetDateCheck.valid) {
    return c.json({ success: false, error: "targetExamDate must use YYYY-MM-DD format" }, 400);
  }
  const targetExamDate = targetDateCheck.value;

  const hasAvatarUrlUpdate = body.avatarUrl !== undefined || body.imageUrl !== undefined;
  const nextAvatarUrlCheck = normalizeAvatarUrlInput(
    body.avatarUrl !== undefined ? body.avatarUrl : body.imageUrl,
    String(existing.avatar_url || existing.image_url || "")
  );
  if (hasAvatarUrlUpdate && !nextAvatarUrlCheck.valid) {
    return c.json({ success: false, error: "Invalid avatarUrl" }, 400);
  }
  const hasAvatarEmojiUpdate = body.avatarEmoji !== undefined || body.avatar_emoji !== undefined;
  const nextAvatarEmoji = hasAvatarEmojiUpdate
    ? String(body.avatarEmoji ?? body.avatar_emoji ?? "").trim().slice(0, 64)
    : String(existing.avatar_emoji || "");
  const hasAvatarColorUpdate = body.avatarColor !== undefined || body.avatar_color !== undefined;
  const nextAvatarColor = hasAvatarColorUpdate
    ? (body.avatarColor === null || body.avatar_color === null ? -1 : Math.round(Number(body.avatarColor ?? body.avatar_color)))
    : Number(existing.avatar_color ?? -1);
  if (hasAvatarColorUpdate && (!Number.isInteger(nextAvatarColor) || nextAvatarColor < -1 || nextAvatarColor > 30)) {
    return c.json({ success: false, error: "avatarColor must be an integer between -1 and 30" }, 400);
  }

  const hasFullToggle = body.enableFullTests !== undefined || body.enable_full_tests !== undefined;
  const enableFullTests = (hasFullToggle ? (body.enableFullTests ?? body.enable_full_tests) : (existing.enable_full_tests ?? 1)) ? 1 : 0;
  const hasTopicToggle = body.enableTopicTests !== undefined || body.enable_topic_tests !== undefined;
  const enableTopicTests = (hasTopicToggle ? (body.enableTopicTests ?? body.enable_topic_tests) : (existing.enable_topic_tests ?? 1)) ? 1 : 0;
  const hasPyqToggle = body.enablePyqTests !== undefined || body.enable_pyq_tests !== undefined;
  const enablePyqTests = (hasPyqToggle ? (body.enablePyqTests ?? body.enable_pyq_tests) : (existing.enable_pyq_tests ?? 1)) ? 1 : 0;
  const hasLbToggle = body.enableLeaderboard !== undefined || body.enable_leaderboard !== undefined;
  const enableLeaderboard = (hasLbToggle ? (body.enableLeaderboard ?? body.enable_leaderboard) : (existing.enable_leaderboard ?? 1)) ? 1 : 0;
  const autoGenEnabled = body.autoGenEnabled !== undefined
    ? (body.autoGenEnabled ? 1 : 0)
    : (body.autoGenerationEnabled !== undefined ? (body.autoGenerationEnabled ? 1 : 0) : existing.auto_generation_enabled);
  const autoGenTime = body.autoGenTime !== undefined ? String(body.autoGenTime).trim() : existing.auto_gen_time;
  const parsedAutoGenCount = parseAutoGenCount(body.autoGenCount ?? body.auto_gen_count);
  if (!parsedAutoGenCount.valid) {
    return c.json({ success: false, error: "autoGenCount must be an integer between 1 and 10" }, 400);
  }
  const autoGenCount = parsedAutoGenCount.provided
    ? parsedAutoGenCount.value
    : Math.max(1, Math.min(10, Number(existing.auto_gen_count ?? 1) || 1));
  const parsedEasyCycle = parseEasyEveryNTests(body.easyEveryNTests ?? body.easy_every_n_tests);
  if (!parsedEasyCycle.valid) {
    return c.json({ success: false, error: "easyEveryNTests must be 0 or an integer between 2 and 10" }, 400);
  }
  const easyEveryNTests = parsedEasyCycle.provided
    ? parsedEasyCycle.value
    : Number(existing.easy_every_n_tests || 0);
  const hasSyllabusOutlineUpdate = body.syllabusOutline !== undefined || body.syllabus_outline !== undefined;
  const syllabusOutline = hasSyllabusOutlineUpdate
    ? String(body.syllabusOutline ?? body.syllabus_outline ?? "").trim()
    : String(existing.syllabus_outline || "");
  if (syllabusOutline.length > 4000) {
    return c.json({ success: false, error: "syllabusOutline cannot exceed 4000 characters" }, 400);
  }
  const hasSyllabusTextUpdate = body.syllabus !== undefined;
  if (hasSyllabusTextUpdate && typeof body.syllabus !== "string") {
    return c.json({ success: false, error: "syllabus must be a string" }, 400);
  }
  const syllabusText = hasSyllabusTextUpdate
    ? String(body.syllabus).trim()
    : String(existing.syllabus || "");
  if (syllabusText.length > 10_000) {
    return c.json({ success: false, error: "syllabus cannot exceed 10000 characters" }, 400);
  }
  const hasOfficialUrlUpdate = body.officialSyllabusUrl !== undefined || body.official_syllabus_url !== undefined;
  const rawOfficialUrl = body.officialSyllabusUrl !== undefined ? body.officialSyllabusUrl : body.official_syllabus_url;
  const officialUrlCheck = validateOfficialSyllabusUrl(rawOfficialUrl);
  if (hasOfficialUrlUpdate && !officialUrlCheck.valid) {
    return c.json({ success: false, error: officialUrlCheck.error || "Invalid officialSyllabusUrl" }, 400);
  }
  const officialSyllabusUrl = hasOfficialUrlUpdate
    ? officialUrlCheck.url
    : String(existing.official_syllabus_url || "");
  const officialUrlChanged =
    hasOfficialUrlUpdate && officialSyllabusUrl !== String(existing.official_syllabus_url || "");
  const syllabusContentUpdated = hasSyllabusOutlineUpdate || hasSyllabusTextUpdate;
  const hasExistingPdfAttachment = Boolean(String(existing.syllabus_url || "").trim());
  const syllabusHash = syllabusContentUpdated && !hasExistingPdfAttachment
    ? await computeStoredSyllabusHash(syllabusText, syllabusOutline)
    : String(existing.syllabus_hash || "");
  const syllabusCheckedAt = officialUrlChanged && !syllabusContentUpdated
    ? 0
    : Number(existing.syllabus_checked_at || 0);
  let expectedSyllabusUrl =
    typeof body.expectedSyllabusUrl === "string" ? body.expectedSyllabusUrl.trim() : null;
  if (expectedSyllabusUrl !== null && expectedSyllabusUrl !== String(existing.syllabus_url || "").trim()) {
    return c.json(
      {
        success: false,
        code: "STALE_ATTACHMENT",
        error: "Exam syllabus attachment changed concurrently. Refresh and retry.",
      },
      409
    );
  }
  const explicitClearFlag = body.clearSyllabus === true || body.removeSyllabus === true;
  const hasSyllabusUrlUpdate = body.syllabusUrl !== undefined;
  const incomingPutSyllabusUrl = hasSyllabusUrlUpdate ? String(body.syllabusUrl ?? "").trim() : "";
  const maxPutUrlLen = maxAllowedSyllabusUrlLength(incomingPutSyllabusUrl);
  if (incomingPutSyllabusUrl.length > maxPutUrlLen) {
    return c.json({ success: false, code: "INVALID_SYLLABUS_URL", error: `syllabusUrl cannot exceed ${maxPutUrlLen} characters` }, 400);
  }
  const putStagedRef = incomingPutSyllabusUrl.startsWith("/api/admin/ai/syllabus-stage/preview?")
    ? extractSyllabusStorageRef(incomingPutSyllabusUrl)
    : "";
  const putDirectVaultRef =
    hasSyllabusUrlUpdate && !putStagedRef && isValidStoredSyllabusRef(incomingPutSyllabusUrl)
      ? incomingPutSyllabusUrl
      : "";
  // R3: Omitting syllabusUrl OR sending empty syllabusUrl without an explicit guard
  // (clearSyllabus/removeSyllabus flag or expectedSyllabusUrl CAS witness) MUST NOT wipe
  // an existing attachment during unrelated exam edits.
  const putSyllabusIsClear =
    explicitClearFlag ||
    (hasSyllabusUrlUpdate && incomingPutSyllabusUrl === "" && expectedSyllabusUrl !== null);
  const putSyllabusIsValidVault = !putSyllabusIsClear && hasSyllabusUrlUpdate && (putStagedRef !== "" || putDirectVaultRef !== "");
  const shouldWriteSyllabusUrl = putSyllabusIsClear || putSyllabusIsValidVault;

  const hasPutSize = body.syllabusSizeBytes !== undefined || body.syllabus_size_bytes !== undefined;
  const putSizeCheck = hasPutSize
    ? validateSyllabusSizeBytesInput(body.syllabusSizeBytes ?? body.syllabus_size_bytes)
    : { valid: true as const, value: Number(existing.syllabus_size_bytes || 0) };
  if (!putSizeCheck.valid) {
    return c.json({ success: false, code: "INVALID_SYLLABUS_SIZE", error: putSizeCheck.error }, 400);
  }
  const hasPutHash = body.syllabusHash !== undefined || body.syllabus_hash !== undefined || body.sha256 !== undefined;
  const putHashCheck = hasPutHash
    ? validateSyllabusHashInput(body.syllabusHash ?? body.syllabus_hash ?? body.sha256)
    : { valid: true as const, value: "" };
  if (!putHashCheck.valid) {
    return c.json({ success: false, code: "INVALID_SYLLABUS_HASH", error: putHashCheck.error }, 400);
  }
  const putRef = putSyllabusIsClear ? "" : (putStagedRef || (putDirectVaultRef ? extractSyllabusStorageRef(putDirectVaultRef) : ""));
  const putReviewToken = putSyllabusIsClear ? "" : extractReviewTokenFromPayloadOrUrl(body.reviewToken, incomingPutSyllabusUrl);
  if (hasOfficialUrlUpdate && officialSyllabusUrl && isSpamOrCoachingUrl(officialSyllabusUrl)) {
    return c.json({ success: false, code: "DOC_GATE_REJECTED", error: "Coaching or aggregator URLs cannot be attached." }, 400);
  }
  if (putRef && isPendingReviewStorageRef(putRef)) {
    return c.json({ success: false, code: "REVIEW_CONFIRMATION_REQUIRED", error: "Pending review document must be confirmed before attaching." }, 400);
  }
  if (putRef && isStagedOrDraftStorageRef(putRef) && !putReviewToken) {
    return c.json({ success: false, code: "REVIEW_CONFIRMATION_REQUIRED", error: "Staged document authorization token is required before attaching." }, 400);
  }
  let putVaultDoc: OfficialDocumentRecord | null = null;
  if (putRef) {
    const putLookup = await lookupOfficialDocumentByStorageRefStrict(db, putRef);
    if (putLookup.status === "error") {
      return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Could not verify replacement syllabus authorization." }, 503);
    }
    if (putLookup.status === "missing") {
      return c.json({ success: false, code: "DOC_GATE_REQUIRED", error: "Replacement must reference a registered, authorized syllabus document." }, 400);
    }
    putVaultDoc = putLookup.doc;
  }
  if (putSyllabusIsValidVault && !putVaultDoc) {
    return c.json({ success: false, code: "DOC_GATE_REQUIRED", error: "Replacement must reference an approved syllabus document." }, 400);
  }
  const putYearInput =
    Number.isInteger(Number(body.officialYear)) && Number(body.officialYear) >= 1990
      ? Number(body.officialYear)
      : null;
  const putPageRangeInput = String(body.syllabusPageRange ?? body.syllabus_page_range ?? "").trim().slice(0, 64);
  const putSectionLabelInput = String(body.sectionLabel ?? body.section_label ?? "").trim().slice(0, 160);
  const putBoardInput = body.boardName !== undefined ? String(body.boardName).trim() : "";
  const putPostInput = body.post !== undefined ? String(body.post).trim() : "";
  const putDeptInput = body.department !== undefined ? String(body.department).trim() : "";
  const putSubjectInput = body.subject !== undefined ? String(body.subject).trim() : "";
  const putPaperInput = body.paper !== undefined ? String(body.paper).trim() : "";
  const putStageInput = body.stage !== undefined ? String(body.stage).trim() : "";
  const putLevelInput = body.level !== undefined ? String(body.level).trim() : "";
  const putPaperRoleInput = normalizePaperRole(String(body.paperRole ?? body.paper_role ?? ""));
  const putCheckNowMs = Date.now();
  let putTokenVerified = false;
  let putTokenVerifyJson = "";
  let putTokenCaptureMethod: OfficialCaptureMethod | undefined;
  if (putReviewToken && putVaultDoc) {
    const putTokCheck = await verifySyllabusReviewToken(c.env, putReviewToken, {
      uid: String(c.get("user")?.uid || ""),
      hasManageExamsPermission: hasManageExamsPermissionForUser(c.get("user")),
      nowMs: putCheckNowMs,
      storageRef: putRef,
      sha256: putVaultDoc.sha256,
      examId: id,
      examName: body.examName !== undefined ? String(body.examName).trim() : String(existing.exam_name || ""),
      boardName: putBoardInput,
      post: putPostInput,
      department: putDeptInput,
      subject: putSubjectInput,
      paper: putPaperInput,
      stage: putStageInput,
      level: putLevelInput,
      paperRole: putPaperRoleInput,
      officialYear: putYearInput,
      enforceScopeMatch: true,
    });
    if (!putTokCheck.ok) {
      return c.json(
        { success: false, code: putTokCheck.code, error: putTokCheck.reason },
        putTokCheck.code === "REVIEW_TOKEN_FORBIDDEN" ? 403 : 400
      );
    }
    if (putVaultDoc.revokedAt !== null) {
      return c.json(
        { success: false, code: "DOC_REVOKED", error: putVaultDoc.revokeReason || "Attached syllabus PDF has been revoked." },
        400
      );
    }
    const putScopeObj = buildOfficialAssociationScope({
      examId: id,
      examName: body.examName !== undefined ? String(body.examName).trim() : String(existing.exam_name || ""),
      boardName: putBoardInput,
      post: putPostInput,
      department: putDeptInput,
      subject: putSubjectInput,
      paper: putPaperInput,
      stage: putStageInput,
      level: putLevelInput,
      paperRole: putPaperRoleInput,
    });
    putTokenVerified = true;
    putTokenCaptureMethod = putTokCheck.payload.captureMethod === "webview_capture" ? "webview_capture" : "admin_upload";
    putTokenVerifyJson = buildPerLinkReviewVerifyJson({
      reviewedByUid: putTokCheck.payload.uid,
      reviewedAt: putTokCheck.payload.iat || putCheckNowMs,
      reviewOpId: putTokCheck.payload.opId,
      reviewedPdfSha256: putVaultDoc.sha256,
      boundExamId: id,
      boundScopeKey: computeCanonicalReviewScopeKey({ ...putScopeObj, officialYear: putYearInput }),
      boundStorageRef: putRef,
      sourceKind: putTokCheck.payload.sourceKind,
      sourceUrl: putTokCheck.payload.sourceUrl,
      reviewReason: putTokCheck.payload.reviewReason,
    });
  }
  const existingPutRef = extractSyllabusStorageRef(String(existing.syllabus_url || ""));
  const isReSavingExistingExamAttachment = Boolean(putRef && existingPutRef && putRef === existingPutRef);
  const putReviewAuth = putVaultDoc && !putTokenVerified
    ? await isReviewedUnverifiedForScope(db, putVaultDoc, isReSavingExistingExamAttachment
        ? {
            // Re-saving an exam's own already-attached manual PDF (e.g., renaming the exam):
            // bind strictly to exam_id + sha256 + storageRef + is_latest = 1 without rejecting
            // unrelated title edits or expired staging TTL / different admin UID.
            examId: id,
            storageRef: putRef,
          }
        : {
            examId: id,
            examName: body.examName !== undefined ? String(body.examName).trim() : String(existing.exam_name || ""),
            boardName: putBoardInput,
            post: putPostInput,
            department: putDeptInput,
            subject: putSubjectInput,
            paper: putPaperInput,
            stage: putStageInput,
            level: putLevelInput,
            paperRole: putPaperRoleInput,
            officialYear: putYearInput,
            uid: String(c.get("user")?.uid || ""),
            storageRef: putRef,
            nowMs: putCheckNowMs,
            enforceActorMatch: true,
            enforceExpiry: true,
          })
    : { authorized: putTokenVerified, linkVerifyJson: putTokenVerifyJson, captureMethod: putTokenCaptureMethod, requiresReviewToken: false };
  if (!putTokenVerified && !isReSavingExistingExamAttachment && putReviewAuth.authorized && putReviewAuth.requiresReviewToken && hasReviewSigningSecret(c.env)) {
    return c.json(
      { success: false, code: "REVIEW_TOKEN_REQUIRED", error: "A signed review token is required to attach this staged PDF." },
      400
    );
  }
  const putIsReviewedUnverified = putTokenVerified || putReviewAuth.authorized;
  if (putVaultDoc && !isAttachableSyllabusDocument(putVaultDoc) && !putIsReviewedUnverified) {
    return c.json(
      {
        success: false,
        code: putVaultDoc.revokedAt !== null ? "DOC_REVOKED" : "DOC_GATE_REJECTED",
        error: putVaultDoc.revokedAt !== null
          ? (putVaultDoc.revokeReason || "Attached syllabus PDF has been revoked.")
          : "Attached syllabus PDF has not passed official verification.",
      },
      400
    );
  }
  let putCompat: ReturnType<typeof checkScopedDocumentCompatibility> | null = null;
  if (putVaultDoc && putSyllabusIsValidVault && !putIsReviewedUnverified) {
    putCompat = checkScopedDocumentCompatibility(putVaultDoc, {
      examName: body.examName !== undefined ? String(body.examName).trim() : String(existing.exam_name || ""),
      boardName: putBoardInput,
      post: putPostInput,
      department: putDeptInput,
      subject: putSubjectInput,
      paper: putPaperInput,
      stage: putStageInput,
      level: putLevelInput,
      paperRole: putPaperRoleInput,
      officialYear: putYearInput,
      pageRange: putPageRangeInput,
    });
    if (!putCompat.compatible) {
      return c.json(
        {
          success: false,
          code: "SCOPED_VERIFICATION_MISMATCH",
          mismatchCode: putCompat.mismatchCode,
          error: putCompat.reason || "Attached PDF verification does not match this exam paper scope.",
        },
        400
      );
    }
  }
  const existingSyllabusRef = !shouldWriteSyllabusUrl ? extractSyllabusStorageRef(String(existing.syllabus_url || "")) : "";
  const existingVaultDoc =
    !putVaultDoc && !putSyllabusIsClear && existingSyllabusRef
      ? await lookupOfficialDocumentByStorageRef(db, existingSyllabusRef)
      : null;
  const effectivePutVaultDoc = putSyllabusIsClear ? null : (putVaultDoc || existingVaultDoc);
  // A metadata-only edit must not rewrite the identity of already attached
  // bytes. Use the persisted exam-scoped source when keeping the same document;
  // a shared vault row may have a different canonical source for another link.
  const boundSource = putVaultDoc?.sourceUrl || (existingVaultDoc
    ? String(existing.official_syllabus_url || existingVaultDoc.sourceUrl || "") : "");
  if (effectivePutVaultDoc) {
    if (!putIsReviewedUnverified && hasOfficialUrlUpdate && officialSyllabusUrl && boundSource && officialSyllabusUrl !== boundSource) {
      return c.json({ success: false, code: "OFFICIAL_SOURCE_MISMATCH",
        error: "officialSyllabusUrl conflicts with attached document source." }, 400);
    }
    if (hasPutHash && putHashCheck.value && putHashCheck.value !== effectivePutVaultDoc.sha256) {
      return c.json({ success: false, code: "SYLLABUS_HASH_MISMATCH",
        error: "syllabusHash conflicts with attached document bytes." }, 400);
    }
    if (hasPutSize && putSizeCheck.value > 0 && effectivePutVaultDoc.fileSizeBytes > 0 &&
        putSizeCheck.value !== effectivePutVaultDoc.fileSizeBytes) {
      return c.json({ success: false, code: "SYLLABUS_SIZE_MISMATCH",
        error: "syllabusSizeBytes conflicts with attached document bytes." }, 400);
    }
  }
  const effectivePutCompat =
    putCompat ||
    (effectivePutVaultDoc
      ? checkScopedDocumentCompatibility(effectivePutVaultDoc, {
          examName: body.examName !== undefined ? String(body.examName).trim() : String(existing.exam_name || ""),
          boardName: putBoardInput || effectivePutVaultDoc.boardName,
          post: putPostInput,
          department: putDeptInput || effectivePutVaultDoc.department,
          subject: putSubjectInput || effectivePutVaultDoc.subject,
          paper: putPaperInput || effectivePutVaultDoc.paper,
          stage: putStageInput || effectivePutVaultDoc.stageKey,
          level: putLevelInput,
          paperRole: putPaperRoleInput || effectivePutVaultDoc.paperRole,
          officialYear: putYearInput ?? effectivePutVaultDoc.officialYear,
          pageRange: putPageRangeInput || effectivePutVaultDoc.syllabusPageRange,
        })
      : null);
  const explicitScopeUpdate = ["examName", "boardName", "post", "department", "subject", "paper",
    "stage", "level", "paperRole", "officialYear", "syllabusPageRange", "syllabus_page_range"].some(key => body[key] !== undefined);
  if (existingVaultDoc && isApprovedOfficialDocument(existingVaultDoc) && explicitScopeUpdate &&
      effectivePutCompat && !effectivePutCompat.compatible) {
    return c.json({ success: false, code: "SCOPED_VERIFICATION_MISMATCH",
      mismatchCode: effectivePutCompat.mismatchCode,
      error: effectivePutCompat.reason || "Attached PDF verification does not match this exam paper scope." }, 400);
  }
  // Preserve compare-and-swap even for legacy clients that omit the explicit
  // guard on a metadata change or a replacement of the current attachment.
  if (expectedSyllabusUrl === null && (explicitClearFlag || hasSyllabusUrlUpdate || (existingVaultDoc &&
      (hasOfficialUrlUpdate || hasPutHash || hasPutSize || explicitScopeUpdate || hasMarkingRulesUpdate)))) {
    expectedSyllabusUrl = String(existing.syllabus_url || "").trim();
  }
  const putServerVerified = putIsReviewedUnverified ? false : computeServerOfficialVerified(effectivePutVaultDoc, effectivePutCompat);
  const shouldUpdateMarkingRulesForVerification =
    hasMarkingRulesUpdate ||
    putSyllabusIsClear ||
    Boolean(putVaultDoc) ||
    putClientSentOfficialVerified ||
    Boolean(effectivePutVaultDoc && putServerVerified !== Boolean(parseJsonObjectSafe(existing.marking_rules_json).officialVerified));
  if (shouldUpdateMarkingRulesForVerification) {
    const basePutRules =
      putMarkingRulesObj ||
      resolveCanonicalMarkingRules(parseJsonObjectSafe(existing.marking_rules_json), {
        questionCount,
        negativeMarkingText: negText,
        negativeMarkingValue: negValue,
      });
    basePutRules.officialVerified = putServerVerified;
    putMarkingRulesObj = basePutRules;
    markingRulesJson = JSON.stringify(basePutRules);
  }
  const putOfficialSyllabusMeta = effectivePutVaultDoc
    ? buildOfficialSyllabusMeta(effectivePutVaultDoc, {
        boardName: putBoardInput || effectivePutVaultDoc.boardName,
        department: putDeptInput || effectivePutVaultDoc.department,
        subject: putSubjectInput || effectivePutVaultDoc.subject,
        paper: putPaperInput || effectivePutVaultDoc.paper,
        paperRole: putPaperRoleInput || effectivePutVaultDoc.paperRole,
        stage: putStageInput || effectivePutVaultDoc.stageKey,
        level: putLevelInput,
        sectionLabel: putSectionLabelInput || effectivePutVaultDoc.sectionLabel,
        officialYear: putYearInput ?? effectivePutVaultDoc.officialYear,
        syllabusPageRange: putPageRangeInput || effectivePutVaultDoc.syllabusPageRange,
        sourceUrl: boundSource,
        fileName: putVaultDoc ? String(body.syllabusFileName || putVaultDoc.fileName || "") : String(existing.syllabus_file_name || ""),
        ...(putIsReviewedUnverified ? { captureMethod: putReviewAuth.captureMethod || "admin_upload", verificationStatus: "admin_uploaded" } : {}),
        compat: effectivePutCompat,
      })
    : null;
  const putNowMs = Math.max(Date.now(), Number(existing.syllabus_uploaded_at || 0) + 1);
  const syllabusUrl = putSyllabusIsClear
    ? ""
    : putSyllabusIsValidVault
      ? `/api/exams/${encodeURIComponent(id)}/syllabus?k=${encodeURIComponent(putRef)}&v=${putNowMs}`
      : (existing.syllabus_url || "");
  const syllabusFileName = putSyllabusIsClear
    ? ""
    : putVaultDoc
      ? (body.syllabusFileName !== undefined && String(body.syllabusFileName).trim()
          ? String(body.syllabusFileName).trim()
          : (putVaultDoc.fileName || "syllabus.pdf"))
      : (body.syllabusFileName !== undefined
          ? String(body.syllabusFileName).trim()
          : (existing.syllabus_file_name || ""));
  const nextSyllabusSizeBytes = putSyllabusIsClear
    ? 0
    : effectivePutVaultDoc && effectivePutVaultDoc.fileSizeBytes > 0
      ? effectivePutVaultDoc.fileSizeBytes
      : putSizeCheck.value;
  const nextSyllabusUploadedAt = putSyllabusIsClear ? 0 : (putSyllabusIsValidVault ? putNowMs : Number(existing.syllabus_uploaded_at || 0));
  const nextPutSyllabusHash = putSyllabusIsClear
    ? (syllabusContentUpdated ? await computeStoredSyllabusHash(syllabusText, syllabusOutline) : "")
    : effectivePutVaultDoc?.sha256
      ? effectivePutVaultDoc.sha256
      : (hasPutHash && putHashCheck.value ? putHashCheck.value : syllabusHash);
  const nextPutOfficialUrl = putSyllabusIsClear
    ? ""
    : effectivePutVaultDoc
      ? boundSource
      : (hasOfficialUrlUpdate ? officialSyllabusUrl : String(existing.official_syllabus_url || ""));
  const hasPromptUpdate = body.generationPrompt !== undefined || body.aiPrompt !== undefined;
  let generationPrompt = String(existing.generation_prompt || "");
  let aiPrompt = String(existing.ai_prompt ?? existing.generation_prompt ?? "");
  if (hasPromptUpdate) {
    if ((body.aiPrompt !== undefined && typeof body.aiPrompt !== "string") ||
        (body.generationPrompt !== undefined && typeof body.generationPrompt !== "string")) {
      return c.json({ success: false, error: "AI prompt must be a string" }, 400);
    }
    const updatedPrompt = String(body.aiPrompt !== undefined ? body.aiPrompt : body.generationPrompt).trim();
    if (updatedPrompt.length > 4000) {
      return c.json({ success: false, error: "AI prompt cannot exceed 4000 characters" }, 400);
    }
    generationPrompt = updatedPrompt;
    aiPrompt = updatedPrompt;
  }
  let aiLanguage = normalizeAiLanguage(existing.ai_language);
  if (body.aiLanguage !== undefined && body.aiLanguage !== null) {
    if (typeof body.aiLanguage !== "string" || !VALID_AI_LANGUAGES.has(body.aiLanguage.trim().toLowerCase())) {
      return c.json({ success: false, error: "aiLanguage must be 'english', 'hindi', or 'bilingual'" }, 400);
    }
    aiLanguage = body.aiLanguage.trim().toLowerCase();
  }
  let aiDifficulty = normalizeAiDifficulty(existing.ai_difficulty);
  const hasDifficultyUpdate = body.aiDifficulty !== undefined || body.difficultyMode !== undefined;
  const rawPutDiff = body.aiDifficulty !== undefined ? body.aiDifficulty : body.difficultyMode;
  if (rawPutDiff !== undefined && rawPutDiff !== null) {
    if (typeof rawPutDiff !== "string" || !VALID_AI_DIFFICULTIES.has(rawPutDiff.trim().toLowerCase())) {
      return c.json({ success: false, error: "aiDifficulty must be 'easy', 'medium', 'hard', 'extra_hard', 'mixed', 'random', or 'adaptive'" }, 400);
    }
    aiDifficulty = rawPutDiff.trim().toLowerCase();
  }
  const hasCustomPromptNotesUpdate = body.customPromptNotes !== undefined || body.custom_prompt_notes !== undefined;
  let customPromptNotes = String(existing.custom_prompt_notes || "");
  if (hasCustomPromptNotesUpdate) {
    const rawNotes = body.customPromptNotes !== undefined ? body.customPromptNotes : body.custom_prompt_notes;
    customPromptNotes = String(rawNotes ?? "").trim();
    if (customPromptNotes.length > 4000) {
      return c.json({ success: false, error: "customPromptNotes cannot exceed 4000 characters" }, 400);
    }
  }
  const hasTopicAutoGenUpdate = body.topicAutoGenEnabled !== undefined || body.topic_auto_gen_enabled !== undefined;
  const topicAutoGenEnabled = hasTopicAutoGenUpdate
    ? ((body.topicAutoGenEnabled ?? body.topic_auto_gen_enabled) ? 1 : 0)
    : Number(existing.topic_auto_gen_enabled || 0);
  const rawTopicQs = body.topicQuestionsPerTest ?? body.topic_questions_per_test;
  const hasTopicQsUpdate = rawTopicQs !== undefined && rawTopicQs !== null && rawTopicQs !== "";
  let topicQuestionsPerTest = Math.max(5, Math.min(50, Number(existing.topic_questions_per_test ?? 20) || 20));
  if (hasTopicQsUpdate) {
    const n = Number(rawTopicQs);
    if (!Number.isInteger(n) || n < 5 || n > 50) {
      return c.json({ success: false, error: "topicQuestionsPerTest must be an integer between 5 and 50" }, 400);
    }
    topicQuestionsPerTest = n;
  }
  const rawTopicSets = body.topicTargetSetsPerTopic ?? body.topic_target_sets_per_topic;
  const hasTopicSetsUpdate = rawTopicSets !== undefined && rawTopicSets !== null && rawTopicSets !== "";
  let topicTargetSetsPerTopic = Math.max(1, Math.min(10, Number(existing.topic_target_sets_per_topic ?? 3) || 3));
  if (hasTopicSetsUpdate) {
    const n = Number(rawTopicSets);
    if (!Number.isInteger(n) || n < 1 || n > 10) {
      return c.json({ success: false, error: "topicTargetSetsPerTopic must be an integer between 1 and 10" }, 400);
    }
    topicTargetSetsPerTopic = n;
  }
  const rawTopicDaily = body.topicDailyCount ?? body.topic_daily_count;
  const hasTopicDailyUpdate = rawTopicDaily !== undefined && rawTopicDaily !== null && rawTopicDaily !== "";
  let topicDailyCount = Math.max(1, Math.min(5, Number(existing.topic_daily_count ?? 1) || 1));
  if (hasTopicDailyUpdate) {
    const n = Number(rawTopicDaily);
    if (!Number.isInteger(n) || n < 1 || n > 5) {
      return c.json({ success: false, error: "topicDailyCount must be an integer between 1 and 5" }, 400);
    }
    topicDailyCount = n;
  }
  const category = body.category !== undefined ? String(body.category).trim() : existing.category;
  const parentExamId = body.parentExamId !== undefined ? String(body.parentExamId).trim() : (existing.parent_exam_id || "");

  let publishMode = existing.publish_mode || "inherit";
  if (body.publishMode !== undefined && body.publishMode !== null) {
    const mode = String(body.publishMode).trim().toLowerCase();
    if (mode !== "inherit" && mode !== "live" && mode !== "paused" && mode !== "draft" && mode !== "archived") {
      return c.json({ success: false, error: "publishMode must be 'inherit', 'live', 'paused', 'draft', or 'archived'" }, 400);
    }
    publishMode = mode;
  }

  if (parentExamId) {
    if (parentExamId === id) {
      return c.json({ success: false, error: "An exam cannot be its own parent" }, 400);
    }
    const parent = await db.prepare("SELECT id, parent_exam_id FROM exams WHERE id = ?").bind(parentExamId).first<ExamRow>();
    if (!parent) {
      return c.json({ success: false, error: "Parent exam not found" }, 400);
    }
    if (parent.parent_exam_id && parent.parent_exam_id.trim() !== "") {
      return c.json({ success: false, error: "Parent exam cannot be a sub-exam (only one level of nesting allowed)" }, 400);
    }
    const hasChildren = await db.prepare("SELECT 1 FROM exams WHERE parent_exam_id = ? LIMIT 1").bind(id).first();
    if (hasChildren) {
      return c.json({ success: false, error: "This exam has sub-exams and cannot become a sub-exam" }, 400);
    }
  }

  const nameChanged = examName.toLowerCase() !== existing.exam_name.toLowerCase();
  const parentChanged = parentExamId !== (existing.parent_exam_id || "");
  if (nameChanged || parentChanged) {
    const duplicate = await db
      .prepare("SELECT 1 FROM exams WHERE LOWER(exam_name) = LOWER(?) AND COALESCE(parent_exam_id, '') = ? AND id != ?")
      .bind(examName, parentExamId, id)
      .first();
    if (duplicate) {
      return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
    }
  }

  // Omitted columns retain their WRITE-time values rather than an earlier snapshot.
  const examCols = await getTableColumns(db, "exams");
  const assignments: string[] = [];
  const values: (string | number)[] = [];
  const add = (column: string, value: string | number, provided: boolean) => {
    if (provided) { assignments.push(`${column} = ?`); values.push(value); }
  };
  add("exam_name", examName, body.examName !== undefined);
  add("time_limit_minutes", minutes, body.timeLimitMinutes != null);
  add("category", category, body.category !== undefined);
  add("test_number", testNumber, body.testNumber !== undefined);
  add("question_count", questionCount, body.questionCount !== undefined);
  add("auto_generation_enabled", autoGenEnabled, body.autoGenEnabled !== undefined || body.autoGenerationEnabled !== undefined);
  const autoGenReenabled = (body.autoGenEnabled !== undefined || body.autoGenerationEnabled !== undefined) && autoGenEnabled === 1;
  add("consecutive_gen_failures", 0, autoGenReenabled && examCols.has("consecutive_gen_failures"));
  add("next_retry_after", 0, autoGenReenabled && examCols.has("next_retry_after"));
  add("topic_auto_gen_enabled", topicAutoGenEnabled, hasTopicAutoGenUpdate && examCols.has("topic_auto_gen_enabled"));
  const topicAutoReenabled = hasTopicAutoGenUpdate && topicAutoGenEnabled === 1;
  add("topic_consecutive_gen_failures", 0, topicAutoReenabled && examCols.has("topic_consecutive_gen_failures"));
  add("topic_next_retry_after", 0, topicAutoReenabled && examCols.has("topic_next_retry_after"));
  add("topic_questions_per_test", topicQuestionsPerTest, hasTopicQsUpdate && examCols.has("topic_questions_per_test"));
  add("topic_target_sets_per_topic", topicTargetSetsPerTopic, hasTopicSetsUpdate && examCols.has("topic_target_sets_per_topic"));
  add("topic_daily_count", topicDailyCount, hasTopicDailyUpdate && examCols.has("topic_daily_count"));
  add("auto_gen_time", autoGenTime, body.autoGenTime !== undefined);
  add("auto_gen_count", autoGenCount, parsedAutoGenCount.provided);
  add("easy_every_n_tests", easyEveryNTests, parsedEasyCycle.provided && examCols.has("easy_every_n_tests"));
  add("syllabus_outline", syllabusOutline, hasSyllabusOutlineUpdate && examCols.has("syllabus_outline"));
  add("syllabus", syllabusText, hasSyllabusTextUpdate && examCols.has("syllabus"));
  add("official_syllabus_url", nextPutOfficialUrl, (hasOfficialUrlUpdate || putSyllabusIsClear || Boolean(putVaultDoc)) && examCols.has("official_syllabus_url"));
  add(
    "syllabus_hash",
    nextPutSyllabusHash,
    ((syllabusContentUpdated && !hasExistingPdfAttachment) || officialUrlChanged || putSyllabusIsClear || Boolean(putVaultDoc) || hasPutHash) && examCols.has("syllabus_hash")
  );
  add("syllabus_checked_at", syllabusCheckedAt, officialUrlChanged && examCols.has("syllabus_checked_at"));
  add("syllabus_url", syllabusUrl, shouldWriteSyllabusUrl);
  add("syllabus_file_name", syllabusFileName, ((body.syllabusFileName !== undefined && !(hasSyllabusUrlUpdate && incomingPutSyllabusUrl === "" && !putSyllabusIsClear)) || putSyllabusIsClear || Boolean(putVaultDoc)) && examCols.has("syllabus_file_name"));
  add("syllabus_size_bytes", nextSyllabusSizeBytes, (shouldWriteSyllabusUrl || (hasPutSize && !(hasSyllabusUrlUpdate && incomingPutSyllabusUrl === "" && !putSyllabusIsClear))) && examCols.has("syllabus_size_bytes"));
  add("syllabus_uploaded_at", nextSyllabusUploadedAt, shouldWriteSyllabusUrl && examCols.has("syllabus_uploaded_at"));
  add("generation_prompt", generationPrompt, hasPromptUpdate);
  add("ai_prompt", aiPrompt, hasPromptUpdate && examCols.has("ai_prompt"));
  add("custom_prompt_notes", customPromptNotes, hasCustomPromptNotesUpdate && examCols.has("custom_prompt_notes"));
  add("ai_language", aiLanguage, body.aiLanguage != null && examCols.has("ai_language"));
  add("ai_difficulty", aiDifficulty, hasDifficultyUpdate && rawPutDiff != null && examCols.has("ai_difficulty"));
  add("negative_marking_text", negText, body.negativeMarkingText != null || hasMarkingRulesUpdate);
  add("negative_marking_value", negValue, body.negativeMarkingText != null || hasMarkingRulesUpdate);
  add("marking_rules_json", markingRulesJson, (shouldUpdateMarkingRulesForVerification || body.negativeMarkingText !== undefined || body.questionCount !== undefined) && examCols.has("marking_rules_json"));
  add("sections_json", sectionsJson, (hasSectionsUpdate || body.questionCount !== undefined) && examCols.has("sections_json"));
  add("parent_exam_id", parentExamId, body.parentExamId !== undefined);
  add("publish_mode", publishMode, body.publishMode != null);
  add("cutoffs_json", cutoffsJson, body.cutoffs !== undefined);
  add("official_cutoffs_json", officialCutoffsJson, hasOfficialCutoffsUpdate && examCols.has("official_cutoffs_json"));
  add("official_cutoff_year", officialCutoffYear, hasOfficialYearUpdate && examCols.has("official_cutoff_year"));
  add("cutoff_mode", cutoffMode, hasCutoffModeUpdate && examCols.has("cutoff_mode"));
  add("auto_cutoff_min_sample", autoCutoffMinSample, hasMinSampleUpdate && examCols.has("auto_cutoff_min_sample"));
  add("access_rule", accessRule, hasAccessRuleUpdate && examCols.has("access_rule"));
  add("free_mock_limit", freeMockLimit, hasFreeLimitUpdate && examCols.has("free_mock_limit"));
  add("target_exam_date", targetExamDate, hasTargetDateUpdate && examCols.has("target_exam_date"));
  add("enable_full_tests", enableFullTests, hasFullToggle && examCols.has("enable_full_tests"));
  add("enable_topic_tests", enableTopicTests, hasTopicToggle && examCols.has("enable_topic_tests"));
  add("enable_pyq_tests", enablePyqTests, hasPyqToggle && examCols.has("enable_pyq_tests"));
  add("enable_leaderboard", enableLeaderboard, hasLbToggle && examCols.has("enable_leaderboard"));
  add("image_url", nextAvatarUrlCheck.value, hasAvatarUrlUpdate);
  add("avatar_url", nextAvatarUrlCheck.value, hasAvatarUrlUpdate && examCols.has("avatar_url"));
  add("avatar_emoji", nextAvatarEmoji, hasAvatarEmojiUpdate && examCols.has("avatar_emoji"));
  add("avatar_color", nextAvatarColor, hasAvatarColorUpdate && examCols.has("avatar_color"));
  const hasThemeUpdate = body.leaderboardTheme !== undefined || body.leaderboard_theme !== undefined;
  let leaderboardThemeJson = existing.leaderboard_theme || "";
  if (hasThemeUpdate) {
    const rawTheme = body.leaderboardTheme !== undefined ? body.leaderboardTheme : body.leaderboard_theme;
    leaderboardThemeJson = serializeLeaderboardTheme(normalizeLeaderboardTheme(rawTheme));
  }
  add("leaderboard_theme", leaderboardThemeJson, hasThemeUpdate);
  if (!assignments.length) return c.json({ success: false, error: "No editable exam fields provided" }, 400);
  const destination = examDestinationGuard(body.examName !== undefined ? examName : undefined,
    body.parentExamId !== undefined ? parentExamId : undefined);
  const expectedSyllabusClause = expectedSyllabusUrl !== null ? " AND COALESCE(syllabus_url, '') = ?" : "";
  const expectedSyllabusBind = expectedSyllabusUrl !== null ? [expectedSyllabusUrl] : [];
  const verifiedDocumentGuard = putVaultDoc
    ? (putIsReviewedUnverified
        ? (putReviewAuth.linkId
            ? " AND EXISTS (SELECT 1 FROM official_documents WHERE id = ? AND sha256 = ? AND storage_ref = ? AND updated_at = ? AND revoked_at IS NULL) AND EXISTS (SELECT 1 FROM official_document_links WHERE id = ? AND document_id = ? AND verification_status = 'admin_uploaded' AND (exam_id = ? OR exam_id = ''))"
            : " AND EXISTS (SELECT 1 FROM official_documents WHERE id = ? AND sha256 = ? AND storage_ref = ? AND updated_at = ? AND revoked_at IS NULL)")
        : " AND EXISTS (SELECT 1 FROM official_documents WHERE id = ? AND sha256 = ? AND storage_ref = ? AND updated_at = ? AND revoked_at IS NULL AND approved_at > 0 AND doc_type IN ('syllabus','notification_with_syllabus'))")
    : "";
  const verifiedDocumentBinds = putVaultDoc
    ? (putIsReviewedUnverified && putReviewAuth.linkId
        ? [putVaultDoc.id, putVaultDoc.sha256, putVaultDoc.storageRef, putVaultDoc.updatedAt, putReviewAuth.linkId, putVaultDoc.id, id]
        : [putVaultDoc.id, putVaultDoc.sha256, putVaultDoc.storageRef, putVaultDoc.updatedAt])
    : [];
  const updateStmt = db
    .prepare(`UPDATE exams SET ${assignments.join(", ")} WHERE id = ? AND ${destination.sql}${expectedSyllabusClause}${verifiedDocumentGuard}`)
    .bind(...values, id, ...destination.bindings, ...expectedSyllabusBind, ...verifiedDocumentBinds);
  const user = c.get("user");
  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_EDITED",
    description: `Updated exam '${examName}' (${id})`,
    targetType: "exam", targetId: id,
    metadata: {
      ...(body.examName !== undefined ? { examName } : {}),
      ...(body.category !== undefined ? { category } : {}),
      ...(body.timeLimitMinutes != null ? { minutes } : {}),
      ...(body.publishMode != null ? { publishMode } : {}),
      updatedFields: assignments.map(x => x.split(" ")[0]),
    },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const attachmentStmts: D1PreparedStatement[] = [];
  if (putSyllabusIsClear) {
    attachmentStmts.push(...await buildClearExamAttachmentStatements(db, id, auditId, putNowMs));
  } else if (putSyllabusIsValidVault && putVaultDoc) {
    attachmentStmts.push(...await buildReplaceExamAttachmentStatements(db, id, auditId, putNowMs,
      String(existing.syllabus_url || ""), putVaultDoc, {
        examId: id, examName, boardName: putBoardInput || putVaultDoc.boardName,
        post: putPostInput, department: putDeptInput || putVaultDoc.department,
        subject: putSubjectInput || putVaultDoc.subject, paper: putPaperInput || putVaultDoc.paper,
        paperRole: putPaperRoleInput || putVaultDoc.paperRole, stage: putStageInput || putVaultDoc.stageKey,
        level: putLevelInput, officialYear: putYearInput ?? putVaultDoc.officialYear,
        pageRange: putPageRangeInput || putVaultDoc.syllabusPageRange,
        sectionLabel: putSectionLabelInput || putVaultDoc.sectionLabel,
        sourceUrl: nextPutOfficialUrl, fileName: syllabusFileName,
        reviewVerifyJson: putReviewAuth.linkVerifyJson || undefined,
        ...(putIsReviewedUnverified ? { captureMethod: putReviewAuth.captureMethod || "admin_upload", forceAdminUploaded: true } : {}),
      }));
  }
  const results = await db.batch([updateStmt, auditStmt,
    ...(body.examName !== undefined ? examNameCascades(db, id, examName, auditId) : []), ...attachmentStmts]);
  if (results[0]?.meta?.changes === 0) {
    const currentRow = await db
      .prepare("SELECT syllabus_url FROM exams WHERE id = ?")
      .bind(id)
      .first<{ syllabus_url?: string }>();
    if (!currentRow) return c.json({ success: false, error: "Exam not found" }, 404);
    if (expectedSyllabusUrl !== null && String(currentRow.syllabus_url || "").trim() !== expectedSyllabusUrl) {
      return c.json(
        {
          success: false,
          code: "STALE_ATTACHMENT",
          error: "Exam syllabus attachment changed concurrently. Refresh and retry.",
        },
        409
      );
    }
    return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
  }
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) throw new Error("Exam update confirmation unavailable");
  // Catalog is a derived index; lookup revalidates the authoritative document
  // flags. A failed index refresh cannot rollback or misreport a committed edit.
  if (putVaultDoc) {
    try { await syncCatalogEligibilityForDocument(db, putVaultDoc.id, putNowMs); }
    catch (err) { console.warn("Catalog eligibility sync failed after attachment commit", { examId: id }); }
  }
  const schemeOrScopeChanged =
    putSyllabusIsClear ||
    shouldWriteSyllabusUrl ||
    hasMarkingRulesUpdate ||
    hasSectionsUpdate ||
    body.questionCount !== undefined ||
    body.timeLimitMinutes !== undefined ||
    body.negativeMarkingText !== undefined ||
    body.syllabus !== undefined ||
    body.syllabusOutline !== undefined;
  if (schemeOrScopeChanged) {
    await invalidateBlueprintsForExam(
      db,
      id,
      putSyllabusIsClear ? "Exam syllabus cleared." : "Exam syllabus or official scheme updated."
    ).catch(() => {});
  }
  const perExamTestsKey = `/api/generated-tests?examId=${encodeURIComponent(id)}`;
  await purgeEdgeCache(
    c,
    hasThemeUpdate
      ? ["/api/exams", "/api/generated-tests", perExamTestsKey, "/api/leaderboard"]
      : ["/api/exams", "/api/generated-tests", perExamTestsKey]
  );
  return c.json({
    success: true,
    data: {
      officialSyllabusUrl: nextPutOfficialUrl,
      syllabusUrl,
      syllabusFileName,
      syllabusSizeBytes: nextSyllabusSizeBytes,
      syllabusUploadedAt: nextSyllabusUploadedAt,
      syllabusHash: nextPutSyllabusHash,
      syllabusCheckedAt,
      ...(putMarkingRulesObj ? { markingRules: putMarkingRulesObj } : {}),
      ...(putOfficialSyllabusMeta ? { officialSyllabusMeta: putOfficialSyllabusMeta } : {}),
    },
  });
});

// PUT /api/exams/:id/leaderboard-theme - Update or reset per-exam (or multi-selected exams) leaderboard theme override (Admin)
examRoutes.put("/:id/leaderboard-theme", requirePermission("manage_exams"), async (c) => {
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "Provide leaderboard theme settings" }, 400);
  }
  const db = c.env.DB;
  const existing = await db.prepare("SELECT id, exam_name FROM exams WHERE id = ?").bind(id).first<{ id: string; exam_name: string }>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  let targetIds: string[] = [id];
  if (body.examIds !== undefined) {
    if (!Array.isArray(body.examIds)) {
      return c.json({ success: false, error: "examIds must be an array of exam IDs" }, 400);
    }
    const dedup = new Set<string>();
    dedup.add(id);
    for (const rawId of body.examIds) {
      if (typeof rawId === "string" && rawId.trim().length > 0 && rawId.trim().length <= 128) {
        dedup.add(rawId.trim());
        if (dedup.size >= 200) break;
      }
    }
    targetIds = Array.from(dedup);
  }

  const resetToGlobal = body.resetToGlobal === true;
  const savedTheme = resetToGlobal
    ? normalizeLeaderboardTheme({})
    : normalizeLeaderboardTheme(body.leaderboardTheme ?? body.leaderboard_theme ?? body);
  const serialized = resetToGlobal ? "" : serializeLeaderboardTheme(savedTheme);

  const placeholders = targetIds.map(() => "?").join(", ");
  const updateStmt = db
    .prepare(`UPDATE exams SET leaderboard_theme = ? WHERE id IN (${placeholders})`)
    .bind(serialized, ...targetIds);
  const user = c.get("user");
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_LEADERBOARD_THEME_UPDATED",
    description: resetToGlobal
      ? `Reset leaderboard theme to global default for '${existing.exam_name}'`
      : targetIds.length > 1
        ? `Updated leaderboard theme override for ${targetIds.length} selected exams`
        : `Updated leaderboard theme override for '${existing.exam_name}'`,
    targetType: "exam",
    targetId: id,
    metadata: { resetToGlobal, leaderboardTheme: savedTheme, examIds: targetIds },
  });
  await runBatch(db, [updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams", "/api/leaderboard"]);
  return c.json({
    success: true,
    data: {
      examId: id,
      examIds: targetIds,
      appliedCount: targetIds.length,
      leaderboardTheme: savedTheme,
      isOverride: hasCustomLeaderboardTheme(savedTheme),
    },
  });
});

// PUT /api/exams/:id/image - Update image URL or base64 (Admin)
examRoutes.put("/:id/image", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => ({}));
  const imageUrl = String(body.imageUrl || "").trim();
  const db = c.env.DB;

  const updateStmt = db.prepare("UPDATE exams SET image_url = ? WHERE id = ?").bind(imageUrl, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_IMAGE_UPDATED",
    description: `Updated image for exam '${id}'`,
    targetType: "exam",
    targetId: id,
  });

  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({ success: true });
});

// PUT /api/exams/:id/rename - Rename exam with cascading updates (Admin)
examRoutes.put("/:id/rename", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => ({}));
  // Canonical newName plus compatibility for already-installed Android clients.
  const rawName = body && !Array.isArray(body) && typeof body === "object"
    ? (body.newName !== undefined ? body.newName : body.examName) : undefined;
  if (typeof rawName !== "string" || !rawName.trim()) {
    return c.json({ success: false, error: "Provide a nonempty new exam name" }, 400);
  }
  const newName = rawName.trim();
  const db = c.env.DB;

  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_RENAMED",
    description: `Renamed exam '${id}' to '${newName}'`,
    targetType: "exam",
    targetId: id,
    metadata: { newName },
    // Immediately follows the target UPDATE in this atomic batch.
    condition: { sql: "changes() = 1", bindings: [] },
  });

  const destination = examDestinationGuard(newName);
  const results = await db.batch([
    db.prepare(`UPDATE exams SET exam_name = ? WHERE id = ? AND ${destination.sql}`)
      .bind(newName, id, ...destination.bindings),
    auditStmt,
    ...examNameCascades(db, id, newName, auditId),
  ]);
  if (results[0]?.meta?.changes === 0) {
    const exists = await db.prepare("SELECT 1 FROM exams WHERE id = ?").bind(id).first();
    if (!exists) return c.json({ success: false, error: "Exam not found" }, 404);
    return c.json({ success: false, error: "An exam with this name already exists here" }, 409);
  }
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    throw new Error("Exam rename confirmation unavailable");
  }
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);

  return c.json({ success: true });
});

// DELETE /api/exams/:id - Delete exam and associated test data (Admin)
examRoutes.get("/:id/deletion-info", requirePermission("manage_exams"), async (c) => {
  const id = c.req.param("id") || "";
  if (!await c.env.DB.prepare("SELECT id FROM exams WHERE id = ?").bind(id).first()) return c.json({ success: false, error: "Record not found" }, 404);
  return c.json({ success: true, data: await deletionInfo(c.env.DB, id, 'exam') });
});

examRoutes.post('/:id/unpublish-tests', requirePermission("manage_exams"), async (c) => {
  const db = c.env.DB;
  const id = c.req.param('id') || '';
  if (!id || !await db.prepare('SELECT id FROM exams WHERE id = ?').bind(id).first()) {
    return c.json({ success: false, error: 'Exam not found' }, 404);
  }
  // Keep the existing active-session and saved-attempt data unchanged.
  const pause = db.prepare("UPDATE generated_tests SET status = 'paused' WHERE exam_id = ? AND EXISTS (SELECT 1 FROM exams WHERE id = ?)").bind(id, id);
  const disable = db.prepare('UPDATE exams SET auto_generation_enabled = 0 WHERE id = ?').bind(id);
  const { stmt: audit } = prepareAdminAuditLog(db, c.get('user'), {
    actionType: 'EXAM_TESTS_UNPUBLISHED',
    description: `Unpublished tests and disabled auto generation for exam '${id}'`,
    targetType: 'exam',
    targetId: id,
    condition: { sql: 'changes() = 1', bindings: [] },
  });
  const results = await runBatch(db, [pause, disable, audit]);
  if (results[1]?.meta?.changes !== 1 || results[2]?.meta?.changes !== 1) {
    return c.json({ success: false, error: 'Exam changed during unpublication; reload and retry' }, 409);
  }
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  return c.json({ success: true, message: 'Tests unpublished and automatic generation disabled. History and ongoing sessions preserved.' });
});

examRoutes.post("/:id/archive", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT id, exam_name, publish_mode FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const previousPublishMode = String(existing.publish_mode || "inherit");
  const updateStmt = db.prepare("UPDATE exams SET publish_mode = 'archived' WHERE id = ?").bind(id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_ARCHIVED",
    description: `Archived exam '${existing.exam_name}' (${id})`,
    targetType: "exam",
    targetId: id,
    metadata: { previousPublishMode },
    condition: { sql: "EXISTS (SELECT 1 FROM exams WHERE id = ?)", bindings: [id] },
  });
  await runBatch(db, [updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  return c.json({ success: true, data: { id, publishMode: "archived", previousPublishMode } });
});

examRoutes.post("/:id/soft-delete", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const examCols = await getTableColumns(db, "exams");
  if (!examCols.has("deleted_at")) {
    return c.json({ success: false, error: "Soft-delete requires migration 0058" }, 503);
  }
  const existing = await db.prepare("SELECT id, exam_name, parent_exam_id, COALESCE(deleted_at, 0) AS deleted_at FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const nowMs = Date.now();
  const softStmt = db
    .prepare("UPDATE exams SET deleted_at = ? WHERE (id = ? OR parent_exam_id = ?) AND COALESCE(deleted_at, 0) = 0")
    .bind(nowMs, id, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_SOFT_DELETED",
    description: `Soft-deleted exam '${existing.exam_name}' (${id})`,
    targetType: "exam",
    targetId: id,
    metadata: { deletedAt: nowMs },
    condition: { sql: "EXISTS (SELECT 1 FROM exams WHERE id = ?)", bindings: [id] },
  });
  await runBatch(db, [softStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  return c.json({ success: true, data: { id, deletedAt: nowMs } });
});

examRoutes.post("/:id/restore", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const body = (await c.req.json().catch(() => ({}))) as Record<string, unknown>;
  const examCols = await getTableColumns(db, "exams");
  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  let nextMode: string | null = null;
  if (body.publishMode !== undefined && body.publishMode !== null) {
    const candidate = String(body.publishMode).trim().toLowerCase();
    if (["inherit", "live", "paused", "draft"].includes(candidate)) {
      nextMode = candidate;
    }
  } else if (String(existing.publish_mode || "").toLowerCase() === "archived" && Number(existing.deleted_at || 0) === 0) {
    nextMode = "draft";
  }

  const stmts: D1PreparedStatement[] = [];
  if (examCols.has("deleted_at")) {
    const prevDeletedAt = Number(existing.deleted_at || 0);
    if (prevDeletedAt > 0) {
      stmts.push(
        db
          .prepare("UPDATE exams SET deleted_at = 0 WHERE id = ? OR (parent_exam_id = ? AND deleted_at = ?)")
          .bind(id, id, prevDeletedAt)
      );
    } else if (nextMode === null) {
      stmts.push(db.prepare("UPDATE exams SET deleted_at = 0 WHERE id = ?").bind(id));
    }
  }
  if (nextMode !== null) {
    stmts.push(db.prepare("UPDATE exams SET publish_mode = ? WHERE id = ?").bind(nextMode, id));
  }
  if (stmts.length === 0) {
    return c.json({ success: true, data: { id, deletedAt: 0, publishMode: existing.publish_mode || "inherit" } });
  }
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_RESTORED",
    description: `Restored exam '${existing.exam_name}' (${id})`,
    targetType: "exam",
    targetId: id,
    metadata: { nextPublishMode: nextMode ?? existing.publish_mode ?? "inherit" },
    condition: { sql: "EXISTS (SELECT 1 FROM exams WHERE id = ?)", bindings: [id] },
  });
  await runBatch(db, [...stmts, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  return c.json({
    success: true,
    data: { id, deletedAt: 0, publishMode: nextMode ?? (existing.publish_mode || "inherit") },
  });
});

examRoutes.delete("/:id", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;

  const res = await cascadeDeleteRecord(db, id, "exam", user);
  if (res.blockedByAttempts) {
    return c.json(
      {
        success: false,
        code: "EXAM_HAS_ATTEMPTS",
        attemptCount: res.attemptCount || 0,
        error: `Cannot permanently delete this exam because ${res.attemptCount || 1} student attempt(s) have already been recorded. Archive or soft-delete it instead to preserve student history.`,
      },
      409
    );
  }
  if (!res.deleted) {
    return c.json({ success: false, error: "Record not found" }, 404);
  }

  if (res.avatarKeys.length > 0) {
    try { await new AssetStorage(c.env).deleteFiles(res.avatarKeys); } catch {}
  }

  let allSyllabusClean = true;
  const reqId = c.res.headers.get("X-Request-ID");
  for (const path of res.syllabusPaths) {
    if (!await isSyllabusRefStillUsed(db, path) && !await cleanupMedia(c.env, path, reqId)) {
      allSyllabusClean = false;
    }
  }
  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  if (!allSyllabusClean) {
    return c.json({ success: true, message: "Exam deleted. Media cleanup was not completed; check System Monitor." });
  }

  return c.json({ success: true });
});


/** Single audited SQL mutation for a syllabus transfer. Never copy entire exam snapshots. */
examRoutes.post("/:id/syllabus/reassign", requirePermission("manage_syllabus"), async (c) => {
  const sourceId = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body) ||
      typeof body.targetExamId !== "string" || typeof body.expectedSyllabusUrl !== "string" ||
      typeof body.expectedSyllabusFileName !== "string") {
    return c.json({ success: false, error: "Provide an exact source syllabus and destination exam" }, 400);
  }
  const targetId = body.targetExamId;
  if (!sourceId || !targetId || sourceId === targetId ||
      sourceId.length > 128 || targetId.length > 128 ||
      sourceId.trim() !== sourceId || targetId.trim() !== targetId ||
      !body.expectedSyllabusUrl.trim() || body.expectedSyllabusUrl.length > 4096 ||
      body.expectedSyllabusFileName.length > 180) {
    return c.json({ success: false, error: "Invalid syllabus source or destination" }, 400);
  }
  const db = c.env.DB;
  const source = await db.prepare(
    "SELECT syllabus_url, syllabus_file_name FROM exams WHERE id = ?"
  ).bind(sourceId).first<{ syllabus_url: string | null; syllabus_file_name: string | null }>();
  if (!source) return c.json({ success: false, error: "Source exam not found" }, 404);
  const url = source.syllabus_url || "";
  const fileName = source.syllabus_file_name || "";
  if (!url || url !== body.expectedSyllabusUrl || fileName !== body.expectedSyllabusFileName) {
    return c.json({ success: false, error: "Source syllabus changed; reload before reassigning" }, 409);
  }
  const sourceStorageRef = extractSyllabusStorageRef(url);
  if (sourceStorageRef && isPendingReviewStorageRef(sourceStorageRef)) {
    return c.json({ success: false, code: "REVIEW_CONFIRMATION_REQUIRED", error: "Pending review document cannot be reassigned." }, 400);
  }
  const sourceLookup = sourceStorageRef
    ? await lookupOfficialDocumentByStorageRefStrict(db, sourceStorageRef)
    : { status: "missing" as const };
  if (sourceLookup.status === "error") {
    return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Could not verify source syllabus authorization." }, 503);
  }
  const approvedDoc = sourceLookup.status === "found" ? sourceLookup.doc : null;
  if (!isAttachableSyllabusDocument(approvedDoc)) {
    return c.json(
      {
        success: false,
        code: "DOC_GATE_REQUIRED",
        error: "Source syllabus has not passed official document verification and cannot be reassigned.",
      },
      400
    );
  }

  // Both original rows must exist in the same SQL snapshot. Guard source
  // identity against stale clients and refuse to orphan an occupied target PDF.
  const transferSql = [
    "UPDATE exams SET syllabus_url = CASE WHEN id = ? THEN '' ELSE ? END,",
    "syllabus_file_name = CASE WHEN id = ? THEN '' ELSE ? END",
    "WHERE id IN (?, ?) AND EXISTS (SELECT 1 FROM exams AS src",
    "WHERE src.id = ? AND COALESCE(src.syllabus_url, '') = ?",
    "AND COALESCE(src.syllabus_file_name, '') = ?)",
    "AND EXISTS (SELECT 1 FROM exams AS dst WHERE dst.id = ?",
    "AND COALESCE(dst.syllabus_url, '') = '' AND COALESCE(dst.syllabus_file_name, '') = '')"
  ].join(" ");
  const transfer = db.prepare(transferSql).bind(
    sourceId, url, sourceId, fileName, sourceId, targetId, sourceId, url, fileName, targetId);
  const { stmt: audit } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "SYLLABUS_REASSIGNED",
    description: "Reassigned syllabus from '" + sourceId + "' to '" + targetId + "'",
    targetType: "exam", targetId,
    metadata: { sourceExamId: sourceId, targetExamId: targetId, fileName },
    condition: { sql: "changes() = 2", bindings: [] },
  });
  const results = await runBatch(db, [transfer, audit]);
  if (results[0]?.success !== true || results[0]?.meta?.changes !== 2 ||
      results[1]?.success !== true || results[1]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Syllabus transfer unconfirmed; reload both exams" }, 409);
  }
  return c.json({ success: true, data: {
    sourceExamId: sourceId, targetExamId: targetId,
    syllabusUrl: url, syllabusFileName: fileName,
  } });
});

async function isSyllabusRefStillUsed(db: D1Database, storageRef: string, excludeExamId?: string): Promise<boolean> {
  if (!storageRef) return false;
  try {
    const query = excludeExamId
      ? db.prepare("SELECT syllabus_url FROM exams WHERE id != ? AND syllabus_url != ''").bind(excludeExamId)
      : db.prepare("SELECT syllabus_url FROM exams WHERE syllabus_url != ''");
    const { results } = await query.all<{ syllabus_url?: string }>();
    for (const row of results || []) {
      if (extractSyllabusStorageRef(String(row?.syllabus_url || "")) === storageRef) {
        return true;
      }
    }
  } catch { return true; }
  return false;
}

/** Share a parent exam's attached syllabus PDF to compatible sub-exams without clobbering independent PDFs. */
examRoutes.post("/:id/syllabus/share-sub-exams", requirePermission("manage_syllabus"), async (c) => {
  const parentId = c.req.param("id") || "";
  const db = c.env.DB;
  let reqBody: Record<string, unknown> = {};
  try {
    const rawText = await c.req.text();
    if (rawText.trim()) reqBody = JSON.parse(rawText);
  } catch {
    return c.json({ success: false, error: "Invalid JSON body" }, 400);
  }
  const overwriteExisting = reqBody.overwriteExisting === true;
  const targetExamIdsRaw = Array.isArray(reqBody.targetExamIds) ? reqBody.targetExamIds : [];
  const targetExamIdSet = new Set(
    targetExamIdsRaw.map((x) => String(x || "").trim()).filter(Boolean)
  );

  const parent = await db
    .prepare(
      "SELECT id, exam_name, syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at, syllabus_hash, official_syllabus_url FROM exams WHERE id = ?"
    )
    .bind(parentId)
    .first<ExamRow>();
  if (!parent) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const parentUrl = String(parent.syllabus_url || "").trim();
  const parentFileName = String(parent.syllabus_file_name || "").trim();
  if (!parentUrl && !parentFileName) {
    return c.json({ success: false, error: "Upload a syllabus PDF on the parent exam first" }, 400);
  }
  const ref = extractSyllabusStorageRef(parentUrl);
  const shareLookup = ref ? await lookupOfficialDocumentByStorageRefStrict(db, ref) : { status: "missing" as const };
  if (shareLookup.status === "error") {
    return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Could not verify parent syllabus authorization." }, 503);
  }
  const approvedDoc = shareLookup.status === "found" ? shareLookup.doc : null;
  if (!isAttachableSyllabusDocument(approvedDoc) || !approvedDoc) {
    return c.json(
      {
        success: false,
        code: "DOC_GATE_REQUIRED",
        error: "Parent syllabus has not passed official document verification and cannot be shared to sub-exams.",
      },
      400
    );
  }
  const { results: subExams } = await db
    .prepare("SELECT id, exam_name, syllabus_url, syllabus_hash FROM exams WHERE parent_exam_id = ?")
    .bind(parentId)
    .all<{ id: string; exam_name?: string; syllabus_url?: string; syllabus_hash?: string }>();
  const allChildren = subExams || [];
  if (allChildren.length === 0) {
    return c.json({ success: false, error: "This exam has no sub-exams to share with" }, 400);
  }
  const children = targetExamIdSet.size > 0
    ? allChildren.filter((ch) => targetExamIdSet.has(ch.id))
    : allChildren;
  if (children.length === 0) {
    return c.json({ success: false, error: "No matching sub-exams found for targetExamIds" }, 400);
  }

  const sizeBytes = approvedDoc.fileSizeBytes > 0 ? approvedDoc.fileSizeBytes : Number(parent.syllabus_size_bytes || 0);
  const uploadedAt = resolveSyllabusUploadedAt(parent) || Date.now();
  const sharedHash = approvedDoc.sha256 || String(parent.syllabus_hash || "");
  const sharedOfficialUrl = String(parent.official_syllabus_url || approvedDoc.sourceUrl || "");
  const parentDocScope = buildOfficialAssociationScope({
    examName: approvedDoc.examName || parent.exam_name || "",
    boardName: approvedDoc.boardName,
    department: approvedDoc.department,
    subject: approvedDoc.subject,
    paper: approvedDoc.paper,
  });

  const examCols = await getTableColumns(db, "exams");
  const linkCols = await getTableColumns(db, "official_document_links");
  const hasS2aCols = linkCols.has("paper_role") && linkCols.has("syllabus_page_range");
  const stmts: D1PreparedStatement[] = [];
  const skippedChildren: Array<{ id: string; reason: string }> = [];
  let sharedCount = 0;

  for (const child of children) {
    const childUrlCurrent = String(child.syllabus_url || "").trim();
    const childRefCurrent = extractSyllabusStorageRef(childUrlCurrent);
    // Preserve independent existing child attachments unless explicitly overwritten.
    if (childRefCurrent && childRefCurrent !== ref && !overwriteExisting) {
      skippedChildren.push({ id: child.id, reason: "existing_independent_attachment" });
      continue;
    }
    const childScope = buildOfficialAssociationScope({
      examId: child.id,
      examName: String(child.exam_name || ""),
      boardName: approvedDoc.boardName,
    });
    // Never overwrite or share a conflicting subject/post/level/stage parent syllabus into an incompatible child!
    const childCompat = checkScopedDocumentCompatibility(approvedDoc, {
      examName: String(child.exam_name || ""),
      boardName: approvedDoc.boardName,
    });
    if (!childCompat.compatible) {
      skippedChildren.push({ id: child.id, reason: (childCompat.mismatchCode || "scope_mismatch").toLowerCase() });
      continue;
    }
    const childUrl = ref
      ? `/api/exams/${encodeURIComponent(child.id)}/syllabus?k=${encodeURIComponent(ref)}&v=${uploadedAt}`
      : parentUrl;
    const updCols = [
      "syllabus_url = ?",
      "syllabus_file_name = ?",
      "syllabus_size_bytes = ?",
      "syllabus_uploaded_at = ?",
    ];
    const updBinds: (string | number)[] = [childUrl, parentFileName || approvedDoc.fileName || "syllabus.pdf", sizeBytes, uploadedAt];
    if (examCols.has("syllabus_hash") && sharedHash) {
      updCols.push("syllabus_hash = ?");
      updBinds.push(sharedHash);
    }
    if (examCols.has("official_syllabus_url") && sharedOfficialUrl) {
      updCols.push("official_syllabus_url = ?");
      updBinds.push(sharedOfficialUrl);
    }
    stmts.push(
      db.prepare(`UPDATE exams SET ${updCols.join(", ")} WHERE id = ?`).bind(...updBinds, child.id)
    );
    if (linkCols.size > 0) {
      const linkId = `odlnk_${approvedDoc.id.slice(0, 12)}_${crypto.randomUUID().slice(0, 12)}`;
      const effRole: PaperRole = parentDocScope.subjectKey ? "subject_specific" : "common";
      const rank = (approvedDoc.officialYear ?? 0) * 1_000_000;
      if (linkCols.has("cycle_year_key")) {
        stmts.push(
          db
            .prepare(
              `INSERT INTO official_document_links (
                 id, document_id, exam_id, exam_key, board_key, post_key,
                 department_key, subject_key, paper_key, level_key,
                 stage_key, paper_role, cycle_year_key, syllabus_page_range, section_label,
                 verify_json, verification_status, capture_method, source_url, file_name,
                 official_year, edition_rank, is_latest, superseded_at, superseded_by_doc_id,
                 created_at, updated_at
               ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?, ?, ?, 1, NULL, '', ?, ?)
               ON CONFLICT(document_id, exam_id, exam_key, board_key, post_key, department_key, subject_key, paper_key, level_key, stage_key, paper_role, cycle_year_key) DO UPDATE SET
                 updated_at = excluded.updated_at`
            )
            .bind(
              linkId, approvedDoc.id, child.id, childScope.examKey, childScope.boardKey || parentDocScope.boardKey,
              childScope.postKey || parentDocScope.postKey, childScope.departmentKey || parentDocScope.departmentKey,
              childScope.subjectKey || parentDocScope.subjectKey, childScope.paperKey || parentDocScope.paperKey,
              childScope.levelKey || parentDocScope.levelKey, childScope.stageKey || parentDocScope.stageKey,
              effRole, approvedDoc.officialYear ?? 0, approvedDoc.syllabusPageRange, approvedDoc.verifyJson, approvedDoc.verificationStatus,
              approvedDoc.captureMethod, sharedOfficialUrl, parentFileName || approvedDoc.fileName,
              approvedDoc.officialYear, rank, uploadedAt, uploadedAt
            )
        );
      } else if (hasS2aCols) {
        stmts.push(
          db
            .prepare(
              `INSERT INTO official_document_links (
                 id, document_id, exam_id, exam_key, board_key, post_key,
                 department_key, subject_key, paper_key, level_key,
                 stage_key, paper_role, syllabus_page_range, section_label,
                 verify_json, verification_status, capture_method, source_url, file_name,
                 official_year, edition_rank, is_latest, superseded_at, superseded_by_doc_id,
                 created_at, updated_at
               ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?, ?, ?, 1, NULL, '', ?, ?)
               ON CONFLICT(document_id, exam_key, department_key, subject_key, paper_key, level_key, exam_id) DO UPDATE SET
                 updated_at = excluded.updated_at`
            )
            .bind(
              linkId, approvedDoc.id, child.id, childScope.examKey, childScope.boardKey || parentDocScope.boardKey,
              childScope.postKey || parentDocScope.postKey, childScope.departmentKey || parentDocScope.departmentKey,
              childScope.subjectKey || parentDocScope.subjectKey, childScope.paperKey || parentDocScope.paperKey,
              childScope.levelKey || parentDocScope.levelKey, childScope.stageKey || parentDocScope.stageKey,
              effRole, approvedDoc.syllabusPageRange, approvedDoc.verifyJson, approvedDoc.verificationStatus,
              approvedDoc.captureMethod, sharedOfficialUrl, parentFileName || approvedDoc.fileName,
              approvedDoc.officialYear, rank, uploadedAt, uploadedAt
            )
        );
      }
    }
    sharedCount++;
  }

  if (sharedCount === 0) {
    return c.json(
      {
        success: false,
        code: "NO_COMPATIBLE_SUB_EXAMS",
        error: "No sub-exams were updated because all targets already have independent or incompatible attachments.",
        skippedChildren,
      },
      409
    );
  }

  const { stmt: auditStmt } = prepareAdminAuditLog(db, c.get("user"), {
    actionType: "SYLLABUS_SHARED_TO_SUB_EXAMS",
    description: `Shared syllabus '${parentFileName || "syllabus.pdf"}' from '${parent.exam_name}' to ${sharedCount} sub-exam(s) (${skippedChildren.length} skipped)`,
    targetType: "exam",
    targetId: parentId,
    metadata: { sharedCount, skippedCount: skippedChildren.length, fileName: parentFileName, overwriteExisting },
  });
  await db.batch([...stmts, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({
    success: true,
    data: {
      sharedCount,
      skippedCount: skippedChildren.length,
      skippedChildren,
      syllabusFileName: parentFileName,
    },
  });
});

function validateSyllabusSizeBytesInput(raw: unknown): { valid: true; value: number } | { valid: false; error: string } {
  if (raw === undefined || raw === null || raw === "") {
    return { valid: true, value: 0 };
  }
  const n = Number(raw);
  if (!Number.isFinite(n) || n < 0 || !Number.isInteger(n)) {
    return { valid: false, error: "syllabusSizeBytes must be a non-negative integer" };
  }
  if (n > MAX_PDF_BYTES) {
    return { valid: false, error: `syllabusSizeBytes exceeds the ${Math.round(MAX_PDF_BYTES / (1024 * 1024))} MB limit` };
  }
  return { valid: true, value: n };
}

function validateSyllabusHashInput(raw: unknown): { valid: true; value: string } | { valid: false; error: string } {
  if (raw === undefined || raw === null || String(raw).trim() === "") {
    return { valid: true, value: "" };
  }
  const s = String(raw).trim().toLowerCase();
  if (!/^[a-f0-9]{64}$/.test(s)) {
    return { valid: false, error: "syllabusHash must be a valid 64-character SHA-256 hex digest" };
  }
  return { valid: true, value: s };
}

export function isValidStoredSyllabusRef(rawUrl: string): boolean {
  const value = String(rawUrl || "").trim();
  if (!value) return false;
  if (value.startsWith("/api/admin/ai/syllabus-stage/preview?")) {
    return extractSyllabusStorageRef(value) !== "";
  }
  return extractSyllabusStorageRef(value) !== "";
}

/**
 * Public syllabus URLs must never expose admin staging preview URLs or
 * unfinalized pending_review_ / manual_staged_ draft references.
 */
export function isPublicSyllabusUrl(rawUrl: string): boolean {
  const value = String(rawUrl || "").trim();
  if (!value) return false;
  if (isAdminStagePreviewUrl(value)) return false;
  const ref = extractSyllabusStorageRef(value);
  if (!ref) return false;
  return !isStagedOrDraftStorageRef(ref);
}

// GET /api/exams/:id/syllabus - Authorized proxy for primary or explicitly linked exam syllabus PDF
examRoutes.get("/:id/syllabus", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const row = await db
    .prepare("SELECT syllabus_url, syllabus_file_name FROM exams WHERE id = ?")
    .bind(id)
    .first<{ syllabus_url?: string; syllabus_file_name?: string }>();
  if (!row) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const rawDefaultUrl = String(row.syllabus_url || "").trim();
  const defaultRef = isAdminStagePreviewUrl(rawDefaultUrl) ? "" : extractSyllabusStorageRef(rawDefaultUrl);
  const rawRequestedRef = String(c.req.query("k") || c.req.query("ref") || "").trim();
  const requestedRef = rawRequestedRef && !isAdminStagePreviewUrl(rawRequestedRef)
    ? extractSyllabusStorageRef(rawRequestedRef)
    : "";

  let authorizedRef = "";
  let fileName = String(row.syllabus_file_name || "syllabus.pdf");

  if (rawRequestedRef) {
    if (!requestedRef || isStagedOrDraftStorageRef(requestedRef)) {
      return c.json({ success: false, error: "Invalid syllabus reference" }, 400);
    }
    if (defaultRef && requestedRef === defaultRef && !isStagedOrDraftStorageRef(defaultRef)) {
      const lookup = await lookupOfficialDocumentByStorageRefStrict(db, requestedRef);
      if (lookup.status === "error") {
        return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Syllabus authorization check failed" }, 503);
      }
      if (lookup.status === "found") {
        if (lookup.doc.revokedAt !== null) {
          return c.json({ success: false, error: "Syllabus PDF has been revoked" }, 404);
        }
        const readable =
          isReadableSyllabusDocument(lookup.doc) ||
          (await isReviewedUnverifiedForScope(db, lookup.doc, { examId: id })).authorized;
        if (!readable) {
          return c.json({ success: false, error: "Syllabus PDF is not published for this exam" }, 404);
        }
        if (lookup.doc.fileName) fileName = lookup.doc.fileName;
      }
      authorizedRef = requestedRef;
    } else {
      // Strictly verify the requested storage ref is authorized/linked to THIS exam_id and NOT revoked!
      try {
        const linked = await db
          .prepare(
            `SELECT d.storage_ref, d.file_name, d.doc_type, d.approved_at, d.revoked_at,
                    d.verification_status, d.verify_json, d.sha256, d.source_url, d.verifier_version
             FROM official_document_links l
             JOIN official_documents d ON d.id = l.document_id
             WHERE l.exam_id = ? AND l.exam_id != '' AND d.storage_ref = ?
               AND COALESCE(l.is_latest, 1) = 1
             LIMIT 1`
          )
          .bind(id, requestedRef)
          .first<any>();
        if (!linked || !linked.storage_ref) {
          return c.json({ success: false, error: "Syllabus PDF not found for this exam" }, 404);
        }
        const linkedRecord = await lookupOfficialDocumentByStorageRefStrict(db, String(linked.storage_ref));
        if (linkedRecord.status === "error") {
          return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Syllabus authorization check failed" }, 503);
        }
        const linkedScopeOk =
          linkedRecord.status === "found" &&
          !isStagedOrDraftStorageRef(String(linkedRecord.doc.storageRef || "")) &&
          (isReadableSyllabusDocument(linkedRecord.doc) ||
            (await isReviewedUnverifiedForScope(db, linkedRecord.doc, { examId: id })).authorized);
        if (!linkedScopeOk) {
          return c.json({ success: false, error: "Syllabus PDF is unavailable or revoked" }, 404);
        }
        authorizedRef = String(linked.storage_ref);
        if (linked.file_name) fileName = String(linked.file_name);
      } catch {
        return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Syllabus authorization check failed" }, 503);
      }
    }
  } else if (defaultRef && !isStagedOrDraftStorageRef(defaultRef)) {
    const lookup = await lookupOfficialDocumentByStorageRefStrict(db, defaultRef);
    if (lookup.status === "error") {
      return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Syllabus authorization check failed" }, 503);
    }
    if (lookup.status === "found") {
      if (lookup.doc.revokedAt !== null) {
        return c.json({ success: false, error: "Syllabus PDF has been revoked" }, 404);
      }
      const readable =
        isReadableSyllabusDocument(lookup.doc) ||
        (await isReviewedUnverifiedForScope(db, lookup.doc, { examId: id })).authorized;
      if (!readable) {
        return c.json({ success: false, error: "Syllabus PDF is not published for this exam" }, 404);
      }
    }
    authorizedRef = defaultRef;
  }

  if (!authorizedRef) {
    return c.json({ success: false, error: "Syllabus PDF not found" }, 404);
  }
  const safeName = safeSyllabusFilename(fileName || "syllabus.pdf").replace(/"/g, "");
  return serveCachedStorageMedia(c, authorizedRef, {
    notFoundMessage: "Syllabus media unavailable",
    fallbackContentType: "application/pdf",
    contentDisposition: `inline; filename="${safeName}"`,
  });
});

// Pack 21 R2 / S2A R4: GET /api/exams/:id/syllabi - List latest linked multi-paper/edition official syllabi for an exam
examRoutes.get("/:id/syllabi", async (c) => {
  const id = c.req.param("id") || "";
  const db = getReadDb(c.env.DB);
  const existingExam = await db
    .prepare("SELECT id, exam_name FROM exams WHERE id = ?")
    .bind(id)
    .first<{ id: string; exam_name?: string }>();
  if (!existingExam) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const includeSuperseded = c.req.query("includeSuperseded") === "1" || c.req.query("includeSuperseded") === "true";
  const docs = await lookupOfficialDocumentsForExam(db, {
    examId: id,
    examName: existingExam.exam_name || "",
    boardName: c.req.query("board") || undefined,
    department: c.req.query("department") || undefined,
    subject: c.req.query("subject") || undefined,
    paper: c.req.query("paper") || undefined,
    paperRole: normalizePaperRole(c.req.query("paperRole")) || undefined,
    stage: c.req.query("stage") || undefined,
    level: c.req.query("level") || undefined,
    includeSuperseded,
    historicalAttachmentOnly:true,
  });
  return c.json({
    success: true,
    data: {
      examId: id,
      documents: docs
        .filter((d) => !isStagedOrDraftStorageRef(d.storageRef))
        .map((d) => ({
        id: d.id,
        sha256: d.sha256,
        fileName: d.fileName,
        sourceUrl: d.sourceUrl,
        boardName: d.boardName,
        department: d.department,
        subject: d.subject,
        paper: d.paper,
        stageKey: d.stageKey || "",
        paperRole: d.paperRole || "",
        sectionLabel: d.sectionLabel || "",
        officialYear: d.officialYear,
        editionLabel: d.editionLabel,
        isLatest: d.isLatest,
        supersededAt: d.supersededAt,
        supersededByDocId: d.supersededByDocId,
        verificationStatus: isApprovedOfficialDocument(d) ? d.verificationStatus : "unverified",
        captureMethod: d.captureMethod,
        syllabusPageRange: d.syllabusPageRange,
        downloadUrl: `/api/exams/${encodeURIComponent(id)}/syllabus?k=${encodeURIComponent(d.storageRef)}&v=${d.updatedAt}`,
      })),
    },
  });
});

// POST /api/exams/:id/syllabus - Upload syllabus PDF (Admin)
examRoutes.post("/:id/syllabus", requirePermission("manage_syllabus"), async (c) => {
  const id = c.req.param("id") || "";
  const contentType = c.req.header("content-type") || "";
  const db = c.env.DB;
  const existingExam = await db
    .prepare("SELECT id, exam_name, syllabus, syllabus_outline, syllabus_hash, syllabus_url, syllabus_uploaded_at FROM exams WHERE id = ?")
    .bind(id)
    .first<ExamRow>();
  if (!id || !existingExam) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  let fileName = "syllabus.pdf";
  let pdfBytes: ArrayBuffer;
  let sourceUrl = "";
  let captureMethod: "worker_fetch" | "webview_capture" | "admin_upload" = "admin_upload";
  let boardName = "";
  let officialYear: number | null = null;
  let syllabusPageRange = "";

  const parseYearMeta = (raw: unknown): number | null => {
    const n = Number(String(raw ?? "").trim());
    return Number.isInteger(n) && n >= 1990 && n <= 2100 ? n : null;
  };
  const parseCaptureMeta = (raw: unknown): "worker_fetch" | "webview_capture" | "admin_upload" => {
    const s = String(raw ?? "").trim();
    return s === "webview_capture" ? s : "admin_upload";
  };

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const file = formData.get("file") as File | null;
    if (!file) {
      return c.json({ success: false, error: "No file provided in form-data" }, 400);
    }
    fileName = file.name || "syllabus.pdf";
    pdfBytes = await file.arrayBuffer();
    sourceUrl = String(formData.get("sourceUrl") || "").trim();
    captureMethod = parseCaptureMeta(formData.get("captureMethod"));
    boardName = String(formData.get("boardName") || "").trim();
    officialYear = parseYearMeta(formData.get("officialYear"));
    syllabusPageRange = String(formData.get("syllabusPageRange") || "").trim();
  } else if (contentType.includes("application/pdf") || contentType.includes("application/octet-stream")) {
    fileName = c.req.header("x-file-name") || "syllabus.pdf";
    pdfBytes = await c.req.arrayBuffer();
    sourceUrl = String(c.req.header("x-source-url") || "").trim();
    captureMethod = parseCaptureMeta(c.req.header("x-capture-method"));
    boardName = String(c.req.header("x-board-name") || "").trim();
    officialYear = parseYearMeta(c.req.header("x-official-year"));
    syllabusPageRange = String(c.req.header("x-syllabus-page-range") || "").trim();
  } else {
    // Alternatively accept base64 JSON payload (backward compatible)
    const body = await c.req.json().catch(() => ({}));
    if (!body.base64) {
      return c.json({ success: false, error: "Expected PDF file upload or base64 payload" }, 400);
    }
    fileName = String(body.fileName || "syllabus.pdf");
    sourceUrl = String(body.sourceUrl || "").trim();
    captureMethod = parseCaptureMeta(body.captureMethod);
    boardName = String(body.boardName || "").trim();
    officialYear = parseYearMeta(body.officialYear);
    syllabusPageRange = String(body.syllabusPageRange || "").trim();
    const decoded = decodeBase64Bounded(body.base64, MAX_PDF_BYTES);
    if (!decoded.ok) {
      const tooLarge = /oversized|limit|size/i.test(decoded.error);
      return c.json({ success: false, code: tooLarge ? "PAYLOAD_TOO_LARGE" : "INVALID_PDF", error: decoded.error }, tooLarge ? 413 : 400);
    }
    pdfBytes = decoded.bytes.buffer as ArrayBuffer;
  }

  // Enforce 15 MiB cap for new uploads (413) and %PDF- / %%EOF structure (400) before remote storage.
  if (pdfBytes.byteLength > MAX_PDF_BYTES) {
    return c.json({ success: false, code: "PAYLOAD_TOO_LARGE", error: "PDF document exceeds 15MB limit" }, 413);
  }
  if (!validSyllabusPdf(new Uint8Array(pdfBytes))) {
    return c.json({ success: false, code: "INVALID_PDF", error: "Invalid PDF document (missing %PDF- header or %%EOF trailer)" }, 400);
  }
  fileName = safeSyllabusFilename(fileName);
  if (sourceUrl && isSpamOrCoachingUrl(sourceUrl)) {
    return c.json({ success: false, code: "COACHING_OR_PROMOTIONAL", error: "Coaching, aggregator, or social-media URLs cannot be attached." }, 400);
  }

  const pdfBytesU8 = new Uint8Array(pdfBytes);
  const pdfSha256 = await sha256Hex(pdfBytesU8);
  const uploadedAt = Math.max(Date.now(), Number(existingExam.syllabus_uploaded_at || 0) + 1);
  const syllabusSizeBytes = pdfBytes.byteLength;
  const { vaultPath } = buildExamSyllabusVaultPath(existingExam.exam_name || fileName, pdfSha256);

  // Strict global revocation check (fail closed on lookup error).
  const existingRevCheck = await lookupOfficialDocumentByHashStrict(db, pdfSha256);
  if (existingRevCheck.status === "error") {
    return c.json({ success: false, code: "DOC_LOOKUP_FAILED", error: "Could not verify document revocation state." }, 503);
  }
  if (existingRevCheck.status === "found" && existingRevCheck.doc.revokedAt !== null) {
    return c.json(
      {
        success: false,
        code: "DOC_REVOKED",
        error: existingRevCheck.doc.revokeReason || "This document has been globally revoked and cannot be attached.",
      },
      400
    );
  }

  const verificationStatus = "admin_uploaded" as const;
  const user = c.get("user");
  const resolvedPageRange = syllabusPageRange;
  const opId = crypto.randomUUID();
  const manualScope = buildOfficialAssociationScope({
    examId: id,
    examName: existingExam.exam_name || "",
    boardName,
  });
  const manualVerifyJson = buildPerLinkReviewVerifyJson({
    reviewedByUid: String(user?.uid || ""),
    reviewedAt: uploadedAt,
    reviewOpId: opId,
    reviewedPdfSha256: pdfSha256,
    boundExamId: id,
    boundScopeKey: computeCanonicalReviewScopeKey({ ...manualScope, officialYear }),
    boundStorageRef: vaultPath,
    sourceKind: "web_source",
    sourceUrl,
    reviewReason: "Direct admin syllabus PDF upload (unverified).",
  });

  // Content-addressed permanent Media Vault dedup (NEVER downgrade an existing verified_official row
  // and NEVER inherit verified_official status onto manual uploads).
  let refForUrl = "";
  let uploadedNewToVault = false;
  let attachedDoc: OfficialDocumentRecord | null = null;
  if (
    existingRevCheck.status === "found" &&
    existingRevCheck.doc.storageRef &&
    !isStagedOrDraftStorageRef(existingRevCheck.doc.storageRef)
  ) {
    attachedDoc = existingRevCheck.doc;
    refForUrl = existingRevCheck.doc.storageRef;
    uploadedNewToVault = false;
  } else {
    const vaultRes = await uploadOrReuseVaultSyllabusPdf({
      db,
      env: c.env,
      sha256: pdfSha256,
      pdfBytes: pdfBytesU8,
      vaultPath,
      fileName,
      nowMs: uploadedAt,
      boardName,
      deferAssociation: true,
      examName: existingExam.exam_name || "",
      officialYear,
      sourceUrl,
      captureMethod,
      verificationStatus,
      syllabusPageRange: resolvedPageRange,
      docType: "syllabus",
      verifyJson: manualVerifyJson,
      verifierVersion: "admin-reviewed-v1",
      approvedAt: null,
      revokedAt: null,
      revokeReason: "",
      editionLabel: officialYear ? String(officialYear) : "",
    });
    refForUrl = vaultRes.storageRef;
    uploadedNewToVault = !vaultRes.deduplicated;
    attachedDoc = vaultRes.officialDoc ?? null;
  }
  if (!attachedDoc || !refForUrl) {
    return c.json({ success: false, code: "STORAGE_FAILED", error: "Failed to store uploaded syllabus PDF." }, 503);
  }
  const downloadUrl = `/api/exams/${encodeURIComponent(id)}/syllabus?k=${encodeURIComponent(refForUrl)}&v=${uploadedAt}`;
  const linkReviewVerifyJson = buildPerLinkReviewVerifyJson({
    reviewedByUid: String(user?.uid || ""),
    reviewedAt: uploadedAt,
    reviewOpId: opId,
    reviewedPdfSha256: pdfSha256,
    boundExamId: id,
    boundScopeKey: computeCanonicalReviewScopeKey({ ...manualScope, officialYear }),
    boundStorageRef: refForUrl,
    sourceKind: "web_source",
    sourceUrl,
    reviewReason: "Direct admin syllabus PDF upload (unverified).",
  });

  const examCols = await getTableColumns(db, "exams");
  // R2: Clean noise-filtered outline extraction; isolated from upload success,
  // and NEVER overwrites an admin's existing manual syllabus_outline.
  const existingOutline = String(existingExam.syllabus_outline || "").trim();
  const outlineRes = await extractCleanManualSyllabusOutline(pdfBytesU8, {
    pageRange: resolvedPageRange || undefined,
    maxChars: 4000,
  });
  const shouldWriteOutline = !existingOutline && outlineRes.syllabusOutlineStatus === "extracted" && Boolean(outlineRes.syllabusOutline) && examCols.has("syllabus_outline");
  const nextSyllabusOutline = shouldWriteOutline
    ? outlineRes.syllabusOutline
    : String(existingExam.syllabus_outline || "");
  // R3: Separate attachment byte SHA-256 digest (syllabusHash) from outline text fingerprint (syllabusOutlineHash).
  const nextSyllabusHash = pdfSha256;
  const syllabusOutlineHash = nextSyllabusOutline
    ? await computeStoredSyllabusHash(String(existingExam.syllabus || ""), nextSyllabusOutline)
    : "";

  const updateSets = [
    "syllabus_url = ?",
    "syllabus_file_name = ?",
    "syllabus_size_bytes = ?",
    "syllabus_uploaded_at = ?",
  ];
  const updateBinds: (string | number)[] = [downloadUrl, fileName, syllabusSizeBytes, uploadedAt];
  if (shouldWriteOutline) {
    updateSets.push("syllabus_outline = ?");
    updateBinds.push(nextSyllabusOutline);
  }
  if (examCols.has("syllabus_hash")) {
    updateSets.push("syllabus_hash = ?");
    updateBinds.push(nextSyllabusHash);
  }
  if (examCols.has("official_syllabus_url")) {
    updateSets.push("official_syllabus_url = ?");
    updateBinds.push(sourceUrl || "");
  }
  if (examCols.has("marking_rules_json")) {
    updateSets.push("marking_rules_json = CASE WHEN json_valid(marking_rules_json) THEN json_set(marking_rules_json, '$.officialVerified', json('false')) ELSE '{}' END");
  }
  const updateStmt = db
    .prepare(`UPDATE exams SET ${updateSets.join(", ")} WHERE id = ? AND COALESCE(syllabus_url,'')=?
      AND EXISTS (SELECT 1 FROM official_documents WHERE id=? AND sha256=? AND storage_ref=? AND revoked_at IS NULL)`)
    .bind(...updateBinds, id, String(existingExam.syllabus_url || ""), attachedDoc.id, pdfSha256, refForUrl);

  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "SYLLABUS_UPDATED",
    description: `Uploaded syllabus '${fileName}' for exam '${id}'`,
    targetType: "exam",
    targetId: id,
    metadata: {
      fileName,
      syllabusSizeBytes,
      uploadedAt,
      syllabusOutlineStatus: outlineRes.syllabusOutlineStatus,
      syllabusOutlinePages: outlineRes.syllabusOutlinePages,
      captureMethod,
      verificationStatus,
      officialVerified: false,
      syllabusPageRange,
    },
    condition: {sql:"changes()=1",bindings:[]},
  });

  try {
    const attachmentStmts = await buildReplaceExamAttachmentStatements(db, id, auditId, uploadedAt,
      String(existingExam.syllabus_url || ""), attachedDoc, {
        examId: id,
        examName: String(existingExam.exam_name || ""),
        boardName: boardName || attachedDoc.boardName,
        officialYear: officialYear ?? attachedDoc.officialYear,
        pageRange: resolvedPageRange,
        sourceUrl,
        fileName,
        reviewVerifyJson: linkReviewVerifyJson,
        captureMethod,
        forceAdminUploaded: true,
      });
    const results = await db.batch([updateStmt, auditStmt, ...attachmentStmts]);
    if ((results[0]?.meta?.changes ?? 0) !== 1) {
      throw new Error("Exam changed before syllabus upload was confirmed");
    }
  } catch {
    // A concurrent identical upload is idempotent, not a conflicting replacement.
    // Return the committed state (never the losing request's filename/version).
    const current = await db.prepare("SELECT * FROM exams WHERE id=?").bind(id).first<ExamRow>();
    if (current && current.syllabus_hash === pdfSha256 &&
        extractSyllabusStorageRef(String(current.syllabus_url || "")) === refForUrl) {
      return c.json({success:true,data:{
        syllabusUrl:current.syllabus_url,syllabusFileName:current.syllabus_file_name,
        syllabusSizeBytes:current.syllabus_size_bytes,syllabusUploadedAt:current.syllabus_uploaded_at,
        syllabusHash:current.syllabus_hash,syllabusOutline:current.syllabus_outline,
        syllabusOutlineStatus:outlineRes.syllabusOutlineStatus,syllabusOutlinePages:outlineRes.syllabusOutlinePages,
        ...(syllabusOutlineHash ? { syllabusOutlineHash } : {}),
        units:outlineRes.units,
        verificationStatus,officialVerified:false,captureMethod,syllabusPageRange:resolvedPageRange,sha256:pdfSha256,
      }});
    }
    // Remote upload can succeed before D1 rejects the mutation.
    // Only clean up when this request created a brand-new unreferenced vault object.
    const linked = await db.prepare("SELECT 1 FROM official_document_links WHERE document_id=? LIMIT 1")
      .bind(attachedDoc.id).first().catch(() => ({unknown:true}));
    if (uploadedNewToVault && !linked && !(await isSyllabusRefStillUsed(db, refForUrl))) {
      await deleteCachedVaultSyllabusByHash(db, pdfSha256);
      await cleanupMedia(c.env, refForUrl, c.res.headers.get("X-Request-ID"));
    }
    return c.json({ success: false, error: "Syllabus not linked; verify exam state before retrying" }, 409);
  }

  await invalidateBlueprintsForExam(db,id,"syllabus_changed");
  await purgeEdgeCache(c, ["/api/exams"]);
  return c.json({
    success: true,
    data: {
      syllabusUrl: downloadUrl,
      syllabusFileName: fileName,
      syllabusSizeBytes,
      syllabusUploadedAt: uploadedAt,
      syllabusOutline: nextSyllabusOutline,
      syllabusOutlineStatus: outlineRes.syllabusOutlineStatus,
      syllabusOutlinePages: outlineRes.syllabusOutlinePages,
      ...(syllabusOutlineHash ? { syllabusOutlineHash } : {}),
      units: outlineRes.units,
      syllabusHash: nextSyllabusHash,
      verificationStatus,
      officialVerified: false,
      captureMethod,
      syllabusPageRange: resolvedPageRange,
      sha256: pdfSha256,
    },
  });
});

// DELETE /api/exams/:id/syllabus - Remove syllabus PDF (Admin)
examRoutes.delete("/:id/syllabus", requirePermission("manage_syllabus"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;

  const exam = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!exam) return c.json({ success: false, error: "Exam not found" }, 404);
  const previousUrl = String(exam.syllabus_url || "");
  const nowMs = Date.now();
  const cols = await getTableColumns(db, "exams");
  const fields = ["syllabus_url = ''", "syllabus_file_name = ''", "syllabus_size_bytes = 0", "syllabus_uploaded_at = 0"];
  for (const col of ["syllabus_hash", "official_syllabus_url"]) if (cols.has(col)) fields.push(col + " = ''");
  if (cols.has("marking_rules_json")) {
    fields.push("marking_rules_json = CASE WHEN json_valid(marking_rules_json) THEN json_set(marking_rules_json, '$.officialVerified', json('false')) ELSE '{}' END");
  }
  const updateStmt = db.prepare(`UPDATE exams SET ${fields.join(", ")} WHERE id=? AND COALESCE(syllabus_url,'')=?`)
    .bind(id, previousUrl);
  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "SYLLABUS_DELETED",
    description: `Removed syllabus for exam '${id}'`,
    targetType: "exam", targetId: id,
    condition: { sql: "changes()=1", bindings: [] },
  });
  const results = await db.batch([updateStmt, auditStmt, ...await buildClearExamAttachmentStatements(db, id, auditId, nowMs)]);
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1)
    return c.json({ success: false, code: "STALE_ATTACHMENT", error: "Syllabus changed concurrently. Refresh and retry." }, 409);
  await invalidateBlueprintsForExam(db, id, "syllabus_cleared");
  await purgeEdgeCache(c, ["/api/exams"]);

  // Vault history remains available only through the existing versioned-document
  // controls; never destroy the shared bytes as a side effect of a clear.
  const path = extractSyllabusStorageRef(previousUrl);
  const vaultDoc = path ? await lookupOfficialDocumentByStorageRef(db, path) : null;
  if (path && !vaultDoc && !await isSyllabusRefStillUsed(db, path, id) && !await cleanupMedia(c.env, path, c.res.headers.get("X-Request-ID"))) {
    return c.json({ success: true, message: "Syllabus removed; legacy media cleanup was not completed." });
  }

  return c.json({ success: true });
});

async function getExamColumnNames(db: D1Database): Promise<Set<string>> {
  return getTableColumns(db, "exams");
}

function extractExamAvatarKey(rawUrl: string): string {
  return extractStorageAvatarKey(rawUrl, "exam-avatars/");
}

// GET /api/exams/:id/avatar - Public asset reader for R2/Worker-hosted exam avatars
examRoutes.get("/:id/avatar", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const row = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!row) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  const storedUrl = String(row.avatar_url || row.image_url || "").trim();
  return serveStoredAvatarResponse(c, storedUrl, "exam-avatars/");
});

// POST /api/exams/:id/avatar - Set uploaded photo/GIF/WebP OR emoji+color avatar (Admin)
examRoutes.post("/:id/avatar", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const cols = await getExamColumnNames(db);
  const hasAvatarUrl = cols.has("avatar_url");
  const hasAvatarEmoji = cols.has("avatar_emoji");
  const hasAvatarColor = cols.has("avatar_color");
  const oldKey = extractExamAvatarKey(String(existing.avatar_url || existing.image_url || ""));

  const parsedPayload = await parseAvatarUploadPayload(c);
  if (parsedPayload.error) {
    return c.json({ success: false, error: parsedPayload.error }, 400);
  }
  const { imageBytes, declaredMime, parsedBody } = parsedPayload;

  const storage = new AssetStorage(c.env);

  // Branch 1: Image/GIF/WebP upload
  if (imageBytes !== null) {
    const detected = detectAvatarImage(imageBytes, declaredMime);
    if (!detected) {
      return c.json({ success: false, error: "Supported avatar formats: JPEG, PNG, WebP, GIF (max 5MB)" }, 400);
    }

    const storagePath = `exam-avatars/${id}/${crypto.randomUUID()}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storagePath, imageBytes, detected.mime);
    const cleanupRef = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    const avatarUrl = buildAvatarProxyUrl(
      `/api/exams/${encodeURIComponent(id)}/avatar`,
      storagePath,
      storedLocation
    );

    const headerEmoji = extractAvatarEmojiFromRequest(c, parsedPayload.parsedBody);

    const sets: string[] = ["image_url = ?"];
    const binds: Array<string | number | null> = [avatarUrl];
    if (hasAvatarUrl) {
      sets.push("avatar_url = ?");
      binds.push(avatarUrl);
    }
    if (hasAvatarEmoji) {
      sets.push("avatar_emoji = ?");
      binds.push(headerEmoji);
    }
    if (hasAvatarColor) {
      sets.push("avatar_color = NULL");
    }
    binds.push(id);

    const updateStmt = db.prepare(`UPDATE exams SET ${sets.join(", ")} WHERE id = ?`).bind(...binds);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "EXAM_AVATAR_UPDATED",
      description: `Uploaded ${detected.ext.toUpperCase()} avatar for exam '${existing.exam_name}'`,
      targetType: "exam",
      targetId: id,
      metadata: { mode: headerEmoji ? "animated_emoji" : "image", mime: detected.mime, avatarEmoji: headerEmoji },
    });

    try {
      const results = await db.batch([updateStmt, auditStmt]);
      if ((results[0]?.meta?.changes ?? 0) !== 1) {
        throw new Error("Exam update not confirmed");
      }
    } catch {
      try { await storage.deleteFiles([cleanupRef]); } catch {}
      return c.json({ success: false, error: "Could not save exam avatar; please retry" }, 409);
    }

    if (oldKey && oldKey !== cleanupRef) {
      try { await storage.deleteFiles([oldKey]); } catch {}
    }

    await purgeEdgeCache(c, ["/api/exams"]);
    return c.json({
      success: true,
      data: {
        avatarUrl,
        avatarEmoji: headerEmoji,
        avatarColor: null,
      },
    });
  }

  // Branch 2: Emoji / Color Avatar
  if (!hasAvatarEmoji && !hasAvatarColor) {
    return c.json({ success: false, error: "Exam avatar emoji columns require migration 0033 first" }, 503);
  }
  const emojiRaw = typeof parsedBody?.avatarEmoji === "string" ? parsedBody.avatarEmoji.trim() : "";
  if (emojiRaw.length > 128) {
    return c.json({ success: false, error: "avatarEmoji must be 128 characters or fewer" }, 400);
  }
  let avatarColor: number | null = null;
  if (parsedBody?.avatarColor !== undefined && parsedBody.avatarColor !== null && parsedBody.avatarColor !== "") {
    const num = Number(parsedBody.avatarColor);
    if (!Number.isInteger(num) || num < 0 || num > 31) {
      return c.json({ success: false, error: "avatarColor must be an integer between 0 and 31" }, 400);
    }
    avatarColor = num;
  }
  if (!emojiRaw && avatarColor === null) {
    return c.json({ success: false, error: "Provide avatarEmoji or avatarColor (use DELETE to reset)" }, 400);
  }

  const preserveAvatarUrl = parsedBody?.preserveAvatarUrl === true;
  const sets: string[] = [];
  const binds: Array<string | number | null> = [];
  if (!preserveAvatarUrl) {
    sets.push("image_url = ''");
    if (hasAvatarUrl) {
      sets.push("avatar_url = ''");
    }
  }
  if (hasAvatarEmoji) {
    sets.push("avatar_emoji = ?");
    binds.push(emojiRaw);
  }
  if (hasAvatarColor && (!preserveAvatarUrl || parsedBody?.avatarColor !== undefined)) {
    sets.push("avatar_color = ?");
    binds.push(avatarColor);
  }
  if (sets.length === 0) {
    return c.json({ success: false, error: "Nothing to update on exam avatar" }, 400);
  }
  binds.push(id);

  const updateStmt = db.prepare(`UPDATE exams SET ${sets.join(", ")} WHERE id = ?`).bind(...binds);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_AVATAR_UPDATED",
    description: `Set emoji/color avatar for exam '${existing.exam_name}'`,
    targetType: "exam",
    targetId: id,
    metadata: { mode: "emoji", avatarEmoji: emojiRaw, avatarColor, preserveAvatarUrl },
  });
  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);

  if (oldKey && !preserveAvatarUrl) {
    try { await storage.deleteFiles([oldKey]); } catch {}
  }

  return c.json({
    success: true,
    data: {
      avatarUrl: preserveAvatarUrl ? String(existing.avatar_url || "") : "",
      avatarEmoji: emojiRaw,
      avatarColor: preserveAvatarUrl && parsedBody?.avatarColor === undefined ? (existing.avatar_color ?? null) : avatarColor,
    },
  });
});

// DELETE /api/exams/:id/avatar - Reset exam avatar back to default initials (Admin)
examRoutes.delete("/:id/avatar", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const cols = await getExamColumnNames(db);
  const oldKey = extractExamAvatarKey(String(existing.avatar_url || existing.image_url || ""));

  const sets: string[] = ["image_url = ''"];
  if (cols.has("avatar_url")) sets.push("avatar_url = ''");
  if (cols.has("avatar_emoji")) sets.push("avatar_emoji = ''");
  if (cols.has("avatar_color")) sets.push("avatar_color = NULL");

  const updateStmt = db.prepare(`UPDATE exams SET ${sets.join(", ")} WHERE id = ?`).bind(id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "EXAM_AVATAR_DELETED",
    description: `Reset avatar for exam '${existing.exam_name}'`,
    targetType: "exam",
    targetId: id,
  });
  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/exams"]);

  if (oldKey) {
    try { await new AssetStorage(c.env).deleteFiles([oldKey]); } catch {}
  }

  return c.json({
    success: true,
    data: {
      avatarUrl: "",
      avatarEmoji: "",
      avatarColor: null,
    },
  });
});

// GET /api/exams/:id/tests/avatar - Public asset reader for bulk-applied mock test avatars
examRoutes.get("/:id/tests/avatar", async (c) => {
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT id FROM exams WHERE id = ?").bind(id).first<{ id: string }>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }
  return serveStoredAvatarResponse(c, "", "generated-test-avatars/");
});

const VALID_AVATAR_PLAYBACK_MODES = new Set(["loop", "1x", "2x", "3x", "off"]);

export function applyAvatarPlaybackMode(rawDescriptor: string, playbackMode: string): string | null {
  const trimmed = String(rawDescriptor || "").trim();
  if (!trimmed.startsWith("tg_anim:") && !trimmed.startsWith("tg_anim_st:")) {
    return null;
  }
  const pipeIdx = trimmed.lastIndexOf("|");
  const base = pipeIdx > 0 ? trimmed.slice(0, pipeIdx).trim() : trimmed;
  if (!base.startsWith("tg_anim:") && !base.startsWith("tg_anim_st:")) {
    return null;
  }
  const norm = String(playbackMode || "").trim().toLowerCase();
  if (!VALID_AVATAR_PLAYBACK_MODES.has(norm)) {
    return null;
  }
  if (norm === "loop") {
    return base.slice(0, 128);
  }
  const suffix = `|${norm}`;
  const maxBase = 128 - suffix.length;
  let trimmedBase = base.length > maxBase ? base.slice(0, Math.max(0, maxBase)) : base;
  if (base.length > maxBase && trimmedBase.lastIndexOf(",") > trimmedBase.lastIndexOf(":")) {
    trimmedBase = trimmedBase.slice(0, trimmedBase.lastIndexOf(","));
  }
  return `${trimmedBase}${suffix}`;
}

// POST /api/exams/:id/tests/avatar - Bulk apply an avatar/animated emoji or playback mode to all mock tests of an exam (Admin)
examRoutes.post("/:id/tests/avatar", requirePermission("manage_exams"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const existing = await db.prepare("SELECT * FROM exams WHERE id = ?").bind(id).first<ExamRow>();
  if (!existing) {
    return c.json({ success: false, error: "Exam not found" }, 404);
  }

  const parsedPayload = await parseAvatarUploadPayload(c);
  if (parsedPayload.error) {
    return c.json({ success: false, error: parsedPayload.error }, 400);
  }
  const { imageBytes, declaredMime, parsedBody } = parsedPayload;
  const rawPlayback =
    parsedBody?.playbackMode !== undefined && parsedBody?.playbackMode !== null
      ? String(parsedBody.playbackMode).trim()
      : String(c.req.header("x-eve-avatar-playback-mode") || "").trim();
  let requestedPlaybackMode: string | null = null;
  if (rawPlayback !== "") {
    const lowerPlayback = rawPlayback.toLowerCase();
    if (!VALID_AVATAR_PLAYBACK_MODES.has(lowerPlayback)) {
      return c.json({ success: false, error: "playbackMode must be 'loop', '1x', '2x', '3x', or 'off'" }, 400);
    }
    requestedPlaybackMode = lowerPlayback;
  }

  const storage = new AssetStorage(c.env);

  let nextAvatarUrl = "";
  let nextAvatarEmoji = "";
  let nextAvatarColor: number | null = null;
  let mode = "emoji";
  let cleanupRef = "";

  const sets: string[] = [];
  const binds: Array<string | number | null> = [];

  if (imageBytes !== null) {
    const detected = detectAvatarImage(imageBytes, declaredMime);
    if (!detected) {
      return c.json({ success: false, error: "Supported avatar formats: JPEG, PNG, WebP, GIF (max 5MB)" }, 400);
    }
    const storagePath = `generated-test-avatars/exam-${id}/${crypto.randomUUID()}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storagePath, imageBytes, detected.mime);
    cleanupRef = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    nextAvatarUrl = buildAvatarProxyUrl(
      `/api/exams/${encodeURIComponent(id)}/tests/avatar`,
      storagePath,
      storedLocation
    );
    nextAvatarEmoji = extractAvatarEmojiFromRequest(c, parsedBody);
    if (requestedPlaybackMode && nextAvatarEmoji) {
      const patched = applyAvatarPlaybackMode(nextAvatarEmoji, requestedPlaybackMode);
      if (patched) nextAvatarEmoji = patched;
    }
    nextAvatarColor = null;
    mode = nextAvatarEmoji ? "animated_emoji" : "image";

    sets.push("avatar_url = ?", "avatar_emoji = ?", "avatar_color = NULL");
    binds.push(nextAvatarUrl, nextAvatarEmoji);
  } else if (parsedBody?.copyFromExam === true) {
    nextAvatarUrl = String(existing.avatar_url || existing.image_url || "").trim();
    nextAvatarEmoji = String(existing.avatar_emoji || "").trim();
    if (requestedPlaybackMode && nextAvatarEmoji) {
      const patched = applyAvatarPlaybackMode(nextAvatarEmoji, requestedPlaybackMode);
      if (patched) nextAvatarEmoji = patched;
    }
    nextAvatarColor = existing.avatar_color !== undefined && existing.avatar_color !== null
      ? Number(existing.avatar_color)
      : null;
    if (!nextAvatarUrl && !nextAvatarEmoji && nextAvatarColor === null) {
      return c.json({ success: false, error: "This exam does not have a custom DP set yet" }, 400);
    }
    mode = "copy_from_exam";
    sets.push("avatar_url = ?", "avatar_emoji = ?", "avatar_color = ?");
    binds.push(nextAvatarUrl, nextAvatarEmoji, nextAvatarColor);
  } else {
    const emojiRaw = typeof parsedBody?.avatarEmoji === "string" ? parsedBody.avatarEmoji.trim() : "";
    if (emojiRaw.length > 128) {
      return c.json({ success: false, error: "avatarEmoji must be 128 characters or fewer" }, 400);
    }
    let hasColorInput = false;
    if (parsedBody?.avatarColor !== undefined && parsedBody.avatarColor !== null && parsedBody.avatarColor !== "") {
      const num = Number(parsedBody.avatarColor);
      if (!Number.isInteger(num) || num < 0 || num > 31) {
        return c.json({ success: false, error: "avatarColor must be an integer between 0 and 31" }, 400);
      }
      nextAvatarColor = num;
      hasColorInput = true;
    }

    if (!emojiRaw && !hasColorInput && requestedPlaybackMode) {
      const { results: testRows } = await db
        .prepare("SELECT id, avatar_emoji FROM generated_tests WHERE exam_id = ?")
        .bind(id)
        .all<{ id: string; avatar_emoji?: string }>();
      const rows = testRows || [];
      const updateStmts: D1PreparedStatement[] = [];
      for (const row of rows) {
        const patched = applyAvatarPlaybackMode(String(row.avatar_emoji || ""), requestedPlaybackMode);
        if (patched !== null) {
          updateStmts.push(
            db.prepare("UPDATE generated_tests SET avatar_emoji = ? WHERE id = ? AND exam_id = ?")
              .bind(patched, row.id, id)
          );
        }
      }
      let updatedCount = 0;
      try {
        if (updateStmts.length > 0) {
          const updateResults = await db.batch(updateStmts);
          for (const res of updateResults) {
            updatedCount += Number(res?.meta?.changes ?? 0);
          }
        }
        const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
          actionType: "EXAM_TESTS_BULK_AVATAR_UPDATED",
          description: `Bulk updated DP animation playback (${requestedPlaybackMode}) on ${updatedCount} animated mock test(s) of '${existing.exam_name}'`,
          targetType: "exam",
          targetId: id,
          metadata: {
            mode: "playback",
            playbackMode: requestedPlaybackMode,
            updatedCount,
            totalTests: rows.length,
          },
        });
        await db.batch([auditStmt]);
      } catch {
        return c.json({ success: false, error: "Could not update mock test DP playback; please retry" }, 500);
      }
      await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
      return c.json({
        success: true,
        data: {
          updatedCount,
          totalTests: rows.length,
          playbackMode: requestedPlaybackMode,
        },
      });
    }

    if (!emojiRaw && nextAvatarColor === null) {
      return c.json({ success: false, error: "Provide copyFromExam, playbackMode, avatar image, avatarEmoji, or avatarColor" }, 400);
    }
    const preserveAvatarUrl = parsedBody?.preserveAvatarUrl === true;
    nextAvatarEmoji = emojiRaw;
    if (requestedPlaybackMode && nextAvatarEmoji) {
      const patched = applyAvatarPlaybackMode(nextAvatarEmoji, requestedPlaybackMode);
      if (patched) nextAvatarEmoji = patched;
    }
    if (!preserveAvatarUrl) {
      sets.push("avatar_url = ''");
    }
    sets.push("avatar_emoji = ?");
    binds.push(nextAvatarEmoji);
    if (!preserveAvatarUrl || parsedBody?.avatarColor !== undefined) {
      sets.push("avatar_color = ?");
      binds.push(nextAvatarColor);
    }
  }

  if (sets.length === 0) {
    if (cleanupRef) {
      try { await storage.deleteFiles([cleanupRef]); } catch {}
    }
    return c.json({ success: false, error: "Nothing to update on mock test avatars" }, 400);
  }

  binds.push(id);
  const updateStmt = db.prepare(`UPDATE generated_tests SET ${sets.join(", ")} WHERE exam_id = ?`).bind(...binds);
  let updatedCount = 0;
  try {
    const updateRes = await updateStmt.run();
    updatedCount = Number(updateRes?.meta?.changes ?? 0);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "EXAM_TESTS_BULK_AVATAR_UPDATED",
      description: `Bulk applied DP (${mode}) to ${updatedCount} mock test(s) of '${existing.exam_name}'`,
      targetType: "exam",
      targetId: id,
      metadata: {
        mode,
        updatedCount,
        avatarEmoji: nextAvatarEmoji,
        avatarColor: nextAvatarColor,
        hasAvatarUrl: Boolean(nextAvatarUrl),
      },
    });
    await db.batch([auditStmt]);
  } catch {
    if (cleanupRef) {
      try { await storage.deleteFiles([cleanupRef]); } catch {}
    }
    return c.json({ success: false, error: "Could not bulk update mock test avatars; please retry" }, 500);
  }

  await purgeEdgeCache(c, ["/api/exams", "/api/generated-tests", `/api/generated-tests?examId=${encodeURIComponent(id)}`]);
  return c.json({
    success: true,
    data: {
      updatedCount,
      avatarUrl: nextAvatarUrl,
      avatarEmoji: nextAvatarEmoji,
      avatarColor: nextAvatarColor,
    },
  });
});
