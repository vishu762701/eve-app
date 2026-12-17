# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Pack 1 Admin Panel & Global Maintenance Rebuild/Hardening Complete**.
- **Pack 1 Highlights**: Direct Hidden Admin Entry with `/api/auth/me` re-verify, `ItemOptions` `"Admin"` menu, Smart Action Strip, exact search `testId` open, 4+1 Hub + clean `MaintenanceSubFragment` + bilingual chips, primary-D1 uncached `/api/app-config`, policy allowlist protecting in-flight attempts & payments, strict `MAINTENANCE_ACTIVE` 503 contract, and `EveTestPlayerFragment` protection.
- **Prior Batch**: Removed retired autopilot fields from `adminDashboard.ts`, KPI grid, and Exam Detail readiness/tab bloat.
- **Mission 2 (`b607ec08`..`b8ccd6ec`)**: Reorganised `EveAdminExamDetailFragment` into 3 tabs (`Tests` | `Syllabus` | `Settings`), Status row + hide confirm, RBAC gating, exam-scoped review queue.
- **Next for Owner**: Verify Pack 1 on Android device (`Deploy Eve Worker & Apply D1 Migrations` manually for Worker updates) and proceed to next Pack.
