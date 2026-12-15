# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Gemini Custom MCP OAuth 2.1 Compatibility Fix**.
- **RFC 9207 (`backend/src/mcp/mcpOAuth.ts`)**: Added `authorization_response_iss_parameter_supported: true` metadata, `iss=origin` on success & error 302 redirects, and untrimmed `state` preservation.
- **Persistent Linking (`backend/src/mcp/mcpOAuth.ts`)**: `grant_type=refresh_token` preserves `refresh_token` with sliding `refresh_expires_at`, atomic access-token batch insert, `resource` check, and full-family `/oauth/revoke`.
- **Tests (`backend/test/eve_mcp_oauth21.test.mjs`)**: Added RFC 9207, Google prod/sandbox/test/vertexaisearch DCR, PKCE, concurrency, and `/mcp` regression tests; `tsc --noEmit` & `536/536` tests pass locally.
- **Next for Owner**: Verify `Build Eve APK` CI green on `main`, manually run `Deploy Eve Worker & Apply D1 Migrations` when ready, then test live Gemini Custom MCP App linking (`UNVERIFIED` until live test).
