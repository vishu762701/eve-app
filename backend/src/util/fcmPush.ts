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

  const endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(sa.project_id)}/messages:send`;
  const title = payload.roomTitle || "Announcements";
  const body = buildPushPreviewText(payload.previewText, payload.mediaType);

  let sent = 0;
  let failed = 0;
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
              notification: { title, body },
              data: {
                type: "eve_room_message",
                roomId: payload.roomId,
                msgId: String(payload.msgId),
                mediaType: String(payload.mediaType || ""),
              },
              android: {
                priority: "high",
                notification: {
                  channel_id: "eve_announcements",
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
    for (const item of settled) {
      if (item.status === "fulfilled") sent++;
      else failed++;
    }
  }

  return { attempted: tokens.length, sent, failed };
}

export function resetFcmAccessTokenCacheForTests() {
  cachedAccessToken = null;
}
