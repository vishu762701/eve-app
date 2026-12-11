# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **EVE Exams Architecture Simplification & Clean 3-Tab Workspace Part 1**.
- **Control Center Declutter**: `EveAdminControlCenterActivity` consolidates `Exams & Syllabus`, `Mock Tests`, `Question Bank`, & `AI Prompt Studio` into single **`Exams`** row + conditional **`Pending Review`** row.
- **2-Tab Exams Directory**: `EveAdminExamsFragment` simplified from 5 tabs to **`Active`** (`live`+`paused`) | **`Drafts & Archived`** (`draft`+`archived`) with scannable subtitles and `topics_<examId>` SWR cache.
- **Parent vs 3-Tab Leaf Workspace**: `EveAdminExamDetailFragment` shows a clean folder view for parent exams (no tabs) and **`Tests`** | **`Topics`** | **`Autopilot`** `PinnedTabs` (zero dividers) for leaf/sub-exams.
- **Crash Fix (`6f9ee57f26d15ccd177b3cd12ee4ea52`)**: `EveErrorReporter` suppresses transient `502`/`503`/`504` remotely while logging locally; `EveAdminRepoCore.postError` passes actionable endpoint/code context.
- **Next for Owner**: Verify `Telegram Port Integrity`, `backend`, and `Build New Android App (android/)` green on CI, install `Eve-debug-apk`, and verify Control Center, 2-Tab Exams, and 3-Tab Workspace on device (`UNVERIFIED` until device check).
