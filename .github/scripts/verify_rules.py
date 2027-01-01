#!/usr/bin/env python3
"""
EVE static checks. Requires Python 3 and JDK 17+ for Java source parsing.
"""

import argparse
import json
import os
import re
import subprocess
import sys

SKIP_WALK_DIRS = {".git", "node_modules", ".gradle", "build", ".cxx", "__pycache__"}

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from eve_ui_checks import (
    APP_SRC_ROOTS,
    BUILDSRC_PREFIX,
    EVE_UI_ROOT_REL,
    PROGRESS_BAR_PATTERN,
    SHARED_DEBT_PATTERNS,
    SHARED_UI_BAN_PATTERNS,
    is_non_negative_int,
    strip_java_comments as _strip_comments,
)

EVE_UI_REL = EVE_UI_ROOT_REL
CHROME_REL = "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminUiChrome.java"
BASELINE_REL = ".github/rules_baseline.json"

UI_BAN_PATTERNS = {
    "xml_setContentView": SHARED_UI_BAN_PATTERNS["xml_setContentView"][0],
    "xml_r_layout": SHARED_UI_BAN_PATTERNS["xml_r_layout"][0],
    "xml_layout_inflater": SHARED_UI_BAN_PATTERNS["xml_layout_inflater"][0],
    "xml_binding": SHARED_UI_BAN_PATTERNS["xml_binding"][0],
    "compose": SHARED_UI_BAN_PATTERNS["compose"][0],
    "material": SHARED_UI_BAN_PATTERNS["material"][0],
    "appcompat_constraint": SHARED_UI_BAN_PATTERNS["appcompat_constraint"][0],
    "widget_checkbox": SHARED_UI_BAN_PATTERNS["widget_checkbox"][0],
    "widget_switch": r"\bandroid\.widget\.Switch\b",
    "widget_radiobutton": r"\bandroid\.widget\.RadioButton\b",
    "widget_button": r"\bandroid\.widget\.Button\b",
    "widget_spinner": r"\bandroid\.widget\.Spinner\b",
    "widget_seekbar": r"\bandroid\.widget\.SeekBar\b",
    "widget_progressbar": PROGRESS_BAR_PATTERN[0],
    "widget_listview": r"\bandroid\.widget\.ListView\b",
    "widget_toast": r"\bandroid\.widget\.Toast\b|\bToast\.makeText\b",
    "menu_refresh": r"\bMENU_REFRESH\b",
    "color_parse_color": r"\bColor\.parseColor\s*\(",
    "hardcoded_hex_color": SHARED_DEBT_PATTERNS["hardcoded_hex_color"][0],
    "gradient_drawable": SHARED_DEBT_PATTERNS["gradient_drawable"][0],
}

SECRET_PATTERNS = {
    "google_api_key": re.compile(r"AIza[0-9A-Za-z_-]{35}"),
    "github_pat": re.compile(r"ghp_[0-9A-Za-z]{36}"),
    "private_key": re.compile(
        r"-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----[\s\r\n]+[A-Za-z0-9+/=]{20,}"
    ),
    "service_account_json": re.compile(r'"type"\s*:\s*"service_account"'),
}


RAW_VIEW_PAGER_ALLOWLIST = {
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminUiChrome.java": 1,
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminExamDetailFragment.java": 1,
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamTestsFragment.java": 1,
}
CLIP_CHILDREN_TRUE_ALLOWLIST = {
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminUiChrome.java": 1,
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminExamDetailFragment.java": 1,
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveExamTestsFragment.java": 1,
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveHomeBannerCarouselView.java": 1,
    "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveInAppPdfViewerFragment.java": 2,
}
# The existing PDF viewport and banner crop content inside their own bounds.
CLIP_PADDING_LIMITS = {
    f"{EVE_UI_REL}/exams/EveInAppPdfViewerFragment.java": 2,
    f"{EVE_UI_REL}/exams/EveHomeBannerCarouselView.java": 1,
}
_RAW_VIEW_PAGER_RE = re.compile(r"\b(?:new|extends)\s+ViewPagerFixed\b(?!\.)")
_CLIP_CHILDREN_TRUE_RE = re.compile(r"\bsetClipChildren\s*\(\s*true\s*\)")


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


def check_ui_bans(repo_root, baseline=None, **_kwargs):
    errors = []
    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return base_errs
    if not isinstance(baseline, dict):
        return [f"Baseline '{BASELINE_REL}' must be a JSON object"]

    limits = baseline.get("ui_bans")
    if not isinstance(limits, dict):
        return [f"Missing or invalid 'ui_bans' object in '{BASELINE_REL}'"]

    required_metrics = ("kotlin_files",) + tuple(UI_BAN_PATTERNS.keys())
    invalid_limit = False
    for metric in required_metrics:
        if metric not in limits:
            errors.append(f"Missing required baseline metric 'ui_bans.{metric}'")
            invalid_limit = True
        elif not is_non_negative_int(limits[metric]):
            errors.append(
                f"Invalid baseline ui_bans.{metric} value (must be a non-negative integer)"
            )
            invalid_limit = True
    if invalid_limit:
        return errors

    eve_dir = os.path.join(repo_root, EVE_UI_REL)
    if not os.path.isdir(eve_dir):
        return [f"Missing required EVE UI source directory: '{EVE_UI_REL}'"]

    counts = {metric: 0 for metric in required_metrics}
    # Scan both Android app modules & all source variants for prohibited Kotlin app sources (buildSrc allowed).
    for src_root_rel in APP_SRC_ROOTS:
        src_root_dir = os.path.join(repo_root, src_root_rel)
        if not os.path.isdir(src_root_dir):
            continue
        for root, dirs, files in os.walk(src_root_dir):
            dirs[:] = sorted(d for d in dirs if d not in ("build", ".cxx"))
            for fn in sorted(files):
                if fn.endswith((".kt", ".kts")):
                    rel = os.path.relpath(os.path.join(root, fn), repo_root).replace(os.sep, "/")
                    if not rel.startswith(BUILDSRC_PREFIX):
                        counts["kotlin_files"] += 1

    for root, _, files in os.walk(eve_dir):
        for fn in sorted(files):
            full = os.path.join(root, fn)
            if fn.endswith(".kt"):
                # Already counted if under APP_SRC_ROOTS; avoid double counting.
                continue
            if not fn.endswith(".java"):
                continue
            with open(full, "r", encoding="utf-8", errors="ignore") as f:
                stripped = _strip_comments(f.read())
            for key, pat in UI_BAN_PATTERNS.items():
                counts[key] += len(re.findall(pat, stripped))

    for metric, actual in sorted(counts.items()):
        limit = limits[metric]
        if actual > limit:
            errors.append(
                f"UI ban regression for '{metric}': actual={actual} > baseline={limit}"
            )
    return errors


def check_secrets(repo_root, baseline=None, **_kwargs):
    errors = []
    if baseline is None:
        baseline, base_errs = _load_baseline(repo_root)
        if base_errs:
            return base_errs
    if not isinstance(baseline, dict):
        return [f"Baseline '{BASELINE_REL}' must be a JSON object"]

    sec = baseline.get("secrets")
    if not isinstance(sec, dict):
        return [f"Missing or invalid 'secrets' object in '{BASELINE_REL}'"]
    allowlisted = sec.get("allowlisted_counts")
    if not isinstance(allowlisted, dict):
        return [f"Missing or invalid 'secrets.allowlisted_counts' object in '{BASELINE_REL}'"]

    for rel_key, file_limits in allowlisted.items():
        if not isinstance(file_limits, dict):
            errors.append(
                f"Invalid secret allowlist entry for '{rel_key}': must be an object"
            )
            continue
        for pat_name, lim in file_limits.items():
            if not is_non_negative_int(lim):
                errors.append(
                    f"Invalid secret allowlist count for '{rel_key}.{pat_name}': must be a non-negative integer"
                )
    if errors:
        return errors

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
        file_limits = allowlisted.get(rel, {})
        for name, pat in SECRET_PATTERNS.items():
            actual = len(pat.findall(text))
            limit = file_limits.get(name, 0)
            if actual > limit:
                errors.append(
                    f"Secret pattern '{name}' in '{rel}': actual={actual} > allowlisted={limit}"
                )
    return errors


def _extract_method_body(code, signature_regex):
    """Return brace-balanced body (excluding outer braces) for the first method match."""
    match = re.search(signature_regex, code)
    if not match:
        return None
    brace_start = code.find("{", match.end() - 1)
    if brace_start < 0:
        return None
    depth = 0
    for idx in range(brace_start, len(code)):
        ch = code[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return code[brace_start + 1 : idx]
    return None


def _check_set_list_view_params_not_overwritten(chrome_code, path=CHROME_REL):
    """Fail if setListViewParams(target, ...) is followed in the same block by addView(target, LayoutHelper.createFrame(...))."""
    errors = []
    call_pat = re.compile(r"BaseFragmentSimpleGlass\.setListViewParams\s*\(\s*([A-Za-z_]\w*)\s*,")
    for m in call_pat.finditer(chrome_code):
        target = m.group(1)
        depth = 0
        pos = m.end()
        tail_chars = []
        while pos < len(chrome_code):
            ch = chrome_code[pos]
            if ch == "{":
                depth += 1
            elif ch == "}":
                if depth == 0:
                    break
                depth -= 1
            elif depth == 0:
                tail_chars.append(ch)
            pos += 1
        same_block_tail = "".join(tail_chars)
        add_pat = re.compile(
            rf"\.addView\s*\(\s*{re.escape(target)}\s*,\s*[^;]*LayoutHelper\.createFrame\s*\("
        )
        if add_pat.search(same_block_tail):
            errors.append(
                f"{path}: BaseFragmentSimpleGlass.setListViewParams({target}, ...) "
                f"is overwritten by a later addView({target}, LayoutHelper.createFrame(...))"
            )
    return errors


def check_telegram_ui_parity(repo_root, **_kwargs):
    errors = []
    eve_dir = os.path.join(repo_root, EVE_UI_REL)
    if os.path.isdir(eve_dir):
        for root, _, files in os.walk(eve_dir):
            for fn in sorted(files):
                if not fn.endswith(".java"):
                    continue
                full = os.path.join(root, fn)
                rel = os.path.relpath(full, repo_root).replace(os.sep, "/")
                with open(full, "r", encoding="utf-8", errors="ignore") as f:
                    stripped = _strip_comments(f.read())
                if "createSoftTopFadeFallbackDrawable" in stripped:
                    errors.append(
                        f"Forbidden top-fade fallback 'createSoftTopFadeFallbackDrawable' in '{rel}'"
                    )
                if "setListViewParams" in stripped:
                    errors.extend(_check_set_list_view_params_not_overwritten(stripped, rel))
                padding = len(re.findall(r"\bsetClipToPadding\s*\(\s*true\s*\)", stripped))
                if padding > CLIP_PADDING_LIMITS.get(rel, 0):
                    errors.append(f"{rel}: setClipToPadding(true) exceeds the existing crop exceptions")
                vp_count = len(_RAW_VIEW_PAGER_RE.findall(stripped))
                vp_limit = RAW_VIEW_PAGER_ALLOWLIST.get(rel, 0)
                if vp_count > vp_limit:
                    errors.append(
                        f"Raw ViewPagerFixed ratchet exceeded in '{rel}': actual={vp_count} > allowed={vp_limit}"
                    )
                cc_count = len(_CLIP_CHILDREN_TRUE_RE.findall(stripped))
                cc_limit = CLIP_CHILDREN_TRUE_ALLOWLIST.get(rel, 0)
                if cc_count > cc_limit:
                    errors.append(
                        f"setClipChildren(true) ratchet exceeded in '{rel}': actual={cc_count} > allowed={cc_limit}"
                    )
                if rel != CHROME_REL and "EveAdminUiChrome.attachViewPagerTabs(" in stripped:
                    body = _extract_method_body(
                        stripped,
                        r"\bRecyclerListView\s+getListViewForSimpleGlass\s*\(\s*\)\s*\{",
                    )
                    if body is None:
                        errors.append(
                            f"Tabbed fragment '{rel}' calls attachViewPagerTabs() but is missing getListViewForSimpleGlass()"
                        )
                    elif re.sub(r"\s+", " ", body).strip() != "return null;":
                        errors.append(
                            f"Tabbed fragment '{rel}' calls attachViewPagerTabs() so getListViewForSimpleGlass() must return null"
                        )

    chrome_path = os.path.join(repo_root, CHROME_REL)
    if os.path.isfile(chrome_path):
        with open(chrome_path, "r", encoding="utf-8", errors="ignore") as f:
            chrome_stripped = _strip_comments(f.read())
        if re.search(r"\bLinearGradient\b", chrome_stripped):
            errors.append(
                f"Forbidden 'LinearGradient' top-fade fallback found in '{CHROME_REL}'"
            )

        attach_body = _extract_method_body(
            chrome_stripped,
            r"\bPagerTabs\s+attachViewPagerTabs\s*\(",
        )
        if attach_body is not None:
            for m in re.finditer(r"\bpageList\.setBackgroundColor\s*\(([^)]*)\)", attach_body):
                arg = m.group(1).strip()
                if arg not in ("Color.TRANSPARENT", "0"):
                    errors.append(
                        f"Opaque pageList.setBackgroundColor({arg}) forbidden inside {CHROME_REL}:attachViewPagerTabs()"
                    )
    return errors


def check_ui_thread(repo_root, **_kwargs):
    directory = os.path.join(repo_root, EVE_UI_REL)
    if not os.path.isdir(directory):
        return [f"Missing source directory: {directory}"]
    try:
        result = subprocess.run(
            ["java", os.path.join(_SCRIPT_DIR, "UiThreadCheck.java"), directory],
            capture_output=True, text=True, timeout=120,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        return [f"Unable to run Java UI check (requires JDK 17+): {exc}"]
    if result.returncode:
        return [f"Java UI check failed: {result.stderr[:1000]}"]
    return result.stdout.splitlines()


def compare_limits(previous, current):
    """A change must not allow more violations by editing its own limits."""
    errors = []
    for key, limit in previous["ui_bans"].items():
        if key not in current["ui_bans"] or current["ui_bans"][key] > limit:
            errors.append(f"Removed or raised UI limit: {key}")
    old = previous["secrets"]["allowlisted_counts"]
    for path, limits in current["secrets"]["allowlisted_counts"].items():
        for key, limit in limits.items():
            if limit > old.get(path, {}).get(key, 0):
                errors.append(f"Raised credential exception count: {path} ({key})")
    return errors


def check_baseline(repo_root, baseline, base_sha=None, allow_dirty_head_base=False, **_kwargs):
    in_git = os.path.exists(os.path.join(repo_root, ".git"))
    if not base_sha:
        if not in_git:
            return []
        return ["Missing comparison base SHA (pass --base-sha <40-hex-commit>; implicit HEAD self-comparison is refused)."]
    if not re.fullmatch("[0-9a-f]{40}", base_sha) or base_sha == "0" * 40:
        return ["Invalid baseline commit"]
    if in_git:
        exists_proc = subprocess.run(["git", "-C", repo_root, "cat-file", "-t", base_sha], capture_output=True, text=True)
        obj_type = exists_proc.stdout.strip() if exists_proc.returncode == 0 else ""
        if obj_type not in ("commit", "tree"):
            return [f"Comparison base SHA '{base_sha}' is not an available commit/tree object"]
        head_proc = subprocess.run(["git", "-C", repo_root, "rev-parse", "HEAD"], capture_output=True, text=True)
        head_sha = head_proc.stdout.strip() if head_proc.returncode == 0 else ""
        if head_sha and base_sha == head_sha:
            if not allow_dirty_head_base:
                return [f"Self-referencing comparison base refused: base_sha == HEAD ({head_sha})"]
            wt = subprocess.run(["git", "-C", repo_root, "status", "--porcelain", "-u"], capture_output=True, text=True)
            if wt.returncode != 0 or not wt.stdout.strip():
                return [f"Self-referencing comparison base refused: working tree is clean at HEAD ({head_sha})"]
        elif head_sha and obj_type == "commit":
            anc = subprocess.run(["git", "-C", repo_root, "merge-base", "--is-ancestor", base_sha, head_sha], capture_output=True, text=True)
            if anc.returncode != 0:
                return [f"Invalid ancestry: base_sha '{base_sha}' is not an ancestor of HEAD '{head_sha}'"]
    prior = subprocess.run(["git", "-C", repo_root, "show", f"{base_sha}:{BASELINE_REL}"],
                           capture_output=True, text=True)
    if prior.returncode:
        return [f"Cannot read baseline at {base_sha}"]
    return compare_limits(json.loads(prior.stdout), baseline)


CHECKS = {
    "baseline": check_baseline,
    "ui_thread": check_ui_thread,
    "ui_bans": check_ui_bans,
    "secrets": check_secrets,
    "telegram_ui_parity": check_telegram_ui_parity,
}


def run_verification(repo_root, base_sha=None, allow_dirty_head_base=False):
    print("=== EVE Rules Verifier ===")
    print(f"Repo root: {repo_root}")

    baseline, base_errs = _load_baseline(repo_root)
    if base_errs:
        for err in base_errs:
            print(f"ERROR: {err}")
        return 1

    all_errors = []
    for name, fn in CHECKS.items():
        errs = fn(repo_root=repo_root, baseline=baseline, base_sha=base_sha, allow_dirty_head_base=allow_dirty_head_base)
        if errs:
            print(f"FAIL [{name}]: {len(errs)} error(s)")
            for err in errs:
                print(f"  - {err}")
            all_errors.extend(errs)
        else:
            print(f"PASS [{name}]")

    if all_errors:
        print(f"\nRULES VERIFICATION FAILED ({len(all_errors)} error(s)).")
        return 1

    print(f"\nALL {len(CHECKS)} RULE CHECKS PASSED.")
    return 0


def main():
    parser = argparse.ArgumentParser(description="Verify EVE engineering rules.")
    parser.add_argument("--repo-root", default=".", help="Path to EVE repository root")
    parser.add_argument("--base-sha", help="Compare allowed counts against the pre-change commit")
    parser.add_argument("--allow-dirty-head-base", action="store_true", help="MODE 2 local-only: allow base_sha == HEAD strictly when working tree has uncommitted or untracked changes")
    args = parser.parse_args()

    repo_root = os.path.abspath(args.repo_root)
    sys.exit(run_verification(repo_root, args.base_sha, allow_dirty_head_base=args.allow_dirty_head_base))


if __name__ == "__main__":
    main()
