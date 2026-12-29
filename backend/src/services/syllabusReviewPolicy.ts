// ============================================================================
// EVE-4B Batch 2.0 (R7/R8): Unified Admin-First PDF Review Policy
// Separates document safety from semantic exam applicability across ALL channels:
//   - Worker direct fetch (worker_fetch)
//   - Phone multipart upload (device_multipart)
//   - Official portal WebView capture (webview_capture)
//   - Tier-2 vetted notice-portal fallback (tier2_notice_fallback)
//   - Safe public web PDF (web_source)
//
// Policy Tiers:
//   - HARD_BLOCK: non-PDF/HTML, corrupt/invalid PDF, >15 MB, revoked,
//     coaching/promotional branding, unsafe/unauthorized source, tampered/expired
//     token/digest, confirmed withdrawn or explicitly excluded post.
//   - REQUIRE_PAPER_PICKER: different known paper/subject when selectable options exist.
//   - REVIEWABLE ("Preview & Attach as unverified"): POST_MISMATCH / post alias
//     uncertainty, missing/uncertain heading, missing/older cycle year (with warning),
//     unavailable listing evidence, valid scanned PDF (visual review), vetted notice PDF.
//   - OFFICIAL_VERIFIED: complete independent official proof ONLY.
// ============================================================================

export const MAX_REVIEW_PDF_BYTES = 15 * 1024 * 1024;
export const PER_LINK_REVIEW_POLICY_VERSION = "admin-reviewed-v1";

export type SyllabusReviewTier =
  | "HARD_BLOCK"
  | "REQUIRE_PAPER_PICKER"
  | "REVIEWABLE"
  | "OFFICIAL_VERIFIED";

export type SyllabusSourceChannel =
  | "worker_fetch"
  | "device_multipart"
  | "webview_capture"
  | "tier2_notice_fallback"
  | "web_source";

export type SyllabusReviewReasonCode =
  | "NON_PDF_OR_HTML"
  | "CORRUPT_OR_INVALID_PDF"
  | "OVERSIZE_PDF"
  | "DOCUMENT_REVOKED"
  | "COACHING_OR_PROMOTIONAL"
  | "UNSAFE_OR_UNAUTHORIZED_SOURCE"
  | "TOKEN_OR_DIGEST_INVALID"
  | "DOCUMENT_WITHDRAWN"
  | "POST_EXCLUDED"
  | "PAPER_PICKER_REQUIRED"
  | "POST_MISMATCH"
  | "HEADING_UNCERTAIN"
  | "YEAR_MISSING_OR_OLDER"
  | "LISTING_UNAVAILABLE"
  | "SCANNED_PDF_REVIEW"
  | "NOTICE_HOSTED_REVIEW"
  | "WEB_SOURCE_REVIEW"
  | "OFFICIAL_PROOF_COMPLETE";

export interface SyllabusReviewPolicyInput {
  channel: SyllabusSourceChannel;
  // Document safety inputs
  isValidPdf?: boolean;
  isHtmlOrNonPdf?: boolean;
  sizeBytes?: number;
  isRevoked?: boolean;
  hasThirdPartyBranding?: boolean;
  isCoachingOrSpamUrl?: boolean;
  isUnsafeSource?: boolean;
  tokenOrDigestInvalid?: boolean;
  // Gate / semantic applicability inputs
  gateDecision?: "NEEDS_CONFIRM" | "NEEDS_PAPER" | "NEEDS_SUBJECT" | "REJECT";
  errorCode?: string;
  gateReason?: string;
  hasSelectablePapers?: boolean;
  hasSelectableSubjects?: boolean;
  // Provenance / year inputs
  sourceIsMirror?: boolean;
  hasCompleteOfficialProof?: boolean;
  detectedCycleYear?: number | null;
  targetCycleYear?: number | null;
  currentYear?: number;
}

export interface SyllabusReviewPolicyResult {
  tier: SyllabusReviewTier;
  allowOfficialVerified: boolean;
  allowPendingReview: boolean;
  requirePaperPicker: boolean;
  readabilityReviewOnly: boolean;
  reasonCode: SyllabusReviewReasonCode;
  userMessage: string;
  warnings: string[];
}

const HARD_BLOCK_ERROR_CODES = new Set([
  "DOCUMENT_WITHDRAWN",
  "POST_APPLICABILITY_EXCLUDED",
  "NO_WRITTEN_EXAM",
  "SEPARATE_CURRICULUM",
  "LOCAL_PRESS_NOTE",
  "DOCUMENT_LIMIT_EXCEEDED",
  "INVALID_PDF_MAGIC",
  "PAYLOAD_TOO_LARGE",
]);

const REVIEWABLE_ERROR_CODES = new Set([
  "POST_MISMATCH",
  "HEADING_UNCERTAIN",
  "HEADING_MISMATCH",
  "MISSING_HEADING",
  "YEAR_MISSING",
  "YEAR_MISMATCH",
  "CYCLE_MISMATCH",
  "STALE_CYCLE",
  "LISTING_EVIDENCE_REQUIRED",
  "LISTING_UNAVAILABLE",
  "APPLICABILITY_CONFLICT",
  "ISSUER_UNCONFIRMED",
  "SCOPE_UNCERTAIN",
  "EXAM_IDENTITY_UNCERTAIN",
  "BOARD_MISMATCH",
]);

const READABILITY_GAP_CODES = new Set([
  "DOCUMENT_READABILITY_GAP",
  "UNSUPPORTED_DOCUMENT",
]);

/**
 * Evaluate unified admin-first PDF review policy across all ingestion channels.
 * Pure, deterministic, zero side effects.
 */
export function evaluateSyllabusReviewPolicy(
  input: SyllabusReviewPolicyInput
): SyllabusReviewPolicyResult {
  const warnings: string[] = [];
  const errCode = String(input.errorCode || "").trim().toUpperCase();
  const baseReason = String(input.gateReason || "").trim();

  // 1. HARD BLOCK checks (safety & confirmed exclusions NEVER downgrade to reviewable!)
  if (input.tokenOrDigestInvalid) {
    return hardBlock("TOKEN_OR_DIGEST_INVALID", baseReason || "Review token or PDF digest is invalid, tampered, or expired.");
  }
  if (input.isRevoked) {
    return hardBlock("DOCUMENT_REVOKED", baseReason || "This document has been globally revoked and cannot be attached.");
  }
  if (input.isHtmlOrNonPdf) {
    return hardBlock("NON_PDF_OR_HTML", baseReason || "Source returned HTML or non-PDF content instead of a PDF file.");
  }
  if (input.isValidPdf === false) {
    return hardBlock("CORRUPT_OR_INVALID_PDF", baseReason || "PDF file is corrupt or failed %PDF- structural validation.");
  }
  if (typeof input.sizeBytes === "number" && input.sizeBytes > MAX_REVIEW_PDF_BYTES) {
    return hardBlock("OVERSIZE_PDF", baseReason || "PDF exceeds the 15 MB upload limit.");
  }
  if (input.isCoachingOrSpamUrl || input.hasThirdPartyBranding) {
    return hardBlock("COACHING_OR_PROMOTIONAL", baseReason || "Coaching, promotional, or third-party-branded PDFs are blocked.");
  }
  if (input.isUnsafeSource) {
    return hardBlock("UNSAFE_OR_UNAUTHORIZED_SOURCE", baseReason || "Source URL or host is unsafe or unauthorized.");
  }
  if (errCode === "DOCUMENT_WITHDRAWN") {
    return hardBlock("DOCUMENT_WITHDRAWN", baseReason || "Official notice indicates this syllabus is withdrawn or superseded.");
  }
  if (
    errCode === "POST_APPLICABILITY_EXCLUDED" ||
    errCode === "NO_WRITTEN_EXAM" ||
    errCode === "SEPARATE_CURRICULUM"
  ) {
    return hardBlock("POST_EXCLUDED", baseReason || "Official evidence explicitly excludes the selected post or assigns a separate curriculum.");
  }
  if (HARD_BLOCK_ERROR_CODES.has(errCode)) {
    return hardBlock("CORRUPT_OR_INVALID_PDF", baseReason || "Document failed mandatory safety verification.");
  }

  // Year warnings (visible on reviewable cards, never silently hidden)
  const nowYear = input.currentYear ?? new Date().getUTCFullYear();
  const docYear = input.detectedCycleYear ?? null;
  const targetYear = input.targetCycleYear ?? null;
  if (docYear === null || docYear < 1990) {
    warnings.push("Cycle year not clearly stated in PDF — verify before publishing.");
  } else if (targetYear && targetYear >= 1990 && docYear < targetYear) {
    warnings.push(`Older cycle year detected (${docYear} vs requested ${targetYear}).`);
  } else if (docYear < nowYear - 1) {
    warnings.push(`Document cycle year is ${docYear} — verify no newer syllabus exists.`);
  }

  // 2. REQUIRE PAPER PICKER when selectable papers/subjects exist
  if (
    input.gateDecision === "NEEDS_PAPER" ||
    (input.gateDecision === "NEEDS_SUBJECT" && input.hasSelectableSubjects)
  ) {
    return {
      tier: "REQUIRE_PAPER_PICKER",
      allowOfficialVerified: false,
      allowPendingReview: false,
      requirePaperPicker: true,
      readabilityReviewOnly: false,
      reasonCode: "PAPER_PICKER_REQUIRED",
      userMessage: baseReason || "Select the exact paper or subject before attaching this PDF.",
      warnings,
    };
  }
  if (input.hasSelectablePapers && errCode === "PAPER_MISMATCH") {
    return {
      tier: "REQUIRE_PAPER_PICKER",
      allowOfficialVerified: false,
      allowPendingReview: false,
      requirePaperPicker: true,
      readabilityReviewOnly: false,
      reasonCode: "PAPER_PICKER_REQUIRED",
      userMessage: baseReason || "Multiple papers detected — choose the matching paper before attaching.",
      warnings,
    };
  }

  // 3. Valid scanned / readability-gap PDF -> reviewable (never auto-verified)
  if (READABILITY_GAP_CODES.has(errCode)) {
    return {
      tier: "REVIEWABLE",
      allowOfficialVerified: false,
      allowPendingReview: true,
      requirePaperPicker: false,
      readabilityReviewOnly: false,
      reasonCode: "SCANNED_PDF_REVIEW",
      userMessage: baseReason || "Scanned or low-text PDF — preview visually and attach as unverified if correct.",
      warnings,
    };
  }

  // 4. Vetted notice-hosted PDF (Tier-2 fallback) -> ALWAYS reviewable unverified, NEVER Official Verified
  if (input.sourceIsMirror || input.channel === "tier2_notice_fallback") {
    warnings.push("Hosted on a vetted notice portal (not direct board domain) — cannot be marked Official Verified.");
    return {
      tier: "REVIEWABLE",
      allowOfficialVerified: false,
      allowPendingReview: true,
      requirePaperPicker: false,
      readabilityReviewOnly: false,
      reasonCode: "NOTICE_HOSTED_REVIEW",
      userMessage: baseReason || "Notice-portal PDF passed safety checks — preview and attach as unverified.",
      warnings,
    };
  }

  // 5. Public web PDF -> ALWAYS reviewable unverified, NEVER Official Verified
  if (input.channel === "web_source") {
    return {
      tier: "REVIEWABLE",
      allowOfficialVerified: false,
      allowPendingReview: true,
      requirePaperPicker: false,
      readabilityReviewOnly: false,
      reasonCode: "WEB_SOURCE_REVIEW",
      userMessage: baseReason || "External web PDF — preview and attach as unverified if it matches this exam.",
      warnings,
    };
  }

  // 6. Semantic uncertainty (POST_MISMATCH, heading uncertainty, missing/older year, listing unavailable)
  //    becomes REVIEWABLE ("Preview & Attach as unverified") instead of a hard reject!
  if (input.gateDecision === "REJECT" || errCode) {
    if (errCode === "POST_MISMATCH" || /post[\s_-]*mismatch|post alias/i.test(baseReason)) {
      return reviewable("POST_MISMATCH", baseReason || "Post title could not be matched automatically — preview and attach as unverified if correct.", warnings);
    }
    if (errCode === "LISTING_EVIDENCE_REQUIRED" || errCode === "LISTING_UNAVAILABLE") {
      return reviewable("LISTING_UNAVAILABLE", baseReason || "Official listing evidence unavailable — preview and attach as unverified if correct.", warnings);
    }
    if (errCode === "YEAR_MISSING" || errCode === "YEAR_MISMATCH" || errCode === "CYCLE_MISMATCH" || errCode === "STALE_CYCLE") {
      return reviewable("YEAR_MISSING_OR_OLDER", baseReason || "Cycle year is missing or older — verify and attach as unverified if correct.", warnings);
    }
    if (REVIEWABLE_ERROR_CODES.has(errCode) || /heading|mismatch|uncertain|alias|cycle|year|listing/i.test(baseReason)) {
      return reviewable("HEADING_UNCERTAIN", baseReason || "Document heading or scope needs manual confirmation — preview and attach as unverified.", warnings);
    }
    // Conservative safety fallback: unknown non-safety gate rejection still allows explicit admin review
    // only after all hard-block safety checks above passed.
    return reviewable("HEADING_UNCERTAIN", baseReason || "Automatic verification could not confirm this document — preview and attach as unverified.", warnings);
  }

  // 7. OFFICIAL VERIFIED ONLY when complete independent official proof exists on worker_fetch!
  if (
    input.channel === "worker_fetch" &&
    input.gateDecision === "NEEDS_CONFIRM" &&
    input.hasCompleteOfficialProof === true &&
    !input.sourceIsMirror
  ) {
    return {
      tier: "OFFICIAL_VERIFIED",
      allowOfficialVerified: true,
      allowPendingReview: false,
      requirePaperPicker: false,
      readabilityReviewOnly: false,
      reasonCode: "OFFICIAL_PROOF_COMPLETE",
      userMessage: "Verified with complete independent official proof.",
      warnings,
    };
  }

  // Non-worker_fetch upload (device multipart / webview capture) without complete official proof -> reviewable unverified
  return reviewable(
    input.channel === "device_multipart" || input.channel === "webview_capture"
      ? "LISTING_UNAVAILABLE"
      : "HEADING_UNCERTAIN",
    baseReason || "Uploaded PDF passed safety checks — preview and attach as unverified.",
    warnings
  );
}

function hardBlock(reasonCode: SyllabusReviewReasonCode, userMessage: string): SyllabusReviewPolicyResult {
  return {
    tier: "HARD_BLOCK",
    allowOfficialVerified: false,
    allowPendingReview: false,
    requirePaperPicker: false,
    readabilityReviewOnly: false,
    reasonCode,
    userMessage,
    warnings: [],
  };
}

function reviewable(
  reasonCode: SyllabusReviewReasonCode,
  userMessage: string,
  warnings: string[]
): SyllabusReviewPolicyResult {
  return {
    tier: "REVIEWABLE",
    allowOfficialVerified: false,
    allowPendingReview: true,
    requirePaperPicker: false,
    readabilityReviewOnly: false,
    reasonCode,
    userMessage,
    warnings,
  };
}

export interface ReviewScopeIdentity {
  examId?: string | null;
  examKey?: string | null;
  boardKey?: string | null;
  postKey?: string | null;
  departmentKey?: string | null;
  subjectKey?: string | null;
  paperKey?: string | null;
  levelKey?: string | null;
  stageKey?: string | null;
  paperRole?: string | null;
  officialYear?: number | null;
}

/**
 * Deterministic canonical scope key binding unverified review authorization per-link
 * (zero cross-exam or cross-paper leakage even when PDF bytes share the same SHA-256).
 */
export function computeCanonicalReviewScopeKey(scope: ReviewScopeIdentity): string {
  const norm = (v?: string | null) =>
    String(v || "")
      .normalize("NFC")
      .toLowerCase()
      .replace(/[^\p{L}\p{M}\p{N}]+/gu, " ")
      .replace(/\s+/g, " ")
      .trim();
  const year = typeof scope.officialYear === "number" && Number.isInteger(scope.officialYear) && scope.officialYear >= 1990
    ? String(scope.officialYear)
    : "0";
  return [
    norm(scope.examKey),
    norm(scope.boardKey),
    norm(scope.postKey),
    norm(scope.departmentKey),
    norm(scope.subjectKey),
    norm(scope.paperKey),
    norm(scope.levelKey),
    norm(scope.stageKey),
    norm(scope.paperRole),
    year,
  ].join("|");
}

export interface PerLinkReviewMetadata {
  reviewedAttachment: true;
  reviewPolicy: string;
  reviewedByUid: string;
  reviewedAt: number;
  reviewOpId: string;
  reviewedPdfSha256: string;
  boundExamId: string;
  boundScopeKey: string;
  sourceKind: "official_allowlisted" | "web_source";
  sourceUrl: string;
  reviewReason: string;
  reasonCode?: string;
  warnings?: string[];
  page1_heading?: string;
  extractedCredentials?: Record<string, unknown>;
}

export function buildPerLinkReviewVerifyJson(params: {
  reviewedByUid: string;
  reviewedAt: number;
  reviewOpId: string;
  reviewedPdfSha256: string;
  boundExamId?: string | null;
  boundScopeKey: string;
  sourceKind: "official_allowlisted" | "web_source";
  sourceUrl: string;
  reviewReason: string;
  reasonCode?: string;
  warnings?: string[];
  page1Heading?: string;
  extractedCredentials?: unknown;
}): string {
  const payload: PerLinkReviewMetadata = {
    reviewedAttachment: true,
    reviewPolicy: PER_LINK_REVIEW_POLICY_VERSION,
    reviewedByUid: String(params.reviewedByUid || "").trim(),
    reviewedAt: params.reviewedAt,
    reviewOpId: String(params.reviewOpId || "").trim(),
    reviewedPdfSha256: String(params.reviewedPdfSha256 || "").trim().toLowerCase(),
    boundExamId: String(params.boundExamId || "").trim(),
    boundScopeKey: String(params.boundScopeKey || "").trim(),
    sourceKind: params.sourceKind,
    sourceUrl: String(params.sourceUrl || "").trim(),
    reviewReason: String(params.reviewReason || "").trim().slice(0, 400),
    ...(params.reasonCode ? { reasonCode: params.reasonCode } : {}),
    ...(params.warnings?.length ? { warnings: params.warnings.slice(0, 5) } : {}),
    ...(params.page1Heading ? { page1_heading: params.page1Heading.slice(0, 240) } : {}),
    ...(params.extractedCredentials && typeof params.extractedCredentials === "object"
      ? { extractedCredentials: params.extractedCredentials as Record<string, unknown> }
      : {}),
  };
  return JSON.stringify(payload);
}

export function bindReviewVerifyJsonToExamId(
  linkVerifyJson: string | null | undefined,
  examId: string
): string {
  const cleanId = String(examId || "").trim();
  if (!linkVerifyJson || !cleanId) return String(linkVerifyJson || "");
  try {
    const parsed = JSON.parse(linkVerifyJson);
    if (!parsed || typeof parsed !== "object" || parsed.reviewedAttachment !== true) {
      return String(linkVerifyJson);
    }
    return JSON.stringify({ ...parsed, boundExamId: cleanId });
  } catch {
    return String(linkVerifyJson);
  }
}

/**
 * Strictly validate per-link review authorization metadata against document SHA,
 * target examId, and canonical scope key.
 * NEVER authorizes a different exam or scope even when the underlying PDF SHA matches!
 */
export function isPerLinkReviewAuthorized(
  linkVerifyJson: string | null | undefined,
  expected: {
    sha256: string;
    examId?: string | null;
    scopeKey?: string | null;
  }
): boolean {
  if (!linkVerifyJson) return false;
  try {
    const parsed = JSON.parse(linkVerifyJson);
    if (!parsed || typeof parsed !== "object") return false;
    if (parsed.reviewedAttachment !== true) return false;
    if (parsed.reviewPolicy !== PER_LINK_REVIEW_POLICY_VERSION) return false;
    if (typeof parsed.reviewedByUid !== "string" || !parsed.reviewedByUid.trim()) return false;
    if (typeof parsed.reviewOpId !== "string" || !parsed.reviewOpId.trim()) return false;
    const expSha = String(expected.sha256 || "").trim().toLowerCase();
    if (!expSha || String(parsed.reviewedPdfSha256 || "").trim().toLowerCase() !== expSha) {
      return false;
    }
    const expExamId = String(expected.examId || "").trim();
    const boundExamId = String(parsed.boundExamId || "").trim();
    // If the link is bound to a specific examId, NEVER allow reuse on another examId!
    if (boundExamId && expExamId && boundExamId !== expExamId) {
      return false;
    }
    if (boundExamId && !expExamId) {
      return false;
    }
    // If scopeKey is enforced, require exact match (when boundScopeKey is recorded).
    const expScope = String(expected.scopeKey || "").trim();
    const boundScope = String(parsed.boundScopeKey || "").trim();
    if (boundScope && expScope && boundScope !== expScope) {
      return false;
    }
    return true;
  } catch {
    return false;
  }
}
