#!/usr/bin/env python3
"""
Antigravity CLI Stop hook safety net for EVE.

Checks whether the current session ran `git push` and, if so, verifies with a
short timeout that required GitHub Actions CI (`Build Eve APK`) has completed
with `success` for the exact local HEAD SHA. Never blocks indefinitely, never
creates Stop-hook loops, and never treats missing/unavailable checks as success.

Because Antigravity user/workspace hooks fail open on crash or timeout, this
hook is a safety net—not the sole enforcement layer.
"""

import json
import os
import re
import shutil
import subprocess
import sys

REQUIRED_WORKFLOW = "build.yml"
REQUIRED_WORKFLOW_NAME = "Build Eve APK"
ALLOWED_EVENTS = {"push", "pull_request"}
SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")
GIT_PUSH_RE = re.compile(
    r"(?:^|[;&|]\s*|\n\s*|\"|')(?:env\s+\S+=\S+\s+|timeout\s+\S+\s+)?git"
    r"(?:\s+(?:-C|-c|--git-dir|--work-tree)\s+(?:[^\s='\"=]+=(?:\"[^\"]*\"|'[^']*'|\S+)|\"[^\"]*\"|'[^']*'|\S+)|\s+--[a-z-]+(?:=(?:\"[^\"]*\"|'[^']*'|\S+))?)*"
    r"\s+push\b"
)
DRY_RUN_RE = re.compile(r"(?:^|\s)(?:--dry-run|-n)(?:\s|$)")

GIT_TIMEOUT_SEC = 2
GH_TIMEOUT_SEC = 6
MAX_TRANSCRIPT_BYTES = 512 * 1024


def _allow():
    return {"decision": "allow"}


def _continue(reason):
    return {"decision": "continue", "reason": reason}


def _find_repo_root(payload):
    candidates = []
    cwd = payload.get("cwd")
    if isinstance(cwd, str) and cwd:
        candidates.append(cwd)
    wpaths = payload.get("workspacePaths")
    if isinstance(wpaths, list):
        for p in wpaths:
            if isinstance(p, str) and p:
                candidates.append(p)
    # Fallback to parent of .agents/hooks/
    script_dir = os.path.dirname(os.path.abspath(__file__))
    candidates.append(os.path.abspath(os.path.join(script_dir, "..", "..")))

    for start in candidates:
        cur = os.path.abspath(start)
        while True:
            if os.path.exists(os.path.join(cur, ".git")):
                return cur
            parent = os.path.dirname(cur)
            if parent == cur:
                break
            cur = parent
    return None


def _command_strings_from_obj(obj):
    """Extract candidate CommandLine strings from run_command tool calls in JSON."""
    out = []
    if isinstance(obj, dict):
        name = obj.get("name") or obj.get("toolName") or obj.get("tool_name")
        args = obj.get("args") or obj.get("arguments") or obj.get("input")
        if name == "run_command" and isinstance(args, dict):
            cmd = args.get("CommandLine") or args.get("command") or args.get("cmd")
            if isinstance(cmd, str):
                out.append(cmd)
        # Also inspect nested values for wrapped transcript step records.
        for key, val in obj.items():
            if key in ("toolCall", "tool_call", "toolCalls", "tool_calls", "step", "steps", "data", "payload"):
                out.extend(_command_strings_from_obj(val))
    elif isinstance(obj, list):
        for item in obj:
            out.extend(_command_strings_from_obj(item))
    return out


def _is_real_git_push(cmd):
    if not cmd or not GIT_PUSH_RE.search(cmd):
        return False
    for seg in re.split(r"&&|\|\||;|\n", cmd):
        if GIT_PUSH_RE.search(seg) and not DRY_RUN_RE.search(seg):
            return True
    return False


def detect_push_in_transcript(transcript_path):
    """Return True if transcript JSONL contains a non-dry-run run_command git push."""
    if not transcript_path or not isinstance(transcript_path, str):
        return False
    expanded = os.path.expanduser(transcript_path)
    if not os.path.isfile(expanded):
        return False
    try:
        size = os.path.getsize(expanded)
        with open(expanded, "rb") as f:
            if size > MAX_TRANSCRIPT_BYTES:
                f.seek(size - MAX_TRANSCRIPT_BYTES)
                # Drop potentially truncated first line.
                f.readline()
            raw = f.read().decode("utf-8", errors="ignore")
    except OSError:
        return False

    for line in raw.splitlines():
        line = line.strip()
        if not line or "push" not in line or "run_command" not in line:
            continue
        try:
            obj = json.loads(line)
        except json.JSONDecodeError:
            continue
        for cmd in _command_strings_from_obj(obj):
            if _is_real_git_push(cmd):
                return True
    return False


def get_head_sha(repo_root, runner=subprocess.run):
    try:
        res = runner(
            ["git", "-C", repo_root, "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            timeout=GIT_TIMEOUT_SEC,
        )
    except Exception as exc:
        return None, f"git rev-parse failed: {exc}"
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip() or f"exit {res.returncode}"
        return None, f"git rev-parse failed: {detail}"
    sha = (res.stdout or "").strip()
    if not SHA_RE.match(sha):
        return None, f"invalid HEAD SHA: {sha!r}"
    return sha.lower(), None


def _safe_int(value):
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def check_ci_for_sha(repo_root, sha, which_fn=shutil.which, runner=subprocess.run):
    """Return (is_green, message) for required CI runs matching exact SHA."""
    if not which_fn("gh"):
        return False, "GitHub CLI (`gh`) is not installed or not on PATH"
    try:
        res = runner(
            [
                "gh", "run", "list",
                "--commit", sha,
                "--workflow", REQUIRED_WORKFLOW,
                "--limit", "20",
                "--json", "databaseId,workflowName,event,headSha,status,conclusion,url",
            ],
            cwd=repo_root,
            capture_output=True,
            text=True,
            timeout=GH_TIMEOUT_SEC,
        )
    except subprocess.TimeoutExpired:
        return False, f"`gh run list` timed out after {GH_TIMEOUT_SEC}s"
    except Exception as exc:
        return False, f"`gh run list` error: {exc}"

    if res.returncode != 0:
        err = (res.stderr or res.stdout or "").strip()
        if len(err) > 200:
            err = err[:200] + "..."
        return False, f"`gh run list` failed (exit {res.returncode}): {err or 'unknown error'}"

    try:
        runs = json.loads(res.stdout or "[]")
    except json.JSONDecodeError as exc:
        return False, f"malformed `gh run list` JSON: {exc}"

    if not isinstance(runs, list):
        return False, "unexpected non-list JSON from `gh run list`"

    matching = []
    for run in runs:
        if not isinstance(run, dict):
            continue
        rsha = str(run.get("headSha") or "").lower()
        event = str(run.get("event") or "")
        wname = str(run.get("workflowName") or "")
        if rsha != sha.lower():
            continue
        if event not in ALLOWED_EVENTS:
            continue
        if wname != REQUIRED_WORKFLOW_NAME:
            continue
        if _safe_int(run.get("databaseId")) is None:
            return False, f"malformed databaseId in `gh run list` output for {sha[:8]}"
        matching.append(run)

    if not matching:
        return False, f"no required `{REQUIRED_WORKFLOW_NAME}` run found yet for {sha[:8]}"

    # Pick latest run per event type for exact SHA.
    latest_by_event = {}
    for run in matching:
        ev = str(run.get("event") or "")
        rid = _safe_int(run.get("databaseId")) or 0
        prev = latest_by_event.get(ev)
        prev_id = _safe_int(prev.get("databaseId")) or 0 if prev is not None else -1
        if prev is None or rid > prev_id:
            latest_by_event[ev] = run

    not_green = []
    for ev, run in sorted(latest_by_event.items()):
        status = str(run.get("status") or "unknown")
        conclusion = str(run.get("conclusion") or "none")
        rid = run.get("databaseId")
        if status != "completed" or conclusion != "success":
            not_green.append(f"{ev} run #{rid}: status={status}, conclusion={conclusion}")

    if not_green:
        return False, "; ".join(not_green)
    return True, "all required CI runs completed with success"


def evaluate_stop_hook(payload, env=None, which_fn=shutil.which, runner=subprocess.run):
    if env is None:
        env = os.environ
    if not isinstance(payload, dict):
        return _allow()

    # Only guard normal completions; never override user cancel, errors, or budget stops.
    reason = payload.get("terminationReason")
    if reason not in (None, "", "NO_TOOL_CALL"):
        return _allow()

    # Anti-loop guard: allow stop if already continuing from an earlier Stop hook.
    if payload.get("continuationActive") or payload.get("continuation_active"):
        return _allow()
    exec_num = payload.get("executionNum", 0)
    if isinstance(exec_num, int) and exec_num > 0:
        return _allow()

    # Do not interrupt while background tasks are still running.
    if payload.get("fullyIdle") is False:
        return _allow()

    force = str(env.get("EVE_CI_GUARD_FORCE", "")).strip() == "1"
    pushed = force or detect_push_in_transcript(payload.get("transcriptPath"))
    if not pushed:
        return _allow()

    repo_root = _find_repo_root(payload)
    if not repo_root:
        return _continue(
            "A git push was detected, but the repository root could not be resolved to verify CI. "
            "Run `python3 .github/scripts/ci_watch.py` and confirm CI before finishing."
        )

    sha, sha_err = get_head_sha(repo_root, runner=runner)
    if not sha:
        return _continue(
            f"A git push was detected, but HEAD SHA verification failed ({sha_err}). "
            "Run `python3 .github/scripts/ci_watch.py` before finishing, or report BLOCKED with evidence."
        )

    is_green, msg = check_ci_for_sha(repo_root, sha, which_fn=which_fn, runner=runner)
    if is_green:
        return _allow()

    return _continue(
        f"STOP BLOCKED: A git push occurred, but required CI for `{sha}` is not verified green ({msg}). "
        f"Run `python3 .github/scripts/ci_watch.py --sha {sha}` and wait for its final exit code. "
        "If CI fails, diagnose and fix the root cause; if pending, unavailable, or unauthenticated, "
        "report `CI_PENDING` or `BLOCKED` honestly with concrete evidence instead of claiming completion."
    )


def main():
    try:
        raw = sys.stdin.read()
        payload = json.loads(raw) if raw.strip() else {}
        decision = evaluate_stop_hook(payload)
    except Exception:
        # Never crash the Stop hook loop; emit valid protojson allowing stop.
        decision = _allow()
    sys.stdout.write(json.dumps(decision) + "\n")
    sys.stdout.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
