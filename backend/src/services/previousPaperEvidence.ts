// ============================================================================
// EVE Phase 3 Part 2 (R6): Operational Official Previous-Question-Paper (PYQ)
// Evidence & Historical Pattern Service.
//
// Core Guarantees:
// 1. Strictly separates: 'official_original' vs 'admin_labelled_pyq' vs 'generated_mock'.
// 2. Never invents authenticity for legacy records missing provenance.
// 3. Links PYQ records to exact exam, year, post, stage, paper, subject, and page range.
// 4. Question-to-source evidence maps individual questions to physical source pages.
// 5. Topic distribution, sample size, year coverage, and scheme changes are computed
//    ONLY from reviewed eligible records, with isOfficialWeightage ALWAYS false.
// 6. Latest applicable verified exam rules ALWAYS override historical PYQ patterns.
// ============================================================================

import { sanitizeUntrustedPdfText } from "./officialExamEvidence";

export type PreviousPaperOriginType = "official_original" | "admin_labelled_pyq" | "generated_mock";
export type PreviousPaperAuthenticityStatus =
  | "official_verified"
  | "admin_labelled"
  | "generated"
  | "unverified"
  | "revoked";
export type PreviousPaperReviewStatus = "pending_review" | "approved" | "rejected";

export interface PreviousPaperRecord {
  id: string;
  examId: string;
  title: string;
  originType: PreviousPaperOriginType;
  authenticityStatus: PreviousPaperAuthenticityStatus;
  sourceDocumentId: string;
  pdfSha256: string;
  sourceUrl: string;
  boardKey: string;
  postKey: string;
  stageKey: string;
  paperKey: string;
  subjectKey: string;
  examYear: number;
  pageRange: string;
  questionCount: number;
  writtenMarks: number;
  timeLimitMinutes: number;
  negativeMarkingText: string;
  reviewStatus: PreviousPaperReviewStatus;
  reviewNotes: string;
  reviewedBy: string;
  reviewedAt: number | null;
  createdBy: string;
  createdAt: number;
  updatedAt: number;
  revokedAt: number | null;
  revokeReason: string;
}

export interface PreviousPaperQuestionEvidence {
  id: string;
  paperId: string;
  questionNumber: number;
  questionId: string;
  topic: string;
  subtopic: string;
  sourcePage: number | null;
  excerpt: string;
  confidence: "high" | "medium" | "low";
  verifiedBy: string;
  createdAt: number;
}

export interface PreviousPaperPatternSummary {
  examId: string;
  samplePaperCount: number;
  officialOriginalCount: number;
  adminLabelledPyqCount: number;
  excludedGeneratedMockCount: number;
  sampleQuestionCount: number;
  yearCoverage: number[];
  topicDistribution: Array<{ topic: string; count: number; sharePct: number }>;
  schemeChanges: string[];
  /** Always false: historical PYQ counts are observed evidence, NEVER official prescribed weightage. */
  isOfficialWeightage: false;
  /** Always true: latest applicable verified exam rules override historical PYQ schemes. */
  latestRulesOverrideHistorical: true;
  note: string;
}

function mapRow(row: any): PreviousPaperRecord {
  return {
    id: String(row.id || ""),
    examId: String(row.exam_id || ""),
    title: String(row.title || ""),
    originType: (row.origin_type as PreviousPaperOriginType) || "admin_labelled_pyq",
    authenticityStatus: (row.authenticity_status as PreviousPaperAuthenticityStatus) || "unverified",
    sourceDocumentId: String(row.source_document_id || ""),
    pdfSha256: String(row.pdf_sha256 || ""),
    sourceUrl: String(row.source_url || ""),
    boardKey: String(row.board_key || ""),
    postKey: String(row.post_key || ""),
    stageKey: String(row.stage_key || ""),
    paperKey: String(row.paper_key || ""),
    subjectKey: String(row.subject_key || ""),
    examYear: Number(row.exam_year || 0),
    pageRange: String(row.page_range || ""),
    questionCount: Number(row.question_count || 0),
    writtenMarks: Number(row.written_marks || 0),
    timeLimitMinutes: Number(row.time_limit_minutes || 0),
    negativeMarkingText: String(row.negative_marking_text || ""),
    reviewStatus: (row.review_status as PreviousPaperReviewStatus) || "pending_review",
    reviewNotes: String(row.review_notes || ""),
    reviewedBy: String(row.reviewed_by || ""),
    reviewedAt: row.reviewed_at ? Number(row.reviewed_at) : null,
    createdBy: String(row.created_by || ""),
    createdAt: Number(row.created_at || 0),
    updatedAt: Number(row.updated_at || 0),
    revokedAt: row.revoked_at ? Number(row.revoked_at) : null,
    revokeReason: String(row.revoke_reason || ""),
  };
}

function deriveAuthenticityForOrigin(
  originType: PreviousPaperOriginType,
  hasVerifiedSourceDoc: boolean
): PreviousPaperAuthenticityStatus {
  if (originType === "generated_mock") return "generated";
  if (originType === "official_original") {
    return hasVerifiedSourceDoc ? "official_verified" : "unverified";
  }
  return "admin_labelled";
}

export async function importPreviousPaperRecord(params: {
  db: D1Database;
  examId: string;
  title: string;
  originType: PreviousPaperOriginType;
  sourceDocumentId?: string;
  pdfSha256?: string;
  sourceUrl?: string;
  boardKey?: string;
  postKey?: string;
  stageKey?: string;
  paperKey?: string;
  subjectKey?: string;
  examYear: number;
  pageRange?: string;
  questionCount?: number;
  writtenMarks?: number;
  timeLimitMinutes?: number;
  negativeMarkingText?: string;
  createdBy: string;
  nowMs?: number;
}): Promise<PreviousPaperRecord> {
  const nowMs = params.nowMs ?? Date.now();
  const examId = params.examId.trim();
  const year = Math.floor(Number(params.examYear || 0));
  if (!examId) throw new Error("examId is required");
  if (!Number.isInteger(year) || year < 1990 || year > 2100) {
    throw new Error("examYear must be an integer between 1990 and 2100");
  }
  if (!["official_original", "admin_labelled_pyq", "generated_mock"].includes(params.originType)) {
    throw new Error("Invalid originType");
  }

  let verifiedSourceDoc = false;
  const sourceDocId = String(params.sourceDocumentId || "").trim();
  if (sourceDocId && params.originType === "official_original") {
    const doc = await params.db
      .prepare(
        "SELECT id, verification_status, approved_at, revoked_at FROM official_documents WHERE id = ? LIMIT 1"
      )
      .bind(sourceDocId)
      .first<{ id: string; verification_status: string; approved_at: number | null; revoked_at: number | null }>()
      .catch(() => null);
    if (doc && doc.verification_status === "verified_official" && doc.approved_at && !doc.revoked_at) {
      verifiedSourceDoc = true;
    }
  }

  // Never invent official_verified authenticity when source document isn't verified & approved!
  const effectiveOrigin: PreviousPaperOriginType =
    params.originType === "official_original" && !verifiedSourceDoc
      ? "admin_labelled_pyq"
      : params.originType;
  const authenticity = deriveAuthenticityForOrigin(effectiveOrigin, verifiedSourceDoc);

  const id = `pyq_${year}_${nowMs.toString(36)}_${Math.random().toString(36).slice(2, 7)}`;
  const title = sanitizeUntrustedPdfText(params.title || `${examId} ${year} Paper`, 200);
  await params.db
    .prepare(
      `INSERT INTO previous_paper_records (
         id, exam_id, title, origin_type, authenticity_status,
         source_document_id, pdf_sha256, source_url,
         board_key, post_key, stage_key, paper_key, subject_key,
         exam_year, page_range, question_count, written_marks, time_limit_minutes, negative_marking_text,
         review_status, review_notes, reviewed_by, reviewed_at,
         created_by, created_at, updated_at, revoked_at, revoke_reason
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending_review', '', '', NULL, ?, ?, ?, NULL, '')`
    )
    .bind(
      id,
      examId,
      title,
      effectiveOrigin,
      authenticity,
      sourceDocId,
      String(params.pdfSha256 || "").trim().toLowerCase(),
      String(params.sourceUrl || "").trim(),
      String(params.boardKey || "").trim().toLowerCase(),
      String(params.postKey || "").trim().toLowerCase(),
      String(params.stageKey || "").trim().toLowerCase(),
      String(params.paperKey || "").trim().toLowerCase(),
      String(params.subjectKey || "").trim().toLowerCase(),
      year,
      String(params.pageRange || "").trim(),
      Math.max(0, Math.floor(Number(params.questionCount || 0))),
      Math.max(0, Number(params.writtenMarks || 0)),
      Math.max(0, Math.floor(Number(params.timeLimitMinutes || 0))),
      String(params.negativeMarkingText || "").trim(),
      params.createdBy.trim(),
      nowMs,
      nowMs
    )
    .run();
  const row = await params.db
    .prepare("SELECT * FROM previous_paper_records WHERE id = ? LIMIT 1")
    .bind(id)
    .first();
  return mapRow(row);
}

export async function reviewPreviousPaperRecord(params: {
  db: D1Database;
  paperId: string;
  decision: "approved" | "rejected";
  reviewNotes?: string;
  reviewedBy: string;
  nowMs?: number;
}): Promise<PreviousPaperRecord | null> {
  const nowMs = params.nowMs ?? Date.now();
  await params.db
    .prepare(
      `UPDATE previous_paper_records
       SET review_status = ?, review_notes = ?, reviewed_by = ?, reviewed_at = ?, updated_at = ?
       WHERE id = ? AND revoked_at IS NULL`
    )
    .bind(
      params.decision,
      sanitizeUntrustedPdfText(params.reviewNotes || "", 400),
      params.reviewedBy.trim(),
      nowMs,
      nowMs,
      params.paperId.trim()
    )
    .run();
  const row = await params.db
    .prepare("SELECT * FROM previous_paper_records WHERE id = ? LIMIT 1")
    .bind(params.paperId.trim())
    .first();
  return row ? mapRow(row) : null;
}

export async function revokePreviousPaperRecord(params: {
  db: D1Database;
  paperId: string;
  reason: string;
  revokedBy: string;
  nowMs?: number;
}): Promise<boolean> {
  const nowMs = params.nowMs ?? Date.now();
  const res = await params.db
    .prepare(
      `UPDATE previous_paper_records
       SET authenticity_status = 'revoked', review_status = 'rejected',
           revoked_at = ?, revoke_reason = ?, reviewed_by = ?, updated_at = ?
       WHERE id = ?`
    )
    .bind(nowMs, sanitizeUntrustedPdfText(params.reason || "Revoked", 300), params.revokedBy.trim(), nowMs, params.paperId.trim())
    .run();
  return Number(res?.meta?.changes || 0) > 0;
}

export async function upsertPreviousPaperQuestionEvidence(params: {
  db: D1Database;
  paperId: string;
  questionNumber: number;
  questionId?: string;
  topic: string;
  subtopic?: string;
  sourcePage?: number | null;
  excerpt?: string;
  confidence?: "high" | "medium" | "low";
  verifiedBy: string;
  nowMs?: number;
}): Promise<PreviousPaperQuestionEvidence> {
  const nowMs = params.nowMs ?? Date.now();
  const qNum = Math.max(1, Math.floor(Number(params.questionNumber || 1)));
  const id = `pyqq_${params.paperId.slice(0, 12)}_${qNum}`;
  const topic = sanitizeUntrustedPdfText(params.topic || "", 120);
  const subtopic = sanitizeUntrustedPdfText(params.subtopic || "", 120);
  const excerpt = sanitizeUntrustedPdfText(params.excerpt || "", 500);
  const conf = params.confidence === "high" || params.confidence === "low" ? params.confidence : "medium";
  await params.db
    .prepare(
      `INSERT INTO previous_paper_question_evidence (
         id, paper_id, question_number, question_id, topic, subtopic,
         source_page, excerpt, confidence, verified_by, created_at
       ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(paper_id, question_number) DO UPDATE SET
         question_id = excluded.question_id,
         topic = excluded.topic,
         subtopic = excluded.subtopic,
         source_page = excluded.source_page,
         excerpt = excluded.excerpt,
         confidence = excluded.confidence,
         verified_by = excluded.verified_by`
    )
    .bind(
      id,
      params.paperId.trim(),
      qNum,
      String(params.questionId || "").trim(),
      topic,
      subtopic,
      params.sourcePage ?? null,
      excerpt,
      conf,
      params.verifiedBy.trim(),
      nowMs
    )
    .run();
  return {
    id,
    paperId: params.paperId.trim(),
    questionNumber: qNum,
    questionId: String(params.questionId || "").trim(),
    topic,
    subtopic,
    sourcePage: params.sourcePage ?? null,
    excerpt,
    confidence: conf,
    verifiedBy: params.verifiedBy.trim(),
    createdAt: nowMs,
  };
}

/**
 * Compute honest, supported-only PYQ pattern analytics for an exam/scope.
 * Excludes generated mocks, rejected/pending/revoked papers, and cross-scope papers.
 * Latest verified exam rules ALWAYS override historical PYQ schemes.
 */
export async function computePreviousPaperPatternSummary(params: {
  db: D1Database;
  examId: string;
  currentRules: {
    questionCount: number;
    timeLimitMinutes: number;
    negativeMarkingText: string;
    postKey?: string;
    stageKey?: string;
    paperKey?: string;
    subjectKey?: string;
  };
}): Promise<PreviousPaperPatternSummary> {
  const res = await params.db
    .prepare(
      `SELECT * FROM previous_paper_records
       WHERE exam_id = ? AND revoked_at IS NULL
       ORDER BY exam_year DESC, updated_at DESC`
    )
    .bind(params.examId.trim())
    .all();
  const allRows = (res.results || []).map(mapRow);
  const excludedGeneratedMockCount = allRows.filter((r) => r.originType === "generated_mock").length;
  const scopeMatches = (r: PreviousPaperRecord): boolean => {
    if (params.currentRules.postKey && r.postKey && r.postKey !== params.currentRules.postKey.toLowerCase()) return false;
    if (params.currentRules.stageKey && r.stageKey && r.stageKey !== params.currentRules.stageKey.toLowerCase()) return false;
    if (params.currentRules.paperKey && r.paperKey && r.paperKey !== params.currentRules.paperKey.toLowerCase()) return false;
    if (params.currentRules.subjectKey && r.subjectKey && r.subjectKey !== params.currentRules.subjectKey.toLowerCase()) return false;
    return true;
  };
  const eligible = allRows.filter(
    (r) => r.reviewStatus === "approved" && r.originType !== "generated_mock" && scopeMatches(r)
  );
  if (eligible.length === 0) {
    return {
      examId: params.examId.trim(),
      samplePaperCount: 0,
      officialOriginalCount: 0,
      adminLabelledPyqCount: 0,
      excludedGeneratedMockCount,
      sampleQuestionCount: 0,
      yearCoverage: [],
      topicDistribution: [],
      schemeChanges: [],
      isOfficialWeightage: false,
      latestRulesOverrideHistorical: true,
      note: "No approved official or admin-labelled PYQ records available for this exam scope; generating strictly from verified syllabus.",
    };
  }

  const officialOriginalCount = eligible.filter((r) => r.originType === "official_original").length;
  const adminLabelledPyqCount = eligible.filter((r) => r.originType === "admin_labelled_pyq").length;
  const yearCoverage = Array.from(new Set(eligible.map((r) => r.examYear))).sort((a, b) => a - b);

  const schemeChanges: string[] = [];
  for (const r of eligible) {
    if (r.questionCount > 0 && params.currentRules.questionCount > 0 && r.questionCount !== params.currentRules.questionCount) {
      schemeChanges.push(
        `${r.examYear} paper had ${r.questionCount} questions; current verified rules specify ${params.currentRules.questionCount}.`
      );
    }
    if (r.timeLimitMinutes > 0 && params.currentRules.timeLimitMinutes > 0 && r.timeLimitMinutes !== params.currentRules.timeLimitMinutes) {
      schemeChanges.push(
        `${r.examYear} paper had ${r.timeLimitMinutes} min; current verified rules specify ${params.currentRules.timeLimitMinutes} min.`
      );
    }
  }

  // Load topic evidence strictly for eligible paper IDs.
  const placeholders = eligible.map(() => "?").join(", ");
  const evRes = await params.db
    .prepare(
      `SELECT topic, COUNT(*) AS cnt FROM previous_paper_question_evidence
       WHERE paper_id IN (${placeholders}) AND TRIM(topic) != ''
       GROUP BY topic ORDER BY cnt DESC`
    )
    .bind(...eligible.map((r) => r.id))
    .all<{ topic: string; cnt: number }>()
    .catch(() => ({ results: [] as Array<{ topic: string; cnt: number }> }));

  const topicRows = evRes.results || [];
  const sampleQuestionCount = topicRows.reduce((acc, r) => acc + Number(r.cnt || 0), 0);
  const topicDistribution =
    sampleQuestionCount > 0
      ? topicRows.map((r) => ({
          topic: String(r.topic),
          count: Number(r.cnt || 0),
          sharePct: Math.round((Number(r.cnt || 0) * 1000) / sampleQuestionCount) / 10,
        }))
      : [];

  return {
    examId: params.examId.trim(),
    samplePaperCount: eligible.length,
    officialOriginalCount,
    adminLabelledPyqCount,
    excludedGeneratedMockCount,
    sampleQuestionCount,
    yearCoverage,
    topicDistribution,
    schemeChanges: Array.from(new Set(schemeChanges)),
    isOfficialWeightage: false,
    latestRulesOverrideHistorical: true,
    note: `Observed from ${eligible.length} approved paper(s) (${officialOriginalCount} official original, ${adminLabelledPyqCount} admin-labelled). Current verified rules take precedence over historical schemes.`,
  };
}
