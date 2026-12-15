# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Phases 1–3 MCP-Only Architecture Cleanup Complete** (ready for Phase 4: MCP enhancement).
- **Phase 1 (`9d902ac7`)**: Retired `backend/` external LLM HTTP clients and 5-minute cron autopilot (`*/5 * * * *`); legacy AI HTTP endpoints return `410 Gone`; `/mcp` + `/oauth/*` preserved.
- **Phase 2 (`1e284a69`, CI `49567400492`)**: Cleaned `android/` Admin UI & repositories (removed `EveAdminApiUsageFragment`, `EveAdminExamDiscoverFragment`, `TAB_AUTOPILOT`, `AiFactorySubFragment`, AI probe/reformat/regenerate controls); `Tests` | `Topics` 2-tab workspace, Prompt Studio, Syllabus PDF, Review Queue, and Manual Topics preserved.
- **Phase 3 (current)**: Removed retired LLM secrets from `.github/workflows/deploy-worker.yml`, retired AI UI from `backend/src/miniapp/script.ts`, retired rate-limiter bucket from `rateLimiter.ts`, and pruned/updated docs.
- **Next for Owner**: Proceed to Phase 4 (EVE Remote MCP enhancements) and run `Deploy Eve Worker & Apply D1 Migrations` manually when ready to roll out backend updates.
