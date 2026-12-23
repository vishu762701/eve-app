#!/usr/bin/env python3
"""
Machine-enforced AI Governance & Zero-Drift Gate Verifier for EVE.
Pure Python 3 stdlib (zero external pip dependencies).
"""

import argparse
import ast
import hashlib
import json
import os
import re
import subprocess
import sys

ALLOWED_ROOT_FILES = {
    "AGENTS.md",
    "GEMINI.md",
    "CLAUDE.md",
    "BUILD_FAILURE_RULES.md",
    "EVE_PROJECT_STATE.md",
    "README.md",
    "LICENSE",
    "THIRD_PARTY_NOTICES.md",
    "PORT_MANIFEST.json",
    ".gitignore",
    ".gitmodules",
}
ALLOWED_ROOT_DIRS = {".git", ".github", ".agents", "android", "backend", "docs"}
JUNK_EXTENSIONS = (".bak", ".orig", ".log", ".apk", ".zip")
SKIP_WALK_DIRS = {".git", "node_modules", ".gradle", "build", ".cxx", "__pycache__"}

EVE_UI_REL = "android/TMessagesProj/src/main/java/org/telegram/ui/eve"
TELEGRAM_JAVA_REL = "android/TMessagesProj/src/main/java/org/telegram"
MESSAGES_STORAGE_REL = "android/TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java"
BASELINE_REL = ".github/governance_baseline.json"
CUSTOM_ALLOWLIST_REL = ".github/ui_custom_allowlist.txt"
BUILD_WORKFLOW_REL = ".github/workflows/build.yml"

GOVERNANCE_PROTECTED_PATHS = (
    ".github/scripts/",
    ".github/workflows/",
    ".agents/",
    "AGENTS.md",
    "GEMINI.md",
    "CLAUDE.md",
    "BUILD_FAILURE_RULES.md",
    "docs/MISSION_PROMPT_TEMPLATE.md",
    ".github/ui_custom_allowlist.txt",
    ".github/governance_baseline.json",
)

REQUIRED_ENFORCEMENT_FILES = (
    "AGENTS.md",
    "GEMINI.md",
    "CLAUDE.md",
    "BUILD_FAILURE_RULES.md",
    "docs/MISSION_PROMPT_TEMPLATE.md",
    ".github/scripts/verify_agent_governance.py",
    ".github/scripts/test_verify_agent_governance.py",
    ".github/scripts/verify_telegram_port.py",
    ".github/scripts/ci_watch.py",
    ".github/scripts/test_ci_watch.py",
    ".agents/hooks.json",
    ".agents/hooks/stop_ci_guard.py",
    ".agents/hooks/test_stop_ci_guard.py",
    ".agents/skills/eve-engineering/SKILL.md",
    ".agents/skills/eve-review/SKILL.md",
    ".agents/skills/eve-release/SKILL.md",
)

REQUIRED_WORKFLOW_JOBS = (
    "telegram-port-integrity",
    "backend",
    "build",
)

REQUIRED_WORKFLOW_CALLS = (
    "verify_telegram_port.py",
    "verify_agent_governance.py",
    "test_verify_agent_governance.py",
    "unittest discover",
    "npm ci",
    "npm run build",
    "npm test",
    "testDebugUnitTest",
    "assembleAfatDebug",
)

AGENTS_MAX_BYTES = 11 * 1024
EVE_STATE_MAX_BYTES = 12 * 1024
EVE_STATE_MAX_LINE_LEN = 200
POINTER_MAX_LINES = 5

UI_BAN_PATTERNS = {
    "xml_setContentView": r"\bsetContentView\s*\(",
    "xml_r_layout": r"(?<!android\.)\bR\.layout\.",
    "xml_layout_inflater": r"\bLayoutInflater\b",
    "xml_binding": r"\bDataBindingUtil\b|\bViewBinding\b",
    "compose": r"@Composable\b|\bComposeView\b|androidx\.compose\.",
    "material": r"com\.google\.android\.material\.",
    "appcompat_constraint": r"androidx\.appcompat\.|androidx\.constraintlayout\.",
    "widget_checkbox": r"\bandroid\.widget\.CheckBox\b",
    "widget_switch": r"\bandroid\.widget\.Switch\b",
    "widget_radiobutton": r"\bandroid\.widget\.RadioButton\b",
    "widget_button": r"\bandroid\.widget\.Button\b",
    "widget_spinner": r"\bandroid\.widget\.Spinner\b",
    "widget_seekbar": r"\bandroid\.widget\.SeekBar\b",
    "widget_progressbar": r"\bandroid\.widget\.ProgressBar\b",
    "widget_listview": r"\bandroid\.widget\.ListView\b",
    "widget_toast": r"\bandroid\.widget\.Toast\b|\bToast\.makeText\b",
    "menu_refresh": r"\bMENU_REFRESH\b",
    "color_parse_color": r"\bColor\.parseColor\s*\(",
    "hardcoded_hex_color": r"\b0x[Ff][Ff][0-9A-Fa-f]{6}\b",
    "gradient_drawable": r"\bGradientDrawable\b",
}

SP_JSON_CACHE_RE = re.compile(
    r"(?:putString\s*\([^;]*(?:json|JSON|toString\(\)|KEY_CACHED_|KEY_ACCOUNT_PROFILE_PREFIX|draftKey\(\))"
    r"|PREFS_DRAFTS)"
)

SECRET_PATTERNS = {
    "google_api_key": re.compile(r"AIza[0-9A-Za-z_-]{35}"),
    "github_pat": re.compile(r"ghp_[0-9A-Za-z]{36}"),
    "private_key": re.compile(
        r"-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----[\s\r\n]+[A-Za-z0-9+/=]{20,}"
    ),
    "service_account_json": re.compile(r'"type"\s*:\s*"service_account"'),
}

WEAKEN_WORKFLOW_RE = re.compile(
    r"\bcontinue-on-error\s*:\s*true\b|\|\|\s*true\b|\bif\s*:\s*(?:\$\{\{\s*)?false\b"
)
WEAKEN_TEST_RE = re.compile(r"@Ignore\b|\.skip\s*\(|test\.todo\s*\(")
SUPPRESSION_RE = re.compile(
    r"\bEVE-NULL-OK\s*:|\bEVE-COLOR-DATA\s*:|#\s*noqa\b|#\s*type:\s*ignore\b|@SuppressWarnings\b"
)

KNOWN_PATH_PREFIXES = (
    ".github/",
    ".agents/",
    "android/",
    "backend/",
    "docs/",
)
KNOWN_ROOT_FILES = ALLOWED_ROOT_FILES | {"HANDOFF.md"}


def _strip_comments(raw):
    stripped = re.sub(r"/\*.*?\*/", "", raw, flags=re.S)
    return re.sub(r"//.*", "", stripped)


def _sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def _load_baseline(repo_root):
    path = os.path.join(repo_root, BASELINE_REL)
    if not os.path.isfile(path):
        return None, [f"Missing baseline file '{BASELINE_REL}'"]
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        if not isinstance(data, dict):
            return None, [f"Baseline '{BASELINE_REL}' must be a JSON object"]
        return data, []
    except Exception as exc:
        return None, [f"Failed to parse '{BASELINE_REL}': {exc}"]


def _iter_repo_files(repo_root):
    """Return sorted repo-relative paths of tracked files, falling back to filesystem walk."""
    git_dir = os.path.join(repo_root, ".git")
    if os.path.exists(git_dir):
        try:
            res = subprocess.run(
                ["git", "-C", repo_root, "ls-files"],
                capture_output=True,
                text=True,
                check=True,
            )
            paths = [p.strip() for p in res.stdout.splitlines() if p.strip()]
            return sorted(p for p in paths if os.path.isfile(os.path.join(repo_root, p)))
        except Exception:
            pass
    out = []
    for root, dirs, files in os.walk(repo_root):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_WALK_DIRS)
        for fn in sorted(files):
            full = os.path.join(root, fn)
            out.append(os.path.relpath(full, repo_root).replace(os.sep, "/"))
    return sorted(out)


def _is_zero_sha(ref):
    return bool(ref) and set(ref) == {"0"}


def check_root_allowlist(repo_root, **_kwargs):
    errors = []
    if not os.path.isdir(repo_root):
        return [f"Repo root does not exist: '{repo_root}'"]

    for entry in sorted(os.listdir(repo_root)):
        full = os.path.join(repo_root, entry)
        if os.path.isdir(full):
            if entry not in ALLOWED_ROOT_DIRS:
                errors.append(f"Unexpected root directory '{entry}' (not in allowlist)")
        else:
            if entry not in ALLOWED_ROOT_FILES:
                errors.append(f"Unexpected root file '{entry}' (not in allowlist)")

    seen = set()
    for rel in _iter_repo_files(repo_root):
        seen.add(rel)
        if rel.endswith("~") or rel.endswith(JUNK_EXTENSIONS):
            errors.append(f"Tracked junk/artifact file not allowed: '{rel}'")

    for root, dirs, files in os.walk(repo_root):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_WALK_DIRS)
        for fn in sorted(files):
            if fn.endswith("~") or fn.endswith(JUNK_EXTENSIONS):
                full = os.path.join(root, fn)
                rel = os.path.relpath(full, repo_root).replace(os.sep, "/")
                if rel not in seen:
                    errors.append(f"Untracked junk/artifact file in workspace: '{rel}'")

    return errors


def check_doc_budget(repo_root, **_kwargs):
    errors = []
    agents_path = os.path.join(repo_root, "AGENTS.md")
    if not os.path.isfile(agents_path):
        errors.append("Missing required 'AGENTS.md'")
    else:
        size = os.path.getsize(agents_path)
        if size > AGENTS_MAX_BYTES:
            errors.append(f"AGENTS.md exceeds 11 KB budget: {size} > {AGENTS_MAX_BYTES} bytes")

    for pointer in ("GEMINI.md", "CLAUDE.md"):
        p_path = os.path.join(repo_root, pointer)
        if not os.path.isfile(p_path):
            errors.append(f"Missing required pointer file '{pointer}'")
        else:
            with open(p_path, "r", encoding="utf-8") as f:
                lines = f.read().splitlines()
            if len(lines) > POINTER_MAX_LINES:
                errors.append(
                    f"{pointer} exceeds {POINTER_MAX_LINES}-line pointer budget: {len(lines)} lines"
                )

    state_path = os.path.join(repo_root, "EVE_PROJECT_STATE.md")
    if not os.path.isfile(state_path):
        errors.append("Missing required 'EVE_PROJECT_STATE.md'")
    else:
        size = os.path.getsize(state_path)
        if size > EVE_STATE_MAX_BYTES:
            errors.append(
                f"EVE_PROJECT_STATE.md exceeds 12 KB budget: {size} > {EVE_STATE_MAX_BYTES} bytes"
            )
        with open(state_path, "r", encoding="utf-8") as f:
            for idx, line in enumerate(f.read().splitlines(), 1):
                if len(line) > EVE_STATE_MAX_LINE_LEN:
                    errors.append(
                        f"EVE_PROJECT_STATE.md:{idx} exceeds {EVE_STATE_MAX_LINE_LEN} chars ({len(line)})"
                    )

    handoff_path = os.path.join(repo_root, "HANDOFF.md")
    if os.path.exists(handoff_path):
        errors.append("Retired file 'HANDOFF.md' must not exist")

    return errors


def check_rule_links(repo_root, **_kwargs):
    errors = []
    agents_path = os.path.join(repo_root, "AGENTS.md")
    if not os.path.isfile(agents_path):
        return ["Missing 'AGENTS.md' for rule_links verification"]

    with open(agents_path, "r", encoding="utf-8") as f:
        text = f.read()

    doc_tags = set(re.findall(r"\[CI:([a-z0-9_]+)\]", text))
    registered = set(CHECKS.keys())

    missing_in_code = sorted(doc_tags - registered)
    missing_in_docs = sorted(registered - doc_tags)
    for tag in missing_in_code:
        errors.append(f"AGENTS.md references unregistered tag '[CI:{tag}]'")
    for tag in missing_in_docs:
        errors.append(f"Registered check '{tag}' is not tagged '[CI:{tag}]' in AGENTS.md")
    return errors


def check_ui_bans(repo_root, baseline=None, **_kwargs):
    errors = []
    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return base_errs

    eve_dir = os.path.join(repo_root, EVE_UI_REL)
    if not os.path.isdir(eve_dir):
        return []

    limits = baseline.get("ui_bans", {}) if isinstance(baseline, dict) else {}
    counts = {"kotlin_files": 0}
    for key in UI_BAN_PATTERNS:
        counts[key] = 0

    for root, _, files in os.walk(eve_dir):
        for fn in sorted(files):
            full = os.path.join(root, fn)
            if fn.endswith(".kt"):
                counts["kotlin_files"] += 1
                continue
            if not fn.endswith(".java"):
                continue
            with open(full, "r", encoding="utf-8", errors="ignore") as f:
                stripped = _strip_comments(f.read())
            for key, pat in UI_BAN_PATTERNS.items():
                counts[key] += len(re.findall(pat, stripped))

    for metric, actual in sorted(counts.items()):
        limit = limits.get(metric, 0)
        if not isinstance(limit, int) or isinstance(limit, bool):
            errors.append(f"Invalid baseline ui_bans.{metric} value")
            continue
        if actual > limit:
            errors.append(
                f"UI ban regression for '{metric}': actual={actual} > baseline={limit}"
            )
    return errors


def check_todo_dead(repo_root, baseline=None, **_kwargs):
    errors = []
    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return base_errs

    eve_dir = os.path.join(repo_root, EVE_UI_REL)
    if not os.path.isdir(eve_dir):
        return []

    actual = 0
    hits = []
    pat = re.compile(r"\b(TODO|FIXME|HACK)\b")
    for root, _, files in os.walk(eve_dir):
        for fn in sorted(files):
            if not (fn.endswith(".java") or fn.endswith(".kt")):
                continue
            full = os.path.join(root, fn)
            rel = os.path.relpath(full, repo_root).replace(os.sep, "/")
            with open(full, "r", encoding="utf-8", errors="ignore") as f:
                for line_no, line in enumerate(f.read().splitlines(), 1):
                    if pat.search(line):
                        actual += 1
                        hits.append(f"{rel}:{line_no}")

    limit = baseline.get("todo_dead", 0) if isinstance(baseline, dict) else 0
    if actual > limit:
        sample = ", ".join(hits[:5])
        errors.append(
            f"TODO/FIXME/HACK regression in eve/: actual={actual} > baseline={limit} ({sample})"
        )
    return errors


def check_secrets(repo_root, baseline=None, **_kwargs):
    errors = []
    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return base_errs

    allowlisted = {}
    if isinstance(baseline, dict):
        sec = baseline.get("secrets", {})
        if isinstance(sec, dict) and isinstance(sec.get("allowlisted_counts"), dict):
            allowlisted = sec["allowlisted_counts"]

    for rel in _iter_repo_files(repo_root):
        full = os.path.join(repo_root, rel)
        try:
            with open(full, "rb") as f:
                raw = f.read()
        except OSError:
            continue
        if b"\x00" in raw[:4096]:
            continue
        text = raw.decode("utf-8", errors="ignore")
        file_limits = allowlisted.get(rel, {}) if isinstance(allowlisted, dict) else {}
        for name, pat in SECRET_PATTERNS.items():
            actual = len(pat.findall(text))
            limit = file_limits.get(name, 0) if isinstance(file_limits, dict) else 0
            if actual > limit:
                errors.append(
                    f"Secret pattern '{name}' in '{rel}': actual={actual} > allowlisted={limit}"
                )
    return errors


def check_storage(repo_root, baseline=None, **_kwargs):
    """Distinguish ad-hoc SharedPreferences JSON caches from scalar settings prefs."""
    errors = []
    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return base_errs

    eve_dir = os.path.join(repo_root, EVE_UI_REL)
    if not os.path.isdir(eve_dir):
        return []

    json_cache_actual = 0
    hits = []
    for root, _, files in os.walk(eve_dir):
        for fn in sorted(files):
            if not fn.endswith(".java"):
                continue
            full = os.path.join(root, fn)
            rel = os.path.relpath(full, repo_root).replace(os.sep, "/")
            with open(full, "r", encoding="utf-8", errors="ignore") as f:
                stripped = _strip_comments(f.read())
            if "SharedPreferences" not in stripped:
                continue
            found = SP_JSON_CACHE_RE.findall(stripped)
            if found:
                json_cache_actual += len(found)
                hits.append(f"{rel}({len(found)})")

    st = baseline.get("storage", {}) if isinstance(baseline, dict) else {}
    if not isinstance(st, dict) or "shared_preferences_json_cache_count" not in st:
        return ["Missing baseline storage.shared_preferences_json_cache_count"]
    json_limit = st["shared_preferences_json_cache_count"]
    if not isinstance(json_limit, int) or isinstance(json_limit, bool):
        return ["Invalid baseline storage.shared_preferences_json_cache_count value"]

    if json_cache_actual > json_limit:
        sample = ", ".join(hits[:5])
        errors.append(
            f"SharedPreferences JSON cache regression in eve/: "
            f"actual={json_cache_actual} > baseline={json_limit} ({sample}; use EveStorage)"
        )
    return errors


def check_ci_enforcement(repo_root, **_kwargs):
    """Ensure cross-agent adapters, skills, CI watcher, Stop hook, and build.yml wiring exist."""
    errors = []
    for rel in REQUIRED_ENFORCEMENT_FILES:
        path = os.path.join(repo_root, rel)
        if not os.path.isfile(path) or os.path.getsize(path) == 0:
            errors.append(f"Missing or empty governance enforcement file '{rel}'")

    hooks_path = os.path.join(repo_root, ".agents", "hooks.json")
    if os.path.isfile(hooks_path):
        try:
            with open(hooks_path, "r", encoding="utf-8") as f:
                hooks_cfg = json.load(f)
        except Exception as exc:
            errors.append(f"Invalid JSON in '.agents/hooks.json': {exc}")
            hooks_cfg = None
        if isinstance(hooks_cfg, dict):
            has_active_stop = False
            for _name, spec in hooks_cfg.items():
                if not isinstance(spec, dict) or spec.get("enabled") is False:
                    continue
                stop_handlers = spec.get("Stop")
                if isinstance(stop_handlers, list):
                    for h in stop_handlers:
                        if (
                            isinstance(h, dict)
                            and h.get("type", "command") == "command"
                            and "stop_ci_guard.py" in str(h.get("command") or "")
                        ):
                            timeout = h.get("timeout", 30)
                            if isinstance(timeout, int) and not isinstance(timeout, bool) and 1 <= timeout <= 30:
                                has_active_stop = True
                            else:
                                errors.append(
                                    f"'.agents/hooks.json' Stop hook timeout must be integer 1..30s (got {timeout!r})"
                                )
            if not has_active_stop:
                errors.append(
                    "'.agents/hooks.json' must define an enabled Stop hook invoking stop_ci_guard.py"
                )
        elif hooks_cfg is not None:
            errors.append("'.agents/hooks.json' must be a JSON object")

    wf_path = os.path.join(repo_root, BUILD_WORKFLOW_REL)
    if not os.path.isfile(wf_path):
        errors.append(f"Missing required workflow '{BUILD_WORKFLOW_REL}'")
    else:
        with open(wf_path, "r", encoding="utf-8") as f:
            wf_text = f.read()
        for job_id in REQUIRED_WORKFLOW_JOBS:
            if not re.search(rf"^\s{{2}}{re.escape(job_id)}:\s*$", wf_text, flags=re.M):
                errors.append(f"Required job '{job_id}' missing from '{BUILD_WORKFLOW_REL}'")
        for token in REQUIRED_WORKFLOW_CALLS:
            if token not in wf_text:
                errors.append(f"Required check/command '{token}' missing from '{BUILD_WORKFLOW_REL}'")
        if re.search(r"npm\s+install\s+--no-package-lock", wf_text):
            errors.append(f"Non-deterministic 'npm install --no-package-lock' found in '{BUILD_WORKFLOW_REL}'")
        for idx, line in enumerate(wf_text.splitlines(), 1):
            if WEAKEN_WORKFLOW_RE.search(line):
                errors.append(f"Check bypass/weakening pattern in '{BUILD_WORKFLOW_REL}:{idx}': '{line.strip()}'")

    return errors


def _git_diff_added_lines(repo_root, base_ref, rel_path):
    res = subprocess.run(
        ["git", "-C", repo_root, "diff", "-U3", f"{base_ref}..HEAD", "--", rel_path],
        capture_output=True,
        text=True,
        check=True,
    )
    return res.stdout


def check_upstream_protect(repo_root, baseline=None, base_ref=None, **_kwargs):
    errors = []
    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return base_errs

    ms_path = os.path.join(repo_root, MESSAGES_STORAGE_REL)
    if not os.path.isfile(ms_path):
        errors.append(f"Missing protected upstream file '{MESSAGES_STORAGE_REL}'")
    else:
        expected_sha = None
        if isinstance(baseline, dict):
            up = baseline.get("upstream_protect", {})
            if isinstance(up, dict):
                expected_sha = up.get("messages_storage_sha256")
        actual_sha = _sha256_file(ms_path)
        if expected_sha and actual_sha != expected_sha:
            errors.append(
                f"Protected '{MESSAGES_STORAGE_REL}' modified: sha256={actual_sha} != {expected_sha}"
            )

    for rel in _iter_repo_files(repo_root):
        if "cache4.db" in os.path.basename(rel):
            errors.append(f"Forbidden Telegram cache4.db file in repo: '{rel}'")

    if base_ref and not _is_zero_sha(base_ref):
        try:
            changed = subprocess.run(
                ["git", "-C", repo_root, "diff", "--name-only", f"{base_ref}..HEAD"],
                capture_output=True,
                text=True,
                check=True,
            ).stdout.splitlines()
        except Exception as exc:
            return errors + [f"Failed git diff for upstream_protect: {exc}"]

        eve_prefix = EVE_UI_REL + "/"
        tg_prefix = TELEGRAM_JAVA_REL + "/"
        for rel in changed:
            rel = rel.strip()
            if rel == MESSAGES_STORAGE_REL:
                errors.append(f"Protected '{MESSAGES_STORAGE_REL}' modified in {base_ref}..HEAD")
            elif rel.startswith(tg_prefix) and not rel.startswith(eve_prefix) and rel.endswith(".java"):
                diff_txt = _git_diff_added_lines(repo_root, base_ref, rel)
                added = [
                    ln[1:]
                    for ln in diff_txt.splitlines()
                    if ln.startswith("+") and not ln.startswith("+++")
                ]
                meaningful = [
                    ln for ln in added
                    if ln.strip() and not ln.strip().startswith("import ")
                ]
                if meaningful and not any("EVE-CUT" in ln or "EVE-SHIM" in ln for ln in added):
                    errors.append(
                        f"Upstream file '{rel}' modified without // EVE-CUT or // EVE-SHIM marker"
                    )
    return errors


def check_trailers(repo_root, base_ref=None, **_kwargs):
    """Require `Gate-Change:` trailer on commits modifying protected governance files.

    Per-requirement Mission:/Req:/Scope:/Deleted: trailers are optional under GOV-01
    Kill-Critic governance so ordinary PR commits do not require rigid syntax.
    """
    if not base_ref or _is_zero_sha(base_ref):
        return []

    errors = []
    try:
        log_res = subprocess.run(
            ["git", "-C", repo_root, "log", "--no-merges", "--format=%H%n%B%n==END_COMMIT==", f"{base_ref}..HEAD"],
            capture_output=True,
            text=True,
            check=True,
        )
    except Exception as exc:
        return [f"Failed to read git log for trailers in {base_ref}..HEAD: {exc}"]

    blocks = [b.strip() for b in log_res.stdout.split("==END_COMMIT==") if b.strip()]
    for block in blocks:
        lines = block.splitlines()
        sha = lines[0].strip()
        body = "\n".join(lines[1:])

        try:
            changed = subprocess.run(
                ["git", "-C", repo_root, "diff-tree", "--no-commit-id", "--name-only", "-r", sha],
                capture_output=True,
                text=True,
                check=True,
            ).stdout.splitlines()
        except Exception as exc:
            errors.append(f"Failed git diff-tree for {sha[:8]}: {exc}")
            continue

        touched_gate = any(
            any(p == prot or (prot.endswith("/") and p.startswith(prot)) for prot in GOVERNANCE_PROTECTED_PATHS)
            for p in (c.strip() for c in changed if c.strip())
        )
        if touched_gate and not re.search(r"^Gate-Change:\s+\S+", body, flags=re.M):
            errors.append(
                f"Commit {sha[:8]} modifies protected governance file without 'Gate-Change:' trailer"
            )
    return errors


def _extract_candidate_repo_paths(agents_text):
    candidates = []
    for span in re.findall(r"`([^`\n]+)`", agents_text):
        tok = span.strip()
        if not tok or any(ch in tok for ch in ("*", "<", ">", " ", "|")):
            continue
        if tok.startswith("/"):
            continue
        if tok.startswith(KNOWN_PATH_PREFIXES) or tok in KNOWN_ROOT_FILES:
            candidates.append(tok)
    return sorted(set(candidates))


def check_doc_paths(repo_root, **_kwargs):
    errors = []
    agents_path = os.path.join(repo_root, "AGENTS.md")
    if not os.path.isfile(agents_path):
        return ["Missing 'AGENTS.md' for doc_paths verification"]

    with open(agents_path, "r", encoding="utf-8") as f:
        text = f.read()

    for rel in _extract_candidate_repo_paths(text):
        target = os.path.join(repo_root, rel.rstrip("/"))
        if not os.path.exists(target):
            errors.append(f"AGENTS.md references missing repo path '{rel}'")

    allowlist_path = os.path.join(repo_root, CUSTOM_ALLOWLIST_REL)
    if not os.path.isfile(allowlist_path):
        errors.append(f"Missing '{CUSTOM_ALLOWLIST_REL}'")

    return errors


def _git_show_text(repo_root, ref, rel_path):
    res = subprocess.run(
        ["git", "-C", repo_root, "show", f"{ref}:{rel_path}"],
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        return None
    return res.stdout


def _extract_dict_keys_from_source(src_text, var_name):
    try:
        tree = ast.parse(src_text)
    except SyntaxError:
        return None
    for node in tree.body:
        if isinstance(node, ast.Assign):
            for tgt in node.targets:
                if isinstance(tgt, ast.Name) and tgt.id == var_name and isinstance(node.value, ast.Dict):
                    keys = set()
                    for k in node.value.keys:
                        if isinstance(k, ast.Constant) and isinstance(k.value, str):
                            keys.add(k.value)
                    return keys
    return None


def _extract_tuple_items_from_source(src_text, var_name):
    try:
        tree = ast.parse(src_text)
    except SyntaxError:
        return None
    for node in tree.body:
        if isinstance(node, ast.Assign):
            for tgt in node.targets:
                if isinstance(tgt, ast.Name) and tgt.id == var_name and isinstance(node.value, (ast.Tuple, ast.List, ast.Set)):
                    items = set()
                    for elt in node.value.elts:
                        if isinstance(elt, ast.Constant) and isinstance(elt.value, str):
                            items.add(elt.value)
                    return items
    return None


def check_gate_integrity(repo_root, baseline=None, base_ref=None, **_kwargs):
    errors = []

    build_yml_path = os.path.join(repo_root, BUILD_WORKFLOW_REL)
    if os.path.isfile(build_yml_path):
        with open(build_yml_path, "r", encoding="utf-8") as f:
            yml_lines = f.read().splitlines()
        in_integrity_job = False
        for idx, line in enumerate(yml_lines, 1):
            if re.match(r"^\s{2}telegram-port-integrity:\s*$", line):
                in_integrity_job = True
                continue
            if in_integrity_job and re.match(r"^\s{2}[a-zA-Z0-9_-]+:\s*$", line):
                in_integrity_job = False
            if in_integrity_job and WEAKEN_WORKFLOW_RE.search(line):
                errors.append(
                    f"Weakened verifier step in {BUILD_WORKFLOW_REL}:{idx}: '{line.strip()}'"
                )

    if not base_ref or _is_zero_sha(base_ref):
        return errors

    errors.extend(check_trailers(repo_root, base_ref=base_ref))

    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return errors + base_errs

    base_baseline_raw = _git_show_text(repo_root, base_ref, BASELINE_REL)
    if base_baseline_raw is not None:
        try:
            base_bl = json.loads(base_baseline_raw)
        except json.JSONDecodeError as exc:
            base_bl = None
            errors.append(f"Failed to parse base baseline at {base_ref}: {exc}")
        if isinstance(base_bl, dict) and isinstance(baseline, dict):
            cur_ui = baseline.get("ui_bans", {})
            old_ui = base_bl.get("ui_bans", {})
            if isinstance(cur_ui, dict) and isinstance(old_ui, dict):
                for k, cur_val in cur_ui.items():
                    old_val = old_ui.get(k, 0)
                    if isinstance(cur_val, int) and isinstance(old_val, int) and cur_val > old_val:
                        errors.append(
                            f"Baseline ratchet regression ui_bans.{k}: {cur_val} > base {old_val}"
                        )
            cur_todo = baseline.get("todo_dead", 0)
            old_todo = base_bl.get("todo_dead", 0)
            if isinstance(cur_todo, int) and isinstance(old_todo, int) and cur_todo > old_todo:
                errors.append(f"Baseline ratchet regression todo_dead: {cur_todo} > base {old_todo}")
            cur_st = baseline.get("storage", {})
            old_st = base_bl.get("storage", {})
            if isinstance(cur_st, dict) and isinstance(old_st, dict):
                for sp_key in ("shared_preferences_count", "shared_preferences_json_cache_count"):
                    if sp_key in old_st and sp_key not in cur_st:
                        errors.append(f"Baseline storage key '{sp_key}' present in {base_ref[:8]} was deleted")
                    elif sp_key in cur_st and sp_key in old_st:
                        cur_sp = cur_st.get(sp_key, 0)
                        old_sp = old_st.get(sp_key, 0)
                        if isinstance(cur_sp, int) and isinstance(old_sp, int) and cur_sp > old_sp:
                            errors.append(f"Baseline ratchet regression {sp_key}: {cur_sp} > base {old_sp}")
            cur_sec = baseline.get("secrets", {}).get("allowlisted_counts", {})
            old_sec = base_bl.get("secrets", {}).get("allowlisted_counts", {})
            if isinstance(cur_sec, dict) and isinstance(old_sec, dict):
                for fpath, pats in cur_sec.items():
                    old_pats = old_sec.get(fpath, {})
                    if not isinstance(old_pats, dict):
                        old_pats = {}
                    if isinstance(pats, dict):
                        for pname, pcnt in pats.items():
                            old_cnt = old_pats.get(pname, 0)
                            if isinstance(pcnt, int) and isinstance(old_cnt, int) and pcnt > old_cnt:
                                errors.append(
                                    f"Baseline secrets allowlist regression {fpath} ({pname}): {pcnt} > base {old_cnt}"
                                )
            cur_ms = baseline.get("upstream_protect", {}).get("messages_storage_sha256")
            old_ms = base_bl.get("upstream_protect", {}).get("messages_storage_sha256")
            if old_ms and cur_ms != old_ms:
                errors.append("Baseline messages_storage_sha256 changed vs base")

    base_script = _git_show_text(repo_root, base_ref, ".github/scripts/verify_agent_governance.py")
    if base_script is not None:
        old_checks = _extract_dict_keys_from_source(base_script, "CHECKS")
        if old_checks is not None:
            for chk in sorted(old_checks - set(CHECKS.keys())):
                errors.append(f"Governance check '{chk}' present in {base_ref[:8]} was deleted")
        old_bans = _extract_dict_keys_from_source(base_script, "UI_BAN_PATTERNS")
        if old_bans is not None:
            for ban in sorted(old_bans - set(UI_BAN_PATTERNS.keys())):
                errors.append(f"UI ban pattern '{ban}' present in {base_ref[:8]} was deleted")
        old_prot = _extract_tuple_items_from_source(base_script, "GOVERNANCE_PROTECTED_PATHS")
        if old_prot is not None:
            for p in sorted(old_prot - set(GOVERNANCE_PROTECTED_PATHS)):
                errors.append(f"Protected governance path '{p}' present in {base_ref[:8]} was dropped")
        old_req = _extract_tuple_items_from_source(base_script, "REQUIRED_ENFORCEMENT_FILES")
        if old_req is not None:
            for p in sorted(old_req - set(REQUIRED_ENFORCEMENT_FILES)):
                errors.append(f"Required enforcement file '{p}' present in {base_ref[:8]} was dropped")

    try:
        wf_diff = subprocess.run(
            ["git", "-C", repo_root, "diff", "-U0", f"{base_ref}..HEAD", "--", ".github/workflows/"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        for line in wf_diff.splitlines():
            if line.startswith("+") and not line.startswith("+++"):
                added = line[1:]
                if WEAKEN_WORKFLOW_RE.search(added):
                    errors.append(f"Weakened CI workflow line added: '{added.strip()}'")
    except Exception as exc:
        errors.append(f"Failed workflow diff check: {exc}")

    try:
        test_diff = subprocess.run(
            [
                "git", "-C", repo_root, "diff", "-U0", f"{base_ref}..HEAD", "--",
                "android/TMessagesProj/src/test/", "backend/test/",
                ".github/scripts/test_*.py", ".agents/hooks/test_*.py",
            ],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        for line in test_diff.splitlines():
            if line.startswith("+") and not line.startswith("+++"):
                added = line[1:]
                if WEAKEN_TEST_RE.search(added):
                    errors.append(f"Test skip annotation/call added: '{added.strip()}'")
    except Exception as exc:
        errors.append(f"Failed test diff check: {exc}")

    try:
        sup_diff = subprocess.run(
            [
                "git", "-C", repo_root, "diff", "-U0", f"{base_ref}..HEAD", "--",
                EVE_UI_REL, "backend/src/", ".github/scripts/ci_watch.py", ".agents/hooks/stop_ci_guard.py",
            ],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        for line in sup_diff.splitlines():
            if line.startswith("+") and not line.startswith("+++"):
                added = line[1:]
                if SUPPRESSION_RE.search(added):
                    errors.append(f"Suppression marker added: '{added.strip()}'")
    except Exception as exc:
        errors.append(f"Failed suppression diff check: {exc}")

    return errors


CHECKS = {
    "root_allowlist": check_root_allowlist,
    "doc_budget": check_doc_budget,
    "rule_links": check_rule_links,
    "ui_bans": check_ui_bans,
    "todo_dead": check_todo_dead,
    "secrets": check_secrets,
    "storage": check_storage,
    "upstream_protect": check_upstream_protect,
    "trailers": check_trailers,
    "doc_paths": check_doc_paths,
    "gate_integrity": check_gate_integrity,
    "ci_enforcement": check_ci_enforcement,
}


def run_verification(repo_root, base_ref=None):
    print("=== EVE Agent Governance Verifier ===")
    print(f"Repo root: {repo_root}")
    if base_ref:
        print(f"Base ref:  {base_ref}")

    baseline, base_errs = _load_baseline(repo_root)
    if base_errs:
        for err in base_errs:
            print(f"ERROR: {err}")
        return 1

    all_errors = []
    for name, fn in CHECKS.items():
        errs = fn(repo_root=repo_root, baseline=baseline, base_ref=base_ref)
        if errs:
            print(f"FAIL [{name}]: {len(errs)} error(s)")
            for err in errs:
                print(f"  - {err}")
            all_errors.extend(errs)
        else:
            note = (
                " (skipped: no --base)"
                if name in ("trailers", "gate_integrity") and (not base_ref or _is_zero_sha(base_ref))
                else ""
            )
            print(f"PASS [{name}]{note}")

    if all_errors:
        print(f"\nGOVERNANCE VERIFICATION FAILED ({len(all_errors)} error(s)).")
        return 1

    print(f"\nALL {len(CHECKS)} GOVERNANCE CHECKS PASSED.")
    return 0


def main():
    parser = argparse.ArgumentParser(description="Verify EVE repository AI governance gates.")
    parser.add_argument("--repo-root", default=".", help="Path to EVE repository root")
    parser.add_argument("--base", default=None, help="Optional base git ref for diff/trailer checks")
    args = parser.parse_args()

    repo_root = os.path.abspath(args.repo_root)
    sys.exit(run_verification(repo_root, base_ref=args.base))


if __name__ == "__main__":
    main()
