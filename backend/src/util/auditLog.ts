import { AuthUser } from "../types";

export interface AuditActionOptions {
  actionType: string;
  description: string;
  targetType?: string | null;
  targetId?: string | null;
  metadata?: Record<string, any> | null;
  source?: "server" | "client";
  // Internal callers supply constant SQL only; all resource values stay bound.
  condition?: { sql: string; bindings: (string | number | null)[] };
}

const FORBIDDEN_METADATA_KEY_REGEX = /(token|secret|password|auth|answer|option|questiontext|credential|phone|username|api_?key|secret_?key)/i;

export function sanitizeMetadata(metadata?: Record<string, any> | null): string | null {
  if (!metadata || typeof metadata !== "object") return null;
  const safeObj: Record<string, any> = {};

  for (const [k, v] of Object.entries(metadata)) {
    if (FORBIDDEN_METADATA_KEY_REGEX.test(k)) continue;
    if (v === undefined) continue;

    if (typeof v === "string") {
      safeObj[k] = v.length > 200 ? v.substring(0, 200) + "..." : v;
    } else if (typeof v === "number" || typeof v === "boolean" || v === null) {
      safeObj[k] = v;
    } else if (Array.isArray(v)) {
      safeObj[k] = v.slice(0, 50).map((item) => {
        if (typeof item === "string") return item.length > 100 ? item.substring(0, 100) + "..." : item;
        if (typeof item === "number" || typeof item === "boolean") return item;
        return null;
      });
    } else if (typeof v === "object") {
      const nested: Record<string, any> = {};
      for (const [nk, nv] of Object.entries(v)) {
        if (FORBIDDEN_METADATA_KEY_REGEX.test(nk)) continue;
        if (typeof nv === "string") nested[nk] = nv.length > 100 ? nv.substring(0, 100) + "..." : nv;
        else if (typeof nv === "number" || typeof nv === "boolean") nested[nk] = nv;
      }
      safeObj[k] = nested;
    }
  }

  const serialized = JSON.stringify(safeObj);
  if (serialized.length <= 2048) return serialized;

  // Truncating serialized JSON corrupts Recent Actions metadata. Keep only
  // complete, sanitized entries that fit the bound.
  const bounded: Record<string, any> = {};
  for (const [key, value] of Object.entries(safeObj)) {
    const candidate = JSON.stringify({ ...bounded, [key]: value });
    if (candidate.length <= 2048) bounded[key] = value;
  }
  return JSON.stringify(bounded);
}

export function prepareAdminAuditLog(
  db: D1Database,
  user: AuthUser,
  options: AuditActionOptions
): { id: string; stmt: D1PreparedStatement } {
  const id = crypto.randomUUID();
  const actionType = String(options.actionType || "UNKNOWN_ACTION").trim().substring(0, 64);
  const description = String(options.description || "").trim().substring(0, 500);
  const adminEmail = String(user?.email || "unknown_admin@eve.app").trim().toLowerCase().substring(0, 254);
  const actorUid = user?.uid ? String(user.uid).trim().substring(0, 128) : null;
  const targetType = options.targetType ? String(options.targetType).trim().substring(0, 64) : null;
  const targetId = options.targetId ? String(options.targetId).trim().substring(0, 128) : null;
  const metadata = sanitizeMetadata(options.metadata);
  const source = options.source === "client" ? "client" : "server";
  const now = Date.now();

  const stmt = db
    .prepare(
      `INSERT INTO admin_audit_log (id, action_type, description, admin_email, timestamp, actor_uid, target_type, target_id, metadata, source)
       SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?${options.condition ? ` WHERE ${options.condition.sql}` : ""}`
    )
    .bind(id, actionType, description, adminEmail, now, actorUid, targetType, targetId, metadata, source,
      ...(options.condition?.bindings || []));

  return { id, stmt };
}

/**
 * Administrative mutations and their audit records must commit atomically.
 * A missing audit migration is an operational failure, never permission to
 * execute privileged changes without a Recent Actions record.
 */
export async function runBatch(
  db: D1Database,
  statements: D1PreparedStatement[]
): Promise<any[]> {
  if (typeof db.batch !== "function") {
    throw new Error("Atomic D1 batch is required for audited admin changes.");
  }
  return db.batch(statements);
}

export async function recordAdminAction(
  db: D1Database,
  user: AuthUser,
  options: AuditActionOptions
): Promise<string> {
  const { id, stmt } = prepareAdminAuditLog(db, user, options);
  await stmt.run();
  return id;
}

export const AUDIT_LOG_SENTINEL_ACTION = "AUDIT_LOG_CLEARED";

export const AUDIT_CATEGORY_PREDICATES: Record<string, string> = {
  exams:
    "(action_type LIKE 'EXAM_%' OR action_type LIKE 'TEST_%' OR action_type LIKE 'GENERATED_TEST_%' OR action_type LIKE 'QUESTION_%' OR action_type LIKE 'SYLLABUS_%' OR action_type LIKE 'GENERATE_%' OR action_type = 'ASSEMBLE_FROM_BANK' OR action_type = 'JOB_RETRIED')",
  students:
    "(action_type LIKE 'USER_%' OR action_type LIKE 'PREMIUM_%' OR action_type LIKE 'PAYMENT_%')",
  content:
    "(action_type LIKE 'POLL_%' OR action_type LIKE 'BROADCAST_%' OR action_type LIKE 'BANNER_%' OR action_type LIKE 'REPORT_%' OR action_type LIKE 'FLAGGED_%' OR action_type LIKE 'ANNOUNCEMENT_CHANNEL_%' OR action_type LIKE 'FEEDBACK_%' OR action_type LIKE 'APP_CONTENT_%' OR action_type = 'FLOATING_LINK_UPDATED')",
};

export interface ClearAuditLogInput {
  category?: string;
  typesRaw?: string;
  olderThanDaysRaw?: string | number | null;
  reason?: string;
}

export interface ClearAuditLogResult {
  ok: boolean;
  status?: 400;
  code?: string;
  error?: string;
  deletedCount?: number;
  sentinelId?: string;
  olderThanDays?: number | null;
  cutoffTs?: number | null;
}

/**
 * Safely clears matching audit logs while preserving immutable AUDIT_LOG_CLEARED
 * sentinel entries, honoring optional olderThanDays retention, and atomically
 * recording a fresh AUDIT_LOG_CLEARED accountability entry.
 */
export async function clearAuditLogWithSentinel(
  db: D1Database,
  user: AuthUser,
  input: ClearAuditLogInput
): Promise<ClearAuditLogResult> {
  const category = String(input.category || "").trim().toLowerCase();
  const typesRaw = String(input.typesRaw || "").trim();
  const reason = String(input.reason || "").trim().slice(0, 200);

  let olderThanDays: number | null = null;
  let cutoffTs: number | null = null;
  if (input.olderThanDaysRaw !== undefined && input.olderThanDaysRaw !== null && String(input.olderThanDaysRaw).trim() !== "") {
    const parsedDays = Number(input.olderThanDaysRaw);
    if (!Number.isInteger(parsedDays) || parsedDays < 1 || parsedDays > 36500) {
      return {
        ok: false,
        status: 400,
        code: "INVALID_RETENTION_DAYS",
        error: "olderThanDays must be an integer between 1 and 36500",
      };
    }
    olderThanDays = parsedDays;
    cutoffTs = Date.now() - parsedDays * 86_400_000;
  }

  const conditions: string[] = ["action_type != ?"];
  const bindings: (string | number)[] = [AUDIT_LOG_SENTINEL_ACTION];
  let scopeLabel = "all";
  let parsedTypes: string[] | undefined;

  if (typesRaw) {
    const types = typesRaw
      .split(",")
      .map((t) => t.trim().toUpperCase())
      .filter(Boolean);
    if (types.length === 0 || types.length > 50 || types.some((t) => !/^[A-Z0-9_]{3,64}$/.test(t))) {
      return { ok: false, status: 400, code: "INVALID_TYPES", error: "Invalid types parameter" };
    }
    if (types.includes(AUDIT_LOG_SENTINEL_ACTION)) {
      return {
        ok: false,
        status: 400,
        code: "CANNOT_DELETE_AUDIT_SENTINEL",
        error: "AUDIT_LOG_CLEARED sentinel entries are immutable and cannot be deleted",
      };
    }
    parsedTypes = types;
    scopeLabel = `types:${types.length}`;
    const placeholders = types.map(() => "?").join(",");
    conditions.push(`action_type IN (${placeholders})`);
    bindings.push(...types);
  } else if (category && category !== "all") {
    scopeLabel = category;
    if (category === "system") {
      conditions.push(`NOT (${AUDIT_CATEGORY_PREDICATES.exams} OR ${AUDIT_CATEGORY_PREDICATES.students} OR ${AUDIT_CATEGORY_PREDICATES.content})`);
    } else if (AUDIT_CATEGORY_PREDICATES[category]) {
      conditions.push(AUDIT_CATEGORY_PREDICATES[category]);
    } else {
      return { ok: false, status: 400, code: "INVALID_CATEGORY", error: "Invalid audit log category" };
    }
  }

  if (cutoffTs !== null) {
    conditions.push("timestamp < ?");
    bindings.push(cutoffTs);
  }

  const whereSql = `WHERE ${conditions.join(" AND ")}`;
  const countRow = await db
    .prepare(`SELECT COUNT(*) AS cnt FROM admin_audit_log ${whereSql}`)
    .bind(...bindings)
    .first<{ cnt: number }>();
  const expectedDeleted = Number(countRow?.cnt || 0);

  const delStmt = db.prepare(`DELETE FROM admin_audit_log ${whereSql}`).bind(...bindings);
  const descParts = [`Cleared ${expectedDeleted} audit log entry(ies) (${scopeLabel})`];
  if (olderThanDays !== null) descParts.push(`older than ${olderThanDays}d`);
  if (reason) descParts.push(`reason: ${reason}`);

  const { id: sentinelId, stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: AUDIT_LOG_SENTINEL_ACTION,
    description: descParts.join("; "),
    targetType: "admin_audit_log",
    targetId: scopeLabel,
    metadata: {
      category: category || "all",
      ...(parsedTypes ? { types: parsedTypes } : {}),
      ...(olderThanDays !== null ? { olderThanDays, cutoffTs } : {}),
      ...(reason ? { reason } : {}),
      deletedCount: expectedDeleted,
    },
  });

  const results = await runBatch(db, [delStmt, auditStmt]);
  const deletedCount = Number(results?.[0]?.meta?.changes ?? expectedDeleted);

  return {
    ok: true,
    deletedCount,
    sentinelId,
    olderThanDays,
    cutoffTs,
  };
}
