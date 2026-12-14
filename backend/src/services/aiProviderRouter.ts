// ============================================================================
// Google Gemini AI Router (Sole AI Provider for EVE Test Factory & JSON Tasks)
// ============================================================================

import {
  buildGeminiThinkingConfig,
  classifyGeminiError,
  GeminiErrorCode,
  GeminiProviderError,
  GeneratedQuestionItem,
  generateQuestions as generateWithGemini,
  getGeminiApiKeys,
  getModelChain,
  PromptGenerationOptions,
} from "../ai/generator";
import { Env } from "../types";
import {
  AiThinkingLevel,
  DEFAULT_AI_TIMEOUT_MS,
  DEFAULT_GEMINI_MODEL,
  MAX_AI_TIMEOUT_MS,
  MIN_AI_TIMEOUT_MS,
  normalizeAiModel,
  normalizeAiThinkingLevel,
  readAppConfig,
} from "../util/appConfig";
import { trackGeminiCall } from "../util/usageTracker";

export type AiConcreteProvider = "gemini";
export type AiProviderMode = "gemini";

export interface AiRouterResult {
  questions: GeneratedQuestionItem[];
  provider: AiConcreteProvider;
  model: string;
}

export interface AiRouterOptions extends PromptGenerationOptions {
  aiProvider?: string;
  aiModel?: string;
  aiThinkingLevel?: string;
  aiTimeoutMs?: number;
}

export const DEFAULT_GEMINI_ROUTER_MODEL = DEFAULT_GEMINI_MODEL;

export function getConfiguredProviders(env: Env): AiConcreteProvider[] {
  return getGeminiApiKeys(env).length > 0 ? ["gemini"] : [];
}

export interface AiRouterTextResult<T = unknown> {
  data: T;
  rawText: string;
  provider: AiConcreteProvider;
  model: string;
}

function extractJsonTextFromAiOutput(rawText: string): unknown {
  let text = String(rawText || "").trim();
  if (!text) throw new Error("Empty text from Gemini");
  const fenceMatch = text.match(/```(?:json)?\s*([\s\S]*?)\s*```/);
  if (fenceMatch) {
    text = fenceMatch[1].trim();
  }
  try {
    return JSON.parse(text);
  } catch {
    const firstBracket = text.indexOf("[");
    const lastBracket = text.lastIndexOf("]");
    const firstBrace = text.indexOf("{");
    const lastBrace = text.lastIndexOf("}");
    const trySlice = (start: number, end: number) => {
      if (start !== -1 && end > start) {
        try {
          return JSON.parse(text.substring(start, end + 1));
        } catch {}
      }
      return undefined;
    };
    if (firstBrace !== -1 && (firstBracket === -1 || firstBrace < firstBracket)) {
      const obj = trySlice(firstBrace, lastBrace);
      if (obj !== undefined) return obj;
      const arr = trySlice(firstBracket, lastBracket);
      if (arr !== undefined) return arr;
    } else {
      const arr = trySlice(firstBracket, lastBracket);
      if (arr !== undefined) return arr;
      const obj = trySlice(firstBrace, lastBrace);
      if (obj !== undefined) return obj;
    }
    throw new Error("Failed to parse JSON from Gemini response");
  }
}

async function resolveGeminiRouterSettings(
  env: Env,
  options: { aiModel?: string; aiThinkingLevel?: string; thinkingLevel?: string; aiTimeoutMs?: number; timeoutMs?: number } = {}
): Promise<{
  preferredModel: string;
  modelChain: string[];
  thinkingLevel: AiThinkingLevel;
  timeoutMs: number;
  candidateKeys: string[];
}> {
  const candidateKeys = getGeminiApiKeys(env);
  if (candidateKeys.length === 0) {
    throw new GeminiProviderError(
      GeminiErrorCode.CONFIGURATION_MISSING,
      500,
      "Gemini API key is not configured (GEMINI_API_KEY / GEMINI_API_KEYS)."
    );
  }

  let configModel = options.aiModel;
  let configThinking = options.aiThinkingLevel ?? options.thinkingLevel;
  let rawTimeout = options.aiTimeoutMs ?? options.timeoutMs;

  if ((configModel === undefined || configThinking === undefined || rawTimeout === undefined) && env.DB) {
    try {
      const cfg = await readAppConfig(env.DB);
      if (configModel === undefined) configModel = cfg.aiModel;
      if (configThinking === undefined) configThinking = cfg.aiThinkingLevel;
      if (rawTimeout === undefined) rawTimeout = cfg.aiTimeoutMs;
    } catch {}
  }

  const normalizedModel = normalizeAiModel(configModel);
  const baseChain = getModelChain(env);
  const preferredModel = normalizedModel || baseChain[0] || DEFAULT_GEMINI_MODEL;
  const modelChain = [preferredModel, ...baseChain.filter((m) => m !== preferredModel)];
  const thinkingLevel = normalizeAiThinkingLevel(configThinking);

  const numTimeout = Number(rawTimeout ?? DEFAULT_AI_TIMEOUT_MS);
  const timeoutMs =
    Number.isFinite(numTimeout) && numTimeout >= MIN_AI_TIMEOUT_MS && numTimeout <= MAX_AI_TIMEOUT_MS
      ? Math.floor(numTimeout)
      : DEFAULT_AI_TIMEOUT_MS;

  return { preferredModel, modelChain, thinkingLevel, timeoutMs, candidateKeys };
}

/**
 * Runs a single structured JSON completion using Google Gemini with configured
 * model, thinkingConfig, and key rotation/model fallback.
 */
export async function completeJsonWithRouter<T = unknown>(
  env: Env,
  systemPrompt: string,
  userPrompt: string,
  fetchFn: typeof fetch = fetch,
  options: { aiProvider?: string; aiModel?: string; aiThinkingLevel?: string; aiTimeoutMs?: number } = {}
): Promise<AiRouterTextResult<T>> {
  const { modelChain, thinkingLevel, timeoutMs, candidateKeys } = await resolveGeminiRouterSettings(env, options);
  let lastGemErr: GeminiProviderError | null = null;

  for (const model of modelChain) {
    let useThinkingConfig = true;
    for (let i = 0; i < candidateKeys.length; i++) {
      const apiKey = candidateKeys[i];
      const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(model)}:generateContent`;
      const generationConfig: Record<string, any> = {
        responseMimeType: "application/json",
      };
      if (useThinkingConfig) {
        generationConfig.thinkingConfig = buildGeminiThinkingConfig(model, thinkingLevel);
      }

      try {
        const res = await fetchFn(endpoint, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-goog-api-key": apiKey,
          },
          body: JSON.stringify({
            contents: [{ parts: [{ text: `${systemPrompt}\n\n${userPrompt}` }] }],
            generationConfig,
          }),
          signal: AbortSignal.timeout(timeoutMs),
        });

        if (!res.ok) {
          if (env.DB) await trackGeminiCall(env.DB, false).catch(() => {});
          const errBody = await res.text().catch(() => "");
          lastGemErr = classifyGeminiError(res.status, errBody, {
            model,
            keysToRedact: candidateKeys,
          });
          if (lastGemErr.isPreconditionFailure) {
            throw lastGemErr;
          }
          if (res.status === 400 && useThinkingConfig) {
            useThinkingConfig = false;
            i--; // Retry same key without thinkingConfig
            continue;
          }
          if (lastGemErr.isCredentialFailure && i + 1 < candidateKeys.length) {
            continue;
          }
          break; // Try next model in chain
        }

        const payload = (await res.json()) as any;
        const rawText = String(
          payload?.candidates?.[0]?.content?.parts?.map((p: any) => p.text || "").join("") || ""
        ).trim();
        const data = extractJsonTextFromAiOutput(rawText) as T;
        if (env.DB) await trackGeminiCall(env.DB, true).catch(() => {});
        return { data, rawText, provider: "gemini", model };
      } catch (err: any) {
        if (err instanceof GeminiProviderError) {
          lastGemErr = err;
          if (err.isPreconditionFailure) throw err;
        } else {
          if (env.DB) await trackGeminiCall(env.DB, false).catch(() => {});
          lastGemErr = new GeminiProviderError(
            GeminiErrorCode.NETWORK_ERROR,
            503,
            "Unable to connect to Gemini service. Please try again.",
            { model, isTransient: true }
          );
        }
      }
    }
  }

  throw (
    lastGemErr ||
    new GeminiProviderError(
      GeminiErrorCode.TEMPORARY_PROVIDER_ERROR,
      502,
      "Gemini JSON request failed."
    )
  );
}

/**
 * Generates questions exclusively using Google Gemini with the Admin-configured
 * model, thinkingLevel, and timeout.
 */
export async function generateQuestionsWithRouter(
  env: Env,
  examName: string,
  syllabus: string,
  targetCount: number,
  customPrompt: string,
  fetchFn: typeof fetch = fetch,
  options: AiRouterOptions = {}
): Promise<AiRouterResult> {
  const { preferredModel, thinkingLevel, timeoutMs } = await resolveGeminiRouterSettings(env, options);
  let actualModelUsed = preferredModel;
  const questions = await generateWithGemini(
    env,
    examName,
    syllabus,
    targetCount,
    customPrompt,
    fetchFn,
    {
      ...options,
      preferredModel,
      thinkingLevel,
      timeoutMs,
      onModelUsed: (m) => {
        actualModelUsed = m;
        options.onModelUsed?.(m);
      },
    }
  );
  return { questions, provider: "gemini", model: actualModelUsed };
}
