# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Mission 1 (CI `49970702774` PASS) & Mission 2 Admin Exam Detail Reorganisation Complete**.
- **Mission 2 (`b607ec08`..HEAD)**: Reorganised `EveAdminExamDetailFragment` into 3 tabs (`Tests` | `Syllabus` | `Settings`), added Status row + hide confirm, Telegram Readiness/Health cells, Draft sub-exam badges, exam-scoped `EveAdminGeneratedTestsReviewFragment`, and per-row RBAC gating.
- **Mission 1 (`e1234496`..`ec11312f`, CI `49970702774`)**: Enforced exam visibility across backend (`exams`, `generatedTests`, `sync`, `attempts`, `publishMode`, `edgeCache`), Android student catalog, and 3-tab `EveAdminExamsFragment`.
- **Next for Owner**: Proceed to Phase 4 (EVE Remote MCP enhancements) and run `Deploy Eve Worker & Apply D1 Migrations` manually when ready to roll out backend updates.
