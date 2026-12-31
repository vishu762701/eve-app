import { Env } from '../types';
import {
  AssetStorage,
  canonicalRefsMatch,
  isSyllabusStorageRefPath,
  parseCanonicalStorageRef,
} from '../storage';
import {
  VaultOperationStatus,
  VaultOperationType,
  buildVaultIdempotencyKey,
  recordVaultOperationReceipt,
} from './vaultOperationReceipts';

export type SyllabusRefUsageStatus = 'in_use' | 'unused' | 'malformed' | 'lookup_error';

export interface SyllabusRefUsageResult {
  status: SyllabusRefUsageStatus;
  canonicalRef: string;
  matchCount: number;
  reasons: string[];
  errorCode?: string;
}

export interface SyllabusRetentionResult {
  status: VaultOperationStatus;
  usage: SyllabusRefUsageResult;
  receiptOk: boolean;
  operationId: string | null;
}

function isMissingTableError(err: unknown): boolean {
  const msg = err instanceof Error ? err.message : String(err ?? '');
  return /no such table:/i.test(msg);
}

async function logSanitizedCleanupEvent(
  env: Env,
  operation: string,
  category: string,
  requestId: string | null | undefined,
  status: number = 502
): Promise<void> {
  try {
    await env.DB.prepare(
      'INSERT INTO operation_events (id,operation,timestamp,category,status,retryable,correlation_id) VALUES (?,?,?,?,?,?,?)'
    )
      .bind(crypto.randomUUID(), operation, Date.now(), category, status, 0, requestId || crypto.randomUUID())
      .run();
  } catch {
    /* Diagnostic storage cannot reverse a confirmed record mutation. */
  }
}

/**
 * Inspects whether a canonical syllabus storage reference is still referenced by any
 * exam, official document, official document link, or pending freshness update.
 * Fails safe on malformed refs or any DB lookup error (other than missing optional tables).
 */
export async function inspectSyllabusRefUsage(
  db: Env['DB'] | undefined,
  rawRef: string | null | undefined,
  options?: {
    excludeExamId?: string;
    excludeExamIds?: string[];
    ignoreMissingExamsTable?: boolean;
  }
): Promise<SyllabusRefUsageResult> {
  const target = parseCanonicalStorageRef(rawRef);
  if (target.kind === 'empty') {
    return { status: 'unused', canonicalRef: '', matchCount: 0, reasons: ['empty_ref'] };
  }
  if (target.kind === 'malformed' || target.kind === 'bundled' || target.kind === 'external') {
    const reason =
      target.kind === 'malformed'
        ? target.reason
        : target.kind === 'external'
          ? 'external_url_ref'
          : 'bundled_ref';
    const errorCode =
      target.kind === 'malformed'
        ? target.reason
        : target.kind === 'external'
          ? 'EXTERNAL_URL_REF'
          : 'BUNDLED_REF';
    return {
      status: 'malformed',
      canonicalRef: '',
      matchCount: 0,
      reasons: [reason],
      errorCode,
    };
  }
  if (!db) {
    return {
      status: 'lookup_error',
      canonicalRef: target.canonical,
      matchCount: 0,
      reasons: ['db_unavailable'],
      errorCode: 'DB_UNAVAILABLE',
    };
  }

  const excludeSet = new Set<string>(
    [...(options?.excludeExamIds || []), ...(options?.excludeExamId ? [options.excludeExamId] : [])]
      .map((s) => String(s || '').trim())
      .filter(Boolean)
  );
  const reasons: string[] = [];
  let matchCount = 0;

  // 1. Check exams.syllabus_url (excluding caller exam(s) only when explicitly detaching)
  try {
    const { results } = await db
      .prepare("SELECT id, syllabus_url FROM exams WHERE syllabus_url IS NOT NULL AND syllabus_url != ''")
      .all<{ id?: string; syllabus_url?: string }>();
    for (const row of results || []) {
      const eid = String(row?.id || '').trim();
      if (excludeSet.has(eid)) continue;
      const cmp = canonicalRefsMatch(target, parseCanonicalStorageRef(row?.syllabus_url));
      if (cmp === 'ambiguous') {
        return {
          status: 'lookup_error',
          canonicalRef: target.canonical,
          matchCount,
          reasons: ['ambiguous_exam_ref'],
          errorCode: 'AMBIGUOUS_STORAGE_REF',
        };
      }
      if (cmp === 'same') {
        matchCount++;
        if (!reasons.includes('exam_row')) reasons.push('exam_row');
      }
    }
  } catch (err) {
    if (options?.ignoreMissingExamsTable && isMissingTableError(err)) {
      // Optional table absent in isolated non-syllabus cleanup context.
    } else {
      return {
        status: 'lookup_error',
        canonicalRef: target.canonical,
        matchCount,
        reasons: ['exams_lookup_failed'],
        errorCode: isMissingTableError(err) ? 'EXAMS_TABLE_MISSING' : 'EXAMS_LOOKUP_FAILED',
      };
    }
  }

  // 2. Check official_documents + official_document_links (including vault_message_id / vault_file_id)
  try {
    const { results: docRows } = await db
      .prepare(
        'SELECT id, storage_ref, vault_message_id, vault_file_id FROM official_documents'
      )
      .all<{ id?: string; storage_ref?: string; vault_message_id?: string; vault_file_id?: string }>();
    const matchingDocIds: string[] = [];
    for (const row of docRows || []) {
      const rowParsed = parseCanonicalStorageRef(row?.storage_ref);
      const cmp = canonicalRefsMatch(target, rowParsed);
      let same = cmp === 'same';
      if (cmp === 'ambiguous' && row?.storage_ref) {
        return {
          status: 'lookup_error',
          canonicalRef: target.canonical,
          matchCount,
          reasons: ['ambiguous_official_doc_ref'],
          errorCode: 'AMBIGUOUS_STORAGE_REF',
        };
      }
      if (!same && target.kind === 'telegram') {
        const msgId = String(row?.vault_message_id || '').trim();
        const fileId = String(row?.vault_file_id || '').trim();
        if (
          (target.messageId && msgId && target.messageId === msgId) ||
          (fileId && target.fileId === fileId)
        ) {
          same = true;
        }
      }
      if (same) {
        matchCount++;
        if (row?.id) matchingDocIds.push(String(row.id));
        if (!reasons.includes('official_document')) reasons.push('official_document');
      }
    }

    if (matchingDocIds.length > 0) {
      try {
        const { results: linkRows } = await db
          .prepare(
            `SELECT exam_id, is_latest FROM official_document_links
             WHERE document_id IN (SELECT value FROM json_each(?))`
          )
          .bind(JSON.stringify(matchingDocIds))
          .all<{ exam_id?: string; is_latest?: number }>();
        for (const l of linkRows || []) {
          const eid = String(l?.exam_id || '').trim();
          const isLatest = Number(l?.is_latest ?? 0) === 1;
          if (eid && !excludeSet.has(eid) && isLatest) {
            matchCount++;
            if (!reasons.includes('official_document_link')) reasons.push('official_document_link');
          } else if (!eid) {
            matchCount++;
            if (!reasons.includes('staged_document_link')) reasons.push('staged_document_link');
          }
        }
      } catch (err) {
        if (!isMissingTableError(err)) {
          return {
            status: 'lookup_error',
            canonicalRef: target.canonical,
            matchCount,
            reasons: ['links_lookup_failed'],
            errorCode: 'LINKS_LOOKUP_FAILED',
          };
        }
      }
    }
  } catch (err) {
    if (!isMissingTableError(err)) {
      return {
        status: 'lookup_error',
        canonicalRef: target.canonical,
        matchCount,
        reasons: ['official_docs_lookup_failed'],
        errorCode: 'DOCS_LOOKUP_FAILED',
      };
    }
  }

  // 3. Check syllabus_pending_updates (staged/pending freshness references)
  try {
    const { results: pendingRows } = await db
      .prepare(
        "SELECT storage_ref, status FROM syllabus_pending_updates WHERE storage_ref IS NOT NULL AND storage_ref != '' AND status = 'pending'"
      )
      .all<{ storage_ref?: string; status?: string }>();
    for (const row of pendingRows || []) {
      const cmp = canonicalRefsMatch(target, parseCanonicalStorageRef(row?.storage_ref));
      if (cmp === 'ambiguous') {
        return {
          status: 'lookup_error',
          canonicalRef: target.canonical,
          matchCount,
          reasons: ['ambiguous_pending_update_ref'],
          errorCode: 'AMBIGUOUS_STORAGE_REF',
        };
      }
      if (cmp === 'same') {
        matchCount++;
        if (!reasons.includes('pending_update')) reasons.push('pending_update');
      }
    }
  } catch (err) {
    if (!isMissingTableError(err)) {
      return {
        status: 'lookup_error',
        canonicalRef: target.canonical,
        matchCount,
        reasons: ['pending_updates_lookup_failed'],
        errorCode: 'PENDING_LOOKUP_FAILED',
      };
    }
  }

  if (matchCount > 0) {
    return {
      status: 'in_use',
      canonicalRef: target.canonical,
      matchCount,
      reasons,
    };
  }
  return {
    status: 'unused',
    canonicalRef: target.canonical,
    matchCount: 0,
    reasons: [],
  };
}

/**
 * Safe syllabus Vault retention boundary (R1/R7).
 * NEVER invokes physical Telegram `deleteMessage` or R2 deletion for syllabus PDFs.
 * Records a durable `RETAINED` or `SKIPPED_SHARED` receipt (fails safe if receipt DB is unavailable).
 */
export async function retainSyllabusMedia(
  env: Env,
  params: {
    storageRef: string;
    operation: VaultOperationType;
    actorUid: string;
    examId?: string | null;
    excludeExamIds?: string[];
    documentId?: string | null;
    pdfSha256?: string | null;
    idempotencyKey?: string;
    requestId?: string | null;
    errorCode?: string | null;
    nowMs?: number;
  }
): Promise<SyllabusRetentionResult> {
  const nowMs = params.nowMs ?? Date.now();
  const usage = await inspectSyllabusRefUsage(env.DB, params.storageRef, {
    excludeExamId: params.examId || undefined,
    excludeExamIds: params.excludeExamIds,
  });

  const status: VaultOperationStatus =
    usage.status === 'unused' ? 'RETAINED' : 'SKIPPED_SHARED';

  const errorCode =
    params.errorCode ||
    (usage.status === 'malformed'
      ? usage.errorCode || 'MALFORMED_STORAGE_REF'
      : usage.status === 'lookup_error'
        ? usage.errorCode || 'REF_LOOKUP_ERROR'
        : null);

  if (usage.status === 'malformed' || usage.status === 'lookup_error') {
    await logSanitizedCleanupEvent(
      env,
      'syllabus_vault_retention',
      usage.status === 'malformed' ? 'SYLLABUS_REF_MALFORMED' : 'SYLLABUS_REF_LOOKUP_ERROR',
      params.requestId,
      500
    );
  }

  const idempotencyKey =
    params.idempotencyKey ||
    (await buildVaultIdempotencyKey({
      operation: params.operation,
      actorUid: params.actorUid,
      examId: params.examId,
      pdfSha256: params.pdfSha256,
      ref: params.storageRef,
      nonce: params.requestId || `${nowMs}:${crypto.randomUUID()}`,
    }));

  const receiptRes = await recordVaultOperationReceipt(env.DB, {
    idempotencyKey,
    operation: params.operation,
    status,
    examId: params.examId,
    documentId: params.documentId,
    pdfSha256: params.pdfSha256,
    previousRef: params.storageRef,
    resultRef: params.storageRef,
    actorUid: params.actorUid,
    errorCode,
    nowMs,
  });

  if (!receiptRes.ok) {
    await logSanitizedCleanupEvent(
      env,
      'syllabus_vault_receipt',
      'RECEIPT_STORE_UNAVAILABLE',
      params.requestId,
      503
    );
  }

  return {
    status,
    usage,
    receiptOk: receiptRes.ok,
    operationId: receiptRes.ok ? receiptRes.receipt.operationId : null,
  };
}

/** Run only AFTER the record mutation is confirmed. A cleanup failure must not
 * remove media from a still-live record or be silently reported as complete.
 * Non-syllabus media (banners, avatars, rooms, broadcasts) retains existing delete behavior.
 * Syllabus refs and malformed/ambiguous refs fail safe without physical deletion. */
export async function cleanupMedia(env: Env, path: string, requestId: string | null | undefined): Promise<boolean> {
  const parsed = parseCanonicalStorageRef(path);
  if (parsed.kind === 'empty' || parsed.kind === 'bundled' || parsed.kind === 'external') {
    return true;
  }
  if (parsed.kind === 'malformed') {
    await logSanitizedCleanupEvent(env, 'media_cleanup', 'MEDIA_CLEANUP_SKIPPED_MALFORMED', requestId);
    return false;
  }
  if (isSyllabusStorageRefPath(path)) {
    // R1: Never physically delete syllabus PDFs from Vault via generic cleanupMedia.
    await logSanitizedCleanupEvent(env, 'media_cleanup', 'SYLLABUS_MEDIA_RETAINED', requestId, 200);
    return true;
  }
  // R1: Protect direct Telegram refs that belong to any syllabus exam, official document, or pending update.
  if (parsed.kind === 'telegram' && env.DB) {
    const usage = await inspectSyllabusRefUsage(env.DB, parsed.canonical, {
      ignoreMissingExamsTable: true,
    });
    if (usage.status === 'in_use') {
      await logSanitizedCleanupEvent(env, 'media_cleanup', 'SYLLABUS_MEDIA_RETAINED', requestId, 200);
      return true;
    }
    if (usage.status === 'lookup_error' || usage.status === 'malformed') {
      await logSanitizedCleanupEvent(env, 'media_cleanup', 'SYLLABUS_REF_LOOKUP_ERROR', requestId, 500);
      return false;
    }
  }
  try {
    await new AssetStorage(env).deleteFiles([parsed.canonical]);
    return true;
  } catch {
    await logSanitizedCleanupEvent(env, 'media_cleanup', 'MEDIA_CLEANUP_INCOMPLETE', requestId);
    return false;
  }
}


/** Keep shared assets alive and batch storage requests after the DB transaction. */
export async function cleanupEmojiMedia(env: Env, paths: string[], requestId?: string | null): Promise<boolean> {
  const candidates = [...new Set(paths.map(path => path.startsWith("tg:") ? path.trim() : path.replace(/^\/+/, ""))
    .filter(path => path && !path.startsWith("res:raw/")))];
  if (!candidates.length) return true;
  try {
    const shared = await env.DB.prepare(
      "SELECT DISTINCT CASE WHEN storage_key LIKE 'tg:%' THEN storage_key ELSE ltrim(storage_key, '/') END AS storage_key FROM emoji_items WHERE (CASE WHEN storage_key LIKE 'tg:%' THEN storage_key ELSE ltrim(storage_key, '/') END) IN (SELECT value FROM json_each(?))"
    ).bind(JSON.stringify(candidates)).all<{ storage_key: string }>();
    const keep = new Set((shared.results || []).map(item => item.storage_key));
    await new AssetStorage(env).deleteFiles(candidates.filter(path => !keep.has(path)));
    return true;
  } catch {
    await logSanitizedCleanupEvent(env, 'emoji_media_cleanup', 'MEDIA_CLEANUP_INCOMPLETE', requestId);
    return false;
  }
}
