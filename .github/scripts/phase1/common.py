"""Shared utilities for EVE Phase 1 gates (pure Python 3 stdlib)."""

import hashlib
import json
import os
import re
import subprocess
from collections import Counter

PHASE1_BASELINE_REL = ".github/phase1_baseline.json"
AUDITED_BASE_SHA = "9f08c2a936dac3b0275cafdc8beb029156a172ff"

EVE_UI_REL = "android/TMessagesProj/src/main/java/org/telegram/ui/eve"
MESSENGER_REL = "android/TMessagesProj/src/main/java/org/telegram/messenger"
APP_SRC_ROOTS = (
    "android/TMessagesProj/src",
    "android/TMessagesProj_App/src",
)
BUILDSRC_PREFIX = "android/buildSrc/"

FILE_MAX_BYTES = 80_000
FILE_MAX_LINES = 1_800
METHOD_MAX_LINES = 150
D1_MAX_BINDS = 100

FREE_TIER_CEILINGS = {
    "d1_writes_per_day": 100_000,
    "d1_reads_per_day": 5_000_000,
    "worker_requests_per_day": 100_000,
    "d1_db_storage_bytes": 500 * 1024 * 1024,
    "d1_account_storage_bytes": 5 * 1024 * 1024 * 1024,
}

HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
ZERO_SHA = "0" * 40


def is_non_negative_int(value):
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def run_git(repo_root, args, check=False):
    return subprocess.run(
        ["git", "-C", repo_root, *args],
        capture_output=True,
        text=True,
        check=check,
    )


def resolve_head_sha(repo_root):
    res = run_git(repo_root, ["rev-parse", "HEAD"])
    if res.returncode != 0:
        return None
    sha = res.stdout.strip()
    return sha if HEX40_RE.fullmatch(sha) else None


def validate_comparison_base(repo_root, base_sha, allow_equal_to_head=False):
    """Validate that base_sha is a real commit and not a self-referencing candidate-as-base."""
    if not base_sha:
        return False, "Missing comparison base SHA (pass --base-sha <40-hex-commit>)."
    if base_sha == ZERO_SHA:
        return False, f"Invalid all-zero comparison base SHA '{base_sha}'."
    if not HEX40_RE.fullmatch(base_sha):
        return False, f"Invalid comparison base SHA format '{base_sha}' (expected 40 lowercase hex chars)."
    exists = run_git(repo_root, ["cat-file", "-t", base_sha])
    if exists.returncode != 0 or exists.stdout.strip() != "commit":
        return False, f"Comparison base SHA '{base_sha}' is not an available commit object in git history."
    head = resolve_head_sha(repo_root)
    if head and base_sha == head and not allow_equal_to_head:
        return False, f"Self-referencing comparison base refused: base_sha == HEAD ({head})."
    if head and base_sha != head:
        anc = run_git(repo_root, ["merge-base", "--is-ancestor", base_sha, head])
        if anc.returncode != 0:
            return False, f"Invalid ancestry: base_sha '{base_sha}' is not an ancestor of HEAD '{head}'."
    return True, ""


def get_changed_files_and_renames(repo_root, base_sha, include_working_tree=True):
    """Return (changed_paths, rename_map, deleted_paths, diff_text)."""
    if not base_sha or not HEX40_RE.fullmatch(base_sha):
        return set(), {}, set(), ""
    cmd = ["diff", "--name-status", "-M", "-C", base_sha]
    if not include_working_tree:
        cmd.append("HEAD")
    res = run_git(repo_root, cmd)
    changed = set()
    renames = {}
    deleted = set()
    if res.returncode == 0:
        for line in res.stdout.splitlines():
            parts = line.split("\t")
            if not parts:
                continue
            status = parts[0]
            if status.startswith(("R", "C")) and len(parts) >= 3:
                old_p, new_p = parts[1].strip(), parts[2].strip()
                renames[new_p] = old_p
                changed.add(new_p)
            elif status.startswith("D") and len(parts) >= 2:
                deleted.add(parts[1].strip())
            elif len(parts) >= 2:
                changed.add(parts[1].strip())
    if include_working_tree:
        untracked = run_git(repo_root, ["ls-files", "--others", "--exclude-standard"])
        if untracked.returncode == 0:
            for p in untracked.stdout.splitlines():
                p = p.strip()
                if p:
                    changed.add(p)
    diff_cmd = ["diff", "-U0", base_sha]
    if not include_working_tree:
        diff_cmd.append("HEAD")
    diff_res = run_git(repo_root, diff_cmd)
    diff_text = diff_res.stdout if diff_res.returncode == 0 else ""
    return changed, renames, deleted, diff_text


def list_kotlin_app_sources(repo_root):
    """Find any Kotlin sources inside Android app modules/variants (buildSrc explicitly allowed)."""
    hits = []
    for rel_root in APP_SRC_ROOTS:
        full_root = os.path.join(repo_root, rel_root)
        if not os.path.isdir(full_root):
            continue
        for dp, dirs, files in os.walk(full_root):
            dirs[:] = sorted(d for d in dirs if d not in ("build", ".cxx"))
            for fn in sorted(files):
                if fn.endswith((".kt", ".kts")):
                    rel = os.path.relpath(os.path.join(dp, fn), repo_root).replace(os.sep, "/")
                    if not rel.startswith(BUILDSRC_PREFIX):
                        hits.append(rel)
    return sorted(hits)


def list_eve_java_sources(repo_root):
    """Return all EVE-owned production Java sources (ui/eve + messenger/Eve*.java)."""
    eve_dir = os.path.join(repo_root, EVE_UI_REL)
    if not os.path.isdir(eve_dir):
        raise FileNotFoundError(f"Missing required EVE UI source directory: {EVE_UI_REL}")
    out = []
    for dp, _, files in os.walk(eve_dir):
        for fn in sorted(files):
            if fn.endswith(".java"):
                out.append(os.path.relpath(os.path.join(dp, fn), repo_root).replace(os.sep, "/"))
    messenger_dir = os.path.join(repo_root, MESSENGER_REL)
    if os.path.isdir(messenger_dir):
        for fn in sorted(os.listdir(messenger_dir)):
            if fn.startswith("Eve") and fn.endswith(".java"):
                out.append(os.path.relpath(os.path.join(messenger_dir, fn), repo_root).replace(os.sep, "/"))
    return sorted(set(out))


def load_json_file(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def compare_counter_map(previous_map, candidate_map, label):
    """Verify exact per-key counts never increase and no replacement/transfer occurs."""
    errors = []
    if not isinstance(previous_map, dict):
        return [f"{label}: previous counter map must be a JSON object (got {type(previous_map).__name__})"]
    if not isinstance(candidate_map, dict):
        return [f"{label}: candidate counter map must be a JSON object (got {type(candidate_map).__name__})"]
    all_keys = sorted(set(previous_map.keys()) | set(candidate_map.keys()))
    for key in all_keys:
        if not isinstance(key, str) or not key:
            errors.append(f"{label}: invalid non-string or empty key {key!r}")
            continue
        prev = previous_map.get(key, 0)
        cand = candidate_map.get(key, 0)
        if not is_non_negative_int(prev):
            errors.append(f"{label}: invalid previous count for '{key}' (got {prev!r})")
            continue
        if not is_non_negative_int(cand):
            errors.append(f"{label}: invalid candidate count for '{key}' (got {cand!r})")
            continue
        if cand > prev:
            errors.append(
                f"{label}: regression for '{key}' (previous={prev}, candidate={cand})"
            )
    return errors


def build_counter_map(items, key_fn):
    c = Counter()
    for item in items:
        c[key_fn(item)] += 1
    return dict(sorted(c.items()))
