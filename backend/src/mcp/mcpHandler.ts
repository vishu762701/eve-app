// ============================================================================
// EVE First-Party Remote MCP Server (/mcp) — Official SDK + Streamable HTTP
// ============================================================================

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { WebStandardStreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/webStandardStreamableHttp.js";
import { CfWorkerJsonSchemaValidator } from "@modelcontextprotocol/sdk/validation/cfworker";
import { Context } from "hono";
import { z } from "zod";
import { AuthUser, Env } from "../types";
import { purgeEdgeCache } from "../util/edgeCache";
import {
  createExamForMcp,
  deleteTestForMcp,
  deleteTopicForMcp,
  editQuestionForMcp,
  getExamGenerationContextForMcp,
  getExamStatsForMcp,
  getTestForMcp,
  listExamsForMcp,
  listReportsForMcp,
  listTestsForMcp,
  listTopicsForMcp,
  McpDomainError,
  publishTestForMcp,
  resolveReportForMcp,
  syncOfficialSyllabusForMcp,
  unpublishTestForMcp,
  updateExamPromptForMcp,
  updateExamSyllabusForMcp,
  uploadGeneratedTestForMcp,
  upsertTopicForMcp,
} from "./eveMcpService";
import {
  getProtectedResourceMetadataUrl,
  getRequestOrigin,
  MCP_OAUTH_SCOPES,
  verifyMcpOAuthAccessToken,
} from "./mcpOAuth";

type AppContext = Context<{ Bindings: Env; Variables: { user: AuthUser } }>;

/**
 * Constant-time string comparison via SHA-256 digests so timing side-channels
 * cannot reveal EVE_MCP_SECRET length or prefix bytes.
 */
async function timingSafeSecretEqual(candidate: string, expected: string): Promise<boolean> {
  const encoder = new TextEncoder();
  const [candHash, expHash] = await Promise.all([
    crypto.subtle.digest("SHA-256", encoder.encode(candidate)),
    crypto.subtle.digest("SHA-256", encoder.encode(expected)),
  ]);
  const a = new Uint8Array(candHash);
  const b = new Uint8Array(expHash);
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a[i] ^ b[i];
  }
  return diff === 0;
}

/**
 * Dedicated EVE_MCP_SECRET authentication.
 * Never reuses DIAGNOSTIC_KEY, never reads secrets from query parameters or tool arguments.
 */
export async function verifyMcpSecret(
  request: Request,
  env: Env
): Promise<{ ok: true } | { ok: false; status: 401 | 503; error: string }> {
  const configuredSecret = typeof env.EVE_MCP_SECRET === "string" ? env.EVE_MCP_SECRET.trim() : "";
  if (!configuredSecret) {
    return {
      ok: false,
      status: 503,
      error: "EVE MCP server is not configured.",
    };
  }

  const authHeader = request.headers.get("Authorization") || "";
  const bearerMatch = authHeader.match(/^Bearer\s+(.+)$/i);
  const headerSecret = request.headers.get("X-Eve-Mcp-Secret") || "";
  const provided = (bearerMatch ? bearerMatch[1] : headerSecret).trim();

  if (!provided) {
    return {
      ok: false,
      status: 401,
      error: "Unauthorized: valid EVE MCP secret required.",
    };
  }

  const matched = await timingSafeSecretEqual(provided, configuredSecret);
  if (!matched) {
    return {
      ok: false,
      status: 401,
      error: "Unauthorized: invalid EVE MCP secret.",
    };
  }

  return { ok: true };
}

export type McpAuthResult =
  | {
      ok: true;
      authType: "static_secret" | "oauth";
      scopes: Set<string>;
      userEmail?: string;
      userUid?: string;
    }
  | { ok: false; status: 401 | 403 | 503; error: string; oauthError?: string };

export async function verifyMcpAuth(request: Request, env: Env): Promise<McpAuthResult> {
  const configuredSecret = typeof env.EVE_MCP_SECRET === "string" ? env.EVE_MCP_SECRET.trim() : "";
  const authHeader = request.headers.get("Authorization") || "";
  const bearerMatch = authHeader.match(/^Bearer\s+(.+)$/i);
  const headerSecret = (request.headers.get("X-Eve-Mcp-Secret") || "").trim();

  if (!env.DB && !configuredSecret) {
    return {
      ok: false,
      status: 503,
      error: "EVE MCP server is not configured.",
    };
  }

  // Backward-compatible static secret via X-Eve-Mcp-Secret
  if (headerSecret) {
    if (configuredSecret && (await timingSafeSecretEqual(headerSecret, configuredSecret))) {
      return { ok: true, authType: "static_secret", scopes: new Set(MCP_OAUTH_SCOPES) };
    }
    return {
      ok: false,
      status: 401,
      oauthError: "invalid_token",
      error: "Unauthorized: invalid EVE MCP secret.",
    };
  }

  const bearerToken = bearerMatch ? bearerMatch[1].trim() : "";
  if (!bearerToken) {
    return {
      ok: false,
      status: 401,
      error: "Unauthorized: valid OAuth 2.1 access token or EVE MCP secret required.",
    };
  }

  // OAuth 2.1 Bearer access tokens (prefixed with eve_at_)
  if (bearerToken.startsWith("eve_at_")) {
    const oauth = await verifyMcpOAuthAccessToken(bearerToken, request.url, env);
    if (!oauth.ok) {
      return oauth;
    }
    return {
      ok: true,
      authType: "oauth",
      scopes: oauth.scopes,
      userEmail: oauth.userEmail,
      userUid: oauth.userUid,
    };
  }

  // Backward-compatible static secret via Authorization: Bearer <EVE_MCP_SECRET>
  if (configuredSecret && (await timingSafeSecretEqual(bearerToken, configuredSecret))) {
    return { ok: true, authType: "static_secret", scopes: new Set(MCP_OAUTH_SCOPES) };
  }

  return {
    ok: false,
    status: 401,
    oauthError: "invalid_token",
    error: "Unauthorized: invalid or expired MCP credentials.",
  };
}

function formatToolSuccess(payload: unknown) {
  return {
    content: [
      {
        type: "text" as const,
        text: JSON.stringify(payload, null, 2),
      },
    ],
  };
}

function formatToolError(err: unknown) {
  if (err instanceof McpDomainError) {
    return {
      isError: true,
      content: [
        {
          type: "text" as const,
          text: JSON.stringify(
            {
              error: err.message,
              code: err.code,
              ...(err.details ? { details: err.details } : {}),
            },
            null,
            2
          ),
        },
      ],
    };
  }
  return {
    isError: true,
    content: [
      {
        type: "text" as const,
        text: JSON.stringify(
          {
            error: "The MCP operation could not be completed.",
            code: "INTERNAL_ERROR",
          },
          null,
          2
        ),
      },
    ],
  };
}

function formatInsufficientScopeError(requiredScope: string) {
  return {
    isError: true,
    content: [
      {
        type: "text" as const,
        text: JSON.stringify(
          {
            error: `OAuth token lacks required scope: ${requiredScope}`,
            code: "INSUFFICIENT_SCOPE",
          },
          null,
          2
        ),
      },
    ],
  };
}

async function purgeStudentCatalogCache(
  c: AppContext,
  prefixes: string[] = ["/api/generated-tests", "/api/exams"]
) {
  try {
    await purgeEdgeCache(c, prefixes);
  } catch {}
}

const McpQuestionInputSchema = z.object({
  questionText: z.string().min(1),
  optionA: z.string().min(1),
  optionB: z.string().min(1),
  optionC: z.string().min(1),
  optionD: z.string().min(1),
  correctAnswer: z.string().min(1),
  explanation: z.string().min(1),
  topic: z.string().optional(),
  questionTextHi: z.string().optional(),
  optionAHi: z.string().optional(),
  optionBHi: z.string().optional(),
  optionCHi: z.string().optional(),
  optionDHi: z.string().optional(),
  explanationHi: z.string().optional(),
  sectionId: z.string().optional(),
  sectionName: z.string().optional(),
});

const McpQuestionPatchFields = {
  questionText: z.string().min(1).optional(),
  optionA: z.string().min(1).optional(),
  optionB: z.string().min(1).optional(),
  optionC: z.string().min(1).optional(),
  optionD: z.string().min(1).optional(),
  correctAnswer: z.string().min(1).optional(),
  explanation: z.string().min(1).optional(),
  topic: z.string().optional(),
  questionTextHi: z.string().optional(),
  optionAHi: z.string().optional(),
  optionBHi: z.string().optional(),
  optionCHi: z.string().optional(),
  optionDHi: z.string().optional(),
  explanationHi: z.string().optional(),
};

export interface McpSessionIdentity {
  scopes: Set<string>;
  authType?: "static_secret" | "oauth";
  userEmail?: string;
  userUid?: string;
}

function buildMcpActor(identity?: McpSessionIdentity): AuthUser | undefined {
  const email = String(identity?.userEmail || "").trim().toLowerCase();
  if (identity?.authType === "oauth" && email) {
    return {
      uid: String(identity.userUid || "").trim() || `mcp:oauth:${email}`,
      email,
      displayName: email,
      isAdmin: true,
      emailVerified: true,
    };
  }
  return undefined;
}

export function createEveMcpServer(
  c: AppContext,
  authOrScopes: Set<string> | McpSessionIdentity = new Set(MCP_OAUTH_SCOPES)
): McpServer {
  const identity: McpSessionIdentity =
    authOrScopes instanceof Set ? { scopes: authOrScopes } : authOrScopes;
  const grantedScopes = identity.scopes;
  const actor = buildMcpActor(identity);

  const server = new McpServer(
    {
      name: "eve-remote-mcp",
      version: "2.0.0",
    },
    {
      jsonSchemaValidator: new CfWorkerJsonSchemaValidator(),
    }
  );

  // --------------------------------------------------------------------------
  // Read Tools (mcp:exams.read)
  // --------------------------------------------------------------------------

  server.registerTool(
    "eve_list_exams",
    {
      title: "List EVE Exams",
      description:
        "Return available EVE exam IDs, names, and basic exam configuration from D1 (including hasSavedPrompt and publishMode). Does not expose saved generation prompts; call eve_get_exam_generation_context for the chosen exam before generating a test.",
      inputSchema: {
        category: z.string().optional().describe("Optional category filter."),
        includeFolders: z
          .boolean()
          .optional()
          .describe("Include parent folder exams (default true)."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:exams.read")) {
          return formatInsufficientScopeError("mcp:exams.read");
        }
        const result = await listExamsForMcp(c.env.DB, {
          category: args.category,
          includeFolders: args.includeFolders,
        });
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_get_exam_generation_context",
    {
      title: "Get Exam Generation Context",
      description:
        "MUST be called directly before every mock test generation. Reads the selected exam live from D1 and returns hasSavedPrompt, saved generation prompt, syllabus, sections & markingRules, uncoveredTopics, weakTopics, hardestQuestions, difficultyPerformance, generationRunId, difficultyMode, resolvedDifficulty (including Extreme/Random/Performance-Guided resolution), publishMode, effectivePublishStatus, test number, and promptFingerprint.",
      inputSchema: {
        examId: z.string().min(1).describe("The exact EVE exam ID from eve_list_exams."),
        generationRunId: z
          .string()
          .max(128)
          .optional()
          .describe("Optional generationRunId to refetch the exact locked resolvedDifficulty for an existing run."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:exams.read")) {
          return formatInsufficientScopeError("mcp:exams.read");
        }
        const context = await getExamGenerationContextForMcp(c.env.DB, args.examId, args.generationRunId);
        return formatToolSuccess(context);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_list_tests",
    {
      title: "List Generated Tests",
      description:
        "List mock tests from D1 generated_tests with optional filters for examId, status (live, draft, paused, rejected, all), reviewStatus (pending, approved, rejected, all), testKind (full, topic, pyq, all), and limit.",
      inputSchema: {
        examId: z.string().optional().describe("Optional EVE exam ID filter."),
        status: z
          .enum(["all", "live", "published", "draft", "paused", "rejected"])
          .optional()
          .describe("Filter by test status (default 'all')."),
        reviewStatus: z
          .enum(["all", "pending", "approved", "rejected"])
          .optional()
          .describe("Filter by review status (default 'all')."),
        testKind: z
          .enum(["all", "full", "topic", "pyq"])
          .optional()
          .describe("Filter by test kind ('full', 'topic', 'pyq', or 'all')."),
        limit: z
          .number()
          .int()
          .min(1)
          .max(200)
          .optional()
          .describe("Maximum number of tests to return (default 50, max 200)."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:exams.read")) {
          return formatInsufficientScopeError("mcp:exams.read");
        }
        const result = await listTestsForMcp(c.env.DB, {
          examId: args.examId,
          status: args.status,
          reviewStatus: args.reviewStatus,
          testKind: args.testKind,
          limit: args.limit,
        });
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_get_test",
    {
      title: "Get Generated Test Details",
      description:
        "Fetch a single generated mock test by testId with full metadata and all parsed questions, options, correctAnswer, and explanations.",
      inputSchema: {
        testId: z.string().min(1).describe("Generated test ID."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:exams.read")) {
          return formatInsufficientScopeError("mcp:exams.read");
        }
        const result = await getTestForMcp(c.env.DB, args.testId);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_exam_stats",
    {
      title: "Get Exam Statistics",
      description:
        "Return summary statistics for an exam: published test count, pending draft count, paused count, total bank questions, attempt count, open content vs technical report counts, and topic counts.",
      inputSchema: {
        examId: z.string().min(1).describe("Target EVE exam ID."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:exams.read")) {
          return formatInsufficientScopeError("mcp:exams.read");
        }
        const result = await getExamStatsForMcp(c.env.DB, args.examId);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_list_reports",
    {
      title: "List Student Question Reports",
      description:
        "List student question reports from D1 (default pending), enriched with issue category (content vs technical), student note, source test/bank metadata, and the full current question payload for auditing and auto-fix triage.",
      inputSchema: {
        status: z
          .enum(["pending", "dismissed", "resolved", "all"])
          .optional()
          .describe("Report status filter (default 'pending')."),
        examId: z.string().optional().describe("Optional exam ID filter."),
        category: z
          .enum(["content", "technical", "all"])
          .optional()
          .describe("Issue category filter (default 'all')."),
        limit: z
          .number()
          .int()
          .min(1)
          .max(100)
          .optional()
          .describe("Maximum number of reports to return (default 50, max 100)."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:exams.read")) {
          return formatInsufficientScopeError("mcp:exams.read");
        }
        const result = await listReportsForMcp(c.env.DB, {
          status: args.status,
          examId: args.examId,
          category: args.category,
          limit: args.limit,
        });
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_manage_topics",
    {
      title: "Manage Exam Syllabus Topics",
      description:
        "List, add, update, or delete exam syllabus topics in D1 exam_topics. 'list' requires mcp:exams.read; 'add', 'update', and 'delete' require mcp:admin.write, purge student edge cache, and record an admin audit entry.",
      inputSchema: {
        examId: z.string().min(1).describe("Target EVE exam ID."),
        action: z
          .enum(["list", "add", "update", "delete"])
          .describe("Operation to perform on exam_topics."),
        topicId: z.string().optional().describe("Topic ID (required for 'update' and 'delete')."),
        title: z.string().min(1).max(160).optional().describe("Topic title (required for 'add')."),
        unitName: z.string().max(120).optional(),
        syllabusWeight: z.number().min(0).max(100).optional(),
        isActive: z.boolean().optional(),
        difficultyOverride: z
          .enum(["", "inherit", "easy", "medium", "hard", "extra_hard", "mixed", "random", "adaptive"])
          .optional(),
        sortOrder: z.number().int().min(0).max(1000).optional(),
      },
    },
    async (args) => {
      try {
        if (args.action === "list") {
          if (!grantedScopes.has("mcp:exams.read")) {
            return formatInsufficientScopeError("mcp:exams.read");
          }
          const result = await listTopicsForMcp(c.env.DB, args.examId);
          return formatToolSuccess(result);
        }

        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        if (args.action === "delete") {
          if (!args.topicId) {
            throw new McpDomainError("INVALID_INPUT", "topicId is required when action is 'delete'");
          }
          const result = await deleteTopicForMcp(
            c.env.DB,
            { examId: args.examId, topicId: args.topicId },
            actor
          );
          await purgeStudentCatalogCache(c, ["/api/exams", "/api/generated-tests"]);
          return formatToolSuccess(result);
        }
        if (args.action === "update" && !args.topicId) {
          throw new McpDomainError("INVALID_INPUT", "topicId is required when action is 'update'");
        }
        const result = await upsertTopicForMcp(
          c.env.DB,
          {
            examId: args.examId,
            topicId: args.action === "add" ? undefined : args.topicId,
            title: args.title,
            unitName: args.unitName,
            syllabusWeight: args.syllabusWeight,
            isActive: args.isActive,
            difficultyOverride: args.difficultyOverride,
            sortOrder: args.sortOrder,
          },
          actor
        );
        await purgeStudentCatalogCache(c, ["/api/exams", "/api/generated-tests"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  // --------------------------------------------------------------------------
  // Test Upload Tool (mcp:tests.draft, plus mcp:admin.write when publishing live)
  // --------------------------------------------------------------------------

  server.registerTool(
    "eve_upload_generated_test",
    {
      title: "Upload Generated Mock Test",
      description:
        "Validate and save a complete generated mock test into D1 generated_tests. Honors the exam's configured publish_mode automatically (publishes 'live' with review_status='approved' when effectivePublishStatus='live', or saves as 'draft'/'pending' otherwise), unless publishModeOverride ('live' | 'draft') is explicitly given. Requires a non-empty saved exam prompt, exact promptFingerprint, unique requestId, and exact question_count. Publishing live requires mcp:admin.write scope.",
      inputSchema: {
        examId: z.string().min(1).describe("Target EVE exam ID."),
        promptFingerprint: z
          .string()
          .min(1)
          .describe("Exact SHA-256 promptFingerprint returned by eve_get_exam_generation_context."),
        requestId: z
          .string()
          .min(1)
          .max(128)
          .describe("Unique idempotency key for this upload so retries never create duplicates."),
        title: z
          .string()
          .max(200)
          .optional()
          .describe("Optional mock test title (defaults to '<Exam Name> - <D1 Test Number>')."),
        testNumber: z
          .string()
          .max(64)
          .optional()
          .describe("Deprecated/ignored: the server always assigns and advances the canonical D1 exam test_number."),
        testKind: z
          .enum(["full", "topic", "pyq"])
          .optional()
          .describe("Optional test category: 'full' (default), 'topic', or 'pyq' (Previous Year Questions)."),
        topicId: z
          .string()
          .max(128)
          .optional()
          .describe("Optional exam topic ID when testKind is 'topic'."),
        provider: z
          .string()
          .max(64)
          .optional()
          .describe("AI provider label (default 'gemini-chat-mcp')."),
        model: z
          .string()
          .max(128)
          .optional()
          .describe("Model identifier used to generate the test (e.g. 'gemini-2.5-pro')."),
        publishModeOverride: z
          .enum(["live", "draft"])
          .optional()
          .describe("Optional explicit publish override: 'live' or 'draft'. Defaults to the exam's configured publish_mode."),
        generationRunId: z
          .string()
          .max(128)
          .optional()
          .describe("generationRunId issued by eve_get_exam_generation_context."),
        difficulty: z
          .string()
          .max(32)
          .optional()
          .describe("Resolved concrete difficulty ('easy' | 'medium' | 'hard' | 'extra_hard' | 'mixed'). Never 'random' or 'adaptive'."),
        difficultyMode: z
          .string()
          .max(32)
          .optional()
          .describe("Optional exam difficulty mode snapshot from eve_get_exam_generation_context."),
        questions: z
          .array(McpQuestionInputSchema)
          .min(1)
          .describe("Complete array of generated questions matching exam question_count and sections."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:tests.draft")) {
          return formatInsufficientScopeError("mcp:tests.draft");
        }
        if (args.publishModeOverride === "live" && !grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await uploadGeneratedTestForMcp(c.env.DB, {
          examId: args.examId,
          promptFingerprint: args.promptFingerprint,
          requestId: args.requestId,
          generationRunId: args.generationRunId,
          difficulty: args.difficulty,
          difficultyMode: args.difficultyMode,
          title: args.title,
          testNumber: args.testNumber,
          testKind: args.testKind,
          topicId: args.topicId,
          provider: args.provider,
          model: args.model,
          publishModeOverride: args.publishModeOverride,
          questions: args.questions,
          actor,
          canPublishLive: grantedScopes.has("mcp:admin.write"),
        });
        if (!result.idempotentReplay) {
          await purgeStudentCatalogCache(c, ["/api/generated-tests", "/api/exams"]);
        }
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  // --------------------------------------------------------------------------
  // Admin Write Tools (mcp:admin.write)
  // --------------------------------------------------------------------------

  server.registerTool(
    "eve_publish_test",
    {
      title: "Publish Generated Test",
      description:
        "Publish a draft or paused generated test to live (status='live', review_status='approved') after validating all questions, purge student edge cache, and record an admin audit entry.",
      inputSchema: {
        testId: z.string().min(1).describe("Generated test ID to publish."),
        reviewNote: z.string().max(500).optional().describe("Optional review note."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await publishTestForMcp(
          c.env.DB,
          { testId: args.testId, reviewNote: args.reviewNote },
          actor
        );
        await purgeStudentCatalogCache(c, ["/api/generated-tests", "/api/exams"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_unpublish_test",
    {
      title: "Unpublish Generated Test",
      description:
        "Move a live generated test back to draft (default) or paused status, purge student edge cache, and record an admin audit entry.",
      inputSchema: {
        testId: z.string().min(1).describe("Generated test ID to unpublish."),
        targetStatus: z
          .enum(["draft", "paused"])
          .optional()
          .describe("Target non-live status ('draft' or 'paused', default 'draft')."),
        reviewNote: z.string().max(500).optional().describe("Optional review note."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await unpublishTestForMcp(
          c.env.DB,
          {
            testId: args.testId,
            targetStatus: args.targetStatus,
            reviewNote: args.reviewNote,
          },
          actor
        );
        await purgeStudentCatalogCache(c, ["/api/generated-tests", "/api/exams"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_delete_test",
    {
      title: "Delete Generated Test",
      description:
        "Safely cascade-delete a generated test (reusing canonical deletion logic with audit logging), purge student edge cache, and clean up stored test avatars.",
      inputSchema: {
        testId: z.string().min(1).describe("Generated test ID to delete."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await deleteTestForMcp(c.env.DB, c.env, args.testId, actor);
        await purgeStudentCatalogCache(c, ["/api/generated-tests", "/api/exams"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_update_exam_prompt",
    {
      title: "Update Exam Prompt & Settings",
      description:
        "Update an exam's saved AI generation prompt, customPromptNotes, aiLanguage, aiDifficulty (easy, medium, hard, extra_hard, mixed, adaptive), questionCount, timeLimitMinutes, negativeMarkingText/negativeMarkingValue, publishMode (live, draft, paused, inherit), and/or syllabus. Purges student edge cache and records an audit log.",
      inputSchema: {
        examId: z.string().min(1).describe("Target EVE exam ID."),
        aiPrompt: z.string().max(4000).optional().describe("Primary saved AI generation prompt."),
        generationPrompt: z.string().max(4000).optional().describe("Alias for aiPrompt."),
        customPromptNotes: z.string().max(4000).optional().describe("Additional prompt guidance notes."),
        aiLanguage: z.enum(["english", "hindi", "bilingual"]).optional(),
        aiDifficulty: z
          .enum(["easy", "medium", "hard", "extra_hard", "mixed", "random", "adaptive"])
          .optional(),
        questionCount: z.number().int().min(1).max(200).optional(),
        timeLimitMinutes: z.number().int().min(1).max(600).optional(),
        negativeMarkingText: z.string().max(32).optional().describe("e.g. '1/3', '0.25', or '0'."),
        negativeMarkingValue: z.number().min(0).max(10).optional(),
        publishMode: z.enum(["live", "draft", "paused", "inherit"]).optional(),
        syllabus: z.string().max(10000).optional(),
        syllabusOutline: z.string().max(4000).optional(),
        officialSyllabusUrl: z
          .string()
          .max(1024)
          .optional()
          .describe("Official public syllabus URL (PDF or webpage) to track and verify changes."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await updateExamPromptForMcp(c.env.DB, args, actor);
        await purgeStudentCatalogCache(c, ["/api/exams", "/api/generated-tests"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_update_exam_syllabus",
    {
      title: "Update Exam Syllabus",
      description:
        "Update an exam's syllabus, syllabusOutline, and/or officialSyllabusUrl in D1 (recomputing syllabus_hash and syllabus_checked_at), purge student edge cache, and record an audit log.",
      inputSchema: {
        examId: z.string().min(1).describe("Target EVE exam ID."),
        syllabus: z.string().max(10000).optional().describe("Exam syllabus summary text."),
        syllabusOutline: z.string().max(4000).optional().describe("Structured unit/topic outline."),
        officialSyllabusUrl: z
          .string()
          .max(1024)
          .optional()
          .describe("Official syllabus webpage or PDF URL (http:// or https://, or empty to clear)."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await updateExamSyllabusForMcp(c.env.DB, args, actor);
        await purgeStudentCatalogCache(c, ["/api/exams", "/api/generated-tests"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_sync_official_syllabus",
    {
      title: "Sync Official Exam Syllabus & Detect Changes",
      description:
        "Safely fetch the exam's officialSyllabusUrl (PDF via local extractor or webpage stripped to normalized text, 5MB / 10s cap), compute deterministic SHA-256 hash, compare against stored syllabusHash, and unless applyUpdate=false persist updated syllabus, syllabusHash, and syllabusCheckedAt into D1.",
      inputSchema: {
        examId: z.string().min(1).describe("Target EVE exam ID."),
        officialSyllabusUrl: z
          .string()
          .max(1024)
          .optional()
          .describe("Optional override/new public official syllabus URL (PDF or webpage)."),
        applyUpdate: z
          .boolean()
          .optional()
          .describe("Persist updated syllabus, hash, and checkedAt in D1 (default true). Set false to check-only."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await syncOfficialSyllabusForMcp(c.env.DB, args, actor);
        if (result.applied) {
          await purgeStudentCatalogCache(c, ["/api/exams", "/api/generated-tests"]);
        }
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_create_exam",
    {
      title: "Create Exam or Sub-Exam",
      description:
        "Create a new parent exam or sub-exam in D1 with validated fields (name, category, parentExamId, questionCount, timeLimitMinutes, negativeMarking, publishMode, aiLanguage, aiDifficulty including extra_hard, prompt, syllabus), purge student edge cache, and record an admin audit entry.",
      inputSchema: {
        examName: z.string().min(1).max(160).optional().describe("Exam display name."),
        name: z.string().min(1).max(160).optional().describe("Alias for examName."),
        category: z.string().max(120).optional().describe("Exam category (e.g. 'SSC', 'UPSC')."),
        parentExamId: z.string().optional().describe("Optional parent exam ID for a sub-exam."),
        questionCount: z.number().int().min(1).max(200).optional(),
        timeLimitMinutes: z.number().int().min(1).max(600).optional(),
        negativeMarkingText: z.string().max(32).optional(),
        negativeMarking: z.string().max(32).optional().describe("Alias for negativeMarkingText."),
        negativeMarkingValue: z.number().min(0).max(10).optional(),
        publishMode: z.enum(["live", "draft", "paused", "inherit"]).optional(),
        aiLanguage: z.enum(["english", "hindi", "bilingual"]).optional(),
        aiDifficulty: z
          .enum(["easy", "medium", "hard", "extra_hard", "mixed", "random", "adaptive"])
          .optional(),
        aiPrompt: z.string().max(4000).optional(),
        generationPrompt: z.string().max(4000).optional(),
        prompt: z.string().max(4000).optional().describe("Alias for aiPrompt."),
        customPromptNotes: z.string().max(4000).optional(),
        syllabus: z.string().max(10000).optional(),
        syllabusOutline: z.string().max(4000).optional(),
        officialSyllabusUrl: z
          .string()
          .max(1024)
          .optional()
          .describe("Official syllabus webpage or PDF URL (http:// or https://)."),
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await createExamForMcp(c.env.DB, args, actor);
        await purgeStudentCatalogCache(c, ["/api/exams"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_update_question",
    {
      title: "Update Single Question",
      description:
        "Edit a single question either in the Question Bank (by questionId) or inside a generated mock test (by questionId '<testId>_<index>' or by testId + questionIndex). Supports partial field updates, validates options/answers/explanation, purges student edge cache, and writes an audit log.",
      inputSchema: {
        questionId: z
          .string()
          .optional()
          .describe("Bank question ID or generated question ID ('<testId>_<index>')."),
        testId: z.string().optional().describe("Generated test ID (use with questionIndex)."),
        questionIndex: z
          .number()
          .int()
          .min(0)
          .optional()
          .describe("0-based question index inside the generated test."),
        ...McpQuestionPatchFields,
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await editQuestionForMcp(c.env.DB, args, actor);
        await purgeStudentCatalogCache(c, ["/api/generated-tests", "/api/exams"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_resolve_report",
    {
      title: "Triage or Auto-Fix Question Report",
      description:
        "Resolve a student question report by either (a) fixing the underlying question (validated via parseAndValidateQuestions) and marking pending reports 'resolved' with resolutionNote ('fix_and_resolve'), (b) dismissing an invalid/technical report with a reason ('dismiss', status='dismissed'), or (c) deleting a bad question ('delete_question'). Automatically sends individual FCM push notifications to reporting student(s) when notifyStudent !== false, purges student edge cache, and writes an admin audit entry.",
      inputSchema: {
        reportId: z.string().min(1).describe("Report ID from eve_list_reports."),
        action: z.enum(["fix_and_resolve", "dismiss", "delete_question"]),
        resolutionNote: z
          .string()
          .max(500)
          .optional()
          .describe("Resolution note stored on the report."),
        reason: z
          .string()
          .max(500)
          .optional()
          .describe("Dismissal or resolution reason (alias for resolutionNote)."),
        adminReply: z.string().max(500).optional().describe("Optional moderation note/reply."),
        notifyStudent: z
          .boolean()
          .optional()
          .describe("Send individual FCM push notification(s) to reporting student(s) (default true)."),
        ...McpQuestionPatchFields,
      },
    },
    async (args) => {
      try {
        if (!grantedScopes.has("mcp:admin.write")) {
          return formatInsufficientScopeError("mcp:admin.write");
        }
        const result = await resolveReportForMcp(c.env.DB, args, actor, c.env);
        await purgeStudentCatalogCache(c, ["/api/generated-tests", "/api/exams"]);
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  return server;
}

export async function handleMcpRequest(c: AppContext): Promise<Response> {
  const auth = await verifyMcpAuth(c.req.raw, c.env);
  if (!auth.ok) {
    const headers: Record<string, string> = {
      "Content-Type": "application/json; charset=UTF-8",
      "Cache-Control": "no-store",
    };
    if (auth.status === 401) {
      const resourceMetadataUrl = getProtectedResourceMetadataUrl(getRequestOrigin(c.req.url));
      const errorPart = auth.oauthError ? `, error="${auth.oauthError}"` : "";
      headers["WWW-Authenticate"] = `Bearer realm="eve-mcp", resource_metadata="${resourceMetadataUrl}"${errorPart}`;
    } else if (auth.status === 403 && auth.oauthError === "insufficient_scope") {
      headers["WWW-Authenticate"] = 'Bearer realm="eve-mcp", error="insufficient_scope"';
    }
    return new Response(JSON.stringify({ error: auth.error }), {
      status: auth.status,
      headers,
    });
  }

  const server = createEveMcpServer(c, {
    scopes: auth.scopes,
    authType: auth.authType,
    userEmail: auth.userEmail,
    userUid: auth.userUid,
  });
  const transport = new WebStandardStreamableHTTPServerTransport({
    sessionIdGenerator: undefined,
    enableJsonResponse: true,
  });

  await server.connect(transport);
  const response = await transport.handleRequest(c.req.raw);

  const headers = new Headers(response.headers);
  headers.set("Cache-Control", "no-store");
  return new Response(response.body, {
    status: response.status,
    statusText: response.statusText,
    headers,
  });
}
