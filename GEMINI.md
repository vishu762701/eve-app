Read AGENTS.md first — it is the only rulebook.

# Prompt-Writing Contract (for owner/planner prompts)
Every mission prompt should specify:
1. **Goal**: Single clear user-facing or engineering objective.
2. **Facts vs Hypotheses**: Label file paths, symbols, and counts verified in the repo separately from hypotheses the agent must grep/check before acting.
3. **Acceptance criteria**: Concrete commands, CI gates (`build.yml`, `verify_telegram_port.py`, `backend test`), or file limits required to pass.
4. **Hard constraints (max 5)**: Strict boundaries (e.g., files/folders off-limits, stack rules, zero behavior change).
5. **Freedom clause**: Instruct the agent that repo truth overrides prompt assumptions and to flag unclear/risky items before editing.
6. **One phase per prompt**: Keep scope to max 5-6 related changes; split multi-phase work into sequential prompts.
7. **Report format**: Per-item `DONE`/`PARTIAL`/`NOT DONE` with proof, `UNVERIFIED`, `Deviations`, and `Observations` (max 5 out-of-scope `file:line` findings, not fixed).
8. **Prompt end & delivery mode**: End every prompt with the exact final line `END OF PROMPT` and state the delivery mode (one batch push + one CI run for low-risk independent sub-steps, or step-wise pushes when risky/ordered).
