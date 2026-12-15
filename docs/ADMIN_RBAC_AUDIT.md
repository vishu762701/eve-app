# EVE Backend — Admin RBAC & Privileged Route Security Audit

**Audit Scope:** `backend/src/index.ts`, `backend/src/auth.ts`, `backend/src/middleware/authMiddleware.ts`, `backend/src/routes/admin.ts`, `backend/src/routes/admin/*.ts`, `backend/src/util/auditLog.ts`, and all privileged domain/control-plane routers (`monitoring.ts`, `reports.ts`, `emoji.ts`, `exams.ts`, `questions.ts`, `generatedTests.ts`, `banners.ts`, `broadcasts.ts`, `feedback.ts`, `polls.ts`, `appContent.ts`, `rooms.ts`, `typographyPublished.ts`, `telegramMiniApp.ts`, `telegramWebhook.ts`, `mcp/mcpOAuth.ts`, `mcp/mcpHandler.ts`).

---

## 1. Core Authentication, D1 Membership, & Fail-Closed Architecture

### 1.1 Parent Authentication & Identity Verification (`backend/src/middleware/authMiddleware.ts`, `backend/src/auth.ts`)
- **Global `/api/*` Middleware (`index.ts:322` -> `authMiddleware`):**
  - Verifies `Authorization: Bearer <token>` on all non-allowlisted `/api/*` endpoints.
  - Inspects JWT `alg` (`peekJwtAlgorithm`):
    - `HS256` tokens are routed strictly to `verifyStudentSessionToken` (`tokenType: "worker_student"`, `isAdmin: false`, `emailVerified: false`).
    - All other tokens are routed to `verifyFirebaseIdToken(token, c.env.FIREBASE_PROJECT_ID)` enforcing `RS256`, Google JWKS `kid` lookup, `aud === projectId` (rejecting numeric project IDs), `iss === "https://securetoken.google.com/<projectId>"`, and clock-skew-bounded (`60s`) `exp`, `iat`, and `auth_time` claims.
  - **D1 Membership Authority (`authMiddleware.ts:139-144` & `auth.ts:416-423`):**
    - `user.isAdmin` is granted **only** when `user.tokenType !== "worker_student"`, `user.emailVerified === true`, `user.email` is non-empty, and `isUserAdmin(c.env.DB, user.email)` finds a matching row in D1 `admins` (`SELECT 1 FROM admins WHERE LOWER(TRIM(email)) = ?`).
    - `OWNER_EMAILS` alone does **not** grant admin authority without an active D1 `admins` row (`auth.ts:435-440`).
  - **Admin Prefix Gate (`authMiddleware.ts:150-153`):**
    - Any `/api/admin` or `/api/admin/*` request where `!user.isAdmin` fails closed with `403 ADMIN_REQUIRED` and records `admin_access_denied` in `operation_events`.
  - **Router-Level `requireAdmin` (`routes/admin.ts:20`):**
    - `adminRoutes.use("*", requireAdmin)` independently rejects `!user || !user.isAdmin` with `403 ADMIN_REQUIRED`.

### 1.2 Granular `admin_rights` & Owner Enforcement (`auth.ts:388-475`, `authMiddleware.ts:188-230`)
- **`ALL_ADMIN_RIGHTS` (13 permissions):** `manage_exams`, `manage_questions`, `manage_generated_tests`, `manage_syllabus`, `manage_users`, `manage_admins_rights`, `manage_premium`, `send_broadcasts`, `moderate_feedback`, `manage_config_maintenance`, `manage_content`, `view_analytics_logs`, `export_data`.
- **`getAdminPermissions(db, email, env)`:**
  - Re-checks `admins` membership on every call; missing `admins` row returns `null` (stale `admin_rights` rows without an `admins` row cannot grant permissions).
  - If active in `admins` AND `isOwnerEmail(email, env)` is true, grants all 13 `ALL_ADMIN_RIGHTS` with `isOwner: true`.
  - Otherwise reads `admin_rights` JSON; malformed JSON or missing `admin_rights` row yields `rights: []` (never defaults to all rights).
- **`requirePermission(right)` / `requireAnyPermission(...rights)`:**
  - Rejects `!user || !user.isAdmin` with `403 ADMIN_REQUIRED`.
  - Rejects `permissions.length === 0` or missing required right with `403 MISSING_PERMISSION` and logs `admin_permission_denied` to `operation_events`.
  - Rejects `perms === null` with `403 PERMISSIONS_UNVERIFIED`.

### 1.3 Disabled-Account Handling
- **`authMiddleware.ts:146-147`:** Queries `SELECT disabled FROM users WHERE id = ?` for every authenticated non-allowlisted `/api/*` request. If `profile?.disabled === 1`, immediately returns `403 ACCOUNT_DISABLED` before setting `c.set("user", user)` or reaching any route handler. Admins without a `users` profile row are permitted (no false block), while disabled rows always fail closed.
- **`mcp/mcpOAuth.ts` (`isUserDisabled`):** Explicitly fails closed on DB query errors while allowing admins without a `users` row.
- **`index.ts:193-204` (`isDiagnosticAuthorized` — fixed during this audit):** Previously omitted `users.disabled` checking for Firebase-authenticated diagnostic callers. Updated to query `SELECT disabled FROM users WHERE id = ? OR LOWER(TRIM(email)) = ? LIMIT 1` and return `false` (`401`) when `profile?.disabled === 1` (failing closed on DB error).

### 1.4 Fail-Closed Database Failure Behavior
- **`authMiddleware.ts:173-176`:** Any D1 exception during `isUserAdmin` or `users.disabled` lookup returns `503 AUTH_UNAVAILABLE` (never falls back to client hints or `isAdmin = true`).
- **`auth.ts:472-474`:** `getAdminPermissions` catches D1 errors and returns `null`, causing `requirePermission` / `requireAnyPermission` / `/me` / `/dashboard` / `/search` / `PUT /announcement-channel` to return `403 PERMISSIONS_UNVERIFIED` or `403 MISSING_PERMISSION`.
- **`util/auditLog.ts:90-98` (`runBatch`):** Requires `typeof db.batch === "function"` and executes mutations atomically alongside `prepareAdminAuditLog` `INSERT INTO admin_audit_log`. If `admin_audit_log` is missing or batch fails, the entire mutation rolls back.
- **`adminConfig.ts:87-106` (`PUT /config`, `PUT /app-config`):** Refuses to overwrite `app_config` if readback fails or stored JSON is corrupt (`503 CONFIG_READ_FAILED`).

---

## 2. Route-by-Route Privileged Endpoint Matrix

### 2.1 Admin Router (`backend/src/routes/admin.ts` mounted at `/api/admin`)
**Parent Auth Guard for all Section 2.1 routes:** `authMiddleware` (`isAdmin === true`, verified Google Firebase token, D1 `admins` row, `users.disabled !== 1`) + `adminRoutes.use("*", requireAdmin)`.

#### `backend/src/routes/admin/adminDashboard.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `GET /api/admin/me` | `requireAdmin` + `getAdminPermissions` (fails closed `403 PERMISSIONS_UNVERIFIED`) | Read-only (none) | Returns only caller's own `{ email, isOwner, rights, customTitle }`. |
| `GET /api/admin/dashboard` | `requireAdmin` + `getAdminPermissions` (fails closed `403`); internal section gating (`manage_users`, `view_analytics_logs`, `manage_premium`, `moderate_feedback`, `canViewExamCatalog`) | Read-only (none) | Zeroes metrics and omits arrays for domains caller lacks rights for. |
| `GET /api/admin/analytics/exams` | `requirePermission("view_analytics_logs")` | Read-only (none) | — |
| `GET /api/admin/analytics/questions` | `requirePermission("view_analytics_logs")` | Read-only (none) | — |
| `GET /api/admin/stats/users` | `requirePermission("manage_users")` | Read-only (none) | Returns aggregate `totalUsers` / `onlineUsers`. |
| `GET /api/admin/export/exams` | `requirePermission("export_data")` | `recordAdminAction` (`EXAM_EXPORTED`) | Chunked exam/question backup; zero student PII. |
| `GET /api/admin/search` | `requireAdmin` + `getAdminPermissions` (fails closed `403`); scoped per entity (`manage_users`, `canExams`, `manage_questions`, `send_broadcasts`) | Read-only (none) | Returns empty arrays for unpermitted entity types. |
| `GET /api/admin/export/csv` | `requirePermission("export_data")` | `recordAdminAction` (`CSV_EXPORTED`) | Formula-injection escaped CSV (`students`, `attempts`, `questions`). |

#### `backend/src/routes/admin/adminAnalytics.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `GET /api/admin/analytics/weak-topics` | `requirePermission("view_analytics_logs")` | Read-only (none) | — |
| `GET /api/admin/analytics/funnel` | `requirePermission("view_analytics_logs")` | Read-only (none) | — |
| `GET /api/admin/analytics/question-quality` | `requirePermission("view_analytics_logs")` | Read-only (none) | — |
| `GET /api/admin/analytics/content-gaps` | `requirePermission("view_analytics_logs")` | Read-only (none) | — |
| `GET /api/admin/analytics/revenue` | `requirePermission("manage_premium")` | Read-only (none) | Restricted to financial permission, not `view_analytics_logs`. |

#### `backend/src/routes/admin/adminRoles.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `GET /api/admin/admins` | `requirePermission("manage_admins_rights")` | Read-only (none) | Lists dynamic admins + owner flags + rights. |
| `POST /api/admin/admins` | `requirePermission("manage_admins_rights")` + `getAdminPermissions` + blocks granting unheld rights (`403 PERMISSION_ESCALATION_DENIED`) | Atomic `runBatch` + `prepareAdminAuditLog` (`ADMIN_ADDED`) | `ON CONFLICT DO NOTHING` prevents overwriting existing admin rights. |
| `PUT /api/admin/admins/:email/rights` | `requirePermission("manage_admins_rights")` + owner immutability + no self-escalation + cannot modify higher-privileged admin + last `manage_admins_rights` guard | Atomic `runBatch` + `prepareAdminAuditLog` (`ADMIN_RIGHTS_CHANGED`) | Fails closed if caller/target perms unverified (`403 PERMISSIONS_UNVERIFIED`). |
| `DELETE /api/admin/admins/:email` | `requirePermission("manage_admins_rights")` + cannot remove self/owner/last admin/last `manage_admins_rights`/higher-privileged admin | Atomic `runBatch` + `prepareAdminAuditLog` (`ADMIN_REMOVED`) | Deletes from both `admins` and `admin_rights` atomically. |

#### `backend/src/routes/admin/adminUsers.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `GET /api/admin/users` | `requirePermission("manage_users")` | Read-only (none) | Bounded pagination (`<= 200`), literal `LIKE` escaping. |
| `GET /api/admin/users/:id` | `requirePermission("manage_users")` | Read-only (none) | — |
| `POST /api/admin/users/:id/status` | `requirePermission("manage_users")` + `CANNOT_DISABLE_SELF` + `CANNOT_DISABLE_ADMIN` (`isUserAdmin`) | Atomic `runBatch` + `prepareAdminAuditLog` (`USER_STATUS_TOGGLED`) | — |
| `GET /api/admin/users/:id/audit-actions` | `requirePermission("manage_users")` | Read-only (none) | Scoped to `target_type = 'user' AND target_id = ?` (limit 25). |
| `GET /api/admin/users/:id/attempts` | `requirePermission("manage_users")` | Read-only (none) | Limit 50. |
| `POST /api/admin/users/bulk-status` | `requirePermission("manage_users")` + `CANNOT_DISABLE_SELF` + `CANNOT_DISABLE_ADMIN` per target | Atomic `runBatch` + `prepareAdminAuditLog` (`USER_BULK_STATUS_TOGGLED`) | Bounded 1..100 unique IDs. |
| `POST /api/admin/users/:id/reset-attempt-lock` | `requirePermission("manage_users")` | Atomic `runBatch` + `prepareAdminAuditLog` (`USER_ATTEMPT_LOCK_RESET`) | — |

#### `backend/src/routes/admin/adminConfig.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `GET /api/admin/app-config` | `requirePermission("manage_config_maintenance")` | Read-only (none) | Exposes `configuredSecrets.gemini` boolean only. |
| `PUT /api/admin/config` & `PUT /api/admin/app-config` | `requirePermission("manage_config_maintenance")` | Atomic `runBatch` + `prepareAdminAuditLog` (`CONFIG_UPDATED` / `MAINTENANCE_TOGGLED`) | Fails closed on corrupt stored config (`503`). |
| `POST /api/admin/leaderboard-theme` | `requirePermission("manage_config_maintenance")` | Atomic `runBatch` + `prepareAdminAuditLog` (`LEADERBOARD_THEME_UPDATED`) | — |
| `PUT /api/admin/announcement-channel` | Inline `requireAnnouncementChannelEditor` (`isOwner \|\| send_broadcasts \|\| manage_config_maintenance`) | Atomic `runBatch` + `prepareAdminAuditLog` (`ANNOUNCEMENT_CHANNEL_UPDATED`) | Minor inconsistency: inline check instead of `requireAnyPermission` omits `operation_events` security telemetry on 403. |
| `POST /api/admin/announcement-channel/avatar` | Inline `requireAnnouncementChannelEditor` | Atomic `runBatch` + `prepareAdminAuditLog` (`ANNOUNCEMENT_CHANNEL_AVATAR_UPDATED`) | Same inline-check telemetry omission on 403. |
| `DELETE /api/admin/announcement-channel/avatar` | Inline `requireAnnouncementChannelEditor` | Atomic `runBatch` + `prepareAdminAuditLog` (`ANNOUNCEMENT_CHANNEL_AVATAR_DELETED`) | Same inline-check telemetry omission on 403. |
| `POST /api/admin/app-config/maintenance-avatar` | `requirePermission("manage_config_maintenance")` | Atomic `runBatch` + `prepareAdminAuditLog` (`MAINTENANCE_AVATAR_UPDATED`) | — |
| `DELETE /api/admin/app-config/maintenance-avatar` | `requirePermission("manage_config_maintenance")` | Atomic `runBatch` + `prepareAdminAuditLog` (`MAINTENANCE_AVATAR_DELETED`) | — |
| `GET /api/admin/floating-link` | `requirePermission("manage_content")` | Read-only (none) | — |
| `PUT /api/admin/floating-link` | `requirePermission("manage_content")` | Atomic `runBatch` + `prepareAdminAuditLog` (`FLOATING_LINK_UPDATED`) | Enforces `https://`, no embedded credentials. |
| `POST /api/admin/ai-health` | `requireAnyPermission("manage_config_maintenance", "view_analytics_logs", "manage_questions")` | None (rate-limited probe: 4 req / 10s) | Probes Gemini endpoints without leaking key values. |
| `GET /api/admin/api-usage` | `requirePermission("view_analytics_logs")` | Read-only (none) | — |
| `POST /api/admin/questions/reformat-explanation` | `requirePermission("manage_questions")` | None (rate-limited AI helper: 20 req / 60s) | Returns reformatted text without D1 mutation. |

#### `backend/src/routes/admin/adminPremium.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `GET /api/admin/premium/config` | `requirePermission("manage_premium")` | Read-only (none) | Strips retired `webhook_secret`. |
| `PUT /api/admin/premium/config` | `requirePermission("manage_premium")` | Atomic `runBatch` + `prepareAdminAuditLog` (`PREMIUM_CONFIG_UPDATED`) | Confirms 2 batch changes before returning 200. |
| `POST /api/admin/premium/demo/reset` | `requirePermission("manage_premium")` | Atomic `runBatch` + `prepareAdminAuditLog` (`PREMIUM_DEMO_RESET`) | — |
| `POST /api/admin/premium/orders/clear-test` | `requirePermission("manage_premium")` | Atomic `runBatch` + `prepareAdminAuditLog` (`PREMIUM_TEST_ORDERS_CLEARED`) (skipped on `dryRun`) | Deletes only sandbox/test orders, never real UPI orders. |
| `GET /api/admin/premium/transactions` | `requirePermission("manage_premium")` | Read-only (none) | Clamps limit `1..200`. |
| `GET /api/admin/premium/users` | `requirePermission("manage_premium")` | Read-only (none) | Limit `200`. |
| `POST /api/admin/premium/users/grant` | `requirePermission("manage_premium")` | Atomic `activateUserPremium` -> `runBatch` + `prepareAdminAuditLog` (`PREMIUM_GRANTED`) | Requires `confirmLifetime: true` for lifetime grants. |
| `POST /api/admin/premium/users/extend` | `requirePermission("manage_premium")` | Atomic `runBatch` + `prepareAdminAuditLog` (`PREMIUM_EXTENDED`) | Idempotent via `requestId`. |
| `POST /api/admin/premium/users/revoke` | `requirePermission("manage_premium")` | Atomic `runBatch` + `prepareAdminAuditLog` (`PREMIUM_REVOKED`) | — |

#### `backend/src/routes/admin/adminTelegram.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `POST /api/admin/telegram/setup-webhook` | `requireAdmin` + Owner-only (`isOwnerEmail(user?.email, c.env)` -> `403 OWNER_REQUIRED`) | `recordAdminAction` (`TELEGRAM_WEBHOOK_CONFIGURED`) | Non-owner admins strictly blocked. |

#### `backend/src/routes/admin/adminExamsOverhaul.ts`
| Endpoint | Permission / Owner Guard | Audit Logging Behavior | Notes |
|---|---|---|---|
| `POST /api/admin/exams/ai-discover` | `requirePermission("manage_exams")` | None (stateless AI discovery) | — |
| `POST /api/admin/exams/ai-import` | `requirePermission("manage_exams")` | Atomic `db.batch` + `prepareAdminAuditLog` (`EXAMS_AI_IMPORTED`) | — |
| `GET /api/admin/exams/:id/topics` | `requireAnyPermission("manage_exams", "manage_syllabus", "manage_generated_tests", "manage_questions")` | Read-only (none) | — |
| `POST /api/admin/exams/:id/topics/auto-generate` | `requireAnyPermission("manage_exams", "manage_syllabus")` | **None** | Mutates `exam_topics` without an `admin_audit_log` entry. |
| `POST /api/admin/exams/:id/topics` | `requireAnyPermission("manage_exams", "manage_syllabus")` | **None** | Mutates `exam_topics` without an `admin_audit_log` entry. |
| `PUT /api/admin/exams/:id/topics/:topicId` | `requireAnyPermission("manage_exams", "manage_syllabus")` | **None** | Mutates `exam_topics` without an `admin_audit_log` entry. |
| `POST /api/admin/exams/:id/syllabus/ingest` | `requireAnyPermission("manage_exams", "manage_syllabus")` | **None** | Mutates `exams.syllabus_outline` without an `admin_audit_log` entry. |
| `POST /api/admin/exams/:id/topics/fill-missing` | `requirePermission("manage_exams")` | Atomic inside `runGeneration` (`GENERATE_*`) | — |
| `GET /api/admin/exams/:id/health` | `requireAnyPermission("manage_exams", "manage_syllabus", "manage_generated_tests", "manage_questions", "view_analytics_logs")` | Read-only (none) | — |
| `DELETE /api/admin/exams/:id/topics/:topicId` | `requireAnyPermission("manage_exams", "manage_syllabus")` | **None** | Deletes topic & unlinks references without `admin_audit_log`. |
| `POST /api/admin/exams/:id/topics/reorder` | `requireAnyPermission("manage_exams", "manage_syllabus")` | **None** | Reorders `exam_topics` without `admin_audit_log`. |
| `GET /api/admin/exams/:id/freshness` | `requireAnyPermission("manage_exams", "manage_questions")` | Read-only (none) | — |
| `POST /api/admin/exams/:id/freshness/scan` | `requireAnyPermission("manage_exams", "manage_questions")` | **None** | Writes fingerprint/duplicate metadata without `admin_audit_log`. |
| `POST /api/admin/exams/:id/freshness/resolve` | `requireAnyPermission("manage_exams", "manage_questions")` | Atomic `db.batch` + `prepareAdminAuditLog` (`FRESHNESS_DUPLICATE_DELETED` / `FRESHNESS_KEPT_TWISTED`) | — |

---

### 2.2 Other `/api/admin/*` Mounted Modules (`index.ts:343,348-351`)
**Parent Auth Guard:** `authMiddleware` blocks `!user.isAdmin` (`403 ADMIN_REQUIRED`) on all `/api/admin/*` paths.

| Module & Mount | Endpoint | Permission / Owner Guard | Audit Logging Behavior |
|---|---|---|---|
| `monitoringRoutes` (`/api/admin/system`) | `GET /overview`, `GET /health`, `GET /crashes`, `GET /crashes/:signature`, `GET /security-events`, `GET /incidents-board`, `GET /timeline` | `requirePermission("view_analytics_logs")` | Read-only (none) |
| `monitoringRoutes` | `GET /operations` | `requireAnyPermission("manage_generated_tests", "view_analytics_logs", "manage_exams")` | Read-only (none) |
| `monitoringRoutes` | `POST /jobs/:id/retry` | `requirePermission("manage_generated_tests")` | `recordAdminAction` (`JOB_RETRIED`) + `runGeneration` audit |
| `monitoringRoutes` | `POST /crashes/:signature/resolve` | `requirePermission("view_analytics_logs")` | Atomic `runBatch` + `prepareAdminAuditLog` (`CRASH_RESOLVED`) |
| `monitoringRoutes` | `DELETE /crashes/:signature` | `requirePermission("view_analytics_logs")` + **Owner-only** (`perms?.isOwner`) | Atomic `runBatch` + `prepareAdminAuditLog` (`CRASH_DELETED`) |
| `adminReportRoutes` (`/api/admin/reports`) | `GET /`, `PUT /:id/dismiss`, `PUT /:id/fix-question`, `DELETE /:id/question`, `POST /dismiss-batch`, `DELETE /:id`, `POST /bulk-delete` | Router-wide `adminReportRoutes.use("*", requirePermission("moderate_feedback"))` (+ explicit `requirePermission` on `POST /bulk-delete`) | All mutations use atomic batch + `prepareAdminAuditLog` |
| `adminModerationRoutes` (`/api/admin/moderation`) | `GET /inbox`, `PUT /:kind/:id` | Router-wide `adminModerationRoutes.use("*", requirePermission("moderate_feedback"))` | `PUT /:kind/:id` uses atomic batch + `prepareAdminAuditLog` |
| `adminAuditLogRoutes` (`/api/admin/audit-log`) | `GET /types`, `GET /` | `requireAnyPermission("view_analytics_logs", "manage_config_maintenance")` | Read-only (none) |
| `adminAuditLogRoutes` | `POST /` | `requirePermission("view_analytics_logs")` | `prepareAdminAuditLog` (`source: "client"`, ignores forged email/source) |
| `adminAuditLogRoutes` | `DELETE /` | `requirePermission("view_analytics_logs")` + **Owner-only** (`perms?.isOwner`) | Atomic `clearAuditLogWithSentinel` (`AUDIT_LOG_CLEARED` immutable sentinel) |
| `emojiAdminRoutes` (`/api/admin/emoji`) | `GET /packs`, `GET /packs/:id`, `POST /packs`, `PUT /packs/:id`, `POST /packs/:id/publish`, `PUT /packs/:id/status`, `PUT /global-telegram-status`, `DELETE /packs/:id`, `GET /items`, `DELETE /items/:id`, `POST /upload`, `POST /import/telegram`, `POST /import/noto`, `GET /placements`, `POST /placements`, `DELETE /placements` | Router-wide `emojiAdminRoutes.use("/*", requirePermission("manage_content"))` | All mutations log atomically via `prepareAdminAuditLog` |

---

### 2.3 Privileged Domain Routes Outside `/api/admin/*`
**Parent Auth Guard:** `authMiddleware` (requires valid Firebase or student JWT for non-public endpoints; `isAdmin` is `false` for all `worker_student` tokens).

| Module & Mount | Privileged Endpoints | Individual Guard | Audit Logging Behavior |
|---|---|---|---|
| `examRoutes` (`/api/exams`) | `POST /`, `PUT /reorder`, `PUT /:id`, `PUT /:id/leaderboard-theme`, `PUT /:id/image`, `PUT /:id/rename`, `GET /:id/deletion-info`, `POST /:id/unpublish-tests`, `DELETE /:id`, `POST /:id/avatar`, `DELETE /:id/avatar`, `POST /:id/tests/avatar` | `requirePermission("manage_exams")` | Atomic `prepareAdminAuditLog` (`DELETE /:id` logs inside `cascadeDeleteRecord`) |
| `examRoutes` (`/api/exams`) | `POST /:id/syllabus/reassign`, `POST /:id/syllabus/share-sub-exams`, `POST /:id/syllabus`, `DELETE /:id/syllabus` | `requirePermission("manage_syllabus")` | Atomic `prepareAdminAuditLog` |
| `examRoutes` (`/api/exams`) | `GET /`, `GET /:id` (saved prompt redaction) | `authMiddleware` + `getAdminPermissions` check (`manage_exams` / `manage_syllabus` / `manage_generated_tests`) | Read-only; hides `generationPrompt`/`aiPrompt` from students & non-exam admins |
| `questionRoutes` (`/api/questions`) | `POST /`, `POST /batch`, `PUT /:id`, `DELETE /:id`, `POST /bulk-delete`, `POST /bulk-topic` | `requirePermission("manage_questions")` | Atomic `prepareAdminAuditLog` |
| `questionRoutes` (`/api/questions`) | `GET /:id` | `authMiddleware`; answer keys/explanations hidden unless `user.isAdmin` | Read-only |
| `generatedTestRoutes` (`/api/generated-tests`) | `GET /` | `requireAnyPermission("manage_generated_tests", "view_analytics_logs", "manage_exams")` | Read-only (admin inventory list) |
| `generatedTestRoutes` (`/api/generated-tests`) | `POST /bulk-status`, `POST /:id/avatar`, `DELETE /:id/avatar`, `PUT /:id/schedule`, `PUT /:id/status`, `GET /:id/deletion-info`, `DELETE /:id`, `POST /assemble-from-bank`, `POST /generate-now`, `POST /generate`, `POST /:id/regenerate` | `requirePermission("manage_generated_tests")` | Atomic `prepareAdminAuditLog` (`DELETE /:id` in `cascadeDeleteRecord`; generate/assemble in `services/generation.ts`) |
| `bannerRoutes` (`/api/banners`) | `GET /manage`, `POST /`, `PUT /:id/link`, `PUT /:id/status`, `DELETE /:id`, `PUT /reorder`, `PUT /:id/reorder` | `requirePermission("manage_content")` | Atomic `prepareAdminAuditLog` on all writes |
| `broadcastRoutes` (`/api/broadcasts`) | `POST /`, `PUT /:id`, `POST /:id/pin`, `POST /:id/cancel`, `DELETE /:id`, `POST /bulk-delete` | `requirePermission("send_broadcasts")` | Atomic `prepareAdminAuditLog` on all writes |
| `feedbackRoutes` (`/api/feedback`) | `GET /messages`, `PUT /messages/:id/read`, `DELETE /messages/:id`, `POST /messages/:id/reply`, `POST /posts`, `PUT /posts/:id`, `DELETE /posts/:id`, `GET /posts/:postId/replies`, `PUT /posts/:postId/replies/:replyId/read`, `DELETE /posts/:postId/replies/:replyId` | `requirePermission("moderate_feedback")` | Atomic `prepareAdminAuditLog` on all writes |
| `pollRoutes` (`/api/polls`) | `POST /`, `PUT /:id/status`, `DELETE /:id` | `requirePermission("moderate_feedback")` | Atomic `prepareAdminAuditLog` on all writes |
| `appContentRoutes` (`/api/app-content`) | `PUT /:type` | `requirePermission("manage_content")` | Atomic `prepareAdminAuditLog` |
| `reportRoutes` (`/api/reports`) | `GET /` | `requirePermission("moderate_feedback")` | Read-only |
| `roomRoutes` (`/api/rooms`) | `DELETE /:roomId/messages` | `requirePermission("send_broadcasts")` | Atomic `db.batch` + `prepareAdminAuditLog` (`ROOM_HISTORY_CLEARED`) + `eve_room_admin_log` |
| `roomRoutes` (`/api/rooms`) | Channel writes / admin overrides (`POST/PUT/DELETE /:roomId/messages*`, `PUT/DELETE /:roomId`, etc.) | `canManageRoom` (`user.isAdmin` + `getAdminPermissions` includes `send_broadcasts`) or room-owner/moderator checks | Room admin log + `prepareAdminAuditLog` on channel/message admin writes |
| `typographyRoutes` (`/api/typography`) | `GET /published` | `authMiddleware` | Strips `published_by`/`updated_by` when `!user?.isAdmin` |

---

### 2.4 Non-Firebase Control Planes, Diagnostics, & MCP OAuth 2.1

| Endpoint / Router | Parent Auth Guard | Individual / Ownership Guard | Disabled-Account & Fail-Closed Behavior | Audit Logging |
|---|---|---|---|---|
| `GET /api/diag/d1`, `GET /api/health/d1`, `GET /api/diag/storage`, `GET /api/health/storage` (`index.ts:184-317`) | Allowlisted in `authMiddleware`; guarded by `isDiagnosticAuthorized` | `X-Diagnostic-Key` / Bearer === `DIAGNOSTIC_KEY` OR verified Firebase ID token + D1 `admins` + `view_analytics_logs` | Rejects missing/unverified/non-admin/missing-right tokens (`401`); **now checks `users.disabled === 1` (`401`) and fails closed on DB error** | None (diagnostic probes; `/api/diag/d1` inserts & deletes ephemeral `diag-*` row) |
| `telegramMiniAppApi` (`/api/telegram/miniapp/*`, `routes/telegramMiniApp.ts:135-2173`) | Allowlisted in `authMiddleware`; router-wide `telegramMiniAppApi.use("*")` | `verifyTelegramInitData` enforces HMAC-SHA256(`WebAppData`, `TELEGRAM_BOT_TOKEN`), `auth_date` <= 24h, and `isTelegramOwner(TELEGRAM_OWNER_ID)` (`401`/`403`) | Fails closed when `TELEGRAM_BOT_TOKEN` or `TELEGRAM_OWNER_ID` missing or non-owner | Most mutations log via `prepareAdminAuditLog`; **exceptions without audit log:** `DELETE /exams/:id`, `DELETE /tests/:id`, `POST /exams/:id/generate`, `POST /exams/:id/assemble` |
| `telegramWebhookRoutes` (`POST /api/telegram/webhook`, `routes/telegramWebhook.ts:259`) | Allowlisted in `authMiddleware` | Checks `X-Telegram-Bot-Api-Secret-Token === TELEGRAM_WEBHOOK_SECRET` **if `TELEGRAM_WEBHOOK_SECRET` is set**, plus `isTelegramOwner(from.id)` on both `callback_query` and `message` | Fails closed on wrong secret (`401`) and silently ignores non-owner updates (`TELEGRAM_OWNER_ID`); if `TELEGRAM_WEBHOOK_SECRET` is unset, relies solely on `from.id` | Commands/callbacks log via `patchAppConfigFields` / `prepareAdminAuditLog` / `recordAdminAction` |
| `mcpOAuthRoutes` (`/oauth/*`, `.well-known/*`, `mcp/mcpOAuth.ts`) | Mounted before `/api/*` | `/oauth/authorize` & `/oauth/consent` require Firebase admin ID token + `admins` membership + `users.disabled !== 1` + CSRF HMAC (`MCP_OAUTH_CSRF_SECRET` / `EVE_MCP_SECRET`); D1 rate-limited | `isUserDisabled` fails closed on D1 error; CSRF fails closed if secrets unset; PKCE S256 & atomic single-use code/refresh rotation | `oauth_clients`/`codes`/`tokens` lifecycle in D1 |
| `handleMcpRequest` (`/mcp`, `mcp/mcpHandler.ts`) | Mounted before `/api/*` | Dual auth: `X-Eve-Mcp-Secret` (`EVE_MCP_SECRET`) OR OAuth 2.1 Bearer access token with scope check (`mcp:exams.read`, `mcp:tests.draft`) + `isUserAdmin` + `users.disabled !== 1` | Revoked/expired/wrong-resource tokens fail closed (`401`/`403`) | `eveMcpService.ts` logs uploads atomically via `prepareAdminAuditLog` + `runBatch` |

---

## 3. Verified Test Coverage (Exact Test Names in `backend/test/`)

All test names below were verified directly in `backend/test/*.test.*`:

- **Authentication, Claims, & Disabled Accounts (`firebase_id_token_verification.test.mjs`, `eve_mcp_oauth21.test.mjs`):**
  - `verifyFirebaseIdToken accepts genuine EVE project tokens and enforces skew-safe time bounds`
  - `verifyFirebaseIdToken rejects project number and invalid audience or issuer claims`
  - `verifyFirebaseIdToken rejects expired, missing, non-numeric, and future time claims (exp, iat, auth_time)`
  - `authMiddleware rejects invalid Firebase claims and keeps D1 admins, admin_rights, and disabled checks authoritative`
  - `OAuth 2.1 end-to-end: Firebase Admin auth, PKCE S256, code replay, refresh rotation, revocation, and /mcp scopes`
  - `Security fix 1: isUserDisabled fails closed on DB errors while allowing admins without a users profile row`
  - `Security fix 2: CSRF secret hardening fails closed when both MCP_OAUTH_CSRF_SECRET and EVE_MCP_SECRET are missing`
  - `Security fix 3: concurrent Promise.all refresh rotation revokes entire family and failed insert rolls back cleanly`
  - `Security fix 4: D1-backed per-IP rate limiting protects /oauth/register, /oauth/authorize, /oauth/token, and /oauth/revoke`
- **Role & Permission Matrix (`admin_rights.test.mjs`, `admin_hardening_t2.test.mjs`, `production_safety_and_rbac.test.mjs`, `admin_guards.test.mjs`):**
  - `Admin rights: GET /api/admin/me returns owner vs dynamic admin permissions`
  - `Admin rights: requirePermission enforcement allows permitted action and denies unpermitted action`
  - `Admin rights: Owner permissions cannot be modified (built-in owner immutability)`
  - `Admin rights: Self-escalation and granting unheld rights are blocked`
  - `Admin rights: Successful rights update generates ADMIN_RIGHTS_CHANGED audit log`
  - `Admin rights: permission lookup failure cannot reach a protected write`
  - `Admin rights: missing explicit rights never becomes all rights`
  - `Admin rights: stale rights without active admin membership cannot authorize writes`
  - `Admin rights: owner default creation remains compatible with existing Android clients`
  - `Admin rights: malformed creation rights never grant implicit privileges`
  - `Admin rights: lesser admin cannot remove a more privileged admin`
  - `Admin rights: verified admin may remove a lesser privileged admin`
  - `built-in owner authority requires active D1 membership`
  - `owner membership migration is idempotent and excludes forged owner titles`
  - `Admin directory requires manage_admins_rights even for an authenticated admin`
  - `OWNER_EMAILS: fail-closed when configured, empty when unset, D1 admin_rights preserved`
  - `GET /api/admin/dashboard paginates exams safely and returns error codes without raw SQL leaks`
  - `Admin routes return unified { success: false, code, error } failure contract`
  - `Multi-role RBAC matrix enforces exact granular permissions across all aligned endpoints`
  - `Dashboard computes accurate full-catalog exam status counts and gates exam catalog/metrics behind canViewExamCatalog`
  - `Admin guards: POST /api/admin/admins email validation and idempotency`
  - `Admin guards: DELETE /api/admin/admins/:email self, built-in, and last admin protection`
  - `Admin guards: POST /api/admin/users/:id/status cannot disable self or any admin`
  - `Admin guards: Premium grant, extend, and revoke validation`
  - `Admin guards: PUT /api/admin/config type and boundary validation`
- **Users, Exports, Analytics, Monitoring, & Diagnostics (`admin_users_pagination.test.mjs`, `admin_export.test.mjs`, `admin_analytics_mission5.test.mjs`, `admin_monitoring_and_analytics.test.mjs`, `admin_mastery_t6.test.mjs`, `diagnostic_admin_authority.test.mjs`):**
  - `unauthorized users cannot access records even with pagination parameters`
  - `unauthorized status changes are rejected`
  - `Admin Export: Unauthorized and non-admin requests are rejected`
  - `Admin Export: Output schema matches contract and contains ZERO student PII`
  - `Mission 5 Analytics Routes: RBAC enforces view_analytics_logs and manage_premium strictly`
  - `Crash center: plain-English enrichment, resolve, reopen on recurrence, and Owner-only delete`
  - `GET /api/admin/system/security-events classifies real security and backend error events`
  - `T6 routes: global search, CSV export permission + escaping, attempt lock reset, moderation inbox, scheduled broadcasts & incidents board`
  - `diagnostics require signed Firebase identity, verified email, D1 membership and rights` *(extended in this PR to assert `users.disabled = 1` rejection)*
- **Audit Log Integrity & Atomicity (`admin_audit_log.test.mjs`, `recent_actions.test.mjs`, `production_safety_and_rbac.test.mjs`):**
  - `POST /api/admin/audit-log creates client audit record and ignores forged email/source`
  - `Batch atomicity: audit log is rolled back if mutation fails`
  - `missing audit migration prevents admin mutation and rolls back its D1 batch`
  - `single admin audit writes reject a missing audit table`
  - `audited mutations require an atomic D1 batch`
  - `DELETE /api/admin/audit-log enforces Owner-only access and supports category clear`
  - `Audit log clear enforces olderThanDays retention, preserves AUDIT_LOG_CLEARED sentinels, and records atomic accountability`
  - `Recent Actions: authorization requires view_analytics_logs right`
- **Domain & Secondary Control Plane RBAC (`report_mutation_integrity.test.mjs`, `broadcast_create_failclosed.test.mjs`, `broadcast_visibility.test.mjs`, `poll_status_confirmation.test.mjs`, `emoji_system.test.mjs`, `banners.test.cjs`, `app_content_boundary.test.mjs`, `generated_tests_admin_read_rights.test.mjs`, `rooms_phase_a.test.mjs`, `speed_ai_telegram_control.test.mjs`, `eve_mcp_integration.test.mjs`):**
  - `report mutations enforce real Worker moderator right for every route`
  - `a limited admin cannot publish a broadcast through client-side role hints`
  - `limited admins cannot read targeted broadcasts or sender identity without send_broadcasts`
  - `poll status rejects local admin claims without the server right`
  - `Admin permissions: requirePermission('manage_content') protects emoji routes`
  - `students cannot upload or edit banner links`
  - `content mutations require fresh rights and current membership`
  - `an admin without manage_generated_tests cannot list or read unpublished generated tests`
  - `EVE Rooms Phase A: RBAC gates channel writes to send_broadcasts and supports edit, soft-delete, search & pagination`
  - `EVE Rooms: PUT settings (hideDateHeaders, chatTheme, wallpaperUrl) and DELETE clear chat work with RBAC`
  - `telegramWebhook verifies secret & owner ID, runs commands, uploads banner & approves UPI`
  - `Telegram Mini App HMAC-SHA256 verification and API routes enforce owner access`
  - `Security: GET /api/exams and GET /api/exams/:id hide saved prompts from students and non-exam admins, preserve for exam admins`

---

## 4. Findings, Inconsistencies, & Resolution Summary

1. **[FIXED] Disabled-account bypass on `/api/diag/*` and `/api/health/*` (`backend/src/index.ts`):**
   - **Finding:** `isDiagnosticAuthorized` verified Firebase ID token, `admins` membership, and `view_analytics_logs`, but skipped the `users.disabled === 1` check enforced by `authMiddleware` and `mcpOAuth.ts`.
   - **Fix & Regression Test:** Added a fail-closed `SELECT disabled FROM users WHERE id = ? OR LOWER(TRIM(email)) = ? LIMIT 1` check inside `isDiagnosticAuthorized` and added disabled-account assertions to `"diagnostics require signed Firebase identity, verified email, D1 membership and rights"` in `backend/test/diagnostic_admin_authority.test.mjs`.
2. **[OBSERVATION — NO BYPASS] Inline permission helper in `adminConfig.ts` (`PUT /announcement-channel`, `POST/DELETE /announcement-channel/avatar`):**
   - Uses `requireAnnouncementChannelEditor` (`isOwner || send_broadcasts || manage_config_maintenance`) and fails closed `403 MISSING_PERMISSION`, but bypasses `requireAnyPermission`'s `operation_events` `admin_permission_denied` telemetry recording.
3. **[OBSERVATION — AUDIT GAP] Unaudited topic/freshness/Mini-App mutations:**
   - `adminExamsOverhaul.ts` (`POST/PUT/DELETE/reorder /exams/:id/topics*`, `POST /exams/:id/syllabus/ingest`, `POST /exams/:id/freshness/scan`) and `telegramMiniApp.ts` (`DELETE /exams/:id`, `DELETE /tests/:id`, `POST /exams/:id/generate`, `POST /exams/:id/assemble`) enforce proper auth/RBAC but do not append entries to `admin_audit_log`.
4. **[OBSERVATION — DEPLOYMENT HYGIENE] Optional `TELEGRAM_WEBHOOK_SECRET` in `telegramWebhook.ts`:**
   - Header validation is skipped when `TELEGRAM_WEBHOOK_SECRET` is unset, falling back to `isTelegramOwner(from.id)`. Production deployments must keep `TELEGRAM_WEBHOOK_SECRET` configured.
5. **[OBSERVATION — INTENTIONAL] Un-permissioned router endpoints with internal scoping:**
   - `GET /api/admin/me`, `GET /api/admin/dashboard`, and `GET /api/admin/search` require `requireAdmin` + `getAdminPermissions` (failing closed `403` if `null`) and scope returned sections/entities to caller rights rather than gating the entire endpoint behind a single right.
   - `POST /api/admin/admins` defaults `rights` to `[...callerPerms.rights]` when `body.rights === undefined`, bounded by caller's own rights and explicitly covered by `admin_rights.test.mjs`.
   - `POST /api/admin/telegram/setup-webhook` (`adminTelegram.ts`) has no dedicated automated test in `backend/test/`, though it is guarded by `authMiddleware`, `requireAdmin`, and `isOwnerEmail(user?.email, c.env)` (`403 OWNER_REQUIRED`).
