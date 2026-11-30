// ============================================================================
// Admin Configuration, Channel Metadata, Floating Link, AI Health & Usage Routes
// ============================================================================

import { Hono } from "hono";
import { validateReformatInput, reformatExplanationWithAi } from "../../ai/explanationReformat";
import { classifyGeminiError, getGeminiApiKeys, getModelChain } from "../../ai/generator";
import { requirePermission } from "../../middleware/authMiddleware";
import { checkRateLimit } from "../../middleware/rateLimiter";
import { AssetStorage } from "../../storage";
import { normalizeAppConfigObject, readAppConfig, sanitizeTelegramAtUsername, VALID_AI_PROVIDERS } from "../../util/appConfig";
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

// PUT /api/admin/config - Update app configuration
adminConfigRoutes.put("/config", requirePermission("manage_config_maintenance"), async (c) => {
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

  // 1. Validate minimum_supported_version_code
  const rawVerProvided =
    body.minimum_supported_version_code !== undefined
      ? body.minimum_supported_version_code
      : body.minSupportedVersionCode;
  let minVersion = prevConfig.minimum_supported_version_code !== undefined ? Number(prevConfig.minimum_supported_version_code) : 1;
  if (rawVerProvided !== undefined && rawVerProvided !== null) {
    const v = Number(rawVerProvided);
    if (typeof rawVerProvided === "boolean" || !Number.isInteger(v) || isNaN(v) || v < 0) {
      return adminError(c, 400, "INVALID_MIN_VERSION", "minimum_supported_version_code must be a non-negative integer");
    }
    minVersion = v;
  }

  // 2. Validate maintenance_mode
  const rawMaintModeProvided =
    body.maintenance_mode !== undefined ? body.maintenance_mode : body.maintenanceMode;
  let maintenanceMode = prevConfig.maintenance_mode !== undefined ? Boolean(prevConfig.maintenance_mode) : false;
  if (rawMaintModeProvided !== undefined && rawMaintModeProvided !== null) {
    if (typeof rawMaintModeProvided !== "boolean") {
      return adminError(c, 400, "INVALID_MAINTENANCE_MODE", "maintenance_mode must be a boolean");
    }
    maintenanceMode = rawMaintModeProvided;
  }

  // 3. Validate maintenance_message
  const rawMaintMsgProvided =
    body.maintenance_message !== undefined ? body.maintenance_message : body.maintenanceMessage;
  let maintenanceMessage =
    prevConfig.maintenance_message !== undefined
      ? String(prevConfig.maintenance_message)
      : "Eve Mock Test is currently undergoing scheduled maintenance. Please check back shortly.";
  if (rawMaintMsgProvided !== undefined && rawMaintMsgProvided !== null) {
    if (typeof rawMaintMsgProvided !== "string" || rawMaintMsgProvided.length > 1000) {
      return adminError(c, 400, "INVALID_MAINTENANCE_MESSAGE", "maintenance_message must be a string up to 1000 characters");
    }
    maintenanceMessage = rawMaintMsgProvided.trim();
  }

  // 4. Validate default_publish_mode
  const rawPubProvided =
    body.default_publish_mode !== undefined ? body.default_publish_mode : body.defaultPublishMode;
  let defaultPublishMode = prevConfig.default_publish_mode || "paused";
  if (rawPubProvided !== undefined && rawPubProvided !== null) {
    const mode = String(rawPubProvided).trim().toLowerCase();
    if (mode !== "paused" && mode !== "live" && mode !== "draft") {
      return adminError(c, 400, "INVALID_PUBLISH_MODE", "default_publish_mode must be 'paused', 'live', or 'draft'");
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

  // 6. Validate optional Official Telegram Channel & Support usernames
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

  // 7. Validate AI Provider & Model settings
  const rawAiProviderProvided =
    body.ai_provider !== undefined ? body.ai_provider : body.aiProvider;
  let aiProvider = String(prevConfig.ai_provider ?? prevConfig.aiProvider ?? "auto")
    .trim()
    .toLowerCase();
  if (!(VALID_AI_PROVIDERS as readonly string[]).includes(aiProvider)) {
    aiProvider = "auto";
  }
  if (rawAiProviderProvided !== undefined && rawAiProviderProvided !== null) {
    if (typeof rawAiProviderProvided !== "string") {
      return adminError(c, 400, "INVALID_AI_PROVIDER", "aiProvider must be a string");
    }
    const candidate = rawAiProviderProvided.trim().toLowerCase();
    if (!(VALID_AI_PROVIDERS as readonly string[]).includes(candidate)) {
      return adminError(c, 400, "INVALID_AI_PROVIDER", `aiProvider must be one of: ${VALID_AI_PROVIDERS.join(", ")}`);
    }
    aiProvider = candidate;
  }

  const rawAiModelProvided =
    body.ai_model !== undefined ? body.ai_model : body.aiModel;
  let aiModel = String(prevConfig.ai_model ?? prevConfig.aiModel ?? "").trim();
  if (rawAiModelProvided !== undefined && rawAiModelProvided !== null) {
    if (typeof rawAiModelProvided !== "string" || rawAiModelProvided.trim().length > 160) {
      return adminError(c, 400, "INVALID_AI_MODEL", "aiModel must be a string up to 160 characters");
    }
    aiModel = rawAiModelProvided.trim();
  }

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
  if (rawChNameProvided !== undefined || prevConfig.announcement_channel_name !== undefined) {
    configObj.announcement_channel_name = announcementChannelName;
  }
  if (rawChAvatarProvided !== undefined || prevConfig.announcement_channel_avatar_url !== undefined) {
    configObj.announcement_channel_avatar_url = announcementChannelAvatarUrl;
  }
  if (rawTgChannelProvided !== undefined || prevConfig.official_telegram_channel_username !== undefined) {
    configObj.official_telegram_channel_username = officialTelegramChannelUsername;
  }
  if (rawTgSupportProvided !== undefined || prevConfig.official_telegram_support_username !== undefined) {
    configObj.official_telegram_support_username = officialTelegramSupportUsername;
  }

  const patch: Record<string, any> = {};
  if (rawVerProvided !== undefined && rawVerProvided !== null) {
    patch.minimum_supported_version_code = minVersion;
  }
  if (rawMaintModeProvided !== undefined && rawMaintModeProvided !== null) {
    patch.maintenance_mode = maintenanceMode;
  }
  if (rawMaintMsgProvided !== undefined && rawMaintMsgProvided !== null) {
    patch.maintenance_message = maintenanceMessage;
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
  }
  if (rawTgSupportProvided !== undefined && rawTgSupportProvided !== null) {
    patch.official_telegram_support_username = officialTelegramSupportUsername;
  }
  if (rawAiProviderProvided !== undefined && rawAiProviderProvided !== null) {
    patch.ai_provider = aiProvider;
    patch.aiProvider = aiProvider;
  }
  if (rawAiModelProvided !== undefined && rawAiModelProvided !== null) {
    patch.ai_model = aiModel;
    patch.aiModel = aiModel;
  }
  try {
    const user = c.get("user");
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(JSON.stringify(configObj), Date.now(), user?.email || "admin", JSON.stringify(patch));

    const actionType = Boolean(prevConfig.maintenance_mode) !== maintenanceMode ? "MAINTENANCE_TOGGLED" : "CONFIG_UPDATED";
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType,
      description: `Updated app configuration (maintenance=${maintenanceMode}, minVersion=${minVersion}, aiProvider=${aiProvider}, channel=${announcementChannelName})`,
      targetType: "app_content",
      targetId: "app_config",
      metadata: {
        maintenanceMode,
        minVersion,
        defaultPublishMode,
        aiProvider,
        aiModel,
        announcementChannelName,
        officialTelegramChannelUsername,
        officialTelegramSupportUsername,
      },
    });

    await runBatch(db, [saveStmt, auditStmt]);
    await purgeEdgeCache(c, ["/api/app-config"]);

    const saved = await db.prepare("SELECT body FROM app_content WHERE id = 'app_config'").first<{ body: string }>();
    if (!saved) throw new Error("Configuration readback unavailable");
    return c.json({ success: true, data: JSON.parse(saved.body) });
  } catch (err: any) {
    console.error("[admin/config] save failed:", err);
    return adminError(c, 500, "CONFIG_SAVE_FAILED", "Unable to save configuration");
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

// POST /api/admin/announcement-channel/avatar - Upload Home Announcements Channel circular avatar
adminConfigRoutes.post("/announcement-channel/avatar", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  if (!(await requireAnnouncementChannelEditor(db, user?.email, c.env))) {
    return adminError(c, 403, "MISSING_PERMISSION", "Missing send_broadcasts or config permission");
  }
  const parsed = await parseAvatarUploadPayload(c);
  if (parsed.error) {
    return adminError(c, 400, "INVALID_AVATAR_UPLOAD", parsed.error);
  }
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const oldKey = extractStorageAvatarKey(prev.announcementChannelAvatarUrl, "channel-avatars/");
  const storage = new AssetStorage(c.env);

  if (parsed.imageBytes === null) {
    const emojiRaw = extractAvatarEmojiFromRequest(c, parsed.parsedBody);
    if (!emojiRaw) {
      return adminError(c, 400, "AVATAR_PAYLOAD_REQUIRED", "Provide an avatar image file, base64 payload, or avatarEmoji");
    }
    const preserveAvatarUrl = parsed.parsedBody?.preserveAvatarUrl === true;
    const nextAvatarUrl = preserveAvatarUrl ? (prev.announcementChannelAvatarUrl || "") : "";
    const updated = normalizeAppConfigObject({
      ...prev,
      announcement_channel_avatar_url: nextAvatarUrl,
      announcement_channel_avatar_emoji: emojiRaw,
    });
    const patch = {
      announcement_channel_avatar_url: nextAvatarUrl,
      announcementChannelAvatarUrl: nextAvatarUrl,
      announcement_channel_avatar_emoji: emojiRaw,
      announcementChannelAvatarEmoji: emojiRaw,
    };
    const saveStmt = db
      .prepare(
        "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
      )
      .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
    const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
      actionType: "ANNOUNCEMENT_CHANNEL_AVATAR_UPDATED",
      description: "Updated Announcements channel emoji avatar",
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

  const storagePath = `channel-avatars/${crypto.randomUUID()}.${detected.ext}`;
  const storedLocation = await storage.uploadFile(storagePath, parsed.imageBytes, detected.mime);
  const avatarUrl = buildAvatarProxyUrl("/api/announcement-channel/avatar", storagePath, storedLocation);
  const headerEmoji = extractAvatarEmojiFromRequest(c, parsed.parsedBody);

  const updated = normalizeAppConfigObject({
    ...prev,
    announcement_channel_avatar_url: avatarUrl,
    announcement_channel_avatar_emoji: headerEmoji,
  });
  const patch = {
    announcement_channel_avatar_url: avatarUrl,
    announcementChannelAvatarUrl: avatarUrl,
    announcement_channel_avatar_emoji: headerEmoji,
    announcementChannelAvatarEmoji: headerEmoji,
  };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ANNOUNCEMENT_CHANNEL_AVATAR_UPDATED",
    description: `Updated Announcements channel avatar (${detected.ext.toUpperCase()})`,
    targetType: "app_content",
    targetId: "app_config",
    metadata: { mime: detected.mime },
  });
  try {
    await runBatch(db, [saveStmt, auditStmt]);
  } catch (err) {
    console.error("[admin/announcement-channel/avatar] persist failed:", err);
    try {
      await storage.deleteFiles([storagePath]);
    } catch {}
    return adminError(c, 409, "AVATAR_SAVE_CONFLICT", "Could not save channel avatar; please retry");
  }
  if (oldKey && oldKey !== storagePath) {
    try {
      await storage.deleteFiles([oldKey]);
    } catch {}
  }
  await purgeEdgeCache(c, ["/api/app-config"]);
  return c.json({ success: true, data: updated });
});

// DELETE /api/admin/announcement-channel/avatar - Clear Home Announcements Channel avatar
adminConfigRoutes.delete("/announcement-channel/avatar", async (c) => {
  const user = c.get("user");
  const db = c.env.DB;
  if (!(await requireAnnouncementChannelEditor(db, user?.email, c.env))) {
    return adminError(c, 403, "MISSING_PERMISSION", "Missing send_broadcasts or config permission");
  }
  const prev = await readAppConfig(db).catch(() => normalizeAppConfigObject({}));
  const oldKey = extractStorageAvatarKey(prev.announcementChannelAvatarUrl, "channel-avatars/");
  const updated = normalizeAppConfigObject({
    ...prev,
    announcement_channel_avatar_url: "",
    announcement_channel_avatar_emoji: "",
  });
  const patch = {
    announcement_channel_avatar_url: "",
    announcementChannelAvatarUrl: "",
    announcement_channel_avatar_emoji: "",
    announcementChannelAvatarEmoji: "",
  };
  const saveStmt = db
    .prepare(
      "INSERT INTO app_content (id, title, body, updated_at, updated_by) VALUES ('app_config', 'App Configuration', ?, ?, ?) ON CONFLICT(id) DO UPDATE SET body = json_patch(app_content.body, ?), updated_at = excluded.updated_at, updated_by = excluded.updated_by"
    )
    .bind(JSON.stringify(updated), Date.now(), user?.email || "admin", JSON.stringify(patch));
  const { stmt: auditStmt } = prepareAdminAuditLog(db, user, {
    actionType: "ANNOUNCEMENT_CHANNEL_AVATAR_DELETED",
    description: "Cleared Announcements channel avatar",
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

// POST /api/admin/ai-health - Test AI connection per key slot and model chain (Rate-limited: 1 call per 10s)
adminConfigRoutes.post("/ai-health", requirePermission("manage_questions"), async (c) => {
  const db = c.env.DB;
  const { limited, retryAfter } = await checkRateLimit(db, "rate:admin:ai-health", 1, 10);
  if (limited) {
    c.header("Retry-After", String(retryAfter));
    return adminError(c, 429, "AI_HEALTH_RATE_LIMITED", `AI health check rate limit exceeded. Please wait ${retryAfter}s before testing again.`);
  }

  const candidateKeys = getGeminiApiKeys(c.env);
  const modelChain = getModelChain(c.env);
  const primaryModel = modelChain[0] || "gemini-3.5-flash-lite";

  if (candidateKeys.length === 0) {
    return c.json({
      success: true,
      data: {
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

  return c.json({
    success: true,
    data: {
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
