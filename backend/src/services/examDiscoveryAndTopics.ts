// ============================================================================
// India Exam AI Auto-Discovery & Exam Topics Auto-Generation Service
// ============================================================================

import { Context } from "hono";
import { completeJsonWithRouter, getConfiguredProviders } from "./aiProviderRouter";
import { Env, ExamRow, ExamTopicRow } from "../types";
import { parseNegativeMarking } from "../routes/exams";

export interface DiscoveredTopicBlueprint {
  title: string;
  unitName: string;
  weight: number;
}

export interface DiscoveredSubExamBlueprint {
  examName: string;
  timeLimitMinutes: number;
  questionCount: number;
  negativeMarkingText: string;
  syllabusOutline: string;
  topics: DiscoveredTopicBlueprint[];
}

export interface DiscoveredExamBlueprint {
  examName: string;
  category: string;
  timeLimitMinutes: number;
  questionCount: number;
  negativeMarkingText: string;
  aiLanguage: "bilingual";
  customPrompt: "";
  cutoffs: Record<string, number>;
  syllabusOutline: string;
  subExams: DiscoveredSubExamBlueprint[];
  topics: DiscoveredTopicBlueprint[];
}

export function hasConfiguredAiSecrets(env: Env): boolean {
  return getConfiguredProviders(env).length > 0;
}

function normalizeCutoffsObject(raw: any): Record<string, number> {
  const defaults: Record<string, number> = {
    General: 65,
    OBC: 60,
    SC: 52,
    ST: 48,
    EWS: 60,
  };
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return defaults;
  const out: Record<string, number> = {};
  for (const key of ["General", "OBC", "SC", "ST", "EWS"]) {
    const val = Number(raw[key] ?? raw[key.toLowerCase()]);
    if (Number.isFinite(val) && val >= 0) {
      out[key] = Math.round(val * 100) / 100;
    } else {
      out[key] = defaults[key];
    }
  }
  return out;
}

export function normalizeDiscoveredTopics(rawTopics: unknown, maxCount: number = 24): DiscoveredTopicBlueprint[] {
  if (!Array.isArray(rawTopics)) return [];
  const seen = new Set<string>();
  const out: DiscoveredTopicBlueprint[] = [];
  for (const item of rawTopics) {
    if (!item) continue;
    const title = typeof item === "string"
      ? item.trim()
      : String((item as any).title || (item as any).name || (item as any).topic || "").trim();
    if (!title) continue;
    const key = title.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    const unitName = typeof item === "object"
      ? String((item as any).unitName || (item as any).unit_name || (item as any).unit || "").trim().slice(0, 120)
      : "";
    const rawWeight = typeof item === "object" ? Number((item as any).weight ?? (item as any).syllabusWeight ?? 0) : 0;
    const weight = Number.isFinite(rawWeight) && rawWeight >= 0 ? Math.min(100, Math.round(rawWeight)) : 0;
    out.push({
      title: title.slice(0, 160),
      unitName,
      weight,
    });
    if (out.length >= maxCount) break;
  }
  return out;
}

function clampMinutes(raw: unknown, fallback: number = 120): number {
  const n = Math.round(Number(raw));
  return Number.isFinite(n) && n >= 1 && n <= 600 ? n : fallback;
}

function clampQuestions(raw: unknown, fallback: number = 100): number {
  const n = Math.round(Number(raw));
  return Number.isFinite(n) && n >= 1 && n <= 250 ? n : fallback;
}

function safeNegText(raw: unknown, fallback: string = "1/3"): string {
  const str = String(raw ?? fallback).trim();
  return parseNegativeMarking(str) ? str : fallback;
}

export function normalizeExamBlueprint(raw: any): DiscoveredExamBlueprint | null {
  if (!raw || typeof raw !== "object") return null;
  const examName = String(raw.examName || raw.exam_name || raw.name || "").trim().slice(0, 140);
  if (!examName) return null;
  const category = String(raw.category || "Competitive").trim().slice(0, 80) || "Competitive";
  const timeLimitMinutes = clampMinutes(raw.timeLimitMinutes ?? raw.time_limit_minutes, 120);
  const questionCount = clampQuestions(raw.questionCount ?? raw.question_count, 100);
  const negativeMarkingText = safeNegText(raw.negativeMarkingText ?? raw.negative_marking_text, "1/3");
  const syllabusOutline = String(raw.syllabusOutline ?? raw.syllabus_outline ?? "").trim().slice(0, 4000);
  const topics = normalizeDiscoveredTopics(raw.topics, 24);
  const subExamsRaw = Array.isArray(raw.subExams) ? raw.subExams : Array.isArray(raw.sub_exams) ? raw.sub_exams : [];
  const subExams: DiscoveredSubExamBlueprint[] = [];
  const seenSub = new Set<string>();
  for (const s of subExamsRaw) {
    if (!s || typeof s !== "object") continue;
    const subName = String(s.examName || s.exam_name || s.name || "").trim().slice(0, 140);
    if (!subName || seenSub.has(subName.toLowerCase())) continue;
    seenSub.add(subName.toLowerCase());
    subExams.push({
      examName: subName,
      timeLimitMinutes: clampMinutes(s.timeLimitMinutes ?? s.time_limit_minutes, timeLimitMinutes),
      questionCount: clampQuestions(s.questionCount ?? s.question_count, questionCount),
      negativeMarkingText: safeNegText(s.negativeMarkingText ?? s.negative_marking_text, negativeMarkingText),
      syllabusOutline: String(s.syllabusOutline ?? s.syllabus_outline ?? "").trim().slice(0, 4000),
      topics: normalizeDiscoveredTopics(s.topics, 20),
    });
    if (subExams.length >= 8) break;
  }
  return {
    examName,
    category,
    timeLimitMinutes,
    questionCount,
    negativeMarkingText,
    aiLanguage: "bilingual",
    customPrompt: "",
    cutoffs: normalizeCutoffsObject(raw.cutoffs),
    syllabusOutline,
    subExams,
    topics,
  };
}

export async function discoverIndianExamsWithAi(
  env: Env,
  params: { query?: string; category?: string; count?: number },
  fetchFn: typeof fetch = fetch
): Promise<{ blueprints: DiscoveredExamBlueprint[]; provider: string; model: string }> {
  const count = Math.max(1, Math.min(8, Math.round(Number(params.count ?? 5) || 5)));
  const query = String(params.query || "").trim();
  const category = String(params.category || "").trim();

  const systemPrompt =
    "You are an expert Indian Competitive Exam Curriculum Architect. Output ONLY valid JSON (no markdown fences or commentary).";
  const userPrompt = `Discover ${count} authentic Indian competitive/recruitment/entrance exams matching:
Query: ${query || "Popular high-demand Indian government & competitive exams"}
Category/Board Focus: ${category || "All major boards (RPSC/RSSB, SSC, UPSC, Railways, Banking, Teaching, Defence, Police)"}

Requirements for each blueprint:
- Official exam pattern: accurate timeLimitMinutes (1..600), questionCount (1..250), negativeMarkingText (like "1/3", "0.25", or "0").
- aiLanguage MUST ALWAYS be "bilingual".
- customPrompt MUST ALWAYS be "" (empty string).
- Realistic category cutoffs (General, OBC, SC, ST, EWS as percentage numbers 0..100).
- Latest structured syllabusOutline (concise unit breakdown).
- Optional subExams[] ONLY for multi-paper/tier exams (e.g. Prelims/Mains or Paper 1/Paper 2), each with its own topics[].
- topics[]: 6 to 14 structured syllabus topics with { "title": "...", "unitName": "...", "weight": <integer 1..100> }.

Return JSON object:
{
  "exams": [
    {
      "examName": "...",
      "category": "...",
      "timeLimitMinutes": 120,
      "questionCount": 100,
      "negativeMarkingText": "1/3",
      "aiLanguage": "bilingual",
      "customPrompt": "",
      "cutoffs": { "General": 65, "OBC": 60, "SC": 52, "ST": 48, "EWS": 60 },
      "syllabusOutline": "...",
      "subExams": [],
      "topics": [{ "title": "...", "unitName": "...", "weight": 15 }]
    }
  ]
}`;

  const res = await completeJsonWithRouter<any>(env, systemPrompt, userPrompt, fetchFn);
  const rawList = Array.isArray(res.data)
    ? res.data
    : Array.isArray(res.data?.exams)
    ? res.data.exams
    : Array.isArray(res.data?.blueprints)
    ? res.data.blueprints
    : Array.isArray(res.data?.data)
    ? res.data.data
    : [];

  const blueprints: DiscoveredExamBlueprint[] = [];
  for (const item of rawList) {
    const bp = normalizeExamBlueprint(item);
    if (bp) blueprints.push(bp);
    if (blueprints.length >= count) break;
  }
  return { blueprints, provider: res.provider, model: res.model };
}

export async function autoGenerateTopicsForExam(
  env: Env,
  exam: Pick<ExamRow, "id" | "exam_name" | "category" | "syllabus" | "syllabus_outline">,
  fetchFn: typeof fetch = fetch
): Promise<{
  insertedTopics: ExamTopicRow[];
  totalTopics: number;
  skippedReason?: string;
}> {
  if (!hasConfiguredAiSecrets(env)) {
    return { insertedTopics: [], totalTopics: 0, skippedReason: "no_ai_secrets" };
  }

  const db = env.DB;
  const existingRes = await db
    .prepare("SELECT * FROM exam_topics WHERE exam_id = ? ORDER BY sort_order ASC")
    .bind(exam.id)
    .all<ExamTopicRow>();
  const existing = existingRes.results || [];
  const existingTitles = new Set(existing.map((t) => String(t.title || "").trim().toLowerCase()));
  let nextOrder = existing.reduce((max, t) => Math.max(max, Number(t.sort_order ?? 0) + 1), 0);

  const syllabusContext = [exam.syllabus_outline, exam.syllabus]
    .map((s) => String(s || "").trim())
    .filter(Boolean)
    .join("\n");

  const systemPrompt =
    "You are an Indian Competitive Exam Syllabus Designer. Output ONLY valid JSON (no markdown or commentary).";
  const userPrompt = `Break down the exam "${exam.exam_name}" (Category: ${exam.category || "Competitive"}) into 8 to 15 well-structured, test-ready syllabus topics.
${syllabusContext ? `Syllabus context:\n${syllabusContext.slice(0, 3000)}\n` : ""}
Return JSON object:
{
  "topics": [
    { "title": "Topic Name", "unitName": "Broad Subject/Unit", "weight": 12 }
  ]
}`;

  const aiRes = await completeJsonWithRouter<any>(env, systemPrompt, userPrompt, fetchFn);
  const rawTopics = Array.isArray(aiRes.data)
    ? aiRes.data
    : Array.isArray(aiRes.data?.topics)
    ? aiRes.data.topics
    : Array.isArray(aiRes.data?.data)
    ? aiRes.data.data
    : [];
  const candidates = normalizeDiscoveredTopics(rawTopics, 20);
  const nowIso = new Date().toISOString();
  const insertedTopics: ExamTopicRow[] = [];
  const stmts: D1PreparedStatement[] = [];

  for (const cand of candidates) {
    if (existingTitles.has(cand.title.toLowerCase())) continue;
    existingTitles.add(cand.title.toLowerCase());
    const row: ExamTopicRow = {
      id: crypto.randomUUID(),
      exam_id: exam.id,
      title: cand.title,
      unit_name: cand.unitName,
      syllabus_weight: cand.weight,
      sort_order: nextOrder++,
      is_active: 1,
      created_at: nowIso,
      updated_at: nowIso,
    };
    insertedTopics.push(row);
    stmts.push(
      db
        .prepare(
          `INSERT INTO exam_topics (id, exam_id, title, unit_name, syllabus_weight, sort_order, is_active, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?)`
        )
        .bind(
          row.id,
          row.exam_id,
          row.title,
          row.unit_name || "",
          row.syllabus_weight || 0,
          row.sort_order || 0,
          nowIso,
          nowIso
        )
    );
  }

  if (stmts.length > 0) {
    await db.batch(stmts);
  }

  return {
    insertedTopics,
    totalTopics: existing.length + insertedTopics.length,
  };
}

/**
 * Triggers non-blocking background topic auto-generation for a newly created
 * Leaf Exam or Sub-Exam using `c.executionCtx.waitUntil(...)`.
 * Gracefully no-ops when AI secrets are absent or ExecutionContext is missing.
 */
export function scheduleBackgroundTopicAutoGeneration(
  c: Context<{ Bindings: Env; Variables: any }, any, any>,
  exam: Pick<ExamRow, "id" | "exam_name" | "category" | "syllabus" | "syllabus_outline">
): boolean {
  if (!hasConfiguredAiSecrets(c.env)) {
    return false;
  }
  const task = autoGenerateTopicsForExam(c.env, exam).catch(() => ({
    insertedTopics: [],
    totalTopics: 0,
    skippedReason: "background_error",
  }));
  try {
    const ctx = c.executionCtx;
    if (ctx && typeof ctx.waitUntil === "function") {
      ctx.waitUntil(task);
      return true;
    }
  } catch {
    // Hono throws if ExecutionContext is absent (e.g. unit test app.request without ctx).
  }
  return false;
}
