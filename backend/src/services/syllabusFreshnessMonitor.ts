// ============================================================================
// Historical Syllabus Updates Compatibility Service
// Automated daily discovery cron & board scraping have been retired (Phase 1 / Mission 3).
// Preserves read/decision APIs for historical `syllabus_pending_updates` records:
//   - GET /api/admin/ai/syllabus-updates
//   - POST /api/admin/ai/syllabus-updates/:id/decision
// ============================================================================

import { AuthUser, ExamRow } from "../types";
import { prepareAdminAuditLog, runBatch } from "../util/auditLog";
import { getTableColumns } from "../util/avatarMedia";
import {
  CopilotDeps,
  CopilotError,
  isAllowlistedOfficialUrl,
} from "./adminAiCopilot";
import {
  checkScopedDocumentCompatibility,
  linkOfficialDocumentToTargets,
  lookupOfficialDocumentByHash,
  OfficialAssociationTarget,
} from "./adminSyllabusCopilot";
import {
  detectPosts,
  extractQualificationLevel,
} from "./officialDocGate";
import { syncCatalogEligibilityForDocument } from "./officialExamCatalog";
import { hasEligibleLocalProof, LOCAL_VERIFIER_VERSION } from "./officialSyllabusVerification";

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
  if (!docRow || !hasEligibleLocalProof(docRow.verifierVersion, docRow.verifyJson, docRow.sha256, docRow.sourceUrl) || docRow.revokedAt) {
    throw new CopilotError(400, "PDF_REVERIFICATION_REQUIRED", "Pending syllabus requires current independent verification.");
  }
  if (
    docRow.verifierVersion === LOCAL_VERIFIER_VERSION &&
    !checkScopedDocumentCompatibility(docRow, {
      examName: targetExamName,
      subject: targetSubject,
      paper: targetPaper,
      department: targetDept,
      officialYear: existing.officialYear,
    }).compatible
  ) {
    throw new CopilotError(400, "SCOPED_VERIFICATION_MISMATCH", "Pending syllabus does not cover the selected examination.");
  }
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

  if (docRow?.id) {
    try {
      await syncCatalogEligibilityForDocument(db, docRow.id, nowMs);
    } catch (err) {
      console.warn("Catalog eligibility sync failed after freshness approval", {
        docId: docRow.id,
        err: err instanceof Error ? err.message : String(err),
      });
    }
  }

  const refreshed = await db
    .prepare("SELECT * FROM syllabus_pending_updates WHERE id = ? LIMIT 1")
    .bind(existing.id)
    .first();
  return {
    update: mapPendingUpdateRow(refreshed) || { ...existing, status: "approved" },
    attachedExamId,
  };
}
