// ============================================================================
// Admin Router Composition (Focused Domain Sub-Routers)
// ============================================================================

import { Hono } from "hono";
import { requireAdmin } from "../middleware/authMiddleware";
import { AdminAppEnv } from "./admin/common";
import { adminAnalyticsRoutes } from "./admin/adminAnalytics";
import { adminConfigRoutes } from "./admin/adminConfig";
import { adminDashboardRoutes } from "./admin/adminDashboard";
import { adminPremiumRoutes } from "./admin/adminPremium";
import { adminRolesRoutes } from "./admin/adminRoles";
import { adminTelegramRoutes } from "./admin/adminTelegram";
import { adminUsersRoutes } from "./admin/adminUsers";
import { adminExamsOverhaulRoutes } from "./admin/adminExamsOverhaul";
import { adminExamPresetsRoutes } from "./admin/adminExamPresets";
import { adminAiCopilotRoutes } from "./admin/adminAiCopilot";

export const adminRoutes = new Hono<AdminAppEnv>();

// All routes here strictly require admin authorization
adminRoutes.use("*", requireAdmin);

adminRoutes.route("/", adminDashboardRoutes);
adminRoutes.route("/", adminAnalyticsRoutes);
adminRoutes.route("/", adminRolesRoutes);
adminRoutes.route("/", adminUsersRoutes);
adminRoutes.route("/", adminConfigRoutes);
adminRoutes.route("/", adminPremiumRoutes);
adminRoutes.route("/", adminTelegramRoutes);
adminRoutes.route("/", adminExamsOverhaulRoutes);
adminRoutes.route("/", adminExamPresetsRoutes);
adminRoutes.route("/ai", adminAiCopilotRoutes);
