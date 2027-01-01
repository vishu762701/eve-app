"""Implementation of EVE Phase 1 Gates 1–4 and baseline ratchet comparison."""

import hashlib
import io
import json
import os
import re
import subprocess
import tarfile
import tempfile
import tokenize
from pathlib import Path

from .common import (
    D1_MAX_BINDS,
    FILE_MAX_BYTES,
    FILE_MAX_LINES,
    FREE_TIER_CEILINGS,
    HEX40_RE,
    METHOD_MAX_LINES,
    PHASE1_BASELINE_REL,
    build_counter_map,
    compare_counter_map,
    is_non_negative_int,
    list_eve_java_sources,
    list_kotlin_app_sources,
    run_git,
)

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
JAVA_GATE_PATH = SCRIPTS_DIR / "EveJavaGate.java"

MANDATORY_ANGLES = (
    ("auth_boundary", re.compile(r"auth\s*/\s*boundary", re.I)),
    ("cross_account_data_leak", re.compile(r"cross[\s-]*account\s*/\s*data\s*leak", re.I)),
    ("crash_anr", re.compile(r"crash\s*/\s*anr", re.I)),
    ("zero_rupee_load", re.compile(r"(?:₹\s*0|rs\.?\s*0|inr\s*0|zero[\s-]*rupee)\s*free[\s-]*tier\s*load", re.I)),
    ("telegram_native_reuse", re.compile(r"telegram[\s-]*native\s*reuse", re.I)),
)

PLACEHOLDER_VALUES = {
    "", "tbd", "todo", "fixme", "pending", "later", "none", "ok", "pass", "passed",
    "yes", "done", "checked", "good", "safe", "n/a", "na", "-", "...", "?",
}

WEAKENED_PATTERNS = (
    (re.compile(r"\btest\.skip\s*\("), "test.skip("),
    (re.compile(r"\bt\.skip\s*\("), "t.skip("),
    (re.compile(r"\bit\.skip\s*\("), "it.skip("),
    (re.compile(r"\bdescribe\.skip\s*\("), "describe.skip("),
    (re.compile(r"\btest\.only\s*\("), "test.only("),
    (re.compile(r"\bit\.only\s*\("), "it.only("),
    (re.compile(r"\bdescribe\.only\s*\("), "describe.only("),
    (re.compile(r"\btest\.todo\s*\("), "test.todo("),
    (re.compile(r"\bit\.todo\s*\("), "it.todo("),
    (re.compile(r"\bt\.todo\s*\("), "t.todo("),
    (re.compile(r"\{[^}\n]*\b(?:skip|only|todo)[ \t]*:(?![ \t]*false\b)"), "{ skip/only/todo }"),
    (re.compile(r"\bxit\s*\("), "xit("),
    (re.compile(r"\bxdescribe\s*\("), "xdescribe("),
    (re.compile(r"@Ignore\b"), "@Ignore"),
    (re.compile(r"@Disabled\b"), "@Disabled"),
    (re.compile(r"@unittest\.skip(?:If|Unless)?\b"), "@unittest.skip"),
    (re.compile(r"@unittest\.expectedFailure\b"), "@unittest.expectedFailure"),
    (re.compile(r"\bself\.skipTest\s*\("), "self.skipTest("),
    (re.compile(r"@pytest\.mark\.skip(?:if)?\b"), "@pytest.mark.skip"),
    (re.compile(r"\bpytest\.skip\s*\("), "pytest.skip("),
    (re.compile(r"continue-on-error\s*:\s*true", re.I), "continue-on-error: true"),
    (re.compile(r"\bassumeTrue\s*\(\s*false\s*\)"), "assumeTrue(false)"),
)

EXACT_WEAKENED_FIXTURE_FILES = frozenset({
    ".github/scripts/test_phase1.py",
    ".github/scripts/phase1/gates.py",
})


def _strip_python_literals_and_comments(source_text):
    """Blank out STRING, COMMENT, and FSTRING_MIDDLE tokens while preserving line numbers and code spacing."""
    try:
        tokens = list(tokenize.generate_tokens(io.StringIO(source_text).readline))
    except (tokenize.TokenError, IndentationError):
        return None
    skip_types = {tokenize.STRING, tokenize.COMMENT}
    fstr_mid = getattr(tokenize, "FSTRING_MIDDLE", None)
    if fstr_mid is not None:
        skip_types.add(fstr_mid)
    lines = [list(line) for line in source_text.splitlines(keepends=True)]
    for tok in tokens:
        if tok.type not in skip_types:
            continue
        (srow, scol), (erow, ecol) = tok.start, tok.end
        for row in range(srow, erow + 1):
            idx = row - 1
            if idx < 0 or idx >= len(lines):
                continue
            chars = lines[idx]
            c_start = scol if row == srow else 0
            c_end = ecol if row == erow else len(chars)
            for ci in range(c_start, min(c_end, len(chars))):
                if chars[ci] not in ("\r", "\n"):
                    chars[ci] = " "
    return ["".join(chars).rstrip("\r\n") for chars in lines]


def _run_java_gate(repo_root, java_files):
    if not java_files:
        return None, "Empty EVE Java source list (empty scan refused)."
    try:
        proc = subprocess.run(
            ["java", str(JAVA_GATE_PATH), str(repo_root), *java_files],
            capture_output=True,
            text=True,
            timeout=120,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        return None, f"Failed to execute EveJavaGate.java: {exc}"
    if proc.returncode != 0:
        return None, f"EveJavaGate.java failed (exit {proc.returncode}): {proc.stderr.strip()[:1200]}"
    try:
        return json.loads(proc.stdout), None
    except json.JSONDecodeError as exc:
        return None, f"EveJavaGate.java returned invalid JSON: {exc}"


def _run_ts_source_gate(repo_root):
    script = Path(repo_root) / "backend" / "test" / "support" / "phase1SourceGates.mjs"
    if not script.is_file():
        script = Path(__file__).resolve().parents[3] / "backend" / "test" / "support" / "phase1SourceGates.mjs"
    if not script.is_file():
        return None, f"Missing TypeScript source gate script: {script}"
    try:
        proc = subprocess.run(
            ["node", str(script), "scan", str(repo_root)],
            capture_output=True,
            text=True,
            timeout=120,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        return None, f"Failed to execute phase1SourceGates.mjs: {exc}"
    if proc.returncode != 0:
        return None, f"phase1SourceGates.mjs failed (exit {proc.returncode}): {proc.stderr.strip()[:1200]}"
    try:
        return json.loads(proc.stdout), None
    except json.JSONDecodeError as exc:
        return None, f"phase1SourceGates.mjs returned invalid JSON: {exc}"


def _run_d1_gate(repo_root, mode="report"):
    script = Path(repo_root) / "backend" / "test" / "support" / "phase1D1Gate.mjs"
    if not script.is_file():
        script = Path(__file__).resolve().parents[3] / "backend" / "test" / "support" / "phase1D1Gate.mjs"
    if not script.is_file():
        return None, f"Missing D1 gate script: {script}"
    run_cwd = str(script.resolve().parents[2])
    try:
        proc = subprocess.run(
            ["node", "--import", "tsx", str(script), mode, str(repo_root)],
            cwd=run_cwd,
            capture_output=True,
            text=True,
            timeout=120,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        return None, f"Failed to execute phase1D1Gate.mjs: {exc}"
    if proc.returncode != 0:
        return None, f"phase1D1Gate.mjs failed (exit {proc.returncode}): {proc.stderr.strip()[:1200]}"
    try:
        return json.loads(proc.stdout), None
    except json.JSONDecodeError as exc:
        return None, f"phase1D1Gate.mjs returned invalid JSON: {exc}"


def _extract_changed_line_ranges(diff_text):
    """Map repo-relative path -> set of added/modified line numbers in the new file."""
    ranges = {}
    cur_file = None
    hunk_re = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
    for line in diff_text.splitlines():
        if line.startswith("+++ b/"):
            cur_file = line[6:].strip()
            ranges.setdefault(cur_file, set())
        elif line.startswith("@@ ") and cur_file:
            m = hunk_re.match(line)
            if m:
                start = int(m.group(1))
                count = int(m.group(2)) if m.group(2) is not None else 1
                if count > 0:
                    ranges[cur_file].update(range(start, start + count))
    return ranges


def _collect_integration_java_files(repo_root, changed_paths, eve_files_set):
    """Find changed Java files outside ui/eve that contain EVE integration symbols."""
    integration = []
    for rel in sorted(changed_paths):
        if rel in eve_files_set or not rel.endswith(".java"):
            continue
        if not (rel.startswith("android/TMessagesProj/src/main/") or rel.startswith("android/TMessagesProj_App/src/main/")):
            continue
        full = os.path.join(repo_root, rel)
        if not os.path.isfile(full):
            continue
        try:
            text = Path(full).read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        if "org.telegram.ui.eve" in text or re.search(r"\bEve[A-Z]\w*", text):
            integration.append(rel)
    return integration


def collect_measurements(repo_root, changed_paths=None, diff_text="", d1_mode="report"):
    """Run structural analyzers once and return unified measurements + any fatal errors."""
    errors = []
    changed_paths = changed_paths or set()
    try:
        eve_java = list_eve_java_sources(repo_root)
    except FileNotFoundError as exc:
        return None, [str(exc)]
    if not eve_java:
        return None, ["Empty EVE Java inventory — refusing empty scan."]

    eve_set = set(eve_java)
    integration_java = _collect_integration_java_files(repo_root, changed_paths, eve_set)
    kotlin_hits = list_kotlin_app_sources(repo_root)

    java_data, err = _run_java_gate(repo_root, eve_java + integration_java)
    if err:
        return None, [err]

    ts_data, err = _run_ts_source_gate(repo_root)
    if err:
        return None, [err]
    if not ts_data.get("files"):
        return None, ["Empty backend TypeScript inventory — refusing empty scan."]

    d1_data, err = _run_d1_gate(repo_root, mode=d1_mode)
    if err:
        return None, [err]

    # Separate EVE-owned Java files from integration files outside ui/eve
    changed_lines = _extract_changed_line_ranges(diff_text)
    integration_set = set(integration_java)

    eve_java_files = [f for f in java_data["files"] if f["path"] not in integration_set]
    thread_findings = []
    for f in java_data["thread_findings"]:
        if f["file"] in integration_set:
            # New/untracked integration files have no diff hunks in `git diff -U0`; inspect whole file.
            if f["file"] in changed_lines:
                c_lines = changed_lines[f["file"]]
                entry_call_line = f.get("entry_call_line", f["line"])
                if f["line"] not in c_lines and entry_call_line not in c_lines:
                    continue
        thread_findings.append(f)

    primitive_findings = []
    for f in java_data["primitive_findings"]:
        if f["file"] in integration_set:
            if f["file"] in changed_lines and f["line"] not in changed_lines[f["file"]]:
                continue
        primitive_findings.append(f)

    # Gate 1 counters
    thread_key = lambda f: f"{f['file']}|{f['entry']}|{f['owner']}|{f['op']}|{f['kind']}"
    prim_key = lambda f: f"{f['file']}|{f['symbol']}|{f['rule']}|{f['detail']}"
    gate1 = {
        "kotlin_app_files": kotlin_hits,
        "thread_findings": build_counter_map(thread_findings, thread_key),
        "primitive_findings": build_counter_map(primitive_findings, prim_key),
        "limitations": java_data.get("limitations", []),
        "eve_java_count": len(eve_java_files),
        "integration_files_scanned": integration_java,
        "thread_samples": thread_findings,
        "primitive_samples": primitive_findings,
    }

    # Gate 2 oversized files & callables (never collapse duplicate callable keys with max())
    oversized_files = {}
    oversized_methods = {}
    all_size_files = eve_java_files + ts_data["files"]
    for f in all_size_files:
        rel = f["path"]
        b = f["utf8_bytes"]
        l = f["physical_lines"]
        if b > FILE_MAX_BYTES or l > FILE_MAX_LINES:
            oversized_files[rel] = {"utf8_bytes": b, "physical_lines": l}
        for c in f["callables"]:
            if c["lines"] > METHOD_MAX_LINES:
                base_mk = f"{rel}|{c['symbol']}|{c['kind']}"
                mk = base_mk
                if mk in oversized_methods:
                    dup_idx = 2
                    while f"{base_mk}#dup{dup_idx}" in oversized_methods:
                        dup_idx += 1
                    mk = f"{base_mk}#dup{dup_idx}"
                oversized_methods[mk] = c["lines"]

    gate2 = {
        "java_file_count": len(eve_java_files),
        "ts_file_count": len(ts_data["files"]),
        "oversized_files": dict(sorted(oversized_files.items())),
        "oversized_methods": dict(sorted(oversized_methods.items())),
        "ceilings": {
            "file_max_bytes": FILE_MAX_BYTES,
            "file_max_lines": FILE_MAX_LINES,
            "method_max_lines": METHOD_MAX_LINES,
        },
    }

    # Gate 4 SQL, bind, and write-budget
    sql_val = d1_data["sql_validation"]
    bind_analysis = d1_data.get("bind_analysis", {})
    static_fail_key = lambda f: f"{f['file']}|{f['symbol']}|{f['category']}|{f['error']}"
    dyn_key = lambda d: f"{d['file']}|{d['symbol']}|{d['expr_hash']}"
    spread_key = lambda s: f"{s['file']}|{s['symbol']}|fixed={s['fixed_bind_args']}|spread={s['spread_bind_args']}"
    gate4 = {
        "schema": d1_data["schema"],
        "sql_summary": sql_val["summary"],
        "static_failures": build_counter_map(sql_val["static_failures"], static_fail_key),
        "dynamic_sites": build_counter_map(sql_val["dynamic_sites"], dyn_key),
        "static_over_limit": bind_analysis.get("static_over_limit", []),
        "fixed_over_limit": bind_analysis.get("fixed_over_limit", []),
        "spread_over_limit": bind_analysis.get("spread_over_limit", []),
        "placeholder_errors": bind_analysis.get("placeholder_errors", []),
        "unresolved_bind_sites": bind_analysis.get("unresolved_bind_sites", []),
        "spread_bind_sites": build_counter_map(bind_analysis.get("spread_bind_sites", []), spread_key),
        "bind_overflow_families": d1_data.get("bind_overflow_families", []),
        "free_tier_ceilings": d1_data.get("free_tier_ceilings", FREE_TIER_CEILINGS),
        "write_budget": d1_data.get("write_budget", {"scenarios": [], "scale_readiness": "UNKNOWN"}),
    }

    return {"gate1": gate1, "gate2": gate2, "gate4": gate4}, errors


def collect_measurements_for_git_ref(repo_root, sha):
    """Export minimal source subtrees at `sha` into an isolated temp directory and measure independently."""
    if not sha or not HEX40_RE.fullmatch(sha):
        return None, [f"Invalid git ref SHA for independent base measurement: '{sha}'"]
    # Determine which required subtrees exist at `sha`
    candidates = (
        "android/TMessagesProj/src",
        "android/TMessagesProj_App/src",
        "backend/src",
        "backend/migrations",
        "backend/package.json",
    )
    present = []
    for rel in candidates:
        chk = run_git(repo_root, ["cat-file", "-e", f"{sha}:{rel}"])
        if chk.returncode == 0:
            present.append(rel)
    if not present:
        return None, [f"No measurable source trees found at commit '{sha}'"]

    with tempfile.TemporaryDirectory(prefix="eve_base_meas_") as tmp_dir:
        tmp_path = Path(tmp_dir)
        archive_proc = subprocess.run(
            ["git", "-C", str(repo_root), "archive", "--format=tar", sha, *present],
            capture_output=True,
        )
        if archive_proc.returncode != 0:
            err_txt = archive_proc.stderr.decode("utf-8", errors="replace").strip()
            return None, [f"git archive failed for '{sha}': {err_txt[:400]}"]
        with tarfile.open(fileobj=io.BytesIO(archive_proc.stdout), mode="r:") as tf:
            tf.extractall(tmp_path)
        src_nm = Path(repo_root) / "backend" / "node_modules"
        dst_nm = tmp_path / "backend" / "node_modules"
        if src_nm.is_dir() and (tmp_path / "backend").is_dir() and not dst_nm.exists():
            os.symlink(src_nm, dst_nm)
        return collect_measurements(str(tmp_path))


def build_baseline_snapshot(measurements, base_sha):
    """Build deterministic .github/phase1_baseline.json exclusively from audited measurements."""
    g1, g2, g4 = measurements["gate1"], measurements["gate2"], measurements["gate4"]
    write_budgets = {}
    for s in g4["write_budget"].get("scenarios", []):
        write_budgets[s["scenario"]] = {
            "question_count": s["question_count"],
            "base_row_changes": s["base_row_changes"],
            "projected_writes_1000_submits": s["projected_writes_1000_submits"],
            "free_tier_daily_writes_ceiling": s["free_tier_daily_writes_ceiling"],
            "secondary_index_writes": s["secondary_index_writes"],
            "scale_readiness": s["scale_readiness"],
        }
    return {
        "schema_version": 1,
        "bootstrapped_from_sha": base_sha,
        "gate1_native_thread": {
            "kotlin_app_files": g1["kotlin_app_files"],
            "thread_findings": g1["thread_findings"],
            "primitive_findings": g1["primitive_findings"],
            "limitations": g1["limitations"],
        },
        "gate2_size_ratchet": {
            "ceilings": g2["ceilings"],
            "inventory": {
                "eve_java_files": g2["java_file_count"],
                "backend_ts_files": g2["ts_file_count"],
                "oversized_files_count": len(g2["oversized_files"]),
                "oversized_methods_count": len(g2["oversized_methods"]),
            },
            "oversized_files": g2["oversized_files"],
            "oversized_methods": g2["oversized_methods"],
        },
        "gate4_sql_budget": {
            "d1_max_binds": D1_MAX_BINDS,
            "free_tier_ceilings": g4["free_tier_ceilings"],
            "migration_hashes": g4["schema"]["migration_hashes"],
            "schema_summary": {
                "migration_count": g4["schema"]["migration_count"],
                "first_migration": g4["schema"]["first_migration"],
                "last_migration": g4["schema"]["last_migration"],
                "tables_count": g4["schema"]["tables_count"],
                "indexes_count": g4["schema"]["indexes_count"],
                "triggers_count": g4["schema"]["triggers_count"],
            },
            "sql_summary": g4["sql_summary"],
            "static_failures": g4["static_failures"],
            "dynamic_sites": g4["dynamic_sites"],
            "spread_bind_sites": g4["spread_bind_sites"],
            "unresolved_spread_sites": build_counter_map(
                [u for u in g4.get("unresolved_bind_sites", []) if u.get("family") == "unfrozen_spread_site"],
                _unresolved_site_key,
            ),
            "bind_overflow_families": g4["bind_overflow_families"],
            "write_budgets": write_budgets,
            "scale_readiness": g4["write_budget"].get("scale_readiness", "UNKNOWN"),
        },
    }


def evaluate_gate1(measurements, baseline):
    errors = []
    g1 = measurements["gate1"]
    b1 = baseline.get("gate1_native_thread")
    if not isinstance(b1, dict):
        return ["Gate 1: missing or invalid 'gate1_native_thread' baseline section"]
    # Kotlin app sources are always strictly zero tolerance!
    if g1["kotlin_app_files"]:
        for p in g1["kotlin_app_files"]:
            errors.append(
                f"Gate 1 [kotlin_app_source]: {p}:1 new Kotlin application source is forbidden (buildSrc only)"
            )
    errors.extend(compare_counter_map(b1.get("thread_findings", {}), g1["thread_findings"], "Gate 1 [ui_thread]"))
    errors.extend(compare_counter_map(b1.get("primitive_findings", {}), g1["primitive_findings"], "Gate 1 [duplicate_primitive]"))
    return errors


def evaluate_gate2(measurements, baseline, renames=None):
    errors = []
    renames = renames or {}
    g2 = measurements["gate2"]
    b2 = baseline.get("gate2_size_ratchet")
    if not isinstance(b2, dict):
        return ["Gate 2: missing or invalid 'gate2_size_ratchet' baseline section"]

    base_files = b2.get("oversized_files", {})
    base_methods = b2.get("oversized_methods", {})

    # Check rename/copy inheritance: moving/renaming/copying an oversized file CANNOT reset its ceiling!
    for new_path, old_path in renames.items():
        if old_path in base_files and new_path not in base_files:
            # Candidate renamed/copied a legacy oversized file; enforce old ceiling (or flag if still oversized under new name)
            cand_m = g2["oversized_files"].get(new_path)
            if cand_m:
                prev_m = base_files[old_path]
                errors.append(
                    f"Gate 2 [rename_violation_reset]: {new_path} (renamed/copied from {old_path}) "
                    f"remains oversized (previous={prev_m['utf8_bytes']}B/{prev_m['physical_lines']}L, "
                    f"candidate={cand_m['utf8_bytes']}B/{cand_m['physical_lines']}L)"
                )

    for rel, cand in sorted(g2["oversized_files"].items()):
        if rel not in base_files:
            errors.append(
                f"Gate 2 [new_oversized_file]: {rel}:1 exceeds ceiling "
                f"(candidate={cand['utf8_bytes']}B/{cand['physical_lines']}L, "
                f"limit={FILE_MAX_BYTES}B/{FILE_MAX_LINES}L)"
            )
            continue
        prev = base_files[rel]
        if cand["utf8_bytes"] > prev["utf8_bytes"]:
            errors.append(
                f"Gate 2 [file_bytes_growth]: {rel}:1 utf8_bytes grew "
                f"(previous={prev['utf8_bytes']}, candidate={cand['utf8_bytes']})"
            )
        if cand["physical_lines"] > prev["physical_lines"]:
            errors.append(
                f"Gate 2 [file_lines_growth]: {rel}:1 physical_lines grew "
                f"(previous={prev['physical_lines']}, candidate={cand['physical_lines']})"
            )

    # Map renamed file prefixes for methods
    renamed_method_owners = {}
    for mk, prev_len in base_methods.items():
        file_part = mk.split("|", 1)[0]
        for new_p, old_p in renames.items():
            if file_part == old_p:
                renamed_method_owners[new_p + mk[len(old_p):]] = (mk, prev_len)

    for mk, cand_len in sorted(g2["oversized_methods"].items()):
        if mk not in base_methods:
            if mk in renamed_method_owners:
                old_mk, prev_len = renamed_method_owners[mk]
                errors.append(
                    f"Gate 2 [renamed_method_reset]: {mk} (from {old_mk}) remains >{METHOD_MAX_LINES}L "
                    f"(previous={prev_len}L, candidate={cand_len}L)"
                )
            else:
                errors.append(
                    f"Gate 2 [new_oversized_method]: {mk} exceeds {METHOD_MAX_LINES}L "
                    f"(candidate={cand_len}L, limit={METHOD_MAX_LINES}L)"
                )
            continue
        prev_len = base_methods[mk]
        if cand_len > prev_len:
            errors.append(
                f"Gate 2 [method_lines_growth]: {mk} grew "
                f"(previous={prev_len}L, candidate={cand_len}L)"
            )
    return errors


BUILD_TXT_NAME_RE = re.compile(
    r"^(?:cmakelists\.txt|requirements(?:[-_.].*)?\.txt|constraints(?:[-_.].*)?\.txt|"
    r"proguard(?:[-_.].*)?\.txt|r8(?:[-_.].*)?\.txt|consumer-rules(?:[-_.].*)?\.txt|"
    r"lint(?:[-_.].*)?\.txt|keep(?:[-_.].*)?\.txt|.*\.cmake)$",
    re.I,
)


def _is_doc_only_path(rel):
    """Return True strictly for genuine documentation files; never exempt build/code inputs named .txt."""
    norm = _normalize_rel_path(rel)
    lower = norm.lower()
    base = lower.rsplit("/", 1)[-1]
    if BUILD_TXT_NAME_RE.fullmatch(base):
        return False
    # Never classify anything inside build/source/test/workflow directories as docs-only if .txt
    if lower.startswith(("android/", "backend/", ".github/")):
        return False
    if lower.startswith(".agents/"):
        return False
    if lower.endswith(".md"):
        return True
    if lower.endswith(".txt"):
        # Only root-level or docs/ text files that did not match build/config filenames
        if "/" not in lower or lower.startswith("docs/"):
            return True
        return False
    return False


def _is_pure_docs_change(changed_paths):
    if not changed_paths:
        return True
    return all(_is_doc_only_path(rel) for rel in changed_paths)


def _parse_break_it_first_angles(text):
    """Parse the five mandatory Break-It-First angles from commit message / evidence text."""
    found = {}
    lines = text.splitlines()
    for idx, raw in enumerate(lines):
        for key, pat in MANDATORY_ANGLES:
            m = pat.search(raw)
            if not m:
                continue
            # Extract content after ':' or '—' or '-' on same line, or following indented line
            after = raw[m.end():].lstrip()
            after = re.sub(r"^[:\-—–\]]+\s*", "", after).strip()
            if not after and idx + 1 < len(lines):
                nxt = lines[idx + 1].strip()
                if nxt and not any(p.search(nxt) for _, p in MANDATORY_ANGLES):
                    after = nxt
            if key not in found or len(after) > len(found[key]):
                found[key] = after
    return found


ALLOWED_SUITES = ("governance", "backend", "android")
ALLOWED_CASE_KINDS = ("unit", "integration")
MIN_SELECTED_CASES = 10
MAX_SELECTED_CASES = 15

HEX40_LINE_RE = re.compile(r"^[0-9a-f]{40}$")
BASE_SHA_LINE_RE = re.compile(r"^\s*Base-SHA\s*:\s*(\S+)\s*$", re.I | re.M)
AFFECTED_SUITES_LINE_RE = re.compile(r"^\s*Affected-Suites\s*:\s*(.+?)\s*$", re.I | re.M)
SOURCE_ENTRY_RE = re.compile(r"^\s*-\s*([a-z]+)\s*:\s*(.+?)\s*$", re.I)
CASE_ENTRY_RE = re.compile(r"^\s*-\s*\[([a-z]+)\|([a-z]+)\]\s+([A-Za-z_]+)\s+(.+?)\s*$")
SOURCE_LOC_RE = re.compile(r"^(.+?)(?::(\d+)(?:-(\d+))?)?$")
SUSPICIOUS_CASE_ID_RE = re.compile(r"(?:\.(?:skip|only)\b|#\s*(?:skip|todo|cancelled)\b|^\s*(?:SKIP|TODO|ONLY|XFAIL)\b)", re.I)


def _normalize_rel_path(rel):
    return re.sub(r"^(?:\./)+", "", str(rel).replace("\\", "/"))


def detect_affected_suites(changed_paths):
    """Derive mandatory affected suites strictly from the full diff (including untracked/deleted files)."""
    suites = set()
    for rel in changed_paths:
        norm = _normalize_rel_path(rel)
        if norm.startswith("backend/"):
            suites.add("backend")
        elif norm.startswith("android/"):
            suites.add("android")
        elif norm.startswith((".github/", ".agents/")) or norm in (
            "AGENTS.md",
            "EVE_PROJECT_STATE.md",
            "CLAUDE.md",
            "GEMINI.md",
            "PORT_MANIFEST.json",
        ):
            suites.add("governance")
    if not suites and any(not _is_doc_only_path(p) for p in changed_paths):
        suites.add("governance")
    return sorted(suites)


def _source_matches_suite(rel_path, suite):
    norm = _normalize_rel_path(rel_path)
    if suite == "backend":
        return norm.startswith("backend/")
    if suite == "android":
        return norm.startswith("android/")
    if suite == "governance":
        return norm.startswith((".github/", ".agents/")) or norm in (
            "AGENTS.md",
            "EVE_PROJECT_STATE.md",
            "CLAUDE.md",
            "GEMINI.md",
            "THREAT-MODEL.md",
            "PORT_MANIFEST.json",
        )
    return False


def _extract_section_lines(text, header_re):
    """Return lines belonging to a titled section until the next top-level header or blank separator after entries."""
    lines = text.splitlines()
    start_idx = None
    for idx, line in enumerate(lines):
        if header_re.match(line):
            start_idx = idx + 1
            break
    if start_idx is None:
        return None
    out = []
    for line in lines[start_idx:]:
        stripped = line.strip()
        if not stripped:
            if out:
                break
            continue
        if not stripped.startswith("-") and re.match(r"^[A-Za-z][A-Za-z0-9 _()\-–/]+:\s*$", stripped):
            break
        if not stripped.startswith("-") and re.match(r"^(?:Base-SHA|Affected-Suites|Sources|Break-It-First|Selected Cases)\b", stripped, re.I):
            break
        out.append(line)
    return out


_GRADLE_TASK_LINE_RE = re.compile(
    r"^> Task\s+(:[A-Za-z0-9_.:-]+)(?:\s+(UP-TO-DATE|FROM-CACHE|NO-SOURCE|SKIPPED|FAILED|EXECUTED))?\s*$"
)
_GRADLE_TEST_TASK_LEAF_RE = re.compile(
    r"(?:^test(?:$|[A-Z_-])|Tests?$|^(?:unit|android|connected[A-Za-z0-9_]*)Test(?:$|[A-Z_-]))"
)
_GRADLE_BUILD_FAILED_RE = re.compile(r"^(?:BUILD FAILED(?:\b|$)|FAILURE:\s+Build failed\b)", re.M)
_GRADLE_BUILD_SUCCESS_RE = re.compile(r"^BUILD SUCCESSFUL(?:\b|$)", re.M)
_GRADLE_TEST_SUMMARY_NON_PASS_RE = re.compile(
    r"\b\d+\s+tests?\s+completed\b[^\r\n]*\b0*[1-9]\d*\s+(?:failed|errors?|skipped|ignored)\b", re.I
)


def _parse_log_outcomes(suite, log_text):
    """Parse exact test outcomes from unittest (-v), TAP, or Gradle JVM test logs."""
    passes = {}
    non_passes = {}

    def _bump(bucket, key):
        bucket[key] = bucket.get(key, 0) + 1

    if suite == "governance":
        # python3 -m unittest -v outputs:
        #   single-line: "<test> (<module>.<Class>.<test>) ... ok|FAIL|ERROR|skipped ..."
        #   docstring:   "<test> (<module>.<Class>.<test>)\n<first docstring line> ... ok|..."
        header_pat = re.compile(r"^(test_\S+)\s+\(([^)]+)\)(?:\s+\.\.\.\s+(ok|FAIL|ERROR|skipped\b.*|expected failure\b.*|unexpected success\b.*))?\s*$")
        tail_pat = re.compile(r"\.\.\.\s+(ok|FAIL|ERROR|skipped\b.*|expected failure\b.*|unexpected success\b.*)\s*$")
        lines = log_text.splitlines()
        idx = 0
        while idx < len(lines):
            raw = lines[idx].strip()
            m = header_pat.match(raw)
            if not m:
                idx += 1
                continue
            full_id = m.group(2)
            status = m.group(3)
            if status is None:
                if idx + 1 < len(lines):
                    tm = tail_pat.search(lines[idx + 1].strip())
                    if tm:
                        status = tm.group(1)
                        idx += 1
            if status is not None:
                parts = full_id.split(".")
                keys = {full_id}
                if len(parts) >= 3:
                    keys.add(".".join(parts[-3:]))
                if status == "ok":
                    for k in keys:
                        _bump(passes, k)
                else:
                    for k in keys:
                        _bump(non_passes, k)
            idx += 1
    elif suite == "backend":
        # Node TAP reporter: top-level "ok 1 - <name>" / "not ok 1 - <name>" / optional "# SKIP" / "# TODO"
        ok_pat = re.compile(r"^ok\s+\d+\s+-\s+(.+?)\s*$")
        not_ok_pat = re.compile(r"^not ok\s+\d+\s+-\s+(.+?)\s*$")
        directive_pat = re.compile(r"^(.*?)\s+#\s+(SKIP|TODO|CANCELLED)\b.*$", re.I)
        for raw in log_text.splitlines():
            line = raw.rstrip()
            m_ok = ok_pat.match(line)
            if m_ok:
                rest = m_ok.group(1)
                dm = directive_pat.match(rest)
                if dm:
                    _bump(non_passes, dm.group(1).strip())
                else:
                    _bump(passes, rest.strip())
                continue
            m_bad = not_ok_pat.match(line)
            if m_bad:
                rest = m_bad.group(1)
                dm = directive_pat.match(rest)
                _bump(non_passes, (dm.group(1) if dm else rest).strip())
    elif suite == "android":
        pat = re.compile(
            r"^(?:[\w.]+\.)?([\w$]+\s*>\s*[^\r\n]+?)\s+(PASSED|FAILED|SKIPPED|IGNORED)\s*$"
        )
        for raw in log_text.splitlines():
            rstripped = raw.rstrip()
            if _GRADLE_TASK_LINE_RE.match(rstripped):
                continue
            m = pat.match(raw.strip())
            if not m:
                continue
            tid, status = re.sub(r"\s+", " ", m.group(1).strip()), m.group(2)
            if status == "PASSED":
                _bump(passes, tid)
            else:
                _bump(non_passes, tid)
    return passes, non_passes


def _check_log_suite_health(suite, log_text, passes, non_passes):
    """Reject empty, unparseable, or failed/skipped/cancelled suite logs."""
    errors = []
    if not log_text or not log_text.strip():
        return [f"Gate 3 [empty_suite_log]: suite '{suite}' log is empty"]
    if not passes and not non_passes:
        return [f"Gate 3 [unparseable_suite_log]: suite '{suite}' log contains zero parsed test outcomes"]
    if suite == "governance":
        if re.search(r"^FAILED\s+\((?:failures|errors)=[1-9]", log_text, re.M):
            errors.append(f"Gate 3 [suite_log_failed]: suite '{suite}' log reports test failure(s)")
        m_skip = re.search(r"\bskipped=([1-9]\d*)", log_text)
        if m_skip:
            errors.append(f"Gate 3 [suite_log_skipped]: suite '{suite}' log reports {m_skip.group(1)} skipped test(s)")
        if re.search(r"\bunexpected successes=[1-9]", log_text):
            errors.append(f"Gate 3 [suite_log_unexpected]: suite '{suite}' log reports unexpected success(es)")
    elif suite == "backend":
        for label in ("fail", "cancelled", "skipped", "todo"):
            m = re.search(rf"^#\s+{label}\s+([1-9]\d*)\s*$", log_text, re.M)
            if m:
                errors.append(f"Gate 3 [suite_log_{label}]: suite '{suite}' log reports {m.group(1)} {label} test(s)")
    elif suite == "android":
        saw_gradle_task = False
        saw_non_pass_line = False
        for raw in log_text.splitlines():
            line = raw.rstrip()
            tm = _GRADLE_TASK_LINE_RE.match(line)
            if tm:
                saw_gradle_task = True
                task_path, task_status = tm.group(1), tm.group(2)
                if task_status == "FAILED":
                    errors.append(f"Gate 3 [suite_log_task_failed]: suite '{suite}' Gradle task '{task_path}' failed")
                elif task_status in ("SKIPPED", "NO-SOURCE"):
                    task_leaf = task_path.rsplit(":", 1)[-1]
                    if _GRADLE_TEST_TASK_LEAF_RE.search(task_leaf):
                        errors.append(
                            f"Gate 3 [suite_log_test_task_skipped]: suite '{suite}' Gradle test task '{task_path}' was {task_status}"
                        )
                continue
            if re.search(r"\s+(FAILED|SKIPPED|IGNORED)\s*$", line):
                saw_non_pass_line = True
        if saw_non_pass_line or non_passes:
            errors.append(f"Gate 3 [suite_log_non_pass]: suite '{suite}' log reports failed/skipped/ignored test(s)")
        if _GRADLE_BUILD_FAILED_RE.search(log_text):
            errors.append(f"Gate 3 [suite_log_build_failed]: suite '{suite}' Gradle build failed")
        if _GRADLE_TEST_SUMMARY_NON_PASS_RE.search(log_text):
            errors.append(f"Gate 3 [suite_log_summary_non_pass]: suite '{suite}' test summary reports failed/skipped/ignored test(s)")
        if saw_gradle_task and not _GRADLE_BUILD_SUCCESS_RE.search(log_text):
            errors.append(f"Gate 3 [suite_log_incomplete_build]: suite '{suite}' Gradle log missing 'BUILD SUCCESSFUL'")
    return errors


def verify_suite_log_against_evidence(suite, evidence_text, log_text):
    """Cross-check Selected Cases for one suite against its actual CI log (exact 1 clean PASS each)."""
    if suite not in ALLOWED_SUITES:
        return [f"Gate 3 [invalid_suite]: unknown suite '{suite}'"]
    if not evidence_text or not evidence_text.strip():
        return [f"Gate 3 [missing_evidence]: commit/evidence text is empty for suite '{suite}' log verification"]
    if not log_text or not log_text.strip():
        return [f"Gate 3 [empty_suite_log]: suite '{suite}' log is empty"]
    case_lines = _extract_section_lines(evidence_text, re.compile(r"^\s*Selected\s+Cases\b.*:\s*$", re.I))
    decl_match = AFFECTED_SUITES_LINE_RE.search(evidence_text)
    declared_suites = (
        {s.strip().lower() for s in decl_match.group(1).split(",") if s.strip()}
        if decl_match else set()
    )
    if case_lines is None:
        if suite in declared_suites:
            return [f"Gate 3 [missing_selected_cases]: Affected-Suites includes '{suite}' but Selected Cases section is missing"]
        return [f"Gate 3 [missing_selected_cases]: Selected Cases section is missing for suite '{suite}'"]
    claimed = []
    seen = set()
    errors = []
    for raw_line in case_lines:
        cm = CASE_ENTRY_RE.match(raw_line)
        if not cm:
            continue
        case_suite, _kind, status, test_id = cm.group(1).lower(), cm.group(2).lower(), cm.group(3), cm.group(4).strip()
        if case_suite != suite:
            continue
        if status != "PASS":
            errors.append(f"Gate 3 [non_pass_case]: case '{test_id[:60]}' in suite '{suite}' has status '{status}'")
            continue
        norm_tid = re.sub(r"\s+", " ", test_id).strip()
        key = norm_tid.lower()
        if key in seen:
            errors.append(f"Gate 3 [duplicate_case]: duplicate selected test ID '{norm_tid[:60]}' in suite '{suite}'")
            continue
        seen.add(key)
        claimed.append(norm_tid)
    if suite in declared_suites and not claimed:
        errors.append(f"Gate 3 [insufficient_suite_coverage]: Affected-Suites includes '{suite}' but no Selected Cases were declared for '{suite}'")
    passes, non_passes = _parse_log_outcomes(suite, log_text)
    errors.extend(_check_log_suite_health(suite, log_text, passes, non_passes))
    if not claimed:
        return errors
    for norm_tid in claimed:
        p_count = passes.get(norm_tid, 0)
        np_count = non_passes.get(norm_tid, 0)
        if np_count > 0:
            errors.append(
                f"Gate 3 [log_non_pass]: suite '{suite}' log shows {np_count} failed/skipped/todo outcome(s) for '{norm_tid}'"
            )
        elif p_count == 0:
            errors.append(
                f"Gate 3 [log_missing_pass]: suite '{suite}' log has no clean PASS for '{norm_tid}'"
            )
        elif p_count > 1:
            errors.append(
                f"Gate 3 [log_duplicate_pass]: suite '{suite}' log has {p_count} PASS entries for '{norm_tid}' (expected exactly 1)"
            )
    return errors


def evaluate_gate3_break_it_first(
    repo_root,
    changed_paths,
    diff_text,
    evidence_text,
    base_sha=None,
    test_logs=None,
    require_logs_for_suites=None,
):
    """Single lightweight Break-It-First & combined evidence gate.

    Honest boundary: tooling checks structural format, base SHA, affected suite
    coverage, source existence, 10-15 distinct exact PASS cases, weakened diff
    patterns, and exact log PASS counts when logs are provided; it cannot prove
    test relevance, human reasoning, or pre-change chronology.
    """
    errors = []
    if _is_pure_docs_change(changed_paths):
        return []

    if not evidence_text or not evidence_text.strip():
        return ["Gate 3 [break_it_first]: missing structured Break-It-First evidence for executable change"]

    required_suites = detect_affected_suites(changed_paths)
    # 1. Base-SHA check (reject missing, malformed, or stale base SHA)
    base_match = BASE_SHA_LINE_RE.search(evidence_text)
    if not base_match:
        errors.append("Gate 3 [missing_base_sha]: evidence must include 'Base-SHA: <40-hex-commit>'")
    else:
        claimed_base = base_match.group(1).strip()
        if not HEX40_LINE_RE.fullmatch(claimed_base):
            errors.append(f"Gate 3 [malformed_base_sha]: invalid Base-SHA '{claimed_base}' (expected 40 lowercase hex)")
        elif base_sha and claimed_base != base_sha:
            errors.append(
                f"Gate 3 [stale_base_sha]: evidence Base-SHA '{claimed_base}' does not match comparison base '{base_sha}'"
            )

    # 2. Affected-Suites declaration must cover every suite touched by the full diff
    decl_match = AFFECTED_SUITES_LINE_RE.search(evidence_text)
    if not decl_match:
        errors.append("Gate 3 [missing_affected_suites]: evidence must include 'Affected-Suites: <comma-separated suites>'")
        declared_suites = set()
    else:
        declared_suites = {s.strip().lower() for s in decl_match.group(1).split(",") if s.strip()}
        for s in sorted(declared_suites):
            if s not in ALLOWED_SUITES:
                errors.append(f"Gate 3 [invalid_suite]: unknown suite '{s}' in Affected-Suites")
        for s in required_suites:
            if s not in declared_suites:
                errors.append(
                    f"Gate 3 [missing_affected_suite]: diff modifies '{s}' files but Affected-Suites omits '{s}'"
                )

    # 3. Existing source references per affected suite
    source_lines = _extract_section_lines(evidence_text, re.compile(r"^\s*Sources\s*:\s*$", re.I))
    sources_by_suite = {s: [] for s in ALLOWED_SUITES}
    if source_lines is None or not source_lines:
        errors.append("Gate 3 [missing_sources]: evidence must include a 'Sources:' section with existing file references per affected suite")
    else:
        root_resolved = Path(repo_root).resolve()
        for raw_line in source_lines:
            sm = SOURCE_ENTRY_RE.match(raw_line)
            if not sm:
                errors.append(f"Gate 3 [malformed_source]: cannot parse source line '{raw_line.strip()[:80]}'")
                continue
            suite_name = sm.group(1).lower()
            if suite_name not in ALLOWED_SUITES:
                errors.append(f"Gate 3 [invalid_source_suite]: unknown suite '{suite_name}' in Sources")
                continue
            refs = [r.strip() for r in sm.group(2).split(",") if r.strip()]
            if not refs:
                errors.append(f"Gate 3 [empty_source]: suite '{suite_name}' has empty Sources entry")
                continue
            for ref in refs:
                lm = SOURCE_LOC_RE.match(ref)
                if not lm:
                    errors.append(f"Gate 3 [malformed_source]: malformed source ref '{ref}'")
                    continue
                rel_p = lm.group(1).strip().strip("`")
                line_start = int(lm.group(2)) if lm.group(2) else None
                line_end = int(lm.group(3)) if lm.group(3) else None
                if not rel_p or rel_p.startswith("/") or ".." in Path(rel_p).parts:
                    errors.append(f"Gate 3 [malformed_source]: unsafe or invalid source path '{ref}'")
                    continue
                if not _source_matches_suite(rel_p, suite_name):
                    errors.append(f"Gate 3 [wrong_suite_source]: source '{rel_p}' does not belong to suite '{suite_name}'")
                    continue
                full_p = (root_resolved / rel_p).resolve()
                try:
                    full_p.relative_to(root_resolved)
                except ValueError:
                    errors.append(f"Gate 3 [malformed_source]: source path escapes repo root '{ref}'")
                    continue
                if not full_p.is_file():
                    errors.append(f"Gate 3 [stale_source]: referenced source file does not exist '{rel_p}'")
                    continue
                if line_start is not None:
                    total_lines = len(full_p.read_text(encoding="utf-8", errors="replace").splitlines())
                    if line_start < 1 or line_start > max(1, total_lines):
                        errors.append(f"Gate 3 [stale_source]: line {line_start} out of range for '{rel_p}' ({total_lines} lines)")
                        continue
                    if line_end is not None and (line_end < line_start or line_end > max(1, total_lines)):
                        errors.append(f"Gate 3 [stale_source]: line range {line_start}-{line_end} invalid for '{rel_p}' ({total_lines} lines)")
                        continue
                sources_by_suite[suite_name].append(ref)

        for s in sorted(set(required_suites) | (declared_suites & set(ALLOWED_SUITES))):
            if not sources_by_suite.get(s):
                errors.append(f"Gate 3 [missing_suite_source]: missing valid Sources reference for affected suite '{s}'")

    # 4. Five mandatory Break-It-First observations
    angles = _parse_break_it_first_angles(evidence_text)
    normalized_values = {}
    for key, _ in MANDATORY_ANGLES:
        if key not in angles:
            errors.append(f"Gate 3 [missing_angle]: missing mandatory Break-It-First angle '{key}'")
            continue
        val = angles[key].strip()
        low = val.lower().strip(".:;,")
        if low in PLACEHOLDER_VALUES or len(val) < 12:
            errors.append(
                f"Gate 3 [placeholder_or_empty]: angle '{key}' is empty/placeholder or too short ('{val[:40]}')"
            )
            continue
        if re.match(r"^(n/a|na)\b", low):
            reason = re.sub(r"^(n/a|na)\b[\s:;\-—–]*", "", val, flags=re.I).strip()
            if len(reason) < 12:
                errors.append(f"Gate 3 [unjustified_na]: angle '{key}' N/A requires an explicit justification")
                continue
        norm = re.sub(r"\s+", " ", low)
        if norm in normalized_values:
            errors.append(
                f"Gate 3 [copied_evidence]: angle '{key}' duplicates '{normalized_values[norm]}' verbatim"
            )
        else:
            normalized_values[norm] = key

    # 5. Selected Cases (10-15 distinct exact PASS cases total, unit + integration per affected suite)
    case_lines = _extract_section_lines(evidence_text, re.compile(r"^\s*Selected\s+Cases\b.*:\s*$", re.I))
    selected_cases = []
    seen_case_ids = set()
    suite_kinds = {s: set() for s in ALLOWED_SUITES}
    if case_lines is None or not case_lines:
        errors.append("Gate 3 [missing_selected_cases]: evidence must include 'Selected Cases (...):' with 10-15 exact PASS cases")
    else:
        for raw_line in case_lines:
            cm = CASE_ENTRY_RE.match(raw_line)
            if not cm:
                errors.append(f"Gate 3 [malformed_case]: cannot parse selected case line '{raw_line.strip()[:80]}'")
                continue
            suite_name, kind, status, test_id = cm.group(1).lower(), cm.group(2).lower(), cm.group(3), cm.group(4).strip()
            if suite_name not in ALLOWED_SUITES:
                errors.append(f"Gate 3 [invalid_case_suite]: unknown suite '{suite_name}' for case '{test_id[:60]}'")
                continue
            if declared_suites and suite_name not in declared_suites:
                errors.append(f"Gate 3 [undeclared_case_suite]: selected case suite '{suite_name}' is not listed in Affected-Suites for '{test_id[:60]}'")
                continue
            if kind not in ALLOWED_CASE_KINDS:
                errors.append(f"Gate 3 [invalid_case_kind]: invalid kind '{kind}' (expected unit|integration) for '{test_id[:60]}'")
                continue
            if status != "PASS":
                errors.append(f"Gate 3 [non_pass_case]: case '{test_id[:60]}' has status '{status}' (only clean PASS allowed)")
                continue
            if SUSPICIOUS_CASE_ID_RE.search(test_id) or len(test_id) < 5:
                errors.append(f"Gate 3 [invalid_case_id]: suspicious or too-short test ID '{test_id[:60]}'")
                continue
            norm_id = (suite_name, re.sub(r"\s+", " ", test_id).lower())
            if norm_id in seen_case_ids:
                errors.append(f"Gate 3 [duplicate_case]: duplicate selected test ID '{test_id[:60]}' in suite '{suite_name}'")
                continue
            seen_case_ids.add(norm_id)
            suite_kinds[suite_name].add(kind)
            selected_cases.append((suite_name, kind, test_id))

        total_distinct = len(selected_cases)
        if total_distinct < MIN_SELECTED_CASES or total_distinct > MAX_SELECTED_CASES:
            errors.append(
                f"Gate 3 [case_count_out_of_range]: selected {total_distinct} distinct PASS case(s); expected {MIN_SELECTED_CASES}-{MAX_SELECTED_CASES}"
            )
        for s in sorted(set(required_suites) | (declared_suites & set(ALLOWED_SUITES))):
            if "unit" not in suite_kinds[s]:
                errors.append(f"Gate 3 [insufficient_suite_coverage]: affected suite '{s}' is missing a selected unit PASS case")
            if "integration" not in suite_kinds[s]:
                errors.append(f"Gate 3 [insufficient_suite_coverage]: affected suite '{s}' is missing a selected integration PASS case")

    # 6. Exact log cross-check (mandatory for required suites; enforces 1 clean PASS per claimed ID + suite health)
    all_affected_suites = sorted(set(required_suites) | (declared_suites & set(ALLOWED_SUITES)))
    if require_logs_for_suites:
        suites_needing_logs = (
            set(all_affected_suites)
            if require_logs_for_suites is True
            else set(require_logs_for_suites)
        )
        for s in sorted(suites_needing_logs):
            if not test_logs or s not in test_logs or not str(test_logs[s] or "").strip():
                errors.append(
                    f"Gate 3 [missing_suite_log]: affected suite '{s}' requires a fresh non-empty verbose test log"
                )
    if test_logs:
        parsed_logs = {}
        for s, log_text in test_logs.items():
            if s in ALLOWED_SUITES and log_text is not None:
                p_map, np_map = _parse_log_outcomes(s, log_text)
                parsed_logs[s] = (p_map, np_map)
                errors.extend(_check_log_suite_health(s, log_text, p_map, np_map))
        for suite_name, _kind, test_id in selected_cases:
            if suite_name not in parsed_logs:
                continue
            passes, non_passes = parsed_logs[suite_name]
            norm_tid = re.sub(r"\s+", " ", test_id).strip()
            p_count = passes.get(norm_tid, 0)
            np_count = non_passes.get(norm_tid, 0)
            if np_count > 0:
                errors.append(
                    f"Gate 3 [log_non_pass]: suite '{suite_name}' log shows {np_count} failed/skipped/todo outcome(s) for '{norm_tid}'"
                )
            elif p_count == 0:
                errors.append(
                    f"Gate 3 [log_missing_pass]: suite '{suite_name}' log has no clean PASS for '{norm_tid}'"
                )
            elif p_count > 1:
                errors.append(
                    f"Gate 3 [log_duplicate_pass]: suite '{suite_name}' log has {p_count} PASS entries for '{norm_tid}' (expected exactly 1)"
                )

    # 7. Check added lines in diff for newly introduced skips or CI bypasses
    added_lines = []
    seen_diff_files = set()
    fixture_added_by_file = {}
    cur_file = None
    for line in diff_text.splitlines():
        if line.startswith("+++ b/"):
            cur_file = line[6:].strip()
            seen_diff_files.add(cur_file)
        elif line.startswith("+") and not line.startswith("+++"):
            target = cur_file or "<unknown>"
            if target in EXACT_WEAKENED_FIXTURE_FILES:
                # For Python verifier/fixture files, strip STRING and COMMENT tokens
                # so real decorators/skipTest calls are caught while fixture literals pass.
                fixture_added_by_file.setdefault(target, []).append(line[1:])
                continue
            added_lines.append((target, line[1:]))

    diff_ranges = _extract_changed_line_ranges(diff_text)
    for rel, raw_added in sorted(fixture_added_by_file.items()):
        full = Path(repo_root) / rel
        stripped_lines = None
        if full.is_file() and rel in diff_ranges:
            try:
                stripped_lines = _strip_python_literals_and_comments(
                    full.read_text(encoding="utf-8", errors="ignore")
                )
            except OSError:
                stripped_lines = None
        if stripped_lines is not None and rel in diff_ranges:
            for ln in sorted(diff_ranges[rel]):
                if 1 <= ln <= len(stripped_lines):
                    added_lines.append((rel, stripped_lines[ln - 1]))
        else:
            synth = _strip_python_literals_and_comments("\n".join(raw_added) + "\n")
            for text_line in (synth if synth is not None else raw_added):
                added_lines.append((rel, text_line))

    # Also scan newly added untracked files that are absent from `git diff -U0`.
    for rel in sorted(changed_paths):
        if rel in seen_diff_files:
            continue
        if not rel.endswith((".js", ".mjs", ".cjs", ".ts", ".java", ".py", ".yml", ".yaml")):
            continue
        full = Path(repo_root) / rel
        if full.is_file():
            try:
                raw_text = full.read_text(encoding="utf-8", errors="ignore")
                if rel in EXACT_WEAKENED_FIXTURE_FILES:
                    synth = _strip_python_literals_and_comments(raw_text)
                    scan_lines = synth if synth is not None else raw_text.splitlines()
                else:
                    scan_lines = raw_text.splitlines()
                for line in scan_lines:
                    added_lines.append((rel, line))
            except OSError:
                continue

    for rel, content in added_lines:
        for pat, desc in WEAKENED_PATTERNS:
            if pat.search(content):
                errors.append(f"Gate 3 [weakened_verification]: {rel} adds forbidden '{desc}'")

    return errors


def _site_identity_key(site):
    """Stable identity key for a bind-overflow family site (prefers site_id, falls back to file:line)."""
    sid = site.get("site_id")
    if isinstance(sid, str) and sid:
        return sid
    return f"{site.get('file')}:{site.get('line')}"


def _unresolved_site_key(site):
    """Line-free, logic- and dependency-sensitive identity key for an unresolved spread bind site."""
    raw_bind = str(site.get("raw_bind_text") or "")
    bind_hash = hashlib.sha256(raw_bind.encode("utf-8")).hexdigest()[:12]
    scope = site.get("enclosing_callable") or site.get("symbol") or "<unknown>"
    logic_hash = site.get("logic_hash") or ""
    deps_hash = site.get("deps_hash") or ""
    return (
        f"{site.get('file')}|{scope}|"
        f"fixed={site.get('fixed_bind_args', 0)}|spread={site.get('spread_bind_args', 0)}|"
        f"expr={site.get('expr_hash') or ''}|bind={bind_hash}|"
        f"logic={logic_hash}|deps={deps_hash}|"
        f"reason={site.get('reason') or 'unknown'}"
    )


def _validate_counter_map_schema(obj, label):
    errors = []
    if not isinstance(obj, dict):
        return [f"Baseline schema: '{label}' must be a JSON object (got {type(obj).__name__})"]
    for k, v in obj.items():
        if not isinstance(k, str) or not k:
            errors.append(f"Baseline schema: '{label}' has invalid key {k!r}")
        elif not is_non_negative_int(v):
            errors.append(f"Baseline schema: '{label}[{k!r}]' must be a non-negative integer (got {v!r})")
    return errors


def validate_baseline_schema(baseline, label="baseline"):
    """Strictly validate nested baseline structure and numeric types with clear diagnostics (no exceptions)."""
    errors = []
    if not isinstance(baseline, dict):
        return [f"Baseline schema ({label}): root must be a JSON object (got {type(baseline).__name__})"]
    if "schema_version" in baseline:
        sv = baseline["schema_version"]
        if not is_non_negative_int(sv) or sv < 1:
            errors.append(f"Baseline schema ({label}): 'schema_version' must be a positive integer (got {sv!r})")
    if "bootstrapped_from_sha" in baseline:
        bs = baseline["bootstrapped_from_sha"]
        if not isinstance(bs, str) or not HEX40_RE.fullmatch(bs):
            errors.append(f"Baseline schema ({label}): 'bootstrapped_from_sha' must be 40 lowercase hex chars (got {bs!r})")

    for section in ("gate1_native_thread", "gate2_size_ratchet", "gate4_sql_budget"):
        if section not in baseline:
            errors.append(f"Baseline schema ({label}): missing required section '{section}'")
        elif not isinstance(baseline[section], dict):
            errors.append(f"Baseline schema ({label}): section '{section}' must be a JSON object (got {type(baseline[section]).__name__})")
    if errors:
        return errors

    # Gate 1
    b1 = baseline["gate1_native_thread"]
    kf = b1.get("kotlin_app_files")
    if not isinstance(kf, list) or not all(isinstance(x, str) for x in kf):
        errors.append(f"Baseline schema ({label}): 'gate1_native_thread.kotlin_app_files' must be a list of strings")
    if "thread_findings" not in b1:
        errors.append(f"Baseline schema ({label}): missing 'gate1_native_thread.thread_findings'")
    else:
        errors.extend(_validate_counter_map_schema(b1["thread_findings"], f"{label}:gate1_native_thread.thread_findings"))
    if "primitive_findings" not in b1:
        errors.append(f"Baseline schema ({label}): missing 'gate1_native_thread.primitive_findings'")
    else:
        errors.extend(_validate_counter_map_schema(b1["primitive_findings"], f"{label}:gate1_native_thread.primitive_findings"))
    if "limitations" in b1:
        lim = b1["limitations"]
        if not isinstance(lim, list) or not all(isinstance(x, str) for x in lim):
            errors.append(f"Baseline schema ({label}): 'gate1_native_thread.limitations' must be a list of strings")

    # Gate 2
    b2 = baseline["gate2_size_ratchet"]
    ceilings = b2.get("ceilings")
    if not isinstance(ceilings, dict):
        errors.append(f"Baseline schema ({label}): 'gate2_size_ratchet.ceilings' must be a JSON object (got {type(ceilings).__name__})")
    else:
        for ck in ("file_max_bytes", "file_max_lines", "method_max_lines"):
            if not is_non_negative_int(ceilings.get(ck)):
                errors.append(f"Baseline schema ({label}): 'gate2_size_ratchet.ceilings.{ck}' must be a non-negative integer (got {ceilings.get(ck)!r})")
    if "inventory" in b2:
        inv = b2["inventory"]
        if not isinstance(inv, dict):
            errors.append(f"Baseline schema ({label}): 'gate2_size_ratchet.inventory' must be a JSON object")
        else:
            for ik in ("eve_java_files", "backend_ts_files", "oversized_files_count", "oversized_methods_count"):
                if not is_non_negative_int(inv.get(ik)):
                    errors.append(f"Baseline schema ({label}): 'gate2_size_ratchet.inventory.{ik}' must be a non-negative integer (got {inv.get(ik)!r})")

    of = b2.get("oversized_files")
    if not isinstance(of, dict):
        errors.append(f"Baseline schema ({label}): 'gate2_size_ratchet.oversized_files' must be a JSON object (got {type(of).__name__})")
    else:
        for rel, entry in of.items():
            if not isinstance(rel, str) or not rel:
                errors.append(f"Baseline schema ({label}): invalid file key {rel!r} in oversized_files")
                continue
            if not isinstance(entry, dict):
                errors.append(f"Baseline schema ({label}): oversized_files[{rel!r}] must be a JSON object (got {type(entry).__name__})")
                continue
            for mk in ("utf8_bytes", "physical_lines"):
                if not is_non_negative_int(entry.get(mk)):
                    errors.append(f"Baseline schema ({label}): oversized_files[{rel!r}].{mk} must be a non-negative integer (got {entry.get(mk)!r})")

    om = b2.get("oversized_methods")
    if not isinstance(om, dict):
        errors.append(f"Baseline schema ({label}): 'gate2_size_ratchet.oversized_methods' must be a JSON object (got {type(om).__name__})")
    else:
        errors.extend(_validate_counter_map_schema(om, f"{label}:gate2_size_ratchet.oversized_methods"))

    # Gate 4
    b4 = baseline["gate4_sql_budget"]
    if not is_non_negative_int(b4.get("d1_max_binds")):
        errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.d1_max_binds' must be a non-negative integer (got {b4.get('d1_max_binds')!r})")
    if "free_tier_ceilings" in b4:
        errors.extend(_validate_counter_map_schema(b4["free_tier_ceilings"], f"{label}:gate4_sql_budget.free_tier_ceilings"))
    mh = b4.get("migration_hashes")
    if not isinstance(mh, dict):
        errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.migration_hashes' must be a JSON object (got {type(mh).__name__})")
    else:
        for mk, mv in mh.items():
            if not isinstance(mk, str) or not isinstance(mv, str) or not mv:
                errors.append(f"Baseline schema ({label}): invalid migration_hashes entry {mk!r}: {mv!r}")
    if "schema_summary" in b4:
        ss = b4["schema_summary"]
        if not isinstance(ss, dict):
            errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.schema_summary' must be a JSON object")
        else:
            for sk in ("migration_count", "tables_count", "indexes_count", "triggers_count"):
                if sk in ss and not is_non_negative_int(ss[sk]):
                    errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.schema_summary.{sk}' must be a non-negative integer (got {ss[sk]!r})")
    if "sql_summary" in b4:
        sqs = b4["sql_summary"]
        if not isinstance(sqs, dict):
            errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.sql_summary' must be a JSON object")
        else:
            for sk in ("total_prepare_sites", "static_sites", "dynamic_sites"):
                if sk in sqs and not is_non_negative_int(sqs[sk]):
                    errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.sql_summary.{sk}' must be a non-negative integer (got {sqs[sk]!r})")
    if "static_failures" not in b4:
        errors.append(f"Baseline schema ({label}): missing 'gate4_sql_budget.static_failures'")
    else:
        errors.extend(_validate_counter_map_schema(b4["static_failures"], f"{label}:gate4_sql_budget.static_failures"))
    if "dynamic_sites" not in b4:
        errors.append(f"Baseline schema ({label}): missing 'gate4_sql_budget.dynamic_sites'")
    else:
        errors.extend(_validate_counter_map_schema(b4["dynamic_sites"], f"{label}:gate4_sql_budget.dynamic_sites"))
    if "spread_bind_sites" in b4:
        errors.extend(_validate_counter_map_schema(b4["spread_bind_sites"], f"{label}:gate4_sql_budget.spread_bind_sites"))
    if "unresolved_spread_sites" in b4:
        errors.extend(_validate_counter_map_schema(b4["unresolved_spread_sites"], f"{label}:gate4_sql_budget.unresolved_spread_sites"))

    if "bind_overflow_families" in b4:
        bof = b4["bind_overflow_families"]
        if not isinstance(bof, list):
            errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.bind_overflow_families' must be a list (got {type(bof).__name__})")
        else:
            for i, fam in enumerate(bof):
                if not isinstance(fam, dict):
                    errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}] must be a JSON object")
                    continue
                if not isinstance(fam.get("family"), str) or not fam.get("family"):
                    errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].family must be a non-empty string")
                sites = fam.get("sites")
                if not isinstance(sites, list):
                    errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].sites must be a list (got {type(sites).__name__})")
                    continue
                for j, s in enumerate(sites):
                    if not isinstance(s, dict):
                        errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].sites[{j}] must be a JSON object")
                        continue
                    if not isinstance(s.get("file"), str) or not s.get("file"):
                        errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].sites[{j}].file must be a non-empty string")
                    if not is_non_negative_int(s.get("line")):
                        errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].sites[{j}].line must be a non-negative integer")
                    if not is_non_negative_int(s.get("max_total_binds")):
                        errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].sites[{j}].max_total_binds must be a non-negative integer (got {s.get('max_total_binds')!r})")
                    if "enclosing_callable" in s and s["enclosing_callable"] is not None and (not isinstance(s["enclosing_callable"], str) or not s["enclosing_callable"]):
                        errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].sites[{j}].enclosing_callable must be a non-empty string")
                    for opt_k in ("fixed_binds", "max_dynamic_items", "prepare_line", "live_fixed_binds", "live_max_dynamic_items"):
                        if opt_k in s and s[opt_k] is not None and not is_non_negative_int(s[opt_k]):
                            errors.append(f"Baseline schema ({label}): bind_overflow_families[{i}].sites[{j}].{opt_k} must be a non-negative integer (got {s[opt_k]!r})")
                    if (
                        is_non_negative_int(s.get("fixed_binds"))
                        and is_non_negative_int(s.get("max_dynamic_items"))
                        and is_non_negative_int(s.get("max_total_binds"))
                        and s["fixed_binds"] + s["max_dynamic_items"] != s["max_total_binds"]
                    ):
                        errors.append(
                            f"Baseline schema ({label}): bind_overflow_families[{i}].sites[{j}] "
                            f"fixed_binds ({s['fixed_binds']}) + max_dynamic_items ({s['max_dynamic_items']}) "
                            f"!= max_total_binds ({s['max_total_binds']})"
                        )

    wb = b4.get("write_budgets")
    if not isinstance(wb, dict):
        errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.write_budgets' must be a JSON object (got {type(wb).__name__})")
    else:
        for sname, entry in wb.items():
            if not isinstance(sname, str) or not isinstance(entry, dict):
                errors.append(f"Baseline schema ({label}): write_budgets[{sname!r}] must be a JSON object")
                continue
            if not is_non_negative_int(entry.get("base_row_changes")):
                errors.append(f"Baseline schema ({label}): write_budgets[{sname!r}].base_row_changes must be a non-negative integer (got {entry.get('base_row_changes')!r})")
            for opt_k in ("question_count", "projected_writes_1000_submits", "free_tier_daily_writes_ceiling"):
                if opt_k in entry and not is_non_negative_int(entry[opt_k]):
                    errors.append(f"Baseline schema ({label}): write_budgets[{sname!r}].{opt_k} must be a non-negative integer (got {entry[opt_k]!r})")
    if "scale_readiness" in b4 and not isinstance(b4["scale_readiness"], str):
        errors.append(f"Baseline schema ({label}): 'gate4_sql_budget.scale_readiness' must be a string")
    return errors


def _compare_exact_counter_map(snap_map, meas_map, label):
    errors = []
    all_keys = sorted(set(snap_map.keys()) | set(meas_map.keys()))
    for k in all_keys:
        if k not in meas_map:
            errors.append(f"{label}: phantom allowance for removed/absent finding '{k}' (baseline={snap_map[k]}, measured=0)")
        elif k not in snap_map:
            errors.append(f"{label}: missing allowance for debt still present '{k}' (baseline=0, measured={meas_map[k]})")
        elif snap_map[k] != meas_map[k]:
            kind = "stale_reduction" if meas_map[k] < snap_map[k] else "under_reported"
            errors.append(f"{label}: {kind} for '{k}' (baseline={snap_map[k]}, measured={meas_map[k]})")
    return errors


def verify_baseline_matches_measurements(baseline, measurements, label="baseline_snapshot"):
    """Verify a baseline snapshot matches real measured debt exactly (no phantom, missing, or stale allowances)."""
    errors = validate_baseline_schema(baseline, label=label)
    if errors:
        return errors
    g1, g2, g4 = measurements["gate1"], measurements["gate2"], measurements["gate4"]
    b1, b2, b4 = baseline["gate1_native_thread"], baseline["gate2_size_ratchet"], baseline["gate4_sql_budget"]

    # Gate 1
    if b1["kotlin_app_files"] != g1["kotlin_app_files"]:
        errors.append(f"{label} [gate1.kotlin_app_files]: mismatch (baseline={b1['kotlin_app_files']}, measured={g1['kotlin_app_files']})")
    errors.extend(_compare_exact_counter_map(b1["thread_findings"], g1["thread_findings"], f"{label} [gate1.thread_findings]"))
    errors.extend(_compare_exact_counter_map(b1["primitive_findings"], g1["primitive_findings"], f"{label} [gate1.primitive_findings]"))

    # Gate 2
    if b2["ceilings"] != g2["ceilings"]:
        errors.append(f"{label} [gate2.ceilings]: mismatch (baseline={b2['ceilings']}, measured={g2['ceilings']})")
    if "inventory" in b2:
        expected_inv = {
            "eve_java_files": g2["java_file_count"],
            "backend_ts_files": g2["ts_file_count"],
            "oversized_files_count": len(g2["oversized_files"]),
            "oversized_methods_count": len(g2["oversized_methods"]),
        }
        if b2["inventory"] != expected_inv:
            errors.append(f"{label} [gate2.inventory]: mismatch (baseline={b2['inventory']}, measured={expected_inv})")
    bf, mf = b2["oversized_files"], g2["oversized_files"]
    for rel in sorted(set(bf.keys()) | set(mf.keys())):
        if rel not in mf:
            errors.append(f"{label} [gate2.oversized_files]: phantom allowance for '{rel}' (baseline={bf[rel]}, no longer oversized)")
        elif rel not in bf:
            errors.append(f"{label} [gate2.oversized_files]: missing allowance for '{rel}' (measured={mf[rel]})")
        else:
            for dim in ("utf8_bytes", "physical_lines"):
                if bf[rel][dim] != mf[rel][dim]:
                    kind = "stale_reduction" if mf[rel][dim] < bf[rel][dim] else "under_reported"
                    errors.append(f"{label} [gate2.oversized_files]: {kind} {dim} for '{rel}' (baseline={bf[rel][dim]}, measured={mf[rel][dim]})")
    errors.extend(_compare_exact_counter_map(b2["oversized_methods"], g2["oversized_methods"], f"{label} [gate2.oversized_methods]"))

    # Gate 4
    if b4["d1_max_binds"] != D1_MAX_BINDS:
        errors.append(f"{label} [gate4.d1_max_binds]: mismatch (baseline={b4['d1_max_binds']}, expected={D1_MAX_BINDS})")
    if "free_tier_ceilings" in b4 and b4["free_tier_ceilings"] != g4["free_tier_ceilings"]:
        errors.append(f"{label} [gate4.free_tier_ceilings]: mismatch (baseline={b4['free_tier_ceilings']}, measured={g4['free_tier_ceilings']})")
    if b4["migration_hashes"] != g4["schema"]["migration_hashes"]:
        b_keys, m_keys = set(b4["migration_hashes"].keys()), set(g4["schema"]["migration_hashes"].keys())
        for mk in sorted(b_keys - m_keys):
            errors.append(f"{label} [gate4.migration_hashes]: phantom migration '{mk}'")
        for mk in sorted(m_keys - b_keys):
            errors.append(f"{label} [gate4.migration_hashes]: missing migration hash '{mk}'")
        for mk in sorted(b_keys & m_keys):
            if b4["migration_hashes"][mk] != g4["schema"]["migration_hashes"][mk]:
                errors.append(f"{label} [gate4.migration_hashes]: hash mismatch for '{mk}'")
    if "schema_summary" in b4:
        expected_ss = {
            "migration_count": g4["schema"]["migration_count"],
            "first_migration": g4["schema"]["first_migration"],
            "last_migration": g4["schema"]["last_migration"],
            "tables_count": g4["schema"]["tables_count"],
            "indexes_count": g4["schema"]["indexes_count"],
            "triggers_count": g4["schema"]["triggers_count"],
        }
        if b4["schema_summary"] != expected_ss:
            errors.append(f"{label} [gate4.schema_summary]: mismatch (baseline={b4['schema_summary']}, measured={expected_ss})")
    if "sql_summary" in b4 and b4["sql_summary"] != g4["sql_summary"]:
        errors.append(f"{label} [gate4.sql_summary]: mismatch (baseline={b4['sql_summary']}, measured={g4['sql_summary']})")
    errors.extend(_compare_exact_counter_map(b4["static_failures"], g4["static_failures"], f"{label} [gate4.static_failures]"))
    errors.extend(_compare_exact_counter_map(b4["dynamic_sites"], g4["dynamic_sites"], f"{label} [gate4.dynamic_sites]"))
    if "spread_bind_sites" in b4:
        errors.extend(_compare_exact_counter_map(b4["spread_bind_sites"], g4["spread_bind_sites"], f"{label} [gate4.spread_bind_sites]"))
    for hit in g4.get("unresolved_bind_sites", []):
        if hit.get("family") != "unfrozen_spread_site":
            errors.append(
                f"{label} [gate4.unresolved_spread_sites]: non-historical unresolved site "
                f"{hit.get('family')}/{hit.get('site_id')} ({hit.get('file')}:{hit.get('line')})"
            )
    meas_unres = build_counter_map(
        [u for u in g4.get("unresolved_bind_sites", []) if u.get("family") == "unfrozen_spread_site"],
        _unresolved_site_key,
    )
    if "unresolved_spread_sites" in b4 or meas_unres:
        errors.extend(_compare_exact_counter_map(b4.get("unresolved_spread_sites", {}), meas_unres, f"{label} [gate4.unresolved_spread_sites]"))

    if "bind_overflow_families" in b4:
        def _fam_map(fams):
            out = {}
            for fam in fams:
                fname = fam["family"]
                out[fname] = {}
                for s in fam.get("sites", []):
                    out[fname][_site_identity_key(s)] = s
            return out
        b_fams = _fam_map(b4["bind_overflow_families"])
        m_fams = _fam_map(g4["bind_overflow_families"])
        for fname in sorted(set(b_fams.keys()) | set(m_fams.keys())):
            if fname not in m_fams:
                errors.append(f"{label} [gate4.bind_overflow_families]: phantom family '{fname}'")
            elif fname not in b_fams:
                errors.append(f"{label} [gate4.bind_overflow_families]: missing family '{fname}'")
            else:
                bs, ms = b_fams[fname], m_fams[fname]
                for sk in sorted(set(bs.keys()) | set(ms.keys())):
                    if sk not in ms:
                        errors.append(f"{label} [gate4.bind_overflow_families]: phantom site '{sk}' in '{fname}'")
                    elif sk not in bs:
                        errors.append(f"{label} [gate4.bind_overflow_families]: missing site '{sk}' in '{fname}'")
                    else:
                        mv = ms[sk].get("max_total_binds")
                        bv = bs[sk].get("max_total_binds")
                        if mv is None:
                            errors.append(f"{label} [gate4.bind_overflow_families]: unresolved max_total_binds for '{sk}' in '{fname}'")
                        elif bv != mv:
                            kind = "stale_reduction" if mv < bv else "under_reported"
                            errors.append(f"{label} [gate4.bind_overflow_families]: {kind} max_total_binds for '{sk}' in '{fname}' (baseline={bv}, measured={mv})")
                        for fk in ("fixed_binds", "max_dynamic_items"):
                            if fk in bs[sk] and ms[sk].get(fk) is not None and bs[sk][fk] != ms[sk][fk]:
                                kind = "stale_reduction" if ms[sk][fk] < bs[sk][fk] else "under_reported"
                                errors.append(f"{label} [gate4.bind_overflow_families]: {kind} {fk} for '{sk}' in '{fname}' (baseline={bs[sk][fk]}, measured={ms[sk][fk]})")

    m_wb = {s["scenario"]: s for s in g4["write_budget"].get("scenarios", [])}
    b_wb = b4["write_budgets"]
    for sname in sorted(set(b_wb.keys()) | set(m_wb.keys())):
        if sname not in m_wb:
            errors.append(f"{label} [gate4.write_budgets]: phantom scenario '{sname}'")
        elif sname not in b_wb:
            errors.append(f"{label} [gate4.write_budgets]: missing scenario '{sname}'")
        else:
            for fk in ("question_count", "base_row_changes", "projected_writes_1000_submits", "free_tier_daily_writes_ceiling"):
                if fk in b_wb[sname] and fk in m_wb[sname] and b_wb[sname][fk] != m_wb[sname][fk]:
                    kind = "stale_reduction" if m_wb[sname][fk] < b_wb[sname][fk] else "under_reported"
                    errors.append(f"{label} [gate4.write_budgets]: {kind} {fk} for '{sname}' (baseline={b_wb[sname][fk]}, measured={m_wb[sname][fk]})")
    return errors


def evaluate_gate4(measurements, baseline):
    errors = []
    g4 = measurements["gate4"]
    b4 = baseline.get("gate4_sql_budget")
    if not isinstance(b4, dict):
        return ["Gate 4: missing or invalid 'gate4_sql_budget' baseline section"]

    schema = g4["schema"]
    if schema["continuity_gaps"]:
        errors.append(f"Gate 4 [migration_continuity]: gaps detected {schema['continuity_gaps']}")
    if not schema["integrity_ok"]:
        errors.append("Gate 4 [schema_integrity]: PRAGMA integrity_check failed")
    if schema["fk_violations"] != 0:
        errors.append(f"Gate 4 [fk_violation]: {schema['fk_violations']} foreign-key violation(s)")

    # Historical migrations are strictly immutable (append-only)
    prev_hashes = b4.get("migration_hashes", {})
    cand_hashes = schema["migration_hashes"]
    for mig, prev_h in sorted(prev_hashes.items()):
        if mig not in cand_hashes:
            errors.append(f"Gate 4 [migration_deleted]: historical migration '{mig}' removed")
        elif cand_hashes[mig] != prev_h:
            errors.append(f"Gate 4 [migration_mutated]: historical migration '{mig}' content modified")

    # Static SQL failures (per-key ratchet)
    errors.extend(compare_counter_map(b4.get("static_failures", {}), g4["static_failures"], "Gate 4 [sql_static_failure]"))

    # Dynamic SQL shapes (no new/changed unvalidated dynamic shape silently passing)
    errors.extend(compare_counter_map(b4.get("dynamic_sites", {}), g4["dynamic_sites"], "Gate 4 [sql_dynamic_shape]"))

    # Structural D1 bind limit enforcement (static >100, fixed >100, spread >100, unsupported placeholders, unresolved bounds)
    for hit in g4.get("placeholder_errors", []):
        errors.append(
            f"Gate 4 [d1_unsupported_placeholder]: {hit['file']}:{hit['line']} ({hit['symbol']}) {hit['error']}"
        )
    for hit in g4.get("static_over_limit", []):
        errors.append(
            f"Gate 4 [d1_static_bind_limit]: {hit['file']}:{hit['line']} ({hit['symbol']}) "
            f"has {hit['placeholders']} placeholders > {D1_MAX_BINDS}"
        )
    for hit in g4.get("fixed_over_limit", []):
        errors.append(
            f"Gate 4 [d1_fixed_bind_limit]: {hit['file']}:{hit['line']} ({hit['symbol']}) "
            f"has {hit['fixed_bind_args']} fixed bind args > {D1_MAX_BINDS}"
        )
    for hit in g4.get("spread_over_limit", []):
        if hit.get("lower_bound_overflow"):
            errors.append(
                f"Gate 4 [d1_spread_bind_limit]: {hit['file']}:{hit['line']} ({hit['symbol']}) "
                f"proven lower bound fixed={hit['fixed_bind_args']} + min_dynamic={hit['live_min_dynamic_items']} = "
                f"{hit['min_total_binds']} > {D1_MAX_BINDS} even with unknown term ({hit.get('bound_evidence', '')})"
            )
        else:
            errors.append(
                f"Gate 4 [d1_spread_bind_limit]: {hit['file']}:{hit['line']} ({hit['symbol']}) "
                f"fixed={hit['fixed_bind_args']} + dynamic={hit['live_max_dynamic_items']} = "
                f"{hit['max_total_binds']} > {D1_MAX_BINDS} ({hit.get('bound_evidence', '')})"
            )
    frozen_unresolved = b4.get("unresolved_spread_sites")
    cand_unresolved_map = {}
    for hit in g4.get("unresolved_bind_sites", []):
        fixed_val = hit.get("fixed_bind_args")
        min_dyn = hit.get("live_min_dynamic_items")
        if (
            is_non_negative_int(fixed_val)
            and is_non_negative_int(min_dyn)
            and (fixed_val + min_dyn) > D1_MAX_BINDS
        ):
            errors.append(
                f"Gate 4 [d1_spread_bind_limit]: {hit['file']}:{hit['line']} ({hit.get('symbol') or hit.get('site_id')}) "
                f"proven lower bound fixed={fixed_val} + min_dynamic={min_dyn} = "
                f"{fixed_val + min_dyn} > {D1_MAX_BINDS} even with unknown term ({hit.get('reason', 'unknown')})"
            )
        if hit.get("family") != "unfrozen_spread_site" or frozen_unresolved is None:
            errors.append(
                f"Gate 4 [d1_unresolved_bind_limit]: {hit['family']}/{hit['site_id']} ({hit['file']}:{hit['line']}) "
                f"unresolved ({hit.get('reason', 'unknown')}) — refusing historical fallback"
            )
            continue
        if not isinstance(hit.get("logic_hash"), str) or not hit.get("logic_hash"):
            errors.append(
                f"Gate 4 [d1_unresolved_bind_limit]: {hit['family']}/{hit['site_id']} ({hit['file']}:{hit['line']}) "
                f"missing logic_hash — refusing historical fallback"
            )
            continue
        if not isinstance(hit.get("deps_hash"), str) or not hit.get("deps_hash"):
            errors.append(
                f"Gate 4 [d1_unresolved_bind_limit]: {hit['family']}/{hit['site_id']} ({hit['file']}:{hit['line']}) "
                f"missing deps_hash — refusing historical fallback"
            )
            continue
        uk = _unresolved_site_key(hit)
        cand_unresolved_map[uk] = cand_unresolved_map.get(uk, 0) + 1
    if frozen_unresolved is not None:
        errors.extend(
            compare_counter_map(frozen_unresolved, cand_unresolved_map, "Gate 4 [d1_unresolved_bind_limit]")
        )
    if "spread_bind_sites" in b4:
        errors.extend(
            compare_counter_map(b4.get("spread_bind_sites", {}), g4.get("spread_bind_sites", {}), "Gate 4 [d1_spread_bind_site]")
        )

    # Bind overflow families cannot worsen (matched strictly by site_id or file:line)
    prev_fam = {
        f["family"]: {_site_identity_key(s): s for s in f.get("sites", [])}
        for f in b4.get("bind_overflow_families", [])
    }
    cand_fam = {
        f["family"]: {_site_identity_key(s): s for s in f.get("sites", [])}
        for f in g4.get("bind_overflow_families", [])
    }
    for fam, sites in cand_fam.items():
        if fam not in prev_fam:
            errors.append(f"Gate 4 [new_bind_overflow_family]: '{fam}' exceeds {D1_MAX_BINDS} binds")
            continue
        for sk, s in sites.items():
            val = s.get("max_total_binds")
            if val is None or s.get("unresolved"):
                errors.append(f"Gate 4 [d1_unresolved_bind_limit]: {fam}/{sk} could not resolve live max_total_binds")
                continue
            prev_site = prev_fam[fam].get(sk)
            if prev_site is None:
                if val > D1_MAX_BINDS:
                    errors.append(f"Gate 4 [bind_overflow_growth]: {sk} ({fam}) previous={D1_MAX_BINDS}, candidate={val}")
                continue
            prev_val = prev_site["max_total_binds"]
            if val > prev_val:
                errors.append(f"Gate 4 [bind_overflow_growth]: {sk} ({fam}) previous={prev_val}, candidate={val}")
            prev_fixed = prev_site.get("fixed_binds")
            cand_fixed = s.get("live_fixed_binds") if "live_fixed_binds" in s else s.get("fixed_binds")
            if is_non_negative_int(prev_fixed):
                if not is_non_negative_int(cand_fixed):
                    if "live_fixed_binds" in s or "fixed_binds" in s:
                        errors.append(
                            f"Gate 4 [d1_unresolved_bind_limit]: {sk} ({fam}) invalid fixed_binds (candidate={cand_fixed!r})"
                        )
                elif cand_fixed > prev_fixed:
                    errors.append(
                        f"Gate 4 [bind_overflow_composition_shift]: {sk} ({fam}) fixed_binds grew "
                        f"(previous={prev_fixed}, candidate={cand_fixed})"
                    )
            prev_dyn = prev_site.get("max_dynamic_items")
            cand_dyn = s.get("live_max_dynamic_items") if "live_max_dynamic_items" in s else s.get("max_dynamic_items")
            if is_non_negative_int(prev_dyn):
                if not is_non_negative_int(cand_dyn):
                    if "live_max_dynamic_items" in s or "max_dynamic_items" in s:
                        errors.append(
                            f"Gate 4 [d1_unresolved_bind_limit]: {sk} ({fam}) invalid max_dynamic_items (candidate={cand_dyn!r})"
                        )
                elif cand_dyn > prev_dyn:
                    errors.append(
                        f"Gate 4 [bind_overflow_composition_shift]: {sk} ({fam}) max_dynamic_items grew "
                        f"(previous={prev_dyn}, candidate={cand_dyn})"
                    )

    # Write-budget scenario ceiling ratchet
    prev_budgets = b4.get("write_budgets", {})
    for s in g4["write_budget"].get("scenarios", []):
        name = s["scenario"]
        if name not in prev_budgets:
            if s["projected_writes_1000_submits"] > FREE_TIER_CEILINGS["d1_writes_per_day"]:
                errors.append(
                    f"Gate 4 [new_budget_breach]: scenario '{name}' projects "
                    f"{s['projected_writes_1000_submits']} writes/1000 > {FREE_TIER_CEILINGS['d1_writes_per_day']}"
                )
        else:
            prev_rows = prev_budgets[name]["base_row_changes"]
            if s["base_row_changes"] > prev_rows:
                errors.append(
                    f"Gate 4 [write_budget_amplification]: scenario '{name}' base_row_changes grew "
                    f"(previous={prev_rows}, candidate={s['base_row_changes']})"
                )
    # Check no scenario accounting was silently removed
    cand_names = {s["scenario"] for s in g4["write_budget"].get("scenarios", [])}
    for name in prev_budgets:
        if name not in cand_names:
            errors.append(f"Gate 4 [removed_budget_accounting]: scenario '{name}' was removed")

    return errors


def compare_baselines(prev, cand):
    """Ensure a candidate commit cannot inflate, weaken, or replace entries in phase1_baseline.json."""
    errors = []
    errors.extend(validate_baseline_schema(prev, label="previous_baseline"))
    errors.extend(validate_baseline_schema(cand, label="candidate_baseline"))
    if errors:
        return errors

    # Gate 1
    pb1, cb1 = prev["gate1_native_thread"], cand["gate1_native_thread"]
    if cb1["kotlin_app_files"]:
        errors.append("Baseline ratchet: kotlin_app_files must remain empty")
    errors.extend(compare_counter_map(pb1["thread_findings"], cb1["thread_findings"], "Baseline [gate1.thread_findings]"))
    errors.extend(compare_counter_map(pb1["primitive_findings"], cb1["primitive_findings"], "Baseline [gate1.primitive_findings]"))

    # Gate 2
    pb2, cb2 = prev["gate2_size_ratchet"], cand["gate2_size_ratchet"]
    for ck in ("file_max_bytes", "file_max_lines", "method_max_lines"):
        pv = pb2["ceilings"][ck]
        cv = cb2["ceilings"][ck]
        if cv > pv:
            errors.append(f"Baseline ratchet: raised gate2 ceiling '{ck}' (previous={pv}, candidate={cv})")
    for rel, cm in cb2["oversized_files"].items():
        if rel not in pb2["oversized_files"]:
            errors.append(f"Baseline ratchet: added new oversized file allowance '{rel}'")
            continue
        pm = pb2["oversized_files"][rel]
        if cm["utf8_bytes"] > pm["utf8_bytes"]:
            errors.append(f"Baseline ratchet: raised utf8_bytes for '{rel}' (previous={pm['utf8_bytes']}, candidate={cm['utf8_bytes']})")
        if cm["physical_lines"] > pm["physical_lines"]:
            errors.append(f"Baseline ratchet: raised physical_lines for '{rel}' (previous={pm['physical_lines']}, candidate={cm['physical_lines']})")
    for mk, cv in cb2["oversized_methods"].items():
        if mk not in pb2["oversized_methods"]:
            errors.append(f"Baseline ratchet: added new oversized method allowance '{mk}'")
        elif cv > pb2["oversized_methods"][mk]:
            errors.append(f"Baseline ratchet: raised method length for '{mk}' (previous={pb2['oversized_methods'][mk]}, candidate={cv})")

    # Gate 4
    pb4, cb4 = prev["gate4_sql_budget"], cand["gate4_sql_budget"]
    p_binds = pb4["d1_max_binds"]
    c_binds = cb4["d1_max_binds"]
    if c_binds > p_binds:
        errors.append(f"Baseline ratchet: raised d1_max_binds (previous={p_binds}, candidate={c_binds})")
    for ck, pv in pb4.get("free_tier_ceilings", {}).items():
        cv = cb4.get("free_tier_ceilings", {}).get(ck)
        if not is_non_negative_int(cv) or cv > pv:
            errors.append(f"Baseline ratchet: raised or invalid free_tier_ceilings['{ck}'] (previous={pv}, candidate={cv})")
    for mig, h in pb4["migration_hashes"].items():
        if cb4["migration_hashes"].get(mig) != h:
            errors.append(f"Baseline ratchet: modified or removed historical migration hash '{mig}'")
    errors.extend(compare_counter_map(pb4["static_failures"], cb4["static_failures"], "Baseline [gate4.static_failures]"))
    errors.extend(compare_counter_map(pb4["dynamic_sites"], cb4["dynamic_sites"], "Baseline [gate4.dynamic_sites]"))
    if "spread_bind_sites" in pb4:
        if "spread_bind_sites" not in cb4:
            errors.append("Baseline ratchet: removed 'gate4_sql_budget.spread_bind_sites'")
        else:
            errors.extend(compare_counter_map(pb4["spread_bind_sites"], cb4["spread_bind_sites"], "Baseline [gate4.spread_bind_sites]"))
    if "unresolved_spread_sites" in pb4:
        if "unresolved_spread_sites" not in cb4:
            errors.append("Baseline ratchet: removed 'gate4_sql_budget.unresolved_spread_sites'")
        else:
            errors.extend(compare_counter_map(pb4["unresolved_spread_sites"], cb4["unresolved_spread_sites"], "Baseline [gate4.unresolved_spread_sites]"))
    elif "unresolved_spread_sites" in cb4 and cb4["unresolved_spread_sites"]:
        errors.append("Baseline ratchet: added 'gate4_sql_budget.unresolved_spread_sites' allowance where none existed")
    if "bind_overflow_families" in pb4 and "bind_overflow_families" not in cb4:
        errors.append("Baseline ratchet: removed 'gate4_sql_budget.bind_overflow_families'")
    prev_fam = {
        f["family"]: {_site_identity_key(s): s for s in f.get("sites", [])}
        for f in pb4.get("bind_overflow_families", [])
    }
    for f in cb4.get("bind_overflow_families", []):
        fam = f["family"]
        if fam not in prev_fam:
            errors.append(f"Baseline ratchet: added new bind_overflow_family '{fam}'")
            continue
        for s in f.get("sites", []):
            sk = _site_identity_key(s)
            if sk not in prev_fam[fam]:
                errors.append(f"Baseline ratchet: added new bind_overflow site '{sk}' in '{fam}'")
            else:
                ps = prev_fam[fam][sk]
                if s["max_total_binds"] > ps["max_total_binds"]:
                    errors.append(
                        f"Baseline ratchet: raised bind_overflow max_total_binds for '{sk}' in '{fam}' "
                        f"(previous={ps['max_total_binds']}, candidate={s['max_total_binds']})"
                    )
                if "enclosing_callable" in ps and ps["enclosing_callable"]:
                    if s.get("enclosing_callable") != ps["enclosing_callable"]:
                        errors.append(
                            f"Baseline ratchet: removed or changed bind_overflow enclosing_callable for '{sk}' in '{fam}' "
                            f"(previous={ps['enclosing_callable']!r}, candidate={s.get('enclosing_callable')!r})"
                        )
                for fk in ("fixed_binds", "max_dynamic_items"):
                    if fk in ps and is_non_negative_int(ps[fk]):
                        if fk not in s or not is_non_negative_int(s[fk]):
                            errors.append(
                                f"Baseline ratchet: removed or invalidated bind_overflow {fk} for '{sk}' in '{fam}' "
                                f"(previous={ps[fk]}, candidate={s.get(fk)!r})"
                            )
                        elif s[fk] > ps[fk]:
                            errors.append(
                                f"Baseline ratchet: raised bind_overflow {fk} for '{sk}' in '{fam}' "
                                f"(previous={ps[fk]}, candidate={s[fk]})"
                            )
    for sname, pm in pb4["write_budgets"].items():
        cm = cb4["write_budgets"].get(sname)
        if not isinstance(cm, dict):
            errors.append(f"Baseline ratchet: removed write_budget scenario '{sname}'")
            continue
        if cm["base_row_changes"] > pm["base_row_changes"]:
            errors.append(f"Baseline ratchet: raised write_budget '{sname}' (previous={pm['base_row_changes']}, candidate={cm['base_row_changes']})")
        if "projected_writes_1000_submits" in pm:
            c_proj = cm.get("projected_writes_1000_submits")
            if not is_non_negative_int(c_proj) or c_proj > pm["projected_writes_1000_submits"]:
                errors.append(
                    f"Baseline ratchet: raised or invalid projected_writes_1000_submits for '{sname}' "
                    f"(previous={pm['projected_writes_1000_submits']}, candidate={c_proj})"
                )
        if "free_tier_daily_writes_ceiling" in pm:
            c_ceil = cm.get("free_tier_daily_writes_ceiling")
            if not is_non_negative_int(c_ceil) or c_ceil > pm["free_tier_daily_writes_ceiling"]:
                errors.append(
                    f"Baseline ratchet: raised or invalid free_tier_daily_writes_ceiling for '{sname}' "
                    f"(previous={pm['free_tier_daily_writes_ceiling']}, candidate={c_ceil})"
                )
    return errors


def load_baseline_from_git(repo_root, sha):
    res = run_git(repo_root, ["show", f"{sha}:{PHASE1_BASELINE_REL}"])
    if res.returncode != 0:
        return None
    return json.loads(res.stdout)
