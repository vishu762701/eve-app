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
  inspectOfficialPdfMetadata,
  MAX_PDF_BYTES,
  runAdminExamLookup,
  runAdminExamSuggest,
} from "../../services/adminAiCopilot";
import {
  applySyllabusTopicsUpsert,
  commitSyllabusAttach,
  linkOfficialDocumentToTargets,
  listOfficialDocumentVersions,
  lookupOfficialDocumentByHash,
  OfficialCaptureMethod,
  recheckExamAttachedSyllabus,
  runSyllabusFetchPreview,
  runSyllabusTopicsPreview,
  safeSyllabusFileName,
  stageBinaryOfficialSyllabusPdf,
  stageOfficialSyllabusPdf,
} from "../../services/adminSyllabusCopilot";
import {
  decidePendingSyllabusUpdate,
  listPendingSyllabusUpdates,
  runDailySyllabusFreshnessCheck,
} from "../../services/syllabusFreshnessMonitor";
import { classifyRetryableOutcome } from "../../services/examDiscoveryBudget";
import { getBoardAdapterById } from "../../services/officialBoardAdapters";
import { serveCachedStorageMedia } from "../../util/mediaCache";
import { AdminAppEnv, adminError } from "./common";

const MAX_REQUEST_BODY_BYTES = Math.ceil((MAX_PDF_BYTES * 4) / 3) + 128 * 1024;
const MAX_MULTIPART_BODY_BYTES = MAX_PDF_BYTES + 256 * 1024;

function parseOptionalYear(raw: unknown): number | null {
  const num = Number(String(raw ?? "").trim());
  if (Number.isInteger(num) && num >= 1990 && num <= 2100) return num;
  return null;
}

function parseOptionalClientCaptureMethod(raw: unknown): OfficialCaptureMethod | undefined {
  const s = String(raw ?? "").trim();
  // Pack 18.1 R2: Never accept client-claimed worker_fetch on upload endpoints.
  if (s === "webview_capture" || s === "admin_upload") return s;
  if (s === "worker_fetch") return "admin_upload";
  return undefined;
}

function payloadTooLargeResponse(c: Context<AdminAppEnv>): Response {
  return adminError(c, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds the 15 MB PDF limit.", {
    failureReason: "too_large",
  });
}

async function readBoundedRawBodyBytes(
  c: Context<AdminAppEnv>,
  maxBytes: number
): Promise<{ ok: true; bytes: Uint8Array } | { ok: false; response: Response }> {
  const contentLengthHeader = String(c.req.header("content-length") || "").trim();
  if (contentLengthHeader) {
    const len = Number(contentLengthHeader);
    if (Number.isFinite(len) && len > maxBytes) {
      return { ok: false, response: payloadTooLargeResponse(c) };
    }
  }
  const bodyStream = c.req.raw.body;
  if (bodyStream && typeof bodyStream.getReader === "function") {
    const reader = bodyStream.getReader();
    const chunks: Uint8Array[] = [];
    let total = 0;
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        if (!value || value.byteLength === 0) continue;
        total += value.byteLength;
        if (total > maxBytes) {
          await reader.cancel().catch(() => {});
          return { ok: false, response: payloadTooLargeResponse(c) };
        }
        chunks.push(value);
      }
    } finally {
      reader.releaseLock();
    }
    const merged = new Uint8Array(total);
    let offset = 0;
    for (const chunk of chunks) {
      merged.set(chunk, offset);
      offset += chunk.byteLength;
    }
    return { ok: true, bytes: merged };
  }
  const buf = new Uint8Array(await c.req.raw.arrayBuffer());
  if (buf.byteLength > maxBytes) {
    return { ok: false, response: payloadTooLargeResponse(c) };
  }
  return { ok: true, bytes: buf };
}

async function readBoundedMultipartPdf(
  c: Context<AdminAppEnv>,
  rawContentType: string
): Promise<{ ok: true; formData: FormData; pdfFile: File; bytes: Uint8Array } | { ok: false; response: Response }> {
  const raw = await readBoundedRawBodyBytes(c, MAX_MULTIPART_BODY_BYTES);
  if (!raw.ok) return raw;
  let formData: FormData;
  try {
    const buf = raw.bytes.buffer.slice(raw.bytes.byteOffset, raw.bytes.byteOffset + raw.bytes.byteLength) as ArrayBuffer;
    formData = await new Response(buf, { headers: { "Content-Type": rawContentType } }).formData();
  } catch {
    return {
      ok: false,
      response: adminError(c, 400, "INVALID_REQUEST", "Malformed multipart/form-data upload."),
    };
  }
  const file = formData.get("file");
  if (!file || typeof file === "string" || typeof (file as { arrayBuffer?: unknown }).arrayBuffer !== "function") {
    return {
      ok: false,
      response: adminError(c, 400, "INVALID_PDF", "Expected binary PDF file in 'file' form field."),
    };
  }
  const pdfFile = file as unknown as File;
  if (typeof pdfFile.size === "number" && pdfFile.size > MAX_PDF_BYTES) {
    return { ok: false, response: payloadTooLargeResponse(c) };
  }
  const bytes = new Uint8Array(await pdfFile.arrayBuffer());
  if (bytes.byteLength > MAX_PDF_BYTES) {
    return { ok: false, response: payloadTooLargeResponse(c) };
  }
  return { ok: true, formData, pdfFile, bytes };
}

async function readBoundedJsonBody(c: Context<AdminAppEnv>): Promise<{ ok: true; body: unknown } | { ok: false; response: Response }> {
  const raw = await readBoundedRawBodyBytes(c, MAX_REQUEST_BODY_BYTES);
  if (!raw.ok) return raw;
  try {
    const rawText = new TextDecoder().decode(raw.bytes);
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
    const outcome = classifyRetryableOutcome({ status: err.status, code: err.code });
    return adminError(c, err.status, err.code, err.message, {
      ...(err.extra || {}),
      retryable: err.extra?.retryable !== undefined ? Boolean(err.extra.retryable) : outcome.retryable,
      category: outcome.category,
    });
  }
  console.error(`Admin AI Copilot error (${fallbackLabel})`, { name: err?.name });
  return adminError(c, 500, "AI_COPILOT_ERROR", `${fallbackLabel} failed unexpectedly. Please retry.`, {
    retryable: true,
    category: "provider_error",
  });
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

  // Pack 10A/18: POST /api/admin/ai/syllabus-stage (Pre-create PDF staging — multipart/form-data, raw PDF, or JSON/base64)
  router.post("/syllabus-stage", requirePermission("manage_exams"), async (c) => {
    const rawContentType = String(c.req.header("content-type") || "");
    const contentType = rawContentType.toLowerCase();
    try {
      if (contentType.includes("multipart/form-data")) {
        const parsedMp = await readBoundedMultipartPdf(c, rawContentType);
        if (!parsedMp.ok) return parsedMp.response;
        const { formData, pdfFile, bytes } = parsedMp;
        const rawRole = String(formData.get("paperRole") || "").trim().toLowerCase();
        const paperRole = (rawRole === "common" || rawRole === "subject_specific" || rawRole === "standalone" ? rawRole : "") as any;
        const result = await stageBinaryOfficialSyllabusPdf(
          c.env,
          c.get("user"),
          {
            bytes,
            fileName: String(formData.get("fileName") || pdfFile.name || ""),
            sourceUrl: String(formData.get("sourceUrl") || formData.get("officialSyllabusUrl") || ""),
            captureMethod: parseOptionalClientCaptureMethod(formData.get("captureMethod")),
            boardName: String(formData.get("boardName") || ""),
            examName: String(formData.get("examName") || ""),
            subject: String(formData.get("subject") || ""),
            paper: String(formData.get("paper") || ""),
            level: String(formData.get("level") || ""),
            post: String(formData.get("post") || ""),
            department: String(formData.get("department") || ""),
            stage: String(formData.get("stage") || ""),
            paperRole,
            sectionLabel: String(formData.get("sectionLabel") || ""),
            officialYear: parseOptionalYear(formData.get("officialYear")),
            syllabusPageRange: String(formData.get("syllabusPageRange") || ""),
            examId: String(formData.get("examId") || ""),
          },
          deps
        );
        c.header("Cache-Control", "no-store");
        return c.json({ success: true, data: result });
      }
      if (contentType.includes("application/pdf") || contentType.includes("application/octet-stream")) {
        const raw = await readBoundedRawBodyBytes(c, MAX_PDF_BYTES);
        if (!raw.ok) return raw.response;
        const rawRole = String(c.req.header("x-paper-role") || "").trim().toLowerCase();
        const paperRole = (rawRole === "common" || rawRole === "subject_specific" || rawRole === "standalone" ? rawRole : "") as any;
        const result = await stageBinaryOfficialSyllabusPdf(
          c.env,
          c.get("user"),
          {
            bytes: raw.bytes,
            fileName: String(c.req.header("x-file-name") || ""),
            sourceUrl: String(c.req.header("x-source-url") || ""),
            captureMethod: parseOptionalClientCaptureMethod(c.req.header("x-capture-method")),
            boardName: String(c.req.header("x-board-name") || ""),
            examName: String(c.req.header("x-exam-name") || ""),
            subject: String(c.req.header("x-subject") || ""),
            paper: String(c.req.header("x-paper") || ""),
            level: String(c.req.header("x-level") || ""),
            post: String(c.req.header("x-post") || ""),
            department: String(c.req.header("x-department") || ""),
            stage: String(c.req.header("x-stage") || ""),
            paperRole,
            sectionLabel: String(c.req.header("x-section-label") || ""),
            officialYear: parseOptionalYear(c.req.header("x-official-year")),
            syllabusPageRange: String(c.req.header("x-syllabus-page-range") || ""),
            examId: String(c.req.header("x-exam-id") || ""),
          },
          deps
        );
        c.header("Cache-Control", "no-store");
        return c.json({ success: true, data: result });
      }
      const parsed = await readBoundedJsonBody(c);
      if (!parsed.ok) return parsed.response;
      // S2B R8: Automatic official-first HTTP staging is strictly official-only (no third-party mirror fallback).
      const routeBody =
        parsed.body && typeof parsed.body === "object" && !Array.isArray(parsed.body)
          ? { ...(parsed.body as Record<string, unknown>), allowMirrorFallback: false }
          : parsed.body;
      const result = await stageOfficialSyllabusPdf(c.env, c.get("user"), routeBody, deps);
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

  // Pack 18 R4: POST /api/admin/ai/pdf-metadata (Inspect attached PDF bytes ONLY — zero memory fabrication)
  router.post("/pdf-metadata", requirePermission("manage_exams"), async (c) => {
    const rawContentType = String(c.req.header("content-type") || "");
    const contentType = rawContentType.toLowerCase();
    try {
      if (contentType.includes("multipart/form-data")) {
        const parsedMp = await readBoundedMultipartPdf(c, rawContentType);
        if (!parsedMp.ok) return parsedMp.response;
        const { formData, pdfFile, bytes } = parsedMp;
        const result = await inspectOfficialPdfMetadata(
          c.env.DB,
          c.env,
          c.get("user"),
          { bytes, fileName: String(formData.get("fileName") || pdfFile.name || "") },
          deps
        );
        c.header("Cache-Control", "no-store");
        return c.json({ success: true, data: result });
      }
      if (contentType.includes("application/pdf") || contentType.includes("application/octet-stream")) {
        const raw = await readBoundedRawBodyBytes(c, MAX_PDF_BYTES);
        if (!raw.ok) return raw.response;
        const result = await inspectOfficialPdfMetadata(
          c.env.DB,
          c.env,
          c.get("user"),
          { bytes: raw.bytes, fileName: String(c.req.header("x-file-name") || "") },
          deps
        );
        c.header("Cache-Control", "no-store");
        return c.json({ success: true, data: result });
      }
      const parsed = await readBoundedJsonBody(c);
      if (!parsed.ok) return parsed.response;
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const result = await inspectOfficialPdfMetadata(
        c.env.DB,
        c.env,
        c.get("user"),
        {
          pdfBase64: typeof body.pdfBase64 === "string" ? body.pdfBase64 : undefined,
          fileName: typeof body.fileName === "string" ? body.fileName : undefined,
        },
        deps
      );
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "PDF metadata extraction");
    }
  });

  // Pack 20A R3: POST /api/admin/ai/syllabus-recheck (Re-run BLIND gate on attached PDF; revoke & clear on reject)
  router.post("/syllabus-recheck", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await recheckExamAttachedSyllabus(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      if (result.revoked) {
        await purgeEdgeCache(c, ["/api/exams"]).catch(() => {});
      }
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus re-check");
    }
  });

  // Pack 21 R2: POST /api/admin/ai/syllabus-links (Many-to-many link for shared Paper-III / combined notifications)
  router.post("/syllabus-links", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const sha256 = typeof body.sha256 === "string" ? body.sha256.trim().toLowerCase() : "";
      const documentIdInput = typeof body.documentId === "string" ? body.documentId.trim() : "";
      const targetsRaw = Array.isArray(body.targets) ? body.targets : [];
      if ((!sha256 && !documentIdInput) || targetsRaw.length === 0) {
        return adminError(c, 400, "INVALID_REQUEST", "documentId or sha256 plus non-empty targets array are required.");
      }
      let documentId = documentIdInput;
      if (!documentId && sha256) {
        const doc = await lookupOfficialDocumentByHash(c.env.DB, sha256);
        if (doc) documentId = doc.id;
      }
      if (!documentId) {
        return adminError(c, 404, "DOCUMENT_NOT_FOUND", "Official syllabus document not found in Vault.");
      }
      const links = await linkOfficialDocumentToTargets(c.env.DB, {
        documentId,
        targets: targetsRaw.slice(0, 25).map((t: any) => ({
          examId: typeof t?.examId === "string" ? t.examId : undefined,
          examKey: typeof t?.examKey === "string" ? t.examKey : undefined,
          examName: typeof t?.examName === "string" ? t.examName : undefined,
          boardName: typeof t?.boardName === "string" ? t.boardName : undefined,
          post: typeof t?.post === "string" ? t.post : undefined,
          department: typeof t?.department === "string" ? t.department : undefined,
          subject: typeof t?.subject === "string" ? t.subject : undefined,
          paper: typeof t?.paper === "string" ? t.paper : undefined,
          level: typeof t?.level === "string" ? t.level : undefined,
        })),
        officialYear: parseOptionalYear(body.officialYear),
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      await purgeEdgeCache(c, ["/api/exams"]).catch(() => {});
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: { documentId, links } });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus links");
    }
  });

  // Pack 21 R2: GET /api/admin/ai/syllabus-versions (List active + superseded versions for exam scope)
  router.get("/syllabus-versions", requirePermission("manage_exams"), async (c) => {
    try {
      const versions = await listOfficialDocumentVersions(c.env.DB, {
        examId: c.req.query("examId") || undefined,
        examKey: c.req.query("examKey") || undefined,
        examName: c.req.query("examName") || undefined,
        boardName: c.req.query("boardName") || undefined,
        department: c.req.query("department") || undefined,
        subject: c.req.query("subject") || undefined,
        paper: c.req.query("paper") || undefined,
        level: c.req.query("level") || undefined,
      });
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: { versions } });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus versions");
    }
  });

  // Pack 21 R3: GET /api/admin/ai/syllabus-updates (List pending/approved/dismissed updates from freshness monitor)
  router.get("/syllabus-updates", requirePermission("manage_exams"), async (c) => {
    try {
      const rawStatus = String(c.req.query("status") || "pending").trim();
      const status =
        rawStatus === "approved" || rawStatus === "dismissed" || rawStatus === "all"
          ? rawStatus
          : "pending";
      const updates = await listPendingSyllabusUpdates(c.env.DB, {
        status,
        boardId: c.req.query("boardId") || undefined,
        limit: Number(c.req.query("limit") || 50) || 50,
      });
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: { updates } });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus updates list");
    }
  });

  // Pack 21 R3: POST /api/admin/ai/syllabus-updates/check-now (Manual bounded board check trigger)
  router.post("/syllabus-updates/check-now", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const boardIdRaw = typeof body.boardId === "string" ? body.boardId.trim() : "";
      const adapter = boardIdRaw ? getBoardAdapterById(boardIdRaw) : undefined;
      if (boardIdRaw && !adapter) {
        return adminError(c, 400, "INVALID_BOARD", `Unknown board adapter '${boardIdRaw}'.`);
      }
      const result = await runDailySyllabusFreshnessCheck(c.env, deps?.now ? deps.now() : Date.now(), {
        boardId: adapter?.id,
        fetchImpl: deps?.fetchImpl,
        classifier: deps?.classifyOfficialPdf,
      });
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus freshness check");
    }
  });

  // Pack 21 R3: POST /api/admin/ai/syllabus-updates/:id/decision (Explicit admin approve or dismiss)
  router.post("/syllabus-updates/:id/decision", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const updateId = c.req.param("id") || "";
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const decision = body.decision === "approve" || body.decision === "dismiss" ? body.decision : null;
      if (!updateId || !decision) {
        return adminError(c, 400, "INVALID_REQUEST", "Valid update id and decision ('approve' or 'dismiss') are required.");
      }
      const result = await decidePendingSyllabusUpdate(
        c.env.DB,
        c.get("user"),
        updateId,
        {
          decision,
          examId: typeof body.examId === "string" ? body.examId : undefined,
          attachToExam: typeof body.attachToExam === "boolean" ? body.attachToExam : undefined,
          examName: typeof body.examName === "string" ? body.examName : undefined,
          subject: typeof body.subject === "string" ? body.subject : undefined,
          paper: typeof body.paper === "string" ? body.paper : undefined,
          department: typeof body.department === "string" ? body.department : undefined,
        },
        deps
      );
      if (result.attachedExamId) {
        await purgeEdgeCache(c, ["/api/exams"]).catch(() => {});
      }
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: result });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus update decision");
    }
  });

  return router;
}

export const adminAiCopilotRoutes = createAdminAiCopilotRoutes();
