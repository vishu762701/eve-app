import { Hono } from 'hono';
import { getAdminPermissions } from '../auth';
import { requireAnyPermission, requirePermission } from '../middleware/authMiddleware';
import { AuthUser, Env } from '../types';
import { prepareAdminAuditLog, runBatch } from '../util/auditLog';
import { checkFcmAuthHealth } from '../util/fcmPush';
import { retiredAiEndpointResponse } from '../util/retiredAi';
import { getMonthlyApiUsage } from '../util/usageTracker';

export const monitoringRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

export interface HealthCheckEntry {
  status: 'verified' | 'configured' | 'unconfigured' | 'degraded' | 'unavailable';
  latencyMs: number;
  checkedAt: number;
  detail: string;
}

const HEALTH_CACHE_TTL_MS = 45_000;
const HEALTH_EXTERNAL_TIMEOUT_MS = 5_000;
const BILLING_CRON_STALE_MS = 36 * 3_600_000;

let cachedHealthResponse: {
  expiresAt: number;
  payload: {
    data: Record<string, HealthCheckEntry>;
    deployment: {
      workerVersion: string;
      latestMigration: string | null;
      appliedMigrationsCount: number;
      checkedAt: number;
      cached?: boolean;
    };
  };
} | null = null;

export function resetHealthCacheForTests() {
  cachedHealthResponse = null;
}

async function runTimedCheck(
  fn: () => Promise<{ status: HealthCheckEntry['status']; detail: string }>
): Promise<HealthCheckEntry> {
  const start = Date.now();
  try {
    const res = await fn();
    const done = Date.now();
    return {
      status: res.status,
      latencyMs: Math.max(0, done - start),
      checkedAt: done,
      detail: res.detail,
    };
  } catch (err) {
    const done = Date.now();
    const msg = err instanceof Error ? err.message : 'Check failed';
    return {
      status: 'unavailable',
      latencyMs: Math.max(0, done - start),
      checkedAt: done,
      detail: msg.slice(0, 180),
    };
  }
}

monitoringRoutes.get('/overview', requirePermission("view_analytics_logs"), async (c) => {
  const totals = await c.env.DB.prepare(`SELECT
    (SELECT COUNT(*) FROM users) AS users,
    (SELECT COUNT(*) FROM exams) AS exams,
    (SELECT COUNT(*) FROM generated_tests WHERE status IN ('live', 'published')) AS publishedTests,
    (SELECT COUNT(*) FROM questions) + (SELECT COALESCE(SUM(question_count), 0) FROM generated_tests) AS questions,
    (SELECT COUNT(*) FROM attempts) AS attempts`).first();
  const { results: activity } = await c.env.DB.prepare('SELECT id, exam_name, timestamp, counted FROM attempts ORDER BY timestamp DESC LIMIT 20').all();
  return c.json({ success: true, data: { totals, activity } });
});

monitoringRoutes.get('/health', requirePermission("view_analytics_logs"), async (c) => {
  const refreshRaw = String(c.req.query('refresh') || '').trim().toLowerCase();
  const forceRefresh = refreshRaw === '1' || refreshRaw === 'true';
  const now = Date.now();

  if (!forceRefresh && cachedHealthResponse && cachedHealthResponse.expiresAt > now) {
    return c.json({
      success: true,
      data: cachedHealthResponse.payload.data,
      deployment: { ...cachedHealthResponse.payload.deployment, cached: true },
    });
  }

  let latestMigration: string | null = null;
  let appliedMigrationsCount = 0;

  const checkEntries = await Promise.allSettled([
    // 1. Worker API
    runTimedCheck(async () => ({
      status: 'verified',
      detail: 'Authenticated admin request reached Cloudflare Worker API',
    })),

    // 2. D1 Database + latest migration (preserves generation_jobs compatibility)
    runTimedCheck(async () => {
      if (!c.env.DB) {
        return { status: 'unconfigured', detail: 'D1 binding is missing' };
      }
      const coreStmts = [
        c.env.DB.prepare('SELECT 1 AS ok'),
        c.env.DB.prepare('SELECT id FROM generation_jobs LIMIT 1'),
        c.env.DB.prepare('SELECT id FROM operation_events LIMIT 1'),
        c.env.DB.prepare('SELECT id FROM admin_audit_log LIMIT 1'),
      ];
      try {
        if (typeof c.env.DB.batch === 'function') {
          await c.env.DB.batch(coreStmts);
        } else {
          await Promise.all(coreStmts.map((s) => s.first()));
        }
      } catch {
        return { status: 'degraded', detail: 'D1 query or required schema check failed (generation_jobs / operation_events / admin_audit_log)' };
      }
      try {
        const [latestRow, countRow] = await Promise.all([
          c.env.DB.prepare('SELECT name FROM d1_migrations ORDER BY id DESC LIMIT 1').first<{ name?: string }>(),
          c.env.DB.prepare('SELECT COUNT(*) AS cnt FROM d1_migrations').first<{ cnt?: number }>(),
        ]);
        latestMigration = latestRow?.name ? String(latestRow.name) : null;
        appliedMigrationsCount = Number(countRow?.cnt || 0);
      } catch {
        // d1_migrations may be absent in isolated synthetic test DBs
      }
      const migSuffix = latestMigration
        ? ` • latest migration: ${latestMigration} (${appliedMigrationsCount} applied)`
        : '';
      return {
        status: 'verified',
        detail: `D1 query, audit log, and generation_jobs schema verified${migSuffix}`,
      };
    }),

    // 3. Firebase Auth JWKS reachability (5s timeout)
    runTimedCheck(async () => {
      if (!c.env.FIREBASE_PROJECT_ID) {
        return { status: 'unconfigured', detail: 'FIREBASE_PROJECT_ID is not configured on Worker' };
      }
      const response = await fetch(
        'https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com',
        { signal: AbortSignal.timeout(HEALTH_EXTERNAL_TIMEOUT_MS) }
      );
      const body = (await response.json().catch(() => null)) as { keys?: unknown[] } | null;
      if (response.ok && Array.isArray(body?.keys) && body.keys.length > 0) {
        return {
          status: 'verified',
          detail: 'Firebase Auth public JWKS signing keys are reachable',
        };
      }
      return {
        status: 'degraded',
        detail: `Firebase Auth JWKS returned HTTP ${response.status} or empty keys`,
      };
    }),

    // 4. Telegram Media Vault configuration check
    runTimedCheck(async () => {
      const hasToken = Boolean(c.env.TELEGRAM_BOT_TOKEN?.trim());
      const hasChannel = Boolean(c.env.TELEGRAM_MEDIA_CHANNEL_ID?.trim());
      if (hasToken && hasChannel) {
        return {
          status: 'configured',
          detail: 'Telegram Media Vault credentials are configured (storage upload/download is not probed on read-only check)',
        };
      }
      return {
        status: 'unconfigured',
        detail: 'Set TELEGRAM_BOT_TOKEN and TELEGRAM_MEDIA_CHANNEL_ID on Worker to enable Media Vault',
      };
    }),

    // 5. EVE Remote MCP availability/configuration
    runTimedCheck(async () => {
      const hasMcpSecret = Boolean(c.env.EVE_MCP_SECRET?.trim());
      if (hasMcpSecret) {
        return {
          status: 'configured',
          detail: 'EVE Remote MCP (/mcp) is enabled with secret configured (test generation runs via MCP)',
        };
      }
      return {
        status: 'unconfigured',
        detail: 'EVE_MCP_SECRET is not configured on Worker',
      };
    }),

    // 6. FCM service account OAuth token / config validation (not live device delivery)
    runTimedCheck(async () => checkFcmAuthHealth(c.env, HEALTH_EXTERNAL_TIMEOUT_MS)),

    // 7. Play Billing & Expiry Cron status from real D1 timestamps (no fake live Play ping)
    runTimedCheck(async () => {
      if (!c.env.DB) {
        return { status: 'unconfigured', detail: 'D1 binding is missing' };
      }
      const hasPlaySa = Boolean(c.env.GOOGLE_PLAY_SERVICE_ACCOUNT_JSON?.trim());
      let lastVerifiedPlayAt: number | null = null;
      let lastRtdnAt: number | null = null;
      let lastCronAt: number | null = null;

      try {
        const playRow = await c.env.DB.prepare(
          `SELECT MAX(created_at) AS ts FROM premium_entitlement_grants WHERE UPPER(source) LIKE 'PLAY%'`
        ).first<{ ts?: number | null }>();
        if (playRow?.ts) lastVerifiedPlayAt = Number(playRow.ts);
      } catch { /* table may not exist in older synthetic DBs */ }

      try {
        const rtdnRow = await c.env.DB.prepare(
          `SELECT MAX(created_at) AS ts FROM premium_payment_events WHERE UPPER(provider) LIKE '%PLAY%' OR UPPER(event_type) LIKE '%RTDN%'`
        ).first<{ ts?: number | null }>();
        if (rtdnRow?.ts) lastRtdnAt = Number(rtdnRow.ts);
      } catch { /* optional table */ }

      try {
        const cronRow = await c.env.DB.prepare(
          `SELECT MAX(sent_at) AS ts FROM premium_expiry_notifications`
        ).first<{ ts?: number | null }>();
        if (cronRow?.ts) lastCronAt = Number(cronRow.ts);
      } catch { /* optional table */ }

      const fmt = (ts: number | null) =>
        ts && ts > 0 ? new Date(ts).toISOString().replace('T', ' ').slice(0, 16) + 'Z' : 'none yet';
      const cronStale = lastCronAt !== null && Date.now() - lastCronAt > BILLING_CRON_STALE_MS;
      const parts = [
        `Play config: ${hasPlaySa ? 'configured' : 'missing'}`,
        `last Play verify: ${fmt(lastVerifiedPlayAt)}`,
        `last RTDN: ${fmt(lastRtdnAt)}`,
        `last expiry cron note: ${fmt(lastCronAt)}${cronStale ? ' (stale >36h)' : ''}`,
      ];
      return {
        status: !hasPlaySa ? 'unconfigured' : cronStale ? 'degraded' : 'configured',
        detail: parts.join(' • ') + ' (DB timestamps only; no live Play API ping)',
      };
    }),
  ]);

  const keys = ['worker', 'database', 'firebase_auth', 'media_vault', 'mcp', 'fcm', 'billing_cron'] as const;
  const checks: Record<string, HealthCheckEntry> = {};
  const fallbackNow = Date.now();
  keys.forEach((key, idx) => {
    const settled = checkEntries[idx];
    if (settled.status === 'fulfilled') {
      checks[key] = settled.value;
    } else {
      checks[key] = {
        status: 'unavailable',
        latencyMs: 0,
        checkedAt: fallbackNow,
        detail: String(settled.reason || 'Health check failed').slice(0, 180),
      };
    }
  });

  const workerVersion = String(c.env.CF_VERSION_METADATA?.id || c.env.APP_VERSION || 'live').trim() || 'live';
  const deployment = {
    workerVersion,
    latestMigration,
    appliedMigrationsCount,
    checkedAt: fallbackNow,
    cached: false,
  };

  // Never poison cache with degraded/unavailable checks on explicit refresh failure
  const hasCoreFailure =
    checks.database.status === 'unavailable' || checks.database.status === 'degraded';
  if (!forceRefresh || !hasCoreFailure) {
    cachedHealthResponse = {
      expiresAt: fallbackNow + HEALTH_CACHE_TTL_MS,
      payload: {
        data: checks,
        deployment: { workerVersion, latestMigration, appliedMigrationsCount, checkedAt: fallbackNow },
      },
    };
  }

  return c.json({ success: true, data: checks, deployment });
});

// Bounded pages. No user IDs, answer payloads, tokens or provider raw messages.
monitoringRoutes.get('/operations', requireAnyPermission("manage_generated_tests", "view_analytics_logs", "manage_exams"), async (c) => {
  const offset = Number(c.req.query('offset') || 0);
  if (!Number.isInteger(offset) || offset < 0 || offset > 10000) return c.json({ success: false, error: 'Invalid page offset' }, 400);
  const db = c.env.DB;
  const [jobs, failures, submissions] = await Promise.all([
    db.prepare('SELECT * FROM generation_jobs ORDER BY started_at DESC, id DESC LIMIT 25 OFFSET ?').bind(offset).all(),
    db.prepare('SELECT * FROM operation_events ORDER BY timestamp DESC, id DESC LIMIT 25 OFFSET ?').bind(offset).all(),
    db.prepare('SELECT id, exam_name, timestamp, counted FROM attempts ORDER BY timestamp DESC, id DESC LIMIT 25 OFFSET ?').bind(offset).all(),
  ]);
  return c.json({ success: true, data: { jobs: jobs.results || [], failures: failures.results || [], submissions: submissions.results || [], nextOffset: [jobs, failures, submissions].some((r) => r.results?.length === 25) && offset < 10000 ? offset + 25 : null } });
});

monitoringRoutes.post('/jobs/:id/retry', requirePermission("manage_generated_tests"), async (c) => {
  return retiredAiEndpointResponse(c, 'Server-side AI generation job retry');
});

// ----------------------------------------------------------------------------
// Crash Center, App Errors & Security Monitor Endpoints
// Protected by router-wide requirePermission("view_analytics_logs")
// ----------------------------------------------------------------------------
function describeTopFrameLocation(topFrame: string): string {
  const frame = (topFrame || "").trim();
  if (!frame) return "Unknown app screen";
  const withoutArgs = frame.split("(")[0].trim();
  const segments = withoutArgs.split(".");
  const className = segments.length >= 2 ? segments[segments.length - 2] : withoutArgs;
  const methodName = segments.length >= 2 ? segments[segments.length - 1] : "";
  const lineMatch = frame.match(/:(\d+)\)/);
  const lineSuffix = lineMatch ? ` (line ${lineMatch[1]})` : "";

  const screenMap: Record<string, string> = {
    EveTestPlayerFragment: "Test Player screen",
    EveTestResultFragment: "Test Result & Review screen",
    EveExamTestsFragment: "Exam Tests list",
    EveLeaderboardFragment: "Leaderboard screen",
    EveResultHistoryFragment: "Result History screen",
    EveAnnouncementsFragment: "Announcements",
    EveAdminBroadcastsFragment: "Announcements screen",
    EveAdminControlCenterActivity: "Admin Control Center",
    EveAdminExamsFragment: "Admin Exams screen",
    EveAdminStudentsFragment: "Admin Students directory",
    EveAdminStudentDetailFragment: "Admin Student Profile screen",
    EveAdminFeedbackFragment: "Admin Feedback screen",
    EveAdminRolesFragment: "Admin Roles screen",
    EveAdminAuditLogFragment: "Admin Audit Log screen",
    EveBackendClient: "Cloud API sync",
    DialogsActivity: "Exams Home screen",
    ProfileActivity: "Profile screen",
    SettingsActivity: "Settings screen",
    Theme: "App Theme & Colors",
  };

  const friendlyModule = screenMap[className] || className.replace(/^Eve/, "EVE ");
  return methodName ? `${friendlyModule} in ${methodName}()${lineSuffix}` : `${friendlyModule}${lineSuffix}`;
}

function buildPlainEnglishCrashInfo(
  exceptionClass: string,
  topFrame: string,
  sanitizedMessage: string,
  suggestedCause: string
): { plainEnglishSummary: string; whereItHappened: string } {
  const ex = (exceptionClass || "").trim();
  const msg = (sanitizedMessage || "").trim();
  const whereItHappened = describeTopFrameLocation(topFrame);

  let causeText: string;
  if (ex.includes("NullPointerException")) {
    causeText = "The app tried to read a missing or uninitialized value";
  } else if (ex.includes("OutOfMemoryError")) {
    causeText = "The device ran out of memory while loading images, animations, or exam data";
  } else if (ex.includes("IllegalStateException")) {
    causeText = "A screen or background task ran in an unexpected lifecycle state";
  } else if (ex.includes("IndexOutOfBoundsException")) {
    causeText = "A list, question, or option index went out of range";
  } else if (ex.includes("ClassCastException")) {
    causeText = "An incompatible view or data model type was encountered";
  } else if (ex.includes("BadTokenException")) {
    causeText = "A popup dialog tried to open after its screen was already closed";
  } else if (ex.includes("SQLite")) {
    causeText = "Local device storage read or write failed";
  } else if (ex.includes("JSONException")) {
    causeText = "A server response could not be parsed cleanly";
  } else if (ex.includes("Timeout") || ex.includes("ConnectException") || ex.includes("UnknownHost")) {
    causeText = "Network connection timed out or could not reach the EVE server";
  } else if (ex.includes("SecurityException")) {
    causeText = "Android denied a required permission or security check";
  } else if (ex) {
    const shortEx = ex.includes(".") ? ex.substring(ex.lastIndexOf(".") + 1) : ex;
    causeText = `Unexpected ${shortEx} failure`;
  } else {
    causeText = suggestedCause && suggestedCause !== "no rule matched"
      ? suggestedCause
      : "Unexpected application error";
  }

  const cleanSnippet = msg && msg.length <= 120 ? `: ${msg}` : "";
  return {
    plainEnglishSummary: `${causeText}${cleanSnippet}`,
    whereItHappened,
  };
}

function enrichCrashSignatureRow(row: any) {
  if (!row) return row;
  const info = buildPlainEnglishCrashInfo(
    String(row.exception_class || ""),
    String(row.top_frame || ""),
    String(row.sanitized_message || ""),
    String(row.suggested_cause || "")
  );
  return {
    ...row,
    plainEnglishSummary: info.plainEnglishSummary,
    whereItHappened: info.whereItHappened,
  };
}

monitoringRoutes.get('/crashes', requirePermission("view_analytics_logs"), async (c) => {
  if (!c.env.DB) {
    return c.json({ success: false, error: "Database unavailable" }, 503);
  }
  const statusParam = (c.req.query("status") || "open").trim().toLowerCase();
  let whereSql = "WHERE COALESCE(status, 'open') = 'open'";
  const bindings: any[] = [];
  if (statusParam === "resolved") {
    whereSql = "WHERE status = 'resolved'";
  } else if (statusParam === "all") {
    whereSql = "";
  }
  const { results } = await c.env.DB.prepare(`
    SELECT signature, exception_class, top_frame, sanitized_message, first_seen, last_seen, occurrence_count, status, suggested_cause
    FROM crash_signatures
    ${whereSql}
    ORDER BY last_seen DESC LIMIT 100
  `).bind(...bindings).all();
  return c.json({ success: true, data: (results || []).map(enrichCrashSignatureRow) });
});

monitoringRoutes.get('/crashes/:signature', requirePermission("view_analytics_logs"), async (c) => {
  if (!c.env.DB) {
    return c.json({ success: false, error: "Database unavailable" }, 503);
  }
  const signature = c.req.param("signature");
  const sigRow = await c.env.DB.prepare(`
    SELECT signature, exception_class, top_frame, sanitized_message, first_seen, last_seen, occurrence_count, status, suggested_cause
    FROM crash_signatures
    WHERE signature = ?
  `).bind(signature).first();

  if (!sigRow) {
    return c.json({ success: false, error: "Crash signature not found" }, 404);
  }

  const { results: incidents } = await c.env.DB.prepare(`
    SELECT id, app_version_name, app_version_code, android_sdk, device_model, anr_or_exit_reason, sanitized_frames_json, timestamp, is_synthetic
    FROM crash_incidents
    WHERE signature = ?
    ORDER BY timestamp DESC LIMIT 20
  `).bind(signature).all();

  return c.json({ success: true, data: { signature: enrichCrashSignatureRow(sigRow), incidents: incidents || [] } });
});

monitoringRoutes.post('/crashes/:signature/resolve', requirePermission("view_analytics_logs"), async (c) => {
  if (!c.env.DB) {
    return c.json({ success: false, error: "Database unavailable" }, 503);
  }
  const db = c.env.DB;
  const user = c.get("user");
  const signature = (c.req.param("signature") || "").trim();
  if (!signature) {
    return c.json({ success: false, error: "Crash signature is required" }, 400);
  }

  const existing = await db
    .prepare("SELECT signature, exception_class, status FROM crash_signatures WHERE signature = ?")
    .bind(signature)
    .first<{ signature: string; exception_class: string; status: string }>();
  if (!existing) {
    return c.json({ success: false, error: "Crash signature not found" }, 404);
  }

  const updateStmt = db
    .prepare("UPDATE crash_signatures SET status = 'resolved' WHERE signature = ?")
    .bind(signature);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "CRASH_RESOLVED",
    description: `Marked crash signature '${existing.exception_class}' (${signature}) as resolved`,
    targetType: "crash_signature",
    targetId: signature,
  });
  await runBatch(db, [updateStmt, auditStmt]);

  return c.json({ success: true, data: { signature, status: "resolved" } });
});

monitoringRoutes.delete('/crashes/:signature', requirePermission("view_analytics_logs"), async (c) => {
  if (!c.env.DB) {
    return c.json({ success: false, error: "Database unavailable" }, 503);
  }
  const db = c.env.DB;
  const user = c.get("user");
  const perms = await getAdminPermissions(db, user?.email, c.env);
  if (!perms?.isOwner) {
    return c.json({ success: false, error: "Only the Owner can permanently delete crash signatures" }, 403);
  }

  const signature = (c.req.param("signature") || "").trim();
  if (!signature) {
    return c.json({ success: false, error: "Crash signature is required" }, 400);
  }
  const existing = await db
    .prepare("SELECT signature, exception_class FROM crash_signatures WHERE signature = ?")
    .bind(signature)
    .first<{ signature: string; exception_class: string }>();
  if (!existing) {
    return c.json({ success: false, error: "Crash signature not found" }, 404);
  }

  const delIncidents = db.prepare("DELETE FROM crash_incidents WHERE signature = ?").bind(signature);
  const delSig = db.prepare("DELETE FROM crash_signatures WHERE signature = ?").bind(signature);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "CRASH_DELETED",
    description: `Deleted crash signature '${existing.exception_class}' (${signature})`,
    targetType: "crash_signature",
    targetId: signature,
  });
  await runBatch(db, [delIncidents, delSig, auditStmt]);

  return c.json({ success: true, data: { signature, deleted: true } });
});

monitoringRoutes.get('/security-events', requirePermission("view_analytics_logs"), async (c) => {
  if (!c.env.DB) {
    return c.json({ success: false, error: "Database unavailable" }, 503);
  }
  const limitRaw = parseInt(c.req.query("limit") || "60", 10);
  const limit = Math.max(1, Math.min(isNaN(limitRaw) ? 60 : limitRaw, 100));

  const { results } = await c.env.DB.prepare(`
    SELECT id, operation, timestamp, category, status, retryable, correlation_id
    FROM operation_events
    ORDER BY timestamp DESC, id DESC
    LIMIT ?
  `).bind(limit).all<any>();

  let securityCount = 0;
  let errorCount = 0;

  const events = (results || []).map((row) => {
    const category = String(row.category || "BACKEND_FAILURE").toUpperCase();
    const operation = String(row.operation || "operation").toLowerCase();
    const status = Number(row.status || 500);
    const correlation = String(row.correlation_id || "");

    const isSecurity = category === "AUTHENTICATION" || category === "AUTHORIZATION" || category === "RATE_LIMIT";
    const kind = isSecurity ? "security" : "app_error";
    if (isSecurity) {
      securityCount++;
    } else {
      errorCount++;
    }

    let severity = "low";
    if (category === "AUTHORIZATION" || status >= 500) {
      severity = "high";
    } else if (category === "RATE_LIMIT" || category === "AUTHENTICATION") {
      severity = "medium";
    }

    let plainEnglishTitle = "Backend Operation Error";
    let plainEnglishDetail = `${operation} returned HTTP ${status}`;
    if (category === "AUTHORIZATION") {
      plainEnglishTitle = "Unauthorized Admin Access Blocked";
      plainEnglishDetail = `A non-admin or unpermitted request was blocked with HTTP ${status} (${operation}).`;
    } else if (category === "AUTHENTICATION") {
      plainEnglishTitle = "Rejected Authentication Attempt";
      plainEnglishDetail = `An invalid, missing, or expired credential was rejected with HTTP ${status} (${operation}).`;
    } else if (category === "RATE_LIMIT") {
      plainEnglishTitle = "Rate Limit Protection Triggered";
      plainEnglishDetail = `Excessive request burst was throttled with HTTP 429 (${operation}).`;
    } else if (operation === "submission") {
      plainEnglishTitle = status >= 500 ? "Test Submission Server Error" : "Test Submission Rejected";
      plainEnglishDetail = `A student test submission ended with HTTP ${status} (${category.toLowerCase()}).`;
    } else if (operation === "generation") {
      plainEnglishTitle = status >= 500 ? "AI Test Generation Failed" : "AI Generation Request Rejected";
      plainEnglishDetail = `An AI test generation job failed with HTTP ${status} (${category.toLowerCase()}).`;
    }

    if (correlation && correlation.includes("path=")) {
      plainEnglishDetail += ` • ${correlation}`;
    }

    return {
      id: String(row.id || ""),
      kind,
      severity,
      operation,
      category,
      status,
      retryable: Boolean(row.retryable),
      correlationId: correlation,
      plainEnglishTitle,
      plainEnglishDetail,
      timestamp: Number(row.timestamp || 0),
    };
  });

  return c.json({
    success: true,
    data: {
      events,
      securityCount,
      errorCount,
    },
  });
});

// GET /api/admin/system/incidents-board - Unified crashes, API usage, cron status & AI generation errors
monitoringRoutes.get('/incidents-board', requirePermission("view_analytics_logs"), async (c) => {
  const db = c.env.DB;
  const now = Date.now();
  const [openCrashesRow, topCrashRes, apiUsage, genErrorsRes, failedJobsRes, latestGenLog, schedRow, autoGenCountRow, staleLeaseRow] = await Promise.all([
    db.prepare("SELECT COUNT(*) AS count FROM crash_signatures WHERE status = 'open'").bind().first<{ count: number }>().catch(() => ({ count: 0 })),
    db.prepare("SELECT signature, exception_class, top_frame, sanitized_message, occurrence_count, last_seen, suggested_cause FROM crash_signatures WHERE status = 'open' ORDER BY last_seen DESC LIMIT 5").bind().all<any>().catch(() => ({ results: [] })),
    getMonthlyApiUsage(db).catch(() => null),
    db.prepare("SELECT id, exam_name, category, last_generation_status, last_generation_error, last_generation_time FROM exams WHERE LOWER(COALESCE(last_generation_status, '')) = 'failed' OR COALESCE(last_generation_error, '') != '' ORDER BY last_generation_time DESC LIMIT 10").bind().all<any>().catch(() => ({ results: [] })),
    db.prepare("SELECT id, exam_id, status, error_category, started_at, completed_at FROM generation_jobs WHERE status = 'failed' ORDER BY started_at DESC LIMIT 10").bind().all<any>().catch(() => ({ results: [] })),
    db.prepare("SELECT id, exam_id, exam_name, status, message, timestamp FROM generation_logs ORDER BY timestamp DESC LIMIT 1").bind().first<any>().catch(() => null),
    db.prepare("SELECT COUNT(*) AS count FROM notifications WHERE status = 'scheduled' AND scheduled_at > 0").bind().first<{ count: number }>().catch(() => ({ count: 0 })),
    db.prepare("SELECT COUNT(*) AS count FROM exams WHERE auto_generation_enabled IS NULL OR auto_generation_enabled != 0").bind().first<{ count: number }>().catch(() => ({ count: 0 })),
    db.prepare("SELECT COUNT(*) AS count FROM exams WHERE generating_lock_until > 0 AND generating_lock_until < ?").bind(now).first<{ count: number }>().catch(() => ({ count: 0 })),
  ]);

  const topCrashes = (topCrashRes.results || []).map((row: any) => ({
    signature: String(row.signature || ""),
    occurrenceCount: Number(row.occurrence_count || 0),
    lastSeen: Number(row.last_seen || 0),
    ...buildPlainEnglishCrashInfo(
      String(row.exception_class || ""),
      String(row.top_frame || ""),
      String(row.sanitized_message || ""),
      String(row.suggested_cause || "")
    ),
  }));

  const generationErrors = (genErrorsRes.results || []).map((e: any) => ({
    examId: String(e.id || ""),
    examName: String(e.exam_name || "Exam"),
    category: String(e.category || ""),
    status: String(e.last_generation_status || "failed"),
    error: String(e.last_generation_error || ""),
    timestamp: Number(e.last_generation_time || 0),
  }));

  const failedJobs = (failedJobsRes.results || []).map((j: any) => ({
    id: String(j.id || ""),
    examId: String(j.exam_id || ""),
    errorCategory: String(j.error_category || "FAILED"),
    startedAt: Number(j.started_at || 0),
    completedAt: Number(j.completed_at || 0),
  }));

  return c.json({
    success: true,
    data: {
      openCrashesCount: Number(openCrashesRow?.count || 0),
      topCrashes,
      apiUsage,
      cronStatus: {
        lastRunAt: Number(latestGenLog?.timestamp || 0),
        lastStatus: String(latestGenLog?.status || "idle"),
        lastMessage: String(latestGenLog?.message || ""),
        autoGenExamsCount: Number(autoGenCountRow?.count || 0),
        pendingScheduledBroadcasts: Number(schedRow?.count || 0),
        staleLeasesCount: Number(staleLeaseRow?.count || 0),
      },
      generationErrors,
      failedJobs,
    },
  });
});

// GET /api/admin/system/timeline - Unified reverse-chronological crashes, generation failures & admin actions
monitoringRoutes.get('/timeline', requirePermission("view_analytics_logs"), async (c) => {
  if (!c.env.DB) {
    return c.json({ success: false, error: 'Database unavailable' }, 503);
  }
  const db = c.env.DB;
  const rawLimit = Number.parseInt(String(c.req.query('limit') ?? '25'), 10);
  const limit = Number.isFinite(rawLimit) && rawLimit > 0 ? Math.min(rawLimit, 50) : 25;
  const rawCat = String(c.req.query('category') || 'all').trim().toLowerCase();
  const category = rawCat === 'crash' || rawCat === 'generation_failure' || rawCat === 'admin_action' ? rawCat : 'all';

  type TimelineEntry = {
    id: string;
    category: 'crash' | 'generation_failure' | 'admin_action';
    severity: 'error' | 'warning' | 'info';
    title: string;
    subtitle: string;
    timestamp: number;
    actorOrSource: string;
    targetId: string;
  };

  const includeCrash = category === 'all' || category === 'crash';
  const includeGenFailure = category === 'all' || category === 'generation_failure';
  const includeAdminAction = category === 'all' || category === 'admin_action';

  const [incidentRows, signatureRows, failedJobsRows, auditRows] = await Promise.all([
    includeCrash
      ? db.prepare(
          `SELECT ci.id, ci.signature, ci.app_version_name, ci.device_model, ci.timestamp,
                  cs.exception_class, cs.top_frame, cs.sanitized_message, cs.suggested_cause, cs.status
           FROM crash_incidents ci
           LEFT JOIN crash_signatures cs ON cs.signature = ci.signature
           ORDER BY ci.timestamp DESC, ci.id DESC
           LIMIT ?`
        ).bind(limit).all<any>().catch(() => ({ results: [] }))
      : Promise.resolve({ results: [] }),
    includeCrash
      ? db.prepare(
          `SELECT signature, exception_class, top_frame, sanitized_message, occurrence_count, last_seen, status, suggested_cause
           FROM crash_signatures
           ORDER BY last_seen DESC, signature DESC
           LIMIT ?`
        ).bind(limit).all<any>().catch(() => ({ results: [] }))
      : Promise.resolve({ results: [] }),
    includeGenFailure
      ? db.prepare(
          `SELECT gj.id, gj.exam_id,
                  COALESCE(NULLIF(TRIM(e.exam_name), ''), gj.exam_name, gj.exam_id) AS exam_name,
                  gj.status, gj.error_category, gj.retryable, gj.started_at, gj.completed_at,
                  COALESCE(e.last_generation_error, '') AS last_error
           FROM generation_jobs gj
           LEFT JOIN exams e ON e.id = gj.exam_id
           WHERE LOWER(COALESCE(gj.status, '')) = 'failed'
           ORDER BY COALESCE(gj.completed_at, gj.started_at) DESC, gj.id DESC
           LIMIT ?`
        ).bind(limit).all<any>().catch(() => ({ results: [] }))
      : Promise.resolve({ results: [] }),
    includeAdminAction
      ? db.prepare(
          `SELECT id, action_type, description, admin_email, actor_uid, target_type, target_id, timestamp
           FROM admin_audit_log
           ORDER BY timestamp DESC, id DESC
           LIMIT ?`
        ).bind(limit).all<any>().catch(() => ({ results: [] }))
      : Promise.resolve({ results: [] }),
  ]);

  const timeline: TimelineEntry[] = [];
  const seenCrashSignatures = new Set<string>();

  for (const row of incidentRows.results || []) {
    const sig = String(row.signature || '');
    if (sig) seenCrashSignatures.add(sig);
    const info = buildPlainEnglishCrashInfo(
      String(row.exception_class || ''),
      String(row.top_frame || ''),
      String(row.sanitized_message || ''),
      String(row.suggested_cause || '')
    );
    const devicePart = [row.device_model, row.app_version_name].filter(Boolean).join(' • ');
    timeline.push({
      id: `crash:${String(row.id || sig)}`,
      category: 'crash',
      severity: String(row.status || 'open').toLowerCase() === 'resolved' ? 'info' : 'error',
      title: info.plainEnglishSummary,
      subtitle: devicePart ? `${info.whereItHappened} • ${devicePart}` : info.whereItHappened,
      timestamp: Number(row.timestamp || 0),
      actorOrSource: String(row.device_model || row.app_version_name || 'Android Client'),
      targetId: sig,
    });
  }

  for (const row of signatureRows.results || []) {
    const sig = String(row.signature || '');
    if (sig && seenCrashSignatures.has(sig)) continue;
    const info = buildPlainEnglishCrashInfo(
      String(row.exception_class || ''),
      String(row.top_frame || ''),
      String(row.sanitized_message || ''),
      String(row.suggested_cause || '')
    );
    const occ = Number(row.occurrence_count || 1);
    timeline.push({
      id: `crash:${sig}`,
      category: 'crash',
      severity: String(row.status || 'open').toLowerCase() === 'resolved' ? 'info' : 'error',
      title: info.plainEnglishSummary,
      subtitle: `${info.whereItHappened} • ${occ} occurrence${occ === 1 ? '' : 's'}`,
      timestamp: Number(row.last_seen || 0),
      actorOrSource: 'Crash Center',
      targetId: sig,
    });
  }

  for (const row of failedJobsRows.results || []) {
    const examName = String(row.exam_name || row.exam_id || 'Exam');
    const errCat = String(row.error_category || 'FAILED');
    const detail = String(row.last_error || '').trim();
    const subtitle = detail ? `${errCat} — ${detail.slice(0, 140)}` : errCat;
    timeline.push({
      id: `genfail:${String(row.id || '')}`,
      category: 'generation_failure',
      severity: Number(row.retryable || 0) === 1 ? 'warning' : 'error',
      title: `Generation failed • ${examName}`,
      subtitle,
      timestamp: Number(row.completed_at || row.started_at || 0),
      actorOrSource: errCat,
      targetId: String(row.exam_id || row.id || ''),
    });
  }

  for (const row of auditRows.results || []) {
    const actionType = String(row.action_type || 'ADMIN_ACTION');
    timeline.push({
      id: `audit:${String(row.id || '')}`,
      category: 'admin_action',
      severity: actionType === 'AUDIT_LOG_CLEARED' ? 'warning' : 'info',
      title: actionType,
      subtitle: String(row.description || ''),
      timestamp: Number(row.timestamp || 0),
      actorOrSource: String(row.admin_email || row.actor_uid || 'Admin'),
      targetId: String(row.target_id || ''),
    });
  }

  timeline.sort((a, b) => b.timestamp - a.timestamp);
  const sliced = timeline.slice(0, limit);
  return c.json({
    success: true,
    data: sliced,
    meta: { limit, category, totalMatched: timeline.length },
  });
});
