// ============================================================================
// Eve Mock Test App — Cloudflare Worker Backend API
// ============================================================================

import { monitoringRoutes } from "./routes/monitoring";
import { apiErrorContract, adminJsonContract } from "./middleware/apiContract";
import { HTTPException } from "hono/http-exception";
import { operationMonitor } from "./middleware/operationMonitor";
import { Hono, Context } from "hono";
import { cors } from "hono/cors";
import { readAppConfig, toPublicAppConfig } from "./util/appConfig";
import { serveStoredAvatarResponse } from "./util/avatarMedia";
import { getReadDb } from "./util/d1Session";
import { authMiddleware } from "./middleware/authMiddleware";
import { ipRateLimit, pruneExpiredRateLimits, userRateLimit } from "./middleware/rateLimiter";
import { adminRoutes } from "./routes/admin";
import { appContentRoutes, renderLegalHtmlResponse } from "./routes/appContent";
import { attemptRoutes } from "./routes/attempts";
import { authRoutes, pruneExpiredPresenceSessions } from "./routes/auth";
import { bannerRoutes } from "./routes/banners";
import { bookmarkRoutes } from "./routes/bookmarks";
import { broadcastRoutes } from "./routes/broadcasts";
import { examRoutes } from "./routes/exams";
import { feedbackRoutes } from "./routes/feedback";
import { generatedTestRoutes } from "./routes/generatedTests";
import { leaderboardRoutes } from "./routes/leaderboard";
import { pinRoutes } from "./routes/pins";
import { pollRoutes } from "./routes/polls";
import { premiumRoutes } from "./routes/premium";
import { reportRoutes, adminReportRoutes, adminModerationRoutes, adminAuditLogRoutes, studentNotificationRoutes } from "./routes/reports";
import { drainNotificationOutbox } from "./services/reportNotifications";
import { roomRoutes } from "./routes/rooms";
import { syncRoutes } from "./routes/sync";
import { typographyRoutes } from "./routes/typographyPublished";
import { emojiRoutes, emojiAdminRoutes } from "./routes/emoji";
import { questionRoutes } from "./routes/questions";
import { crashIngestRoutes } from "./routes/crashes";
import { telegramWebhookRoutes } from "./routes/telegramWebhook";
import { telegramMiniAppApi, telegramMiniAppPage } from "./routes/telegramMiniApp";
import { handleStudentAuthPage, studentAuthPage } from "./routes/studentAuth";
import { AssetStorage } from "./storage";
import { TelegramMediaVault, TelegramMediaVaultError } from "./telegramMediaVault";
import { AuthUser, Env } from "./types";
import { getAdminPermissions, verifyFirebaseIdToken } from "./auth";
import { handleMcpRequest } from "./mcp/mcpHandler";
import { mcpOAuthRoutes, timingSafeEqualStrings } from "./mcp/mcpOAuth";
import { runPremiumExpiryReminders } from "./services/premiumExpiryCron";
import { promoteDueScheduledRoomMessages } from "./services/roomScheduler";
import { pruneExpiredTelegramProofReplays } from "./services/telegramStudentProof";
import { pruneExpiredWebhookUpdates } from "./services/webhookReplay";

type AppContext = Context<{ Bindings: Env; Variables: { user: AuthUser } }>;

const app = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

app.use("*", apiErrorContract);
app.use("*", operationMonitor);
app.use("/api/*", async (c, next) => {
  c.header("X-Content-Type-Options", "nosniff");
  c.header("Referrer-Policy", "no-referrer");
  await next();
});

// 1. CORS Middleware
app.use(
  "*",
  cors({
    origin: "*",
    allowMethods: ["GET", "POST", "PUT", "DELETE", "OPTIONS"],
    allowHeaders: [
      "Authorization",
      "Content-Type",
      "x-file-name",
      "X-Eve-Client",
      "x-eve-client",
      "X-Eve-Session-Instance",
      "x-eve-session-instance",
      "X-Eve-Avatar-Emoji",
      "x-eve-avatar-emoji",
      "X-Diagnostic-Key",
      "x-diagnostic-key",
      "X-Telegram-Init-Data",
      "x-telegram-init-data",
      "X-Telegram-Bot-Api-Secret-Token",
      "Accept",
      "MCP-Protocol-Version",
      "Mcp-Session-Id",
      "Last-Event-ID",
      "X-Eve-Mcp-Secret",
      "x-eve-mcp-secret",
    ],
    exposeHeaders: ["Mcp-Session-Id", "MCP-Protocol-Version"],
    maxAge: 86400,
  })
);

// 2. Health check (Public allowlist)
app.get("/api/health", (c) => {
  return c.json({
    status: "ok",
    app: "Eve Mock Test API",
    version: "2.0.0",
    timestamp: Date.now(),
  });
});

// Public App Config (Student-safe: maintenance, updates, telegram links, channel branding ONLY)
// Always read directly from primary D1 with Cache-Control: no-store so maintenance toggles propagate globally.
app.get("/api/app-config", async (c) => {
  c.header("Cache-Control", "no-store");
  try {
    const config = await readAppConfig(c.env.DB);
    const publicConfig = toPublicAppConfig(config);
    const authBotUsername = String(c.env.TELEGRAM_AUTH_BOT_USERNAME || "").trim().replace(/^@+/, "");
    const authWebAppUrl = String(c.env.TELEGRAM_AUTH_WEBAPP_URL || "").trim();
    return c.json({
      success: true,
      data: {
        ...publicConfig,
        ...(authBotUsername ? { telegramAuthBotUsername: authBotUsername } : {}),
        ...(authWebAppUrl.startsWith("https://") ? { telegramAuthWebAppUrl: authWebAppUrl } : {}),
      },
    });
  } catch {
    return c.json({ success: false, error: "App configuration unavailable" }, 503);
  }
});

// Public Legal HTML Pages (Play Store & Web accessible without auth)
app.get("/legal/:type", async (c) => {
  const type = (c.req.param("type") || "").trim().toLowerCase();
  const rendered = await renderLegalHtmlResponse(getReadDb(c.env.DB), type);
  c.header("Cache-Control", "public, max-age=300");
  return c.html(rendered.html, rendered.status as 200 | 404);
});

// Public Announcement Channel Avatar Reader
app.get("/api/announcement-channel/avatar", async (c) => {
  try {
    const config = await readAppConfig(getReadDb(c.env.DB));
    return await serveStoredAvatarResponse(
      c,
      config.announcementChannelAvatarUrl,
      "channel-avatars/"
    );
  } catch {
    return c.json({ success: false, error: "Channel avatar unavailable" }, 404);
  }
});

// Public Maintenance Screen Visual Avatar Reader
app.get("/api/maintenance/avatar", async (c) => {
  try {
    const config = await readAppConfig(getReadDb(c.env.DB));
    return await serveStoredAvatarResponse(
      c,
      config.maintenanceAvatarUrl,
      "maintenance-avatars/"
    );
  } catch {
    return c.json({ success: false, error: "Maintenance avatar unavailable" }, 404);
  }
});

// Public Floating Community Link
app.get("/api/floating-link", async (c) => {
  const db = getReadDb(c.env.DB);
  try {
    const row = await db.prepare("SELECT body FROM app_content WHERE id = 'floating_link'").first<{ body: string }>();
    if (!row || !row.body) {
      return c.json({ success: true, data: { url: "", x: null, y: null }, url: "" });
    }
    let url = "";
    let x: number | null = null;
    let y: number | null = null;
    const trimmed = row.body.trim();
    if (trimmed.startsWith("{")) {
      try {
        const parsed = JSON.parse(trimmed);
        url = typeof parsed.url === "string" ? parsed.url.trim() : "";
        x = typeof parsed.x === "number" && !isNaN(parsed.x) ? parsed.x : null;
        y = typeof parsed.y === "number" && !isNaN(parsed.y) ? parsed.y : null;
      } catch {
        url = trimmed;
      }
    } else {
      url = trimmed;
    }
    return c.json({ success: true, data: { url, x, y }, url, x, y });
  } catch (err: any) {
    console.error("Floating link read failed", { name: err?.name || "error" });
    return c.json({ success: false, error: "Floating link unavailable" }, 500);
  }
});

// Post-quantum TLS key-exchange observability (read-only, zero D1 writes, zero PII).
// A Worker executes after edge TLS termination and cannot upgrade an existing connection.
const HYBRID_PQ_TLS_GROUPS = new Set([
  "X25519MLKEM768",
  "SecP256r1MLKEM768",
  "SecP384r1MLKEM1024",
]);

const CLASSICAL_TLS_GROUPS = new Set([
  "X25519",
  "X448",
  "P-256",
  "P-384",
  "P-521",
  "secp256r1",
  "secp384r1",
  "secp521r1",
  "prime256v1",
  "ffdhe2048",
  "ffdhe3072",
  "ffdhe4096",
]);

export type TlsNegotiationClass = "HYBRID_POST_QUANTUM" | "CLASSICAL" | "UNKNOWN";

export interface TransportSecurityObservation {
  negotiation: TlsNegotiationClass;
  keyExchangeGroup: string | null;
  tlsVersion: string | null;
  postEdgeObservation: true;
}

export function classifyTlsKeyExchangeGroup(rawGroup: unknown): {
  negotiation: TlsNegotiationClass;
  keyExchangeGroup: string | null;
} {
  if (typeof rawGroup !== "string") {
    return { negotiation: "UNKNOWN", keyExchangeGroup: null };
  }
  const group = rawGroup.trim();
  if (!group || group.toUpperCase() === "UNK" || group.toLowerCase() === "unknown" || group.toLowerCase() === "none") {
    return { negotiation: "UNKNOWN", keyExchangeGroup: null };
  }
  const safeGroup = /^[A-Za-z0-9._-]{1,48}$/.test(group) ? group : null;
  if (HYBRID_PQ_TLS_GROUPS.has(group)) {
    return { negotiation: "HYBRID_POST_QUANTUM", keyExchangeGroup: group };
  }
  if (CLASSICAL_TLS_GROUPS.has(group)) {
    return { negotiation: "CLASSICAL", keyExchangeGroup: group };
  }
  return { negotiation: "UNKNOWN", keyExchangeGroup: safeGroup };
}

export function inspectRequestTransportSecurity(request: Request): TransportSecurityObservation {
  const cf = (request as Request & { cf?: { tlsClientKeyExchangeGroup?: unknown; tlsVersion?: unknown } }).cf;
  const { negotiation, keyExchangeGroup } = classifyTlsKeyExchangeGroup(cf?.tlsClientKeyExchangeGroup);
  const rawTlsVersion = typeof cf?.tlsVersion === "string" ? cf.tlsVersion.trim() : "";
  const tlsVersion = /^TLSv1\.[0-3]$/.test(rawTlsVersion) ? rawTlsVersion : null;
  return {
    negotiation,
    keyExchangeGroup,
    tlsVersion,
    postEdgeObservation: true,
  };
}

// These diagnostic routes are registered BEFORE the general /api/* auth
// middleware, so c.get("user") cannot establish Firebase identity here.
// Verify the token against Google's keys and fetch admin rights from D1.
async function isDiagnosticAuthorized(c: AppContext): Promise<boolean> {
  const authHeader = c.req.header("Authorization");
  const bearerToken = authHeader?.startsWith("Bearer ") ? authHeader.substring(7).trim() : null;
  const diagKey = c.req.header("X-Diagnostic-Key") || c.req.header("x-diagnostic-key") || bearerToken;
  if (diagKey && c.env.DIAGNOSTIC_KEY && timingSafeEqualStrings(diagKey.trim(), c.env.DIAGNOSTIC_KEY.trim())) {
    return true;
  }

  if (!bearerToken) return false;
  try {
    const identity = await verifyFirebaseIdToken(bearerToken, c.env.FIREBASE_PROJECT_ID);
    if (!identity.emailVerified || !identity.email) return false;
    const cleanEmail = identity.email.toLowerCase().trim();
    const profile = await c.env.DB
      .prepare("SELECT disabled FROM users WHERE id = ? OR LOWER(TRIM(email)) = ? LIMIT 1")
      .bind(identity.uid, cleanEmail)
      .first<{ disabled?: number }>();
    if (profile?.disabled === 1) return false;
    const permissions = await getAdminPermissions(c.env.DB, identity.email, c.env);
    return permissions?.rights.includes("view_analytics_logs") === true;
  } catch {
    // Invalid or expired Firebase tokens and missing D1 rights fail closed.
    return false;
  }
}

// Diagnostic Handler for D1 (strictly read-only — zero writes to production tables)
async function handleD1Diagnostic(c: AppContext) {
  c.header("Cache-Control", "no-store");
  if (!await isDiagnosticAuthorized(c)) {
    return c.json(
      {
        success: false,
        error: "Unauthorized: Diagnostic operations require admin privileges or diagnostic secret key.",
      },
      401
    );
  }

  try {
    const db = c.env.DB;
    const { results: tables } = await db
      .prepare(
        "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE '_cf_%' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'd1_%' ORDER BY name;"
      )
      .all<{ name: string }>();

    const { results: indexes } = await db
      .prepare("SELECT name FROM sqlite_master WHERE type='index' AND name NOT LIKE 'sqlite_%';")
      .all<{ name: string }>();

    const { results: triggers } = await db
      .prepare("SELECT name FROM sqlite_master WHERE type='trigger';")
      .all<{ name: string }>();

    const ping = await db.prepare("SELECT 1 AS ok").first<{ ok: number }>();
    if (ping?.ok !== 1) {
      throw new Error("D1 read probe failed");
    }

    return c.json({
      success: true,
      status: "connected",
      mode: "read-only",
      tableCount: (tables || []).length,
      tables: (tables || []).map((t: any) => t.name),
      indexCount: (indexes || []).length,
      triggerCount: (triggers || []).length,
      readOnlyTest: "PASS",
      transport: inspectRequestTransportSecurity(c.req.raw),
    });
  } catch (err: any) {
    console.error("D1 diagnostic failure", { name: err?.name || "error" });
    return c.json({ success: false, error: "Diagnostic query failed" }, 500);
  }
}

// Diagnostic Handler for Telegram Media Vault / AssetStorage
async function handleStorageDiagnostic(c: AppContext) {
  c.header("Cache-Control", "no-store");
  if (!await isDiagnosticAuthorized(c)) {
    return c.json(
      {
        success: false,
        error: "Unauthorized: Diagnostic operations require admin privileges or diagnostic secret key.",
      },
      401
    );
  }

  const vault = new TelegramMediaVault(c.env);
  if (!c.env.EMOJI_BUCKET && !vault.isConfigured()) {
    return c.json(
      {
        success: false,
        error: "TELEGRAM_BOT_TOKEN and TELEGRAM_MEDIA_CHANNEL_ID are not configured on the Worker",
      },
      500
    );
  }

  try {
    const storage = new AssetStorage(c.env);
    const testId = `verify-${Date.now()}`;

    // 1. Banner upload & delete verification
    const bannerPath = `banners/test-${testId}.jpg`;
    const dummyBanner = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46]);
    const bannerRef = await storage.uploadFile(bannerPath, dummyBanner, "image/jpeg");
    await storage.deleteFiles([bannerRef.startsWith("tg:") ? bannerRef : bannerPath]);

    // 2. Syllabus upload & delete verification
    const syllabusPath = `syllabi/test-${testId}.pdf`;
    const dummyPdf = new TextEncoder().encode("%PDF-1.4\n%Test Eve Syllabus\n%%EOF");
    const syllabusRef = await storage.uploadFile(syllabusPath, dummyPdf, "application/pdf");
    await storage.deleteFiles([syllabusRef.startsWith("tg:") ? syllabusRef : syllabusPath]);

    return c.json({
      success: true,
      connection: "PASS",
      backend: storage.getStorageBackendLabel(),
      bannerUpload: "PASS",
      bannerDelete: "PASS",
      syllabusUpload: "PASS",
      syllabusDelete: "PASS",
      sampleBannerRef: bannerRef,
      sampleSyllabusRef: syllabusRef,
    });
  } catch (err: any) {
    console.error("Storage diagnostic failure", { name: err?.name || "error" });
    return c.json({ success: false, error: "Storage diagnostic failed" }, 500);
  }
}

// OAuth 2.1 Discovery, Dynamic Client Registration, Authorization & Token endpoints for /mcp
app.route("/", mcpOAuthRoutes);

// First-Party Remote MCP Server (Protected: dedicated EVE_MCP_SECRET)
app.all("/mcp", handleMcpRequest);

// Diagnostic Endpoints (Protected: requires admin or X-Diagnostic-Key; private no-store policy)
const privateDiagnosticCache = async (c: AppContext, next: () => Promise<void>) => {
  c.header("Cache-Control", "no-store");
  await next();
};
app.use("/api/diag/d1", privateDiagnosticCache);
app.use("/api/health/d1", privateDiagnosticCache);
app.use("/api/diag/storage", privateDiagnosticCache);
app.use("/api/health/storage", privateDiagnosticCache);
app.get("/api/diag/d1", handleD1Diagnostic);
app.get("/api/health/d1", handleD1Diagnostic);
app.get("/api/diag/storage", handleStorageDiagnostic);
app.get("/api/health/storage", handleStorageDiagnostic);

// 3. Layer 1: Per-IP Rate Limiting (300 req / 60s)
app.use("/api/*", ipRateLimit());

// 4. Authentication Middleware
app.use("/api/*", authMiddleware);
app.use("/api/*", adminJsonContract);

// 5. Layer 2: Per-User Rate Limiting (General 120/60s, submit 10, start 20, generate-now 5)
app.use("/api/*", userRateLimit());

// 5. Mount Domain Routers
app.route("/api/auth", authRoutes);
app.route("/api/users", authRoutes);
app.route("/api/exams", examRoutes);
app.route("/api/sync", syncRoutes);
app.route("/api/questions", questionRoutes);
app.route("/api/attempts", attemptRoutes);
app.route("/api/leaderboard", leaderboardRoutes);
app.route("/api/broadcasts", broadcastRoutes);
app.route("/api/rooms", roomRoutes);
app.route("/api/feedback", feedbackRoutes);
app.route("/api/banners", bannerRoutes);
app.route("/api/pins", pinRoutes);
app.route("/api/bookmarks", bookmarkRoutes);
app.route("/api/polls", pollRoutes);
app.route("/api/app-content", appContentRoutes);
app.route("/api/admin/system", monitoringRoutes);
app.route("/api/admin", adminRoutes);
app.route("/api/generated-tests", generatedTestRoutes);
app.route("/api/premium", premiumRoutes);
app.route("/api/reports", reportRoutes);
app.route("/api/student/notifications", studentNotificationRoutes);
app.route("/api/admin/reports", adminReportRoutes);
app.route("/api/admin/moderation", adminModerationRoutes);
app.route("/api/admin/audit-log", adminAuditLogRoutes);
app.route("/api/admin/emoji", emojiAdminRoutes);
app.route("/api/emoji", emojiRoutes);
app.route("/api/crashes", crashIngestRoutes);
app.route("/api/typography", typographyRoutes);
app.route("/api/telegram/webhook", telegramWebhookRoutes);
app.route("/api/telegram/miniapp", telegramMiniAppApi);
app.route("/admin-miniapp", telegramMiniAppPage);
app.route("/student-auth", studentAuthPage);
app.get("/student-auth/", handleStudentAuthPage);

// 6. Global Error Handling & 404
app.notFound((c) => {
  return c.json({ success: false, error: `Route not found: ${c.req.method} ${c.req.path}` }, 404);
});

app.onError((err, c) => {
  if (err instanceof HTTPException) {
    return c.json({ success: false, error: err.status < 500 ? err.message : "Request protection is temporarily unavailable. Please retry." }, err.status);
  }
  if (err instanceof TelegramMediaVaultError && err.status === 400) {
    return c.json({ success: false, error: err.message }, 400);
  }
  console.error("Unhandled Worker failure", { name: err.name });
  return c.json({ success: false, error: "The server could not complete this operation. Please retry.", requestId: c.res.headers.get("X-Request-ID") }, 500);
});

const DAILY_CRON_EXPRESSION = "30 3 * * *";

export default {
  fetch: app.fetch,
  scheduled(event: ScheduledEvent, env: Env, ctx: ExecutionContext) {
    const now = event?.scheduledTime || Date.now();
    const isDailyCron = !event?.cron || event.cron === DAILY_CRON_EXPRESSION;
    const tasks: Promise<unknown>[] = [
      promoteDueScheduledRoomMessages(env, now).catch((err) => {
        console.warn("Room scheduled message promotion failed", { name: err?.name || "error" });
      }),
      pruneExpiredRateLimits(env.DB, now).catch((err) => {
        console.warn("Expired rate_limits cleanup failed", { name: err?.name || "error" });
      }),
      pruneExpiredTelegramProofReplays(env.DB, now).catch((err) => {
        console.warn("Expired telegram_proof_replays cleanup failed", { name: err?.name || "error" });
      }),
      pruneExpiredWebhookUpdates(env.DB, now).catch((err) => {
        console.warn("Expired telegram_webhook_updates cleanup failed", { name: err?.name || "error" });
      }),
      pruneExpiredPresenceSessions(env.DB, now).catch((err) => {
        console.warn("Expired user_presence_sessions cleanup failed", { name: err?.name || "error" });
      }),
    ];
    if (isDailyCron) {
      tasks.push(runPremiumExpiryReminders(env, now));
    }
    ctx.waitUntil(Promise.allSettled(tasks));
    ctx.waitUntil(drainNotificationOutbox(env, { now }));
  },
};
