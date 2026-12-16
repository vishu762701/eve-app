// ============================================================================
// FCM HTTP v1 Push Notification Hook for EVE Rooms
// Safely no-ops when FCM_SERVICE_ACCOUNT_JSON is not configured.
// ============================================================================

import { Env } from "../types";

export interface RoomPushPayload {
  roomId: string;
  roomTitle: string;
  msgId: number;
  previewText: string;
  mediaType?: string;
  isSilent?: boolean;
}

export interface RoomPushResult {
  attempted: number;
  sent: number;
  failed: number;
  skippedReason?: string;
}

export interface UserNotificationPushPayload {
  userEmails: string[];
  title: string;
  body: string;
  data?: Record<string, string>;
  channelId?: string;
}

export interface UserNotificationPushResult {
  attempted: number;
  sent: number;
  failed: number;
  skipped: boolean;
  skippedReason?: string;
  notifiedEmails: string[];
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

async function sendFcmMessagesBatch(
  sa: ParsedServiceAccount,
  accessToken: string,
  tokens: string[],
  notification: { title: string; body: string },
  data: Record<string, string>,
  channelId: string,
  fetchImpl: typeof fetch
): Promise<boolean[]> {
  const endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(sa.project_id)}/messages:send`;
  const outcomes = new Array<boolean>(tokens.length).fill(false);
  const BATCH_SIZE = 20;
  for (let i = 0; i < tokens.length; i += BATCH_SIZE) {
    const chunk = tokens.slice(i, i + BATCH_SIZE);
    const settled = await Promise.allSettled(
      chunk.map(async (token) => {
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
        if (!res.ok) {
          throw new Error(`FCM HTTP ${res.status}`);
        }
      })
    );
    for (let j = 0; j < settled.length; j++) {
      outcomes[i + j] = settled[j].status === "fulfilled";
    }
  }
  return outcomes;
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
    let results: Array<{ fcm_token?: string }> | undefined;
    try {
      const now = Date.now();
      const filtered = await env.DB
        .prepare(
          `SELECT u.fcm_token
           FROM users u
           LEFT JOIN eve_room_notification_mutes m
             ON m.room_id = ? AND m.user_id = u.id
           WHERE u.fcm_token IS NOT NULL AND u.fcm_token != '' AND COALESCE(u.disabled, 0) = 0
             AND NOT (COALESCE(m.muted, 0) = 1 AND (COALESCE(m.muted_until, 0) = 0 OR m.muted_until > ?))
           LIMIT 500`
        )
        .bind(payload.roomId, now)
        .all<{ fcm_token?: string }>();
      results = filtered.results;
    } catch {
      const fallback = await env.DB
        .prepare(
          "SELECT fcm_token FROM users WHERE fcm_token IS NOT NULL AND fcm_token != '' AND COALESCE(disabled, 0) = 0 LIMIT 500"
        )
        .all<{ fcm_token?: string }>();
      results = fallback.results;
    }
    tokens = Array.from(
      new Set(
        (results || [])
          .map((r) => String(r?.fcm_token || "").trim())
          .filter(Boolean)
      )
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
  if (normalizedEmails.length === 0) {
    return { attempted: 0, sent: 0, failed: 0, skipped: true, skippedReason: "no_emails", notifiedEmails: [] };
  }

  const sa = parseServiceAccount(env?.FCM_SERVICE_ACCOUNT_JSON);
  if (!sa) {
    return { attempted: 0, sent: 0, failed: 0, skipped: true, skippedReason: "fcm_not_configured", notifiedEmails: [] };
  }

  const tokenToEmails = new Map<string, Set<string>>();
  try {
    const CHUNK_SIZE = 50;
    for (let i = 0; i < normalizedEmails.length; i += CHUNK_SIZE) {
      const chunk = normalizedEmails.slice(i, i + CHUNK_SIZE);
      const placeholders = chunk.map(() => "?").join(", ");
      const res = await db
        .prepare(
          `SELECT email, fcm_token
           FROM users
           WHERE LOWER(TRIM(email)) IN (${placeholders})
             AND fcm_token IS NOT NULL AND fcm_token != ''
             AND COALESCE(disabled, 0) = 0`
        )
        .bind(...chunk)
        .all<{ email?: string; fcm_token?: string }>();
      for (const row of res.results || []) {
        const token = String(row?.fcm_token || "").trim();
        const email = String(row?.email || "").trim().toLowerCase();
        if (!token) continue;
        let emailSet = tokenToEmails.get(token);
        if (!emailSet) {
          emailSet = new Set<string>();
          tokenToEmails.set(token, emailSet);
        }
        if (email) emailSet.add(email);
      }
    }
  } catch {
    return { attempted: 0, sent: 0, failed: 0, skipped: true, skippedReason: "token_query_failed", notifiedEmails: [] };
  }

  const tokens = Array.from(tokenToEmails.keys());
  if (tokens.length === 0) {
    return { attempted: 0, sent: 0, failed: 0, skipped: true, skippedReason: "no_tokens", notifiedEmails: [] };
  }

  const accessToken = await getFcmAccessToken(sa, fetchImpl).catch(() => null);
  if (!accessToken) {
    return {
      attempted: tokens.length,
      sent: 0,
      failed: tokens.length,
      skipped: false,
      skippedReason: "oauth_failed",
      notifiedEmails: [],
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

  const outcomes = await sendFcmMessagesBatch(
    sa,
    accessToken,
    tokens,
    { title: cleanTitle, body: cleanBody },
    dataPayload,
    channelId,
    fetchImpl
  );

  let sent = 0;
  const notifiedEmailSet = new Set<string>();
  for (let i = 0; i < outcomes.length; i++) {
    if (outcomes[i]) {
      sent++;
      const emails = tokenToEmails.get(tokens[i]);
      if (emails) {
        for (const e of emails) notifiedEmailSet.add(e);
      }
    }
  }

  return {
    attempted: tokens.length,
    sent,
    failed: tokens.length - sent,
    skipped: false,
    notifiedEmails: Array.from(notifiedEmailSet),
  };
}

export function resetFcmAccessTokenCacheForTests() {
  cachedAccessToken = null;
}
