// ============================================================================
// Question Freshness, Fingerprinting, Token-Shingle Jaccard & Dedupe Helpers
// ============================================================================

export type QuestionDepthLevel = "standard" | "twisted" | "deep";

export interface ExistingQuestionDedupeEntry {
  id: string;
  questionText: string;
  topic?: string;
  fingerprint?: string;
  conceptKey?: string;
}

export interface QuestionMatchResult {
  fingerprint: string;
  conceptKey: string;
  bestMatchId: string | null;
  similarityScore: number;
  depthLevel: QuestionDepthLevel;
  isDuplicate: boolean;
}

export interface NearDuplicatePair {
  questionId: string;
  duplicateOfId: string;
  similarityScore: number;
  sourceType: "bank" | "generated_test";
  questionText: string;
  matchedQuestionText: string;
  topic: string;
  depthLevel: QuestionDepthLevel;
}

const CONCEPT_STOPWORDS = new Set([
  "the", "is", "are", "was", "were", "am", "be", "been", "being",
  "a", "an", "and", "or", "but", "if", "then", "else", "when", "where",
  "who", "whom", "whose", "which", "what", "why", "how", "that", "this",
  "these", "those", "of", "in", "on", "at", "to", "for", "from", "by",
  "with", "about", "into", "through", "during", "before", "after", "above",
  "below", "between", "under", "again", "further", "once", "here", "there",
  "all", "any", "both", "each", "few", "more", "most", "other", "some",
  "such", "no", "nor", "not", "only", "own", "same", "so", "than", "too",
  "very", "can", "will", "just", "should", "now", "following", "consider",
  "statements", "statement", "correct", "incorrect", "true", "false",
  "choose", "select", "option", "options", "among", "given", "question",
  "pair", "pairs", "match", "list", "one", "two", "three", "four",
]);

/**
 * Normalizes a question stem for deterministic cross-bank deduplication.
 * Strips whitespace, punctuation noise, and leading question numbers (e.g. "Q1.", "12)").
 */
export function normalizeForDedupe(text: string): string {
  return String(text || "")
    .toLowerCase()
    .replace(/^\s*(?:q\.?\s*)?\d+\s*[.):-]\s*/i, "")
    .replace(/[^\p{L}\p{N}\s]/gu, " ")
    .replace(/\s+/g, " ")
    .trim();
}

/**
 * Synchronous deterministic 64-bit FNV-1a hex fingerprint (16 lowercase hex chars)
 * for normalized question stems.
 */
export function computeQuestionFingerprint(text: string): string {
  const normalized = normalizeForDedupe(text);
  if (!normalized) return "";
  let h1 = 0x811c9dc5;
  let h2 = 0x811c9dc5 ^ 0x9e3779b9;
  for (let i = 0; i < normalized.length; i++) {
    const code = normalized.charCodeAt(i);
    h1 ^= code;
    h1 = Math.imul(h1, 0x01000193) >>> 0;
    h2 ^= code + ((i + 1) & 0xff);
    h2 = Math.imul(h2, 0x01000193) >>> 0;
  }
  return h1.toString(16).padStart(8, "0") + h2.toString(16).padStart(8, "0");
}

/**
 * Tokenizes normalized text into word k-shingles (default k=3).
 * Falls back to unigrams when stem has fewer than k tokens.
 */
export function computeTokenShingles(text: string, k: number = 2): Set<string> {
  const norm = normalizeForDedupe(text);
  if (!norm) return new Set();
  const tokens = norm.split(" ").filter(Boolean);
  if (tokens.length === 0) return new Set();
  const safeK = Math.max(1, k);
  if (tokens.length < safeK) {
    return new Set(tokens);
  }
  const shingles = new Set<string>();
  for (let i = 0; i <= tokens.length - safeK; i++) {
    shingles.add(tokens.slice(i, i + safeK).join(" "));
  }
  return shingles;
}

/**
 * Computes Jaccard similarity (0..1) between two shingle sets.
 */
export function jaccardSimilarity(a: Set<string>, b: Set<string>): number {
  if (a.size === 0 || b.size === 0) return 0;
  let intersection = 0;
  const [smaller, larger] = a.size <= b.size ? [a, b] : [b, a];
  for (const item of smaller) {
    if (larger.has(item)) intersection++;
  }
  const union = a.size + b.size - intersection;
  if (union <= 0) return 0;
  return Math.round((intersection / union) * 10000) / 10000;
}

/**
 * Computes shingle Jaccard similarity directly between two raw question stems.
 * Exact normalized match always returns 1.
 */
export function computeStemSimilarity(textA: string, textB: string, shingleSize: number = 2): number {
  const normA = normalizeForDedupe(textA);
  const normB = normalizeForDedupe(textB);
  if (!normA || !normB) return 0;
  if (normA === normB) return 1;
  return jaccardSimilarity(
    computeTokenShingles(normA, shingleSize),
    computeTokenShingles(normB, shingleSize)
  );
}

/**
 * Extracts a compact concept key from a question stem (+ optional topic)
 * to recognize twisted/deep re-tests of the same high-yield concept.
 */
export function extractConceptKey(questionText: string, topic: string = ""): string {
  const norm = normalizeForDedupe(questionText);
  const tokens = norm
    .split(" ")
    .filter((t) => t.length >= 3 && !CONCEPT_STOPWORDS.has(t));
  const uniqueTokens: string[] = [];
  const seen = new Set<string>();
  for (const tok of tokens) {
    if (!seen.has(tok)) {
      seen.add(tok);
      uniqueTokens.push(tok);
    }
  }
  uniqueTokens.sort((a, b) => b.length - a.length || a.localeCompare(b));
  const core = uniqueTokens.slice(0, 5).sort().join("_");
  const topicPrefix = normalizeForDedupe(topic).replace(/\s+/g, "_").slice(0, 24);
  if (topicPrefix && core) return `${topicPrefix}:${core}`.slice(0, 96);
  return (core || topicPrefix || "general").slice(0, 96);
}

/**
 * Detects whether a question uses deep/analytical framing (assertion-reason,
 * multi-statement, chronological/matching, or reverse exception logic).
 */
export function detectQuestionDepth(questionText: string): QuestionDepthLevel {
  const lower = String(questionText || "").toLowerCase();
  if (
    /\bassertion\b|\breason\b|\bconsider the following statements?\b|\bstatement\s*(?:i|ii|1|2)\b|\bmatch\s+(?:list|column|the following)\b|\bchronological\b|\barrange the following\b|\bwhich of the following is (?:not|incorrect)\b|\bexcept\b|\bhow many of the above\b/.test(
      lower
    )
  ) {
    return "deep";
  }
  return "standard";
}

/**
 * Classifies a candidate question against existing exam questions.
 * - `similarityScore >= duplicateThreshold` (default 0.72) => `isDuplicate: true`
 * - `0.40..0.71` or same concept with `>= 0.25` => `depthLevel: "twisted"`
 * - analytical framing => `depthLevel: "deep"`
 */
export function classifyQuestionMatch(
  candidateText: string,
  candidateTopic: string,
  existingEntries: ExistingQuestionDedupeEntry[],
  duplicateThreshold: number = 0.72
): QuestionMatchResult {
  const normCandidate = normalizeForDedupe(candidateText);
  const fingerprint = computeQuestionFingerprint(normCandidate);
  const conceptKey = extractConceptKey(normCandidate, candidateTopic);
  const candidateShingles = computeTokenShingles(normCandidate, 2);

  let bestMatchId: string | null = null;
  let bestScore = 0;
  let sameConceptMatch = false;

  for (const entry of existingEntries) {
    const entryNorm = normalizeForDedupe(entry.questionText);
    if (!entryNorm) continue;
    const entryFp = entry.fingerprint || computeQuestionFingerprint(entryNorm);
    let score = 0;
    if (fingerprint && entryFp && fingerprint === entryFp && normCandidate === entryNorm) {
      score = 1;
    } else {
      score = jaccardSimilarity(candidateShingles, computeTokenShingles(entryNorm, 2));
    }
    const entryConcept = entry.conceptKey || extractConceptKey(entryNorm, entry.topic || "");
    if (entryConcept && entryConcept === conceptKey) {
      sameConceptMatch = true;
    }
    if (score > bestScore) {
      bestScore = score;
      bestMatchId = entry.id;
    }
    if (bestScore >= 1) break;
  }

  const isDuplicate = bestScore >= duplicateThreshold;
  let depthLevel: QuestionDepthLevel = detectQuestionDepth(candidateText);
  if (!isDuplicate && (bestScore >= 0.40 || (sameConceptMatch && bestScore >= 0.25))) {
    depthLevel = "twisted";
  }

  return {
    fingerprint,
    conceptKey,
    bestMatchId,
    similarityScore: bestScore,
    depthLevel,
    isDuplicate,
  };
}

/**
 * Scans a list of exam questions for near-duplicate pairs.
 * Keeps the earliest occurrence as canonical and marks subsequent matches.
 */
export function findNearDuplicatePairs(
  items: Array<{
    id: string;
    sourceType: "bank" | "generated_test";
    questionText: string;
    topic?: string;
    depthLevel?: string;
  }>,
  duplicateThreshold: number = 0.72
): {
  pairs: NearDuplicatePair[];
  classifications: Map<string, QuestionMatchResult>;
} {
  const seen: ExistingQuestionDedupeEntry[] = [];
  const pairs: NearDuplicatePair[] = [];
  const classifications = new Map<string, QuestionMatchResult>();

  for (const item of items) {
    const match = classifyQuestionMatch(
      item.questionText,
      item.topic || "",
      seen,
      duplicateThreshold
    );
    const preservedDepth: QuestionDepthLevel =
      item.depthLevel === "twisted" || item.depthLevel === "deep"
        ? item.depthLevel
        : match.depthLevel;

    // Respect explicit "kept as twisted variant" unless exact stem
    const effectiveDuplicate =
      item.depthLevel === "twisted" && match.similarityScore < 0.99
        ? false
        : match.isDuplicate;

    classifications.set(item.id, {
      ...match,
      depthLevel: preservedDepth,
      isDuplicate: effectiveDuplicate,
    });

    if (effectiveDuplicate && match.bestMatchId) {
      const matched = seen.find((s) => s.id === match.bestMatchId);
      pairs.push({
        questionId: item.id,
        duplicateOfId: match.bestMatchId,
        similarityScore: match.similarityScore,
        sourceType: item.sourceType,
        questionText: item.questionText,
        matchedQuestionText: matched?.questionText || "",
        topic: item.topic || "",
        depthLevel: preservedDepth,
      });
    } else {
      seen.push({
        id: item.id,
        questionText: item.questionText,
        topic: item.topic || "",
        fingerprint: match.fingerprint,
        conceptKey: match.conceptKey,
      });
    }
  }

  return { pairs, classifications };
}
