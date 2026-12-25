// ============================================================================
// D1 Rate Limiting Middleware (Two-Layer Architecture)
// ============================================================================

import { Context, Next } from "hono";
import { HTTPException } from "hono/http-exception";
import { AuthUser, Env } from "../types";
import { shouldEmitThrottledEvent } from "../util/performanceMetrics";

const RATE_LIMIT_CLEANUP_BATCH = 500;
const RATE_LIMIT_EVENT_THROTTLE_MS = 10_000;

/**
 * Executes atomic upsert on rate_limits table using SQLite RETURNING.
 * Fails closed on D1 database error.
 */
export async function checkRateLimit(
  db: D1Database,
  key: string,
  limit: number,
  windowSeconds: number = 60
): Promise<{ limited: boolean; retryAfter: number }> {
  const now = Math.floor(Date.now() / 1000);
  const resetAt = now + windowSeconds;

  try {
    const res = await db
      .prepare(
        `INSERT INTO rate_limits (key, count, reset_at)
         VALUES (?, 1, ?)
         ON CONFLICT(key) DO UPDATE SET
           count = CASE WHEN reset_at <= ? THEN 1 ELSE count + 1 END,
           reset_at = CASE WHEN reset_at <= ? THEN ? ELSE reset_at END
         RETURNING count, reset_at`
      )
      .bind(key, resetAt, now, now, resetAt)
      .first<{ count: number; reset_at: number }>();

    if (!res || !Number.isFinite(res.count) || !Number.isFinite(res.reset_at)) throw new Error("Rate-limit store unavailable");
    if (res.count > limit) {
      const retryAfter = Math.max(1, (res.reset_at || resetAt) - now);
      return { limited: true, retryAfter };
    }
  } catch (_e) {
    throw new HTTPException(503, { message: "Request protection is temporarily unavailable. Please retry." });
  }

  return { limited: false, retryAfter: 0 };
}

async function checkRateLimitsBatch(
  db: D1Database,
  checks: Array<{ key: string; limit: number; windowSeconds: number }>
): Promise<Array<{ limited: boolean; retryAfter: number }>> {
  if (checks.length === 1) {
    return [await checkRateLimit(db, checks[0].key, checks[0].limit, checks[0].windowSeconds)];
  }
  const now = Math.floor(Date.now() / 1000);
  if (typeof (db as any).batch === "function") {
    try {
      const stmts = checks.map((chk) => {
        const resetAt = now + chk.windowSeconds;
        return db
          .prepare(
            `INSERT INTO rate_limits (key, count, reset_at)
             VALUES (?, 1, ?)
             ON CONFLICT(key) DO UPDATE SET
               count = CASE WHEN reset_at <= ? THEN 1 ELSE count + 1 END,
               reset_at = CASE WHEN reset_at <= ? THEN ? ELSE reset_at END
             RETURNING count, reset_at`
          )
          .bind(chk.key, resetAt, now, now, resetAt);
      });
      const batchRes = await db.batch<{ count: number; reset_at: number }>(stmts);
      if (Array.isArray(batchRes) && batchRes.length === checks.length) {
        const outcomes: Array<{ limited: boolean; retryAfter: number }> = [];
        for (let i = 0; i < checks.length; i++) {
          const row = batchRes[i]?.results?.[0];
          if (!row || !Number.isFinite(row.count) || !Number.isFinite(row.reset_at)) {
            throw new Error("Rate-limit batch store unavailable");
          }
          const chk = checks[i];
          const resetAt = now + chk.windowSeconds;
          if (row.count > chk.limit) {
            outcomes.push({ limited: true, retryAfter: Math.max(1, (row.reset_at || resetAt) - now) });
          } else {
            outcomes.push({ limited: false, retryAfter: 0 });
          }
        }
        return outcomes;
      }
    } catch (_e) {
      throw new HTTPException(503, { message: "Request protection is temporarily unavailable. Please retry." });
    }
  }
  const fallback: Array<{ limited: boolean; retryAfter: number }> = [];
  for (const chk of checks) {
    fallback.push(await checkRateLimit(db, chk.key, chk.limit, chk.windowSeconds));
  }
  return fallback;
}

async function recordRateLimitEvent(db: D1Database | undefined, operation: string, path: string) {
  if (!db) return;
  if (!shouldEmitThrottledEvent(db, `rl:${operation}`, RATE_LIMIT_EVENT_THROTTLE_MS)) {
    return;
  }
  try {
    const safePath = (path || "").slice(0, 100);
    const stmt = db
      .prepare(
        "INSERT INTO operation_events (id, operation, timestamp, category, status, retryable, correlation_id) VALUES (?, ?, ?, 'RATE_LIMIT', 429, 1, ?)"
      )
      .bind(crypto.randomUUID(), operation, Date.now(), `path=${safePath}`);
    if (typeof stmt?.run === "function") {
      await stmt.run().catch(() => {});
    }
  } catch {
    // Rate-limit telemetry must never disrupt request handling.
  }
}

/**
 * Layer 1 (BEFORE authMiddleware):
 * Per-IP rate limiting: 300 requests / 60 seconds.
 */
export function ipRateLimit() {
  return async (c: Context<{ Bindings: Env; Variables: { user?: AuthUser } }>, next: Next) => {
    const ip = c.req.header("cf-connecting-ip") || c.req.header("x-forwarded-for") || "unknown";
    const key = `ip:${ip.trim()}`;

    const { limited, retryAfter } = await checkRateLimit(c.env.DB, key, 300, 60);
    if (limited) {
      await recordRateLimitEvent(c.env.DB, "rate_limit_ip", c.req.path);
      c.header("Retry-After", String(retryAfter));
      return c.json(
        {
          success: false,
          error: "Too many requests. Please wait before retrying.",
        },
        429
      );
    }

    return next();
  };
}

/**
 * Layer 2 (AFTER authMiddleware):
 * Per-user rate limiting (batched into a single D1 round trip):
 * - General: 120 / 60 s
 * - POST /api/attempts/submit: 10 / 60 s
 * - POST /api/attempts/start: 20 / 60 s
 */
export function userRateLimit() {
  return async (c: Context<{ Bindings: Env; Variables: { user?: AuthUser } }>, next: Next) => {
    const user = c.get("user");
    if (!user || !user.uid) {
      return next();
    }

    const uid = user.uid;
    const path = c.req.path;
    const method = c.req.method.toUpperCase();

    let endpointBucket: { name: string; limit: number } | null = null;
    if (method === "POST" && path === "/api/attempts/submit") {
      endpointBucket = { name: "submit", limit: 10 };
    } else if (method === "POST" && path === "/api/attempts/start") {
      endpointBucket = { name: "start", limit: 20 };
    }

    const checks: Array<{ key: string; limit: number; windowSeconds: number }> = [];
    if (endpointBucket) {
      checks.push({ key: `uid:${uid}:${endpointBucket.name}`, limit: endpointBucket.limit, windowSeconds: 60 });
    }
    checks.push({ key: `uid:${uid}:general`, limit: 120, windowSeconds: 60 });

    const outcomes = await checkRateLimitsBatch(c.env.DB, checks);
    if (endpointBucket && outcomes[0].limited) {
      await recordRateLimitEvent(c.env.DB, `rate_limit_${endpointBucket.name}`, path);
      c.header("Retry-After", String(outcomes[0].retryAfter));
      return c.json(
        {
          success: false,
          error: `Rate limit exceeded for ${endpointBucket.name}. Please wait before retrying.`,
        },
        429
      );
    }

    const generalOutcome = endpointBucket ? outcomes[1] : outcomes[0];
    if (generalOutcome.limited) {
      await recordRateLimitEvent(c.env.DB, "rate_limit_user", path);
      c.header("Retry-After", String(generalOutcome.retryAfter));
      return c.json(
        {
          success: false,
          error: "Rate limit exceeded. Please wait before retrying.",
        },
        429
      );
    }

    return next();
  };
}

/**
 * Deletes a bounded batch of expired rows from D1 `rate_limits` (`reset_at` is Unix seconds).
 * Uses `idx_rate_limits_reset_at` to avoid full-table scans and maintenance spikes.
 */
export async function pruneExpiredRateLimits(
  db: D1Database,
  nowMs: number = Date.now(),
  batchLimit: number = RATE_LIMIT_CLEANUP_BATCH
): Promise<number> {
  const nowSeconds = Math.floor(nowMs / 1000);
  const safeLimit = Math.max(1, Math.min(Math.floor(batchLimit || RATE_LIMIT_CLEANUP_BATCH), 2000));
  try {
    const res = await db
      .prepare(
        "DELETE FROM rate_limits WHERE key IN (SELECT key FROM rate_limits WHERE reset_at <= ? LIMIT ?)"
      )
      .bind(nowSeconds, safeLimit)
      .run();
    return Number(res?.meta?.changes ?? 0);
  } catch (err: any) {
    console.warn("Expired rate_limits cleanup failed", { name: err?.name || "error" });
    return 0;
  }
}
