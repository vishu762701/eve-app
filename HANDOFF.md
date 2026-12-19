# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Pack 6B Complete (Premium Commercial Engine Backend)**.
- **Pack 6B Modules**:
  - Migrations: `0062_pack6b_coupons.sql` (`premium_coupons`, `premium_coupon_redemptions`) and `0063_pack6b_gates_and_notifications.sql` (`premium_gates` seeded `'default'`, `premium_expiry_notifications`, query indexes).
  - Services: `premiumCoupons.ts` (rate-limited check, single-statement atomic reservation, batch settlement/release), `premiumGates.ts` (`getPremiumGates`, `getSuggestedPlanIds`, `PREMIUM_REQUIRED` payload), `premiumSettlement.ts` (same-batch coupon redemption).
  - Routes & Tests: `adminPremiumCatalog.ts` (Plans/Coupons/Gates CRUD), `adminPremium.ts` (IST 14d `/summary`, cursor-paginated `/users` & `/transactions`, `/orders/:orderId/events`, `/refund`, Owner-only `merchantVpa`), `premium.ts` (`/coupons/validate`, `PLAN_INACTIVE`), `attempts.ts` (active-session non-interruption + dynamic free limit + explanation redaction), `generatedTests.ts` (`isLockedByPremium` w/ public cache isolation), `leaderboard.ts` (rank/cutoff gates), `pack6b_commercial_engine.test.mjs`.
- **Pack 6A (`f2e923a4`) / 5B / 5A / 4 / 3**: Multi-grant/Play billing (`0060`–`0061`), Difficulty/DP (`0059`), Exams/OMR (`0058`), Students 360 (`0057`), Banners (`0056`).
- **Verification**: `tsc --noEmit` clean; `npm test` `545/545` passed locally (no Android files modified).
- **Next for Owner**: Apply D1 migrations `0056`–`0063`, configure Play secrets if not yet set, deploy Worker, then proceed to Pack 6C (Android Premium Console + Play Billing client + scheduled expiry reminders).
