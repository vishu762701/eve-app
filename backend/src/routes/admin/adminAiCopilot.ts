// ============================================================================
// Pack 8A & 8B: Admin AI Copilot Routes (/api/admin/ai)
// Human-in-the-loop only — preview routes NEVER mutate D1 directly.
// ============================================================================

import { Context, Hono } from "hono";
import { requirePermission } from "../../middleware/authMiddleware";
import { purgeEdgeCache } from "../../util/edgeCache";
import {
  CopilotDeps,
  CopilotError,
  MAX_PDF_BYTES,
  runAdminExamLookup,
  runAdminExamSuggest,
} from "../../services/adminAiCopilot";
import {
  applySyllabusTopicsUpsert,
  commitSyllabusAttach,
  runSyllabusFetchPreview,
  runSyllabusTopicsPreview,
  safeSyllabusFileName,
  stageOfficialSyllabusPdf,
} from "../../services/adminSyllabusCopilot";
import { serveCachedStorageMedia } from "../../util/mediaCache";
import { AdminAppEnv, adminError } from "./common";

const MAX_REQUEST_BODY_BYTES = Math.ceil((MAX_PDF_BYTES * 4) / 3) + 64 * 1024;

async function readBoundedJsonBody(c: Context<AdminAppEnv>): Promise<{ ok: true; body: unknown } | { ok: false; response: Response }> {
  const contentLengthHeader = c.req.header("content-length");
  if (contentLengthHeader) {
    const len = Number(contentLengthHeader);
    if (Number.isFinite(len) && len > MAX_REQUEST_BODY_BYTES) {
      return {
        ok: false,
        response: adminError(c, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds the 5 MB PDF limit."),
      };
    }
  }
  try {
    const rawText = await c.req.text();
    if (rawText.length > MAX_REQUEST_BODY_BYTES) {
      return {
        ok: false,
        response: adminError(c, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds the 5 MB PDF limit."),
      };
    }
    return { ok: true, body: rawText ? JSON.parse(rawText) : {} };
  } catch {
    return {
      ok: false,
      response: adminError(c, 400, "INVALID_JSON", "Request body must be valid JSON."),
    };
  }
}

function handleCopilotRouteError(c: Context<AdminAppEnv>, err: any, fallbackLabel: string) {
  if (err instanceof CopilotError) {
    if (err.headers) {
      for (const [k, v] of Object.entries(err.headers)) {
        c.header(k, v);
      }
    }
    return adminError(c, err.status, err.code, err.message, err.extra);
  }
  console.error(`Admin AI Copilot error (${fallbackLabel})`, { name: err?.name });
  return adminError(c, 500, "AI_COPILOT_ERROR", `${fallbackLabel} failed unexpectedly. Please retry.`);
}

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

  // Pack 8C: POST /api/admin/ai/exam-suggest (Fast Live Online Autocomplete, Preview Only)
  router.post("/exam-suggest", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await runAdminExamSuggest(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Exam suggestions");
    }
  });

  // Pack 8A: POST /api/admin/ai/exam-lookup (Preview Only)
  router.post("/exam-lookup", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await runAdminExamLookup(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Exam lookup");
    }
  });

  // Pack 10A: POST /api/admin/ai/syllabus-stage (Pre-create PDF staging — never blocks exam creation)
  router.post("/syllabus-stage", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await stageOfficialSyllabusPdf(c.env, c.get("user"), parsed.body, deps);
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus staging");
    }
  });

  // Pack 10A: GET /api/admin/ai/syllabus-stage/preview (Admin-only preview of staged PDF in Media Vault)
  router.get("/syllabus-stage/preview", requirePermission("manage_exams"), async (c) => {
    const keyParam = String(c.req.query("k") || "").trim();
    if (
      !keyParam ||
      keyParam.length > 512 ||
      keyParam.includes("..") ||
      (!keyParam.startsWith("tg:") && !keyParam.startsWith("syllabi/"))
    ) {
      return adminError(c, 400, "INVALID_STORAGE_REF", "Invalid staged syllabus storage reference.");
    }
    const safeName = safeSyllabusFileName(c.req.query("name") || "official-syllabus.pdf").replace(/"/g, "");
    return serveCachedStorageMedia(c, keyParam, {
      notFoundMessage: "Staged syllabus PDF unavailable.",
      fallbackContentType: "application/pdf",
      contentDisposition: `inline; filename="${safeName}"`,
    });
  });

  // Pack 8B: POST /api/admin/ai/syllabus-fetch (Preview Only — never mutates exams)
  router.post("/syllabus-fetch", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await runSyllabusFetchPreview(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus fetch");
    }
  });

  // Pack 8B: POST /api/admin/ai/syllabus-attach (Explicit Commit to Media Vault + D1)
  router.post("/syllabus-attach", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await commitSyllabusAttach(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      await purgeEdgeCache(c, ["/api/exams"]).catch(() => {});
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus attach");
    }
  });

  // Pack 8B: POST /api/admin/ai/syllabus-topics (Preview Only — never mutates exam_topics)
  router.post("/syllabus-topics", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await runSyllabusTopicsPreview(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus topics preview");
    }
  });

  // Pack 8B: POST /api/admin/ai/syllabus-topics/apply (Atomic Safe Upsert preserving topic.id)
  router.post("/syllabus-topics/apply", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await applySyllabusTopicsUpsert(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      if (result.attachedSyllabus) {
        await purgeEdgeCache(c, ["/api/exams"]).catch(() => {});
      }
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus topics apply");
    }
  });

  return router;
}

export const adminAiCopilotRoutes = createAdminAiCopilotRoutes();
