# EVE Mission Prompt Template (v4)

Canonical template for all `MISSION <ID>` prompts governed by `AGENTS.md`, locking the **Hybrid Operating Model** (Symptom-First Planner + Local-Agent-Investigates Executor).

```text
PRE-PROMPT PROOF
- Base SHA: main@<short-sha> (CI runs GREEN)
- Files verified live: <exact repo/upstream paths read before drafting>
- Scope: <UI-only / Backend-only / Docs-only; coupled files noted>
- Unverified risks: <items requiring local STEP 0 investigation or device verification>

MISSION <ID> | base: main@<short-sha> | rules: AGENTS.md v3 (nothing below overrides it)
OWNER-AUTHORIZATION: <optional, e.g. Gate-Change: <ID> or OWNER-OVERRIDE: <rule> — <reason>>

GOAL
<1-3 sentences stating the concrete end-to-end outcome.>

REPO TRUTH (planner-verified @ <short-sha>)
F1. <fact> | anchor: <path::symbol> | verify: <command> | expect: <output>
H1. <hypothesis to resolve in STEP 0> | agent must confirm in STEP 0.

SCOPE
Primary:
- <exact file/glob list>
Coupled-by-rule (pre-authorized, list in report):
- PORT_MANIFEST.json (`eve_sha256` updates for every modified `eve/**.java` file)
- <any caller files discovered during STEP 0 caller audit>
Forbidden:
- backend/migrations/** (unless authorized), MessagesStorage.java, cache4.db, .github/governance_baseline.json (no ratchet increases)

STEP 0 - PREFLIGHT & LOCAL ROOT-CAUSE INVESTIGATION (no edits)
1. Run every `verify:` in F1..Fn and resolve H1..Hn.
2. Locally trace full call chains (`rg`/`grep` callers + read pinned DrKLO `org/telegram/ui/**` or `backend/**` source) and prove exact root causes before editing.
3. On any mismatch, mark only the affected R as `DEVIATION` (state repo truth), skip only that R, and continue the rest.

R1 <Short Title> (= 1 commit[, Gate-Change: <ID>])
Symptom: <exact owner-reported bug/gap or concrete failure scenario>
Expected outcome: <verifiable Telegram/backend end state>
Upstream/Repo search target: <pinned DrKLO/Telegram or backend files/symbols to investigate locally>
Root-cause proof (STEP 0): <to be populated by Coding Agent before editing — full caller chain + exact root cause>
Requires: <F#/H# prerequisites>
Detail ledger:
  D1 <atomic outcome-focused change> | check: <grep/test command> (<expected>)
  D2 <atomic outcome-focused change> | check: <grep/test command> (<expected>)
Forbidden after: <retired symbol/pattern or broken behavior> | check: <grep/test command> (= 0 hits)
Compile-risk: <signature/import/Java-8 or tsc check + caller grep (= 0 old hits)>
Ensures: <postcondition tests / governance checks>

TRAPS (max 3, this mission only)
T1 No local `javac` on Termux: grep edited Java files for missing imports, signature callers, and Java 8-only APIs (for `backend/`, run `npm run build && npm test`).
T2 `PORT_MANIFEST.json`: recompute `eve_sha256` for every modified `eve/**.java` file before committing (leave untouched for backend/docs-only packs).
T3 <mission-specific trap>

DONE = all ledger rows (R1..Rn, every Dn) PASS + compile proofs + CI 100% GREEN.
REPORT EXTRAS (rest per AGENTS.md): STEP 0 root-cause findings; table `[Rn.Dn | PASS/DEVIATION | evidence]`; compile proofs; coupled files touched; deploy notes.
END OF PROMPT
```

## Hybrid Operating Model & 6 Permanent Hard Limits

- **Hybrid Operating Model** (Symptom-First Planner + Local-Agent-Investigates Executor):
  - **Planner owns**: verified user symptom, expected Telegram/backend outcome, tight scope (max 3–4 focused `R#`, UI vs Backend split), upstream/repo search targets (no blind line-by-line micro-prescriptions), and Symptom-First Zero-Trust Audit.
  - **Coding Agent owns**: local full-codebase root-cause investigation (`rg`/`grep` callers + pinned upstream DrKLO `org/telegram/ui/**` or `backend/**` source code) proven in `STEP 0` BEFORE writing any fix, minimal root-cause implementation, and full verification proofs.

1. **Zero Unread Upstream/UI Claims**: Never cite or mandate an upstream DrKLO/Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`) or EVE UI method, signature, or rendering behavior without first reading the actual source lines.
2. **Full Shared-Helper Caller Audit**: Before changing any shared helper (`EveAdminUiChrome`, `EveAdminAvatarChrome`, `EveExamRepository`, etc.), the Coding Agent must audit every caller across the codebase during `STEP 0` and include coupled call-site updates in `SCOPE`.
3. **Logic + Render Both Required**: Every UI/UX fix must pair state/data correctness (`Logic` anchor) with actual layout/draw/animation parity (`Render` anchor); backend-only or logic-only fixes are insufficient for visual bugs.
4. **Pack Size & Domain Cap**: Cap each pack at 3–4 focused requirements (`R1..R4`); split Android UI packs from Backend/Worker packs so every pack stays reviewable and verifiable in one CI cycle.
5. **Visible Pre-Prompt Proof**: Every mission prompt must open with a filled `PRE-PROMPT PROOF` block listing base SHA, files verified live, scope, and unverified risks.
6. **Symptom-First Zero-Trust Audit + Backend Proof**: Reviewer audits start from the owner-reported symptom and verify actual pushed GitHub diff lines, negative greps, CI run IDs, and deployed Worker/D1 proof when `backend/` changes.

## 8-Step Planner Pre-Flight Checklist

1. **Pin Base SHA**: Verify `main@<sha>` is clean and green before drafting `REPO TRUTH`.
2. **Verify Facts (`F1..Fn`)**: Run exact `verify:` commands for every path, constant, and symbol cited in the prompt.
3. **Isolate Hypotheses (`H1..Hn`)**: Put unverified schema/column/caller assumptions in `H#` for `STEP 0` local investigation.
4. **Lock Scope & Coupled Paths**: List exact `Primary`, `Coupled-by-rule` (including `PORT_MANIFEST.json` when Java changes), and `Forbidden` paths.
5. **Decompose `R1..Rn` Sequentially**: Max 3–4 focused requirements per pack; split UI vs Backend packs, 1 commit per `R#`, with non-overlapping scope where possible.
6. **Attach Symptom, Outcome & Search Targets**: Specify `Symptom`, `Expected outcome`, `Upstream/Repo search target`, and executable `Detail ledger` checks without blind line-by-line micro-prescriptions.
7. **Declare `Forbidden after` & `Compile-risk`**: Pair every retirement with a `= 0 hits` negative grep and every Java/TS signature change with caller verification.
8. **Budget & Governance Check**: Ensure `Gate-Change` / `OWNER-OVERRIDE` is explicit if protected files are touched, and confirm `END OF PROMPT` closes the prompt.
