// ============================================================================
// Mission EVE-2026-01 (R3): Unified Syllabus Attachment Lifecycle Service
// Shared by REST upload (exams.ts), Telegram Mini App, Telegram Webhook, and
// syllabusFreshnessMonitor.ts to guarantee canonical metadata parity, atomic
// link replacement, safe Vault retention (zero physical deleteMessage), and
// durable Vault operation receipts.
// ============================================================================

import { parseCanonicalStorageRef } from "../storage";
import { AuthUser, Env, ExamRow } from "../types";
import { prepareAdminAuditLog } from "../util/auditLog";
import { getTableColumns } from "../util/avatarMedia";
import { computeStoredSyllabusHash } from "../util/syllabusSync";
import {
  buildOfficialAssociationScope,
  checkScopedDocumentCompatibility,
  computeEditionRank,
  extractCleanManualSyllabusOutline,
  extractSyllabusStorageRef,
  isApprovedOfficialDocument,
  isReviewedUnverifiedDocument,
  OfficialCaptureMethod,
  OfficialDocVerificationStatus,
  OfficialDocumentRecord,
  PaperRole,
  SyllabusUnit,
} from "./adminSyllabusCopilot";
import { invalidateBlueprintsForExam } from "./examGenerationBlueprint";
import { retainSyllabusMedia } from "./mediaCleanup";
import { bindReviewVerifyJsonToExamId } from "./syllabusReviewPolicy";
import {
  buildVaultIdempotencyKey,
  recordVaultOperationReceipt,
  updateVaultOperationReceiptStatus,
  VaultOperationStatus,
} from "./vaultOperationReceipts";

export interface ExamAttachmentLinkTarget {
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
}

export function buildExamSyllabusUrl(examId: string, storageRef: string, versionMs: number): string {
  return `/api/exams/${encodeURIComponent(examId)}/syllabus?k=${encodeURIComponent(storageRef)}&v=${versionMs}`;
}

export function computeNextSyllabusUploadVersion(existingUploadedAt: unknown, nowMs: number = Date.now()): number {
  return Math.max(nowMs, Number(existingUploadedAt || 0) + 1);
}

/** Shared create/edit/upload attachment association, optionally gated by an audit witness. */
export function buildExamAttachmentLinkStmt(
  db: D1Database,
  linkCols: Set<string>,
  nowMs: number,
  doc: OfficialDocumentRecord,
  target: ExamAttachmentLinkTarget,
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
  // Client-supplied custom page ranges, manual uploads, and reviewed per-link attachments
  // never establish verified_official (even when SHA-deduplicated with a verified_official row).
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
      : target.captureMethod === "webview_capture"
        ? "webview_capture"
        : target.captureMethod ||
          (doc.captureMethod === "worker_fetch" && target.forceAdminUploaded ? "admin_upload" : doc.captureMethod);
  const linkVerifyJson =
    linkVerStatus === "verified_official"
      ? doc.verifyJson
      : bindReviewVerifyJsonToExamId(target.reviewVerifyJson || "", scope.examId);
  const linkPageRange = compat.hasCustomUnverifiedPageRange
    ? target.pageRange || ""
    : doc.syllabusPageRange || target.pageRange || "";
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
        linkId,
        doc.id,
        scope.examId,
        scope.examKey,
        scope.boardKey,
        scope.postKey,
        scope.departmentKey,
        scope.subjectKey,
        scope.paperKey,
        scope.levelKey,
        scope.stageKey,
        scope.paperRole,
        effYear ?? 0,
        linkPageRange,
        target.sectionLabel || "",
        linkVerifyJson,
        linkVerStatus,
        linkCaptureMethod,
        target.sourceUrl || doc.sourceUrl,
        target.fileName || doc.fileName,
        effYear,
        rank,
        nowMs,
        nowMs,
        ...guardBinds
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
        linkId,
        doc.id,
        scope.examId,
        scope.examKey,
        scope.boardKey,
        scope.postKey,
        scope.departmentKey,
        scope.subjectKey,
        scope.paperKey,
        scope.levelKey,
        scope.stageKey,
        scope.paperRole,
        linkPageRange,
        target.sectionLabel || "",
        linkVerifyJson,
        linkVerStatus,
        linkCaptureMethod,
        target.sourceUrl || doc.sourceUrl,
        target.fileName || doc.fileName,
        effYear,
        rank,
        nowMs,
        nowMs,
        ...guardBinds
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
      linkId,
      doc.id,
      scope.examId,
      scope.examKey,
      scope.boardKey,
      scope.postKey,
      scope.departmentKey,
      scope.subjectKey,
      scope.paperKey,
      scope.levelKey,
      effYear,
      rank,
      nowMs,
      nowMs,
      ...guardBinds
    );
}

export async function buildClearExamAttachmentStatements(
  db: D1Database,
  id: string,
  auditId: string,
  nowMs: number
): Promise<D1PreparedStatement[]> {
  const linkCols = await getTableColumns(db, "official_document_links");
  if (!linkCols.size) return [];
  const guard = "EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)";
  return [
    db
      .prepare(
        `UPDATE official_document_links SET is_latest=0, superseded_at=?,
         superseded_by_doc_id='', updated_at=? WHERE exam_id=? AND is_latest=1 AND ${guard}`
      )
      .bind(nowMs, nowMs, id, auditId),
    db
      .prepare(
        `UPDATE official_documents SET is_latest=0, superseded_at=?, superseded_by_doc_id='', updated_at=?
         WHERE ${guard} AND id IN (SELECT document_id FROM official_document_links WHERE exam_id=?
           AND is_latest=0 AND superseded_at=? AND superseded_by_doc_id='')
         AND NOT EXISTS (SELECT 1 FROM official_document_links l WHERE l.document_id=official_documents.id AND l.is_latest=1)`
      )
      .bind(nowMs, nowMs, auditId, id, nowMs),
  ];
}

export async function buildReplaceExamAttachmentStatements(
  db: D1Database,
  id: string,
  auditId: string,
  nowMs: number,
  previousUrl: string,
  doc: OfficialDocumentRecord,
  target: ExamAttachmentLinkTarget
): Promise<D1PreparedStatement[]> {
  const linkCols = await getTableColumns(db, "official_document_links");
  const link = buildExamAttachmentLinkStmt(db, linkCols, nowMs, doc, target, auditId);
  if (!link) throw new Error("Official attachment link schema unavailable");
  const guard = "EXISTS (SELECT 1 FROM admin_audit_log WHERE id = ?)";
  const previousRef = extractSyllabusStorageRef(previousUrl);
  const parsedPrev = parseCanonicalStorageRef(previousRef);
  const prevMatchClauses = ["document_id = ?"];
  const prevMatchBinds: (string | number)[] = [doc.id];
  if (previousRef) {
    prevMatchClauses.push("document_id IN (SELECT id FROM official_documents WHERE storage_ref = ?)");
    prevMatchBinds.push(previousRef);
  }
  if (parsedPrev.kind === "telegram") {
    if (parsedPrev.messageId) {
      prevMatchClauses.push(
        "document_id IN (SELECT id FROM official_documents WHERE vault_message_id = ? OR storage_ref LIKE ?)"
      );
      prevMatchBinds.push(parsedPrev.messageId, `tg:${parsedPrev.messageId}:%`);
    }
    if (parsedPrev.fileId) {
      prevMatchClauses.push(
        "document_id IN (SELECT id FROM official_documents WHERE vault_file_id = ? OR storage_ref = ?)"
      );
      prevMatchBinds.push(parsedPrev.fileId, `tg:${parsedPrev.fileId}`);
    }
  }
  // Retire the former primary (including legacy/alternate canonical Telegram refs for the same asset)
  // and replace any association for the same bytes; independent alternate-paper associations remain available.
  return [
    db
      .prepare(
        `UPDATE official_document_links SET is_latest=0, superseded_at=?, superseded_by_doc_id=?, updated_at=?
         WHERE exam_id=? AND is_latest=1 AND ${guard}
           AND (${prevMatchClauses.join(" OR ")})`
      )
      .bind(nowMs, doc.id, nowMs, id, auditId, ...prevMatchBinds),
    link,
    db
      .prepare(
        `UPDATE official_documents SET is_latest=1, superseded_at=NULL, superseded_by_doc_id=''
         WHERE id=? AND revoked_at IS NULL AND ${guard}`
      )
      .bind(doc.id, auditId),
    db
      .prepare(
        `UPDATE official_documents SET is_latest=0, superseded_at=?, superseded_by_doc_id=?, updated_at=?
         WHERE id != ? AND ${guard}
           AND id IN (SELECT document_id FROM official_document_links WHERE exam_id=? AND is_latest=0
             AND superseded_at=? AND superseded_by_doc_id=?)
           AND NOT EXISTS (SELECT 1 FROM official_document_links l WHERE l.document_id=official_documents.id AND l.is_latest=1)`
      )
      .bind(nowMs, doc.id, nowMs, doc.id, auditId, id, nowMs, doc.id),
  ];
}

export interface AttachSyllabusParams {
  exam: ExamRow;
  attachedDoc: OfficialDocumentRecord;
  canonicalStorageRef?: string;
  losingStorageRef?: string;
  fileName: string;
  fileSizeBytes: number;
  pdfSha256: string;
  pdfBytes?: Uint8Array;
  sourceUrl?: string;
  boardName?: string;
  post?: string;
  department?: string;
  subject?: string;
  paper?: string;
  paperRole?: PaperRole;
  stage?: string;
  level?: string;
  officialYear?: number | null;
  syllabusPageRange?: string;
  sectionLabel?: string;
  captureMethod: OfficialCaptureMethod;
  verificationStatus: OfficialDocVerificationStatus;
  officialVerified: boolean;
  forceAdminUploaded?: boolean;
  reviewVerifyJson?: string;
  syllabusCheckedAt?: number;
  auditActionType?: string;
  auditDescription?: string;
  auditMetadata?: Record<string, unknown>;
  extraStatements?: D1PreparedStatement[];
  /** Optional witness-gated extra statements executed only if the exam update + audit log succeed. */
  buildExtraStatements?: (auditId: string) => D1PreparedStatement[];
  idempotencyKey?: string;
  requestId?: string | null;
  nowMs?: number;
  /** Skip link replacement only if caller explicitly manages links in extraStatements. */
  skipLinkReplacement?: boolean;
}

export interface AttachSyllabusSuccessData {
  syllabusUrl: string;
  syllabusFileName: string;
  syllabusSizeBytes: number;
  syllabusUploadedAt: number;
  syllabusOutline: string;
  syllabusOutlineStatus: "extracted" | "unavailable";
  syllabusOutlinePages: string;
  syllabusOutlineHash?: string;
  units: SyllabusUnit[];
  syllabusHash: string;
  officialSyllabusUrl: string;
  verificationStatus: OfficialDocVerificationStatus;
  officialVerified: boolean;
  captureMethod: OfficialCaptureMethod;
  syllabusPageRange: string;
  sha256: string;
  operationId: string | null;
  receiptStatus: VaultOperationStatus;
}

export type AttachSyllabusResult =
  | { ok: true; duplicate: boolean; data: AttachSyllabusSuccessData }
  | {
      ok: false;
      status: number;
      code: string;
      error: string;
      operationId: string | null;
      receiptStatus: VaultOperationStatus;
    };

/**
 * Atomically attaches/replaces a syllabus PDF on an exam with full canonical metadata parity:
 * syllabus_url, syllabus_file_name, syllabus_size_bytes, syllabus_uploaded_at (monotonic),
 * syllabus_hash (byte SHA-256), official_syllabus_url, conditional syllabus_outline (never
 * overwriting an existing manual outline), marking_rules_json.officialVerified, atomic
 * official_document_links replacement, blueprint invalidation, safe Vault retention,
 * and durable vault_operation_receipts.
 */
export async function attachSyllabusToExam(
  env: Env,
  db: D1Database,
  actor: AuthUser,
  params: AttachSyllabusParams
): Promise<AttachSyllabusResult> {
  const exam = params.exam;
  const attachedDoc = params.attachedDoc;
  const canonicalRef = String(params.canonicalStorageRef || attachedDoc.storageRef || "").trim();
  const previousUrl = String(exam.syllabus_url || "");
  const previousRef = extractSyllabusStorageRef(previousUrl);
  const uploadedAt = computeNextSyllabusUploadVersion(exam.syllabus_uploaded_at, params.nowMs ?? Date.now());
  const sourceUrl = String(params.sourceUrl || "").trim();
  const resolvedPageRange = String(params.syllabusPageRange || "").trim();
  const pdfSha256 = String(params.pdfSha256 || attachedDoc.sha256 || "").trim().toLowerCase();
  const fileSizeBytes = Number(params.fileSizeBytes || attachedDoc.fileSizeBytes || 0);
  const fileName = String(params.fileName || attachedDoc.fileName || "syllabus.pdf").trim();
  const operation = previousUrl ? "REPLACE" : "UPLOAD";
  const actorUid = String(actor?.uid || actor?.email || "system");

  const idempotencyKey =
    params.idempotencyKey ||
    (await buildVaultIdempotencyKey({
      operation,
      actorUid,
      examId: exam.id,
      pdfSha256,
      ref: canonicalRef,
      nonce: params.requestId || `${uploadedAt}:${crypto.randomUUID()}`,
    }));

  const pendingReceipt = await recordVaultOperationReceipt(db, {
    idempotencyKey,
    operation,
    status: "PENDING",
    examId: exam.id,
    documentId: attachedDoc.id,
    pdfSha256,
    previousRef: previousRef || null,
    resultRef: canonicalRef,
    actorUid,
    nowMs: uploadedAt,
  });
  const operationId = pendingReceipt.ok ? pendingReceipt.receipt.operationId : null;

  // Cross-isolate race loser: retain the duplicate Telegram upload safely with a receipt (zero deleteMessage).
  if (params.losingStorageRef && params.losingStorageRef !== canonicalRef) {
    await retainSyllabusMedia(env, {
      storageRef: params.losingStorageRef,
      operation: "UPLOAD",
      actorUid,
      examId: exam.id,
      documentId: attachedDoc.id,
      pdfSha256,
      requestId: params.requestId,
      errorCode: "CROSS_ISOLATE_DEDUP_LOSER",
      nowMs: uploadedAt,
    });
  }

  // Extract clean noise-filtered outline only when PDF bytes are provided; never fail upload or overwrite manual outline.
  const existingOutline = String(exam.syllabus_outline || "").trim();
  const outlineRes = params.pdfBytes
    ? await extractCleanManualSyllabusOutline(params.pdfBytes, {
        pageRange: resolvedPageRange || undefined,
        maxChars: 4000,
      })
    : {
        syllabusOutline: "",
        syllabusOutlineStatus: "unavailable" as const,
        syllabusOutlinePages: "",
        units: [] as SyllabusUnit[],
      };

  const examCols = await getTableColumns(db, "exams");
  const shouldWriteOutline =
    !existingOutline &&
    outlineRes.syllabusOutlineStatus === "extracted" &&
    Boolean(outlineRes.syllabusOutline) &&
    examCols.has("syllabus_outline");
  const nextSyllabusOutline = shouldWriteOutline
    ? outlineRes.syllabusOutline
    : String(exam.syllabus_outline || "");
  const syllabusOutlineHash = nextSyllabusOutline
    ? await computeStoredSyllabusHash(String(exam.syllabus || ""), nextSyllabusOutline)
    : "";

  const downloadUrl = buildExamSyllabusUrl(exam.id, canonicalRef, uploadedAt);
  const nextVerifiedJson = params.officialVerified ? "true" : "false";

  const updateSets = [
    "syllabus_url = ?",
    "syllabus_file_name = ?",
    "syllabus_size_bytes = ?",
    "syllabus_uploaded_at = ?",
  ];
  const updateBinds: (string | number)[] = [downloadUrl, fileName, fileSizeBytes, uploadedAt];
  if (shouldWriteOutline) {
    updateSets.push("syllabus_outline = ?");
    updateBinds.push(nextSyllabusOutline);
  }
  if (examCols.has("syllabus_hash")) {
    updateSets.push("syllabus_hash = ?");
    updateBinds.push(pdfSha256);
  }
  if (examCols.has("official_syllabus_url")) {
    updateSets.push("official_syllabus_url = ?");
    updateBinds.push(sourceUrl);
  }
  if (examCols.has("syllabus_checked_at") && params.syllabusCheckedAt !== undefined) {
    updateSets.push("syllabus_checked_at = ?");
    updateBinds.push(params.syllabusCheckedAt);
  }
  if (examCols.has("marking_rules_json")) {
    updateSets.push(
      `marking_rules_json = CASE WHEN json_valid(marking_rules_json) THEN json_set(marking_rules_json, '$.officialVerified', json('${nextVerifiedJson}')) ELSE json_object('officialVerified', json('${nextVerifiedJson}')) END`
    );
  }

  const updateStmt = db
    .prepare(
      `UPDATE exams SET ${updateSets.join(", ")} WHERE id = ? AND COALESCE(syllabus_url,'') = ?
       AND EXISTS (SELECT 1 FROM official_documents WHERE id = ? AND sha256 = ? AND storage_ref = ? AND revoked_at IS NULL)`
    )
    .bind(...updateBinds, exam.id, previousUrl, attachedDoc.id, pdfSha256, canonicalRef);

  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, actor, {
    actionType: params.auditActionType || "SYLLABUS_UPDATED",
    description: params.auditDescription || `Uploaded syllabus '${fileName}' for exam '${exam.id}'`,
    targetType: "exam",
    targetId: exam.id,
    metadata: {
      fileName,
      syllabusSizeBytes: fileSizeBytes,
      uploadedAt,
      syllabusOutlineStatus: outlineRes.syllabusOutlineStatus,
      syllabusOutlinePages: outlineRes.syllabusOutlinePages,
      captureMethod: params.captureMethod,
      verificationStatus: params.verificationStatus,
      officialVerified: Boolean(params.officialVerified),
      syllabusPageRange: resolvedPageRange,
      sha256: pdfSha256,
      ...(params.auditMetadata || {}),
    },
    condition: { sql: "changes() = 1", bindings: [] },
  });

  try {
    const attachmentStmts = params.skipLinkReplacement
      ? []
      : await buildReplaceExamAttachmentStatements(db, exam.id, auditId, uploadedAt, previousUrl, attachedDoc, {
          examId: exam.id,
          examName: String(exam.exam_name || ""),
          boardName: params.boardName || attachedDoc.boardName,
          post: params.post,
          department: params.department || attachedDoc.department,
          subject: params.subject || attachedDoc.subject,
          paper: params.paper || attachedDoc.paper,
          paperRole: params.paperRole,
          stage: params.stage,
          level: params.level,
          officialYear: params.officialYear ?? attachedDoc.officialYear,
          pageRange: resolvedPageRange,
          sectionLabel: params.sectionLabel,
          sourceUrl,
          fileName,
          reviewVerifyJson: params.reviewVerifyJson,
          captureMethod: params.captureMethod,
          forceAdminUploaded: params.forceAdminUploaded ?? !params.officialVerified,
        });

    const witnessedExtras = params.buildExtraStatements ? params.buildExtraStatements(auditId) : [];
    const batchStmts = [updateStmt, auditStmt, ...attachmentStmts, ...witnessedExtras, ...(params.extraStatements || [])];
    const results = await db.batch(batchStmts);
    if ((results[0]?.meta?.changes ?? 0) !== 1) {
      throw new Error("Exam changed before syllabus upload was confirmed");
    }
  } catch {
    // Check whether a concurrent identical upload already committed cleanly.
    const current = await db
      .prepare("SELECT * FROM exams WHERE id = ?")
      .bind(exam.id)
      .first<ExamRow>()
      .catch(() => null);
    if (
      current &&
      String(current.syllabus_hash || "").toLowerCase() === pdfSha256 &&
      extractSyllabusStorageRef(String(current.syllabus_url || "")) === canonicalRef
    ) {
      if (operationId) {
        await updateVaultOperationReceiptStatus(
          db,
          { operationId },
          { status: "COMMITTED", documentId: attachedDoc.id, pdfSha256, resultRef: canonicalRef, nowMs: uploadedAt }
        );
      }
      return {
        ok: true,
        duplicate: true,
        data: {
          syllabusUrl: String(current.syllabus_url || ""),
          syllabusFileName: String(current.syllabus_file_name || ""),
          syllabusSizeBytes: Number(current.syllabus_size_bytes || 0),
          syllabusUploadedAt: Number(current.syllabus_uploaded_at || 0),
          syllabusOutline: String(current.syllabus_outline || ""),
          syllabusOutlineStatus: outlineRes.syllabusOutlineStatus,
          syllabusOutlinePages: outlineRes.syllabusOutlinePages,
          ...(syllabusOutlineHash ? { syllabusOutlineHash } : {}),
          units: outlineRes.units,
          syllabusHash: String(current.syllabus_hash || ""),
          officialSyllabusUrl: String(current.official_syllabus_url || ""),
          verificationStatus: params.verificationStatus,
          officialVerified: Boolean(params.officialVerified),
          captureMethod: params.captureMethod,
          syllabusPageRange: resolvedPageRange,
          sha256: pdfSha256,
          operationId,
          receiptStatus: "COMMITTED",
        },
      };
    }

    // R1/R2: NEVER call deleteMessage or delete another exam's official_documents/official_document_links row!
    // Retain the Vault object safely and record a durable recovery receipt (`RETAINED` / `SKIPPED_SHARED`).
    const retention = await retainSyllabusMedia(env, {
      storageRef: canonicalRef,
      operation,
      actorUid,
      examId: exam.id,
      documentId: attachedDoc.id,
      pdfSha256,
      idempotencyKey: `${idempotencyKey}:rollback`,
      requestId: params.requestId,
      errorCode: "DB_ATTACH_CONFLICT",
      nowMs: uploadedAt,
    });
    if (operationId) {
      await updateVaultOperationReceiptStatus(
        db,
        { operationId },
        {
          status: retention.status,
          documentId: attachedDoc.id,
          pdfSha256,
          resultRef: canonicalRef,
          errorCode: "DB_ATTACH_CONFLICT",
          nowMs: uploadedAt,
        }
      );
    }
    return {
      ok: false,
      status: 409,
      code: "STALE_ATTACHMENT",
      error: "Syllabus not linked; verify exam state before retrying",
      operationId,
      receiptStatus: retention.status,
    };
  }

  await invalidateBlueprintsForExam(db, exam.id, "syllabus_changed").catch(() => {});

  if (operationId) {
    await updateVaultOperationReceiptStatus(
      db,
      { operationId },
      { status: "COMMITTED", documentId: attachedDoc.id, pdfSha256, resultRef: canonicalRef, nowMs: uploadedAt }
    );
  }

  // If replacing a different previous ref, record safe retention for the detached old ref (never deleteMessage).
  if (previousRef && previousRef !== canonicalRef) {
    await retainSyllabusMedia(env, {
      storageRef: previousRef,
      operation: "DETACH",
      actorUid,
      examId: exam.id,
      idempotencyKey: `${idempotencyKey}:prev`,
      requestId: params.requestId,
      nowMs: uploadedAt,
    });
  }

  return {
    ok: true,
    duplicate: false,
    data: {
      syllabusUrl: downloadUrl,
      syllabusFileName: fileName,
      syllabusSizeBytes: fileSizeBytes,
      syllabusUploadedAt: uploadedAt,
      syllabusOutline: nextSyllabusOutline,
      syllabusOutlineStatus: outlineRes.syllabusOutlineStatus,
      syllabusOutlinePages: outlineRes.syllabusOutlinePages,
      ...(syllabusOutlineHash ? { syllabusOutlineHash } : {}),
      units: outlineRes.units,
      syllabusHash: pdfSha256,
      officialSyllabusUrl: sourceUrl,
      verificationStatus: params.verificationStatus,
      officialVerified: Boolean(params.officialVerified),
      captureMethod: params.captureMethod,
      syllabusPageRange: resolvedPageRange,
      sha256: pdfSha256,
      operationId,
      receiptStatus: "COMMITTED",
    },
  };
}

export type ClearSyllabusResult =
  | { ok: true; receiptStatus: VaultOperationStatus; operationId: string | null }
  | { ok: false; status: number; code: string; error: string };

/**
 * Atomically detaches and clears all canonical syllabus metadata from an exam,
 * invalidates blueprints, retains Vault bytes safely (zero physical deleteMessage),
 * and records a durable DETACH receipt (`RETAINED` or `SKIPPED_SHARED`).
 */
export async function clearSyllabusFromExam(
  env: Env,
  db: D1Database,
  actor: AuthUser,
  params: {
    exam: ExamRow;
    description?: string;
    idempotencyKey?: string;
    requestId?: string | null;
    nowMs?: number;
  }
): Promise<ClearSyllabusResult> {
  const exam = params.exam;
  const previousUrl = String(exam.syllabus_url || "");
  const previousRef = extractSyllabusStorageRef(previousUrl);
  const nowMs = params.nowMs ?? Date.now();
  const cols = await getTableColumns(db, "exams");
  const fields = [
    "syllabus_url = ''",
    "syllabus_file_name = ''",
    "syllabus_size_bytes = 0",
    "syllabus_uploaded_at = 0",
  ];
  for (const col of ["syllabus_hash", "official_syllabus_url"]) {
    if (cols.has(col)) fields.push(`${col} = ''`);
  }
  if (cols.has("marking_rules_json")) {
    fields.push(
      "marking_rules_json = CASE WHEN json_valid(marking_rules_json) THEN json_set(marking_rules_json, '$.officialVerified', json('false')) ELSE '{}' END"
    );
  }
  const updateStmt = db
    .prepare(`UPDATE exams SET ${fields.join(", ")} WHERE id = ? AND COALESCE(syllabus_url, '') = ?`)
    .bind(exam.id, previousUrl);
  const { id: auditId, stmt: auditStmt } = prepareAdminAuditLog(db, actor, {
    actionType: "SYLLABUS_DELETED",
    description: params.description || `Removed syllabus for exam '${exam.id}'`,
    targetType: "exam",
    targetId: exam.id,
    condition: { sql: "changes() = 1", bindings: [] },
  });

  const clearStmts = await buildClearExamAttachmentStatements(db, exam.id, auditId, nowMs);
  const results = await db.batch([updateStmt, auditStmt, ...clearStmts]);
  if (results[0]?.meta?.changes !== 1 || results[1]?.meta?.changes !== 1) {
    return {
      ok: false,
      status: 409,
      code: "STALE_ATTACHMENT",
      error: "Syllabus changed concurrently. Refresh and retry.",
    };
  }

  await invalidateBlueprintsForExam(db, exam.id, "syllabus_cleared").catch(() => {});

  if (!previousRef) {
    return { ok: true, receiptStatus: "COMMITTED", operationId: null };
  }

  const retention = await retainSyllabusMedia(env, {
    storageRef: previousRef,
    operation: "DETACH",
    actorUid: String(actor?.uid || actor?.email || "system"),
    examId: exam.id,
    pdfSha256: /^[a-f0-9]{64}$/i.test(String(exam.syllabus_hash || ""))
      ? String(exam.syllabus_hash || "").toLowerCase()
      : null,
    idempotencyKey: params.idempotencyKey,
    requestId: params.requestId,
    nowMs,
  });

  return {
    ok: true,
    receiptStatus: retention.status,
    operationId: retention.operationId,
  };
}
