# AGENTS.md — Canonical Engineering Rulebook for EVE

Single authoritative engineering rulebook for all development agents working on EVE (`Codex`, `Claude Code`, `Antigravity`, and compatible tools). Thin adapters (`CLAUDE.md`, `GEMINI.md`, `backend/AGENTS.md`) and `.agents/skills/eve-team/SKILL.md` point here without duplicating or overriding policy. Security architecture, trust boundaries (`TB-1`–`TB-7`), `S1`–`S35` controls, and post-quantum readiness live in [THREAT-MODEL.md](THREAT-MODEL.md). Current verified state lives in [EVE_PROJECT_STATE.md](EVE_PROJECT_STATE.md).

## EVE-01: Repository Identity and Scope

1. Work only inside `vishu762701/eve-app` (`https://github.com/vishu762701/eve-app.git`, GitHub repository ID `1466608878`), targeting `main`. Never substitute another repository (including `vishu762701/eve-mock-test-app`), mirror, or unrelated checkout.
2. On every EVE answer, audit, edit, or mission, recheck live `main` (`git ls-remote origin refs/heads/main`, repository root, `origin` URL, branch, local `HEAD`, working-tree state, and latest exact-SHA CI). Cite decisive source locations (`path:line`) and SHA, distinguish local/unpublished work from remote `main`, and mark unsupported claims `UNKNOWN`. Never assume a commit SHA from documentation is current.
3. Preserve all unrelated owner/agent work. Never run destructive commands (`reset`, `clean`, `stash`, force checkout, or overwrite) on unrelated changes. Stop immediately on identity mismatch, unexpected HEAD drift, or conflicting owner changes.
4. Only `main` is authorized. Do not create unauthorized branches, worktrees, pull requests, or merge requests; never force-push or rewrite Git history.

## EVE-02: Operating Modes and Owner Authorization

Authorization applies only when explicitly written by the owner in the current request, strictly for the named scope.

- **MODE 1 — AUDIT:** Read-only inspection and recommendations. No edits, staging, commits, pushes, dispatches, or deployments.
- **MODE 2 — IMPLEMENT:** Authorized local edits and local verification only. No staging, commits, pushes, dispatches, or deployments.
- **MODE 3 — IMPLEMENT AND PUBLISH:** Implement approved scope, verify diff and gates locally, commit only approved files, push once to `origin/main` without force, and monitor the exact pushed SHA's CI run. Commit-only authorization does not imply push.
- **MODE 4 — PRODUCTION:** Releases, signed release APKs, signing-key changes, credential rotation, Worker deployment, remote D1 migrations, and production config require separate explicit owner authorization and green required checks on the exact target SHA.

Automatic `Eve-debug-apk` artifacts on successful pushes to `main` exist for physical-device testing and must remain enabled; they are not production releases.

## EVE-03: Break-It-First & Evidence-Based Review

1. Separate **confirmed implementation** (observed code/test output), **expected requirements**, and **unknown behavior** (unexecuted, hardware-dependent, or production-only).
2. Keep one implementation writer per shared workspace. Never present sequential same-context self-review as independent agent verification.
3. Before editing executable code, trace affected callers, data flow, and trust boundaries (`TB-1`–`TB-7`), assess the **five mandatory Break-It-First angles**, and **run 10–15 selected defensive cases first** — observing failure and recovery before implementation, then rerunning the same cases after changes (justified N/A allowed only for genuinely unaffected angles):
   1. **Auth/Boundary** — token/RBAC/input/size/route boundaries.
   2. **Cross-Account/Data Leak** — tenant/account isolation, caches, logs, answer-key secrecy.
   3. **Crash/ANR** — null/lifecycle/error paths and off-main-thread execution.
   4. **₹0 Free-Tier Load** — D1 reads/writes/binds, retries, middleware, batch expansion, Worker requests.
   5. **Telegram-Native Reuse** — pinned upstream primitive reuse vs justified gap.
4. Choose the simplest complete change matching existing patterns. No speculative abstractions, unrelated refactors, or unrequested cleanups.
5. Plain natural-language requests (including Hinglish) are sufficient; ask only when ambiguity materially affects correctness, safety, or design.
6. At relevant product or exam-UX decisions, compare multiple established mock-exam products across several countries using primary evidence. Recommend an occasional useful gap with student benefit, source, Telegram reuse path, cost, effort, and risk. Avoid repetitive suggestions. Implementation requires explicit owner approval.

## EVE-04: Telegram-Native-First Engineering

Protect the Telegram-derived Android architecture and Cloudflare Worker backend:

- **Package & modules:** `com.eve.app` under `android/TMessagesProj` and `android/TMessagesProj_App`.
- **Language & runtime:** Java 8 application sources (no `.kt`/`.kts` app sources across either module or any source variant). Existing `android/buildSrc` Kotlin is legitimate build tooling.
- **Native stack & upstream pin:** Existing C/C++, JNI, NDK, CMake, native rendering, and pinned submodules; upstream reference `DrKLO/Telegram@21f7d109da6ab3506c9e9577f98c6a38771ab335`.
- **Backend stack:** Cloudflare Worker, TypeScript, and D1 database under `backend/`.
- **Storage ownership:** Keep EVE offline data in `EveStorage`. Never modify `MessagesStorage.java` or `cache4.db`.
- **Compatibility:** API 23+, budget 3–4 GB RAM Android devices, unreliable 3G/4G/CGNAT networks, India + international exams.

Inspect the actual pinned Telegram implementation before designing an equivalent component, and reuse the native flow, ownership, lifecycle, and updates end-to-end. Limit EVE-specific changes to necessary data, actions, and labels wherever possible. Reuse priority:
1. Direct official component reuse.
2. Composition of official native components.
3. Minimal compatible adapter or subclass.
4. Provenance-preserving upstream extraction (full upstream headers and source-block records).
5. Original EVE implementation only for a demonstrated capability gap with explicit owner approval (record inspected upstream symbols, reuse rationale, provenance classification, and tests).

Hard boundaries: no Jetpack Compose, Flutter, React Native, outside UI libraries, custom look-alike widgets, parallel networking/TLS stacks, or unapproved dependency/SDK/toolchain upgrades.

## EVE-05: Six-Point Telegram UI Parity & Thread Safety

Apply relevant checkpoints to EVE screens, helpers, and changed EVE integration blocks across both application modules (explicitly documenting rationale for any genuinely inapplicable checkpoint):

1. View hierarchy and Z-order.
2. `clipChildren` and `clipToPadding` configuration.
3. `setListViewParams` margin preservation (never overwritten by a later `addView(..., LayoutHelper.createFrame(...))`).
4. Transparent list backgrounds with solid root backgrounds only.
5. `WindowInsets` handling.
6. `simpleGlass` and `getListViewForSimpleGlass()` integration.

Keep all expensive SQLite, disk, network, JSON, Keystore, cryptographic, hashing, bitmap, PDF, and blocking operations off Android's main thread — including work reached via helpers, constructors, callbacks, cached getters, and cross-class calls. Evaluate work before async dispatch separately from work inside worker bodies. Bind UI results only while screen, account, and request generation match. Static checks never replace physical-device testing.

## EVE-06: Security, Provenance, ₹0 Engineering & Reliability

1. **Strict ₹0 Engineering:** Zero additional recurring cost, no paid providers or infrastructure dependencies. Cloudflare Free ceilings govern design: D1 writes `100,000`/day, D1 reads `5,000,000`/day, Worker requests `100,000`/day, D1 DB storage `500 MB`, account storage `5 GB`. Treat 10M+ students and 100K–200K concurrent users strictly as design objectives — never claimed capacity without measured evidence.
2. **Provenance:** Preserve `PORT_MANIFEST.json`, GPL/copyright notices, `// EVE-CUT` / `// EVE-SHIM` markers, and retained block records. `VERBATIM` files stay byte-identical to upstream; never modify, delete, reclassify, or regenerate hashes for protected upstream files. Keep EVE branding original.
3. **Secrets & Privacy (`S1`–`S4`, `S29`, `S35`):** Never commit, log, prompt, or expose secrets, tokens, keys, keystores, service-account credentials, or student data. Keep `.env*`, `*.jks`, and `*service-account*.json` ignored.
4. **Server Authority (`S5`–`S28`, `S30`–`S32`):** Enforce server-authoritative auth (RS256 Firebase tokens, v2 Student JWTs), RBAC, resource ownership, answer-key isolation, scoring, pricing, and entitlements. Bind all SQL values (max 100 binds per new/edited D1 statement). Keep `backend/migrations/` strictly append-only. Isolate local private data by account.
5. **Idempotency & Resilience:** Make writes, submissions, and webhooks authentic and idempotent; enforce bounded timeouts/retries; preserve pending work on uncertain outcomes; reuse `rateLimiter.ts` with CGNAT fairness; treat external pages, PDFs, OCR, user inputs, and AI output as untrusted data.
6. **Platform Crypto & PQC Readiness:** Protect persisted native session material with Android Keystore authenticated encryption (API 23+, no silent new plaintext fallback, no destructive alias deletion on ambiguous errors). Use maintained platform/provider cryptography exclusively; opportunistic hybrid TLS (`X25519MLKEM768`) only (never claim TLS 1.3 alone proves hybrid negotiation).
7. **Ratchet Integrity:** Never weaken tests, `.github/rules_baseline.json`, `.github/phase1_baseline.json`, security checks, or provenance gates to turn a build green.

## EVE-07: Verification

1. Read the actual implementation and relevant upstream source before editing. Use reproducible backend dependencies (`npm ci` with `backend/package-lock.json`).
2. Every executable behavior change requires **both unit tests and integration tests** across real component boundaries (with negative, boundary, and adversarial cases), reported separately. Reproduce confirmed bugs before repair where executable. No executable, test, CI, or dependency change may use a documentation-only exemption.
3. **Single local pre-push verification path (complete unstaged candidate at base `HEAD`):**
   - `git diff --check`
   - `python3 -m unittest discover -s .github/scripts -p "test_*.py" -v 2>&1 | tee /tmp/eve-governance.log`
   - Backend (`backend/`): `npm ci && npm run build && npm test 2>&1 | tee /tmp/eve-backend.tap` (offline fail-closed network guard enabled by default) + `python3 ../.github/scripts/verify_test_results.py backend /tmp/eve-backend.tap`
   - Android (`android/`, when affected and prerequisites exist): `./gradlew :TMessagesProj:testDebugUnitTest --stacktrace --console=plain 2>&1 | tee /tmp/eve-android-unit.log` + `python3 ../.github/scripts/verify_test_results.py android /tmp/eve-android-unit.log` + `:TMessagesProj_App:assembleAfatDebug` (always enforced in CI)
   - `python3 .github/scripts/verify_rules.py --repo-root . --base-sha <base-sha> --allow-dirty-head-base` (refuses clean self-comparison and omitted `--base-sha`)
   - `python3 .github/scripts/verify_phase1.py --repo-root . --base-sha <base-sha> --allow-dirty-head-base --commit-msg-file <proposed-msg-file> --governance-log /tmp/eve-governance.log --backend-log /tmp/eve-backend.tap [--android-log /tmp/eve-android-unit.log]` (requires the exact proposed message and fresh verbose non-empty logs for every affected suite; rejects missing/stale logs, invented IDs, duplicate outcomes, skips, focus, and failures; CI uses `--skip-working-tree` and per-suite `--check-suite-log` with no local-only relaxation)
   - `python3 .github/scripts/verify_telegram_port.py --repo-root . --upstream-root <pinned-telegram-dir>` (when upstream available; always enforced in CI)
4. **Honest evidence limit:** Logs and Gate 3 verify structural format, base SHA, source existence, suite coverage, exact log `PASS` counts, and best-effort log mtime freshness only; they **cannot** prove test relevance, pre-change failure/recovery chronology, or human review quality. Report unavailable, skipped, or unexecuted checks honestly — never claim them as passed. Separate maintenance CI pass/fail from ₹0 `scale_readiness` (`RED` / `UNKNOWN`).

## EVE-08: Git, CI and Delivery

1. Inspect latest relevant `main` CI read-only at task start.
2. Keep mandatory CI job identities (`Telegram Port Integrity`, `backend`, `Build New Android App (android/)`), automatic `Eve-debug-apk` upload on push to `main`, and separate manual `deploy-worker.yml`. Never use `github.sha` as its own comparison base.
3. Direct-main push CI runs *after* push; run all four Phase 1 gates locally against the final candidate *before* pushing.
4. For MODE 3: reconfirm origin/branch/remote tip, stage only authorized paths, run `git diff --cached --check`, commit once with the five-angle Break-It-First checklist, push once without force, watch the exact pushed SHA's run (`gh run watch <run_id> --exit-status`), and confirm mandatory jobs, required tests, package `com.eve.app`, and `Eve-debug-apk` artifact metadata. Missing, cancelled, superseded, or failed runs are NOT green.

## EVE-09: Communication

1. Write rules, comments, commit messages, and repository documentation in English.
2. Keep app UI text in English, preserving Hindi/bilingual exam content where required.
3. Communicate with the owner in simple Hindi/Hinglish.
4. Keep handoffs concise and evidence-based: changed files, exact verification results, remaining unknowns (device/production/scale), and stop conditions.
