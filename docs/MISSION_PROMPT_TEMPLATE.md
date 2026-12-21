# EVE Mission Prompt Template (v3)

Canonical template for all `MISSION <ID>` prompts governed by `AGENTS.md`.

```text
PRE-PROMPT PROOF
- Base SHA: main@<short-sha>
- Upstream Telegram files read: <exact paths + line ranges read before drafting>
- Shared-helper callers verified: <helper::symbol -> total callers checked>
- Logic + Render anchors: <data/state anchor + UI/render anchor per screen>
- Unverified risks: <items requiring STEP 0 or device verification>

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
- <any caller files if method signatures change>
Forbidden:
- backend/migrations/** (unless authorized), MessagesStorage.java, cache4.db, .github/governance_baseline.json (no ratchet increases)

STEP 0 - PREFLIGHT (no edits)
Run every `verify:` in F1..Fn and resolve H1..Hn. On any mismatch, mark only the affected R as `DEVIATION` (state repo truth), skip only that R, and continue the rest.

R1 <Short Title> (= 1 commit[, Gate-Change: <ID>])
Outcome: <verifiable end state>
Parity anchor: <existing Telegram/EVE reference symbol or N/A>
Requires: <F#/H# prerequisites>
Detail ledger:
  D1 <atomic change> | check: <grep/test command> (<expected>)
  D2 <atomic change> | check: <grep/test command> (<expected>)
Forbidden after: <retired symbol/pattern> | check: <grep command> (= 0 hits)
Compile-risk: <signature/import/Java-8 check + caller grep (= 0 old hits)>
Ensures: <postcondition tests / governance checks>

TRAPS (max 3, this mission only)
T1 No local `javac` on Termux: grep edited Java files for missing imports, signature callers, and Java 8-only APIs.
T2 `PORT_MANIFEST.json`: recompute `eve_sha256` for every modified `eve/**.java` file before committing.
T3 <mission-specific trap>

DONE = all ledger rows (R1..Rn, every Dn) PASS + compile proofs + CI 100% GREEN.
REPORT EXTRAS (rest per AGENTS.md): table `[Rn.Dn | PASS/DEVIATION | evidence]`; compile proofs; coupled files touched; deploy notes.
END OF PROMPT
```

## 6 Permanent Planner & Reviewer Hard Limits

1. **Zero Unread Upstream/UI Claims**: Never cite or mandate an upstream DrKLO/Telegram (`21f7d109da6ab3506c9e9577f98c6a38771ab335`) or EVE UI method, signature, or rendering behavior without first reading the actual source lines.
2. **Full Shared-Helper Caller Audit**: Before changing any shared helper (`EveAdminUiChrome`, `EveAdminAvatarChrome`, `EveExamRepository`, etc.), audit every caller across the codebase and include coupled call-site updates in `SCOPE`.
3. **Logic + Render Both Required**: Every UI/UX fix must pair state/data correctness (`Logic` anchor) with actual layout/draw/animation parity (`Render` anchor); backend-only or logic-only fixes are insufficient for visual bugs.
4. **Pack Size & Domain Cap**: Cap each pack at 3-4 focused requirements (`R1..R4`); split Android UI packs from Backend/Worker packs so every pack stays reviewable and verifiable in one CI cycle.
5. **Visible Pre-Prompt Proof**: Every mission prompt must open with a filled `PRE-PROMPT PROOF` block listing base SHA, upstream Telegram files read, shared-helper callers verified, logic + render anchors, and unverified risks.
6. **Symptom-First Zero-Trust Audit + Backend Proof**: Reviewer audits start from the owner-reported symptom and verify actual pushed GitHub diff lines, negative greps, CI run IDs, and deployed Worker/D1 proof when `backend/` changes.

## 8-Step Planner Pre-Flight Checklist

1. **Pin Base SHA**: Verify `main@<sha>` is clean and green before drafting `REPO TRUTH`.
2. **Verify Facts (`F1..Fn`)**: Run exact `verify:` commands for every line, constant, and symbol cited in the prompt.
3. **Isolate Hypotheses (`H1..Hn`)**: Put unverified schema/column/caller assumptions in `H#` for `STEP 0` resolution.
4. **Lock Scope & Coupled Paths**: List exact `Primary`, `Coupled-by-rule` (including `PORT_MANIFEST.json`), and `Forbidden` paths.
5. **Decompose `R1..Rn` Sequentially**: Max 3-4 focused requirements per pack; split UI vs Backend packs, 1 commit per `R#`, with non-overlapping scope where possible.
6. **Attach Parity Anchors & Detail Ledgers (`D1..Dn`)**: Specify an existing upstream/EVE reference and an executable check per `D#`.
7. **Declare `Forbidden after` & `Compile-risk`**: Pair every retirement with a `= 0 hits` negative grep and every Java/TS signature change with caller verification.
8. **Budget & Governance Check**: Ensure `Gate-Change` / `OWNER-OVERRIDE` is explicit if protected files are touched, and confirm `END OF PROMPT` closes the prompt.
