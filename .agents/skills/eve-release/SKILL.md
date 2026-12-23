---
name: eve-release
description: >-
  Use this skill when explicitly authorized by the owner to prepare, verify,
  execute, smoke-test, or roll back a production Cloudflare Worker deployment
  and remote D1 migration release for EVE.
---

# EVE Production Release & Deployment

Production deployment is **never** automatic on push or PR merge. Explicit owner authorization is mandatory before any production write.

## 1. Explicit Owner Authorization & Preflight
1. Confirm explicit owner approval naming the exact commit SHA on `refs/heads/main` and confirming whether this run is read-only preflight (`preflight_only=true`) or live deployment (`confirm_production=true`, `preflight_only=false`).
2. Verify the exact commit SHA on `origin/main` is `CI_VERIFIED` (`Build Eve APK` run green for that SHA) and `INDEPENDENTLY_REVIEWED` when required.
3. Inspect any new SQL files in `backend/migrations/` to confirm they are append-only, safe for existing rows, and backward-compatible with the currently deployed Worker.
4. Confirm required Cloudflare/Worker secrets exist in GitHub repository secrets (never print secret values).

## 2. Read-Only Production Preflight
1. Dispatch `.github/workflows/deploy-worker.yml` on `refs/heads/main` with `preflight_only=true` and `confirm_production=false` (or review the latest preflight run).
2. Inspect `backend/scripts/production-preflight.mjs` output: pending migrations, remote schema state, and D1 recovery bookmark.
3. Stop immediately if unexpected pending migrations, schema drift, or missing secrets appear.

## 3. Live Deployment (Owner-Authorized Only)
1. Dispatch `.github/workflows/deploy-worker.yml` on `refs/heads/main` with `confirm_production=true` and `preflight_only=false`.
2. Watch the deployment run to terminal completion using `gh run watch <run-id> --exit-status`.
3. Verify every job and step succeeded: migration apply, post-migration schema preflight, Worker deploy, and `backend/scripts/smoke-test.sh`.
4. Verify live Worker responses for key health/auth/RBAC endpoints without exposing secrets or mutating production user data.

## 4. Rollback & Reporting
- If migration fails before Worker deploy: capture the D1 recovery bookmark and exact SQL error; do not rerun blindly or delete migration history.
- If smoke tests fail after Worker deploy: evaluate rolling back the Worker version (`wrangler rollback`) while preserving append-only D1 schema compatibility, and inform the owner immediately.
- Report `DEPLOYED` only when the deployment workflow completed with `success` for the exact SHA. Keep `RUNTIME_ACCEPTED` separate until real-device/owner verification completes.
