# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch / Release**: `main`, Mission 5 of 6 — Requirement 3B: Admin Dashboard Inside-Out Rebuild (Pure Telegram Cells & UI Debt Burn-Down) + High-Value Admin Analytics & Quality Intelligence.
- **Phase 1 — Admin UI Purity Debt Eliminated (`org/telegram/ui/eve/admin/`)**:
  - Reduced `admin` `GradientDrawable` (`6 -> 0`), hardcoded `0xFF...` colors (`19 -> 0`), and custom `View`/`LinearLayout`/`FrameLayout` subclasses (`31 -> 5`: kept only `EveAdminAttemptsBarChartView`, `HomeMockBannerPreview`, `LivePodiumPreviewView`, `EmojiHostSizeNotifierFrameLayout`, and shared `AvatarRowCell`).
  - Converted list rows, filter bars, tabs, headers, status indicators, and question previews to pure Telegram `SettingsActivity.SettingCell`, `UItem.asSlideView`, `UItem.asButtonCheck`, and `AvatarRowCell`, and converted inline forms into non-View holder classes.
  - Replaced remaining raw `presentFragment(...)` calls in `admin/` with `EveAdminUiChrome.safePresentFragment` (including 3-arg `removeLast` overload) and wired `chrome.showEmptyState` (`StickerEmptyView`) on empty secondary admin screens.
  - Tightened `PORT_MANIFEST.json` baseline (`47 -> 41` gradients, `50 -> 31` hex colors, `45 -> 19` custom view subclasses; `admin: 0 / 0 / 5`).
- **Phase 2 — Backend Analytics & Quality Routes (`backend/src/routes/admin/adminAnalytics.ts`)**:
  - Added 5 D1 read-replicated endpoints under `/api/admin/analytics/`: `/weak-topics`, `/funnel` (incl. `perExamFunnel`), `/question-quality`, `/content-gaps` (`requirePermission("view_analytics_logs")`), and `/revenue` (`14d` daily breakdown, `requirePermission("manage_premium")`).
  - Added `backend/test/admin_analytics_mission5.test.mjs` covering empty-DB safety, strict RBAC `403`, and metric calculations (`454/454` backend tests pass).
- **Android Analytics Wiring (`android/`)**:
  - Wired exam-filterable Weak Topics & tappable Question Quality (`EveAdminQuestionEditorFragment`), per-exam Funnel/Retention, actionable Content Gaps (`EveAdminExamDetailFragment` / `EveAdminQuestionsFragment`), and 14d Revenue & Refunds (`EveAdminInsightsAndSystemFragment` & `EveAdminPremiumHubFragment`) + `EveAdminAnalyticsMission5Test.java` & `EveAdminMasteryT7Test.java`.
- **Next for Owner**:
  1. Deploy Worker via `deploy-worker.yml` if not already live with `/api/admin/analytics/*`.
  2. Install `Eve-debug-apk` from CI and verify Admin Analytics (`Weak Topics`, `Question Quality`, `Funnel`, `Content Gaps`, `Revenue`) + rebuilt admin screens on device (`UNVERIFIED` on phone).
