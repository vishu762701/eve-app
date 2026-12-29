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
  resolveGeminiKeys,
  sha256Hex,
  runAdminExamLookup,
  runAdminExamSuggest,
} from "../../services/adminAiCopilot";
import {
  applySyllabusTopicsUpsert,
  commitSyllabusAttach,
  extractSyllabusStorageRef,
  hasReviewSigningSecret,
  linkOfficialDocumentToTargets,
  listOfficialDocumentVersions,
  lookupOfficialDocumentByHash,
  lookupOfficialDocumentByStorageRef,
  lookupOfficialDocumentByStorageRefStrict,
  isApprovedOfficialDocument,
  isHistoricalAttachmentReadable,
  isPendingReviewStorageRef,
  isStagedOrDraftStorageRef,
  isReadableSyllabusDocument,
  isReviewedUnverifiedForScope,
  OfficialCaptureMethod,
  recheckExamAttachedSyllabus,
  runSyllabusFetchPreview,
  runSyllabusTopicsPreview,
  safeSyllabusFileName,
  stageBinaryOfficialSyllabusPdf,
  stageOfficialSyllabusPdf,
  verifySyllabusReviewToken,
} from "../../services/adminSyllabusCopilot";
import {
  decidePendingSyllabusUpdate,
  listPendingSyllabusUpdates,
  runDailySyllabusFreshnessCheck,
} from "../../services/syllabusFreshnessMonitor";
import { classifyRetryableOutcome } from "../../services/examDiscoveryBudget";
import { getBoardAdapterById } from "../../services/officialBoardAdapters";
import { invalidateBlueprintsForExam } from "../../services/examGenerationBlueprint";
import {
  applyAdminCorrectionsToEvidence,
  extractOrReuseOfficialExamEvidence,
  recordAdminFieldCorrection,
} from "../../services/officialExamEvidence";
import {
  computePreviousPaperPatternSummary,
  importPreviousPaperRecord,
  reviewPreviousPaperRecord,
  revokePreviousPaperRecord,
  upsertPreviousPaperQuestionEvidence,
} from "../../services/previousPaperEvidence";
import {
  buildSafeDiscoveryTrace,
  classifyDistinctDiscoveryFailure,
  searchOfficialExamCatalogLocal,
} from "../../services/officialExamCatalog";
import { lookupCachedOfficialLeadsForCatalog, searchOfficialExamSources } from "../../services/officialExamDiscovery";
import { LOCAL_VERIFIER_VERSION, RETIRED_LOCAL_VERIFIER_VERSIONS, hasEligibleLocalProof } from "../../services/officialSyllabusVerification";
import { AssetStorage } from "../../storage";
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

function buildSanitizedCopilotDiagnostics(
  c: Context<AdminAppEnv>,
  params: {
    endpoint: string;
    startedMs: number;
    errorCode?: string;
    fallbackCount?: number;
    stageTimings?: Record<string, number>;
  }
) {
  let configuredKeyCount = 0;
  try {
    configuredKeyCount = resolveGeminiKeys(c.env).length;
  } catch {
    configuredKeyCount = 0;
  }
  const requestId =
    String(c.req.header("cf-ray") || c.req.header("x-request-id") || "").trim().slice(0, 64) ||
    crypto.randomUUID().slice(0, 12);
  const workerVersion = String(c.env.CF_VERSION_METADATA?.id || c.env.APP_VERSION || "").trim().slice(0, 64);
  return {
    endpoint: params.endpoint,
    requestId,
    workerVersion,
    errorCode: String(params.errorCode || "").trim().slice(0, 64),
    configuredKeyCount,
    elapsedMs: Math.max(0, Date.now() - params.startedMs),
    fallbackCount: Math.max(0, Number(params.fallbackCount || 0)),
    ...(params.stageTimings ? { stageTimings: params.stageTimings } : {}),
  };
}

function handleCopilotRouteError(
  c: Context<AdminAppEnv>,
  err: any,
  fallbackLabel: string,
  diag?: { endpoint: string; startedMs: number }
) {
  if (err instanceof CopilotError) {
    if (err.headers) {
      for (const [k, v] of Object.entries(err.headers)) {
        c.header(k, v);
      }
    }
    const outcome = classifyRetryableOutcome({ status: err.status, code: err.code });
    const diagnostics = diag
      ? buildSanitizedCopilotDiagnostics(c, {
          endpoint: diag.endpoint,
          startedMs: diag.startedMs,
          errorCode: err.code,
        })
      : undefined;
    return adminError(c, err.status, err.code, err.message, {
      ...(err.extra || {}),
      retryable: err.extra?.retryable !== undefined ? Boolean(err.extra.retryable) : outcome.retryable,
      category: outcome.category,
      ...(diagnostics ? { diagnostics } : {}),
    });
  }
  console.error(`Admin AI Copilot error (${fallbackLabel})`, { name: err?.name });
  const diagnostics = diag
    ? buildSanitizedCopilotDiagnostics(c, {
        endpoint: diag.endpoint,
        startedMs: diag.startedMs,
        errorCode: "AI_COPILOT_ERROR",
      })
    : undefined;
  return adminError(c, 500, "AI_COPILOT_ERROR", `${fallbackLabel} failed unexpectedly. Please retry.`, {
    retryable: true,
    category: "provider_error",
    ...(diagnostics ? { diagnostics } : {}),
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
    const startedMs = Date.now();
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const result = await runAdminExamSuggest(c.env.DB, c.env, c.get("user"), parsed.body, deps);
      const isFallback = Boolean(result.aiEnrichmentStatus && result.aiEnrichmentStatus !== "ok" && result.aiEnrichmentStatus !== "cache_hit");
      const diagErrorCode = isFallback
        ? String(result.diagnostics?.errorCode || result.aiEnrichmentStatus || "fallback")
        : "";
      const diagnostics = buildSanitizedCopilotDiagnostics(c, {
        endpoint: "/exam-suggest",
        startedMs,
        errorCode: diagErrorCode,
        fallbackCount: isFallback ? 1 : 0,
        stageTimings: { totalMs: Math.max(0, Date.now() - startedMs) },
      });
      c.header("Cache-Control", "no-store");
      return c.json({
        success: true,
        data: {
          ...result,
          diagnostics: result.diagnostics ? { ...result.diagnostics, ...diagnostics } : diagnostics,
        },
      });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Exam suggestions", { endpoint: "/exam-suggest", startedMs });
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
    const startedMs = Date.now();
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
          { ...deps, deterministicDiscovery: true }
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
          { ...deps, deterministicDiscovery: true }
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
      const reqObj = parsed.body && typeof parsed.body === "object" && !Array.isArray(parsed.body)
        ? (parsed.body as Record<string, unknown>)
        : {};
      const explicitUrl = String(reqObj.officialSyllabusUrl || "").trim();
      const explicitSourceKind = String(reqObj.sourceKind || "").trim();
      const isExplicitDirectPdf = Boolean(explicitUrl && /\.pdf(\?|$|#)/i.test(explicitUrl));
      const isExplicitWebSource =
        explicitSourceKind === "web_source" ||
        reqObj.reviewedConfirm === true ||
        Boolean(String(reqObj.reviewToken || "").trim());
      const result = await stageOfficialSyllabusPdf(c.env, c.get("user"), routeBody, {
        ...deps,
        deterministicDiscovery: true,
        enforceDeterministicV5: true,
        // R5/R6: Never re-run Tavily after admin explicitly selected a candidate URL.
        allowOnlineDiscovery: (isExplicitDirectPdf || isExplicitWebSource) ? false : (deps?.allowOnlineDiscovery ?? true),
        allowVisualVerification: isExplicitWebSource ? false : deps?.allowVisualVerification,
        allowMirrorFallback: false,
      });
      const diagnostics = buildSanitizedCopilotDiagnostics(c, {
        endpoint: "/syllabus-stage",
        startedMs,
        errorCode: result.staged ? "" : (result.failureReason || result.reviewReasonCode || ""),
        stageTimings: {
          totalMs: Math.max(0, Date.now() - startedMs),
          ...(result.budgetStats?.elapsedMs !== undefined ? { discoveryMs: result.budgetStats.elapsedMs } : {}),
        },
      });
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: { ...result, diagnostics } });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Syllabus staging", { endpoint: "/syllabus-stage", startedMs });
    }
  });

  // Pack 10A / Batch 1.7 R1-R3: GET /api/admin/ai/syllabus-stage/preview (Admin-only authorized preview)
  router.get("/syllabus-stage/preview", requirePermission("manage_exams"), async (c) => {
    const rawKeyParam = String(c.req.query("k") || "").trim();
    const keyParam = extractSyllabusStorageRef(rawKeyParam);
    if (!keyParam) {
      return adminError(c, 400, "INVALID_STORAGE_REF", "Invalid staged syllabus storage reference.");
    }
    const safeName = safeSyllabusFileName(c.req.query("name") || "official-syllabus.pdf").replace(/"/g, "");
    const reviewToken = String(c.req.query("reviewToken") || "").trim();
    const user = c.get("user");
    const userRecord = user as unknown as { isAdmin?: boolean; isOwner?: boolean; rights?: string[] } | undefined;
    const hasManageExamsPermission = Boolean(
      userRecord?.isOwner ||
      (Array.isArray(userRecord?.rights)
        ? userRecord.rights.includes("manage_exams")
        : userRecord?.isAdmin)
    );
    const nowMs = deps?.now ? deps.now() : Date.now();

    if (reviewToken || isStagedOrDraftStorageRef(keyParam)) {
      const check = await verifySyllabusReviewToken(c.env, reviewToken, {
        uid: String(user?.uid || ""),
        hasManageExamsPermission,
        nowMs,
        storageRef: keyParam,
      });
      if (!check.ok) {
        return adminError(c, check.code === "REVIEW_TOKEN_FORBIDDEN" ? 403 : 401, check.code, check.reason);
      }
      const object = await new AssetStorage(c.env).getObjectBytes(keyParam).catch(() => null);
      if (!object || !object.body || object.body.byteLength < 5 || object.body.byteLength > MAX_PDF_BYTES) {
        return adminError(c, 404, "PDF_UNAVAILABLE", "Pending review PDF bytes are unavailable.");
      }
      if ((await sha256Hex(object.body)).toLowerCase() !== check.payload.sha256.toLowerCase()) {
        return adminError(c, 409, "PDF_IDENTITY_MISMATCH", "Pending review PDF bytes do not match their signed digest.");
      }
      return new Response(object.body.slice().buffer as ArrayBuffer, {
        headers: {
          "Content-Type": "application/pdf",
          "Content-Disposition": `inline; filename="${safeName}"`,
          "Cache-Control": "no-store",
        },
      });
    }

    const strictLookup = await lookupOfficialDocumentByStorageRefStrict(c.env.DB, keyParam);
    if (strictLookup.status === "error") {
      return adminError(c, 503, "DOC_LOOKUP_FAILED", "Could not verify staged syllabus authorization. Retry shortly.");
    }
    if (strictLookup.status === "missing") {
      return adminError(c, 404, "SYLLABUS_REF_NOT_FOUND", "Referenced syllabus PDF is not registered or authorized.");
    }
    const approved = strictLookup.doc;
    // Versioned proof must survive storage and cache boundaries. Only the
    // admin review path verifies the full bytes on read, not every student request.
    let readable = isReadableSyllabusDocument(approved);
    if (!readable && approved.revokedAt === null) {
      // Allow admin preview when a valid per-link reviewed record exists (migration 0076).
      // Strictly validates reviewPolicy, reviewedByUid, reviewOpId, SHA-256, and boundExamId.
      // For unattached draft previews (!qExamId), also enforce actor UID, storageRef, and expiry
      // (and reject raw-ref bypass of a manual staged upload when signing secret is configured).
      const qExamId = String(c.req.query("examId") || "").trim();
      const scopeAuth = await isReviewedUnverifiedForScope(c.env.DB, approved, {
        examId: qExamId,
        uid: String(user?.uid || ""),
        storageRef: keyParam,
        nowMs,
        ...(!qExamId ? { enforceActorMatch: true, enforceExpiry: true } : {}),
      });
      if (scopeAuth.authorized && !(scopeAuth.requiresReviewToken && hasReviewSigningSecret(c.env))) {
        readable = true;
      }
    }
    if (!readable) {
      return adminError(c, 409, "PDF_REVERIFICATION_REQUIRED", "Stored syllabus is unavailable or revoked.");
    }
    // Historical / reviewed preview is strictly read-only and digest-verified (no upload-size cap so legacy >15 MiB PDFs stay readable).
    const object = await new AssetStorage(c.env).getObjectBytes(keyParam).catch(() => null);
    if (!object || (await sha256Hex(object.body)).toLowerCase() !== approved.sha256.toLowerCase()) {
      return adminError(c, 409, "PDF_IDENTITY_MISMATCH", "Stored PDF bytes do not match their verified digest.");
    }
    return new Response(object.body.slice().buffer as ArrayBuffer, {
      headers: {
        "Content-Type": "application/pdf",
        "Content-Disposition": `inline; filename="${safeName}"`,
        "Cache-Control": "no-store",
      },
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
          { bytes, fileName: String(formData.get("fileName") || pdfFile.name || ""),
            localOnly: formData.get("metadataMode") === "local" },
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
      const result = await recheckExamAttachedSyllabus(c.env.DB, c.env, c.get("user"), parsed.body, { ...deps, deterministicDiscovery: true });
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

  // EVE-4B R1: POST /api/admin/ai/official-search (Explicit user-triggered Tavily official discovery; NEVER called on typing)
  router.post("/official-search", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    const startedMs = Date.now();
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const query = String(body.query || body.examName || "").trim();
      const result = await searchOfficialExamSources({
        db: c.env.DB,
        env: c.env,
        user: c.get("user"),
        request: {
          query,
          boardName: typeof body.boardName === "string" ? body.boardName : undefined,
          department: typeof body.department === "string" ? body.department : undefined,
          post: typeof body.post === "string" ? body.post : undefined,
          stage: typeof body.stage === "string" ? body.stage : undefined,
          level: typeof body.level === "string" ? body.level : undefined,
          paper: typeof body.paper === "string" ? body.paper : undefined,
          subject: typeof body.subject === "string" ? body.subject : undefined,
          officialYear: parseOptionalYear(body.officialYear),
          forceRefresh: body.forceRefresh === true,
          maxResults: typeof body.maxResults === "number" ? body.maxResults : undefined,
        },
        fetchImpl: deps?.fetchImpl,
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      const actionableState =
        result.status === "provider_limit_reached" || result.status === "quota_exceeded"
          ? "PROVIDER_LIMIT_REACHED"
          : result.examIdentityStatus === "ambiguous" && result.leads.length > 0
            ? "EXAM_SELECTION_REQUIRED"
            : result.status === "ok"
              ? "SEARCHING_OFFICIAL"
              : "OFFICIAL_SOURCE_UNAVAILABLE";
      const trace = buildSafeDiscoveryTrace({
        stage: "official_search",
        elapsedMs: Math.max(0, Date.now() - startedMs),
        candidateCount: result.leads.length,
        rejectedCount: 0,
        sourceCategory: "official_search",
        outcome: result.status,
        workerVersion: c.env.CF_VERSION_METADATA?.id || c.env.APP_VERSION || "",
      });
      const diagnostics = buildSanitizedCopilotDiagnostics(c, {
        endpoint: "/official-search",
        startedMs,
        errorCode: result.status === "ok" ? "" : result.status,
        stageTimings: { totalMs: Math.max(0, Date.now() - startedMs) },
      });
      c.header("Cache-Control", "no-store");
      return c.json({
        success: true,
        data: {
          ...result,
          actionableState,
          trace,
          diagnostics,
        },
      });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Official search");
    }
  });

  // Part 3 R2/R3 + EVE-4B-1.6 R2: GET /api/admin/ai/catalog-search
  // Strictly zero-Tavily, zero-Gemini, zero-write local catalog + matching cached provider leads!
  router.get("/catalog-search", requirePermission("manage_exams"), async (c) => {
    try {
      const q = String(c.req.query("q") || "").trim();
      const limitRaw = Number(c.req.query("limit") || 12);
      const limit = Number.isFinite(limitRaw) ? Math.max(1, Math.min(25, Math.floor(limitRaw))) : 12;
      const nowMs = deps?.now ? deps.now() : Date.now();
      const [result, cachedLeads] = await Promise.all([
        searchOfficialExamCatalogLocal(c.env.DB, q, limit),
        lookupCachedOfficialLeadsForCatalog(c.env.DB, q, nowMs, Math.min(8, limit)),
      ]);
      const trace = buildSafeDiscoveryTrace({
        stage: "local_catalog_search",
        elapsedMs: result.elapsedMs,
        candidateCount: result.matches.length + cachedLeads.length,
        rejectedCount: 0,
        sourceCategory: "local_index",
        outcome: result.matches.length > 0 || cachedLeads.length > 0 ? "matched" : "empty",
        workerVersion: c.env.CF_VERSION_METADATA?.id || c.env.APP_VERSION || "",
      });
      c.header("Cache-Control", "no-store");
      return c.json({
        success: true,
        data: {
          matches: result.matches,
          authorities: result.authorities,
          cachedLeads,
          trace,
        },
      });
    } catch (err: any) {
      const failureCategory = classifyDistinctDiscoveryFailure({ message: err?.message });
      return adminError(c, 500, "CATALOG_SEARCH_ERROR", "Local catalog search failed.", { failureCategory });
    }
  });

  // Part 2 R1/R2 + Part 3 R12: POST /api/admin/ai/evidence/extract
  // Supports Vault reference (documentId or pdfSha256) OR inline Base64 (<=15 MB) so large PDFs avoid Base64 bloat.
  router.post("/evidence/extract", requirePermission("manage_syllabus"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const pdfBase64 = typeof body.pdfBase64 === "string" ? body.pdfBase64.trim() : "";
      const documentId = typeof body.documentId === "string" ? body.documentId.trim() : "";
      const pdfSha256 = typeof body.pdfSha256 === "string" ? body.pdfSha256.trim().toLowerCase() : "";
      const examId = typeof body.examId === "string" ? body.examId.trim() : "";
      const scopeKey = typeof body.scopeKey === "string" ? body.scopeKey.trim() : "";
      const pageRange = typeof body.pageRange === "string" ? body.pageRange.trim() : "";
      let binary: Uint8Array | null = null;
      let resolvedSha = pdfSha256;
      let authStatus: "worker_verified_official" | "mirror_needs_confirm" | "admin_uploaded_unverified" | "revoked" =
        "admin_uploaded_unverified";

      if (pdfBase64) {
        binary = Uint8Array.from(atob(pdfBase64), (ch) => ch.charCodeAt(0));
        if (binary.byteLength > MAX_PDF_BYTES) {
          return payloadTooLargeResponse(c);
        }
      } else if (documentId || pdfSha256) {
        const doc = documentId
          ? await c.env.DB.prepare(
              "SELECT sha256, storage_ref, verification_status, capture_method, revoked_at, verifier_version, verify_json, source_url FROM official_documents WHERE id = ? LIMIT 1"
            )
              .bind(documentId)
              .first<{ sha256?: string; storage_ref?: string; verification_status?: string; capture_method?: string; revoked_at?: number | null; verifier_version?:string; verify_json?:string; source_url?:string }>()
          : await lookupOfficialDocumentByHash(c.env.DB, pdfSha256);
        if (!doc) {
          return adminError(c, 404, "NOT_FOUND", "Referenced official document not found.");
        }
        const revoked = "revoked_at" in doc ? Boolean(doc.revoked_at) : Boolean((doc as any).revokedAt);
        const verStatus = "verification_status" in doc ? String(doc.verification_status || "") : String((doc as any).verificationStatus || "");
        const capMethod = "capture_method" in doc ? String(doc.capture_method || "") : String((doc as any).captureMethod || "");
        const storageRef = "storage_ref" in doc ? String(doc.storage_ref || "") : String((doc as any).storageRef || "");
        resolvedSha = String(doc.sha256 || resolvedSha).toLowerCase();
        authStatus = revoked
          ? "revoked"
          : verStatus === "verified_official" && capMethod === "worker_fetch" &&
            hasEligibleLocalProof(String((doc as any).verifier_version ?? (doc as any).verifierVersion ?? ""),
              (doc as any).verify_json ?? (doc as any).verifyJson,resolvedSha,(doc as any).source_url ?? (doc as any).sourceUrl)
            ? "worker_verified_official"
            : "admin_uploaded_unverified";
        if (storageRef) {
          const obj = await new AssetStorage(c.env).getObjectBytes(storageRef).catch(() => null);
          if (obj && obj.body) {
            binary = obj.body;
          }
        }
        if (!binary) {
          return adminError(c, 503, "STORAGE_UNAVAILABLE", "Could not load referenced Vault PDF bytes.");
        }
        if (resolvedSha && await sha256Hex(binary)!==resolvedSha) return adminError(c,409,"PDF_IDENTITY_MISMATCH","Stored PDF bytes do not match the referenced digest.");
      } else {
        return adminError(c, 400, "INVALID_REQUEST", "Provide pdfBase64, documentId, or pdfSha256.");
      }

      let bundle = await extractOrReuseOfficialExamEvidence({
        db: c.env.DB,
        env: c.env,
        pdfBytes: binary,
        pdfSha256: resolvedSha || undefined,
        scopeKey,
        pageRange,
        authenticityStatus: authStatus,
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      if (examId) {
        bundle = await applyAdminCorrectionsToEvidence(c.env.DB, examId, bundle);
      }
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: bundle });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Evidence extraction");
    }
  });

  // Part 2 R2 + Part 3 R11: POST /api/admin/ai/evidence/correct
  // Strictly scoped to (examId, sourceSha256, scopeKey, pageRange, fieldKey); NEVER swallows invalidation failures!
  router.post("/evidence/correct", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const examId = typeof body.examId === "string" ? body.examId.trim() : "";
      const fieldKey = typeof body.fieldKey === "string" ? body.fieldKey.trim() : "";
      const sourceSha256 = typeof body.sourceSha256 === "string" ? body.sourceSha256.trim().toLowerCase() : "";
      const allowedFields = new Set([
        "questionCount",
        "writtenMarks",
        "timeLimitMinutes",
        "negativeMarking",
        "sections",
        "syllabusUnits",
        "instructions",
      ]);
      if (!examId || !allowedFields.has(fieldKey) || !/^[a-f0-9]{64}$/.test(sourceSha256)) {
        return adminError(
          c,
          400,
          "INVALID_REQUEST",
          "Valid examId, supported fieldKey, and 64-hex sourceSha256 are required."
        );
      }
      const user = c.get("user");
      const record = await recordAdminFieldCorrection({
        db: c.env.DB,
        examId,
        fieldKey,
        correctedValue: body.correctedValue,
        priorExtractedValue: body.priorExtractedValue,
        sourceDocumentId: typeof body.sourceDocumentId === "string" ? body.sourceDocumentId : "",
        sourceSha256,
        scopeKey: typeof body.scopeKey === "string" ? body.scopeKey : "",
        pageRange: typeof body.pageRange === "string" ? body.pageRange : "",
        sourcePage: typeof body.sourcePage === "number" ? body.sourcePage : null,
        reason: typeof body.reason === "string" ? body.reason : "",
        correctedBy: user?.email || user?.uid || "admin",
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      await invalidateBlueprintsForExam(c.env.DB, examId, "admin_evidence_corrected");
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: record });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "Evidence correction");
    }
  });

  // Part 2 R6: GET /api/admin/ai/pyq/summary/:examId
  router.get("/pyq/summary/:examId", requirePermission("manage_exams"), async (c) => {
    try {
      const examId = String(c.req.param("examId") || "").trim();
      const exam = await c.env.DB.prepare(
        "SELECT question_count, time_limit_minutes, negative_marking_text FROM exams WHERE id = ? LIMIT 1"
      )
        .bind(examId)
        .first<{ question_count?: number; time_limit_minutes?: number; negative_marking_text?: string }>();
      const summary = await computePreviousPaperPatternSummary({
        db: c.env.DB,
        examId,
        currentRules: {
          questionCount: Number(exam?.question_count || 0),
          timeLimitMinutes: Number(exam?.time_limit_minutes || 0),
          negativeMarkingText: String(exam?.negative_marking_text ?? "0"),
          postKey: c.req.query("post") || undefined,
          stageKey: c.req.query("stage") || undefined,
          paperKey: c.req.query("paper") || undefined,
          subjectKey: c.req.query("subject") || undefined,
        },
      });
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: summary });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "PYQ summary");
    }
  });

  // Part 2 R6: POST /api/admin/ai/pyq/import
  router.post("/pyq/import", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const originType =
        body.originType === "official_original" || body.originType === "admin_labelled_pyq" || body.originType === "generated_mock"
          ? body.originType
          : "admin_labelled_pyq";
      const user = c.get("user");
      const record = await importPreviousPaperRecord({
        db: c.env.DB,
        examId: String(body.examId || ""),
        title: String(body.title || ""),
        originType,
        sourceDocumentId: typeof body.sourceDocumentId === "string" ? body.sourceDocumentId : undefined,
        pdfSha256: typeof body.pdfSha256 === "string" ? body.pdfSha256 : undefined,
        sourceUrl: typeof body.sourceUrl === "string" ? body.sourceUrl : undefined,
        boardKey: typeof body.boardKey === "string" ? body.boardKey : undefined,
        postKey: typeof body.postKey === "string" ? body.postKey : undefined,
        stageKey: typeof body.stageKey === "string" ? body.stageKey : undefined,
        paperKey: typeof body.paperKey === "string" ? body.paperKey : undefined,
        subjectKey: typeof body.subjectKey === "string" ? body.subjectKey : undefined,
        examYear: Number(body.examYear || 0),
        pageRange: typeof body.pageRange === "string" ? body.pageRange : undefined,
        questionCount: typeof body.questionCount === "number" ? body.questionCount : undefined,
        writtenMarks: typeof body.writtenMarks === "number" ? body.writtenMarks : undefined,
        timeLimitMinutes: typeof body.timeLimitMinutes === "number" ? body.timeLimitMinutes : undefined,
        negativeMarkingText: typeof body.negativeMarkingText === "string" ? body.negativeMarkingText : undefined,
        createdBy: user?.email || user?.uid || "admin",
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: record }, 201);
    } catch (err: any) {
      return adminError(c, 400, "INVALID_REQUEST", err instanceof Error ? err.message : "Could not import PYQ record.");
    }
  });

  // Part 2 R6: POST /api/admin/ai/pyq/:id/review
  router.post("/pyq/:id/review", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const decision = body.decision === "approved" || body.decision === "rejected" ? body.decision : null;
      if (!decision) {
        return adminError(c, 400, "INVALID_REQUEST", "decision must be 'approved' or 'rejected'.");
      }
      const user = c.get("user");
      const updated = await reviewPreviousPaperRecord({
        db: c.env.DB,
        paperId: String(c.req.param("id") || ""),
        decision,
        reviewNotes: typeof body.reviewNotes === "string" ? body.reviewNotes : "",
        reviewedBy: user?.email || user?.uid || "admin",
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      if (!updated) {
        return adminError(c, 404, "NOT_FOUND", "PYQ record not found or revoked.");
      }
      await invalidateBlueprintsForExam(c.env.DB, updated.examId, "pyq_review_changed");
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: updated });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "PYQ review");
    }
  });

  // Part 2 R6: POST /api/admin/ai/pyq/:id/revoke
  router.post("/pyq/:id/revoke", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const paperId = String(c.req.param("id") || "");
      const existing = await c.env.DB.prepare("SELECT exam_id FROM previous_paper_records WHERE id = ? LIMIT 1")
        .bind(paperId)
        .first<{ exam_id?: string }>();
      const user = c.get("user");
      const ok = await revokePreviousPaperRecord({
        db: c.env.DB,
        paperId,
        reason: typeof body.reason === "string" ? body.reason : "Revoked by admin",
        revokedBy: user?.email || user?.uid || "admin",
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      if (!ok) {
        return adminError(c, 404, "NOT_FOUND", "PYQ record not found.");
      }
      if (existing?.exam_id) {
        await invalidateBlueprintsForExam(c.env.DB, existing.exam_id, "pyq_revoked");
      }
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: { revoked: true, paperId } });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "PYQ revoke");
    }
  });

  // Part 2 R6: POST /api/admin/ai/pyq/:id/evidence
  router.post("/pyq/:id/evidence", requirePermission("manage_exams"), async (c) => {
    const parsed = await readBoundedJsonBody(c);
    if (!parsed.ok) return parsed.response;
    try {
      const body = (parsed.body && typeof parsed.body === "object" ? parsed.body : {}) as Record<string, unknown>;
      const user = c.get("user");
      const record = await upsertPreviousPaperQuestionEvidence({
        db: c.env.DB,
        paperId: String(c.req.param("id") || ""),
        questionNumber: Number(body.questionNumber || 1),
        questionId: typeof body.questionId === "string" ? body.questionId : "",
        topic: String(body.topic || ""),
        subtopic: typeof body.subtopic === "string" ? body.subtopic : "",
        sourcePage: typeof body.sourcePage === "number" ? body.sourcePage : null,
        excerpt: typeof body.excerpt === "string" ? body.excerpt : "",
        confidence: body.confidence === "high" || body.confidence === "low" ? body.confidence : "medium",
        verifiedBy: user?.email || user?.uid || "admin",
        nowMs: deps?.now ? deps.now() : Date.now(),
      });
      c.header("Cache-Control", "no-store");
      return c.json({ success: true, data: record });
    } catch (err: any) {
      return handleCopilotRouteError(c, err, "PYQ question evidence");
    }
  });

  return router;
}

export const adminAiCopilotRoutes = createAdminAiCopilotRoutes();
