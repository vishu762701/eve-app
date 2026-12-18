// ============================================================================
// Shared App Config, Maintenance State & Validation Helpers
// ============================================================================

export const DEFAULT_MAINTENANCE_MESSAGE =
  "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";
export const MAX_MAINTENANCE_MESSAGE_CHARS = 200;
export const DEFAULT_ANNOUNCEMENT_CHANNEL_NAME = "Announcements";

export const VALID_AI_PROVIDERS = ["gemini"] as const;
export const GEMINI_MODEL_PRESETS = [
  "gemini-3.8-flash",
  "gemini-3.6-flash",
  "gemini-3.5-flash-lite",
  "gemini-3.1-flash-lite",
] as const;
export const DEFAULT_GEMINI_MODEL = "gemini-3.8-flash";
export const VALID_AI_THINKING_LEVELS = ["minimal", "low", "medium", "high"] as const;
export const DEFAULT_AI_THINKING_LEVEL = "medium" as const;
export const VALID_MAINTENANCE_TIMER_STYLES = [
  "minimal_bold",
  "digital_units",
  "split_columns",
  "compact_inline",
  "soft_pill",
] as const;
export type AiProviderName = (typeof VALID_AI_PROVIDERS)[number];
export type AiThinkingLevel = (typeof VALID_AI_THINKING_LEVELS)[number];
export type MaintenanceBannerType = "info" | "warning";
export type MaintenanceTimerStyle = (typeof VALID_MAINTENANCE_TIMER_STYLES)[number];

export const DEFAULT_AI_TIMEOUT_MS = 45_000;
export const MIN_AI_TIMEOUT_MS = 5_000;
export const MAX_AI_TIMEOUT_MS = 90_000;

export function isMinimalThinkingUnsupportedModel(model: string | null | undefined): boolean {
  const clean = typeof model === "string" ? model.trim().toLowerCase() : "";
  return /^(?:gemini-3\.[78]-flash(?:$|-)|gemini-4(?:$|[.-]))/.test(clean);
}

export function normalizeAiProvider(_raw: unknown): AiProviderName {
  return "gemini";
}

export function normalizeAiModel(raw: unknown): string {
  if (typeof raw !== "string") return "";
  const trimmed = raw.trim().slice(0, 160);
  if (!trimmed || trimmed.includes("/") || /\s/.test(trimmed)) {
    return "";
  }
  if (!/^gemini-[a-zA-Z0-9._-]+$/.test(trimmed)) {
    return "";
  }
  if (/gemini-2\.[05]/i.test(trimmed)) {
    return "";
  }
  return trimmed;
}

export function normalizeAiThinkingLevel(raw: unknown): AiThinkingLevel {
  const val = typeof raw === "string" ? raw.trim().toLowerCase() : "";
  if ((VALID_AI_THINKING_LEVELS as readonly string[]).includes(val)) {
    return val as AiThinkingLevel;
  }
  return DEFAULT_AI_THINKING_LEVEL;
}

export function normalizeMaintenanceBannerType(raw: unknown): MaintenanceBannerType {
  const val = typeof raw === "string" ? raw.trim().toLowerCase() : "";
  return val === "warning" ? "warning" : "info";
}

export function normalizeMaintenanceTimerStyle(raw: unknown): MaintenanceTimerStyle {
  const val = typeof raw === "string" ? raw.trim().toLowerCase() : "";
  if ((VALID_MAINTENANCE_TIMER_STYLES as readonly string[]).includes(val)) {
    return val as MaintenanceTimerStyle;
  }
  return "minimal_bold";
}

export function validateGeminiModel(
  rawModel: unknown
): { valid: boolean; value: string; error?: string } {
  if (rawModel === undefined || rawModel === null) {
    return { valid: true, value: "" };
  }
  if (typeof rawModel !== "string") {
    return { valid: false, value: "", error: "aiModel must be a string" };
  }
  const model = rawModel.trim();
  if (!model) {
    return { valid: true, value: "" };
  }
  if (model.length > 160) {
    return { valid: false, value: "", error: "aiModel cannot exceed 160 characters" };
  }
  if (/\s/.test(model)) {
    return { valid: false, value: "", error: "aiModel cannot contain whitespace" };
  }
  if (!/^gemini-[a-zA-Z0-9._-]+$/.test(model)) {
    return {
      valid: false,
      value: "",
      error: "Gemini model IDs must start with 'gemini-'.",
    };
  }
  if (/gemini-2\.[05]/i.test(model)) {
    return {
      valid: false,
      value: "",
      error: "Gemini 2.0/2.5 models are retired; please choose a gemini-3.* model",
    };
  }
  return { valid: true, value: model };
}

export function validateHttpsUpdateUrl(raw: unknown): { valid: boolean; value: string; error?: string } {
  if (raw === undefined || raw === null) {
    return { valid: true, value: "" };
  }
  if (typeof raw !== "string") {
    return { valid: false, value: "", error: "updateUrl must be a string" };
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return { valid: true, value: "" };
  }
  if (trimmed.length > 500) {
    return { valid: false, value: "", error: "updateUrl cannot exceed 500 characters" };
  }
  try {
    const parsed = new URL(trimmed);
    if (parsed.protocol !== "https:" || !parsed.hostname) {
      return { valid: false, value: "", error: "Update URL must start with https:// and include a valid host" };
    }
    return { valid: true, value: trimmed };
  } catch {
    return { valid: false, value: "", error: "Update URL must be a valid https:// URL" };
  }
}

export interface LeaderboardTheme {
  heroIcon: string;
  rank1Icon: string;
  rank2Icon: string;
  rank3Icon: string;
}

export const EMPTY_LEADERBOARD_THEME: LeaderboardTheme = {
  heroIcon: "",
  rank1Icon: "",
  rank2Icon: "",
  rank3Icon: "",
};

const MAX_THEME_ICON_LEN = 512;
export const MAX_MAINTENANCE_POOL_ITEMS = 20;
export const MAX_MAINTENANCE_VISUAL_LEN = 512;

export function normalizeMaintenanceAvatarPool(raw: unknown, fallbackSingleEmoji?: string): string[] {
  const out: string[] = [];
  const seen = new Set<string>();
  const addItem = (val: unknown) => {
    if (typeof val !== "string") return;
    const trimmed = val.trim().slice(0, MAX_MAINTENANCE_VISUAL_LEN);
    if (!trimmed || seen.has(trimmed)) return;
    seen.add(trimmed);
    out.push(trimmed);
  };
  if (Array.isArray(raw)) {
    for (const item of raw) {
      if (out.length >= MAX_MAINTENANCE_POOL_ITEMS) break;
      addItem(item);
    }
    return out;
  }
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (trimmed.startsWith("[")) {
      try {
        const parsed = JSON.parse(trimmed);
        if (Array.isArray(parsed)) {
          for (const item of parsed) {
            if (out.length >= MAX_MAINTENANCE_POOL_ITEMS) break;
            addItem(item);
          }
          return out;
        }
      } catch {
        // Fall back to single-item handling below
      }
    }
  }
  if (raw === undefined && fallbackSingleEmoji) {
    addItem(fallbackSingleEmoji);
  }
  return out;
}

function sanitizeThemeIcon(raw: unknown): string {
  if (typeof raw !== "string") return "";
  const trimmed = raw.trim();
  return trimmed ? trimmed.slice(0, MAX_THEME_ICON_LEN) : "";
}

export function normalizeLeaderboardTheme(raw: unknown): LeaderboardTheme {
  let obj: Record<string, any> | null = null;
  if (typeof raw === "string") {
    const trimmed = raw.trim();
    if (!trimmed) return { ...EMPTY_LEADERBOARD_THEME };
    try {
      const parsed = JSON.parse(trimmed);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        obj = parsed as Record<string, any>;
      }
    } catch {
      return { ...EMPTY_LEADERBOARD_THEME };
    }
  } else if (raw && typeof raw === "object" && !Array.isArray(raw)) {
    obj = raw as Record<string, any>;
  }
  if (!obj) return { ...EMPTY_LEADERBOARD_THEME };
  return {
    heroIcon: sanitizeThemeIcon(obj.heroIcon ?? obj.hero_icon),
    rank1Icon: sanitizeThemeIcon(obj.rank1Icon ?? obj.rank1_icon),
    rank2Icon: sanitizeThemeIcon(obj.rank2Icon ?? obj.rank2_icon),
    rank3Icon: sanitizeThemeIcon(obj.rank3Icon ?? obj.rank3_icon),
  };
}

export function hasCustomLeaderboardTheme(theme: LeaderboardTheme): boolean {
  return Boolean(theme.heroIcon || theme.rank1Icon || theme.rank2Icon || theme.rank3Icon);
}

export function serializeLeaderboardTheme(theme: LeaderboardTheme): string {
  return hasCustomLeaderboardTheme(theme) ? JSON.stringify(theme) : "";
}

export function resolveLeaderboardTheme(examThemeRaw: unknown, globalTheme: LeaderboardTheme): LeaderboardTheme {
  const examTheme = normalizeLeaderboardTheme(examThemeRaw);
  const globalNorm = normalizeLeaderboardTheme(globalTheme);
  if (!hasCustomLeaderboardTheme(examTheme)) {
    return globalNorm;
  }
  return {
    heroIcon: examTheme.heroIcon || globalNorm.heroIcon,
    rank1Icon: examTheme.rank1Icon || globalNorm.rank1Icon,
    rank2Icon: examTheme.rank2Icon || globalNorm.rank2Icon,
    rank3Icon: examTheme.rank3Icon || globalNorm.rank3Icon,
  };
}

export interface NormalizedAppConfig {
  minimum_supported_version_code: number;
  latest_version_code: number;
  update_url: string;
  update_message: string;
  maintenance_mode: boolean;
  maintenance_message: string;
  maintenance_eta: string;
  maintenance_started_at: number;
  maintenance_start_at: number;
  maintenance_end_at: number;
  maintenance_banner_type: MaintenanceBannerType;
  maintenance_timer_style: MaintenanceTimerStyle;
  maintenance_admin_bypass: boolean;
  maintenance_avatar_url: string;
  maintenance_avatar_emoji: string;
  maintenance_avatar_pool: string[];
  default_publish_mode: string;
  announcement_channel_name: string;
  announcement_channel_avatar_url: string;
  announcement_channel_avatar_emoji: string;
  official_telegram_channel_username: string;
  official_telegram_support_username: string;
  ai_provider: AiProviderName;
  ai_model: string;
  ai_thinking_level: AiThinkingLevel;
  ai_timeout_ms: number;
  leaderboard_theme: LeaderboardTheme;
  show_leaderboard_rank_delta: boolean;
  banners_disabled: boolean;
  popups_disabled: boolean;
  minSupportedVersionCode: number;
  latestVersionCode: number;
  updateUrl: string;
  updateMessage: string;
  maintenanceMode: boolean;
  maintenanceMessage: string;
  maintenanceEta: string;
  maintenanceStartedAt: number;
  maintenanceStartAt: number;
  maintenanceEndAt: number;
  maintenanceBannerType: MaintenanceBannerType;
  maintenanceTimerStyle: MaintenanceTimerStyle;
  maintenanceAdminBypass: boolean;
  maintenanceAvatarUrl: string;
  maintenanceAvatarEmoji: string;
  maintenanceAvatarPool: string[];
  defaultPublishMode: string;
  announcementChannelName: string;
  announcementChannelAvatarUrl: string;
  announcementChannelAvatarEmoji: string;
  officialTelegramChannelUsername: string;
  officialTelegramSupportUsername: string;
  aiProvider: AiProviderName;
  aiModel: string;
  aiThinkingLevel: AiThinkingLevel;
  aiTimeoutMs: number;
  leaderboardTheme: LeaderboardTheme;
  showLeaderboardRankDelta: boolean;
  bannersDisabled: boolean;
  popupsDisabled: boolean;
  updated_by?: string;
  updated_at?: number;
  updatedBy?: string;
  updatedAt?: number;
}

export function sanitizeTelegramAtUsername(raw: unknown): { valid: boolean; value: string; error?: string } {
  if (raw === undefined || raw === null) {
    return { valid: true, value: "" };
  }
  if (typeof raw !== "string") {
    return { valid: false, value: "", error: "Telegram username must be a string" };
  }
  let cleaned = raw.trim();
  if (!cleaned) {
    return { valid: true, value: "" };
  }
  cleaned = cleaned.replace(/^https?:\/\/(www\.)?t\.me\//i, "").replace(/^t\.me\//i, "");
  const queryIdx = cleaned.indexOf("?");
  if (queryIdx >= 0) {
    cleaned = cleaned.slice(0, queryIdx);
  }
  cleaned = cleaned.replace(/^\/+/, "").replace(/\/+$/, "").replace(/^@+/, "").trim();
  if (!cleaned) {
    return { valid: true, value: "" };
  }
  if (!/^[a-zA-Z][a-zA-Z0-9_]{4,31}$/.test(cleaned)) {
    return {
      valid: false,
      value: "",
      error: "Telegram username must be 5-32 characters, start with a letter, and use only letters, digits, or underscores",
    };
  }
  return { valid: true, value: `@${cleaned}` };
}

export function isMaintenanceWindowActive(
  cfg: Pick<NormalizedAppConfig, "maintenanceMode" | "maintenanceStartAt" | "maintenanceEndAt">,
  now: number = Date.now()
): boolean {
  if (!cfg.maintenanceMode) return false;
  if (cfg.maintenanceStartAt > 0 && now < cfg.maintenanceStartAt) return false;
  if (cfg.maintenanceEndAt > 0 && now >= cfg.maintenanceEndAt) return false;
  return true;
}

export function normalizeAppConfigObject(
  raw: Record<string, any> | null | undefined,
  rowMeta?: { updated_at?: number | null; updated_by?: string | null }
): Record<string, any> & NormalizedAppConfig {
  const src = raw && typeof raw === "object" && !Array.isArray(raw) ? raw : {};
  const minRaw = src.minimum_supported_version_code ?? src.minSupportedVersionCode;
  const minVer =
    typeof minRaw === "number" && Number.isFinite(minRaw) && minRaw >= 0
      ? Math.floor(minRaw)
      : 1;

  const latestRaw = src.latest_version_code ?? src.latestVersionCode;
  const latestVer =
    typeof latestRaw === "number" && Number.isFinite(latestRaw) && latestRaw >= minVer
      ? Math.floor(latestRaw)
      : Math.max(1, minVer);

  const updateUrlRes = validateHttpsUpdateUrl(src.update_url ?? src.updateUrl);
  const updateUrl = updateUrlRes.valid ? updateUrlRes.value : "";

  const rawUpdateMsg = src.update_message ?? src.updateMessage;
  const updateMessage = typeof rawUpdateMsg === "string" ? rawUpdateMsg.trim().slice(0, 300) : "";

  const maintRaw = src.maintenance_mode ?? src.maintenanceMode;
  const maintenanceMode = Boolean(maintRaw === true);

  const msgRaw = src.maintenance_message ?? src.maintenanceMessage;
  const maintenanceMessage =
    typeof msgRaw === "string" && msgRaw.length > 0 ? msgRaw : DEFAULT_MAINTENANCE_MESSAGE;

  const etaRaw = src.maintenance_eta ?? src.maintenanceEta;
  const maintenanceEta = typeof etaRaw === "string" ? etaRaw.trim().slice(0, 80) : "";

  const startedRaw = Number(src.maintenance_started_at ?? src.maintenanceStartedAt ?? 0);
  const maintenanceStartedAt =
    maintenanceMode && Number.isFinite(startedRaw) && startedRaw > 0 ? Math.floor(startedRaw) : 0;

  const startRaw = Number(src.maintenance_start_at ?? src.maintenanceStartAt ?? 0);
  const maintenanceStartAt = Number.isFinite(startRaw) && startRaw > 0 ? Math.floor(startRaw) : 0;

  const endRaw = Number(src.maintenance_end_at ?? src.maintenanceEndAt ?? 0);
  const maintenanceEndAt = Number.isFinite(endRaw) && endRaw > 0 ? Math.floor(endRaw) : 0;

  const maintenanceBannerType = normalizeMaintenanceBannerType(
    src.maintenance_banner_type ?? src.maintenanceBannerType
  );
  const maintenanceTimerStyle = normalizeMaintenanceTimerStyle(
    src.maintenance_timer_style ?? src.maintenanceTimerStyle
  );
  const bypassRaw = src.maintenance_admin_bypass ?? src.maintenanceAdminBypass;
  const maintenanceAdminBypass = bypassRaw === undefined ? true : Boolean(bypassRaw !== false);

  const maintAvatarRaw = src.maintenance_avatar_url ?? src.maintenanceAvatarUrl;
  const maintenanceAvatarUrl =
    typeof maintAvatarRaw === "string" ? maintAvatarRaw.trim().slice(0, 1024) : "";

  const maintAvatarEmojiRaw = src.maintenance_avatar_emoji ?? src.maintenanceAvatarEmoji;
  const maintenanceAvatarEmojiInitial =
    typeof maintAvatarEmojiRaw === "string" ? maintAvatarEmojiRaw.trim().slice(0, MAX_MAINTENANCE_VISUAL_LEN) : "";

  const maintAvatarPoolRaw =
    src.maintenance_avatar_pool !== undefined ? src.maintenance_avatar_pool : src.maintenanceAvatarPool;
  const maintenanceAvatarPool = normalizeMaintenanceAvatarPool(maintAvatarPoolRaw, maintenanceAvatarEmojiInitial);
  const maintenanceAvatarEmoji =
    maintenanceAvatarEmojiInitial || (maintenanceAvatarPool.length > 0 ? maintenanceAvatarPool[0] : "");

  const pubRaw = typeof (src.default_publish_mode ?? src.defaultPublishMode) === "string"
    ? String(src.default_publish_mode ?? src.defaultPublishMode).trim().toLowerCase()
    : "";
  const defaultPublishMode =
    pubRaw === "live" || pubRaw === "paused" || pubRaw === "draft" ? pubRaw : "draft";

  const chNameRaw = src.announcement_channel_name ?? src.announcementChannelName;
  const announcementChannelName =
    typeof chNameRaw === "string" && chNameRaw.trim()
      ? chNameRaw.trim().slice(0, 60)
      : DEFAULT_ANNOUNCEMENT_CHANNEL_NAME;

  const chAvatarRaw = src.announcement_channel_avatar_url ?? src.announcementChannelAvatarUrl;
  const announcementChannelAvatarUrl =
    typeof chAvatarRaw === "string" ? chAvatarRaw.trim() : "";

  const chAvatarEmojiRaw = src.announcement_channel_avatar_emoji ?? src.announcementChannelAvatarEmoji;
  const announcementChannelAvatarEmoji =
    typeof chAvatarEmojiRaw === "string" ? chAvatarEmojiRaw.trim().slice(0, 128) : "";

  const tgChannelRes = sanitizeTelegramAtUsername(
    src.official_telegram_channel_username ?? src.officialTelegramChannelUsername
  );
  const officialTelegramChannelUsername = tgChannelRes.valid ? tgChannelRes.value : "";

  const tgSupportRes = sanitizeTelegramAtUsername(
    src.official_telegram_support_username ?? src.officialTelegramSupportUsername
  );
  const officialTelegramSupportUsername = tgSupportRes.valid ? tgSupportRes.value : "";

  const aiProvider = normalizeAiProvider(src.ai_provider ?? src.aiProvider);
  const aiModel = normalizeAiModel(src.ai_model ?? src.aiModel);
  const aiThinkingLevel = normalizeAiThinkingLevel(
    src.ai_thinking_level ?? src.aiThinkingLevel
  );
  const rawTimeout = Number(src.ai_timeout_ms ?? src.aiTimeoutMs ?? DEFAULT_AI_TIMEOUT_MS);
  const aiTimeoutMs =
    Number.isFinite(rawTimeout) && rawTimeout >= MIN_AI_TIMEOUT_MS && rawTimeout <= MAX_AI_TIMEOUT_MS
      ? Math.floor(rawTimeout)
      : DEFAULT_AI_TIMEOUT_MS;
  const leaderboardTheme = normalizeLeaderboardTheme(src.leaderboard_theme ?? src.leaderboardTheme);
  const rankDeltaRaw =
    src.show_leaderboard_rank_delta !== undefined
      ? src.show_leaderboard_rank_delta
      : src.showLeaderboardRankDelta;
  const showLeaderboardRankDelta = rankDeltaRaw === undefined ? true : Boolean(rankDeltaRaw !== false);

  const bannersDisabledRaw =
    src.banners_disabled !== undefined ? src.banners_disabled : src.bannersDisabled;
  const bannersDisabled = bannersDisabledRaw === true;

  const popupsDisabledRaw =
    src.popups_disabled !== undefined ? src.popups_disabled : src.popupsDisabled;
  const popupsDisabled = popupsDisabledRaw === true;

  const updatedAtRaw = Number(rowMeta?.updated_at ?? src.updated_at ?? src.updatedAt ?? 0);
  const updatedAt = Number.isFinite(updatedAtRaw) && updatedAtRaw > 0 ? Math.floor(updatedAtRaw) : 0;
  const updatedBy = String(rowMeta?.updated_by ?? src.updated_by ?? src.updatedBy ?? "").trim();

  const {
    ai_enabled_providers: _legacyEnabled1,
    aiEnabledProviders: _legacyEnabled2,
    ai_failover_order: _legacyFailover1,
    aiFailoverOrder: _legacyFailover2,
    ...cleanSrc
  } = src;

  return {
    ...cleanSrc,
    minimum_supported_version_code: minVer,
    latest_version_code: latestVer,
    update_url: updateUrl,
    update_message: updateMessage,
    maintenance_mode: maintenanceMode,
    maintenance_message: maintenanceMessage,
    maintenance_eta: maintenanceEta,
    maintenance_started_at: maintenanceStartedAt,
    maintenance_start_at: maintenanceStartAt,
    maintenance_end_at: maintenanceEndAt,
    maintenance_banner_type: maintenanceBannerType,
    maintenance_timer_style: maintenanceTimerStyle,
    maintenance_admin_bypass: maintenanceAdminBypass,
    maintenance_avatar_url: maintenanceAvatarUrl,
    maintenance_avatar_emoji: maintenanceAvatarEmoji,
    maintenance_avatar_pool: maintenanceAvatarPool,
    default_publish_mode: defaultPublishMode,
    announcement_channel_name: announcementChannelName,
    announcement_channel_avatar_url: announcementChannelAvatarUrl,
    announcement_channel_avatar_emoji: announcementChannelAvatarEmoji,
    official_telegram_channel_username: officialTelegramChannelUsername,
    official_telegram_support_username: officialTelegramSupportUsername,
    ai_provider: aiProvider,
    ai_model: aiModel,
    ai_thinking_level: aiThinkingLevel,
    ai_timeout_ms: aiTimeoutMs,
    leaderboard_theme: leaderboardTheme,
    show_leaderboard_rank_delta: showLeaderboardRankDelta,
    banners_disabled: bannersDisabled,
    popups_disabled: popupsDisabled,
    minSupportedVersionCode: minVer,
    latestVersionCode: latestVer,
    updateUrl,
    updateMessage,
    maintenanceMode,
    maintenanceMessage,
    maintenanceEta,
    maintenanceStartedAt,
    maintenanceStartAt,
    maintenanceEndAt,
    maintenanceBannerType,
    maintenanceTimerStyle,
    maintenanceAdminBypass,
    maintenanceAvatarUrl,
    maintenanceAvatarEmoji,
    maintenanceAvatarPool,
    defaultPublishMode,
    announcementChannelName,
    announcementChannelAvatarUrl,
    announcementChannelAvatarEmoji,
    officialTelegramChannelUsername,
    officialTelegramSupportUsername,
    aiProvider,
    aiModel,
    aiThinkingLevel,
    aiTimeoutMs,
    leaderboardTheme,
    showLeaderboardRankDelta,
    bannersDisabled,
    popupsDisabled,
    updated_at: updatedAt,
    updated_by: updatedBy,
    updatedAt,
    updatedBy,
  };
}

/**
 * Student-safe public configuration projection.
 * Strictly excludes AI provider, model, thinking level, timeouts, and admin audit metadata.
 */
export function toPublicAppConfig(cfg: NormalizedAppConfig) {
  const now = Date.now();
  const effectiveMaint = isMaintenanceWindowActive(cfg, now);
  return {
    server_time: now,
    serverTime: now,
    minimum_supported_version_code: cfg.minSupportedVersionCode,
    minSupportedVersionCode: cfg.minSupportedVersionCode,
    latest_version_code: cfg.latestVersionCode,
    latestVersionCode: cfg.latestVersionCode,
    update_url: cfg.updateUrl,
    updateUrl: cfg.updateUrl,
    update_message: cfg.updateMessage,
    updateMessage: cfg.updateMessage,
    maintenance_mode: effectiveMaint,
    maintenanceMode: effectiveMaint,
    maintenance_message: cfg.maintenanceMessage,
    maintenanceMessage: cfg.maintenanceMessage,
    maintenance_eta: cfg.maintenanceEta,
    maintenanceEta: cfg.maintenanceEta,
    maintenance_started_at: effectiveMaint ? cfg.maintenanceStartedAt : 0,
    maintenanceStartedAt: effectiveMaint ? cfg.maintenanceStartedAt : 0,
    maintenance_start_at: cfg.maintenanceStartAt,
    maintenanceStartAt: cfg.maintenanceStartAt,
    maintenance_end_at: cfg.maintenanceEndAt,
    maintenanceEndAt: cfg.maintenanceEndAt,
    maintenance_banner_type: cfg.maintenanceBannerType,
    maintenanceBannerType: cfg.maintenanceBannerType,
    maintenance_timer_style: cfg.maintenanceTimerStyle,
    maintenanceTimerStyle: cfg.maintenanceTimerStyle,
    maintenance_admin_bypass: cfg.maintenanceAdminBypass,
    maintenanceAdminBypass: cfg.maintenanceAdminBypass,
    maintenance_avatar_url: cfg.maintenanceAvatarUrl,
    maintenanceAvatarUrl: cfg.maintenanceAvatarUrl,
    maintenance_avatar_emoji: cfg.maintenanceAvatarEmoji,
    maintenanceAvatarEmoji: cfg.maintenanceAvatarEmoji,
    maintenance_avatar_pool: cfg.maintenanceAvatarPool,
    maintenanceAvatarPool: cfg.maintenanceAvatarPool,
    announcement_channel_name: cfg.announcementChannelName,
    announcementChannelName: cfg.announcementChannelName,
    announcement_channel_avatar_url: cfg.announcementChannelAvatarUrl,
    announcementChannelAvatarUrl: cfg.announcementChannelAvatarUrl,
    announcement_channel_avatar_emoji: cfg.announcementChannelAvatarEmoji,
    announcementChannelAvatarEmoji: cfg.announcementChannelAvatarEmoji,
    official_telegram_channel_username: cfg.officialTelegramChannelUsername,
    officialTelegramChannelUsername: cfg.officialTelegramChannelUsername,
    official_telegram_support_username: cfg.officialTelegramSupportUsername,
    officialTelegramSupportUsername: cfg.officialTelegramSupportUsername,
    leaderboard_theme: cfg.leaderboardTheme,
    leaderboardTheme: cfg.leaderboardTheme,
    show_leaderboard_rank_delta: cfg.showLeaderboardRankDelta,
    showLeaderboardRankDelta: cfg.showLeaderboardRankDelta,
    banners_disabled: cfg.bannersDisabled,
    bannersDisabled: cfg.bannersDisabled,
    popups_disabled: cfg.popupsDisabled,
    popupsDisabled: cfg.popupsDisabled,
  };
}

export async function readAppConfig(db: D1Database): Promise<NormalizedAppConfig> {
  const row = await db
    .prepare("SELECT body, updated_at, updated_by FROM app_content WHERE id = 'app_config'")
    .first<{ body: string; updated_at?: number | null; updated_by?: string | null }>();
  if (row && row.body) {
    const parsed = JSON.parse(row.body);
    if (
      !parsed ||
      typeof parsed !== "object" ||
      Array.isArray(parsed) ||
      (parsed.maintenance_mode !== undefined && typeof parsed.maintenance_mode !== "boolean")
    ) {
      throw new Error("Invalid stored configuration");
    }
    return normalizeAppConfigObject(parsed, { updated_at: row.updated_at, updated_by: row.updated_by });
  }
  return normalizeAppConfigObject({});
}
