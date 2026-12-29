// ============================================================================
// EVE-4B Batch 2.1 (R1): Fail-Closed Verified-Only Syllabus Policy
// Separates document safety from semantic exam applicability across ALL channels:
//   - Worker direct fetch (worker_fetch)
//   - Phone multipart upload (device_multipart)
//   - Official portal WebView capture (webview_capture)
//   - Tier-2 vetted notice-portal fallback (tier2_notice_fallback)
//   - Safe public web PDF (web_source)
//
// Policy Tiers (strictly FAIL-CLOSED — zero automatic REVIEWABLE downgrade):
//   - HARD_BLOCK: non-PDF/HTML, corrupt/invalid PDF, >15 MB, revoked,
//     coaching/promotional branding, unsafe/unauthorized source, tampered/expired
//     token/digest, withdrawn/excluded post, training courses, wrong exam/post/
//     subject/paper, mirrors, public web PDFs, unreadable/unsupported PDFs,
//     missing/conflicting proof, and ALL unknown gate error codes.
//   - REQUIRE_PAPER_PICKER: genuine multiple applicable papers/subjects when
//     selectable options exist.
//   - OFFICIAL_VERIFIED: complete independent official proof ONLY on direct
//     server-fetched official source (or validated official-listing-to-CDN link).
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
  | "DOC_TYPE_TRAINING_COURSE"
  | "WRONG_EXAM_OR_POST"
  | "UNSUPPORTED_OR_UNREADABLE_PDF"
  | "PROOF_INCOMPLETE_OR_CONFLICTING"
  | "SOURCE_NOT_VERIFIED"
  | "UNKNOWN_GATE_ERROR"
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
  "NO_WRITTEN_PAPER",
  "SEPARATE_CURRICULUM",
  "LOCAL_PRESS_NOTE",
  "DOCUMENT_LIMIT_EXCEEDED",
  "INVALID_PDF_MAGIC",
  "INVALID_PDF_BYTES",
  "PAYLOAD_TOO_LARGE",
  "DOC_TYPE_TRAINING_COURSE",
  "PRE_AI_DENY_TRAINING_COURSE",
  "PRE_AI_DENY_PRESS_NOTE",
  "PRE_AI_DENY_RESULT",
  "PRE_AI_DENY_ADMIT_CARD",
  "PRE_AI_DENY_ANSWER_KEY",
  "PRE_AI_DENY_INTERVIEW",
  "PRE_AI_DENY_CUT_OFF",
  "PRE_AI_DENY_WITHDRAWN_OR_CANCELLED",
  "PRE_AI_DENY_PHYSICAL_TEST_ONLY",
  "POST_MISMATCH",
  "POST_VARIANT_MISMATCH",
  "SUBJECT_MISMATCH",
  "PAPER_MISMATCH",
  "STAGE_MISMATCH",
  "DEPARTMENT_MISMATCH",
  "LEVEL_MISMATCH",
  "GROUP_MISMATCH",
  "BOARD_MISMATCH",
  "EXAM_IDENTITY_UNESTABLISHED",
  "EXAM_IDENTITY_UNCERTAIN",
  "LISTING_IDENTITY_MISMATCH",
  "LISTING_EVIDENCE_REQUIRED",
  "LISTING_UNAVAILABLE",
  "APPLICABILITY_CONFLICT",
  "ISSUER_UNCONFIRMED",
  "ISSUER_UNESTABLISHED",
  "SCOPE_UNCERTAIN",
  "HEADING_UNCERTAIN",
  "HEADING_MISMATCH",
  "MISSING_HEADING",
  "YEAR_MISSING",
  "YEAR_MISMATCH",
  "CYCLE_MISMATCH",
  "CYCLE_UNESTABLISHED",
  "STALE_CYCLE",
  "LOCAL_DOC_TYPE_UNESTABLISHED",
  "INSUFFICIENT_CURRICULUM_EVIDENCE",
  "DOCUMENT_READABILITY_GAP",
  "UNSUPPORTED_DOCUMENT",
  "COACHING_OR_PROMOTIONAL",
]);

const WRONG_DOC_OR_POST_CODES = new Set([
  "POST_MISMATCH",
  "POST_VARIANT_MISMATCH",
  "SUBJECT_MISMATCH",
  "PAPER_MISMATCH",
  "STAGE_MISMATCH",
  "DEPARTMENT_MISMATCH",
  "LEVEL_MISMATCH",
  "GROUP_MISMATCH",
  "BOARD_MISMATCH",
  "EXAM_IDENTITY_UNESTABLISHED",
  "EXAM_IDENTITY_UNCERTAIN",
  "LISTING_IDENTITY_MISMATCH",
  "APPLICABILITY_CONFLICT",
  "LOCAL_PRESS_NOTE",
  "LOCAL_DOC_TYPE_UNESTABLISHED",
  "INSUFFICIENT_CURRICULUM_EVIDENCE",
  "NO_WRITTEN_PAPER",
]);

const UNREADABLE_OR_UNSUPPORTED_CODES = new Set([
  "DOCUMENT_READABILITY_GAP",
  "UNSUPPORTED_DOCUMENT",
  "INVALID_PDF_MAGIC",
  "INVALID_PDF_BYTES",
  "DOCUMENT_LIMIT_EXCEEDED",
]);

const PROOF_OR_SOURCE_CODES = new Set([
  "LISTING_EVIDENCE_REQUIRED",
  "LISTING_UNAVAILABLE",
  "ISSUER_UNCONFIRMED",
  "ISSUER_UNESTABLISHED",
  "HEADING_UNCERTAIN",
  "HEADING_MISMATCH",
  "MISSING_HEADING",
  "YEAR_MISSING",
  "YEAR_MISMATCH",
  "CYCLE_MISMATCH",
  "CYCLE_UNESTABLISHED",
  "STALE_CYCLE",
  "SCOPE_UNCERTAIN",
]);

/**
 * Evaluate strict fail-closed verified-only syllabus policy across all ingestion channels.
 * Pure, deterministic, zero side effects.
 * NEVER converts wrong, training, mirror, web, unreadable, incomplete, or unknown docs to REVIEWABLE.
 */
export function evaluateSyllabusReviewPolicy(
  input: SyllabusReviewPolicyInput
): SyllabusReviewPolicyResult {
  const errCode = String(input.errorCode || "").trim().toUpperCase();
  const baseReason = String(input.gateReason || "").trim();

  // 1. HARD BLOCK checks (safety & confirmed exclusions)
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
  if (errCode === "DOCUMENT_WITHDRAWN" || errCode === "PRE_AI_DENY_WITHDRAWN_OR_CANCELLED") {
    return hardBlock("DOCUMENT_WITHDRAWN", baseReason || "Official notice indicates this syllabus is withdrawn or superseded.");
  }
  if (errCode === "DOC_TYPE_TRAINING_COURSE" || errCode === "PRE_AI_DENY_TRAINING_COURSE") {
    return hardBlock("DOC_TYPE_TRAINING_COURSE", baseReason || "Post-selection training curricula are not recruitment exam syllabi.");
  }
  if (
    errCode === "POST_APPLICABILITY_EXCLUDED" ||
    errCode === "NO_WRITTEN_EXAM" ||
    errCode === "NO_WRITTEN_PAPER" ||
    errCode === "SEPARATE_CURRICULUM"
  ) {
    return hardBlock("POST_EXCLUDED", baseReason || "Official evidence explicitly excludes the selected post or assigns a separate curriculum.");
  }

  // 2. Genuine multiple applicable papers/subjects -> REQUIRE_PAPER_PICKER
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
      warnings: [],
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
      warnings: [],
    };
  }

  // 3. Mirror / tier-2 notice fallback / public web PDF -> HARD_BLOCK for automatic staging
  if (input.sourceIsMirror || input.channel === "tier2_notice_fallback") {
    return hardBlock(
      "SOURCE_NOT_VERIFIED",
      baseReason || "Mirror or secondary notice-portal PDFs cannot be automatically staged as Official Verified."
    );
  }
  if (input.channel === "web_source") {
    return hardBlock(
      "SOURCE_NOT_VERIFIED",
      baseReason || "External web PDFs cannot be automatically staged as Official Verified."
    );
  }

  // 4. Reject explicit unreadable / unsupported PDF structures
  if (UNREADABLE_OR_UNSUPPORTED_CODES.has(errCode)) {
    return hardBlock(
      "UNSUPPORTED_OR_UNREADABLE_PDF",
      baseReason || "PDF structure is unreadable or unsupported and cannot be verified automatically."
    );
  }

  // 5. Reject wrong exam / post / subject / paper / non-syllabus doc types
  if (WRONG_DOC_OR_POST_CODES.has(errCode) || errCode.startsWith("PRE_AI_DENY_")) {
    return hardBlock(
      "WRONG_EXAM_OR_POST",
      baseReason || "Document does not match the selected official examination, post, subject, or syllabus type."
    );
  }

  // 6. Reject missing/conflicting issuer, listing, heading, or cycle proof
  if (PROOF_OR_SOURCE_CODES.has(errCode)) {
    return hardBlock(
      "PROOF_INCOMPLETE_OR_CONFLICTING",
      baseReason || "Complete independent official proof could not be established for this PDF."
    );
  }

  // 7. Reject any other known hard-block or UNKNOWN gate error code (STRICT FAIL-CLOSED)
  if (input.gateDecision === "REJECT" || (errCode && HARD_BLOCK_ERROR_CODES.has(errCode)) || errCode) {
    return hardBlock(
      "UNKNOWN_GATE_ERROR",
      baseReason || "Document failed official syllabus verification and was rejected."
    );
  }

  // 8. OFFICIAL VERIFIED ONLY when complete independent official proof exists on worker_fetch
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
      warnings: [],
    };
  }

  // 9. Fail-closed default: missing complete official proof NEVER becomes REVIEWABLE
  return hardBlock(
    "PROOF_INCOMPLETE_OR_CONFLICTING",
    baseReason || "Complete independent official proof is required for automatic syllabus staging."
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
  boundStorageRef?: string;
  expiresAt?: number;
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
  boundStorageRef?: string | null;
  expiresAt?: number | null;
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
    ...(params.boundStorageRef ? { boundStorageRef: String(params.boundStorageRef).trim() } : {}),
    ...(typeof params.expiresAt === "number" && Number.isFinite(params.expiresAt) ? { expiresAt: params.expiresAt } : {}),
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
    storageRef?: string | null;
    uid?: string | null;
    nowMs?: number | null;
    enforceActorMatch?: boolean;
    enforceExpiry?: boolean;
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
    // If storageRef is bound, require exact non-empty match (fail closed if omitted/empty).
    const expRef = String(expected.storageRef || "").trim();
    const boundRef = String(parsed.boundStorageRef || "").trim();
    if (boundRef && (!expRef || boundRef !== expRef)) {
      return false;
    }
    // If actor UID enforcement is requested (staging/attach flows), require exact UID match.
    if (expected.enforceActorMatch) {
      const expUid = String(expected.uid || "").trim();
      if (!expUid || parsed.reviewedByUid !== expUid) {
        return false;
      }
    }
    // If expiry enforcement is requested:
    // - when expiresAt is recorded, require an unexpired finite timestamp;
    // - when boundStorageRef is recorded (manual staged record), require expiresAt to be present and unexpired.
    if (expected.enforceExpiry && (parsed.expiresAt !== undefined || boundRef !== "")) {
      const nowMs = typeof expected.nowMs === "number" ? expected.nowMs : Date.now();
      if (typeof parsed.expiresAt !== "number" || !Number.isFinite(parsed.expiresAt) || parsed.expiresAt <= nowMs) {
        return false;
      }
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
