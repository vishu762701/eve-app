// ============================================================================
// Shared 410 Gone Response Helper for Retired Server-Side AI Endpoints
// ============================================================================

import { Context } from "hono";

/**
 * Returns a consistent 410 Gone JSON payload for retired server-side AI
 * generation, probing, reformatting, and discovery endpoints.
 */
export function retiredAiEndpointResponse(c: Context, featureName: string) {
  return c.json(
    {
      success: false,
      code: "AI_GENERATION_RETIRED",
      error: `${featureName} is retired. In-app server-side AI generation has been replaced by EVE Remote MCP (/mcp).`,
    },
    410
  );
}
