// ============================================================================
// Pack 8A: Admin AI Copilot Routes (/api/admin/ai)
// Human-in-the-loop only — NEVER mutates `exams` directly.
// ============================================================================

import { Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import {
  CopilotDeps,
  CopilotError,
  MAX_PDF_BYTES,
  runAdminExamLookup,
} from "../../services/adminAiCopilot";
import { AdminAppEnv, adminError } from "./common";

const MAX_REQUEST_BODY_BYTES = Math.ceil((MAX_PDF_BYTES * 4) / 3) + 64 * 1024;

export function createAdminAiCopilotRoutes(deps?: CopilotDeps) {
  const router = new Hono<AdminAppEnv>();

  // Explicit 401 guard before RBAC (403) so unauthenticated calls always return 401
  router.use("*", async (c, next) => {
    const user = c.get("user");
    if (!user || !user.uid) {
      return adminError(c, 401, "AUTH_REQUIRED", "Authentication required.");
    }
    await next();
  });

  // POST /api/admin/ai/exam-lookup
  router.post("/exam-lookup", requirePermission("manage_exams"), async (c) => {
    const contentLengthHeader = c.req.header("content-length");
    if (contentLengthHeader) {
      const len = Number(contentLengthHeader);
      if (Number.isFinite(len) && len > MAX_REQUEST_BODY_BYTES) {
        return adminError(c, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds the 5 MB PDF limit.");
      }
    }

    let body: unknown;
    try {
      const rawText = await c.req.text();
      if (rawText.length > MAX_REQUEST_BODY_BYTES) {
        return adminError(c, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds the 5 MB PDF limit.");
      }
      body = rawText ? JSON.parse(rawText) : {};
    } catch {
      return adminError(c, 400, "INVALID_JSON", "Request body must be valid JSON.");
    }

    const user = c.get("user");
    try {
      const result = await runAdminExamLookup(c.env.DB, c.env, user, body, deps);
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      if (err instanceof CopilotError) {
        if (err.headers) {
          for (const [k, v] of Object.entries(err.headers)) {
            c.header(k, v);
          }
        }
        return adminError(c, err.status, err.code, err.message, err.extra);
      }
      console.error("Admin AI Copilot unexpected error", { name: err?.name });
      return adminError(c, 500, "AI_COPILOT_ERROR", "Exam lookup failed unexpectedly. Please retry.");
    }
  });

  return router;
}

export const adminAiCopilotRoutes = createAdminAiCopilotRoutes();
