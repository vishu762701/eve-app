// ============================================================================
// Admin Configuration, Channel Metadata, Floating Link, AI Health & Usage Routes
// ============================================================================

import { Context, Hono } from "hono";
import { validateReformatInput, reformatExplanationWithAi } from "../../ai/explanationReformat";
import { classifyGeminiError, getGeminiApiKeys, getModelChain } from "../../ai/generator";
import { requirePermission } from "../../middleware/authMiddleware";
import { checkRateLimit } from "../../middleware/rateLimiter";
import { AssetStorage } from "../../storage";
import {
  AiConcreteProviderName,
  CONCRETE_AI_PROVIDERS,
  hasCustomLeaderboardTheme,
  MAX_AI_TIMEOUT_MS,
  MAX_MAINTENANCE_MESSAGE_CHARS,
  MAX_MAINTENANCE_POOL_ITEMS,
  MAX_MAINTENANCE_VISUAL_LEN,
  MIN_AI_TIMEOUT_MS,
  normalizeAiProvider,
  normalizeAppConfigObject,
  normalizeEnabledProviders,
  normalizeFailoverOrder,
  normalizeLeaderboardTheme,
  normalizeMaintenanceAvatarPool,
  normalizeMaintenanceBannerType,
  normalizeMaintenanceTimerStyle,
  readAppConfig,
  sanitizeTelegramAtUsername,
  VALID_AI_PROVIDERS,
  VALID_MAINTENANCE_TIMER_STYLES,
  validateAiModelForProvider,
  validateHttpsUpdateUrl,
} from "../../util/appConfig";
import { getConfiguredProviders } from "../../services/aiProviderRouter";
import { prepareAdminAuditLog, runBatch } from "../../util/auditLog";
import {
  buildAvatarProxyUrl,
  detectAvatarImage,
  extractAvatarEmojiFromRequest,
  extractStorageAvatarKey,
  parseAvatarUploadPayload,
} from "../../util/avatarMedia";
import { purgeEdgeCache } from "../../util/edgeCache";
import { getMonthlyApiUsage, trackGeminiCall } from "../../util/usageTracker";
import {
  AdminAppEnv,
  adminError,
  requireAnnouncementChannelEditor,
  validateFloatingLinkUrl,
} from "./common";

export const adminConfigRoutes = new Hono<AdminAppEnv>();

// GET /api/admin/app-config - Admin-only full configuration (includes AI settings & audit metadata)
adminConfigRoutes.get("/app-config", requirePermission("manage_config_maintenance"), async (c) => {
  try {
    const config = await readAppConfig(c.env.DB);
    const configured = new Set(getConfiguredProviders(c.env));
    return c.json({
      success: true,
      data: {
        ...config,
        configuredSecrets: {
          openrouter: configured.has("openrouter"),
          groq: configured.has("groq"),
          openai: configured.has("openai"),
          gemini: configured.has("gemini"),
        },
      },
    });
  } catch (err) {
    console.error("[admin/app-config] read error:", err);
    return adminError(c, 503, "CONFIG_READ_FAILED", "Cannot read admin configuration");
  }
});

// PUT /api/admin/config & /api/admin/app-config - Update app configuration
async function handleUpdateAppConfig(c: Context<AdminAppEnv>) {
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return adminError(c, 400, "INVALID_CONFIG_PAYLOAD", "Configuration must be a JSON object");
  }
  const db = c.env.DB;

  let prevConfig: any = {};
  try {
    const existing = await db
      .prepare("SELECT body FROM app_content WHERE id = 'app_config'")
      .first<{ body: string }>();
    if (existing && existing.body) {
      prevConfig = JSON.parse(existing.body);
      if (
        !prevConfig ||
        typeof prevConfig !== "object" ||
        Array.isArray(prevConfig) ||
        (prevConfig.maintenance_mode !== undefined && typeof prevConfig.maintenance_mode !== "boolean")
      ) {
        throw new Error("Invalid stored configuration");
      }
    }
  } catch (err) {
    console.error("[admin/config] readback error:", err);
    return adminError(c, 503, "CONFIG_READ_FAILED", "Cannot read current configuration; no changes saved");
  }

  // 1. Validate minimum_supported_version_code & latest_version_code
  const rawVerProvided =
    body.minimum_supported_version_code !== undefined
      ? body.minimum_supported_version_code
      : body.minSupportedVersionCode;
  let minVersion =
    prevConfig.minimum_supported_version_code !== undefined || prevConfig.minSupportedVersionCode !== undefined
      ? Number(prevConfig.minimum_supported_version_code ?? prevConfig.minSupportedVersionCode)
      : 1;
  if (rawVerProvided !== undefined && rawVerProvided !== null) {
    const v = Number(rawVerProvided);
    if (typeof rawVerProvided === "boolean" || !Number.isInteger(v) || isNaN(v) || v < 0) {
      return adminError(c, 400, "INVALID_MIN_VERSION", "minimum_supported_version_code must be a non-negative integer");
    }
    minVersion = v;
  }

  const rawLatestVerProvided =
    body.latest_version_code !== undefined ? body.latest_version_code : body.latestVersionCode;
  const hasStoredLatest = prevConfig.latest_version_code !== undefined || prevConfig.latestVersionCode !== undefined;
  let latestVersion = hasStoredLatest
    ? Number(prevConfig.latest_version_code ?? prevConfig.latestVersionCode)
    : Math.max(1, minVersion);
  if (rawLatestVerProvided !== undefined && rawLatestVerProvided !== null) {
    const lv = Number(rawLatestVerProvided);
    if (typeof rawLatestVerProvided === "boolean" || !Number.isInteger(lv) || isNaN(lv) || lv < 1) {
      return adminError(c, 400, "INVALID_LATEST_VERSION", "latest_version_code must be a positive integer");
    }
    latestVersion = lv;
  }
  if (minVersion > latestVersion) {
    return adminError(
      c,
      400,
      "VERSION_RANGE_INVALID",
      "Minimum supported version code cannot be greater than latest version code"
    );
  }

  const rawUpdateUrlProvided = body.update_url !== undefined ? body.update_url : body.updateUrl;
  let updateUrl = String(prevConfig.update_url ?? prevConfig.updateUrl ?? "").trim();
  if (rawUpdateUrlProvided !== undefined && rawUpdateUrlProvided !== null) {
    const parsedUrl = validateHttpsUpdateUrl(rawUpdateUrlProvided);
    if (!parsedUrl.valid) {
      return adminError(c, 400, "INVALID_UPDATE_URL", parsedUrl.error || "Invalid update URL");
    }
    updateUrl = parsedUrl.value;
  }

  const rawUpdateMsgProvided = body.update_message !== undefined ? body.update_message : body.updateMessage;
  let updateMessage = String(prevConfig.update_message ?? prevConfig.updateMessage ?? "").trim();
  if (rawUpdateMsgProvided !== undefined && rawUpdateMsgProvided !== null) {
    if (typeof rawUpdateMsgProvided !== "string" || rawUpdateMsgProvided.trim().length > 300) {
      return adminError(c, 400, "INVALID_UPDATE_MESSAGE", "updateMessage must be a string up to 300 characters");
    }
    updateMessage = rawUpdateMsgProvided.trim();
  }

  // 2. Validate maintenance_mode + optional ETA / schedule / banner type / admin bypass
  const rawMaintModeProvided =
    body.maintenance_mode !== undefined ? body.maintenance_mode : body.maintenanceMode;
  let maintenanceMode = prevConfig.maintenance_mode !== undefined ? Boolean(prevConfig.maintenance_mode) : false;
  if (rawMaintModeProvided !== undefined && rawMaintModeProvided !== null) {
    if (typeof rawMaintModeProvided !== "boolean") {
      return adminError(c, 400, "INVALID_MAINTENANCE_MODE", "maintenance_mode must be a boolean");
    }
    maintenanceMode = rawMaintModeProvided;
  }

  // 3. Validate maintenance_message (max 200 chars)
  const rawMaintMsgProvided =
    body.maintenance_message !== undefined ? body.maintenance_message : body.maintenanceMessage;
  let maintenanceMessage =
    prevConfig.maintenance_message !== undefined
      ? String(prevConfig.maintenance_message)
      : "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";
  if (rawMaintMsgProvided !== undefined && rawMaintMsgProvided !== null) {
    if (typeof rawMaintMsgProvided !== "string" || rawMaintMsgProvided.trim().length > MAX_MAINTENANCE_MESSAGE_CHARS) {
      return adminError(
        c,
        400,
        "INVALID_MAINTENANCE_MESSAGE",
        `maintenance_message must be a string up to ${MAX_MAINTENANCE_MESSAGE_CHARS} characters`
      );
    }
    maintenanceMessage = rawMaintMsgProvided.trim();
  }

  const rawEtaProvided = body.maintenance_eta !== undefined ? body.maintenance_eta : body.maintenanceEta;
  let maintenanceEta = String(prevConfig.maintenance_eta ?? prevConfig.maintenanceEta ?? "").trim();
  if (rawEtaProvided !== undefined && rawEtaProvided !== null) {
    if (typeof rawEtaProvided !== "string" || rawEtaProvided.trim().length > 80) {
      return adminError(c, 400, "INVALID_MAINTENANCE_ETA", "maintenanceEta must be a string up to 80 characters");
    }
    maintenanceEta = rawEtaProvided.trim();
  }

  const rawMaintStartProvided = body.maintenance_start_at !== undefined ? body.maintenance_start_at : body.maintenanceStartAt;
  let maintenanceStartAt = Number(prevConfig.maintenance_start_at ?? prevConfig.maintenanceStartAt ?? 0) || 0;
  if (rawMaintStartProvided !== undefined && rawMaintStartProvided !== null) {
    const sv = Number(rawMaintStartProvided);
    if (typeof rawMaintStartProvided === "boolean" || !Number.isInteger(sv) || isNaN(sv) || sv < 0) {
      return adminError(c, 400, "INVALID_MAINTENANCE_WINDOW", "maintenanceStartAt must be a non-negative integer timestamp");
    }
    maintenanceStartAt = sv;
  }

  const rawMaintEndProvided = body.maintenance_end_at !== undefined ? body.maintenance_end_at : body.maintenanceEndAt;
  let maintenanceEndAt = Number(prevConfig.maintenance_end_at ?? prevConfig.maintenanceEndAt ?? 0) || 0;
  if (rawMaintEndProvided !== undefined && rawMaintEndProvided !== null) {
    const ev = Number(rawMaintEndProvided);
    if (typeof rawMaintEndProvided === "boolean" || !Number.isInteger(ev) || isNaN(ev) || ev < 0) {
      return adminError(c, 400, "INVALID_MAINTENANCE_WINDOW", "maintenanceEndAt must be a non-negative integer timestamp");
    }
    maintenanceEndAt = ev;
  }
  if (maintenanceStartAt > 0 && maintenanceEndAt > 0 && maintenanceEndAt <= maintenanceStartAt) {
    return adminError(c, 400, "INVALID_MAINTENANCE_WINDOW", "Scheduled maintenance end time must be after start time");
  }

  const rawBannerTypeProvided =
    body.maintenance_banner_type !== undefined ? body.maintenance_banner_type : body.maintenanceBannerType;
  let maintenanceBannerType = normalizeMaintenanceBannerType(
    prevConfig.maintenance_banner_type ?? prevConfig.maintenanceBannerType
  );
  if (rawBannerTypeProvided !== undefined && rawBannerTypeProvided !== null) {
    if (typeof rawBannerTypeProvided !== "string") {
      return adminError(c, 400, "INVALID_BANNER_TYPE", "maintenanceBannerType must be 'info' or 'warning'");
    }
    const bt = rawBannerTypeProvided.trim().toLowerCase();
    if (bt !== "info" && bt !== "warning") {
      return adminError(c, 400, "INVALID_BANNER_TYPE", "maintenanceBannerType must be 'info' or 'warning'");
    }
    maintenanceBannerType = bt;
  }

  const rawTimerStyleProvided =
    body.maintenance_timer_style !== undefined ? body.maintenance_timer_style : body.maintenanceTimerStyle;
  let maintenanceTimerStyle = normalizeMaintenanceTimerStyle(
    prevConfig.maintenance_timer_style ?? prevConfig.maintenanceTimerStyle
  );
  if (rawTimerStyleProvided !== undefined && rawTimerStyleProvided !== null) {
    if (typeof rawTimerStyleProvided !== "string") {
      return adminError(
        c,
        400,
        "INVALID_MAINTENANCE_TIMER_STYLE",
        `maintenanceTimerStyle must be one of: ${VALID_MAINTENANCE_TIMER_STYLES.join(", ")}`
      );
    }
    const ts = rawTimerStyleProvided.trim().toLowerCase();
    if (!(VALID_MAINTENANCE_TIMER_STYLES as readonly string[]).includes(ts)) {
      return adminError(
        c,
        400,
        "INVALID_MAINTENANCE_TIMER_STYLE",
        `maintenanceTimerStyle must be one of: ${VALID_MAINTENANCE_TIMER_STYLES.join(", ")}`
      );
    }
    maintenanceTimerStyle = ts as typeof maintenanceTimerStyle;
  }

  const rawAdminBypassProvided =
    body.maintenance_admin_bypass !== undefined ? body.maintenance_admin_bypass : body.maintenanceAdminBypass;
  let maintenanceAdminBypass =
    prevConfig.maintenance_admin_bypass !== undefined
      ? Boolean(prevConfig.maintenance_admin_bypass)
      : (prevConfig.maintenanceAdminBypass !== undefined ? Boolean(prevConfig.maintenanceAdminBypass) : true);
  if (rawAdminBypassProvided !== undefined && rawAdminBypassProvided !== null) {
    if (typeof rawAdminBypassProvided !== "boolean") {
      return adminError(c, 400, "INVALID_ADMIN_BYPASS", "maintenanceAdminBypass must be a boolean");
    }
    maintenanceAdminBypass = rawAdminBypassProvided;
  }

  const rawMaintAvatarProvided =
    body.maintenance_avatar_url !== undefined ? body.maintenance_avatar_url : body.maintenanceAvatarUrl;
  let maintenanceAvatarUrl = String(
    prevConfig.maintenance_avatar_url ?? prevConfig.maintenanceAvatarUrl ?? ""
  ).trim();
  if (rawMaintAvatarProvided !== undefined && rawMaintAvatarProvided !== null) {
    if (typeof rawMaintAvatarProvided !== "string" || rawMaintAvatarProvided.length > 1024) {
      return adminError(c, 400, "INVALID_MAINTENANCE_AVATAR", "maintenanceAvatarUrl must be a string up to 1024 characters");
    }
    maintenanceAvatarUrl = rawMaintAvatarProvided.trim();
  }

  const rawMaintAvatarEmojiProvided =
    body.maintenance_avatar_emoji !== undefined ? body.maintenance_avatar_emoji : body.maintenanceAvatarEmoji;
  let maintenanceAvatarEmoji = String(
    prevConfig.maintenance_avatar_emoji ?? prevConfig.maintenanceAvatarEmoji ?? ""
  ).trim();
  if (rawMaintAvatarEmojiProvided !== undefined && rawMaintAvatarEmojiProvided !== null) {
    if (typeof rawMaintAvatarEmojiProvided !== "string" || rawMaintAvatarEmojiProvided.length > MAX_MAINTENANCE_VISUAL_LEN) {
      return adminError(c, 400, "INVALID_MAINTENANCE_AVATAR", `maintenanceAvatarEmoji must be a string up to ${MAX_MAINTENANCE_VISUAL_LEN} characters`);
    }
    maintenanceAvatarEmoji = rawMaintAvatarEmojiProvided.trim();
  }

  const rawMaintAvatarPoolProvided =
    body.maintenance_avatar_pool !== undefined ? body.maintenance_avatar_pool : body.maintenanceAvatarPool;
  let maintenanceAvatarPool = normalizeMaintenanceAvatarPool(
    prevConfig.maintenance_avatar_pool !== undefined ? prevConfig.maintenance_avatar_pool : prevConfig.maintenanceAvatarPool,
    maintenanceAvatarEmoji
  );
  if (rawMaintAvatarPoolProvided !== undefined && rawMaintAvatarPoolProvided !== null) {
    if (!Array.isArray(rawMaintAvatarPoolProvided)) {
      return adminError(c, 400, "INVALID_MAINTENANCE_AVATAR_POOL", "maintenanceAvatarPool must be an array of visual strings");
    }
    if (rawMaintAvatarPoolProvided.length > MAX_MAINTENANCE_POOL_ITEMS) {
      return adminError(c, 400, "INVALID_MAINTENANCE_AVATAR_POOL", `maintenanceAvatarPool cannot exceed ${MAX_MAINTENANCE_POOL_ITEMS} items`);
    }
    for (const item of rawMaintAvatarPoolProvided) {
      if (typeof item !== "string" || item.length > MAX_MAINTENANCE_VISUAL_LEN) {
        return adminError(c, 400, "INVALID_MAINTENANCE_AVATAR_POOL", `Each pool visual must be a string up to ${MAX_MAINTENANCE_VISUAL_LEN} characters`);
      }
    }
    maintenanceAvatarPool = normalizeMaintenanceAvatarPool(rawMaintAvatarPoolProvided);
    if (rawMaintAvatarEmojiProvided === undefined || rawMaintAvatarEmojiProvided === null) {
      maintenanceAvatarEmoji = maintenanceAvatarPool.length > 0 ? maintenanceAvatarPool[0] : "";
    }
  } else if (rawMaintAvatarEmojiProvided !== undefined && rawMaintAvatarEmojiProvided !== null) {
    maintenanceAvatarPool = maintenanceAvatarEmoji ? [maintenanceAvatarEmoji] : [];
  }

  // 4. Validate default_publish_mode (Global default: 'draft' or 'live' only)
  const rawPubProvided =
    body.default_publish_mode !== undefined ? body.default_publish_mode : body.defaultPublishMode;
  let defaultPublishMode = prevConfig.default_publish_mode || "draft";
  if (rawPubProvided !== undefined && rawPubProvided !== null) {
    const mode = String(rawPubProvided).trim().toLowerCase();
    if (mode !== "draft" && mode !== "live") {
      return adminError(c, 400, "INVALID_PUBLISH_MODE", "Global default_publish_mode must be 'draft' or 'live'");
    }
    defaultPublishMode = mode;
  }

  // 5. Validate announcement channel metadata
  const rawChNameProvided =
    body.announcement_channel_name !== undefined
      ? body.announcement_channel_name
      : body.announcementChannelName;
  let announcementChannelName =
    typeof (prevConfig.announcement_channel_name ?? prevConfig.announcementChannelName) === "string" &&
    String(prevConfig.announcement_channel_name ?? prevConfig.announcementChannelName).trim()
      ? String(prevConfig.announcement_channel_name ?? prevConfig.announcementChannelName).trim()
      : "Announcements";
  if (rawChNameProvided !== undefined && rawChNameProvided !== null) {
    if (typeof rawChNameProvided !== "string" || rawChNameProvided.trim().length > 60) {
      return adminError(c, 400, "INVALID_CHANNEL_NAME", "announcementChannelName must be a string up to 60 characters");
    }
    announcementChannelName = rawChNameProvided.trim() || "Announcements";
  }

  const rawChAvatarProvided =
    body.announcement_channel_avatar_url !== undefined
      ? body.announcement_channel_avatar_url
      : body.announcementChannelAvatarUrl;
  let announcementChannelAvatarUrl = String(
    prevConfig.announcement_channel_avatar_url ?? prevConfig.announcementChannelAvatarUrl ?? ""
  ).trim();
  if (rawChAvatarProvided !== undefined && rawChAvatarProvided !== null) {
    if (typeof rawChAvatarProvided !== "string" || rawChAvatarProvided.length > 1024) {
      return adminError(c, 400, "INVALID_CHANNEL_AVATAR", "announcementChannelAvatarUrl must be a string up to 1024 characters");
    }
    announcementChannelAvatarUrl = rawChAvatarProvided.trim();
  }

  // 6. Validate optional Official Telegram Channel & Support usernames (5-32 chars, starts with letter)
  const rawTgChannelProvided =
    body.official_telegram_channel_username !== undefined
      ? body.official_telegram_channel_username
      : body.officialTelegramChannelUsername;
  let officialTelegramChannelUsername = sanitizeTelegramAtUsername(
    prevConfig.official_telegram_channel_username ?? prevConfig.officialTelegramChannelUsername
  ).value;
  if (rawTgChannelProvided !== undefined && rawTgChannelProvided !== null) {
    const parsed = sanitizeTelegramAtUsername(rawTgChannelProvided);
    if (!parsed.valid) {
      return adminError(c, 400, "INVALID_TELEGRAM_CHANNEL", `officialTelegramChannelUsername: ${parsed.error}`);
    }
    officialTelegramChannelUsername = parsed.value;
  }

  const rawTgSupportProvided =
    body.official_telegram_support_username !== undefined
      ? body.official_telegram_support_username
      : body.officialTelegramSupportUsername;
  let officialTelegramSupportUsername = sanitizeTelegramAtUsername(
    prevConfig.official_telegram_support_username ?? prevConfig.officialTelegramSupportUsername
  ).value;
  if (rawTgSupportProvided !== undefined && rawTgSupportProvided !== null) {
    const parsed = sanitizeTelegramAtUsername(rawTgSupportProvided);
    if (!parsed.valid) {
      return adminError(c, 400, "INVALID_TELEGRAM_SUPPORT", `officialTelegramSupportUsername: ${parsed.error}`);
    }
    officialTelegramSupportUsername = parsed.value;
  }

  // 7. Validate AI Provider, Model Override, Enabled Toggles, Failover Order & Timeout
  const rawAiProviderProvided =
    body.ai_provider !== undefined ? body.ai_provider : body.aiProvider;
  let aiProvider = normalizeAiProvider(prevConfig.ai_provider ?? prevConfig.aiProvider ?? "auto");
  if (rawAiProviderProvided !== undefined && rawAiProviderProvided !== null) {
    if (typeof rawAiProviderProvided !== "string") {
      return adminError(c, 400, "INVALID_AI_PROVIDER", "aiProvider must be a string");
    }
    const candidate = rawAiProviderProvided.trim().toLowerCase();
    if (!(VALID_AI_PROVIDERS as readonly string[]).includes(candidate)) {
      return adminError(c, 400, "INVALID_AI_PROVIDER", `aiProvider must be one of: ${VALID_AI_PROVIDERS.join(", ")}`);
    }
    aiProvider = candidate as typeof aiProvider;
  }

  const rawAiModelProvided =
    body.ai_model !== undefined ? body.ai_model : body.aiModel;
  let aiModel = String(prevConfig.ai_model ?? prevConfig.aiModel ?? "").trim();
  if (rawAiModelProvided !== undefined && rawAiModelProvided !== null) {
    const modelCheck = validateAiModelForProvider(aiProvider, rawAiModelProvided);
    if (!modelCheck.valid) {
      return adminError(c, 400, "INVALID_AI_MODEL", modelCheck.error || "Invalid AI model format");
    }
    aiModel = modelCheck.value;
  }

  const rawEnabledProvided =
    body.ai_enabled_providers !== undefined ? body.ai_enabled_providers : body.aiEnabledProviders;
  let aiEnabledProviders = normalizeEnabledProviders(prevConfig.ai_enabled_providers ?? prevConfig.aiEnabledProviders);
  if (rawEnabledProvided !== undefined && rawEnabledProvided !== null) {
    if (typeof rawEnabledProvided !== "object" || Array.isArray(rawEnabledProvided)) {
      return adminError(c, 400, "INVALID_AI_PROVIDERS", "aiEnabledProviders must be an object");
    }
    aiEnabledProviders = normalizeEnabledProviders(rawEnabledProvided);
    if (!Object.values(aiEnabledProviders).some(Boolean)) {
      return adminError(c, 400, "INVALID_AI_PROVIDERS", "At least one AI provider must remain enabled");
    }
  }

  const rawOrderProvided =
    body.ai_failover_order !== undefined ? body.ai_failover_order : body.aiFailoverOrder;
  let aiFailoverOrder = normalizeFailoverOrder(prevConfig.ai_failover_order ?? prevConfig.aiFailoverOrder);
  if (rawOrderProvided !== undefined && rawOrderProvided !== null) {
    if (!Array.isArray(rawOrderProvided) || rawOrderProvided.some((p) => typeof p !== "string" || !(CONCRETE_AI_PROVIDERS as readonly string[]).includes(p.trim().toLowerCase()))) {
      return adminError(c, 400, "INVALID_AI_FAILOVER_ORDER", "aiFailoverOrder must contain valid provider names");
    }
    aiFailoverOrder = normalizeFailoverOrder(rawOrderProvided);
  }

  const rawTimeoutProvided = body.ai_timeout_ms !== undefined ? body.ai_timeout_ms : body.aiTimeoutMs;
  let aiTimeoutMs = Number(prevConfig.ai_timeout_ms ?? prevConfig.aiTimeoutMs ?? 30_000) || 30_000;
  if (rawTimeoutProvided !== undefined && rawTimeoutProvided !== null) {
    const t = Number(rawTimeoutProvided);
    if (typeof rawTimeoutProvided === "boolean" || !Number.isInteger(t) || isNaN(t) || t < MIN_AI_TIMEOUT_MS || t > MAX_AI_TIMEOUT_MS) {
      return adminError(
        c,
        400,
        "INVALID_AI_TIMEOUT",
        `aiTimeoutMs must be an integer between ${MIN_AI_TIMEOUT_MS} and ${MAX_AI_TIMEOUT_MS}`
      );
    }
    aiTimeoutMs = t;
  }

  const rawLbThemeProvided =
    body.leaderboard_theme !== undefined ? body.leaderboard_theme : body.leaderboardTheme;
  const leaderboardTheme = normalizeLeaderboardTheme(
    rawLbThemeProvided !== undefined ? rawLbThemeProvided : (prevConfig.leaderboard_theme ?? prevConfig.leaderboardTheme)
  );

  const configObj: Record<string, any> = {
    ...prevConfig,
    minimum_supported_version_code: minVersion,
    maintenance_mode: maintenanceMode,
    maintenance_message: maintenanceMessage,
    default_publish_mode: defaultPublishMode,
    ai_provider: aiProvider,
    aiProvider,
    ai_model: aiModel,
    aiModel,
  };
  if (rawLatestVerProvided !== undefined || hasStoredLatest) {
    configObj.latest_version_code = latestVersion;
    configObj.latestVersionCode = latestVersion;
  }
  if (rawUpdateUrlProvided !== undefined || prevConfig.update_url !== undefined) {
    configObj.update_url = updateUrl;
    configObj.updateUrl = updateUrl;
  }
  if (rawUpdateMsgProvided !== undefined || prevConfig.update_message !== undefined) {
    configObj.update_message = updateMessage;
    configObj.updateMessage = updateMessage;
  }
  if (rawEtaProvided !== undefined || prevConfig.maintenance_eta !== undefined) {
    configObj.maintenance_eta = maintenanceEta;
    configObj.maintenanceEta = maintenanceEta;
  }
  if (rawMaintStartProvided !== undefined || prevConfig.maintenance_start_at !== undefined) {
    configObj.maintenance_start_at = maintenanceStartAt;
    configObj.maintenanceStartAt = maintenanceStartAt;
  }
  if (rawMaintEndProvided !== undefined || prevConfig.maintenance_end_at !== undefined) {
    configObj.maintenance_end_at = maintenanceEndAt;
    configObj.maintenanceEndAt = maintenanceEndAt;
  }
  if (rawBannerTypeProvided !== undefined || prevConfig.maintenance_banner_type !== undefined) {
    configObj.maintenance_banner_type = maintenanceBannerType;
    configObj.maintenanceBannerType = maintenanceBannerType;
  }
  if (rawTimerStyleProvided !== undefined || prevConfig.maintenance_timer_style !== undefined || prevConfig.maintenanceTimerStyle !== undefined) {
    configObj.maintenance_timer_style = maintenanceTimerStyle;
    configObj.maintenanceTimerStyle = maintenanceTimerStyle;
  }
  if (rawAdminBypassProvided !== undefined || prevConfig.maintenance_admin_bypass !== undefined) {
    configObj.maintenance_admin_bypass = maintenanceAdminBypass;
    configObj.maintenanceAdminBypass = maintenanceAdminBypass;
  }
  if (rawMaintAvatarProvided !== undefined || prevConfig.maintenance_avatar_url !== undefined || prevConfig.maintenanceAvatarUrl !== undefined) {
    configObj.maintenance_avatar_url = maintenanceAvatarUrl;
    configObj.maintenanceAvatarUrl = maintenanceAvatarUrl;
  }
  if (rawMaintAvatarEmojiProvided !== undefined || rawMaintAvatarPoolProvided !== undefined || prevConfig.maintenance_avatar_emoji !== undefined || prevConfig.maintenanceAvatarEmoji !== undefined) {
    configObj.maintenance_avatar_emoji = maintenanceAvatarEmoji;
    configObj.maintenanceAvatarEmoji = maintenanceAvatarEmoji;
  }
  if (rawMaintAvatarPoolProvided !== undefined || rawMaintAvatarEmojiProvided !== undefined || prevConfig.maintenance_avatar_pool !== undefined || prevConfig.maintenanceAvatarPool !== undefined) {
    configObj.maintenance_avatar_pool = maintenanceAvatarPool;
    configObj.maintenanceAvatarPool = maintenanceAvatarPool;
  }
  if (rawEnabledProvided !== undefined || prevConfig.ai_enabled_providers !== undefined) {
    configObj.ai_enabled_providers = aiEnabledProviders;
    configObj.aiEnabledProviders = aiEnabledProviders;
  }
  if (rawOrderProvided !== undefined || prevConfig.ai_failover_order !== undefined) {
    configObj.ai_failover_order = aiFailoverOrder;
    configObj.aiFailoverOrder = aiFailoverOrder;
  }
  if (rawTimeoutProvided !== undefined || prevConfig.ai_timeout_ms !== undefined) {
    configObj.ai_timeout_ms = aiTimeoutMs;
    configObj.aiTimeoutMs = aiTimeoutMs;
  }
  if (rawChNameProvided !== undefined || prevConfig.announcement_channel_name !== undefined) {
    configObj.announcement_channel_name = announcementChannelName;
  }
  if (rawChAvatarProvided !== undefined || prevConfig.announcement_channel_avatar_url !== undefined) {
    configObj.announcement_channel_avatar_url = announcementChannelAvatarUrl;
  }
  if (rawTgChannelProvided !== undefined || prevConfig.official_telegram_channel_username !== undefined || prevConfig.officialTelegramChannelUsername !== undefined) {
    configObj.official_telegram_channel_username = officialTelegramChannelUsername;
    configObj.officialTelegramChannelUsername = officialTelegramChannelUsername;
  }
  if (rawTgSupportProvided !== undefined || prevConfig.official_telegram_support_username !== undefined || prevConfig.officialTelegramSupportUsername !== undefined) {
    configObj.official_telegram_support_username = officialTelegramSupportUsername;
    configObj.officialTelegramSupportUsername = officialTelegramSupportUsername;
  }
  if (rawLbThemeProvided !== undefined || prevConfig.leaderboard_theme !== undefined || prevConfig.leaderboardTheme !== undefined) {
    configObj.leaderboard_theme = leaderboardTheme;
    configObj.leaderboardTheme = leaderboardTheme;
  }

  const patch: Record<string, any> = {};
  if (rawVerProvided !== undefined && rawVerProvided !== null) {
    patch.minimum_supported_version_code = minVersion;
  }
  if (rawLatestVerProvided !== undefined && rawLatestVerProvided !== null) {
    patch.latest_version_code = latestVersion;
    patch.latestVersionCode = latestVersion;
  }
  if (rawUpdateUrlProvided !== undefined && rawUpdateUrlProvided !== null) {
    patch.update_url = updateUrl;
    patch.updateUrl = updateUrl;
  }
  if (rawUpdateMsgProvided !== undefined && rawUpdateMsgProvided !== null) {
    patch.update_message = updateMessage;
    patch.updateMessage = updateMessage;
  }
  if (rawMaintModeProvided !== undefined && rawMaintModeProvided !== null) {
    patch.maintenance_mode = maintenanceMode;
  }
  if (rawMaintMsgProvided !== undefined && rawMaintMsgProvided !== null) {
    patch.maintenance_message = maintenanceMessage;
  }
  if (rawEtaProvided !== undefined && rawEtaProvided !== null) {
    patch.maintenance_eta = maintenanceEta;
    patch.maintenanceEta = maintenanceEta;
  }
  if (rawMaintStartProvided !== undefined && rawMaintStartProvided !== null) {
    patch.maintenance_start_at = maintenanceStartAt;
    patch.maintenanceStartAt = maintenanceStartAt;
  }
  if (rawMaintEndProvided !== undefined && rawMaintEndProvided !== null) {
    patch.maintenance_end_at = maintenanceEndAt;
    patch.maintenanceEndAt = maintenanceEndAt;
  }
  if (rawBannerTypeProvided !== undefined && rawBannerTypeProvided !== null) {
    patch.maintenance_banner_type = maintenanceBannerType;
    patch.maintenanceBannerType = maintenanceBannerType;
  }
  if (rawTimerStyleProvided !== undefined && rawTimerStyleProvided !== null) {
    patch.maintenance_timer_style = maintenanceTimerStyle;
    patch.maintenanceTimerStyle = maintenanceTimerStyle;
  }
  if (rawAdminBypassProvided !== undefined && rawAdminBypassProvided !== null) {
    patch.maintenance_admin_bypass = maintenanceAdminBypass;
    patch.maintenanceAdminBypass = maintenanceAdminBypass;
  }
  if (rawMaintAvatarProvided !== undefined && rawMaintAvatarProvided !== null) {
    patch.maintenance_avatar_url = maintenanceAvatarUrl;
    patch.maintenanceAvatarUrl = maintenanceAvatarUrl;
  }
  if (rawMaintAvatarEmojiProvided !== undefined && rawMaintAvatarEmojiProvided !== null) {
    patch.maintenance_avatar_emoji = maintenanceAvatarEmoji;
    patch.maintenanceAvatarEmoji = maintenanceAvatarEmoji;
  }
  if (rawMaintAvatarPoolProvided !== undefined && rawMaintAvatarPoolProvided !== null) {
    patch.maintenance_avatar_pool = maintenanceAvatarPool;
    patch.maintenanceAvatarPool = maintenanceAvatarPool;
    if (rawMaintAvatarEmojiProvided === undefined || rawMaintAvatarEmojiProvided === null) {
      patch.maintenance_avatar_emoji = maintenanceAvatarEmoji;
      patch.maintenanceAvatarEmoji = maintenanceAvatarEmoji;
    }
  } else if (rawMaintAvatarEmojiProvided !== undefined && rawMaintAvatarEmojiProvided !== null) {
    patch.maintenance_avatar_pool = maintenanceAvatarPool;
    patch.maintenanceAvatarPool = maintenanceAvatarPool;
  }
  if (rawPubProvided !== undefined && rawPubProvided !== null) {
    patch.default_publish_mode = defaultPublishMode;
  }
  if (rawChNameProvided !== undefined && rawChNameProvided !== null) {
    patch.announcement_channel_name = announcementChannelName;
  }
  if (rawChAvatarProvided !== undefined && rawChAvatarProvided !== null) {
    patch.announcement_channel_avatar_url = announcementChannelAvatarUrl;
  }
  if (rawTgChannelProvided !== undefined && rawTgChannelProvided !== null) {
    patch.official_telegram_channel_username = officialTelegramChannelUsername;
    patch.officialTelegramChannelUsername = officialTelegramChannelUsername;
  }
  if (rawTgSupportProvided !== undefined && rawTgSupportProvided !== null) {
    patch.official_telegram_support_username = officialTelegramSupportUsername;
    patch.officialTelegramSupportUsername = officialTelegramSupportUsername;
  }
  if (rawAiProviderProvided !== undefined && rawAiProviderProvided !== null) {
    patch.ai_provider = aiProvider;
    patch.aiProvider = aiProvider;
  }
  if (rawAiModelProvided !== undefined && rawAiModelProvided !== null) {
    patch.ai_model = aiModel;
    patch.aiModel = aiModel;
  }
  if (rawEnabledProvided !== undefined && rawEnabledProvided !== null) {
    patch.ai_enabled_providers = aiEnabledProviders;
    patch.aiEnabledProviders = aiEnabledProviders;
  }
  if (rawOrderProvided !== undefined && rawOrderProvided !== null) {
    patch.ai_failover_order = aiFailoverOrder;
    patch.aiFailoverOrder = aiFailoverOrder;
  }
  if (rawTimeoutProvided !== undefined && rawTimeoutProvided !== null) {
    patch.ai_timeout_ms = aiTimeoutMs;
    patch.aiTimeoutMs = aiTimeoutMs;
  }
  if (rawLbThemeProvided !== undefined) {
    patch.leaderboard_theme = leaderboardTheme;
    patch.leaderboardTheme = leaderboardTheme;
  }

  const prevNorm = normalizeAppConfigObject(prevConfig);
  const diffEntries: string[] = [];
  const pushDiff = (label: string, beforeVal: unknown, afterVal: unknown) => {
    const b = String(beforeVal ?? "");
    const a = String(afterVal ?? "");
    if (b !== a) diffEntries.push(`${label}: ${b || "(empty)"} -> ${a || "(empty)"}`);
  };
  pushDiff("maintenanceMode", prevNorm.maintenanceMode, maintenanceMode);
  pushDiff("maintenanceMessage", prevNorm.maintenanceMessage, maintenanceMessage);
  pushDiff("maintenanceEta", prevNorm.maintenanceEta, maintenanceEta);
  pushDiff("maintenanceBannerType", prevNorm.maintenanceBannerType, maintenanceBannerType);
  pushDiff("maintenanceTimerStyle", prevNorm.maintenanceTimerStyle, maintenanceTimerStyle);
  pushDiff("maintenanceAdminBypass", prevNorm.maintenanceAdminBypass, maintenanceAdminBypass);
  pushDiff("minVersion", prevNorm.minSupportedVersionCode, minVersion);
  pushDiff("latestVersion", prevNorm.latestVersionCode, latestVersion);
  pushDiff("updateUrl", prevNorm.updateUrl, updateUrl);
  pushDiff("defaultPublishMode", prevNorm.defaultPublishMode, defaultPublishMode);
  pushDiff("aiProvider", prevNorm.aiProvider, aiProvider);
  pushDiff("aiModel", prevNorm.aiModel, aiModel);
  pushDiff("aiTimeoutMs", prevNorm.aiTimeoutMs, aiTimeoutMs);
  pushDiff("aiFailoverOrder", prevNorm.aiFailoverOrder.join(">"), aiFailoverOrder.join(">"));
  pushDiff("telegramChannel", prevNorm.officialTelegramChannelUsername, officialTelegramChannelUsername);
  pushDiff("telegramSupport", prevNorm.officialTelegramSupportUsername, officialTelegramSupportUsername);

  try {
    const user = c.get("user");
    const now = Date.now();
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(JSON.stringify(configObj), now, user?.email || "admin", JSON.stringify(patch));

    const actionType = Boolean(prevConfig.maintenance_mode) !== maintenanceMode ? "MAINTENANCE_TOGGLED" : "CONFIG_UPDATED";
    const diffSummary = diffEntries.length > 0 ? diffEntries.join("; ") : "Saved configuration";
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType,
      description: `Config updated (${diffSummary})`.slice(0, 500),
      targetType: "app_content",
      targetId: "app_config",
      metadata: {
        changes: diffEntries.slice(0, 12),
        maintenanceMode,
        minVersion,
        latestVersion,
        defaultPublishMode,
        aiProvider,
        aiModel,
        aiTimeoutMs,
        updatedBy: user?.email || "admin",
        updatedAt: now,
      },
    });

    await runBatch(db, [saveStmt, auditStmt]);
    await purgeEdgeCache(
      c,
      rawLbThemeProvided !== undefined ? ["/api/app-config", "/api/leaderboard"] : ["/api/app-config"]
    );

    const saved = await db.prepare("SELECT body FROM app_content WHERE id = 'app_config'").first<{ body: string }>();
    if (!saved) throw new Error("Configuration readback unavailable");
    return c.json({ success: true, data: JSON.parse(saved.body) });
  } catch (err: any) {
    console.error("[admin/config] save failed:", err);
    return adminError(c, 500, "CONFIG_SAVE_FAILED", "Unable to save configuration");
  }
}

adminConfigRoutes.put("/config", requirePermission("manage_config_maintenance"), handleUpdateAppConfig);
adminConfigRoutes.put("/app-config", requirePermission("manage_config_maintenance"), handleUpdateAppConfig);

// POST /api/admin/leaderboard-theme - Update global leaderboard theme and/or apply to all or selected exams
adminConfigRoutes.post("/leaderboard-theme", requirePermission("manage_config_maintenance"), async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return adminError(c, 400, "INVALID_LEADERBOARD_THEME", "Provide leaderboard theme settings");
  }

  const rawTheme = body.leaderboardTheme ?? body.leaderboard_theme ?? body;
  const leaderboardTheme = normalizeLeaderboardTheme(rawTheme);
  const applyToAllExams = body.applyToAllExams === true;
  const hasExamIds = body.examIds !== undefined;
  let selectedExamIds: string[] = [];
  if (hasExamIds) {
    if (!Array.isArray(body.examIds)) {
      return adminError(c, 400, "INVALID_EXAM_IDS", "examIds must be an array of exam IDs");
    }
    const dedup = new Set<string>();
    for (const rawId of body.examIds) {
      if (typeof rawId === "string" && rawId.trim().length > 0 && rawId.trim().length <= 128) {
        dedup.add(rawId.trim());
        if (dedup.size >= 200) break;
      }
    }
    selectedExamIds = Array.from(dedup);
    if (!applyToAllExams && selectedExamIds.length === 0) {
      return adminError(c, 400, "INVALID_EXAM_IDS", "Select at least one exam");
    }
  }
  const updateGlobal = body.updateGlobal !== undefined ? body.updateGlobal === true : (!hasExamIds || applyToAllExams);

  try {
    const stmts: any[] = [];
    if (updateGlobal) {
      const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
      const updated = normalizeAppConfigObject({
        ...prev,
        leaderboard_theme: leaderboardTheme,
        leaderboardTheme,
      });
      const patch = {
        leaderboard_theme: leaderboardTheme,
        leaderboardTheme,
      };
      const now = Date.now();
      const saveStmt = db
        .prepare(
          "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
        )
        .bind(JSON.stringify(updated), now, user?.email || "admin", JSON.stringify(patch));
      stmts.push(saveStmt);
    }

    if (applyToAllExams) {
      stmts.push(db.prepare("UPDATE exams SET leaderboard_theme = ''"));
    } else if (selectedExamIds.length > 0) {
      const serialized = hasCustomLeaderboardTheme(leaderboardTheme) ? JSON.stringify(leaderboardTheme) : "";
      const placeholders = selectedExamIds.map(() => "?").join(", ");
      stmts.push(
        db
          .prepare(`UPDATE exams SET leaderboard_theme = ? WHERE id IN (${placeholders})`)
          .bind(serialized, ...selectedExamIds)
      );
    }

    const description = applyToAllExams
      ? "Updated global leaderboard theme and applied to all exams"
      : selectedExamIds.length > 0
        ? `Applied leaderboard theme to ${selectedExamIds.length} selected exam(s)`
        : "Updated global leaderboard theme";
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "LEADERBOARD_THEME_UPDATED",
      description,
      targetType: selectedExamIds.length > 0 && !updateGlobal ? "exam" : "app_content",
      targetId: selectedExamIds.length > 0 && !updateGlobal ? selectedExamIds[0] : "app_config",
      metadata: {
        leaderboardTheme,
        hasCustom: hasCustomLeaderboardTheme(leaderboardTheme),
        applyToAllExams,
        updateGlobal,
        examIds: selectedExamIds,
      },
    });
    stmts.push(auditStmt);

    await runBatch(db, stmts);
    await purgeEdgeCache(c, ["/api/app-config", "/api/exams", "/api/leaderboard"]);
    return c.json({
      success: true,
      data: {
        leaderboardTheme,
        applyToAllExams,
        updateGlobal,
        examIds: selectedExamIds,
      },
    });
  } catch (err: any) {
    console.error("[admin/leaderboard-theme] save failed:", err);
    return adminError(c, 500, "LEADERBOARD_THEME_SAVE_FAILED", "Unable to save leaderboard theme");
  }
});

// PUT /api/admin/announcement-channel - Update Home Announcements Channel display name
adminConfigRoutes.put("/announcement-channel", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  if (!(await requireAnnouncementChannelEditor(db, user?.email, c.env))) {
    return adminError(c, 403, "MISSING_PERMISSION", "Missing send_broadcasts or config permission");
  }
  const body = await c.req.json().catch(() => null);
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return adminError(c, 400, "INVALID_CHANNEL_PAYLOAD", "Provide channel settings");
  }
  const rawName = body.announcementChannelName ?? body.announcement_channel_name ?? body.name;
  if (typeof rawName !== "string" || rawName.trim().length > 60) {
    return adminError(c, 400, "INVALID_CHANNEL_NAME", "Channel name must be a string up to 60 characters");
  }
  const name = rawName.trim() || "Announcements";
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const updated = normalizeAppConfigObject({ ...prev, announcement_channel_name: name });
  const patch = { announcement_channel_name: name, announcementChannelName: name };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ANNOUNCEMENT_CHANNEL_UPDATED",
    description: `Renamed Announcements channel to '${name}'`,
    targetType: "app_content",
    targetId: "app_config",
    metadata: { announcementChannelName: name },
  });
  await runBatch(db, [saveStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/app-config"]);
  return c.json({ success: true, data: updated });
});

interface ConfigAvatarTarget {
  storagePrefix: string;
  proxyPath: string;
  urlSnake: "announcement_channel_avatar_url" | "maintenance_avatar_url";
  urlCamel: "announcementChannelAvatarUrl" | "maintenanceAvatarUrl";
  emojiSnake: "announcement_channel_avatar_emoji" | "maintenance_avatar_emoji";
  emojiCamel: "announcementChannelAvatarEmoji" | "maintenanceAvatarEmoji";
  auditUpdateAction: string;
  auditDeleteAction: string;
  label: string;
}

const ANNOUNCEMENT_AVATAR_TARGET: ConfigAvatarTarget = {
  storagePrefix: "channel-avatars/",
  proxyPath: "/api/announcement-channel/avatar",
  urlSnake: "announcement_channel_avatar_url",
  urlCamel: "announcementChannelAvatarUrl",
  emojiSnake: "announcement_channel_avatar_emoji",
  emojiCamel: "announcementChannelAvatarEmoji",
  auditUpdateAction: "ANNOUNCEMENT_CHANNEL_AVATAR_UPDATED",
  auditDeleteAction: "ANNOUNCEMENT_CHANNEL_AVATAR_DELETED",
  label: "Announcements channel",
};

const MAINTENANCE_AVATAR_TARGET: ConfigAvatarTarget = {
  storagePrefix: "maintenance-avatars/",
  proxyPath: "/api/maintenance/avatar",
  urlSnake: "maintenance_avatar_url",
  urlCamel: "maintenanceAvatarUrl",
  emojiSnake: "maintenance_avatar_emoji",
  emojiCamel: "maintenanceAvatarEmoji",
  auditUpdateAction: "MAINTENANCE_AVATAR_UPDATED",
  auditDeleteAction: "MAINTENANCE_AVATAR_DELETED",
  label: "Maintenance screen",
};

async function handleConfigAvatarUpload(c: Context<AdminAppEnv>, target: ConfigAvatarTarget) {
  const user = c.get("user");
  const db = c.env.DB;
  const parsed = await parseAvatarUploadPayload(c);
  if (parsed.error) {
    return adminError(c, 400, "INVALID_AVATAR_UPLOAD", parsed.error);
  }
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const prevAvatarUrl = prev[target.urlCamel] || "";
  const oldKey = extractStorageAvatarKey(prevAvatarUrl, target.storagePrefix);
  const storage = new AssetStorage(c.env);

  if (parsed.imageBytes === null) {
    const emojiRaw = extractAvatarEmojiFromRequest(c, parsed.parsedBody);
    if (!emojiRaw) {
      return adminError(c, 400, "AVATAR_PAYLOAD_REQUIRED", "Provide an avatar image file, base64 payload, or avatarEmoji");
    }
    const preserveAvatarUrl = parsed.parsedBody?.preserveAvatarUrl === true;
    const nextAvatarUrl = preserveAvatarUrl ? prevAvatarUrl : "";
    const extraTargetPatch: Record<string, any> = {};
    if (target === MAINTENANCE_AVATAR_TARGET) {
      const appendToPool = parsed.parsedBody?.appendToPool === true;
      const nextPool = appendToPool
        ? normalizeMaintenanceAvatarPool([...(prev.maintenanceAvatarPool || []), emojiRaw])
        : normalizeMaintenanceAvatarPool([emojiRaw]);
      extraTargetPatch.maintenance_avatar_pool = nextPool;
      extraTargetPatch.maintenanceAvatarPool = nextPool;
    }
    const updated = normalizeAppConfigObject({
      ...prev,
      [target.urlSnake]: nextAvatarUrl,
      [target.emojiSnake]: emojiRaw,
      ...extraTargetPatch,
    });
    const patch: Record<string, any> = {
      [target.urlSnake]: nextAvatarUrl,
      [target.urlCamel]: nextAvatarUrl,
      [target.emojiSnake]: emojiRaw,
      [target.emojiCamel]: emojiRaw,
      ...extraTargetPatch,
    };
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: target.auditUpdateAction,
      description: `Updated ${target.label} emoji avatar`,
      targetType: "app_content",
      targetId: "app_config",
      metadata: { mode: "emoji", avatarEmoji: emojiRaw, preserveAvatarUrl },
    });
    await runBatch(db, [saveStmt, auditStmt]);
    if (oldKey && !preserveAvatarUrl) {
      try {
        await storage.deleteFiles([oldKey]);
      } catch {}
    }
    await purgeEdgeCache(c, ["/api/app-config"]);
    return c.json({ success: true, data: updated });
  }

  const detected = detectAvatarImage(parsed.imageBytes, parsed.declaredMime);
  if (!detected) {
    return adminError(c, 400, "UNSUPPORTED_AVATAR_FORMAT", "Supported avatar formats: JPEG, PNG, WebP, GIF (max 5MB)");
  }

  const storagePath = `${target.storagePrefix}${crypto.randomUUID()}.${detected.ext}`;
  const storedLocation = await storage.uploadFile(storagePath, parsed.imageBytes, detected.mime);
  const avatarUrl = buildAvatarProxyUrl(target.proxyPath, storagePath, storedLocation);
  const headerEmoji = extractAvatarEmojiFromRequest(c, parsed.parsedBody);

  const extraImgPatch: Record<string, any> =
    target === MAINTENANCE_AVATAR_TARGET
      ? {
          maintenance_avatar_pool: headerEmoji ? normalizeMaintenanceAvatarPool([headerEmoji]) : [],
          maintenanceAvatarPool: headerEmoji ? normalizeMaintenanceAvatarPool([headerEmoji]) : [],
        }
      : {};
  const updated = normalizeAppConfigObject({
    ...prev,
    [target.urlSnake]: avatarUrl,
    [target.emojiSnake]: headerEmoji,
    ...extraImgPatch,
  });
  const patch: Record<string, any> = {
    [target.urlSnake]: avatarUrl,
    [target.urlCamel]: avatarUrl,
    [target.emojiSnake]: headerEmoji,
    [target.emojiCamel]: headerEmoji,
    ...extraImgPatch,
  };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: target.auditUpdateAction,
    description: `Updated ${target.label} avatar (${detected.ext.toUpperCase()})`,
    targetType: "app_content",
    targetId: "app_config",
    metadata: { mime: detected.mime },
  });
  try {
    await runBatch(db, [saveStmt, auditStmt]);
  } catch (err) {
    console.error(`[admin/${target.storagePrefix}] persist failed:`, err);
    try {
      await storage.deleteFiles([storagePath]);
    } catch {}
    return adminError(c, 409, "AVATAR_SAVE_CONFLICT", "Could not save avatar; please retry");
  }
  if (oldKey && oldKey !== storagePath) {
    try {
      await storage.deleteFiles([oldKey]);
    } catch {}
  }
  await purgeEdgeCache(c, ["/api/app-config"]);
  return c.json({ success: true, data: updated });
}

async function handleConfigAvatarDelete(c: Context<AdminAppEnv>, target: ConfigAvatarTarget) {
  const user = c.get("user");
  const db = c.env.DB;
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const oldKey = extractStorageAvatarKey(prev[target.urlCamel] || "", target.storagePrefix);
  const extraDelPatch: Record<string, any> =
    target === MAINTENANCE_AVATAR_TARGET
      ? { maintenance_avatar_pool: [], maintenanceAvatarPool: [] }
      : {};
  const updated = normalizeAppConfigObject({
    ...prev,
    [target.urlSnake]: "",
    [target.emojiSnake]: "",
    ...extraDelPatch,
  });
  const patch: Record<string, any> = {
    [target.urlSnake]: "",
    [target.urlCamel]: "",
    [target.emojiSnake]: "",
    [target.emojiCamel]: "",
    ...extraDelPatch,
  };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: target.auditDeleteAction,
    description: `Cleared ${target.label} avatar`,
    targetType: "app_content",
    targetId: "app_config",
  });
  await runBatch(db, [saveStmt, auditStmt]);
  await purgeEdgeCache(c, ["/api/app-config"]);
  if (oldKey) {
    try {
      await new AssetStorage(c.env).deleteFiles([oldKey]);
    } catch {}
  }
  return c.json({ success: true, data: updated });
}

// POST /api/admin/announcement-channel/avatar - Upload Home Announcements Channel circular avatar
adminConfigRoutes.post("/announcement-channel/avatar", async (c) => {
  const user = c.get("user");
  if (!(await requireAnnouncementChannelEditor(c.env.DB, user?.email, c.env))) {
    return adminError(c, 403, "MISSING_PERMISSION", "Missing send_broadcasts or config permission");
  }
  return handleConfigAvatarUpload(c, ANNOUNCEMENT_AVATAR_TARGET);
});

// DELETE /api/admin/announcement-channel/avatar - Clear Home Announcements Channel avatar
adminConfigRoutes.delete("/announcement-channel/avatar", async (c) => {
  const user = c.get("user");
  if (!(await requireAnnouncementChannelEditor(c.env.DB, user?.email, c.env))) {
    return adminError(c, 403, "MISSING_PERMISSION", "Missing send_broadcasts or config permission");
  }
  return handleConfigAvatarDelete(c, ANNOUNCEMENT_AVATAR_TARGET);
});

// POST /api/admin/app-config/maintenance-avatar - Upload Maintenance visual (photo/emoji/sticker)
adminConfigRoutes.post("/app-config/maintenance-avatar", requirePermission("manage_config_maintenance"), async (c) => {
  return handleConfigAvatarUpload(c, MAINTENANCE_AVATAR_TARGET);
});

// DELETE /api/admin/app-config/maintenance-avatar - Clear Maintenance visual back to default Lottie
adminConfigRoutes.delete("/app-config/maintenance-avatar", requirePermission("manage_config_maintenance"), async (c) => {
  return handleConfigAvatarDelete(c, MAINTENANCE_AVATAR_TARGET);
});

// GET /api/admin/floating-link
adminConfigRoutes.get("/floating-link", requirePermission("manage_content"), async (c) => {
  const db = c.env.DB;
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
    console.error("[admin/floating-link] load failed:", err);
    return adminError(c, 500, "FLOATING_LINK_LOAD_FAILED", "Unable to load floating link");
  }
});

// PUT /api/admin/floating-link
adminConfigRoutes.put("/floating-link", requirePermission("manage_content"), async (c) => {
  const body = await c.req.json().catch(() => ({}));
  const db = c.env.DB;
  let existingUrl = "";
  let existingX: number | null = null;
  let existingY: number | null = null;
  try {
    const existingRow = await db.prepare("SELECT body FROM app_content WHERE id = 'floating_link'").first<{ body: string }>();
    if (existingRow?.body) {
      const trimmed = existingRow.body.trim();
      if (trimmed.startsWith("{")) {
        try {
          const parsed = JSON.parse(trimmed);
          existingUrl = typeof parsed.url === "string" ? parsed.url.trim() : "";
          existingX = typeof parsed.x === "number" && !isNaN(parsed.x) ? parsed.x : null;
          existingY = typeof parsed.y === "number" && !isNaN(parsed.y) ? parsed.y : null;
        } catch {
          existingUrl = trimmed;
        }
      } else {
        existingUrl = trimmed;
      }
    }
  } catch {}

  let rawUrl = body.url !== undefined ? String(body.url).trim() : body.link !== undefined ? String(body.link).trim() : existingUrl;
  if (rawUrl && !rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
    rawUrl = `https://${rawUrl}`;
  }
  const validation = validateFloatingLinkUrl(rawUrl);
  if (!validation.valid) {
    return adminError(c, 400, "INVALID_FLOATING_LINK", validation.error || "Invalid URL");
  }

  let newX: number | null = existingX;
  if (typeof body.x === "number" && !isNaN(body.x)) {
    newX = Math.max(0, Math.min(1, body.x));
  } else if (body.x === null) {
    newX = null;
  }

  let newY: number | null = existingY;
  if (typeof body.y === "number" && !isNaN(body.y)) {
    newY = Math.max(0, Math.min(1, body.y));
  } else if (body.y === null) {
    newY = null;
  }

  const cleanUrl = validation.cleanUrl || "";
  if (!cleanUrl && newX === null && newY === null) {
    const user = c.get("user");
    const deleteStmt = db.prepare("DELETE FROM app_content WHERE id = 'floating_link'");
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "FLOATING_LINK_UPDATED",
      description: "Cleared floating link",
      targetType: "app_content",
      targetId: "floating_link",
    });
    await runBatch(db, [deleteStmt, auditStmt]);
    return c.json({ success: true, data: { url: "", x: null, y: null }, url: "", x: null, y: null });
  }

  const user = c.get("user");
  const updatedBy = user?.email || "admin";
  const now = Date.now();
  const payload = JSON.stringify({ url: cleanUrl, x: newX, y: newY });

  try {
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('floating_link', 'Floating Link', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = excluded.body, updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(payload, now, updatedBy);

    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "FLOATING_LINK_UPDATED",
      description: `Updated floating link to '${cleanUrl}'`,
      targetType: "app_content",
      targetId: "floating_link",
      metadata: { url: cleanUrl, x: newX, y: newY },
    });

    await runBatch(db, [saveStmt, auditStmt]);
    return c.json({ success: true, data: { url: cleanUrl, x: newX, y: newY }, url: cleanUrl, x: newX, y: newY });
  } catch (err: any) {
    console.error("[admin/floating-link] save failed:", err);
    return adminError(c, 500, "FLOATING_LINK_SAVE_FAILED", "Unable to save floating link");
  }
});

// POST /api/admin/ai-health - Test AI connection per provider or Gemini key slots (Rate-limited)
adminConfigRoutes.post("/ai-health", requirePermission("manage_questions"), async (c) => {
  const db = c.env.DB;
  const reqBody = await c.req.json().catch(() => ({})) as Record<string, unknown>;
  const targetProviderRaw = typeof reqBody?.provider === "string" ? reqBody.provider.trim().toLowerCase() : "";
  const overrideModel = typeof reqBody?.model === "string" ? reqBody.model.trim() : "";
  const reqTimeout = Number(reqBody?.timeoutMs);
  const timeoutMs =
    Number.isInteger(reqTimeout) && reqTimeout >= MIN_AI_TIMEOUT_MS && reqTimeout <= MAX_AI_TIMEOUT_MS
      ? reqTimeout
      : 12_000;

  const { limited, retryAfter } = await checkRateLimit(db, "rate:admin:ai-health", 4, 10);
  if (limited) {
    c.header("Retry-After", String(retryAfter));
    return adminError(c, 429, "AI_HEALTH_RATE_LIMITED", `AI health check rate limit exceeded. Please wait ${retryAfter}s before testing again.`);
  }

  if (targetProviderRaw && ["openrouter", "groq", "openai"].includes(targetProviderRaw)) {
    const provider = targetProviderRaw as Exclude<AiConcreteProviderName, "gemini">;
    const apiKey =
      provider === "openrouter"
        ? String(c.env.OPENROUTER_API_KEY || "").trim()
        : provider === "groq"
          ? String(c.env.GROQ_API_KEY || "").trim()
          : String(c.env.OPENAI_API_KEY || "").trim();
    const defaultModel =
      provider === "openrouter"
        ? "openrouter/free"
        : provider === "groq"
          ? "openai/gpt-oss-20b"
          : "gpt-4o-mini";
    const model = overrideModel || defaultModel;
    const testedAt = Date.now();
    if (!apiKey) {
      return c.json({
        success: true,
        data: {
          provider,
          model,
          ok: false,
          latencyMs: 0,
          providerStatus: "MISSING_SECRET",
          message: `Worker secret for ${provider} is not configured.`,
          testedAt,
        },
      });
    }
    const endpoint =
      provider === "openrouter"
        ? "https://openrouter.ai/api/v1/chat/completions"
        : provider === "groq"
          ? "https://api.groq.com/openai/v1/chat/completions"
          : "https://api.openai.com/v1/chat/completions";
    const start = Date.now();
    try {
      const headers: Record<string, string> = {
        "Content-Type": "application/json",
        Authorization: `Bearer ${apiKey}`,
      };
      if (provider === "openrouter") {
        headers["HTTP-Referer"] = "https://eve-mock-test.app";
        headers["X-Title"] = "Eve Mock Test Factory";
      }
      const res = await fetch(endpoint, {
        method: "POST",
        headers,
        body: JSON.stringify({
          model,
          messages: [{ role: "user", content: "Reply with OK" }],
          max_tokens: 4,
          temperature: 0,
        }),
        signal: AbortSignal.timeout(timeoutMs),
      });
      const latencyMs = Date.now() - start;
      if (res.ok) {
        return c.json({
          success: true,
          data: {
            provider,
            model,
            ok: true,
            latencyMs,
            providerStatus: "OK",
            message: "Connected",
            testedAt,
          },
        });
      }
      const errText = await res.text().catch(() => "");
      const safeErr = errText.split(apiKey).join("[REDACTED]").slice(0, 180);
      return c.json({
        success: true,
        data: {
          provider,
          model,
          ok: false,
          latencyMs,
          providerStatus: `HTTP_${res.status}`,
          message: safeErr || `Provider returned HTTP ${res.status}`,
          testedAt,
        },
      });
    } catch (err: any) {
      const latencyMs = Date.now() - start;
      return c.json({
        success: true,
        data: {
          provider,
          model,
          ok: false,
          latencyMs,
          providerStatus: "NETWORK_ERROR",
          message: String(err?.message || "Connection failed").slice(0, 140),
          testedAt,
        },
      });
    }
  }

  const candidateKeys = getGeminiApiKeys(c.env);
  const modelChain = getModelChain(c.env);
  const primaryModel = overrideModel || modelChain[0] || "gemini-3.5-flash-lite";
  const testedAt = Date.now();

  if (candidateKeys.length === 0) {
    return c.json({
      success: true,
      data: {
        provider: "gemini",
        model: primaryModel,
        ok: false,
        latencyMs: 0,
        providerStatus: "MISSING_SECRET",
        message: "GEMINI_API_KEY secret is not configured.",
        testedAt,
        primaryModel,
        workingModel: null,
        slots: [],
      },
    });
  }

  const slots: Array<{
    slot: string;
    ok: boolean;
    latencyMs: number;
    providerStatus: string;
    message: string;
  }> = [];

  let primaryWorked = false;

  for (let i = 0; i < candidateKeys.length; i++) {
    const key = candidateKeys[i];
    const slotLabel = `Key ${i + 1}`;
    const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(primaryModel)}:generateContent`;
    const start = Date.now();
    let ok = false;
    let latencyMs = 0;
    let providerStatus = "UNKNOWN";
    let message = "";

    try {
      const res = await fetch(endpoint, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-goog-api-key": key,
        },
        body: JSON.stringify({
          contents: [{ parts: [{ text: "ping" }] }],
        }),
        signal: AbortSignal.timeout(timeoutMs),
      });
      latencyMs = Date.now() - start;

      if (res.ok) {
        ok = true;
        providerStatus = "OK";
        message = "Healthy";
        primaryWorked = true;
      } else {
        const errText = await res.text();
        const classified = classifyGeminiError(res.status, errText, { keysToRedact: candidateKeys });
        providerStatus = classified.providerStatus || (res.status === 429 ? "RESOURCE_EXHAUSTED" : res.status === 404 ? "NOT_FOUND" : `HTTP_${res.status}`);
        message = classified.userFacingMessage;
      }
    } catch {
      latencyMs = Date.now() - start;
      providerStatus = "NETWORK_ERROR";
      message = "Network connection failed";
    }

    slots.push({
      slot: slotLabel,
      ok,
      latencyMs,
      providerStatus,
      message,
    });
    if (db) {
      await trackGeminiCall(db, ok).catch(() => {});
    }
  }

  let workingModel: string | null = null;
  if (primaryWorked) {
    workingModel = primaryModel;
  } else {
    fallbackSearch: for (let m = 1; m < modelChain.length; m++) {
      const testModel = modelChain[m];
      for (const key of candidateKeys) {
        try {
          const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(testModel)}:generateContent`;
          const res = await fetch(endpoint, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "x-goog-api-key": key,
            },
            body: JSON.stringify({
              contents: [{ parts: [{ text: "ping" }] }],
            }),
            signal: AbortSignal.timeout(timeoutMs),
          });
          if (res.ok) {
            workingModel = testModel;
            if (db) {
              await trackGeminiCall(db, true).catch(() => {});
            }
            break fallbackSearch;
          } else if (db) {
            await trackGeminiCall(db, false).catch(() => {});
          }
        } catch {
          if (db) {
            await trackGeminiCall(db, false).catch(() => {});
          }
        }
      }
    }
  }

  const firstSlot = slots[0];
  return c.json({
    success: true,
    data: {
      provider: "gemini",
      model: workingModel || primaryModel,
      ok: Boolean(workingModel),
      latencyMs: firstSlot ? firstSlot.latencyMs : 0,
      providerStatus: workingModel ? "OK" : (firstSlot ? firstSlot.providerStatus : "UNAVAILABLE"),
      message: workingModel ? "Connected" : (firstSlot ? firstSlot.message : "Gemini check failed"),
      testedAt,
      primaryModel,
      workingModel,
      slots,
    },
  });
});

// GET /api/admin/api-usage - Truthful server-side API usage & cost monitor metrics
adminConfigRoutes.get("/api-usage", requirePermission("view_analytics_logs"), async (c) => {
  const monthParam = c.req.query("month")?.trim();
  if (monthParam && !/^(\d{4})-(0[1-9]|1[0-2])$/.test(monthParam)) {
    return adminError(c, 400, "INVALID_MONTH_FORMAT", "Query parameter 'month' must be in YYYY-MM format");
  }

  try {
    const usage = await getMonthlyApiUsage(c.env.DB, monthParam);
    return c.json({ success: true, data: usage });
  } catch (err: any) {
    console.error("[admin/api-usage] query failed:", err);
    return adminError(c, 500, "API_USAGE_FAILED", "Failed to retrieve monthly API usage");
  }
});

// POST /api/admin/questions/reformat-explanation - Reformat question explanation with Gemini AI
adminConfigRoutes.post("/questions/reformat-explanation", requirePermission("manage_questions"), async (c) => {
  const user = c.get("user");
  const ip = c.req.header("cf-connecting-ip") || c.req.header("x-forwarded-for") || "unknown";

  const rl = await checkRateLimit(c.env.DB, `reformat:${user.uid || ip}`, 20, 60);
  if (rl.limited) {
    return adminError(c, 429, "REFORMAT_RATE_LIMITED", "Too many reformat requests. Please try again in a few moments.");
  }

  const rawBody = await c.req.json().catch(() => ({}));
  const validation = validateReformatInput(rawBody);
  if (!validation.valid || !validation.input) {
    return adminError(c, 400, "INVALID_REFORMAT_INPUT", validation.error || "Invalid reformat input");
  }

  try {
    const reformattedExplanation = await reformatExplanationWithAi(c.env, validation.input);
    return c.json({
      success: true,
      data: { reformattedExplanation },
    });
  } catch (err: any) {
    console.error("[admin/questions/reformat-explanation] failed:", err);
    const rawStatus = Number(err?.statusCode);
    const status = (rawStatus === 400 || rawStatus === 429 || rawStatus === 502 || rawStatus === 503 ? rawStatus : 502) as
      | 400
      | 429
      | 502
      | 503;
    const code = err?.code || "REFORMAT_FAILED";
    return adminError(
      c,
      status,
      code,
      err?.userFacingMessage || "AI reformat service is temporarily unavailable",
      { errorCode: code }
    );
  }
});
