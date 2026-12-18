// ============================================================================
// Banners, Promotions & Festival Wishes Engine
// Supports placements (home | popup | exam), content kinds (media | sticker_wish | countdown),
// magic-byte media validation, strict deep-link actions, schedules, per-device cap versions,
// soft delete + undo restore, D1-safe daily IST analytics, and kill switches.
// ============================================================================

import { Context, Hono } from "hono";
import { getAdminPermissions, peekJwtAlgorithm, verifyFirebaseIdToken, verifyStudentSessionToken } from "../auth";
import { requirePermission } from "../middleware/authMiddleware";
import { checkRateLimit } from "../middleware/rateLimiter";
import { cleanupMedia } from "../services/mediaCleanup";
import { AssetStorage } from "../storage";
import { AuthUser, Env, HomeBannerRow } from "../types";
import { readAppConfig } from "../util/appConfig";
import { prepareAdminAuditLog } from "../util/auditLog";
import { getReadDb } from "../util/d1Session";
import { matchStudentEdgeCache, purgeEdgeCache, storeStudentEdgeCache } from "../util/edgeCache";
import { serveCachedStorageMedia } from "../util/mediaCache";

export const bannerRoutes = new Hono<{ Bindings: Env; Variables: { user: AuthUser } }>();

const MAX_BANNER_IMAGE_BYTES = 5 * 1024 * 1024;
const MAX_BANNER_GIF_BYTES = 5 * 1024 * 1024;
const MAX_BANNER_VIDEO_BYTES = 20 * 1024 * 1024;
const MAX_POSTER_IMAGE_BYTES = 5 * 1024 * 1024;

export const VALID_PLACEMENTS = ["home", "popup", "exam"] as const;
export type BannerPlacement = (typeof VALID_PLACEMENTS)[number];

export const VALID_CONTENT_KINDS = ["media", "sticker_wish", "countdown"] as const;
export type BannerContentKind = (typeof VALID_CONTENT_KINDS)[number];

export const VALID_LINK_DISPLAY_MODES = ["hidden", "custom_name"] as const;
export type LinkDisplayMode = (typeof VALID_LINK_DISPLAY_MODES)[number];

export const VALID_ACTION_TYPES = ["none", "url", "exam", "premium", "announcements"] as const;
export type BannerActionType = (typeof VALID_ACTION_TYPES)[number];

export const VALID_BANNER_STATUSES = ["draft", "active", "paused"] as const;
export type BannerStatus = (typeof VALID_BANNER_STATUSES)[number];

export const VALID_FREQUENCY_WINDOWS = ["lifetime", "daily"] as const;
export type FrequencyWindow = (typeof VALID_FREQUENCY_WINDOWS)[number];

export const VALID_COUNTDOWN_EXPIRED_MODES = ["hide", "show_zero", "custom_text"] as const;

export const HOME_EXAM_SIZE_PRESETS = [
  "slim_4_1",
  "compact_32_1",
  "standard_28_1",
  "wide_22_1",
  "medium_16_9",
  "tall_3_2",
  "featured_4_3",
] as const;

export const POPUP_SIZE_PRESETS = [
  "popup_compact_16_9",
  "popup_standard_4_3",
  "popup_square_1_1",
  "popup_portrait_4_5",
] as const;

const BANNER_CACHE_CONTROL = "public, max-age=30, stale-while-revalidate=30";
const BANNER_MEMORY_CACHE_TTL_MS = 30_000;

export function getIstDateString(epochMs: number = Date.now()): string {
  try {
    return new Intl.DateTimeFormat("en-CA", {
      timeZone: "Asia/Kolkata",
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
    }).format(new Date(epochMs));
  } catch {
    const ist = new Date(epochMs + 19800_000);
    return ist.toISOString().slice(0, 10);
  }
}

function getIstDateDaysAgo(daysAgo: number, nowMs: number = Date.now()): string {
  return getIstDateString(nowMs - daysAgo * 86_400_000);
}

export function normalizeHttpsUrl(rawValue: unknown): string | null {
  const urlText = typeof rawValue === "string" ? rawValue.trim() : (rawValue == null ? "" : null);
  if (urlText === null) return null;
  if (!urlText) return "";
  if (urlText.length > 2048 || /[\u0000-\u0020\u007F]/.test(urlText)) return null;
  try {
    const url = new URL(urlText);
    if (url.protocol !== "https:" || !url.hostname || url.username || url.password) {
      return null;
    }
    return url.href;
  } catch {
    return null;
  }
}

function normalizeBannerLink(urlValue: unknown, labelValue: unknown): { url: string; label: string } | null {
  const url = normalizeHttpsUrl(urlValue);
  const labelRaw = typeof labelValue === "string" ? labelValue : (labelValue == null ? "" : null);
  if (url === null || labelRaw === null) return null;
  const label = labelRaw.replace(/[\u0000-\u001F\u007F]/g, " ").trim().slice(0, 64);
  return { url, label };
}

function sanitizeShortText(raw: unknown, maxLen: number): string {
  if (typeof raw !== "string") return "";
  return raw.replace(/[\u0000-\u001F\u007F]/g, " ").trim().slice(0, maxLen);
}

function normalizeBannerMediaHint(declared: string | null | undefined, hint: string): "image" | "gif" | "video" {
  const rawType = String(declared || "").trim().toLowerCase();
  if (rawType === "video") return "video";
  if (rawType === "gif") return "gif";
  if (rawType === "image") {
    if (/\.gif(\?|\s|$)/i.test(hint)) return "gif";
    return "image";
  }
  const lower = hint.toLowerCase();
  if (/\.(mp4|webm)(\?|\s|$)/i.test(lower)) return "video";
  if (/\.gif(\?|\s|$)/i.test(lower)) return "gif";
  return "image";
}

export function inferBannerMediaType(row: Partial<HomeBannerRow>): "image" | "gif" | "video" | null {
  const contentKind = String(row.content_kind || "media").trim().toLowerCase();
  if (contentKind === "sticker_wish" || contentKind === "countdown") {
    return null;
  }
  const hint = `${row.storage_path || ""} ${row.image_url || ""}`;
  return normalizeBannerMediaHint(row.media_type, hint);
}

export interface DetectedBannerMedia {
  mime: string;
  ext: string;
  mediaType: "image" | "gif" | "video";
}

/**
 * Validates media strictly by binary magic bytes AND rejects mismatched declared MIME types.
 */
export function detectBannerMedia(
  bytes: Uint8Array,
  declaredMime?: string
): DetectedBannerMedia | null {
  if (!bytes || bytes.length === 0) return null;

  let detected: DetectedBannerMedia | null = null;
  // JPEG (FF D8 FF)
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    detected = { mime: "image/jpeg", ext: "jpg", mediaType: "image" };
  }
  // PNG (89 50 4E 47)
  else if (bytes.length >= 4 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) {
    detected = { mime: "image/png", ext: "png", mediaType: "image" };
  }
  // GIF87a / GIF89a
  else if (
    bytes.length >= 6 &&
    bytes[0] === 0x47 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x38 &&
    (bytes[4] === 0x37 || bytes[4] === 0x39) && bytes[5] === 0x61
  ) {
    detected = { mime: "image/gif", ext: "gif", mediaType: "gif" };
  }
  // WebP (RIFF....WEBP)
  else if (
    bytes.length >= 12 &&
    bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46 &&
    bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50
  ) {
    detected = { mime: "image/webp", ext: "webp", mediaType: "image" };
  }
  // MP4 ('ftyp' at offset 4)
  else if (bytes.length >= 8 && bytes[4] === 0x66 && bytes[5] === 0x74 && bytes[6] === 0x79 && bytes[7] === 0x70) {
    detected = { mime: "video/mp4", ext: "mp4", mediaType: "video" };
  }
  // WebM / EBML (1A 45 DF A3)
  else if (bytes.length >= 4 && bytes[0] === 0x1a && bytes[1] === 0x45 && bytes[2] === 0xdf && bytes[3] === 0xa3) {
    detected = { mime: "video/webm", ext: "webm", mediaType: "video" };
  }

  if (!detected) return null;

  const rawDeclared = String(declaredMime || "").split(";")[0].trim().toLowerCase();
  if (rawDeclared && rawDeclared !== "application/octet-stream") {
    const normalizedDeclared = rawDeclared === "image/jpg" ? "image/jpeg" : rawDeclared;
    if (normalizedDeclared !== detected.mime) {
      return null;
    }
  }
  return detected;
}

function decodeBase64Payload(rawB64: string, maxBytes: number): Uint8Array | null {
  const trimmed = rawB64.trim();
  if (!trimmed) return null;
  const commaIdx = trimmed.indexOf(",");
  const cleanB64 = trimmed.startsWith("data:") && commaIdx > 0 ? trimmed.slice(commaIdx + 1) : trimmed;
  if (cleanB64.length > Math.ceil((maxBytes * 4) / 3) + 64) {
    return null;
  }
  try {
    const binary = atob(cleanB64);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    return bytes;
  } catch {
    return null;
  }
}

async function getBannerColumnNames(db: D1Database): Promise<Set<string>> {
  const cols = new Set<string>();
  try {
    const { results } = await db.prepare("PRAGMA table_info(home_banners)").all<{ name: string }>();
    for (const row of results || []) {
      if (row?.name) cols.add(row.name.toLowerCase());
    }
  } catch {}
  return cols;
}

export interface BannerStatsSummary {
  todayViews: number;
  todayClicks: number;
  last7Views: number;
  last7Clicks: number;
  totalViews: number;
  totalClicks: number;
  ctrPercent: number;
}

const EMPTY_STATS: BannerStatsSummary = {
  todayViews: 0,
  todayClicks: 0,
  last7Views: 0,
  last7Clicks: 0,
  totalViews: 0,
  totalClicks: 0,
  ctrPercent: 0,
};

function computeStatsFromDailyRows(
  rows: Array<{ stat_date_ist: string; impressions: number; clicks: number }>,
  todayIst: string,
  last7StartIst: string
): BannerStatsSummary {
  let todayViews = 0;
  let todayClicks = 0;
  let last7Views = 0;
  let last7Clicks = 0;
  let totalViews = 0;
  let totalClicks = 0;
  for (const r of rows) {
    const imp = Math.max(0, Number(r.impressions || 0));
    const clk = Math.max(0, Number(r.clicks || 0));
    totalViews += imp;
    totalClicks += clk;
    if (r.stat_date_ist === todayIst) {
      todayViews += imp;
      todayClicks += clk;
    }
    if (r.stat_date_ist >= last7StartIst) {
      last7Views += imp;
      last7Clicks += clk;
    }
  }
  const ctrPercent = totalViews > 0 ? Math.round((totalClicks / totalViews) * 10000) / 100 : 0;
  return {
    todayViews,
    todayClicks,
    last7Views,
    last7Clicks,
    totalViews,
    totalClicks,
    ctrPercent,
  };
}

function mapBannerRow(r: HomeBannerRow, stats?: BannerStatsSummary) {
  const placement = VALID_PLACEMENTS.includes((r.placement || "home") as BannerPlacement)
    ? (r.placement as BannerPlacement)
    : "home";
  const contentKind = VALID_CONTENT_KINDS.includes((r.content_kind || "media") as BannerContentKind)
    ? (r.content_kind as BannerContentKind)
    : "media";
  const mediaType = inferBannerMediaType(r);
  const rawStatus = String(r.status || (r.active ? "active" : "paused")).trim().toLowerCase();
  const status: BannerStatus = VALID_BANNER_STATUSES.includes(rawStatus as BannerStatus)
    ? (rawStatus as BannerStatus)
    : (r.active ? "active" : "paused");
  const linkDisplayMode: LinkDisplayMode = r.link_display_mode === "custom_name"
    ? "custom_name"
    : (r.link_display_mode === "hidden" ? "hidden" : (r.link_label ? "custom_name" : "hidden"));
  const rawActionType = String(r.action_type || (r.link_url ? "url" : "none")).trim().toLowerCase();
  const actionType: BannerActionType = VALID_ACTION_TYPES.includes(rawActionType as BannerActionType)
    ? (rawActionType as BannerActionType)
    : (r.link_url ? "url" : "none");
  const actionTarget = String(r.action_target || (actionType === "url" ? (r.link_url || "") : "")).trim();
  const linkUrl = actionType === "url" ? actionTarget : (r.link_url || "");
  const defaultPreset = placement === "popup" ? "popup_standard_4_3" : "standard_28_1";
  const sizePreset = String(r.size_preset || defaultPreset).trim() || defaultPreset;

  return {
    id: r.id,
    imageUrl: r.image_url || "",
    storagePath: r.storage_path || null,
    mediaType,
    order: r.order_index,
    uploadedAt: r.uploaded_at,
    uploadedBy: r.uploaded_by,
    active: status === "active" && Boolean(r.active) && !r.deleted_at,
    status,
    linkUrl,
    linkLabel: r.link_label || "",
    placement,
    targetExamId: r.target_exam_id || "",
    contentKind,
    sizePreset,
    customHeightDp: Math.max(0, Number(r.custom_height_dp || 0)),
    linkDisplayMode,
    actionType,
    actionTarget,
    stickerDescriptor: r.sticker_descriptor || "",
    wishTitle: r.wish_title || "",
    wishSubtitle: r.wish_subtitle || "",
    wishBgColors: r.wish_bg_colors || "",
    hideCloseButton: Boolean(r.hide_close_button),
    autoDismissSeconds: Math.max(0, Number(r.auto_dismiss_seconds || 0)),
    targetAt: Math.max(0, Number(r.target_at || 0)),
    timezone: r.timezone || "Asia/Kolkata",
    countdownExpiredMode: r.countdown_expired_mode || "hide",
    countdownExpiredText: r.countdown_expired_text || "",
    maxImpressionsPerDevice: Math.max(0, Number(r.max_impressions_per_device || 0)),
    frequencyWindow: r.frequency_window === "daily" ? "daily" : "lifetime",
    capVersion: Math.max(1, Number(r.cap_version || 1)),
    startsAt: Math.max(0, Number(r.starts_at || 0)),
    endsAt: Math.max(0, Number(r.ends_at || 0)),
    posterUrl: r.poster_url || "",
    fallbackMediaUrl: r.fallback_media_url || "",
    contentDescription: r.content_description || "",
    deletedAt: r.deleted_at ?? null,
    updatedAt: Number(r.updated_at || r.uploaded_at || 0),
    targetTier: r.target_tier || "all",
    ...(stats ? { stats } : {}),
  };
}

function isBannerScheduledNow(r: HomeBannerRow, nowMs: number): boolean {
  const startsAt = Number(r.starts_at || 0);
  const endsAt = Number(r.ends_at || 0);
  if (startsAt > 0 && nowMs < startsAt) return false;
  if (endsAt > 0 && nowMs >= endsAt) return false;
  return true;
}

export async function fetchActiveBannersPayload(
  db: D1Database,
  options?: {
    placement?: BannerPlacement | "all";
    examId?: string;
    tier?: "free" | "premium";
    legacyHomeMediaOnly?: boolean;
    includeDrafts?: boolean;
    nowMs?: number;
  }
) {
  const nowMs = options?.nowMs ?? Date.now();
  const cols = await getBannerColumnNames(db);
  const hasDeletedAt = cols.has("deleted_at");
  const hasPlacement = cols.has("placement");
  const hasContentKind = cols.has("content_kind");
  const hasStatus = cols.has("status");
  let bannersDisabled = false;
  let popupsDisabled = false;
  if (!options?.includeDrafts) {
    try {
      const appCfg = await readAppConfig(db);
      bannersDisabled = Boolean(appCfg.bannersDisabled);
      popupsDisabled = Boolean(appCfg.popupsDisabled);
    } catch {}
  }

  let whereSql = "WHERE 1=1";
  if (hasDeletedAt) {
    whereSql += " AND deleted_at IS NULL";
  }
  if (!options?.includeDrafts) {
    if (hasStatus) {
      whereSql += " AND active = 1 AND (status IS NULL OR status = '' OR status = 'active')";
    } else {
      whereSql += " AND active = 1";
    }
  }
  const { results } = await db
    .prepare(`SELECT * FROM home_banners ${whereSql} ORDER BY order_index ASC, uploaded_at ASC`)
    .all<HomeBannerRow>();

  const rows = (results || []).filter((r) => {
    if (hasDeletedAt && r.deleted_at) return false;
    const rowPlacement = hasPlacement && r.placement ? String(r.placement).toLowerCase() : "home";
    const rowKind = hasContentKind && r.content_kind ? String(r.content_kind).toLowerCase() : "media";
    const rowStatus = hasStatus && r.status ? String(r.status).toLowerCase() : (r.active ? "active" : "paused");

    if (!options?.includeDrafts) {
      if (!r.active || rowStatus !== "active") return false;
      if (!isBannerScheduledNow(r, nowMs)) return false;
      if (rowPlacement === "popup" && popupsDisabled) return false;
      if ((rowPlacement === "home" || rowPlacement === "exam") && bannersDisabled) return false;
    }

    if (options?.legacyHomeMediaOnly) {
      return rowPlacement === "home" && rowKind === "media";
    }

    if (options?.placement && options.placement !== "all") {
      if (rowPlacement !== options.placement) return false;
      if (options.placement === "exam" && options.examId) {
        const targetExam = String(r.target_exam_id || "").trim();
        if (targetExam && targetExam !== options.examId) return false;
      }
    }

    if (options?.tier) {
      const targetTier = String(r.target_tier || "all").trim().toLowerCase();
      if (targetTier === "free" && options.tier !== "free") return false;
      if (targetTier === "premium" && options.tier !== "premium") return false;
    }

    return true;
  });

  return rows.map((r) => mapBannerRow(r));
}

async function resolveVerifiedStudentTier(
  c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>
): Promise<{ tier: "free" | "premium"; user: AuthUser | null }> {
  const authHeader = c.req.header("Authorization");
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return { tier: "free", user: null };
  }
  const token = authHeader.substring(7).trim();
  if (!token) {
    return { tier: "free", user: null };
  }
  try {
    let user: AuthUser;
    const alg = peekJwtAlgorithm(token);
    if (alg === "HS256") {
      user = await verifyStudentSessionToken(token, c.env);
    } else {
      user = await verifyFirebaseIdToken(token, c.env.FIREBASE_PROJECT_ID);
      user.tokenType = "firebase";
    }
    const db = getReadDb(c.env.DB);
    const now = Date.now();
    const ent = await db
      .prepare(
        `SELECT 1 AS ok FROM premium_entitlements
         WHERE user_id = ? AND status = 'ACTIVE' AND (is_lifetime = 1 OR expires_at IS NULL OR expires_at > ?)
         LIMIT 1`
      )
      .bind(user.uid, now)
      .first<{ ok: number }>()
      .catch(() => null);
    return { tier: ent?.ok === 1 ? "premium" : "free", user };
  } catch {
    return { tier: "free", user: null };
  }
}

async function resolveAdminFromBearerIfUnset(
  c: Context<{ Bindings: Env; Variables: { user: AuthUser } }>
): Promise<AuthUser | null> {
  try {
    const existing = c.get("user");
    if (existing?.uid) return existing;
  } catch {}
  const authHeader = c.req.header("Authorization");
  if (!authHeader || !authHeader.startsWith("Bearer ")) return null;
  const token = authHeader.substring(7).trim();
  if (!token) return null;
  try {
    const identity = await verifyFirebaseIdToken(token, c.env.FIREBASE_PROJECT_ID);
    const perms = identity.email ? await getAdminPermissions(c.env.DB, identity.email, c.env) : null;
    if (!perms || !perms.rights.includes("manage_content")) return null;
    return { ...identity, isAdmin: true, tokenType: "firebase" };
  } catch {
    return null;
  }
}

// GET /api/banners - Student/public banner feed + admin preview-as-student
bannerRoutes.get("/", async (c) => {
  const previewFlag = String(c.req.query("preview") || "").trim();
  const isPreview = previewFlag === "1" || previewFlag.toLowerCase() === "true";
  const rawPlacement = String(c.req.query("placement") || "").trim().toLowerCase();
  const rawExamId = String(c.req.query("examId") || "").trim().slice(0, 128);
  const db = getReadDb(c.env.DB);

  if (isPreview) {
    const adminUser = await resolveAdminFromBearerIfUnset(c);
    if (!adminUser) {
      return c.json({ success: false, error: "Admin manage_content permission required for draft preview" }, 403);
    }
    const perms = adminUser.email ? await getAdminPermissions(c.env.DB, adminUser.email, c.env) : null;
    if (!adminUser.isAdmin || (perms && !perms.rights.includes("manage_content"))) {
      return c.json({ success: false, error: "Admin manage_content permission required for draft preview" }, 403);
    }
    const placement = rawPlacement === "all" || VALID_PLACEMENTS.includes(rawPlacement as BannerPlacement)
      ? (rawPlacement as BannerPlacement | "all")
      : "all";
    const data = await fetchActiveBannersPayload(db, {
      placement,
      examId: rawExamId || undefined,
      includeDrafts: true,
    });
    c.header("Cache-Control", "no-store");
    return c.json({ success: true, preview: true, serverNow: Date.now(), data });
  }

  const legacyHomeMediaOnly = !rawPlacement;
  const placement: BannerPlacement | "all" = legacyHomeMediaOnly
    ? "home"
    : (rawPlacement === "all" || VALID_PLACEMENTS.includes(rawPlacement as BannerPlacement)
      ? (rawPlacement as BannerPlacement | "all")
      : "home");

  if (!legacyHomeMediaOnly && rawPlacement !== "all" && !VALID_PLACEMENTS.includes(rawPlacement as BannerPlacement)) {
    return c.json({ success: false, error: "Invalid placement filter" }, 400);
  }

  const { tier } = await resolveVerifiedStudentTier(c);
  const cachePlacementKey = legacyHomeMediaOnly ? "legacy_home" : placement;
  const cacheKeyUrl = `https://eve-edge-cache.internal/api/banners?placement=${encodeURIComponent(cachePlacementKey)}&examId=${encodeURIComponent(rawExamId)}&tier=${tier}`;

  const cacheOpts = {
    allowPublicAdminRead: true,
    cacheKeyUrl,
    cacheControl: BANNER_CACHE_CONTROL,
    memoryTtlMs: BANNER_MEMORY_CACHE_TTL_MS,
  };

  const cached = await matchStudentEdgeCache(c, undefined, cacheOpts);
  if (cached) return cached;

  const data = await fetchActiveBannersPayload(db, {
    placement,
    examId: rawExamId || undefined,
    tier,
    legacyHomeMediaOnly,
  });

  return storeStudentEdgeCache(
    c,
    c.json({ success: true, serverNow: Date.now(), data }),
    undefined,
    cacheOpts
  );
});

async function loadStatsMapForBanners(db: D1Database, nowMs: number = Date.now()): Promise<Map<string, BannerStatsSummary>> {
  const map = new Map<string, BannerStatsSummary>();
  try {
    const todayIst = getIstDateString(nowMs);
    const last7StartIst = getIstDateDaysAgo(6, nowMs);
    const { results } = await db
      .prepare("SELECT banner_id, stat_date_ist, impressions, clicks FROM banner_stats")
      .all<{ banner_id: string; stat_date_ist: string; impressions: number; clicks: number }>();

    const grouped = new Map<string, Array<{ stat_date_ist: string; impressions: number; clicks: number }>>();
    for (const row of results || []) {
      if (!row?.banner_id) continue;
      let list = grouped.get(row.banner_id);
      if (!list) {
        list = [];
        grouped.set(row.banner_id, list);
      }
      list.push(row);
    }
    for (const [bannerId, rows] of grouped.entries()) {
      map.set(bannerId, computeStatsFromDailyRows(rows, todayIst, last7StartIst));
    }
  } catch {
    // banner_stats table may not exist in pre-0056 isolated harnesses.
  }
  return map;
}

// GET /api/banners/manage - Full admin banner list with Today / 7d / Total IST stats + kill switches
bannerRoutes.get("/manage", requirePermission("manage_content"), async (c) => {
  const db = getReadDb(c.env.DB);
  const cols = await getBannerColumnNames(db);
  const includeDeleted = String(c.req.query("includeDeleted") || "") === "1";
  const whereSql = cols.has("deleted_at") && !includeDeleted ? "WHERE deleted_at IS NULL" : "";
  const [{ results }, statsMap, appConfig] = await Promise.all([
    db.prepare(`SELECT * FROM home_banners ${whereSql} ORDER BY order_index ASC, uploaded_at ASC`).all<HomeBannerRow>(),
    loadStatsMapForBanners(db),
    readAppConfig(c.env.DB).catch(() => null),
  ]);

  return c.json({
    success: true,
    serverNow: Date.now(),
    killSwitches: {
      bannersDisabled: Boolean(appConfig?.bannersDisabled),
      popupsDisabled: Boolean(appConfig?.popupsDisabled),
    },
    data: (results || []).map((r) => mapBannerRow(r, statsMap.get(r.id) || EMPTY_STATS)),
  });
});

// GET /api/banners/stats - Aggregated IST daily stats for all banners
bannerRoutes.get("/stats", requirePermission("manage_content"), async (c) => {
  const db = getReadDb(c.env.DB);
  const statsMap = await loadStatsMapForBanners(db);
  const out: Record<string, BannerStatsSummary> = {};
  for (const [id, summary] of statsMap.entries()) {
    out[id] = summary;
  }
  return c.json({
    success: true,
    timezone: "Asia/Kolkata",
    todayIst: getIstDateString(),
    data: out,
  });
});

// GET /api/banners/:id/stats - Detailed daily IST stats for a single banner
bannerRoutes.get("/:id/stats", requirePermission("manage_content"), async (c) => {
  const id = c.req.param("id") || "";
  const db = getReadDb(c.env.DB);
  const exists = await db.prepare("SELECT id FROM home_banners WHERE id = ?").bind(id).first<{ id: string }>();
  if (!exists) {
    return c.json({ success: false, error: "Banner not found" }, 404);
  }
  const todayIst = getIstDateString();
  const last7StartIst = getIstDateDaysAgo(6);
  const { results } = await db
    .prepare("SELECT stat_date_ist, impressions, clicks FROM banner_stats WHERE banner_id = ? ORDER BY stat_date_ist DESC LIMIT 90")
    .bind(id)
    .all<{ stat_date_ist: string; impressions: number; clicks: number }>()
    .catch(() => ({ results: [] as Array<{ stat_date_ist: string; impressions: number; clicks: number }> }));

  const rows = results || [];
  return c.json({
    success: true,
    timezone: "Asia/Kolkata",
    summary: computeStatsFromDailyRows(rows, todayIst, last7StartIst),
    daily: rows.map((r) => ({
      dateIst: r.stat_date_ist,
      views: Number(r.impressions || 0),
      clicks: Number(r.clicks || 0),
      ctrPercent: Number(r.impressions || 0) > 0
        ? Math.round((Number(r.clicks || 0) / Number(r.impressions || 0)) * 10000) / 100
        : 0,
    })),
  });
});

// PUT /api/banners/kill-switches - Toggle emergency Disable All Banners / Disable All Popups
bannerRoutes.put("/kill-switches", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "JSON object required" }, 400);
  }
  const db = c.env.DB;
  let prevConfig: Record<string, any> = {};
  try {
    const existing = await db.prepare("SELECT body FROM app_content WHERE id = 'app_config'").first<{ body: string }>();
    if (existing?.body) {
      prevConfig = JSON.parse(existing.body);
    }
  } catch {}

  const prevBannersDisabled = Boolean(prevConfig.banners_disabled === true || prevConfig.bannersDisabled === true);
  const prevPopupsDisabled = Boolean(prevConfig.popups_disabled === true || prevConfig.popupsDisabled === true);

  let nextBannersDisabled = prevBannersDisabled;
  if (body.bannersDisabled !== undefined || body.banners_disabled !== undefined) {
    const raw = body.bannersDisabled !== undefined ? body.bannersDisabled : body.banners_disabled;
    if (typeof raw !== "boolean") {
      return c.json({ success: false, error: "bannersDisabled must be a boolean" }, 400);
    }
    nextBannersDisabled = raw;
  }

  let nextPopupsDisabled = prevPopupsDisabled;
  if (body.popupsDisabled !== undefined || body.popups_disabled !== undefined) {
    const raw = body.popupsDisabled !== undefined ? body.popupsDisabled : body.popups_disabled;
    if (typeof raw !== "boolean") {
      return c.json({ success: false, error: "popupsDisabled must be a boolean" }, 400);
    }
    nextPopupsDisabled = raw;
  }

  const now = Date.now();
  const nextObj = {
    ...prevConfig,
    banners_disabled: nextBannersDisabled,
    bannersDisabled: nextBannersDisabled,
    popups_disabled: nextPopupsDisabled,
    popupsDisabled: nextPopupsDisabled,
  };
  const patch = {
    banners_disabled: nextBannersDisabled,
    bannersDisabled: nextBannersDisabled,
    popups_disabled: nextPopupsDisabled,
    popupsDisabled: nextPopupsDisabled,
  };

  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(nextObj), now, user.email || "admin", JSON.stringify(patch));

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_KILL_SWITCH_UPDATED",
    description: `Kill switches updated (bannersDisabled: ${prevBannersDisabled}->${nextBannersDisabled}, popupsDisabled: ${prevPopupsDisabled}->${nextPopupsDisabled})`,
    targetType: "app_content",
    targetId: "app_config",
    metadata: {
      before: { bannersDisabled: prevBannersDisabled, popupsDisabled: prevPopupsDisabled },
      after: { bannersDisabled: nextBannersDisabled, popupsDisabled: nextPopupsDisabled },
    },
  });

  await db.batch([saveStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/app-config", "/api/banners"]);
  return c.json({
    success: true,
    data: { bannersDisabled: nextBannersDisabled, popupsDisabled: nextPopupsDisabled },
  });
});

// POST /api/banners/track - D1-safe session-batched daily analytics (requires verified token, ignores admins)
bannerRoutes.post("/track", async (c) => {
  const user = c.get("user");
  if (!user?.uid) {
    return c.json({ success: false, error: "Authentication required" }, 401);
  }
  if (user.isAdmin) {
    return c.json({ success: true, ignored: true });
  }

  const db = c.env.DB;
  const rl = await checkRateLimit(db, `banner_track:${user.uid}`, 30, 60_000).catch(() => ({ limited: false, retryAfter: 0 }));
  if (rl.limited) {
    return c.json({ success: false, error: "Too many tracking requests" }, 429);
  }

  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return c.json({ success: false, error: "JSON object required" }, 400);
  }
  const batchId = typeof body.batchId === "string" ? body.batchId.trim() : "";
  if (!batchId || batchId.length > 128 || /[\u0000-\u0020\u007F]/.test(batchId)) {
    return c.json({ success: false, error: "Valid batchId is required" }, 400);
  }
  const rawEvents = Array.isArray(body.events) ? body.events : [];
  if (rawEvents.length === 0 || rawEvents.length > 50) {
    return c.json({ success: false, error: "Provide 1 to 50 events in batch" }, 400);
  }

  const agg = new Map<string, { impressions: number; clicks: number }>();
  for (const ev of rawEvents) {
    if (!ev || typeof ev !== "object" || Array.isArray(ev)) continue;
    const item = ev as Record<string, unknown>;
    const bannerId = typeof item.bannerId === "string" ? item.bannerId.trim() : "";
    if (!bannerId || bannerId.length > 128) continue;
    const rawImp = Number(item.impressions ?? 0);
    const rawClk = Number(item.clicks ?? 0);
    const imp = Number.isFinite(rawImp) ? Math.min(5, Math.max(0, Math.floor(rawImp))) : 0;
    const clk = Number.isFinite(rawClk) ? Math.min(5, Math.max(0, Math.floor(rawClk))) : 0;
    if (imp === 0 && clk === 0) continue;
    const prev = agg.get(bannerId) || { impressions: 0, clicks: 0 };
    agg.set(bannerId, {
      impressions: Math.min(5, prev.impressions + imp),
      clicks: Math.min(5, prev.clicks + clk),
    });
  }

  if (agg.size === 0) {
    return c.json({ success: true, recorded: 0 });
  }

  const now = Date.now();
  const statDateIst = getIstDateString(now);

  // Atomically claim batchId first; duplicate retry fails UNIQUE constraint and never double-counts.
  try {
    await db
      .prepare("INSERT INTO banner_stat_batches (batch_id, user_id, received_at) VALUES (?, ?, ?)")
      .bind(batchId, user.uid, now)
      .run();
  } catch (err: any) {
    const msg = String(err?.message || err || "").toLowerCase();
    if (msg.includes("unique") || msg.includes("constraint")) {
      return c.json({ success: true, deduplicated: true, recorded: 0 });
    }
    throw err;
  }

  const bannerIds = Array.from(agg.keys());
  const placeholders = bannerIds.map(() => "?").join(",");
  const { results: validRows } = await db
    .prepare(`SELECT id FROM home_banners WHERE id IN (${placeholders})`)
    .bind(...bannerIds)
    .all<{ id: string }>();
  const validSet = new Set((validRows || []).map((r) => r.id));

  const upsertStmts: D1PreparedStatement[] = [];
  for (const [bannerId, counts] of agg.entries()) {
    if (!validSet.has(bannerId)) continue;
    upsertStmts.push(
      db
        .prepare(
          `INSERT INTO banner_stats (banner_id, stat_date_ist, impressions, clicks, updated_at)
           VALUES (?, ?, ?, ?, ?)
           ON CONFLICT(banner_id, stat_date_ist) DO UPDATE SET
             impressions = banner_stats.impressions + excluded.impressions,
             clicks = banner_stats.clicks + excluded.clicks,
             updated_at = excluded.updated_at`
        )
        .bind(bannerId, statDateIst, counts.impressions, counts.clicks, now)
    );
  }

  if (upsertStmts.length > 0) {
    await db.batch(upsertStmts);
  }
  return c.json({ success: true, statDateIst, recorded: upsertStmts.length });
});

// GET /api/banners/:id/media - Public asset reader with Cloudflare Edge Cache
bannerRoutes.get("/:id/media", async (c) => {
  const id = c.req.param("id") || "";
  const db = getReadDb(c.env.DB);
  const row = await db
    .prepare("SELECT storage_path FROM home_banners WHERE id = ?")
    .bind(id)
    .first<{ storage_path?: string }>();
  const key = String(row?.storage_path || "").trim();
  if (!key) {
    return c.json({ success: false, error: "Banner media not found" }, 404);
  }
  return serveCachedStorageMedia(c, key, {
    notFoundMessage: "Banner media unavailable",
  });
});

// GET /api/banners/:id/poster - Public video poster image reader with Cloudflare Edge Cache
bannerRoutes.get("/:id/poster", async (c) => {
  const id = c.req.param("id") || "";
  const db = getReadDb(c.env.DB);
  const cols = await getBannerColumnNames(db);
  if (!cols.has("poster_storage_path")) {
    return c.json({ success: false, error: "Banner poster not found" }, 404);
  }
  const row = await db
    .prepare("SELECT poster_storage_path FROM home_banners WHERE id = ?")
    .bind(id)
    .first<{ poster_storage_path?: string }>();
  const key = String(row?.poster_storage_path || "").trim();
  if (!key) {
    return c.json({ success: false, error: "Banner poster not found" }, 404);
  }
  return serveCachedStorageMedia(c, key, {
    notFoundMessage: "Banner poster unavailable",
  });
});

interface ParsedBannerInput {
  placement: BannerPlacement;
  targetExamId: string;
  contentKind: BannerContentKind;
  sizePreset: string;
  customHeightDp: number;
  linkDisplayMode: LinkDisplayMode;
  actionType: BannerActionType;
  actionTarget: string;
  linkUrl: string;
  linkLabel: string;
  stickerDescriptor: string;
  wishTitle: string;
  wishSubtitle: string;
  wishBgColors: string;
  hideCloseButton: boolean;
  autoDismissSeconds: number;
  targetAt: number;
  timezone: string;
  countdownExpiredMode: "hide" | "show_zero" | "custom_text";
  countdownExpiredText: string;
  maxImpressionsPerDevice: number;
  frequencyWindow: FrequencyWindow;
  startsAt: number;
  endsAt: number;
  status: BannerStatus;
  active: boolean;
  fallbackMediaUrl: string;
  contentDescription: string;
  targetTier: "all" | "free" | "premium";
}

function validateAndNormalizeBannerFields(
  input: Record<string, unknown>,
  detectedMediaType: "image" | "gif" | "video" | null,
  existing?: Partial<HomeBannerRow>
): { ok: true; value: ParsedBannerInput } | { ok: false; error: string } {
  const rawPlacement = String(input.placement ?? existing?.placement ?? "home").trim().toLowerCase();
  if (!VALID_PLACEMENTS.includes(rawPlacement as BannerPlacement)) {
    return { ok: false, error: "placement must be 'home', 'popup', or 'exam'" };
  }
  const placement = rawPlacement as BannerPlacement;

  const rawTargetExamId = sanitizeShortText(input.targetExamId ?? input.target_exam_id ?? existing?.target_exam_id ?? "", 128);
  const targetExamId = placement === "exam" ? rawTargetExamId : "";
  if (targetExamId && /\s/.test(targetExamId)) {
    return { ok: false, error: "targetExamId cannot contain whitespace" };
  }

  const rawContentKind = String(input.contentKind ?? input.content_kind ?? existing?.content_kind ?? "media").trim().toLowerCase();
  if (!VALID_CONTENT_KINDS.includes(rawContentKind as BannerContentKind)) {
    return { ok: false, error: "contentKind must be 'media', 'sticker_wish', or 'countdown'" };
  }
  const contentKind = rawContentKind as BannerContentKind;

  // Status & active sync
  let status: BannerStatus;
  if (input.status !== undefined && input.status !== null && String(input.status).trim() !== "") {
    const s = String(input.status).trim().toLowerCase();
    if (!VALID_BANNER_STATUSES.includes(s as BannerStatus)) {
      return { ok: false, error: "status must be 'draft', 'active', or 'paused'" };
    }
    status = s as BannerStatus;
  } else if (input.active !== undefined && input.active !== null) {
    const activeBool = !(input.active === false || input.active === 0 || String(input.active).trim().toLowerCase() === "false" || String(input.active).trim() === "0");
    status = activeBool ? "active" : "paused";
  } else if (existing?.status && VALID_BANNER_STATUSES.includes(existing.status as BannerStatus)) {
    status = existing.status as BannerStatus;
  } else if (existing?.active !== undefined) {
    status = existing.active ? "active" : "paused";
  } else {
    status = "active";
  }
  const active = status === "active";

  // Size preset & custom dp
  const isCustomResizable = (contentKind === "media" && detectedMediaType === "gif") || contentKind === "sticker_wish";
  const defaultPreset = placement === "popup" ? "popup_standard_4_3" : "standard_28_1";
  let sizePreset = sanitizeShortText(input.sizePreset ?? input.size_preset ?? existing?.size_preset ?? "", 40);
  if (!sizePreset) {
    sizePreset = isCustomResizable && (input.customHeightDp !== undefined || input.custom_height_dp !== undefined)
      ? "custom"
      : defaultPreset;
  }
  if (sizePreset === "custom") {
    if (!isCustomResizable) {
      return { ok: false, error: "Custom free height is allowed only for GIFs and Sticker Wishes" };
    }
  } else if (placement === "popup") {
    if (!(POPUP_SIZE_PRESETS as readonly string[]).includes(sizePreset)) {
      return { ok: false, error: `Invalid popup sizePreset '${sizePreset}'` };
    }
  } else {
    if (!(HOME_EXAM_SIZE_PRESETS as readonly string[]).includes(sizePreset)) {
      return { ok: false, error: `Invalid ${placement} sizePreset '${sizePreset}'` };
    }
  }

  const rawCustomDp = input.customHeightDp ?? input.custom_height_dp ?? existing?.custom_height_dp ?? 0;
  let customHeightDp = Number(rawCustomDp);
  if (!Number.isFinite(customHeightDp) || customHeightDp < 0) customHeightDp = 0;
  customHeightDp = Math.floor(customHeightDp);
  if (contentKind === "media" && detectedMediaType === "gif") {
    if (customHeightDp > 0) {
      customHeightDp = Math.min(260, Math.max(72, customHeightDp));
    }
  } else if (contentKind === "sticker_wish") {
    if (customHeightDp > 0) {
      customHeightDp = Math.min(200, Math.max(64, customHeightDp));
    }
  } else {
    customHeightDp = 0;
  }

  // Link & Action allowlist
  const rawActionTypeProvided = input.actionType ?? input.action_type;
  const rawActionTargetProvided = input.actionTarget ?? input.action_target;
  const legacyLinkUrlProvided = input.linkUrl ?? input.link_url;
  const legacyLinkLabelProvided = input.linkLabel ?? input.link_label;

  let actionType: BannerActionType;
  let actionTarget = "";
  if (rawActionTypeProvided !== undefined && rawActionTypeProvided !== null && String(rawActionTypeProvided).trim() !== "") {
    const at = String(rawActionTypeProvided).trim().toLowerCase();
    if (!VALID_ACTION_TYPES.includes(at as BannerActionType)) {
      return { ok: false, error: "actionType must be 'none', 'url', 'exam', 'premium', or 'announcements'" };
    }
    actionType = at as BannerActionType;
  } else if (typeof legacyLinkUrlProvided === "string" && legacyLinkUrlProvided.trim()) {
    actionType = "url";
  } else if (existing?.action_type && VALID_ACTION_TYPES.includes(existing.action_type as BannerActionType)) {
    actionType = existing.action_type as BannerActionType;
  } else {
    actionType = existing?.link_url ? "url" : "none";
  }

  const candidateTarget = rawActionTargetProvided !== undefined
    ? rawActionTargetProvided
    : (actionType === "url" && legacyLinkUrlProvided !== undefined
      ? legacyLinkUrlProvided
      : (existing?.action_target ?? existing?.link_url ?? ""));

  if (actionType === "url") {
    const checkedUrl = normalizeHttpsUrl(candidateTarget);
    if (!checkedUrl) {
      return { ok: false, error: "Provide a valid https:// actionTarget URL" };
    }
    actionTarget = checkedUrl;
  } else if (actionType === "exam") {
    const examTarget = sanitizeShortText(candidateTarget, 128);
    if (!examTarget || /\s/.test(examTarget)) {
      return { ok: false, error: "Provide a valid exam ID in actionTarget" };
    }
    actionTarget = examTarget;
  } else {
    const rawStr = typeof candidateTarget === "string" ? candidateTarget.trim() : "";
    if (rawStr && /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(rawStr)) {
      return { ok: false, error: "Arbitrary URI schemes are not permitted" };
    }
    actionTarget = "";
  }

  let linkUrl = actionType === "url" ? actionTarget : "";
  if (legacyLinkUrlProvided !== undefined && actionType === "url") {
    const legacyChecked = normalizeHttpsUrl(legacyLinkUrlProvided);
    if (legacyChecked === null) {
      return { ok: false, error: "Provide a valid https:// link URL or leave it empty" };
    }
    if (legacyChecked && !rawActionTargetProvided) {
      actionTarget = legacyChecked;
      linkUrl = legacyChecked;
    }
  } else if (legacyLinkUrlProvided !== undefined && actionType === "none") {
    const legacyChecked = normalizeHttpsUrl(legacyLinkUrlProvided);
    if (legacyChecked === null) {
      return { ok: false, error: "Provide a valid https:// link URL or leave it empty" };
    }
  }

  const linkLabel = sanitizeShortText(legacyLinkLabelProvided ?? existing?.link_label ?? "", 64);
  const rawDisplayMode = input.linkDisplayMode ?? input.link_display_mode;
  let linkDisplayMode: LinkDisplayMode;
  if (rawDisplayMode !== undefined && rawDisplayMode !== null && String(rawDisplayMode).trim() !== "") {
    const dm = String(rawDisplayMode).trim().toLowerCase();
    if (!VALID_LINK_DISPLAY_MODES.includes(dm as LinkDisplayMode)) {
      return { ok: false, error: "linkDisplayMode must be 'hidden' or 'custom_name'" };
    }
    linkDisplayMode = dm as LinkDisplayMode;
  } else if (existing?.link_display_mode && VALID_LINK_DISPLAY_MODES.includes(existing.link_display_mode as LinkDisplayMode)) {
    linkDisplayMode = existing.link_display_mode as LinkDisplayMode;
  } else {
    linkDisplayMode = linkLabel ? "custom_name" : "hidden";
  }

  // Sticker wish fields
  const stickerDescriptor = sanitizeShortText(
    input.stickerDescriptor ?? input.sticker_descriptor ?? existing?.sticker_descriptor ?? "",
    512
  );
  const wishTitle = sanitizeShortText(input.wishTitle ?? input.wish_title ?? existing?.wish_title ?? "", 120);
  const wishSubtitle = sanitizeShortText(input.wishSubtitle ?? input.wish_subtitle ?? existing?.wish_subtitle ?? "", 240);
  const wishBgColors = sanitizeShortText(input.wishBgColors ?? input.wish_bg_colors ?? existing?.wish_bg_colors ?? "", 128);

  if (contentKind === "sticker_wish" && !stickerDescriptor) {
    return { ok: false, error: "stickerDescriptor is required for sticker_wish banners" };
  }

  const rawHideClose = input.hideCloseButton ?? input.hide_close_button ?? existing?.hide_close_button ?? false;
  const hideCloseButton = rawHideClose === true || rawHideClose === 1 || String(rawHideClose).trim().toLowerCase() === "true" || String(rawHideClose).trim() === "1";
  const rawAutoDismiss = Number(input.autoDismissSeconds ?? input.auto_dismiss_seconds ?? existing?.auto_dismiss_seconds ?? 0);
  const autoDismissSeconds = Number.isFinite(rawAutoDismiss) && rawAutoDismiss >= 0 ? Math.floor(rawAutoDismiss) : 0;

  if (hideCloseButton) {
    if (contentKind !== "sticker_wish") {
      return { ok: false, error: "Hide Close button is permitted only for sticker_wish banners" };
    }
    if (autoDismissSeconds < 2 || autoDismissSeconds > 10) {
      return { ok: false, error: "autoDismissSeconds must be between 2 and 10 when Hide Close button is enabled" };
    }
  } else if (autoDismissSeconds > 0 && (autoDismissSeconds < 2 || autoDismissSeconds > 60)) {
    return { ok: false, error: "autoDismissSeconds must be between 2 and 60 seconds" };
  }

  // Countdown fields
  const rawTargetAt = Number(input.targetAt ?? input.target_at ?? existing?.target_at ?? 0);
  const targetAt = Number.isFinite(rawTargetAt) && rawTargetAt > 0 ? Math.floor(rawTargetAt) : 0;
  if (contentKind === "countdown" && targetAt <= 0) {
    return { ok: false, error: "targetAt UTC timestamp is required for countdown banners" };
  }
  const timezone = sanitizeShortText(input.timezone ?? existing?.timezone ?? "Asia/Kolkata", 64) || "Asia/Kolkata";
  const rawExpiredMode = String(input.countdownExpiredMode ?? input.countdown_expired_mode ?? existing?.countdown_expired_mode ?? "hide").trim().toLowerCase();
  const countdownExpiredMode = VALID_COUNTDOWN_EXPIRED_MODES.includes(rawExpiredMode as any)
    ? (rawExpiredMode as "hide" | "show_zero" | "custom_text")
    : "hide";
  const countdownExpiredText = sanitizeShortText(
    input.countdownExpiredText ?? input.countdown_expired_text ?? existing?.countdown_expired_text ?? "",
    120
  );

  // Per-device cap & Schedule
  const rawMaxImp = Number(input.maxImpressionsPerDevice ?? input.max_impressions_per_device ?? existing?.max_impressions_per_device ?? 0);
  const maxImpressionsPerDevice = Number.isFinite(rawMaxImp) && rawMaxImp >= 0 ? Math.min(1000, Math.floor(rawMaxImp)) : 0;
  const rawFreqWindow = String(input.frequencyWindow ?? input.frequency_window ?? existing?.frequency_window ?? "lifetime").trim().toLowerCase();
  if (!VALID_FREQUENCY_WINDOWS.includes(rawFreqWindow as FrequencyWindow)) {
    return { ok: false, error: "frequencyWindow must be 'lifetime' or 'daily'" };
  }
  const frequencyWindow = rawFreqWindow as FrequencyWindow;

  const rawStartsAt = Number(input.startsAt ?? input.starts_at ?? existing?.starts_at ?? 0);
  const startsAt = Number.isFinite(rawStartsAt) && rawStartsAt > 0 ? Math.floor(rawStartsAt) : 0;
  const rawEndsAt = Number(input.endsAt ?? input.ends_at ?? existing?.ends_at ?? 0);
  const endsAt = Number.isFinite(rawEndsAt) && rawEndsAt > 0 ? Math.floor(rawEndsAt) : 0;
  if (startsAt > 0 && endsAt > 0 && endsAt <= startsAt) {
    return { ok: false, error: "endsAt must be after startsAt" };
  }

  const fallbackMediaUrlRaw = input.fallbackMediaUrl ?? input.fallback_media_url ?? existing?.fallback_media_url ?? "";
  const fallbackMediaUrl = normalizeHttpsUrl(fallbackMediaUrlRaw);
  if (fallbackMediaUrl === null) {
    return { ok: false, error: "fallbackMediaUrl must be a valid https:// URL or empty" };
  }

  const contentDescription = sanitizeShortText(
    input.contentDescription ?? input.content_description ?? existing?.content_description ?? "",
    240
  );

  const rawTier = String(input.targetTier ?? input.target_tier ?? existing?.target_tier ?? "all").trim().toLowerCase();
  const targetTier: "all" | "free" | "premium" =
    rawTier === "free" || rawTier === "premium" ? rawTier : "all";

  return {
    ok: true,
    value: {
      placement,
      targetExamId,
      contentKind,
      sizePreset,
      customHeightDp,
      linkDisplayMode,
      actionType,
      actionTarget,
      linkUrl,
      linkLabel,
      stickerDescriptor,
      wishTitle,
      wishSubtitle,
      wishBgColors,
      hideCloseButton,
      autoDismissSeconds,
      targetAt,
      timezone,
      countdownExpiredMode,
      countdownExpiredText,
      maxImpressionsPerDevice,
      frequencyWindow,
      startsAt,
      endsAt,
      status,
      active,
      fallbackMediaUrl,
      contentDescription,
      targetTier,
    },
  };
}

// POST /api/banners - Create Media, Sticker Wish, or Countdown banner (Admin)
bannerRoutes.post("/", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const contentType = (c.req.header("content-type") || "").toLowerCase();
  const db = c.env.DB;

  let rawBody: Record<string, unknown> = {};
  let mediaBytes: Uint8Array | null = null;
  let declaredMime = "";
  let posterBytes: Uint8Array | null = null;
  let declaredPosterMime = "";

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const metadataJson = formData.get("metadata");
    if (typeof metadataJson === "string" && metadataJson.trim()) {
      try {
        const parsed = JSON.parse(metadataJson);
        if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
          rawBody = { ...parsed };
        }
      } catch {
        return c.json({ success: false, error: "Invalid metadata JSON" }, 400);
      }
    }
    for (const [k, v] of formData.entries()) {
      if (typeof v === "string" && k !== "metadata") {
        rawBody[k] = v;
      }
    }
    const fileValue: unknown = formData.get("file");
    if (fileValue && typeof fileValue === "object" && "arrayBuffer" in fileValue && typeof fileValue.arrayBuffer === "function") {
      const file = fileValue as File;
      mediaBytes = new Uint8Array(await file.arrayBuffer());
      declaredMime = file.type || "";
    }
    const posterValue: unknown = formData.get("poster");
    if (posterValue && typeof posterValue === "object" && "arrayBuffer" in posterValue && typeof posterValue.arrayBuffer === "function") {
      const pFile = posterValue as File;
      posterBytes = new Uint8Array(await pFile.arrayBuffer());
      declaredPosterMime = pFile.type || "";
    }
  } else if (contentType.startsWith("image/") || contentType.startsWith("video/")) {
    declaredMime = contentType.split(";")[0];
    mediaBytes = new Uint8Array(await c.req.arrayBuffer());
    const activeHeader = (c.req.header("x-eve-banner-active") || "").trim().toLowerCase();
    if (activeHeader === "false" || activeHeader === "0") {
      rawBody.active = false;
      rawBody.status = "paused";
    }
  } else {
    const parsedBody = await c.req.json().catch(() => null);
    if (!parsedBody || typeof parsedBody !== "object" || Array.isArray(parsedBody)) {
      return c.json({ success: false, error: "Invalid JSON payload" }, 400);
    }
    rawBody = parsedBody as Record<string, unknown>;
    if (typeof rawBody.base64 === "string" && rawBody.base64.trim()) {
      const decoded = decodeBase64Payload(rawBody.base64, MAX_BANNER_VIDEO_BYTES);
      if (!decoded) {
        return c.json({ success: false, error: "Invalid or oversized base64 banner payload" }, 400);
      }
      mediaBytes = decoded;
      declaredMime = typeof rawBody.mimeType === "string" ? rawBody.mimeType : "";
    }
    if (typeof rawBody.posterBase64 === "string" && rawBody.posterBase64.trim()) {
      const decodedPoster = decodeBase64Payload(rawBody.posterBase64, MAX_POSTER_IMAGE_BYTES);
      if (!decodedPoster) {
        return c.json({ success: false, error: "Invalid or oversized base64 poster payload" }, 400);
      }
      posterBytes = decodedPoster;
      declaredPosterMime = typeof rawBody.posterMimeType === "string" ? rawBody.posterMimeType : "";
    }
  }

  const contentKindHint = String(rawBody.contentKind ?? rawBody.content_kind ?? "media").trim().toLowerCase();
  const sourceBannerId = typeof rawBody.sourceBannerId === "string" ? rawBody.sourceBannerId.trim() : "";
  let detected: DetectedBannerMedia | null = null;
  let clonedMedia: {
    imageUrl: string;
    storagePath: string;
    mediaType: "image" | "gif" | "video";
    posterUrl: string;
    posterStoragePath: string;
  } | null = null;

  if (contentKindHint === "media") {
    if ((!mediaBytes || mediaBytes.byteLength === 0) && sourceBannerId) {
      const colsPre = await getBannerColumnNames(db);
      if (colsPre.has("storage_path")) {
        const selectPoster = colsPre.has("poster_url") ? ", poster_url, poster_storage_path" : "";
        const selectMedia = colsPre.has("media_type") ? ", media_type" : "";
        const selectDel = colsPre.has("deleted_at") ? "AND deleted_at IS NULL" : "";
        const srcRow = await db
          .prepare(`SELECT image_url, storage_path${selectMedia}${selectPoster} FROM home_banners WHERE id = ? ${selectDel}`)
          .bind(sourceBannerId)
          .first<{
            image_url: string;
            storage_path: string;
            media_type?: string | null;
            poster_url?: string | null;
            poster_storage_path?: string | null;
          }>();
        if (srcRow && (srcRow.image_url || srcRow.storage_path)) {
          const inferredType: "image" | "gif" | "video" =
            srcRow.media_type === "video" || srcRow.media_type === "gif" ? srcRow.media_type : "image";
          clonedMedia = {
            imageUrl: srcRow.image_url || "",
            storagePath: srcRow.storage_path || "",
            mediaType: inferredType,
            posterUrl: srcRow.poster_url || "",
            posterStoragePath: srcRow.poster_storage_path || "",
          };
        }
      }
    }
    if (!mediaBytes || mediaBytes.byteLength === 0) {
      if (!clonedMedia) {
        return c.json({ success: false, error: "Image, GIF, or video file required for media banner" }, 400);
      }
    } else {
      detected = detectBannerMedia(mediaBytes, declaredMime);
      if (!detected) {
        return c.json({
          success: false,
          error: "Invalid media signature or MIME mismatch. Supported: JPEG, PNG, WebP, GIF (max 5MB) or MP4, WebM video (max 20MB)",
        }, 400);
      }
      const maxBytes = detected.mediaType === "video"
        ? MAX_BANNER_VIDEO_BYTES
        : (detected.mediaType === "gif" ? MAX_BANNER_GIF_BYTES : MAX_BANNER_IMAGE_BYTES);
      if (mediaBytes.byteLength > maxBytes) {
        return c.json({
          success: false,
          error: detected.mediaType === "video"
            ? "Banner video exceeds 20MB limit"
            : (detected.mediaType === "gif" ? "Banner GIF exceeds 5MB limit" : "Banner image exceeds 5MB limit"),
        }, 400);
      }
    }
  }

  let detectedPoster: DetectedBannerMedia | null = null;
  if (posterBytes && posterBytes.byteLength > 0) {
    detectedPoster = detectBannerMedia(posterBytes, declaredPosterMime);
    if (!detectedPoster || detectedPoster.mediaType !== "image") {
      return c.json({ success: false, error: "Poster must be a valid JPEG, PNG, or WebP image" }, 400);
    }
    if (posterBytes.byteLength > MAX_POSTER_IMAGE_BYTES) {
      return c.json({ success: false, error: "Poster image exceeds 5MB limit" }, 400);
    }
  }

  const resolvedMediaType: "image" | "gif" | "video" | null = detected
    ? detected.mediaType
    : (clonedMedia ? clonedMedia.mediaType : null);
  const validated = validateAndNormalizeBannerFields(rawBody, resolvedMediaType);
  if (!validated.ok) {
    return c.json({ success: false, error: validated.error }, 400);
  }
  const fields = validated.value;

  const id = crypto.randomUUID();
  const storage = new AssetStorage(c.env);
  const uploadedPaths: string[] = [];
  const now = Date.now();

  let persistedStoragePath = clonedMedia ? clonedMedia.storagePath : "";
  let imageUrl = "";
  if (mediaBytes && detected) {
    const storagePath = `banners/${id}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storagePath, mediaBytes, detected.mime);
    persistedStoragePath = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    uploadedPaths.push(persistedStoragePath);
    imageUrl = `/api/banners/${encodeURIComponent(id)}/media?v=${now}`;
  } else if (clonedMedia) {
    imageUrl = persistedStoragePath
      ? `/api/banners/${encodeURIComponent(id)}/media?v=${now}`
      : clonedMedia.imageUrl;
  }

  let posterStoragePath = clonedMedia ? clonedMedia.posterStoragePath : "";
  let posterUrl = normalizeHttpsUrl(rawBody.posterUrl ?? rawBody.poster_url) || "";
  if (!posterUrl && clonedMedia && clonedMedia.posterUrl) {
    posterUrl = posterStoragePath
      ? `/api/banners/${encodeURIComponent(id)}/poster?v=${now}`
      : clonedMedia.posterUrl;
  }
  if (posterBytes && detectedPoster) {
    const pPath = `banners/${id}_poster.${detectedPoster.ext}`;
    try {
      const storedPoster = await storage.uploadFile(pPath, posterBytes, detectedPoster.mime);
      posterStoragePath = storedPoster.startsWith("tg:") ? storedPoster : pPath;
      uploadedPaths.push(posterStoragePath);
      posterUrl = `/api/banners/${encodeURIComponent(id)}/poster?v=${now}`;
    } catch (err) {
      if (uploadedPaths.length) {
        try { await storage.deleteFiles(uploadedPaths); } catch {}
      }
      throw err;
    }
  }

  const cols = await getBannerColumnNames(db);
  const hasMediaType = cols.has("media_type");
  const hasPack3 = cols.has("placement") && cols.has("content_kind") && cols.has("deleted_at") && hasMediaType;

  const orderWhere = cols.has("deleted_at") ? "WHERE deleted_at IS NULL" : "";
  const maxOrderRow = await db
    .prepare(`SELECT MAX(order_index) as max_order FROM home_banners ${orderWhere}`)
    .first<{ max_order: number | null }>();
  const nextOrder = (maxOrderRow?.max_order ?? -1) + 1;
  const activeLit = fields.active ? 1 : 0;

  let insertStmt: D1PreparedStatement;
  if (hasPack3) {
    insertStmt = db
      .prepare(
        `INSERT INTO home_banners (
          id, image_url, storage_path, order_index, uploaded_at, uploaded_by, active,
          link_url, link_label, media_type,
          placement, target_exam_id, content_kind, size_preset, custom_height_dp,
          link_display_mode, action_type, action_target,
          sticker_descriptor, wish_title, wish_subtitle, wish_bg_colors,
          hide_close_button, auto_dismiss_seconds,
          target_at, timezone, countdown_expired_mode, countdown_expired_text,
          max_impressions_per_device, frequency_window, cap_version,
          starts_at, ends_at, status,
          poster_url, poster_storage_path, fallback_media_url, content_description,
          deleted_at, updated_at, target_tier
        ) VALUES (
          ?, ?, ?, ?, ?, ?, ${activeLit},
          ?, ?, ?,
          ?, ?, ?, ?, ?,
          ?, ?, ?,
          ?, ?, ?, ?,
          ?, ?,
          ?, ?, ?, ?,
          ?, ?, 1,
          ?, ?, ?,
          ?, ?, ?, ?,
          NULL, ?, ?
        )`
      )
      .bind(
        id,
        imageUrl,
        persistedStoragePath,
        nextOrder,
        now,
        user.email,
        fields.linkUrl,
        fields.linkLabel,
        resolvedMediaType || "",
        fields.placement,
        fields.targetExamId,
        fields.contentKind,
        fields.sizePreset,
        fields.customHeightDp,
        fields.linkDisplayMode,
        fields.actionType,
        fields.actionTarget,
        fields.stickerDescriptor,
        fields.wishTitle,
        fields.wishSubtitle,
        fields.wishBgColors,
        fields.hideCloseButton ? 1 : 0,
        fields.autoDismissSeconds,
        fields.targetAt,
        fields.timezone,
        fields.countdownExpiredMode,
        fields.countdownExpiredText,
        fields.maxImpressionsPerDevice,
        fields.frequencyWindow,
        fields.startsAt,
        fields.endsAt,
        fields.status,
        posterUrl,
        posterStoragePath,
        fields.fallbackMediaUrl,
        fields.contentDescription,
        now,
        fields.targetTier
      );
  } else if (hasMediaType) {
    insertStmt = db
      .prepare(
        `INSERT INTO home_banners (
          id, image_url, storage_path, order_index, uploaded_at, uploaded_by, active, link_url, link_label, media_type
        ) VALUES (?, ?, ?, ?, ?, ?, ${activeLit}, ?, ?, ?)`
      )
      .bind(
        id,
        imageUrl,
        persistedStoragePath,
        nextOrder,
        now,
        user.email,
        fields.linkUrl,
        fields.linkLabel,
        resolvedMediaType || "image"
      );
  } else {
    insertStmt = db
      .prepare(
        `INSERT INTO home_banners (
          id, image_url, storage_path, order_index, uploaded_at, uploaded_by, active, link_url, link_label
        ) VALUES (?, ?, ?, ?, ?, ?, ${activeLit}, ?, ?)`
      )
      .bind(id, imageUrl, persistedStoragePath, nextOrder, now, user.email, fields.linkUrl, fields.linkLabel);
  }

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_ADDED",
    description: `Added ${fields.placement} ${fields.contentKind}${resolvedMediaType ? ` (${resolvedMediaType})` : ""} banner '${id}'`,
    targetType: "banner",
    targetId: id,
    metadata: {
      order: nextOrder,
      placement: fields.placement,
      contentKind: fields.contentKind,
      mediaType: resolvedMediaType,
      status: fields.status,
      actionType: fields.actionType,
      sizePreset: fields.sizePreset,
    },
  });

  try {
    await db.batch([insertStmt, auditStmt]);
  } catch (err) {
    if (uploadedPaths.length) {
      try { await storage.deleteFiles(uploadedPaths); } catch {}
    }
    throw err;
  }
  await purgeEdgeCache(c, ["/api/banners"]);

  const createdRow = await db.prepare("SELECT * FROM home_banners WHERE id = ?").bind(id).first<HomeBannerRow>();
  return c.json(
    {
      success: true,
      data: createdRow
        ? mapBannerRow(createdRow, EMPTY_STATS)
        : mapBannerRow({
            id,
            image_url: imageUrl,
            storage_path: persistedStoragePath,
            order_index: nextOrder,
            uploaded_at: now,
            uploaded_by: user.email,
            active: activeLit,
            link_url: fields.linkUrl,
            link_label: fields.linkLabel,
            media_type: resolvedMediaType,
            placement: fields.placement,
            target_exam_id: fields.targetExamId,
            content_kind: fields.contentKind,
            size_preset: fields.sizePreset,
            custom_height_dp: fields.customHeightDp,
            link_display_mode: fields.linkDisplayMode,
            action_type: fields.actionType,
            action_target: fields.actionTarget,
            sticker_descriptor: fields.stickerDescriptor,
            wish_title: fields.wishTitle,
            wish_subtitle: fields.wishSubtitle,
            wish_bg_colors: fields.wishBgColors,
            hide_close_button: fields.hideCloseButton ? 1 : 0,
            auto_dismiss_seconds: fields.autoDismissSeconds,
            target_at: fields.targetAt,
            timezone: fields.timezone,
            countdown_expired_mode: fields.countdownExpiredMode,
            countdown_expired_text: fields.countdownExpiredText,
            max_impressions_per_device: fields.maxImpressionsPerDevice,
            frequency_window: fields.frequencyWindow,
            cap_version: 1,
            starts_at: fields.startsAt,
            ends_at: fields.endsAt,
            status: fields.status,
            poster_url: posterUrl,
            poster_storage_path: posterStoragePath,
            fallback_media_url: fields.fallbackMediaUrl,
            content_description: fields.contentDescription,
            deleted_at: null,
            updated_at: now,
            target_tier: fields.targetTier,
          }, EMPTY_STATS),
    },
    201
  );
});

// PUT /api/banners/reorder - Atomic placement-scoped drag reorder (Admin)
bannerRoutes.put("/reorder", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  const rawIds = body && !Array.isArray(body) ? body.orderedIds : null;
  if (
    !Array.isArray(rawIds) ||
    rawIds.length < 1 ||
    rawIds.length > 100 ||
    rawIds.some((id) => typeof id !== "string" || !id.trim() || id.length > 128) ||
    new Set(rawIds.map((id) => String(id).trim())).size !== rawIds.length
  ) {
    return c.json({ success: false, error: "Provide 1 to 100 unique banner IDs in orderedIds" }, 400);
  }
  const orderedIds = rawIds.map((id) => String(id).trim());
  const requestedPlacement = body && typeof body.placement === "string" ? body.placement.trim().toLowerCase() : "";
  const requestedExamId = body && typeof body.targetExamId === "string" ? body.targetExamId.trim() : "";

  const db = c.env.DB;
  const cols = await getBannerColumnNames(db);
  const whereSql = cols.has("deleted_at") ? "WHERE deleted_at IS NULL" : "";
  const { results: existing } = await db
    .prepare(`SELECT id${cols.has("placement") ? ", placement" : ""}${cols.has("target_exam_id") ? ", target_exam_id" : ""} FROM home_banners ${whereSql}`)
    .all<{ id: string; placement?: string; target_exam_id?: string }>();

  const existingById = new Map((existing || []).map((r) => [r.id, r]));
  if (orderedIds.some((id) => !existingById.has(id))) {
    return c.json({ success: false, error: "One or more banners do not exist" }, 404);
  }

  if (cols.has("placement")) {
    const placements = new Set(orderedIds.map((id) => String(existingById.get(id)?.placement || "home")));
    if (placements.size > 1) {
      return c.json({ success: false, error: "Reorder must be scoped to a single placement" }, 400);
    }
    const onlyPlacement = Array.from(placements)[0];
    if (requestedPlacement && requestedPlacement !== onlyPlacement) {
      return c.json({ success: false, error: "orderedIds placement mismatch" }, 400);
    }
    if (onlyPlacement === "exam" && requestedExamId) {
      const mismatch = orderedIds.some((id) => {
        const tex = String(existingById.get(id)?.target_exam_id || "");
        return tex && tex !== requestedExamId;
      });
      if (mismatch) {
        return c.json({ success: false, error: "orderedIds targetExamId mismatch" }, 400);
      }
    }
  }

  const now = Date.now();
  const updateStmts = orderedIds.map((bannerId, index) =>
    cols.has("updated_at")
      ? db.prepare("UPDATE home_banners SET order_index = ?, updated_at = ? WHERE id = ?").bind(index, now, bannerId)
      : db.prepare("UPDATE home_banners SET order_index = ? WHERE id = ?").bind(index, bannerId)
  );
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNERS_REORDERED",
    description: `Reordered ${orderedIds.length} banner(s)${requestedPlacement ? ` (${requestedPlacement})` : ""}`,
    targetType: "banner",
    targetId: requestedPlacement || "batch",
    metadata: { count: orderedIds.length, placement: requestedPlacement || "all", orderedIds },
  });

  await db.batch([...updateStmts, auditStmt]);
  await purgeEdgeCache(c, ["/api/banners"]);
  return c.json({ success: true, data: { orderedIds } });
});

// PUT /api/banners/:id - Full edit of any banner field without forcing media re-upload or bumping cap_version
bannerRoutes.put("/:id", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;

  const existing = await db.prepare("SELECT * FROM home_banners WHERE id = ?").bind(id).first<HomeBannerRow>();
  if (!existing || existing.deleted_at) {
    return c.json({ success: false, error: "Banner not found" }, 404);
  }

  const contentType = (c.req.header("content-type") || "").toLowerCase();
  let rawBody: Record<string, unknown> = {};
  let mediaBytes: Uint8Array | null = null;
  let declaredMime = "";
  let posterBytes: Uint8Array | null = null;
  let declaredPosterMime = "";

  if (contentType.includes("multipart/form-data")) {
    const formData = await c.req.formData();
    const metadataJson = formData.get("metadata");
    if (typeof metadataJson === "string" && metadataJson.trim()) {
      try {
        const parsed = JSON.parse(metadataJson);
        if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) rawBody = { ...parsed };
      } catch {
        return c.json({ success: false, error: "Invalid metadata JSON" }, 400);
      }
    }
    for (const [k, v] of formData.entries()) {
      if (typeof v === "string" && k !== "metadata") rawBody[k] = v;
    }
    const fileValue: unknown = formData.get("file");
    if (fileValue && typeof fileValue === "object" && "arrayBuffer" in fileValue && typeof fileValue.arrayBuffer === "function") {
      const file = fileValue as File;
      mediaBytes = new Uint8Array(await file.arrayBuffer());
      declaredMime = file.type || "";
    }
    const posterValue: unknown = formData.get("poster");
    if (posterValue && typeof posterValue === "object" && "arrayBuffer" in posterValue && typeof posterValue.arrayBuffer === "function") {
      const pFile = posterValue as File;
      posterBytes = new Uint8Array(await pFile.arrayBuffer());
      declaredPosterMime = pFile.type || "";
    }
  } else {
    const parsedBody = await c.req.json().catch(() => null);
    if (!parsedBody || typeof parsedBody !== "object" || Array.isArray(parsedBody)) {
      return c.json({ success: false, error: "Invalid JSON payload" }, 400);
    }
    rawBody = parsedBody as Record<string, unknown>;
    if (typeof rawBody.base64 === "string" && rawBody.base64.trim()) {
      const decoded = decodeBase64Payload(rawBody.base64, MAX_BANNER_VIDEO_BYTES);
      if (!decoded) return c.json({ success: false, error: "Invalid or oversized base64 banner payload" }, 400);
      mediaBytes = decoded;
      declaredMime = typeof rawBody.mimeType === "string" ? rawBody.mimeType : "";
    }
    if (typeof rawBody.posterBase64 === "string" && rawBody.posterBase64.trim()) {
      const decodedPoster = decodeBase64Payload(rawBody.posterBase64, MAX_POSTER_IMAGE_BYTES);
      if (!decodedPoster) return c.json({ success: false, error: "Invalid or oversized base64 poster payload" }, 400);
      posterBytes = decodedPoster;
      declaredPosterMime = typeof rawBody.posterMimeType === "string" ? rawBody.posterMimeType : "";
    }
  }

  let detected: DetectedBannerMedia | null = null;
  if (mediaBytes && mediaBytes.byteLength > 0) {
    detected = detectBannerMedia(mediaBytes, declaredMime);
    if (!detected) {
      return c.json({ success: false, error: "Invalid media signature or MIME mismatch" }, 400);
    }
    const maxBytes = detected.mediaType === "video"
      ? MAX_BANNER_VIDEO_BYTES
      : (detected.mediaType === "gif" ? MAX_BANNER_GIF_BYTES : MAX_BANNER_IMAGE_BYTES);
    if (mediaBytes.byteLength > maxBytes) {
      return c.json({ success: false, error: "Banner file exceeds size limit" }, 400);
    }
  }

  let detectedPoster: DetectedBannerMedia | null = null;
  if (posterBytes && posterBytes.byteLength > 0) {
    detectedPoster = detectBannerMedia(posterBytes, declaredPosterMime);
    if (!detectedPoster || detectedPoster.mediaType !== "image") {
      return c.json({ success: false, error: "Poster must be a valid JPEG, PNG, or WebP image" }, 400);
    }
    if (posterBytes.byteLength > MAX_POSTER_IMAGE_BYTES) {
      return c.json({ success: false, error: "Poster image exceeds 5MB limit" }, 400);
    }
  }

  const effectiveMediaType = detected ? detected.mediaType : inferBannerMediaType(existing);
  const validated = validateAndNormalizeBannerFields(rawBody, effectiveMediaType, existing);
  if (!validated.ok) {
    return c.json({ success: false, error: validated.error }, 400);
  }
  const fields = validated.value;

  if (fields.contentKind === "media" && !mediaBytes && !existing.image_url) {
    return c.json({ success: false, error: "Media file required when switching to media banner" }, 400);
  }

  const now = Date.now();
  const storage = new AssetStorage(c.env);
  const uploadedPaths: string[] = [];
  let nextImageUrl = existing.image_url || "";
  let nextStoragePath = existing.storage_path || "";
  let nextMediaType: string | null = fields.contentKind === "media" ? effectiveMediaType : null;
  let nextPosterUrl = existing.poster_url || "";
  let nextPosterStoragePath = existing.poster_storage_path || "";

  if (mediaBytes && detected) {
    const storagePath = `banners/${id}.${detected.ext}`;
    const storedLocation = await storage.uploadFile(storagePath, mediaBytes, detected.mime);
    nextStoragePath = storedLocation.startsWith("tg:") ? storedLocation : storagePath;
    uploadedPaths.push(nextStoragePath);
    nextImageUrl = `/api/banners/${encodeURIComponent(id)}/media?v=${now}`;
    nextMediaType = detected.mediaType;
  }

  if (posterBytes && detectedPoster) {
    const pPath = `banners/${id}_poster.${detectedPoster.ext}`;
    try {
      const storedPoster = await storage.uploadFile(pPath, posterBytes, detectedPoster.mime);
      nextPosterStoragePath = storedPoster.startsWith("tg:") ? storedPoster : pPath;
      uploadedPaths.push(nextPosterStoragePath);
      nextPosterUrl = `/api/banners/${encodeURIComponent(id)}/poster?v=${now}`;
    } catch (err) {
      if (uploadedPaths.length) {
        try { await storage.deleteFiles(uploadedPaths); } catch {}
      }
      throw err;
    }
  }

  const activeLit = fields.active ? 1 : 0;
  // Explicitly preserve cap_version (editing metadata/content MUST NOT increment cap_version).
  const updateStmt = db
    .prepare(
      `UPDATE home_banners SET
        image_url = ?, storage_path = ?, media_type = ?, active = ?, status = ?,
        link_url = ?, link_label = ?,
        placement = ?, target_exam_id = ?, content_kind = ?, size_preset = ?, custom_height_dp = ?,
        link_display_mode = ?, action_type = ?, action_target = ?,
        sticker_descriptor = ?, wish_title = ?, wish_subtitle = ?, wish_bg_colors = ?,
        hide_close_button = ?, auto_dismiss_seconds = ?,
        target_at = ?, timezone = ?, countdown_expired_mode = ?, countdown_expired_text = ?,
        max_impressions_per_device = ?, frequency_window = ?,
        starts_at = ?, ends_at = ?,
        poster_url = ?, poster_storage_path = ?, fallback_media_url = ?, content_description = ?,
        updated_at = ?, target_tier = ?
      WHERE id = ?`
    )
    .bind(
      nextImageUrl,
      nextStoragePath,
      nextMediaType || "",
      activeLit,
      fields.status,
      fields.linkUrl,
      fields.linkLabel,
      fields.placement,
      fields.targetExamId,
      fields.contentKind,
      fields.sizePreset,
      fields.customHeightDp,
      fields.linkDisplayMode,
      fields.actionType,
      fields.actionTarget,
      fields.stickerDescriptor,
      fields.wishTitle,
      fields.wishSubtitle,
      fields.wishBgColors,
      fields.hideCloseButton ? 1 : 0,
      fields.autoDismissSeconds,
      fields.targetAt,
      fields.timezone,
      fields.countdownExpiredMode,
      fields.countdownExpiredText,
      fields.maxImpressionsPerDevice,
      fields.frequencyWindow,
      fields.startsAt,
      fields.endsAt,
      nextPosterUrl,
      nextPosterStoragePath,
      fields.fallbackMediaUrl,
      fields.contentDescription,
      now,
      fields.targetTier,
      id
    );

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_UPDATED",
    description: `Updated banner '${id}' (${fields.placement}/${fields.contentKind})`,
    targetType: "banner",
    targetId: id,
    metadata: {
      before: {
        placement: existing.placement || "home",
        status: existing.status || (existing.active ? "active" : "paused"),
        sizePreset: existing.size_preset || "standard_28_1",
        actionType: existing.action_type || "none",
      },
      after: {
        placement: fields.placement,
        status: fields.status,
        sizePreset: fields.sizePreset,
        actionType: fields.actionType,
      },
    },
  });

  try {
    await db.batch([updateStmt, auditStmt]);
  } catch (err) {
    if (uploadedPaths.length) {
      try { await storage.deleteFiles(uploadedPaths); } catch {}
    }
    throw err;
  }

  const oldPathsToCheck: string[] = [];
  if (mediaBytes && existing.storage_path && existing.storage_path !== nextStoragePath) {
    oldPathsToCheck.push(existing.storage_path);
  }
  if (posterBytes && existing.poster_storage_path && existing.poster_storage_path !== nextPosterStoragePath) {
    oldPathsToCheck.push(existing.poster_storage_path);
  }
  for (const oldPath of oldPathsToCheck) {
    await deleteMediaIfUnreferenced(c.env, db, oldPath, c.res.headers.get("X-Request-ID"));
  }

  await purgeEdgeCache(c, ["/api/banners"]);
  const updatedRow = await db.prepare("SELECT * FROM home_banners WHERE id = ?").bind(id).first<HomeBannerRow>();
  return c.json({ success: true, data: updatedRow ? mapBannerRow(updatedRow) : null });
});

// POST /api/banners/:id/reset-cap - Explicit admin action to bump cap_version
bannerRoutes.post("/:id/reset-cap", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;
  const current = await db
    .prepare("SELECT id, cap_version, deleted_at FROM home_banners WHERE id = ?")
    .bind(id)
    .first<{ id: string; cap_version?: number; deleted_at?: number | null }>();
  if (!current || current.deleted_at) {
    return c.json({ success: false, error: "Banner not found" }, 404);
  }
  const prevCap = Math.max(1, Number(current.cap_version || 1));
  const nextCap = prevCap + 1;
  const now = Date.now();

  const updStmt = db
    .prepare("UPDATE home_banners SET cap_version = ?, updated_at = ? WHERE id = ?")
    .bind(nextCap, now, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_CAP_RESET",
    description: `Reset frequency cap for banner '${id}' (v${prevCap} -> v${nextCap})`,
    targetType: "banner",
    targetId: id,
    metadata: { beforeCapVersion: prevCap, afterCapVersion: nextCap },
  });
  await db.batch([updStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/banners"]);
  return c.json({ success: true, data: { id, capVersion: nextCap } });
});

// PUT /api/banners/:id/link - Backward-compatible link & label updater
bannerRoutes.put("/:id/link", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => ({})) as Record<string, unknown>;
  const link = normalizeBannerLink(body.linkUrl, body.linkLabel);
  if (!link) {
    return c.json({ success: false, error: "Provide a valid https:// link URL or leave it empty" }, 400);
  }

  const db = c.env.DB;
  const current = await db.prepare("SELECT id, deleted_at FROM home_banners WHERE id = ?").bind(id).first<{ id: string; deleted_at?: number | null }>();
  if (!current || current.deleted_at) return c.json({ success: false, error: "Banner not found" }, 404);

  const cols = await getBannerColumnNames(db);
  const actionType = link.url ? "url" : "none";
  const displayMode = link.label ? "custom_name" : "hidden";
  const updateStmt = cols.has("action_type")
    ? db
        .prepare(
          "UPDATE home_banners SET link_url = ?, link_label = ?, action_type = ?, action_target = ?, link_display_mode = ?, updated_at = ? WHERE id = ?"
        )
        .bind(link.url, link.label, actionType, link.url, displayMode, Date.now(), id)
    : db.prepare("UPDATE home_banners SET link_url = ?, link_label = ? WHERE id = ?").bind(link.url, link.label, id);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_LINK_UPDATED",
    description: `Updated banner link for '${id}'`,
    targetType: "banner",
    targetId: id,
    metadata: { linkUrl: link.url, linkLabel: link.label },
  });
  await db.batch([updateStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/banners"]);

  return c.json({ success: true, data: { linkUrl: link.url, linkLabel: link.label } });
});

// PUT /api/banners/:id/status - Toggle banner active/paused/draft status (Admin)
bannerRoutes.put("/:id/status", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => null) as Record<string, unknown> | null;
  if (!body) {
    return c.json({ success: false, error: "JSON body required" }, 400);
  }

  let nextStatus: BannerStatus;
  if (typeof body.status === "string" && VALID_BANNER_STATUSES.includes(body.status.trim().toLowerCase() as BannerStatus)) {
    nextStatus = body.status.trim().toLowerCase() as BannerStatus;
  } else if (typeof body.active === "boolean") {
    nextStatus = body.active ? "active" : "paused";
  } else {
    return c.json({ success: false, error: "active boolean or valid status is required" }, 400);
  }
  const active = nextStatus === "active" ? 1 : 0;
  const db = c.env.DB;
  const cols = await getBannerColumnNames(db);
  const now = Date.now();

  const updateStmt = cols.has("status")
    ? db.prepare("UPDATE home_banners SET active = ?, status = ?, updated_at = ? WHERE id = ? AND deleted_at IS NULL").bind(active, nextStatus, now, id)
    : db.prepare("UPDATE home_banners SET active = ? WHERE id = ?").bind(active, id);

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_STATUS_UPDATED",
    description: `Set banner '${id}' status to ${nextStatus}`,
    targetType: "banner",
    targetId: id,
    metadata: { active: Boolean(active), status: nextStatus },
    condition: { sql: "changes() = 1", bindings: [] },
  });
  const results = await db.batch([updateStmt, auditStmt]);
  if (results[0]?.meta?.changes !== 1) {
    return c.json({ success: false, error: "Banner not found" }, 404);
  }
  await purgeEdgeCache(c, ["/api/banners"]);
  return c.json({ success: true, data: { id, active: Boolean(active), status: nextStatus } });
});

async function deleteMediaIfUnreferenced(
  env: Env,
  db: D1Database,
  storagePath: string,
  requestId: string | null | undefined
): Promise<boolean> {
  const clean = String(storagePath || "").trim();
  if (!clean) return true;
  const cols = await getBannerColumnNames(db);
  const refRow = cols.has("poster_storage_path")
    ? await db
        .prepare("SELECT 1 AS ok FROM home_banners WHERE storage_path = ? OR poster_storage_path = ? LIMIT 1")
        .bind(clean, clean)
        .first<{ ok: number }>()
    : await db
        .prepare("SELECT 1 AS ok FROM home_banners WHERE storage_path = ? LIMIT 1")
        .bind(clean)
        .first<{ ok: number }>();
  if (refRow?.ok === 1) {
    return true;
  }
  return cleanupMedia(env, clean, requestId);
}

// DELETE /api/banners/:id - Soft delete by default; ?permanent=1 hard deletes + cleans unreferenced media
bannerRoutes.delete("/:id", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const permanent = String(c.req.query("permanent") || "") === "1";
  const db = c.env.DB;
  const cols = await getBannerColumnNames(db);

  const banner = await db
    .prepare("SELECT * FROM home_banners WHERE id = ?")
    .bind(id)
    .first<HomeBannerRow>();

  if (!banner) return c.json({ success: false, error: "Banner not found" }, 404);

  if (!permanent && cols.has("deleted_at")) {
    if (banner.deleted_at) {
      return c.json({ success: true, data: { id, deletedAt: banner.deleted_at } });
    }
    const now = Date.now();
    const softStmt = db
      .prepare("UPDATE home_banners SET deleted_at = ?, active = 0, updated_at = ? WHERE id = ?")
      .bind(now, now, id);
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "BANNER_SOFT_DELETED",
      description: `Soft-deleted banner '${id}'`,
      targetType: "banner",
      targetId: id,
      metadata: { deletedAt: now, previousStatus: banner.status || (banner.active ? "active" : "paused") },
    });
    await db.batch([softStmt, auditStmt]);
    await purgeEdgeCache(c, ["/api/banners"]);
    return c.json({ success: true, data: { id, deletedAt: now, softDeleted: true } });
  }

  const deleteStmt = db.prepare("DELETE FROM home_banners WHERE id = ?").bind(id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_DELETED",
    description: `Permanently deleted banner '${id}'`,
    targetType: "banner",
    targetId: id,
  });
  await db.batch([deleteStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/banners"]);

  const storagePath = String(banner.storage_path || "").trim();
  const posterStoragePath = String(banner.poster_storage_path || "").trim();
  let cleanupOk = true;
  if (storagePath) {
    cleanupOk = (await deleteMediaIfUnreferenced(c.env, db, storagePath, c.res.headers.get("X-Request-ID"))) && cleanupOk;
  }
  if (posterStoragePath && posterStoragePath !== storagePath) {
    cleanupOk = (await deleteMediaIfUnreferenced(c.env, db, posterStoragePath, c.res.headers.get("X-Request-ID"))) && cleanupOk;
  }
  if (!cleanupOk) {
    return c.json({ success: true, message: "Banner removed. Media cleanup was not completed; check System Monitor." });
  }
  return c.json({ success: true });
});

// POST /api/banners/:id/restore - Undo soft delete
bannerRoutes.post("/:id/restore", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const db = c.env.DB;

  const banner = await db.prepare("SELECT * FROM home_banners WHERE id = ?").bind(id).first<HomeBannerRow>();
  if (!banner) {
    return c.json({ success: false, error: "Banner not found" }, 404);
  }

  const body = await c.req.json().catch(() => ({})) as Record<string, unknown>;
  const targetStatus: BannerStatus =
    typeof body.status === "string" && VALID_BANNER_STATUSES.includes(body.status.trim().toLowerCase() as BannerStatus)
      ? (body.status.trim().toLowerCase() as BannerStatus)
      : (banner.status && VALID_BANNER_STATUSES.includes(banner.status as BannerStatus)
        ? (banner.status as BannerStatus)
        : "active");
  const activeLit = targetStatus === "active" ? 1 : 0;
  const now = Date.now();

  const restoreStmt = db
    .prepare("UPDATE home_banners SET deleted_at = NULL, status = ?, active = ?, updated_at = ? WHERE id = ?")
    .bind(targetStatus, activeLit, now, id);
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_RESTORED",
    description: `Restored soft-deleted banner '${id}' as ${targetStatus}`,
    targetType: "banner",
    targetId: id,
    metadata: { status: targetStatus },
  });
  await db.batch([restoreStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/banners"]);

  const restored = await db.prepare("SELECT * FROM home_banners WHERE id = ?").bind(id).first<HomeBannerRow>();
  return c.json({ success: true, data: restored ? mapBannerRow(restored) : null });
});

// PUT /api/banners/:id/reorder - Legacy adjacent reorder (scoped to same placement)
bannerRoutes.put("/:id/reorder", requirePermission("manage_content"), async (c) => {
  const user = c.get("user");
  const id = c.req.param("id") || "";
  const body = await c.req.json().catch(() => ({}));
  const moveUp = Boolean(body.moveUp);
  const db = c.env.DB;
  const cols = await getBannerColumnNames(db);
  const whereSql = cols.has("deleted_at") ? "WHERE deleted_at IS NULL" : "";

  const { results: allBanners } = await db
    .prepare(`SELECT id, order_index${cols.has("placement") ? ", placement" : ""} FROM home_banners ${whereSql} ORDER BY order_index ASC`)
    .all<{ id: string; order_index: number; placement?: string }>();

  const self = (allBanners || []).find((b) => b.id === id);
  if (!self) {
    return c.json({ success: false, error: "Banner not found" }, 404);
  }
  const banners = cols.has("placement")
    ? (allBanners || []).filter((b) => (b.placement || "home") === (self.placement || "home"))
    : (allBanners || []);

  if (banners.length < 2) {
    return c.json({ success: true });
  }

  const index = banners.findIndex((b) => b.id === id);
  const targetIndex = moveUp ? index - 1 : index + 1;
  if (targetIndex < 0 || targetIndex >= banners.length) {
    return c.json({ success: true });
  }

  const current = banners[index];
  const target = banners[targetIndex];

  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "BANNER_REORDERED",
    description: `Reordered banner '${id}' (${moveUp ? "up" : "down"})`,
    targetType: "banner",
    targetId: id,
    metadata: { fromOrder: current.order_index, toOrder: target.order_index },
  });

  await db.batch([
    db.prepare("UPDATE home_banners SET order_index = ? WHERE id = ?").bind(target.order_index, current.id),
    db.prepare("UPDATE home_banners SET order_index = ? WHERE id = ?").bind(current.order_index, target.id),
    auditStmt,
  ]);
  await purgeEdgeCache(c, ["/api/banners"]);

  return c.json({ success: true });
});
