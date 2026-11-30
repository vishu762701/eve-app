# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, single consolidated push for Batch 1 (Phases 1–4).
- **Phase 1 — Maintenance & App Config**:
  - Converted `EveAdminMaintenanceConfigFragment` to a 7-row Settings hub opening focused sub-screens (`EveAdminConfigSubScreens` + `EveAdminContentEditorFragment` + `EveAdminAuditLogFragment(true)`).
  - Maintenance enforces 200-char banner (`N / 200`), ETA, schedule window, `Info`/`Warning`, Admin Bypass, and Worker `503 MAINTENANCE_ACTIVE` on student sign-in/sync + attempts; `LaunchActivity` wires force/soft version update prompts; `defaultPublishMode` defaults to `"draft"`; AI Test Factory splits public `/api/app-config` vs `/api/admin/app-config` & per-provider ping; Telegram Links validate `@username` (`5–32`) with `https://t.me/` fallback; public `/legal/about|privacy|terms` HTML endpoints live on Worker.
- **Phase 2 — Manage Premium**:
  - Added Reset Demo Plan (`POST /premium/demo/reset`), Clear Test Orders (`POST /premium/orders/clear-test`), strict UPI/blocked-text validation (`adminPremium.ts`), idempotent Extend (`requestId` + `0040_premium_extend_idempotency.sql` + `reason`), Checkout Preview, dynamic editable benefits, subscriber filter/sort + Grant, Order Detail screen + status colors + CSV export, live hub counts.
- **Phase 3 — Students & Roles**:
  - Updated `EveAdminStudentsFragment` (`"Suspended"`, `"last seen"`, no phone on list rows, sort/category filters, joined date), `EveAdminStudentDetailFragment` (state-based Grant/Extend/Revoke, suspend reason, exam-scoped lock reset, fixed performance units/trend, inline attempts & audit actions), `EveAdminRolesFragment` & `EveAdminRoleEditFragment` (Owner immutable, Name+Email/Last active/Added by, grouped 13 multi-line toggles, risky-right warnings, change summary).
- **Next for Owner**:
  1. Confirm GitHub Actions CI green & download `Eve-debug-apk`.
  2. Deploy Worker + apply `0040_premium_extend_idempotency.sql` (`npx wrangler d1 migrations apply eve-database --remote`).
  3. Test Batch 1 screens on phone (`UNVERIFIED` on device).
