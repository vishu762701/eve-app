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
  getExamGenerationContextForMcp,
  listExamsForMcp,
  McpDomainError,
  uploadGeneratedTestForMcp,
} from "./eveMcpService";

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
});

export function createEveMcpServer(c: AppContext): McpServer {
  const server = new McpServer(
    {
      name: "eve-remote-mcp",
      version: "1.0.0",
    },
    {
      jsonSchemaValidator: new CfWorkerJsonSchemaValidator(),
    }
  );

  server.registerTool(
    "eve_list_exams",
    {
      title: "List EVE Exams",
      description:
        "Return available EVE exam IDs, names, and basic exam configuration from D1 (including hasSavedPrompt). Does not expose saved generation prompts; call eve_get_exam_generation_context for the chosen exam before generating a test.",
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
        "MUST be called directly before every mock test generation. Reads the selected exam live from D1 and returns hasSavedPrompt, its current saved generation prompt, syllabus, syllabus outline, question count, time limit, negative marking, language, difficulty, test number, and promptFingerprint. If hasSavedPrompt is false, do not generate or upload a test. Never reuse old prompts, conversation memory, GitHub copies, or cached exam settings.",
      inputSchema: {
        examId: z.string().min(1).describe("The exact EVE exam ID from eve_list_exams."),
      },
    },
    async (args) => {
      try {
        const context = await getExamGenerationContextForMcp(c.env.DB, args.examId);
        return formatToolSuccess(context);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  server.registerTool(
    "eve_upload_generated_test",
    {
      title: "Upload Generated Mock Test Draft",
      description:
        "Validate and save a complete generated mock test directly into D1 generated_tests as a draft (review_status='pending'). Requires a non-empty saved exam prompt in D1, the exact promptFingerprint from eve_get_exam_generation_context, a unique idempotent requestId, and exactly the configured exam question_count. Deduplicates against the exam's Question Bank, most recent 10 generated tests, and incoming questions, and atomically assigns and advances exams.test_number from D1. Never publishes automatically and never modifies the Question Bank.",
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
        questions: z
          .array(McpQuestionInputSchema)
          .min(1)
          .describe("Complete array of generated questions matching exam question_count."),
      },
    },
    async (args) => {
      try {
        const result = await uploadGeneratedTestForMcp(c.env.DB, {
          examId: args.examId,
          promptFingerprint: args.promptFingerprint,
          requestId: args.requestId,
          title: args.title,
          testNumber: args.testNumber,
          provider: args.provider,
          model: args.model,
          questions: args.questions,
        });
        if (!result.idempotentReplay) {
          try {
            await purgeEdgeCache(c, ["/api/generated-tests", "/api/exams"]);
          } catch {}
        }
        return formatToolSuccess(result);
      } catch (err) {
        return formatToolError(err);
      }
    }
  );

  return server;
}

export async function handleMcpRequest(c: AppContext): Promise<Response> {
  const auth = await verifyMcpSecret(c.req.raw, c.env);
  if (!auth.ok) {
    const headers: Record<string, string> = {
      "Content-Type": "application/json; charset=UTF-8",
      "Cache-Control": "no-store",
    };
    if (auth.status === 401) {
      headers["WWW-Authenticate"] = 'Bearer realm="eve-mcp"';
    }
    return new Response(JSON.stringify({ error: auth.error }), {
      status: auth.status,
      headers,
    });
  }

  const server = createEveMcpServer(c);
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
