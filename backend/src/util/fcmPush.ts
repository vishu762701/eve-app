// ============================================================================
// FCM HTTP v1 Push Notification Hook for EVE Rooms
// Safely no-ops when FCM_SERVICE_ACCOUNT_JSON is not configured.
// ============================================================================

import { Env } from "../types";
import { queryTargetedRoomPushTokens } from "./audience";

export interface RoomPushPayload {
  roomId: string;
  roomTitle: string;
  msgId: number;
  previewText: string;
  mediaType?: string;
  isSilent?: boolean;
  targetCategory?: string;
  targetExamId?: string;
}

export interface RoomPushResult {
  attempted: number;
  sent: number;
  failed: number;
  skippedReason?: string;
}

export interface UserNotificationPushPayload {
  userEmails?: string[];
  userIds?: string[];
  title: string;
  body: string;
  data?: Record<string, string>;
  channelId?: string;
  updateTokenDiagnostics?: boolean;
}

export interface UserNotificationPushResult {
  attempted: number;
  sent: number;
  failed: number;
  skipped: boolean;
  skippedReason?: string;
  notifiedEmails: string[];
  notifiedUserIds?: string[];
  failedUserIds?: string[];
  invalidTokenUserIds?: string[];
}

interface ParsedServiceAccount {
  project_id: string;
  client_email: string;
  private_key: string;
}

let cachedAccessToken: { token: string; expiresAt: number; clientEmail: string } | null = null;

function base64UrlEncode(data: Uint8Array | string): string {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function pemToArrayBuffer(pem: string): ArrayBuffer {
  const clean = pem
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");
  const binary = atob(clean);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

function parseServiceAccount(raw?: string): ParsedServiceAccount | null {
  if (!raw || typeof raw !== "string") return null;
  try {
    const parsed = JSON.parse(raw);
    if (
      parsed &&
      typeof parsed.project_id === "string" &&
      typeof parsed.client_email === "string" &&
      typeof parsed.private_key === "string" &&
      parsed.project_id.trim() &&
      parsed.client_email.trim() &&
      parsed.private_key.includes("PRIVATE KEY")
    ) {
      return {
        project_id: parsed.project_id.trim(),
        client_email: parsed.client_email.trim(),
        private_key: parsed.private_key,
      };
    }
  } catch {}
  return null;
}

async function getFcmAccessToken(
  sa: ParsedServiceAccount,
  fetchImpl: typeof fetch
): Promise<string | null> {
  const now = Date.now();
  if (
    cachedAccessToken &&
    cachedAccessToken.clientEmail === sa.client_email &&
    cachedAccessToken.expiresAt > now + 60_000
  ) {
    return cachedAccessToken.token;
  }

  const nowSec = Math.floor(now / 1000);
  const header = base64UrlEncode(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claim = base64UrlEncode(
    JSON.stringify({
      iss: sa.client_email,
      scope: "https://www.googleapis.com/auth/firebase.messaging",
      aud: "https://oauth2.googleapis.com/token",
      iat: nowSec,
      exp: nowSec + 3600,
    })
  );
  const unsigned = `${header}.${claim}`;
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pemToArrayBuffer(sa.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = new Uint8Array(
    await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned))
  );
  const assertion = `${unsigned}.${base64UrlEncode(sig)}`;

  const tokenRes = await fetchImpl("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: `grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=${encodeURIComponent(assertion)}`,
  });
  if (!tokenRes.ok) {
    return null;
  }
  const tokenJson = (await tokenRes.json().catch(() => null)) as {
    access_token?: string;
    expires_in?: number;
  } | null;
  if (!tokenJson?.access_token) {
    return null;
  }
  const expiresInMs = Math.max(300, Number(tokenJson.expires_in || 3600)) * 1000;
  cachedAccessToken = {
    token: tokenJson.access_token,
    expiresAt: now + expiresInMs,
    clientEmail: sa.client_email,
  };
  return tokenJson.access_token;
}

export async function checkFcmAuthHealth(
  env: Env,
  timeoutMs: number = 5000
): Promise<{ status: "verified" | "configured" | "unconfigured" | "degraded"; detail: string }> {
  const raw = env.FCM_SERVICE_ACCOUNT_JSON;
  if (!raw || typeof raw !== "string" || !raw.trim()) {
    return {
      status: "unconfigured",
      detail: "FCM_SERVICE_ACCOUNT_JSON is not set; auth/config check only (not live device delivery).",
    };
  }
  const sa = parseServiceAccount(raw);
  if (!sa) {
    return {
      status: "degraded",
      detail: "FCM_SERVICE_ACCOUNT_JSON is malformed or missing required fields (project_id, client_email, private_key).",
    };
  }
  const timedFetch: typeof fetch = (input, init) =>
    fetch(input, { ...(init || {}), signal: AbortSignal.timeout(timeoutMs) });
  try {
    const token = await getFcmAccessToken(sa, timedFetch);
    if (token) {
      return {
        status: "verified",
        detail: `FCM OAuth token verified for project ${sa.project_id} (auth/config only; live device delivery is not tested).`,
      };
    }
    return {
      status: "degraded",
      detail: `FCM service account parsed for ${sa.project_id}, but OAuth token exchange failed (auth/config check only).`,
    };
  } catch {
    return {
      status: "degraded",
      detail: `FCM service account parsed for ${sa.project_id}, but OAuth token check timed out or failed.`,
    };
  }
}

export function buildPushPreviewText(text: string, mediaType?: string): string {
  const trimmed = String(text || "").trim();
  if (trimmed) {
    return trimmed.length > 180 ? `${trimmed.slice(0, 177)}...` : trimmed;
  }
  switch (String(mediaType || "").trim()) {
    case "poll":
      return "New poll";
    case "photo":
      return "Photo";
    case "video":
      return "Video";
    case "voice":
      return "Voice message";
    case "sticker":
      return "Sticker";
    case "file":
      return "Attachment";
    case "webpage":
      return "Link";
    default:
      return "New announcement";
  }
}

interface FcmTokenDeliveryOutcome {
  ok: boolean;
  error: string;
  permanentInvalid: boolean;
  unregistered: boolean;
}

export async function sendSingleFcmPush(
  env: Env,
  token: string,
  payload: { title: string; body: string; data?: Record<string, string>; channelId?: string },
  fetchImpl: typeof fetch = fetch
): Promise<{ ok: boolean; error: string; unregistered: boolean; skipped?: boolean }> {
  const sa = parseServiceAccount(env.FCM_SERVICE_ACCOUNT_JSON);
  if (!sa) {
    return { ok: false, error: "FCM not configured", unregistered: false, skipped: true };
  }
  const cleanToken = String(token || "").trim();
  if (!cleanToken) {
    return { ok: false, error: "missing_token", unregistered: false, skipped: true };
  }
  const accessToken = await getFcmAccessToken(sa, fetchImpl).catch(() => null);
  if (!accessToken) {
    return { ok: false, error: "oauth_token_failed", unregistered: false };
  }
  const dataPayload: Record<string, string> = {};
  if (payload.data) {
    for (const [k, v] of Object.entries(payload.data)) {
      if (k && v !== undefined && v !== null) {
        dataPayload[k] = String(v);
      }
    }
  }
  const channelId = String(payload.channelId || "").trim() || "eve_exam_notifications";
  const outcomes = await sendFcmMessagesBatchDetailed(
    sa,
    accessToken,
    [cleanToken],
    {
      title: String(payload.title || "EVE Update").trim().slice(0, 120) || "EVE Update",
      body: String(payload.body || "").trim().slice(0, 240),
    },
    dataPayload,
    channelId,
    fetchImpl
  );
  const out = outcomes[0] || { ok: false, error: "unknown", permanentInvalid: false, unregistered: false };
  return { ok: out.ok, error: out.error, unregistered: out.unregistered };
}

async function sendFcmMessagesBatchDetailed(
  sa: ParsedServiceAccount,
  accessToken: string,
  tokens: string[],
  notification: { title: string; body: string },
  data: Record<string, string>,
  channelId: string,
  fetchImpl: typeof fetch
): Promise<FcmTokenDeliveryOutcome[]> {
  const endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(sa.project_id)}/messages:send`;
  const outcomes: FcmTokenDeliveryOutcome[] = tokens.map(() => ({
    ok: false,
    error: "unknown",
    permanentInvalid: false,
    unregistered: false,
  }));
  const BATCH_SIZE = 20;
  for (let i = 0; i < tokens.length; i += BATCH_SIZE) {
    const chunk = tokens.slice(i, i + BATCH_SIZE);
    const settled = await Promise.all(
      chunk.map(async (token): Promise<FcmTokenDeliveryOutcome> => {
        try {
          const res = await fetchImpl(endpoint, {
            method: "POST",
            headers: {
              Authorization: `Bearer ${accessToken}`,
              "Content-Type": "application/json",
            },
            body: JSON.stringify({
              message: {
                token,
                notification,
                data,
                android: {
                  priority: "high",
                  notification: {
                    channel_id: channelId,
                  },
                },
              },
            }),
          });
          if (res.ok) {
            return { ok: true, error: "", permanentInvalid: false, unregistered: false };
          }
          const rawErr = await res.text().catch(() => "");
          let errCode = `FCM HTTP ${res.status}`;
          let unregistered = false;
          let permanentInvalid = res.status === 404;
          if (rawErr) {
            const lowerRaw = rawErr.toLowerCase();
            if (
              rawErr.includes("UNREGISTERED") ||
              rawErr.includes("NotRegistered") ||
              (rawErr.includes("INVALID_ARGUMENT") &&
                (lowerRaw.includes("registration token") || lowerRaw.includes("not a valid fcm")))
            ) {
              unregistered = true;
              permanentInvalid = true;
            }
            try {
              const parsed = JSON.parse(rawErr);
              const detailCode = parsed?.error?.details?.[0]?.errorCode;
              const msg = parsed?.error?.message || parsed?.error?.status || "";
              if (detailCode === "UNREGISTERED") {
                unregistered = true;
                permanentInvalid = true;
              }
              errCode = [detailCode, msg].filter(Boolean).join(": ") || errCode;
            } catch {
              errCode = `${errCode}: ${rawErr.slice(0, 120)}`;
            }
          }
          return {
            ok: false,
            error: errCode.slice(0, 200),
            permanentInvalid,
            unregistered,
          };
        } catch (err: any) {
          return {
            ok: false,
            error: String(err?.message || "network_error").slice(0, 200),
            permanentInvalid: false,
            unregistered: false,
          };
        }
      })
    );
    for (let j = 0; j < settled.length; j++) {
      outcomes[i + j] = settled[j];
    }
  }
  return outcomes;
}

async function sendFcmMessagesBatch(
  sa: ParsedServiceAccount,
  accessToken: string,
  tokens: string[],
  notification: { title: string; body: string },
  data: Record<string, string>,
  channelId: string,
  fetchImpl: typeof fetch
): Promise<boolean[]> {
  const outcomes = await sendFcmMessagesBatchDetailed(
    sa,
    accessToken,
    tokens,
    notification,
    data,
    channelId,
    fetchImpl
  );
  return outcomes.map((o) => o.ok);
}

export async function dispatchRoomMessagePush(
  env: Pick<Env, "DB" | "FCM_SERVICE_ACCOUNT_JSON">,
  payload: RoomPushPayload,
  fetchImpl: typeof fetch = fetch
): Promise<RoomPushResult> {
  if (payload.isSilent) {
    return { attempted: 0, sent: 0, failed: 0, skippedReason: "silent_message" };
  }
  const sa = parseServiceAccount(env.FCM_SERVICE_ACCOUNT_JSON);
  if (!sa) {
    return { attempted: 0, sent: 0, failed: 0, skippedReason: "fcm_not_configured" };
  }

  let tokens: string[] = [];
  try {
    tokens = await queryTargetedRoomPushTokens(
      env.DB,
      payload.roomId,
      payload.targetCategory || "All Users",
      payload.targetExamId || ""
    );
  } catch {
    return { attempted: 0, sent: 0, failed: 0, skippedReason: "token_query_failed" };
  }

  if (tokens.length === 0) {
    return { attempted: 0, sent: 0, failed: 0, skippedReason: "no_tokens" };
  }

  const accessToken = await getFcmAccessToken(sa, fetchImpl).catch(() => null);
  if (!accessToken) {
    return { attempted: tokens.length, sent: 0, failed: tokens.length, skippedReason: "oauth_failed" };
  }

  const title = payload.roomTitle || "Announcements";
  const body = buildPushPreviewText(payload.previewText, payload.mediaType);
  const outcomes = await sendFcmMessagesBatch(
    sa,
    accessToken,
    tokens,
    { title, body },
    {
      type: "eve_room_message",
      roomId: payload.roomId,
      msgId: String(payload.msgId),
      mediaType: String(payload.mediaType || ""),
    },
    "eve_announcements",
    fetchImpl
  );
  const sent = outcomes.filter(Boolean).length;
  return { attempted: tokens.length, sent, failed: tokens.length - sent };
}

/**
 * Send individual FCM HTTP v1 push notifications to specific users identified by email.
 * Non-fatal: gracefully no-ops with `{ sent: 0, skipped: true }` if FCM or tokens are absent.
 */
export async function dispatchUserNotificationPush(
  env: Partial<Pick<Env, "FCM_SERVICE_ACCOUNT_JSON">> | null | undefined,
  db: D1Database,
  payload: UserNotificationPushPayload,
  fetchImpl: typeof fetch = fetch
): Promise<UserNotificationPushResult> {
  const normalizedEmails = Array.from(
    new Set(
      (payload.userEmails || [])
        .map((email) => String(email || "").trim().toLowerCase())
        .filter(Boolean)
    )
  );
  const normalizedIds = Array.from(
    new Set(
      (payload.userIds || [])
        .map((id) => String(id || "").trim())
        .filter(Boolean)
    )
  );
  if (normalizedEmails.length === 0 && normalizedIds.length === 0) {
    return {
      attempted: 0,
      sent: 0,
      failed: 0,
      skipped: true,
      skippedReason: "no_targets",
      notifiedEmails: [],
      notifiedUserIds: [],
      failedUserIds: [],
      invalidTokenUserIds: [],
    };
  }

  const sa = parseServiceAccount(env?.FCM_SERVICE_ACCOUNT_JSON);
  if (!sa) {
    return {
      attempted: 0,
      sent: 0,
      failed: 0,
      skipped: true,
      skippedReason: "fcm_not_configured",
      notifiedEmails: [],
      notifiedUserIds: [],
      failedUserIds: [],
      invalidTokenUserIds: [],
    };
  }

  const tokenToTargets = new Map<string, { emails: Set<string>; userIds: Set<string> }>();
  const recordTarget = (row: { id?: string; email?: string; fcm_token?: string }) => {
    const token = String(row?.fcm_token || "").trim();
    if (!token) return;
    let entry = tokenToTargets.get(token);
    if (!entry) {
      entry = { emails: new Set<string>(), userIds: new Set<string>() };
      tokenToTargets.set(token, entry);
    }
    const uid = String(row?.id || "").trim();
    const email = String(row?.email || "").trim().toLowerCase();
    if (uid) entry.userIds.add(uid);
    if (email) entry.emails.add(email);
  };

  try {
    const CHUNK_SIZE = 50;
    for (let i = 0; i < normalizedIds.length; i += CHUNK_SIZE) {
      const chunk = normalizedIds.slice(i, i + CHUNK_SIZE);
      const placeholders = chunk.map(() => "?").join(", ");
      const res = await db
        .prepare(
          `SELECT id, email, fcm_token
           FROM users
           WHERE id IN (${placeholders})
             AND fcm_token IS NOT NULL AND fcm_token != ''
             AND COALESCE(disabled, 0) = 0`
        )
        .bind(...chunk)
        .all<{ id?: string; email?: string; fcm_token?: string }>();
      for (const row of res.results || []) {
        recordTarget(row);
      }
    }
    for (let i = 0; i < normalizedEmails.length; i += CHUNK_SIZE) {
      const chunk = normalizedEmails.slice(i, i + CHUNK_SIZE);
      const placeholders = chunk.map(() => "?").join(", ");
      const res = await db
        .prepare(
          `SELECT id, email, fcm_token
           FROM users
           WHERE LOWER(TRIM(email)) IN (${placeholders})
             AND fcm_token IS NOT NULL AND fcm_token != ''
             AND COALESCE(disabled, 0) = 0`
        )
        .bind(...chunk)
        .all<{ id?: string; email?: string; fcm_token?: string }>();
      for (const row of res.results || []) {
        recordTarget(row);
      }
    }
  } catch {
    return {
      attempted: 0,
      sent: 0,
      failed: 0,
      skipped: true,
      skippedReason: "token_query_failed",
      notifiedEmails: [],
      notifiedUserIds: [],
      failedUserIds: [],
      invalidTokenUserIds: [],
    };
  }

  const tokens = Array.from(tokenToTargets.keys());
  if (tokens.length === 0) {
    return {
      attempted: 0,
      sent: 0,
      failed: 0,
      skipped: true,
      skippedReason: "no_tokens",
      notifiedEmails: [],
      notifiedUserIds: [],
      failedUserIds: [],
      invalidTokenUserIds: [],
    };
  }

  const accessToken = await getFcmAccessToken(sa, fetchImpl).catch(() => null);
  if (!accessToken) {
    const allUserIds = new Set<string>();
    for (const target of tokenToTargets.values()) {
      for (const uid of target.userIds) allUserIds.add(uid);
    }
    return {
      attempted: tokens.length,
      sent: 0,
      failed: tokens.length,
      skipped: false,
      skippedReason: "oauth_failed",
      notifiedEmails: [],
      notifiedUserIds: [],
      failedUserIds: Array.from(allUserIds),
      invalidTokenUserIds: [],
    };
  }

  const cleanTitle = String(payload.title || "EVE Update").trim().slice(0, 120) || "EVE Update";
  const cleanBody = String(payload.body || "").trim().slice(0, 240);
  const dataPayload: Record<string, string> = {};
  if (payload.data) {
    for (const [k, v] of Object.entries(payload.data)) {
      if (k && v !== undefined && v !== null) {
        dataPayload[k] = String(v);
      }
    }
  }
  const channelId = String(payload.channelId || "").trim() || "eve_exam_notifications";

  const outcomes = await sendFcmMessagesBatchDetailed(
    sa,
    accessToken,
    tokens,
    { title: cleanTitle, body: cleanBody },
    dataPayload,
    channelId,
    fetchImpl
  );

  let sent = 0;
  const now = Date.now();
  const notifiedEmailSet = new Set<string>();
  const notifiedUserIdSet = new Set<string>();
  const failedUserIdSet = new Set<string>();
  const invalidUserIdSet = new Set<string>();
  const diagStatements: D1PreparedStatement[] = [];
  const shouldUpdateDiag = payload.updateTokenDiagnostics !== false;

  for (let i = 0; i < outcomes.length; i++) {
    const outcome = outcomes[i];
    const target = tokenToTargets.get(tokens[i]);
    if (!target) continue;
    if (outcome.ok) {
      sent++;
      for (const e of target.emails) notifiedEmailSet.add(e);
      for (const uid of target.userIds) {
        notifiedUserIdSet.add(uid);
        if (shouldUpdateDiag) {
          diagStatements.push(
            db
              .prepare("UPDATE users SET fcm_last_accepted_at = ?, fcm_last_error = '', fcm_token_invalid = 0 WHERE id = ?")
              .bind(now, uid)
          );
        }
      }
    } else {
      for (const uid of target.userIds) {
        failedUserIdSet.add(uid);
        if (outcome.permanentInvalid) invalidUserIdSet.add(uid);
        if (shouldUpdateDiag) {
          if (outcome.unregistered) {
            diagStatements.push(
              db
                .prepare("UPDATE users SET fcm_token = '', fcm_last_error = ?, fcm_token_invalid = 1 WHERE id = ? AND fcm_token = ?")
                .bind(outcome.error || "UNREGISTERED", uid, tokens[i])
            );
          } else {
            diagStatements.push(
              db
                .prepare("UPDATE users SET fcm_last_error = ?, fcm_token_invalid = ? WHERE id = ?")
                .bind(outcome.error || "FCM delivery failed", outcome.permanentInvalid ? 1 : 0, uid)
            );
          }
        }
      }
    }
  }

  if (shouldUpdateDiag && diagStatements.length > 0 && typeof db.batch === "function") {
    try {
      for (let i = 0; i < diagStatements.length; i += 25) {
        await db.batch(diagStatements.slice(i, i + 25));
      }
    } catch {
      // Minimal test schemas may omit FCM diagnostic columns; push result itself stays non-fatal.
    }
  }

  return {
    attempted: tokens.length,
    sent,
    failed: tokens.length - sent,
    skipped: false,
    notifiedEmails: Array.from(notifiedEmailSet),
    notifiedUserIds: Array.from(notifiedUserIdSet),
    failedUserIds: Array.from(failedUserIdSet),
    invalidTokenUserIds: Array.from(invalidUserIdSet),
  };
}

export function resetFcmAccessTokenCacheForTests() {
  cachedAccessToken = null;
}
