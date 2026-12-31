// ============================================================================
// Mission EVE-2026-01 (R7): Durable Vault Operation Receipts
// Tracks low-frequency admin syllabus Vault mutations (UPLOAD, REPLACE, DETACH, DELETE)
// without storing raw Telegram references, bot tokens, review tokens, or PDF bytes.
// ZERO writes on student PDF GET/range reads.
// ============================================================================

import { parseCanonicalStorageRef } from "../storage";
import { getTableColumns } from "../util/avatarMedia";

export type VaultOperationType = "UPLOAD" | "REPLACE" | "DETACH" | "DELETE";
export type VaultOperationStatus =
  | "PENDING"
  | "COMMITTED"
  | "SKIPPED_SHARED"
  | "RETAINED"
  | "FAILED"
  | "UNKNOWN";

export interface VaultOperationReceiptRecord {
  operationId: string;
  idempotencyKey: string;
  operation: VaultOperationType;
  status: VaultOperationStatus;
  examId: string | null;
  documentId: string | null;
  pdfSha256: string | null;
  previousRefHash: string | null;
  resultRefHash: string | null;
  actorUid: string;
  errorCode: string | null;
  createdAt: number;
  updatedAt: number;
}

export interface RecordVaultReceiptInput {
  operationId?: string;
  idempotencyKey: string;
  operation: VaultOperationType;
  status: VaultOperationStatus;
  examId?: string | null;
  documentId?: string | null;
  pdfSha256?: string | null;
  previousRef?: string | null;
  resultRef?: string | null;
  previousRefHash?: string | null;
  resultRefHash?: string | null;
  actorUid: string;
  errorCode?: string | null;
  nowMs?: number;
}

export type VaultReceiptWriteResult =
  | { ok: true; receipt: VaultOperationReceiptRecord; duplicate: boolean }
  | { ok: false; errorCode: string };

const SAFE_ERROR_CODE_RE = /^[A-Z0-9_:-]{1,64}$/i;
const SAFE_SHA256_RE = /^[a-f0-9]{64}$/i;

const TERMINAL_STATUSES = new Set<VaultOperationStatus>([
  "COMMITTED",
  "SKIPPED_SHARED",
  "RETAINED",
]);

const ALLOWED_TRANSITIONS: Record<VaultOperationStatus, ReadonlySet<VaultOperationStatus>> = {
  PENDING: new Set(["PENDING", "COMMITTED", "SKIPPED_SHARED", "RETAINED", "FAILED", "UNKNOWN"]),
  UNKNOWN: new Set(["UNKNOWN", "COMMITTED", "SKIPPED_SHARED", "RETAINED", "FAILED"]),
  FAILED: new Set(["FAILED", "PENDING", "COMMITTED", "SKIPPED_SHARED", "RETAINED", "UNKNOWN"]),
  COMMITTED: new Set(["COMMITTED"]),
  SKIPPED_SHARED: new Set(["SKIPPED_SHARED"]),
  RETAINED: new Set(["RETAINED"]),
};

export function canTransitionVaultReceiptStatus(
  from: VaultOperationStatus,
  to: VaultOperationStatus
): boolean {
  return ALLOWED_TRANSITIONS[from]?.has(to) ?? false;
}

async function sha256HexString(input: string): Promise<string> {
  const bytes = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

/**
 * Computes a one-way SHA-256 digest of a canonical storage reference so receipts
 * never store raw Telegram references (`tg:...`), review tokens, or URL query secrets.
 */
export async function hashVaultRef(rawRef: string | null | undefined): Promise<string | null> {
  const trimmed = String(rawRef ?? "").trim();
  if (!trimmed) return null;
  const parsed = parseCanonicalStorageRef(trimmed);
  let canonicalInput: string;
  if (parsed.kind === "empty") return null;
  if (parsed.kind === "telegram") {
    canonicalInput = parsed.messageId ? `tg_msg:${parsed.messageId}` : `tg_file:${parsed.fileId}`;
  } else if (parsed.kind === "r2") {
    canonicalInput = `r2:${parsed.key}`;
  } else if (parsed.kind === "bundled") {
    canonicalInput = `bundled:${parsed.canonical}`;
  } else if (parsed.kind === "external") {
    canonicalInput = `external:${parsed.url}`;
  } else {
    canonicalInput = `malformed:${trimmed}`;
  }
  return sha256HexString(canonicalInput);
}

export function sanitizeVaultErrorCode(raw: string | null | undefined): string | null {
  const trimmed = String(raw ?? "").trim();
  if (!trimmed) return null;
  // Never persist raw Telegram refs, URLs, or bearer/bot tokens as error codes.
  if (
    /tg:|bot\d+:|bearer\s|reviewToken|https?:\/\/|\s/i.test(trimmed) ||
    !SAFE_ERROR_CODE_RE.test(trimmed)
  ) {
    return "OPERATION_ERROR";
  }
  return trimmed.toUpperCase();
}

function sanitizeActorUid(raw: string | null | undefined): string {
  const trimmed = String(raw ?? "").trim();
  if (!trimmed) return "system";
  // Strip any accidental token-like suffix and cap length.
  return trimmed.replace(/[\r\n\t\x00-\x1f]/g, "").slice(0, 128) || "system";
}

function sanitizeOptionalId(raw: string | null | undefined): string | null {
  const trimmed = String(raw ?? "").trim();
  if (!trimmed) return null;
  if (/tg:|bot\d+:|reviewToken|https?:\/\//i.test(trimmed)) return null;
  return trimmed.slice(0, 160);
}

function sanitizeOptionalSha256(raw: string | null | undefined): string | null {
  const trimmed = String(raw ?? "").trim().toLowerCase();
  if (!trimmed) return null;
  return SAFE_SHA256_RE.test(trimmed) ? trimmed : null;
}

export async function buildVaultIdempotencyKey(parts: {
  operation: VaultOperationType;
  actorUid: string;
  examId?: string | null;
  pdfSha256?: string | null;
  ref?: string | null;
  nonce?: string | null;
}): Promise<string> {
  const refHash = parts.ref ? await hashVaultRef(parts.ref) : "";
  const canonical = [
    "vop1",
    parts.operation,
    sanitizeActorUid(parts.actorUid),
    sanitizeOptionalId(parts.examId) || "",
    sanitizeOptionalSha256(parts.pdfSha256) || "",
    refHash || "",
    String(parts.nonce || "").trim(),
  ].join("|");
  return `vor_${await sha256HexString(canonical)}`;
}

function mapReceiptRow(row: any): VaultOperationReceiptRecord | null {
  if (!row || !row.operation_id || !row.idempotency_key) return null;
  return {
    operationId: String(row.operation_id),
    idempotencyKey: String(row.idempotency_key),
    operation: String(row.operation) as VaultOperationType,
    status: String(row.status) as VaultOperationStatus,
    examId: row.exam_id === null || row.exam_id === undefined ? null : String(row.exam_id),
    documentId: row.document_id === null || row.document_id === undefined ? null : String(row.document_id),
    pdfSha256: row.pdf_sha256 === null || row.pdf_sha256 === undefined ? null : String(row.pdf_sha256),
    previousRefHash: row.previous_ref_hash === null || row.previous_ref_hash === undefined ? null : String(row.previous_ref_hash),
    resultRefHash: row.result_ref_hash === null || row.result_ref_hash === undefined ? null : String(row.result_ref_hash),
    actorUid: String(row.actor_uid || "system"),
    errorCode: row.error_code === null || row.error_code === undefined ? null : String(row.error_code),
    createdAt: Number(row.created_at || 0),
    updatedAt: Number(row.updated_at || 0),
  };
}

export async function getVaultOperationReceiptByIdempotencyKey(
  db: D1Database | undefined,
  idempotencyKey: string
): Promise<VaultOperationReceiptRecord | null> {
  if (!db || !idempotencyKey) return null;
  try {
    const row = await db
      .prepare("SELECT * FROM vault_operation_receipts WHERE idempotency_key = ? LIMIT 1")
      .bind(idempotencyKey)
      .first();
    return mapReceiptRow(row);
  } catch {
    return null;
  }
}

export async function getVaultOperationReceiptById(
  db: D1Database | undefined,
  operationId: string
): Promise<VaultOperationReceiptRecord | null> {
  if (!db || !operationId) return null;
  try {
    const row = await db
      .prepare("SELECT * FROM vault_operation_receipts WHERE operation_id = ? LIMIT 1")
      .bind(operationId)
      .first();
    return mapReceiptRow(row);
  } catch {
    return null;
  }
}

export async function hasVaultOperationReceiptsTable(db: D1Database | undefined): Promise<boolean> {
  if (!db) return false;
  try {
    const cols = await getTableColumns(db, "vault_operation_receipts");
    return cols.has("operation_id") && cols.has("idempotency_key") && cols.has("status");
  } catch {
    return false;
  }
}

/**
 * Inserts a new durable vault operation receipt, or returns the existing receipt
 * if `idempotency_key` was already recorded. Fails safe without throwing on DB outage.
 */
export async function recordVaultOperationReceipt(
  db: D1Database | undefined,
  input: RecordVaultReceiptInput
): Promise<VaultReceiptWriteResult> {
  if (!db) return { ok: false, errorCode: "RECEIPT_STORE_UNAVAILABLE" };

  const nowMs = input.nowMs ?? Date.now();
  const operationId = sanitizeOptionalId(input.operationId) || `vop_${crypto.randomUUID()}`;
  const rawKey = String(input.idempotencyKey || "").trim();
  const idempotencyKey =
    rawKey && !/tg:|bot\d+:|reviewToken|https?:\/\//i.test(rawKey)
      ? rawKey.slice(0, 160)
      : await buildVaultIdempotencyKey({
          operation: input.operation,
          actorUid: input.actorUid,
          examId: input.examId,
          pdfSha256: input.pdfSha256,
          ref: input.resultRef || input.previousRef || null,
          nonce: rawKey || operationId,
        });

  const previousRefHash =
    input.previousRefHash !== undefined
      ? sanitizeOptionalSha256(input.previousRefHash)
      : await hashVaultRef(input.previousRef);
  const resultRefHash =
    input.resultRefHash !== undefined
      ? sanitizeOptionalSha256(input.resultRefHash)
      : await hashVaultRef(input.resultRef);
  const examId = sanitizeOptionalId(input.examId);
  const documentId = sanitizeOptionalId(input.documentId);
  const pdfSha256 = sanitizeOptionalSha256(input.pdfSha256);
  const actorUid = sanitizeActorUid(input.actorUid);
  const errorCode = sanitizeVaultErrorCode(input.errorCode);

  try {
    const insertRes = await db
      .prepare(
        `INSERT INTO vault_operation_receipts (
           operation_id, idempotency_key, operation, status,
           exam_id, document_id, pdf_sha256,
           previous_ref_hash, result_ref_hash, actor_uid,
           error_code, created_at, updated_at
         ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(idempotency_key) DO NOTHING`
      )
      .bind(
        operationId,
        idempotencyKey,
        input.operation,
        input.status,
        examId,
        documentId,
        pdfSha256,
        previousRefHash,
        resultRefHash,
        actorUid,
        errorCode,
        nowMs,
        nowMs
      )
      .run();

    const duplicate = Number(insertRes?.meta?.changes ?? 0) === 0;
    const saved = await getVaultOperationReceiptByIdempotencyKey(db, idempotencyKey);
    if (!saved) {
      return { ok: false, errorCode: "RECEIPT_READBACK_FAILED" };
    }
    return { ok: true, receipt: saved, duplicate };
  } catch (err) {
    const msg = err instanceof Error ? err.message : String(err);
    if (/no such table:\s*vault_operation_receipts/i.test(msg)) {
      return { ok: false, errorCode: "RECEIPT_TABLE_MISSING" };
    }
    return { ok: false, errorCode: "RECEIPT_STORE_UNAVAILABLE" };
  }
}

/**
 * Updates an existing receipt by `operationId` or `idempotencyKey`, enforcing valid
 * status transitions so terminal outcomes (COMMITTED/SKIPPED_SHARED/RETAINED) are never downgraded.
 */
export async function updateVaultOperationReceiptStatus(
  db: D1Database | undefined,
  identifier: { operationId?: string; idempotencyKey?: string },
  patch: {
    status: VaultOperationStatus;
    documentId?: string | null;
    pdfSha256?: string | null;
    resultRef?: string | null;
    resultRefHash?: string | null;
    errorCode?: string | null;
    nowMs?: number;
  }
): Promise<VaultReceiptWriteResult> {
  if (!db) return { ok: false, errorCode: "RECEIPT_STORE_UNAVAILABLE" };
  const existing = identifier.operationId
    ? await getVaultOperationReceiptById(db, identifier.operationId)
    : identifier.idempotencyKey
      ? await getVaultOperationReceiptByIdempotencyKey(db, identifier.idempotencyKey)
      : null;
  if (!existing) {
    return { ok: false, errorCode: "RECEIPT_NOT_FOUND" };
  }
  if (!canTransitionVaultReceiptStatus(existing.status, patch.status)) {
    return { ok: true, receipt: existing, duplicate: true };
  }
  // If already in the same terminal state, keep it idempotently unchanged.
  if (TERMINAL_STATUSES.has(existing.status) && existing.status === patch.status) {
    return { ok: true, receipt: existing, duplicate: true };
  }

  const nowMs = patch.nowMs ?? Date.now();
  const nextDocId = patch.documentId !== undefined ? sanitizeOptionalId(patch.documentId) : existing.documentId;
  const nextSha = patch.pdfSha256 !== undefined ? sanitizeOptionalSha256(patch.pdfSha256) : existing.pdfSha256;
  const nextResultRefHash =
    patch.resultRefHash !== undefined
      ? sanitizeOptionalSha256(patch.resultRefHash)
      : patch.resultRef !== undefined
        ? await hashVaultRef(patch.resultRef)
        : existing.resultRefHash;
  const nextErr = patch.errorCode !== undefined ? sanitizeVaultErrorCode(patch.errorCode) : existing.errorCode;

  try {
    await db
      .prepare(
        `UPDATE vault_operation_receipts
         SET status = ?,
             document_id = ?,
             pdf_sha256 = ?,
             result_ref_hash = ?,
             error_code = ?,
             updated_at = ?
         WHERE operation_id = ?
           AND status = ?`
      )
      .bind(
        patch.status,
        nextDocId,
        nextSha,
        nextResultRefHash,
        nextErr,
        nowMs,
        existing.operationId,
        existing.status
      )
      .run();
    const updated = await getVaultOperationReceiptById(db, existing.operationId);
    if (!updated) {
      return { ok: false, errorCode: "RECEIPT_READBACK_FAILED" };
    }
    return { ok: true, receipt: updated, duplicate: false };
  } catch {
    return { ok: false, errorCode: "RECEIPT_STORE_UNAVAILABLE" };
  }
}

export async function prepareVaultOperationReceiptInsert(
  db: D1Database,
  input: RecordVaultReceiptInput
): Promise<{ stmt: D1PreparedStatement; operationId: string; idempotencyKey: string } | null> {
  if (!(await hasVaultOperationReceiptsTable(db))) {
    return null;
  }
  const nowMs = input.nowMs ?? Date.now();
  const operationId = sanitizeOptionalId(input.operationId) || `vop_${crypto.randomUUID()}`;
  const rawKey = String(input.idempotencyKey || "").trim();
  const idempotencyKey =
    rawKey && !/tg:|bot\d+:|reviewToken|https?:\/\//i.test(rawKey)
      ? rawKey.slice(0, 160)
      : await buildVaultIdempotencyKey({
          operation: input.operation,
          actorUid: input.actorUid,
          examId: input.examId,
          pdfSha256: input.pdfSha256,
          ref: input.resultRef || input.previousRef || null,
          nonce: rawKey || operationId,
        });
  const previousRefHash =
    input.previousRefHash !== undefined
      ? sanitizeOptionalSha256(input.previousRefHash)
      : await hashVaultRef(input.previousRef);
  const resultRefHash =
    input.resultRefHash !== undefined
      ? sanitizeOptionalSha256(input.resultRefHash)
      : await hashVaultRef(input.resultRef);

  const stmt = db
    .prepare(
      `INSERT INTO vault_operation_receipts (
         operation_id, idempotency_key, operation, status,
         exam_id, document_id, pdf_sha256,
         previous_ref_hash, result_ref_hash, actor_uid,
         error_code, created_at, updated_at
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(idempotency_key) DO NOTHING`
    )
    .bind(
      operationId,
      idempotencyKey,
      input.operation,
      input.status,
      sanitizeOptionalId(input.examId),
      sanitizeOptionalId(input.documentId),
      sanitizeOptionalSha256(input.pdfSha256),
      previousRefHash,
      resultRefHash,
      sanitizeActorUid(input.actorUid),
      sanitizeVaultErrorCode(input.errorCode),
      nowMs,
      nowMs
    );
  return { stmt, operationId, idempotencyKey };
}
