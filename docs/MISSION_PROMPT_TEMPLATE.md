# EVE Task & Mission Prompt Template (Optional)

This template is **optional** for structured or high-risk work. Ordinary tasks, small fixes, and read-only audits do **not** require rigid prompt syntax. All tasks remain governed by [AGENTS.md](../AGENTS.md) (Kill-Critic Mode).

```text
TASK / MISSION <ID> — <Short Title>
Base: <branch>@<verified-sha>

OWNER APPROVAL (only if applicable)
- <e.g., Gate-Change: <ID>, OWNER-OVERRIDE: <rule> — <reason>, or production deployment approval>

GOAL
<1–3 sentences describing the concrete outcome.>

MUST (acceptance criteria — mark BLOCKED if unsafe or impossible)
- <verifiable requirement 1>
- <verifiable requirement 2>

FLEXIBLE (agent decides with evidence)
- <implementation details open to engineering judgment>

FORBIDDEN
- <paths, behaviors, or boundaries that must not be touched>

VERIFIED FACTS / HYPOTHESES (optional)
- FACT: <path::symbol verified at <sha>>
- HYPOTHESIS: <assumption to verify before editing>

VERIFICATION EXPECTATIONS
- Local tests and type/governance checks to run
- CI watcher: `python3 .github/scripts/ci_watch.py --sha <final-sha>`
- Independent review / deployment / runtime acceptance expectations
```

## Guidance for Effective Prompts
- **Verify base SHA and live files** before citing paths, symbols, or CI status.
- **State symptoms and outcomes**, not unverified line-by-line prescriptions; let the implementing agent trace actual callers and upstream source first.
- **Keep scope explicit** (`MUST`, `FLEXIBLE`, `FORBIDDEN`, `OWNER APPROVAL`), without artificial caps on requirement or commit count.
- **Never skip provenance**: update `PORT_MANIFEST.json` when modifying tracked `eve/**.java` files, and keep `backend/migrations/**` append-only.
- **Separate statuses** in reports: `IMPLEMENTED`, `TESTED`, `CI_VERIFIED`, `INDEPENDENTLY_REVIEWED`, `MERGED`, `DEPLOYED`, `RUNTIME_ACCEPTED`.
