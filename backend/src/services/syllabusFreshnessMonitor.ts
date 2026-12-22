// ============================================================================
// Pack 21 R3: Always-Latest Daily Syllabus Freshness Monitor & Approval Queue
// Free-tier-safe round-robin checker (1-2 boards/day in scheduled cron):
//   1. Picks the least-recently-checked 1-2 board adapters.
//   2. Diffs live board syllabus listing URLs against stored seen links.
//   3. Downloads new PDFs (<= 2 per run), validates %PDF- <= 15 MB, and runs BLIND
//      officialDocGate classification (rejecting press notes/coaching/training).
//   4. Quarantines new approved candidates as `pending` in `syllabus_pending_updates`
//      + unapproved vault ref and pushes a Telegram admin alert.
//   5. NEVER silently overwrites a live exam's attached syllabus without explicit
//      admin approval via POST /api/admin/ai/syllabus-updates/:id/decision.
// ============================================================================

import { AssetStorage } from "../storage";
import { AuthUser, Env, ExamRow } from "../types";
import { prepareAdminAuditLog, runBatch } from "../util/auditLog";
import { getTableColumns } from "../util/avatarMedia";
import {
  CopilotDeps,
  CopilotError,
  fetchOfficialUrlSafe,
  isAllowlistedOfficialUrl,
  MAX_PDF_BYTES,
  validatePdfBase64,
} from "./adminAiCopilot";
import {
  buildExamSyllabusVaultPath,
  linkOfficialDocumentToTargets,
  lookupOfficialDocumentByHash,
  OfficialAssociationTarget,
  upsertOfficialDocument,
} from "./adminSyllabusCopilot";
import {
  BoardAdapterId,
  getBoardAdapterById,
  listBoardListingPdfs,
  OFFICIAL_BOARD_ADAPTERS,
  OfficialBoardAdapter,
} from "./officialBoardAdapters";
import {
  canonicalBoard,
  checkPreAiDenyList,
  detectKnownSubjects,
  detectPosts,
  extractPaperToken,
  extractQualificationLevel,
  OfficialDocGateResult,
  OfficialPdfClassifierFn,
  runOfficialDocGate,
} from "./officialDocGate";
import { alertPendingSyllabusUpdate } from "./telegramAdminAlerts";

export interface SyllabusPendingUpdateRecord {
  id: string;
  boardId: string;
  boardName: string;
  sourceUrl: string;
  fileName: string;
  sha256: string;
  storageRef: string;
  detectedExamName: string;
  detectedSubject: string;
  detectedPaper: string;
  detectedDepartment: string;
  officialYear: number | null;
  editionLabel: string;
  docType: string;
  status: "pending" | "approved" | "dismissed";
  matchedExamId: string;
  notifiedAt: number | null;
  reviewedAt: number | null;
  reviewedBy: string;
  createdAt: number;
  updatedAt: number;
}

export interface DailyFreshnessCheckResult {
  checkedBoards: Array<{
    boardId: BoardAdapterId;
    boardName: string;
    status: "ok" | "fetch_failed";
    totalLinks: number;
    newLinksDetected: number;
    newPendingQueued: number;
    error?: string;
  }>;
  pendingCreated: SyllabusPendingUpdateRecord[];
  alertsSent: number;
}

const DEFAULT_BOARDS_PER_RUN = 2;
const DEFAULT_MAX_LISTING_PAGES = 2;
const DEFAULT_MAX_NEW_PDFS_PER_RUN = 2;
const MAX_STORED_SEEN_LINKS = 300;
const FRESHNESS_FETCH_TIMEOUT_MS = 8_000;

function formatGatePageRange(pages?: [number, number]): string {
  if (!Array.isArray(pages) || pages.length < 2) return "";
  const [start, end] = pages;
  if (!Number.isFinite(start) || !Number.isFinite(end) || start < 1 || end < start) return "";
  return start === end ? `Page ${start}` : `Pages ${start}-${end}`;
}

function mapPendingUpdateRow(row: any): SyllabusPendingUpdateRecord | null {
  if (!row || !row.id) return null;
  const rawStatus = String(row.status || "pending");
  const status: "pending" | "approved" | "dismissed" =
    rawStatus === "approved" || rawStatus === "dismissed" ? rawStatus : "pending";
  return {
    id: String(row.id),
    boardId: String(row.board_id || ""),
    boardName: String(row.board_name || ""),
    sourceUrl: String(row.source_url || ""),
    fileName: String(row.file_name || ""),
    sha256: String(row.sha256 || ""),
    storageRef: String(row.storage_ref || ""),
    detectedExamName: String(row.detected_exam_name || ""),
    detectedSubject: String(row.detected_subject || ""),
    detectedPaper: String(row.detected_paper || ""),
    detectedDepartment: String(row.detected_department || ""),
    officialYear: row.official_year === null || row.official_year === undefined ? null : Number(row.official_year),
    editionLabel: String(row.edition_label || ""),
    docType: String(row.doc_type || ""),
    status,
    matchedExamId: String(row.matched_exam_id || ""),
    notifiedAt: row.notified_at === null || row.notified_at === undefined ? null : Number(row.notified_at),
    reviewedAt: row.reviewed_at === null || row.reviewed_at === undefined ? null : Number(row.reviewed_at),
    reviewedBy: String(row.reviewed_by || ""),
    createdAt: Number(row.created_at || 0),
    updatedAt: Number(row.updated_at || 0),
  };
}

function parseSeenLinksJson(raw: unknown): string[] {
  if (typeof raw !== "string" || !raw.trim()) return [];
  try {
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.map((v) => String(v || "").trim()).filter(Boolean);
  } catch {
    return [];
  }
}

function deriveDetectedExamName(
  gateRes: OfficialDocGateResult,
  linkTitle: string,
  fileName: string,
  adapterName: string
): string {
  const fromHeading = String(gateRes.page1_heading || gateRes.classification?.page1_heading || "").trim();
  if (fromHeading && fromHeading.length >= 4) return fromHeading.slice(0, 180);
  const fromBoardPost = [
    String(gateRes.board || gateRes.classification?.board || "").trim(),
    String(gateRes.post || gateRes.classification?.post || "").trim(),
  ]
    .filter(Boolean)
    .join(" ")
    .trim();
  if (fromBoardPost && fromBoardPost.length >= 4) return fromBoardPost.slice(0, 180);
  const fromTitle = String(linkTitle || "").replace(/\s+/g, " ").trim();
  if (fromTitle && fromTitle.length >= 4) return fromTitle.slice(0, 180);
  return `${adapterName} ${fileName}`.trim().slice(0, 180);
}

function isGateAcceptedForFreshnessQueue(gateRes: OfficialDocGateResult): boolean {
  if (gateRes.decision === "REJECT") return false;
  if (gateRes.is_original_govt_document === false) return false;
  if (gateRes.has_third_party_branding === true) return false;
  return gateRes.doc_type === "syllabus" || gateRes.doc_type === "notification_with_syllabus";
}

async function suggestMatchingExamId(
  db: D1Database,
  params: {
    detectedExamName: string;
    detectedSubject?: string;
    detectedPaper?: string;
    boardName?: string;
  }
): Promise<string> {
  const queryText = `${params.detectedExamName} ${params.detectedSubject || ""}`.trim().toLowerCase();
  const queryTokens = queryText
    .replace(/[^a-z0-9]+/g, " ")
    .split(/\s+/)
    .filter((t) => t.length >= 3);
  if (queryTokens.length === 0) return "";

  const detectedSubs = detectKnownSubjects(`${params.detectedExamName} ${params.detectedSubject || ""}`);
  const detectedPosts = detectPosts(params.detectedExamName);
  const detectedPaper = extractPaperToken(params.detectedPaper) || extractPaperToken(params.detectedExamName);
  const boardCan = canonicalBoard(params.boardName);

  try {
    const res = await db.prepare("SELECT id, exam_name FROM exams LIMIT 250").all<{ id: string; exam_name?: string }>();
    let bestId = "";
    let bestScore = 0;

    for (const row of res.results || []) {
      const name = String(row.exam_name || "").trim();
      if (!name) continue;
      const lower = name.toLowerCase();
      const rowSubs = detectKnownSubjects(name);
      const rowPosts = detectPosts(name);
      const rowPaper = extractPaperToken(name);

      // Avoid suggesting a clearly mismatched subject/post/paper
      if (detectedSubs.length > 0 && rowSubs.length > 0 && !detectedSubs.some((s) => rowSubs.includes(s))) {
        continue;
      }
      if (detectedPosts.length > 0 && rowPosts.length > 0 && !detectedPosts.some((p) => rowPosts.includes(p))) {
        continue;
      }
      if (detectedPaper && rowPaper && detectedPaper !== rowPaper) {
        continue;
      }

      let hits = 0;
      for (const tok of queryTokens) {
        if (lower.includes(tok)) hits += 1;
      }
      if (boardCan && canonicalBoard(name) === boardCan) hits += 1;
      if (hits > bestScore && hits >= 2) {
        bestScore = hits;
        bestId = String(row.id);
      }
    }
    return bestId;
  } catch {
    return "";
  }
}

export async function selectBoardsForFreshnessRun(
  db: D1Database,
  opts?: { boardId?: BoardAdapterId; boardsPerRun?: number }
): Promise<OfficialBoardAdapter[]> {
  if (opts?.boardId) {
    const specific = getBoardAdapterById(opts.boardId);
    return specific ? [specific] : [];
  }
  const limit = Math.max(1, Math.min(2, opts?.boardsPerRun ?? DEFAULT_BOARDS_PER_RUN));
  const stateMap = new Map<string, number>();
  try {
    const rows = await db
      .prepare("SELECT board_id, last_checked_at FROM syllabus_freshness_state")
      .all<{ board_id: string; last_checked_at: number }>();
    for (const r of rows.results || []) {
      stateMap.set(String(r.board_id), Number(r.last_checked_at || 0));
    }
  } catch {
    // Table may not exist in older mocked schemas
  }

  return OFFICIAL_BOARD_ADAPTERS.map((adapter, idx) => ({
    adapter,
    idx,
    lastChecked: stateMap.get(adapter.id) ?? 0,
  }))
    .sort((a, b) => (a.lastChecked !== b.lastChecked ? a.lastChecked - b.lastChecked : a.idx - b.idx))
    .slice(0, limit)
    .map((entry) => entry.adapter);
}

export async function runDailySyllabusFreshnessCheck(
  env: Env,
  nowMs: number = Date.now(),
  opts?: {
    boardId?: BoardAdapterId;
    boardsPerRun?: number;
    maxListingPagesPerBoard?: number;
    maxNewPdfsPerRun?: number;
    fetchImpl?: typeof fetch;
    classifier?: OfficialPdfClassifierFn;
  }
): Promise<DailyFreshnessCheckResult> {
  const db = env.DB;
  if (!db) {
    return { checkedBoards: [], pendingCreated: [], alertsSent: 0 };
  }
  const fetchImpl = opts?.fetchImpl ?? fetch;
  const maxListingPages = Math.max(1, Math.min(3, opts?.maxListingPagesPerBoard ?? DEFAULT_MAX_LISTING_PAGES));
  let remainingPdfBudget = Math.max(1, Math.min(3, opts?.maxNewPdfsPerRun ?? DEFAULT_MAX_NEW_PDFS_PER_RUN));

  const boards = await selectBoardsForFreshnessRun(db, {
    boardId: opts?.boardId,
    boardsPerRun: opts?.boardsPerRun,
  });

  const checkedBoards: DailyFreshnessCheckResult["checkedBoards"] = [];
  const pendingCreated: SyllabusPendingUpdateRecord[] = [];
  let alertsSent = 0;

  for (const adapter of boards) {
    const prevRow = await db
      .prepare("SELECT last_links_json FROM syllabus_freshness_state WHERE board_id = ? LIMIT 1")
      .bind(adapter.id)
      .first<{ last_links_json?: string }>()
      .catch(() => null);
    const prevLinks = parseSeenLinksJson(prevRow?.last_links_json);
    const prevSet = new Set(prevLinks);

    const listing = await listBoardListingPdfs({
      adapter,
      fetchImpl,
      timeoutMs: FRESHNESS_FETCH_TIMEOUT_MS,
      maxListingPages,
    });

    if (!listing.ok) {
      await db
        .prepare(
          `INSERT INTO syllabus_freshness_state (board_id, last_checked_at, last_status, last_links_json, last_error, updated_at)
           VALUES (?, ?, 'fetch_failed', ?, ?, ?)
           ON CONFLICT(board_id) DO UPDATE SET
             last_checked_at = excluded.last_checked_at,
             last_status = excluded.last_status,
             last_error = excluded.last_error,
             updated_at = excluded.updated_at`
        )
        .bind(adapter.id, nowMs, JSON.stringify(prevLinks), listing.failureReason || "network_error", nowMs)
        .run()
        .catch(() => {});

      checkedBoards.push({
        boardId: adapter.id,
        boardName: adapter.displayName,
        status: "fetch_failed",
        totalLinks: 0,
        newLinksDetected: 0,
        newPendingQueued: 0,
        error: listing.failureReason || "network_error",
      });
      continue;
    }

    const unseenLinks = listing.links.filter((l) => !prevSet.has(l.url));
    let queuedForBoard = 0;

    for (const link of unseenLinks) {
      if (remainingPdfBudget <= 0) break;

      const preDeny = checkPreAiDenyList({
        url: link.url,
        fileName: link.fileName,
        linkText: link.title,
      });
      if (preDeny.denied) continue;

      // Skip URLs already known in official_documents or syllabus_pending_updates
      const existingPending = await db
        .prepare("SELECT id FROM syllabus_pending_updates WHERE source_url = ? LIMIT 1")
        .bind(link.url)
        .first<{ id: string }>()
        .catch(() => null);
      if (existingPending) continue;

      const existingVaultByUrl = await db
        .prepare("SELECT id, approved_at, revoked_at FROM official_documents WHERE source_url = ? LIMIT 1")
        .bind(link.url)
        .first<{ id: string; approved_at?: number | null; revoked_at?: number | null }>()
        .catch(() => null);
      if (existingVaultByUrl && (existingVaultByUrl.approved_at || existingVaultByUrl.revoked_at)) continue;

      remainingPdfBudget -= 1;

      try {
        const fetched = await fetchOfficialUrlSafe(link.url, fetchImpl, FRESHNESS_FETCH_TIMEOUT_MS);
        if (fetched.kind !== "pdf" || !fetched.pdfBase64 || !isAllowlistedOfficialUrl(fetched.finalUrl)) {
          continue;
        }
        const validated = await validatePdfBase64(fetched.pdfBase64);
        if (validated.bytes.byteLength > MAX_PDF_BYTES) continue;

        const existingHashDoc = await lookupOfficialDocumentByHash(db, validated.sha256);
        if (existingHashDoc && existingHashDoc.approvedAt && !existingHashDoc.revokedAt) {
          continue;
        }
        const existingPendingHash = await db
          .prepare("SELECT id FROM syllabus_pending_updates WHERE sha256 = ? AND status = 'pending' LIMIT 1")
          .bind(validated.sha256)
          .first<{ id: string }>()
          .catch(() => null);
        if (existingPendingHash) continue;

        const targetHintName = `${link.title || ""} ${link.fileName || ""}`.trim() || adapter.displayName;
        const gateRes = await runOfficialDocGate({
          env,
          pdfBytes: validated.bytes,
          targetExam: {
            examName: targetHintName,
            boardName: adapter.displayName,
            officialYear: link.cycleYear || null,
          },
          sourceUrl: fetched.finalUrl,
          fileName: link.fileName,
          fetchImpl,
          nowMs,
          classifier: opts?.classifier,
        });

        if (!isGateAcceptedForFreshnessQueue(gateRes)) {
          continue;
        }

        const detectedExamName = deriveDetectedExamName(
          gateRes,
          link.title,
          link.fileName,
          adapter.displayName
        );
        const { vaultPath } = buildExamSyllabusVaultPath(detectedExamName || link.fileName, validated.sha256);
        let quarantinedStorageRef = existingHashDoc?.storageRef || "";
        if (!quarantinedStorageRef) {
          const storage = new AssetStorage(env);
          const buf = validated.bytes.buffer.slice(
            validated.bytes.byteOffset,
            validated.bytes.byteOffset + validated.bytes.byteLength
          ) as ArrayBuffer;
          const storedLocation = await storage.uploadFile(vaultPath, buf, "application/pdf");
          quarantinedStorageRef = storedLocation.startsWith("tg:") ? storedLocation : vaultPath;
        }

        // Quarantine in official_documents with approvedAt = NULL so it is NEVER active until admin approves!
        const doc = await upsertOfficialDocument(db, {
          sha256: validated.sha256,
          storageRef: quarantinedStorageRef,
          fileName: link.fileName || "official-syllabus.pdf",
          fileSizeBytes: validated.bytes.byteLength,
          boardName: gateRes.board || adapter.displayName,
          examName: detectedExamName,
          officialYear: gateRes.cycle_year ?? (link.cycleYear || null),
          sourceUrl: fetched.finalUrl,
          captureMethod: "worker_fetch",
          verificationStatus: "admin_uploaded",
          syllabusPageRange: formatGatePageRange(gateRes.syllabus_pages),
          docType: gateRes.doc_type || "syllabus",
          verifyJson: JSON.stringify(gateRes.classification || gateRes),
          verifierVersion: gateRes.verifierVersion,
          approvedAt: null,
          revokedAt: null,
          revokeReason: "",
          editionLabel: gateRes.cycle_year
            ? String(gateRes.cycle_year)
            : link.cycleYear
              ? String(link.cycleYear)
              : "",
          department: gateRes.department || "",
          subject: gateRes.subject || "",
          paper: gateRes.paper || "",
          nowMs,
        });

        const matchedExamId = await suggestMatchingExamId(db, {
          detectedExamName,
          detectedSubject: gateRes.subject || "",
          detectedPaper: gateRes.paper || "",
          boardName: gateRes.board || adapter.displayName,
        });

        const updateId = `supd_${validated.sha256.slice(0, 12)}_${nowMs.toString(36)}`;
        const officialYearVal = gateRes.cycle_year ?? (link.cycleYear || null);
        const editionLabel = officialYearVal ? String(officialYearVal) : "";

        await db
          .prepare(
            `INSERT INTO syllabus_pending_updates (
               id, board_id, board_name, source_url, file_name, sha256, storage_ref,
               detected_exam_name, detected_subject, detected_paper, detected_department,
               official_year, edition_label, doc_type, verify_json,
               status, matched_exam_id, notified_at, reviewed_at, reviewed_by, created_at, updated_at
             ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?, NULL, '', ?, ?)
             ON CONFLICT(source_url) DO NOTHING`
          )
          .bind(
            updateId,
            adapter.id,
            adapter.displayName,
            fetched.finalUrl,
            doc?.fileName || link.fileName || "official-syllabus.pdf",
            validated.sha256,
            doc?.storageRef || vaultPath,
            detectedExamName,
            gateRes.subject || "",
            gateRes.paper || "",
            gateRes.department || "",
            officialYearVal,
            editionLabel,
            gateRes.doc_type || "syllabus",
            JSON.stringify(gateRes.classification || gateRes),
            matchedExamId,
            nowMs,
            nowMs,
            nowMs
          )
          .run();

        const createdRow = await db
          .prepare("SELECT * FROM syllabus_pending_updates WHERE source_url = ? LIMIT 1")
          .bind(fetched.finalUrl)
          .first();
        const mapped = mapPendingUpdateRow(createdRow);
        if (mapped && mapped.status === "pending") {
          pendingCreated.push(mapped);
          queuedForBoard += 1;

          await alertPendingSyllabusUpdate(
            env,
            {
              updateId: mapped.id,
              boardName: mapped.boardName,
              examName: mapped.detectedExamName,
              subject: mapped.detectedSubject,
              paper: mapped.detectedPaper,
              department: mapped.detectedDepartment,
              officialYear: mapped.officialYear,
              fileName: mapped.fileName,
              sourceUrl: mapped.sourceUrl,
              matchedExamId: mapped.matchedExamId,
            },
            fetchImpl
          ).catch(() => {});
          alertsSent += 1;
        }
      } catch {
        // Individual PDF failure never aborts the cron board run
        continue;
      }
    }

    const updatedLinks = Array.from(new Set([...listing.links.map((l) => l.url), ...prevLinks])).slice(
      0,
      MAX_STORED_SEEN_LINKS
    );

    await db
      .prepare(
        `INSERT INTO syllabus_freshness_state (board_id, last_checked_at, last_status, last_links_json, last_error, updated_at)
         VALUES (?, ?, 'ok', ?, '', ?)
         ON CONFLICT(board_id) DO UPDATE SET
           last_checked_at = excluded.last_checked_at,
           last_status = 'ok',
           last_links_json = excluded.last_links_json,
           last_error = '',
           updated_at = excluded.updated_at`
      )
      .bind(adapter.id, nowMs, JSON.stringify(updatedLinks), nowMs)
      .run()
      .catch(() => {});

    checkedBoards.push({
      boardId: adapter.id,
      boardName: adapter.displayName,
      status: "ok",
      totalLinks: listing.links.length,
      newLinksDetected: unseenLinks.length,
      newPendingQueued: queuedForBoard,
    });
  }

  return {
    checkedBoards,
    pendingCreated,
    alertsSent,
  };
}

export async function listPendingSyllabusUpdates(
  db: D1Database | undefined,
  opts?: {
    status?: "pending" | "approved" | "dismissed" | "all";
    boardId?: string;
    limit?: number;
  }
): Promise<SyllabusPendingUpdateRecord[]> {
  if (!db) return [];
  const limit = Math.max(1, Math.min(100, opts?.limit ?? 50));
  const where: string[] = [];
  const binds: (string | number)[] = [];
  if (opts?.status && opts.status !== "all") {
    where.push("status = ?");
    binds.push(opts.status);
  }
  if (opts?.boardId) {
    where.push("board_id = ?");
    binds.push(opts.boardId);
  }
  const sql = `SELECT * FROM syllabus_pending_updates ${
    where.length > 0 ? `WHERE ${where.join(" AND ")}` : ""
  } ORDER BY created_at DESC LIMIT ?`;
  binds.push(limit);

  const res = await db.prepare(sql).bind(...binds).all();
  const out: SyllabusPendingUpdateRecord[] = [];
  for (const r of res.results || []) {
    const mapped = mapPendingUpdateRow(r);
    if (mapped) out.push(mapped);
  }
  return out;
}

export async function decidePendingSyllabusUpdate(
  db: D1Database,
  user: AuthUser,
  updateId: string,
  input: {
    decision: "approve" | "dismiss";
    examId?: string;
    attachToExam?: boolean;
    examName?: string;
    subject?: string;
    paper?: string;
    department?: string;
  },
  deps?: CopilotDeps
): Promise<{
  update: SyllabusPendingUpdateRecord;
  attachedExamId: string | null;
}> {
  const nowMs = deps?.now ? deps.now() : Date.now();
  const row = await db
    .prepare("SELECT * FROM syllabus_pending_updates WHERE id = ? LIMIT 1")
    .bind(updateId)
    .first();
  const existing = mapPendingUpdateRow(row);
  if (!existing) {
    throw new CopilotError(404, "UPDATE_NOT_FOUND", "Pending syllabus update not found.");
  }
  if (existing.status !== "pending") {
    throw new CopilotError(400, "UPDATE_ALREADY_DECIDED", `Pending update already ${existing.status}.`);
  }

  const reviewer = String(user?.email || "admin@eve.app").trim().toLowerCase();

  if (input.decision === "dismiss") {
    const dismissStmt = db
      .prepare(
        `UPDATE syllabus_pending_updates
         SET status = 'dismissed', reviewed_at = ?, reviewed_by = ?, updated_at = ?
         WHERE id = ?`
      )
      .bind(nowMs, reviewer, nowMs, existing.id);

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "SYLLABUS_UPDATE_DISMISSED",
      description: `Dismissed pending syllabus update '${existing.fileName}' (${existing.boardName})`,
      targetType: "syllabus_update",
      targetId: existing.id,
      metadata: { sourceUrl: existing.sourceUrl, sha256: existing.sha256 },
      source: "server",
    });

    await runBatch(db, [dismissStmt, auditStmt]);
    const refreshed = await db
      .prepare("SELECT * FROM syllabus_pending_updates WHERE id = ? LIMIT 1")
      .bind(existing.id)
      .first();
    return { update: mapPendingUpdateRow(refreshed) || { ...existing, status: "dismissed" }, attachedExamId: null };
  }

  // Approval path: promote official_documents row to approved verified_official & link/supersede editions
  const targetExamId = String(input.examId || existing.matchedExamId || "").trim();
  const examRow = targetExamId
    ? await db.prepare("SELECT * FROM exams WHERE id = ? LIMIT 1").bind(targetExamId).first<ExamRow>()
    : null;

  const targetExamName = String(input.examName || examRow?.exam_name || existing.detectedExamName).trim();
  const targetSubject = String(input.subject || existing.detectedSubject).trim();
  const targetPaper = String(input.paper || existing.detectedPaper).trim();
  const targetDept = String(input.department || existing.detectedDepartment).trim();

  const docRow = await lookupOfficialDocumentByHash(db, existing.sha256);
  const canVerifyOfficial = Boolean(existing.sourceUrl && isAllowlistedOfficialUrl(existing.sourceUrl));

  await db
    .prepare(
      `UPDATE official_documents
       SET approved_at = ?,
           revoked_at = NULL,
           revoke_reason = '',
           is_latest = 1,
           verification_status = ?,
           exam_name = CASE WHEN ? != '' THEN ? ELSE exam_name END,
           department = CASE WHEN ? != '' THEN ? ELSE department END,
           subject = CASE WHEN ? != '' THEN ? ELSE subject END,
           paper = CASE WHEN ? != '' THEN ? ELSE paper END,
           updated_at = ?
       WHERE sha256 = ?`
    )
    .bind(
      nowMs,
      canVerifyOfficial ? "verified_official" : "admin_uploaded",
      targetExamName,
      targetExamName,
      targetDept,
      targetDept,
      targetSubject,
      targetSubject,
      targetPaper,
      targetPaper,
      nowMs,
      existing.sha256
    )
    .run();

  if (docRow) {
    const target: OfficialAssociationTarget = {
      examId: examRow?.id || targetExamId || undefined,
      examName: targetExamName,
      boardName: existing.boardName,
      department: targetDept,
      subject: targetSubject,
      paper: targetPaper,
      level: extractQualificationLevel(targetExamName),
      post: detectPosts(targetExamName)[0] || "",
    };
    await linkOfficialDocumentToTargets(db, {
      documentId: docRow.id,
      targets: [target],
      officialYear: existing.officialYear,
      approvedAt: nowMs,
      nowMs,
    });
  }

  const stmts: D1PreparedStatement[] = [
    db
      .prepare(
        `UPDATE syllabus_pending_updates
         SET status = 'approved',
             matched_exam_id = CASE WHEN ? != '' THEN ? ELSE matched_exam_id END,
             reviewed_at = ?,
             reviewed_by = ?,
             updated_at = ?
         WHERE id = ?`
      )
      .bind(targetExamId, targetExamId, nowMs, reviewer, nowMs, existing.id),
  ];

  let attachedExamId: string | null = null;
  if (examRow && input.attachToExam !== false && existing.storageRef) {
    const examCols = await getTableColumns(db, "exams");
    const sets: string[] = [];
    const binds: (string | number)[] = [];
    const nextUrl = `/api/exams/${encodeURIComponent(examRow.id)}/syllabus?k=${encodeURIComponent(existing.storageRef)}&v=${nowMs}`;
    if (examCols.has("syllabus_url")) {
      sets.push("syllabus_url = ?");
      binds.push(nextUrl);
    }
    if (examCols.has("syllabus_file_name")) {
      sets.push("syllabus_file_name = ?");
      binds.push(existing.fileName);
    }
    if (examCols.has("syllabus_size_bytes") && docRow?.fileSizeBytes) {
      sets.push("syllabus_size_bytes = ?");
      binds.push(docRow.fileSizeBytes);
    }
    if (examCols.has("syllabus_uploaded_at")) {
      sets.push("syllabus_uploaded_at = ?");
      binds.push(nowMs);
    }
    if (examCols.has("official_syllabus_url") && existing.sourceUrl) {
      sets.push("official_syllabus_url = ?");
      binds.push(existing.sourceUrl);
    }
    if (examCols.has("syllabus_hash")) {
      sets.push("syllabus_hash = ?");
      binds.push(existing.sha256);
    }
    if (examCols.has("syllabus_checked_at")) {
      sets.push("syllabus_checked_at = ?");
      binds.push(nowMs);
    }
    if (sets.length > 0) {
      stmts.push(db.prepare(`UPDATE exams SET ${sets.join(", ")} WHERE id = ?`).bind(...binds, examRow.id));
      attachedExamId = examRow.id;
    }
  }

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "SYLLABUS_UPDATE_APPROVED",
    description: `Approved pending syllabus update '${existing.fileName}' (${existing.boardName})${attachedExamId ? ` and attached to exam '${attachedExamId}'` : ""}`,
    targetType: "syllabus_update",
    targetId: existing.id,
    metadata: {
      sourceUrl: existing.sourceUrl,
      sha256: existing.sha256,
      attachedExamId,
    },
    source: "server",
  });
  stmts.push(auditStmt);

  await runBatch(db, stmts);

  const refreshed = await db
    .prepare("SELECT * FROM syllabus_pending_updates WHERE id = ? LIMIT 1")
    .bind(existing.id)
    .first();
  return {
    update: mapPendingUpdateRow(refreshed) || { ...existing, status: "approved" },
    attachedExamId,
  };
}
