// ============================================================================
// Shared Admin Route Helpers & Unified Error Contract
// ============================================================================

import { Context } from "hono";
import { getAdminPermissions } from "../../auth";
import { AuthUser, Env } from "../../types";

export type AdminAppEnv = { Bindings: Env; Variables: { user: AuthUser } };
export type AdminErrorStatus = 400 | 401 | 403 | 404 | 409 | 413 | 422 | 429 | 500 | 502 | 503 | 504;

export const EMAIL_REGEX =
  /^[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+$/;

export function adminError(
  c: Context<any, any, any>,
  status: AdminErrorStatus,
  code: string,
  error: string,
  extra?: Record<string, unknown>
) {
  return c.json({ success: false, code, error, ...(extra || {}) }, status);
}

export async function requireAnnouncementChannelEditor(
  db: D1Database,
  email: string | undefined,
  env: Pick<Env, "OWNER_EMAILS">
): Promise<boolean> {
  const perms = await getAdminPermissions(db, email, env);
  if (!perms) return false;
  return (
    perms.isOwner ||
    perms.rights.includes("send_broadcasts") ||
    perms.rights.includes("manage_config_maintenance")
  );
}

export function validateFloatingLinkUrl(rawUrl: string): { valid: boolean; error?: string; cleanUrl: string } {
  const trimmed = rawUrl.trim();
  if (!trimmed) {
    return { valid: true, cleanUrl: "" };
  }

  if (trimmed.length > 500) {
    return { valid: false, error: "URL exceeds maximum length of 500 characters", cleanUrl: "" };
  }

  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return { valid: false, error: "Invalid URL format", cleanUrl: "" };
  }

  if (parsed.protocol !== "https:") {
    return { valid: false, error: "Only HTTPS URLs are allowed", cleanUrl: "" };
  }

  if (parsed.username || parsed.password) {
    return { valid: false, error: "Embedded credentials are not allowed", cleanUrl: "" };
  }

  return { valid: true, cleanUrl: parsed.toString() };
}
