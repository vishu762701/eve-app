// ============================================================================
// D1 Rate Limiting Middleware (Two-Layer Architecture)
// ============================================================================

import { Context, Next } from "hono";
import { HTTPException } from "hono/http-exception";
import { AuthUser, Env } from "../types";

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

async function recordRateLimitEvent(db: D1Database | undefined, operation: string, path: string) {
  if (!db) return;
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
 * Per-user rate limiting:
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

    // Check endpoint-specific bucket if applicable
    let endpointBucket: { name: string; limit: number } | null = null;
    if (method === "POST" && path === "/api/attempts/submit") {
      endpointBucket = { name: "submit", limit: 10 };
    } else if (method === "POST" && path === "/api/attempts/start") {
      endpointBucket = { name: "start", limit: 20 };
    }

    if (endpointBucket) {
      const endpointKey = `uid:${uid}:${endpointBucket.name}`;
      const { limited, retryAfter } = await checkRateLimit(c.env.DB, endpointKey, endpointBucket.limit, 60);
      if (limited) {
        await recordRateLimitEvent(c.env.DB, `rate_limit_${endpointBucket.name}`, path);
        c.header("Retry-After", String(retryAfter));
        return c.json(
          {
            success: false,
            error: `Rate limit exceeded for ${endpointBucket.name}. Please wait before retrying.`,
          },
          429
        );
      }
    }

    // Always check general bucket
    const generalKey = `uid:${uid}:general`;
    const { limited: generalLimited, retryAfter: generalRetryAfter } = await checkRateLimit(c.env.DB, generalKey, 120, 60);
    if (generalLimited) {
      await recordRateLimitEvent(c.env.DB, "rate_limit_user", path);
      c.header("Retry-After", String(generalRetryAfter));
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
 * Deletes expired rows from D1 `rate_limits` table (`reset_at` is Unix seconds).
 */
export async function pruneExpiredRateLimits(
  db: D1Database,
  nowMs: number = Date.now()
): Promise<number> {
  const nowSeconds = Math.floor(nowMs / 1000);
  try {
    const res = await db
      .prepare("DELETE FROM rate_limits WHERE reset_at <= ?")
      .bind(nowSeconds)
      .run();
    return Number(res?.meta?.changes ?? 0);
  } catch (err: any) {
    console.warn("Expired rate_limits cleanup failed", { name: err?.name || "error" });
    return 0;
  }
}
