// ============================================================================
// Admin Telegram Bot Webhook & Mini App Setup Route
// ============================================================================

import { Hono } from "hono";
import { isOwnerEmail } from "../../auth";
import { callTelegramBotApi } from "../../services/telegramAdminAlerts";
import { recordAdminAction } from "../../util/auditLog";
import { AdminAppEnv, adminError } from "./common";

export const adminTelegramRoutes = new Hono<AdminAppEnv>();

// POST /api/admin/telegram/setup-webhook - One-time Owner registration of Telegram Bot webhook & Mini App menu button
adminTelegramRoutes.post("/telegram/setup-webhook", async (c) => {
  const user = c.get("user");
  if (!isOwnerEmail(user?.email, c.env)) {
    return adminError(c, 403, "OWNER_REQUIRED", "Forbidden: Owner access required");
  }
  const token = String(c.env.TELEGRAM_BOT_TOKEN || "").trim();
  if (!token) {
    return adminError(c, 400, "TELEGRAM_BOT_TOKEN_MISSING", "TELEGRAM_BOT_TOKEN is not configured");
  }

  const body = await c.req.json().catch(() => ({}));
  const reqOrigin = new URL(c.req.url).origin;
  const customBaseUrl = typeof body?.baseUrl === "string" ? body.baseUrl.trim().replace(/\/+$/, "") : "";
  const origin = customBaseUrl && customBaseUrl.startsWith("https://") ? customBaseUrl : reqOrigin;
  const webhookUrl = `${origin}/api/telegram/webhook`;
  const miniAppUrl = `${origin}/admin-miniapp`;
  const secretToken = String(c.env.TELEGRAM_WEBHOOK_SECRET || "").trim();

  const webhookResult = await callTelegramBotApi(c.env, "setWebhook", {
    url: webhookUrl,
    ...(secretToken ? { secret_token: secretToken } : {}),
    allowed_updates: ["message", "callback_query"],
  });

  if (!webhookResult || webhookResult.ok !== true) {
    return adminError(c, 502, "TELEGRAM_SETWEBHOOK_FAILED", "Telegram setWebhook API call failed", {
      telegramResponse: webhookResult,
    });
  }

  const [menuResult, commandsResult] = await Promise.all([
    callTelegramBotApi(c.env, "setChatMenuButton", {
      menu_button: {
        type: "web_app",
        text: "⚙️ Eve Admin",
        web_app: { url: miniAppUrl },
      },
    }),
    callTelegramBotApi(c.env, "setMyCommands", {
      commands: [
        { command: "admin", description: "Open Admin Control Center menu" },
        { command: "status", description: "Live stats & AI provider status" },
        { command: "generate", description: "AI generate draft test (/generate <exam>)" },
        { command: "assemble", description: "0ms assemble bank test (/assemble <exam>)" },
        { command: "model", description: "Set AI provider & model (/model <p> <m>)" },
        { command: "maintenance", description: "Toggle maintenance (/maintenance on|off)" },
        { command: "broadcast", description: "Send broadcast (/broadcast Title | Msg)" },
      ],
    }),
  ]);

  await recordAdminAction(c.env.DB, user, {
    actionType: "TELEGRAM_WEBHOOK_CONFIGURED",
    description: `Registered Telegram webhook (${webhookUrl}) and Mini App (${miniAppUrl})`,
    targetType: "system",
    targetId: "telegram_bot",
    metadata: { webhookUrl, miniAppUrl, hasSecretToken: Boolean(secretToken) },
  });

  return c.json({
    success: true,
    data: {
      webhookUrl,
      miniAppUrl,
      secretTokenConfigured: Boolean(secretToken),
      webhookResult,
      menuResult,
      commandsResult,
    },
  });
});
