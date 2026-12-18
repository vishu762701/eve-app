# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Pack 6A Complete (Premium Security & Money Core Backend)**.
- **Pack 6A Modules**:
  - Migrations: `0060_pack6a_plans_and_grants.sql` (`premium_plans`, `premium_entitlement_grants` + backfills) and `0061_pack6a_orders_settlements_play.sql` (`premium_orders` extensions, `premium_settlements`, `premium_payment_events`).
  - Services: `premiumAccess.ts` (`getPremiumAccess`, `isUserPremium` global delegation, derived cache helper), `premiumSettlement.ts` (atomic `INSERT INTO premium_settlements` batch lock, scope-aware queuing, isolated `revokeOrderGrant`), `playBillingProvider.ts` (Web Crypto RS256 OAuth2 JWT + Play Developer API verify/ack + SHA-256 token hashing).
  - Routes & Tests: `premium.ts` (`/plan` w/ `checkoutMode`, `/status` w/ `grants[]`, `/play/verify`, `/play/rtdn`, atomic `/webhook`), `adminPremium.ts` (user enrichment + multi-identifier grant + `clear-test` `is_test=1`), `attempts.ts` (exam-scoped access), `authMiddleware.ts`, `auth.ts`, `telegramMiniApp.ts`, `telegramWebhook.ts`, `pack6a_premium_core.test.mjs`.
- **Pack 5B / 5A / 4 / 3**: Exam Detail + Difficulty Engine + DP Inheritance (`0059`), Exams/Scoring/OMR (`0058`), Students 360 + Bulk (`0057`), Banners (`0056`).
- **Next for Owner**: Configure Worker secrets (`GOOGLE_PLAY_SERVICE_ACCOUNT_JSON`, `GOOGLE_PLAY_PACKAGE_NAME`, `GOOGLE_PLAY_RTDN_TOKEN`), apply `0056`–`0061` D1 migrations + deploy Worker, then proceed to Pack 6B (Admin Premium Console) / Pack 6C (Android Play Billing).
