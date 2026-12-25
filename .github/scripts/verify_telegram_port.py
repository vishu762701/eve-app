#!/usr/bin/env python3
"""
Telegram Port Integrity and Fidelity Verifier.
Validates PORT_MANIFEST.json, pinned Telegram upstream source, verbatim byte-identity,
transplanted blocks, and repo coverage gates.
"""

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from eve_ui_checks import (
    CUSTOM_VIEW_SUBCLASS_PATTERN,
    EVE_UI_PACKAGES,
    EVE_UI_ROOT_REL,
    PROGRESS_BAR_PATTERN,
    SHARED_DEBT_PATTERNS,
    SHARED_UI_BAN_PATTERNS,
    is_non_negative_int,
    strip_java_comments as _strip_comments,
)

PINNED_UPSTREAM_REVISION = "21f7d109da6ab3506c9e9577f98c6a38771ab335"
VALID_MODES = {"VERBATIM", "CUT", "SHIM", "COMPOSED", "TRANSPLANT", "NEW", "REFERENCE"}

TELEGRAM_SOURCE_ROOTS = (
    "android/TMessagesProj/src/main/java/org/telegram",
    "android/TMessagesProj_App/src/main/java/org/telegram",
)
ANDROID_JAVA_ROOTS = (
    "android/TMessagesProj/src/main/java",
    "android/TMessagesProj_App/src/main/java",
)

ALLOWED_ADMIN_SUPERCLASSES = {
    "BaseController",
    "BaseFragment",
    "BottomSheet",
    "SimpleBottomSheet",
    "AlertDialog",
    "QRCodeBottomSheet",
    "FrameLayout",
    "LinearLayout",
    "SizeNotifierFrameLayout",
    "RecyclerView.ItemDecoration",
    "RecyclerView.Adapter",
    "RecyclerView.ViewHolder",
    "UItem.UItemFactory",
    "UniversalRecyclerView",
    "RecyclerListView",
    "View",
    "Object",
    "Exception",
}
ALLOWED_EVE_SUPERCLASSES = ALLOWED_ADMIN_SUPERCLASSES

FORBIDDEN_ADMIN_UI_PATTERNS = list(SHARED_UI_BAN_PATTERNS.values())

DEBT_RATCHET_METRICS = (
    (SHARED_DEBT_PATTERNS["gradient_drawable"][1], SHARED_DEBT_PATTERNS["gradient_drawable"][0]),
    (SHARED_DEBT_PATTERNS["hardcoded_hex_color"][1], SHARED_DEBT_PATTERNS["hardcoded_hex_color"][0]),
    ("custom_view_subclass_count", CUSTOM_VIEW_SUBCLASS_PATTERN),
)
PER_PACKAGE_METRIC_KEYS = (
    ("gradient_drawable", "gradient_drawable_count"),
    ("hardcoded_hex_color", "hardcoded_hex_color_count"),
    ("custom_view_subclass", "custom_view_subclass_count"),
)


def compute_sha256(file_path):
    h = hashlib.sha256()
    with open(file_path, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def get_upstream_head(upstream_root):
    # Try git rev-parse first
    try:
        res = subprocess.run(
            ["git", "-C", upstream_root, "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            check=True
        )
        sha = res.stdout.strip()
        if sha:
            return sha
    except Exception:
        pass

    # Fallback to reading .git/HEAD directly
    git_dir = os.path.join(upstream_root, ".git")
    if os.path.isdir(git_dir):
        head_file = os.path.join(git_dir, "HEAD")
        if os.path.isfile(head_file):
            with open(head_file, "r") as f:
                content = f.read().strip()
            if content.startswith("ref: "):
                ref_path = os.path.join(git_dir, content[5:].strip())
                if os.path.isfile(ref_path):
                    with open(ref_path, "r") as rf:
                        return rf.read().strip()
            elif len(content) == 40:
                return content

    # Check for archive metadata or pinned marker
    pinned_marker = os.path.join(upstream_root, ".pinned_revision")
    if os.path.isfile(pinned_marker):
        with open(pinned_marker, "r") as f:
            return f.read().strip()

    return None


def validate_manifest_structure(manifest):
    errors = []
    if not isinstance(manifest, dict):
        return ["Manifest root must be a JSON object"]

    rev = manifest.get("pinned_revision")
    if rev != PINNED_UPSTREAM_REVISION:
        errors.append(
            f"Invalid pinned_revision: expected '{PINNED_UPSTREAM_REVISION}', got '{rev}'"
        )

    files = manifest.get("files")
    if not isinstance(files, list):
        errors.append("'files' field must be a list")
        return errors
    if len(files) == 0:
        errors.append("'files' list cannot be empty")

    seen_paths = set()
    transplant_paths = {}
    for idx, f in enumerate(files):
        if not isinstance(f, dict):
            errors.append(f"File record #{idx} is not an object")
            continue

        path = f.get("path")
        if not path or not isinstance(path, str):
            errors.append(f"File record #{idx} missing valid 'path'")
            continue

        if path.startswith("/") or path.startswith("\\") or ".." in path.split("/"):
            errors.append(f"File record '{path}' contains illegal path traversal")

        if path in seen_paths:
            errors.append(f"Duplicate path in manifest: '{path}'")
        seen_paths.add(path)

        mode = f.get("mode")
        if mode not in VALID_MODES:
            errors.append(f"File '{path}' has unknown mode '{mode}'")

        eve_sha = f.get("eve_sha256")
        if not eve_sha or len(eve_sha) != 64:
            errors.append(f"File '{path}' missing valid 64-char 'eve_sha256'")

        if mode in ("VERBATIM", "CUT", "SHIM", "TRANSPLANT"):
            up_path = f.get("upstream_path")
            if not up_path or not isinstance(up_path, str):
                errors.append(f"File '{path}' (mode {mode}) missing 'upstream_path'")
            elif up_path.startswith("/") or ".." in up_path.split("/"):
                errors.append(f"File '{path}' upstream_path contains illegal traversal")

            up_sha = f.get("upstream_sha256")
            if not up_sha or not isinstance(up_sha, str) or len(up_sha) != 64:
                errors.append(f"File '{path}' (mode {mode}) missing valid 'upstream_sha256'")

            if mode == "TRANSPLANT" and isinstance(up_path, str):
                transplant_paths[path] = up_path
                if not f.get("reason"):
                    errors.append(f"File '{path}' (mode {mode}) missing 'reason'")

            if mode in ("CUT", "SHIM"):
                if not f.get("reason"):
                    errors.append(f"File '{path}' (mode {mode}) missing 'reason'")
                prov_status = f.get("provenance_status")
                if prov_status is not None and prov_status not in ("verified", "unverified"):
                    errors.append(
                        f"File '{path}' (mode {mode}) has invalid provenance_status '{prov_status}'"
                    )
                source_blocks = f.get("source_blocks")
                if prov_status != "unverified":
                    if not isinstance(source_blocks, list) or len(source_blocks) == 0:
                        errors.append(
                            f"File '{path}' (mode {mode}) missing non-empty 'source_blocks' provenance evidence"
                        )
                    else:
                        for sb_idx, sb in enumerate(source_blocks):
                            if not isinstance(sb, dict):
                                errors.append(f"File '{path}' source_blocks[{sb_idx}] is not an object")
                                continue
                            for req in ("upstream_lines", "target_lines", "sha256"):
                                val = sb.get(req)
                                if not val or not isinstance(val, str):
                                    errors.append(
                                        f"File '{path}' source_blocks[{sb_idx}] missing valid '{req}'"
                                    )
                            sb_sha = sb.get("sha256")
                            if isinstance(sb_sha, str) and not re.fullmatch(r"[0-9a-f]{64}", sb_sha):
                                errors.append(
                                    f"File '{path}' source_blocks[{sb_idx}] has invalid 'sha256'"
                                )
        elif mode in ("NEW", "COMPOSED"):
            if not f.get("reason"):
                errors.append(f"File '{path}' (mode {mode}) missing 'reason'")
            if f.get("upstream_path") is not None or f.get("upstream_sha256") is not None or f.get("source_blocks") is not None:
                errors.append(
                    f"File '{path}' (mode {mode}) must remain separate from upstream-derived provenance fields"
                )

    blocks = manifest.get("blocks")
    if not isinstance(blocks, list):
        errors.append("'blocks' field must be a list")
    else:
        if len(blocks) == 0:
            errors.append("'blocks' list cannot be empty")
        block_targets = set()
        for b_idx, b in enumerate(blocks):
            if not isinstance(b, dict):
                errors.append(f"Block #{b_idx} is not an object")
                continue
            for req in ("target_path", "upstream_path", "upstream_lines", "sha256"):
                val = b.get(req)
                if not val or not isinstance(val, str):
                    errors.append(f"Block #{b_idx} missing valid '{req}'")
            if isinstance(b.get("target_path"), str) and isinstance(b.get("upstream_path"), str):
                block_targets.add((b["target_path"], b["upstream_path"]))
        for t_path, u_path in transplant_paths.items():
            if (t_path, u_path) not in block_targets:
                errors.append(
                    f"TRANSPLANT file '{t_path}' missing corresponding block entry for '{u_path}'"
                )

    baseline = manifest.get("ui_purity_baseline")
    if baseline is None or not isinstance(baseline, dict):
        errors.append("Missing or invalid 'ui_purity_baseline' object")
    else:
        for metric, _ in DEBT_RATCHET_METRICS:
            val = baseline.get(metric)
            if not is_non_negative_int(val):
                errors.append(f"ui_purity_baseline.{metric} must be a non-negative integer")
        pb_files = baseline.get("legacy_progress_bar_files", [])
        if not isinstance(pb_files, list) or any(not isinstance(p, str) or not p for p in pb_files):
            errors.append("ui_purity_baseline.legacy_progress_bar_files must be a list of file paths")
        per_package = baseline.get("per_package")
        if per_package is not None:
            if not isinstance(per_package, dict):
                errors.append("ui_purity_baseline.per_package must be an object")
            else:
                for pkg in EVE_UI_PACKAGES:
                    if pkg not in per_package:
                        errors.append(f"ui_purity_baseline.per_package missing package '{pkg}'")
                        continue
                    pkg_limits = per_package[pkg]
                    if not isinstance(pkg_limits, dict):
                        errors.append(f"ui_purity_baseline.per_package.{pkg} must be an object")
                        continue
                    for short_key, _ in PER_PACKAGE_METRIC_KEYS:
                        if short_key not in pkg_limits or not is_non_negative_int(pkg_limits[short_key]):
                            errors.append(
                                f"ui_purity_baseline.per_package.{pkg}.{short_key} must be a non-negative integer"
                            )

    return errors


def verify_manifest_files(repo_root, upstream_root, manifest):
    errors = []
    files = manifest.get("files", [])

    for f in files:
        rel_path = f["path"]
        mode = f["mode"]
        expected_eve_sha = f["eve_sha256"]
        local_path = os.path.join(repo_root, rel_path)

        if not os.path.isfile(local_path):
            errors.append(f"Target file does not exist: '{rel_path}'")
            continue

        actual_eve_sha = compute_sha256(local_path)
        if actual_eve_sha != expected_eve_sha:
            errors.append(
                f"Target file hash mismatch on '{rel_path}': "
                f"actual={actual_eve_sha}, expected={expected_eve_sha}"
            )

        if mode in ("NEW", "COMPOSED"):
            continue

        up_rel = f.get("upstream_path")
        expected_up_sha = f.get("upstream_sha256")
        if not up_rel or not expected_up_sha:
            errors.append(
                f"File '{rel_path}' (mode {mode}) missing upstream reference ('upstream_path' / 'upstream_sha256')"
            )
            continue
        up_abs = os.path.join(upstream_root, up_rel)

        if not os.path.isfile(up_abs):
            errors.append(
                f"Upstream file does not exist: '{up_rel}' (referenced by '{rel_path}')"
            )
            continue

        actual_up_sha = compute_sha256(up_abs)
        if actual_up_sha != expected_up_sha:
            errors.append(
                f"Upstream file hash mismatch on '{up_rel}': "
                f"actual={actual_up_sha}, expected={expected_up_sha}"
            )

        if mode == "VERBATIM":
            if actual_eve_sha != actual_up_sha:
                errors.append(
                    f"VERBATIM file is not byte-identical to upstream: '{rel_path}'"
                )
            if expected_eve_sha != expected_up_sha:
                errors.append(
                    f"VERBATIM manifest record hashes differ for '{rel_path}'"
                )

        elif mode in ("CUT", "SHIM", "TRANSPLANT"):
            if actual_eve_sha == actual_up_sha:
                errors.append(
                    f"File labeled as '{mode}' is byte-identical to upstream (should be VERBATIM): '{rel_path}'"
                )
            if mode in ("CUT", "SHIM"):
                if f.get("provenance_status") == "unverified":
                    errors.append(
                        f"Unverified source provenance for {mode} file '{rel_path}': cannot accept unmapped file"
                    )
                elif not isinstance(f.get("source_blocks"), list) or len(f.get("source_blocks")) == 0:
                    errors.append(
                        f"{mode} file '{rel_path}' lacks 'source_blocks' evidence (hash difference alone does not prove derivation)"
                    )

    return errors


def _parse_line_range(lines_spec, total_lines):
    """Parse a 1-based inclusive 'start-end' or 'line' spec and validate bounds."""
    if not isinstance(lines_spec, str) or not re.fullmatch(r"\d+(?:-\d+)?", lines_spec):
        return None, f"malformed lines specification: '{lines_spec}'"
    parts = lines_spec.split("-")
    start = int(parts[0])
    end = int(parts[1]) if len(parts) > 1 else start
    if start < 1 or end > total_lines or start > end:
        return None, f"line range out of bounds: {lines_spec} (file has {total_lines} lines)"
    return (start, end), None


def verify_cut_shim_provenance(repo_root, upstream_root, manifest):
    """Verify exact retained upstream source blocks, ranges, hashes, and sufficiency for CUT/SHIM files."""
    errors = []
    for f in manifest.get("files", []):
        if not isinstance(f, dict):
            continue
        mode = f.get("mode")
        if mode not in ("CUT", "SHIM"):
            continue

        rel_path = f.get("path", "<unknown>")
        if f.get("provenance_status") == "unverified":
            errors.append(
                f"Unverified source provenance for {mode} file '{rel_path}': explicit source mapping could not be established"
            )
            continue
        if f.get("provenance_status") not in (None, "verified"):
            errors.append(
                f"{mode} file '{rel_path}' has invalid provenance_status '{f.get('provenance_status')}'"
            )
            continue

        up_rel = f.get("upstream_path")
        if not up_rel or not isinstance(up_rel, str):
            errors.append(f"{mode} file '{rel_path}' missing 'upstream_path'")
            continue

        target_path = os.path.join(repo_root, rel_path)
        up_path = os.path.join(upstream_root, up_rel)
        if not os.path.isfile(target_path):
            errors.append(f"{mode} target file missing: '{rel_path}'")
            continue
        if not os.path.isfile(up_path):
            errors.append(f"{mode} upstream file missing: '{up_rel}' (for '{rel_path}')")
            continue

        source_blocks = f.get("source_blocks")
        if not isinstance(source_blocks, list) or len(source_blocks) == 0:
            errors.append(f"{mode} file '{rel_path}' missing 'source_blocks' provenance evidence")
            continue

        with open(up_path, "rb") as uf:
            u_lines = uf.readlines()
        with open(target_path, "rb") as tf:
            t_lines = tf.readlines()

        target_non_ws = sum(1 for ln in t_lines if ln.strip())
        if target_non_ws == 0:
            errors.append(f"{mode} file '{rel_path}' has no non-whitespace content")
            continue

        min_block_non_ws = min(3, target_non_ws)
        seen_target_ranges = []
        retained_non_ws = 0
        max_block_non_ws = 0
        file_has_error = False

        for sb_idx, sb in enumerate(source_blocks):
            if not isinstance(sb, dict):
                errors.append(f"{mode} '{rel_path}' source_blocks[{sb_idx}] is not an object")
                file_has_error = True
                continue

            u_range, u_err = _parse_line_range(sb.get("upstream_lines"), len(u_lines))
            if u_err:
                errors.append(f"{mode} '{rel_path}' source_blocks[{sb_idx}] upstream {u_err}")
                file_has_error = True
                continue

            t_range, t_err = _parse_line_range(sb.get("target_lines"), len(t_lines))
            if t_err:
                errors.append(f"{mode} '{rel_path}' source_blocks[{sb_idx}] target {t_err}")
                file_has_error = True
                continue

            u_start, u_end = u_range
            t_start, t_end = t_range
            if (u_end - u_start) != (t_end - t_start):
                errors.append(
                    f"{mode} '{rel_path}' source_blocks[{sb_idx}] line count mismatch: "
                    f"upstream {sb['upstream_lines']} vs target {sb['target_lines']}"
                )
                file_has_error = True
                continue

            if any(not (t_end < prev_s or t_start > prev_e) for prev_s, prev_e in seen_target_ranges):
                errors.append(
                    f"{mode} '{rel_path}' source_blocks[{sb_idx}] overlaps earlier target range {sb['target_lines']}"
                )
                file_has_error = True
                continue
            seen_target_ranges.append((t_start, t_end))

            u_bytes = b"".join(u_lines[u_start - 1 : u_end])
            t_bytes = b"".join(t_lines[t_start - 1 : t_end])
            actual_hash = hashlib.sha256(u_bytes).hexdigest()
            expected_hash = sb.get("sha256")
            if actual_hash != expected_hash:
                errors.append(
                    f"{mode} '{rel_path}' source_blocks[{sb_idx}] ({up_rel}:{sb['upstream_lines']}) "
                    f"hash mismatch: actual={actual_hash}, expected={expected_hash}"
                )
                file_has_error = True
                continue

            if t_bytes != u_bytes:
                errors.append(
                    f"{mode} '{rel_path}' source_blocks[{sb_idx}] retained bytes at target:{sb['target_lines']} "
                    f"do not match upstream {up_rel}:{sb['upstream_lines']}"
                )
                file_has_error = True
                continue

            blk_non_ws = sum(1 for ln in u_lines[u_start - 1 : u_end] if ln.strip())
            if blk_non_ws < min_block_non_ws:
                errors.append(
                    f"{mode} '{rel_path}' source_blocks[{sb_idx}] is too trivial ({blk_non_ws} non-whitespace lines < {min_block_non_ws})"
                )
                file_has_error = True
                continue

            retained_non_ws += blk_non_ws
            if blk_non_ws > max_block_non_ws:
                max_block_non_ws = blk_non_ws

        if not file_has_error:
            min_retained = min(5, target_non_ws)
            retained_ratio = retained_non_ws / target_non_ws
            if retained_non_ws < min_retained or max_block_non_ws < min_block_non_ws or retained_ratio < 0.15:
                errors.append(
                    f"{mode} '{rel_path}' fails derivation sufficiency: retained={retained_non_ws}/{target_non_ws} "
                    f"non-whitespace lines ({retained_ratio:.1%}), max_block={max_block_non_ws}"
                )

    return errors


def verify_blocks(repo_root, upstream_root, manifest):
    errors = []
    blocks = manifest.get("blocks", [])

    for idx, b in enumerate(blocks):
        target_path = os.path.join(repo_root, b["target_path"])
        up_path = os.path.join(upstream_root, b["upstream_path"])
        lines_spec = b["upstream_lines"]
        expected_hash = b["sha256"]

        if not os.path.isfile(up_path):
            errors.append(f"Block #{idx} upstream file missing: '{b['upstream_path']}'")
            continue

        if not os.path.isfile(target_path):
            errors.append(f"Block #{idx} target file missing: '{b['target_path']}'")
            continue

        with open(up_path, "rb") as uf:
            ulines = uf.readlines()

        parsed, err = _parse_line_range(lines_spec, len(ulines))
        if err:
            errors.append(f"Block #{idx} {err}")
            continue
        start, end = parsed

        block_bytes = b"".join(ulines[start - 1:end])
        actual_block_hash = hashlib.sha256(block_bytes).hexdigest()

        if actual_block_hash != expected_hash:
            errors.append(
                f"Block #{idx} ({b['upstream_path']}:{lines_spec}) hash mismatch: "
                f"actual={actual_block_hash}, expected={expected_hash}"
            )
            continue

        with open(target_path, "rb") as tf:
            target_bytes = tf.read()

        if block_bytes not in target_bytes:
            errors.append(
                f"Block #{idx} ({b['upstream_path']}:{lines_spec}) not found verbatim in '{b['target_path']}'"
            )

    return errors


def verify_repo_coverage(repo_root, manifest):
    errors = []
    manifest_paths = {
        f["path"].replace("\\", "/")
        for f in manifest.get("files", [])
        if isinstance(f, dict) and isinstance(f.get("path"), str)
    }

    primary_tg_dir = os.path.join(repo_root, TELEGRAM_SOURCE_ROOTS[0])
    if not os.path.isdir(primary_tg_dir):
        errors.append(f"Missing primary Telegram source directory: '{TELEGRAM_SOURCE_ROOTS[0]}'")
        return errors

    # 1. Every file under the actual Android org/telegram source trees must be tracked
    for tg_rel in TELEGRAM_SOURCE_ROOTS:
        org_tg_dir = os.path.join(repo_root, tg_rel)
        if not os.path.isdir(org_tg_dir):
            continue
        for root, _, fnames in os.walk(org_tg_dir):
            for fname in sorted(fnames):
                full_path = os.path.join(root, fname)
                rel_path = os.path.relpath(full_path, repo_root).replace(os.sep, "/")
                if rel_path not in manifest_paths:
                    errors.append(f"Untracked Telegram source file: '{rel_path}'")

    # 2. Every Android Java/Kotlin file outside org/telegram/** importing org.telegram.* must be tracked
    for java_root_rel in ANDROID_JAVA_ROOTS:
        java_root = os.path.join(repo_root, java_root_rel)
        if not os.path.isdir(java_root):
            continue
        tg_prefix = f"{java_root_rel}/org/telegram/"
        for root, _, fnames in os.walk(java_root):
            for fname in sorted(fnames):
                if not (fname.endswith(".java") or fname.endswith(".kt")):
                    continue
                full_path = os.path.join(root, fname)
                rel_path = os.path.relpath(full_path, repo_root).replace(os.sep, "/")
                if rel_path.startswith(tg_prefix):
                    continue
                with open(full_path, "r", encoding="utf-8", errors="ignore") as f:
                    content = f.read()
                if "org.telegram." in content and rel_path not in manifest_paths:
                    errors.append(
                        f"Untracked Android file importing org.telegram: '{rel_path}'"
                    )

    # 3. Verify complete package coverage across all 8 EVE UI packages
    eve_root = os.path.join(repo_root, EVE_UI_ROOT_REL)
    if not os.path.isdir(eve_root):
        errors.append(f"Missing EVE UI root directory: '{EVE_UI_ROOT_REL}'")
        return errors

    for entry in sorted(os.listdir(eve_root)):
        entry_path = os.path.join(eve_root, entry)
        if os.path.isdir(entry_path) and entry not in EVE_UI_PACKAGES:
            errors.append(
                f"Unlisted EVE UI package directory: '{entry}' (expected only {list(EVE_UI_PACKAGES)})"
            )

    for pkg in EVE_UI_PACKAGES:
        pkg_dir = os.path.join(eve_root, pkg)
        if not os.path.isdir(pkg_dir):
            errors.append(f"Missing EVE UI package coverage: '{pkg}' directory not found")
            continue
        pkg_files = []
        for root, _, fnames in os.walk(pkg_dir):
            for fname in sorted(fnames):
                if fname.endswith(".java") or fname.endswith(".kt"):
                    pkg_files.append(os.path.relpath(os.path.join(root, fname), repo_root).replace(os.sep, "/"))
        if not pkg_files:
            errors.append(f"Missing EVE UI package coverage: '{pkg}' contains no source files")
            continue
        tracked_in_pkg = [p for p in pkg_files if p in manifest_paths]
        if len(tracked_in_pkg) != len(pkg_files):
            # Already reported per-file above, keep explicit package summary if zero tracked
            if not tracked_in_pkg:
                errors.append(f"Missing EVE UI package coverage in manifest: '{pkg}'")

    return errors


def measure_eve_ui_debt(repo_root):
    totals = {metric: 0 for metric, _ in DEBT_RATCHET_METRICS}
    progress_bar_files = []
    eve_root = os.path.join(repo_root, EVE_UI_ROOT_REL)
    if not os.path.isdir(eve_root):
        return totals, progress_bar_files

    for pkg in EVE_UI_PACKAGES:
        pkg_dir = os.path.join(eve_root, pkg)
        if not os.path.isdir(pkg_dir):
            continue
        for root, _, fnames in os.walk(pkg_dir):
            for fname in sorted(fnames):
                if not (fname.endswith(".java") or fname.endswith(".kt")):
                    continue
                full_path = os.path.join(root, fname)
                rel_path = os.path.relpath(full_path, repo_root).replace(os.sep, "/")
                with open(full_path, "r", encoding="utf-8", errors="ignore") as f:
                    stripped = _strip_comments(f.read())
                for metric, pat in DEBT_RATCHET_METRICS:
                    totals[metric] += len(re.findall(pat, stripped))
                if re.search(PROGRESS_BAR_PATTERN[0], stripped):
                    progress_bar_files.append(rel_path)

    progress_bar_files.sort()
    return totals, progress_bar_files


def _load_ui_baseline(repo_root, manifest):
    if isinstance(manifest, dict):
        baseline = manifest.get("ui_purity_baseline")
        if not isinstance(baseline, dict):
            return None, "Missing or invalid 'ui_purity_baseline' object in manifest"
        return baseline, None
    manifest_path = os.path.join(repo_root, "PORT_MANIFEST.json")
    if not os.path.isfile(manifest_path):
        return None, f"Missing PORT_MANIFEST.json at '{manifest_path}'"
    try:
        with open(manifest_path, "r", encoding="utf-8") as f:
            loaded = json.load(f)
    except Exception as exc:
        return None, f"Failed to parse PORT_MANIFEST.json: {exc}"
    if not isinstance(loaded, dict):
        return None, "PORT_MANIFEST.json root must be a JSON object"
    baseline = loaded.get("ui_purity_baseline")
    if not isinstance(baseline, dict):
        return None, "Missing or invalid 'ui_purity_baseline' object in PORT_MANIFEST.json"
    return baseline, None


def verify_admin_ui_purity(repo_root, manifest=None):
    errors = []
    eve_root = os.path.join(repo_root, EVE_UI_ROOT_REL)
    if not os.path.isdir(eve_root):
        return [f"Missing required EVE UI source directory: '{EVE_UI_ROOT_REL}'"]

    baseline, base_err = _load_ui_baseline(repo_root, manifest)
    if base_err:
        return [base_err]

    for metric, _ in DEBT_RATCHET_METRICS:
        if metric not in baseline or not is_non_negative_int(baseline[metric]):
            errors.append(
                f"Missing or invalid ui_purity_baseline.{metric} (must be a non-negative integer)"
            )
    pb_raw = baseline.get("legacy_progress_bar_files", [])
    if not isinstance(pb_raw, list) or any(not isinstance(p, str) or not p for p in pb_raw):
        errors.append("ui_purity_baseline.legacy_progress_bar_files must be a list of file paths")
        allowed_pb_files = set()
    else:
        allowed_pb_files = {p.replace("\\", "/") for p in pb_raw}

    per_package = baseline.get("per_package")
    if per_package is not None:
        if not isinstance(per_package, dict):
            errors.append("ui_purity_baseline.per_package must be an object")
        else:
            for pkg in EVE_UI_PACKAGES:
                if pkg not in per_package:
                    errors.append(f"ui_purity_baseline.per_package missing package '{pkg}'")
                    continue
                pkg_limits = per_package[pkg]
                if not isinstance(pkg_limits, dict):
                    errors.append(f"ui_purity_baseline.per_package.{pkg} must be an object")
                    continue
                for short_key, _ in PER_PACKAGE_METRIC_KEYS:
                    if short_key not in pkg_limits or not is_non_negative_int(pkg_limits[short_key]):
                        errors.append(
                            f"ui_purity_baseline.per_package.{pkg}.{short_key} must be a non-negative integer"
                        )
    if errors:
        return errors

    actual_debt = {metric: 0 for metric, _ in DEBT_RATCHET_METRICS}
    actual_per_package = {
        pkg: {short_key: 0 for short_key, _ in PER_PACKAGE_METRIC_KEYS}
        for pkg in EVE_UI_PACKAGES
    }
    actual_pb_files = []
    agg_to_short = {agg: short for short, agg in PER_PACKAGE_METRIC_KEYS}

    for pkg in EVE_UI_PACKAGES:
        pkg_dir = os.path.join(eve_root, pkg)
        if not os.path.isdir(pkg_dir):
            continue
        for root, _, fnames in os.walk(pkg_dir):
            for fname in sorted(fnames):
                if not (fname.endswith(".java") or fname.endswith(".kt")):
                    continue
                full_path = os.path.join(root, fname)
                rel_path = os.path.relpath(full_path, repo_root).replace(os.sep, "/")
                with open(full_path, "r", encoding="utf-8", errors="ignore") as f:
                    stripped = _strip_comments(f.read())

                for m in re.finditer(
                    r"\bclass\s+\w+(?:<[^>]+>)?\s+extends\s+([^\s{<]+)", stripped
                ):
                    superclass = m.group(1)
                    if superclass not in ALLOWED_EVE_SUPERCLASSES:
                        errors.append(
                            f"Disallowed base class '{superclass}' in EVE UI file '{rel_path}'"
                        )

                if fname.endswith(".kt"):
                    for m in re.finditer(
                        r"\bclass\s+\w+(?:\([^)]*\))?\s*:\s*([A-Za-z_][\w.]*)", stripped
                    ):
                        superclass = m.group(1)
                        if superclass not in ALLOWED_EVE_SUPERCLASSES:
                            errors.append(
                                f"Disallowed Kotlin base class '{superclass}' in EVE UI file '{rel_path}'"
                            )

                for pat, label in FORBIDDEN_ADMIN_UI_PATTERNS:
                    if re.search(pat, stripped):
                        errors.append(
                            f"Forbidden non-Telegram UI usage ({label}) in EVE UI file '{rel_path}'"
                        )

                if re.search(PROGRESS_BAR_PATTERN[0], stripped):
                    actual_pb_files.append(rel_path)
                    if rel_path not in allowed_pb_files:
                        errors.append(
                            f"Forbidden non-Telegram UI usage ({PROGRESS_BAR_PATTERN[1]}) in EVE UI file '{rel_path}'"
                        )

                for metric, pat in DEBT_RATCHET_METRICS:
                    hit_count = len(re.findall(pat, stripped))
                    actual_debt[metric] += hit_count
                    actual_per_package[pkg][agg_to_short[metric]] += hit_count

    for metric, _ in DEBT_RATCHET_METRICS:
        limit = baseline[metric]
        if actual_debt[metric] > limit:
            errors.append(
                f"UI debt regression for '{metric}': actual={actual_debt[metric]} > baseline={limit} "
                f"(use Telegram components / Theme.key_* instead)"
            )
    if isinstance(per_package, dict):
        for pkg in EVE_UI_PACKAGES:
            pkg_limits = per_package[pkg]
            for short_key, _ in PER_PACKAGE_METRIC_KEYS:
                actual_val = actual_per_package[pkg][short_key]
                limit_val = pkg_limits[short_key]
                if actual_val > limit_val:
                    errors.append(
                        f"Per-package UI debt regression in '{pkg}' for '{short_key}': "
                        f"actual={actual_val} > baseline={limit_val}"
                    )
    if "legacy_progress_bar_files" in baseline and len(actual_pb_files) > len(allowed_pb_files):
        errors.append(
            f"UI debt regression for 'legacy_progress_bar_files': actual={len(actual_pb_files)} > baseline={len(allowed_pb_files)}"
        )

    return errors


verify_eve_ui_purity = verify_admin_ui_purity


def run_verification(repo_root, upstream_root):
    print("=== Telegram Port Integrity Verifier ===")
    print(f"Repo root:     {repo_root}")
    print(f"Upstream root: {upstream_root}")

    # 1. Pinned revision check
    actual_head = get_upstream_head(upstream_root)
    if not actual_head:
        print(f"ERROR: Cannot determine git HEAD in upstream root '{upstream_root}'.")
        return 1

    if actual_head != PINNED_UPSTREAM_REVISION:
        print(
            f"ERROR: Upstream revision mismatch! Expected '{PINNED_UPSTREAM_REVISION}', got '{actual_head}'."
        )
        return 1
    print(f"✓ Upstream HEAD matches pinned revision: {actual_head}")

    # 2. Manifest load and structure check
    manifest_path = os.path.join(repo_root, "PORT_MANIFEST.json")
    if not os.path.isfile(manifest_path):
        print(f"ERROR: Missing PORT_MANIFEST.json at '{manifest_path}'.")
        return 1

    with open(manifest_path, "r", encoding="utf-8") as f:
        try:
            manifest = json.load(f)
        except json.JSONDecodeError as e:
            print(f"ERROR: PORT_MANIFEST.json is not valid JSON: {e}")
            return 1

    struct_errors = validate_manifest_structure(manifest)
    if struct_errors:
        print(f"ERROR: Manifest schema validation failed with {len(struct_errors)} error(s):")
        for err in struct_errors:
            print(f"  - {err}")
        return 1
    print("✓ Manifest structure and schema valid.")

    # 3. File hash and mode checks
    file_errors = verify_manifest_files(repo_root, upstream_root, manifest)
    if file_errors:
        print(f"ERROR: File integrity checks failed with {len(file_errors)} error(s):")
        for err in file_errors:
            print(f"  - {err}")
        return 1
    print(f"✓ Verified {len(manifest.get('files', []))} manifest files (hashes & modes).")

    # 4. Transplanted blocks check
    block_errors = verify_blocks(repo_root, upstream_root, manifest)
    if block_errors:
        print(f"ERROR: Block verification failed with {len(block_errors)} error(s):")
        for err in block_errors:
            print(f"  - {err}")
        return 1
    print(f"✓ Verified {len(manifest.get('blocks', []))} transplanted blocks byte-identically.")

    # 4b. CUT/SHIM source-block provenance check
    cut_shim_errors = verify_cut_shim_provenance(repo_root, upstream_root, manifest)
    if cut_shim_errors:
        print(f"ERROR: CUT/SHIM provenance verification failed with {len(cut_shim_errors)} error(s):")
        for err in cut_shim_errors:
            print(f"  - {err}")
        return 1
    cut_shim_files = [
        f for f in manifest.get("files", [])
        if isinstance(f, dict) and f.get("mode") in ("CUT", "SHIM")
    ]
    total_source_blocks = sum(len(f.get("source_blocks", [])) for f in cut_shim_files)
    verbatim_count = sum(
        1 for f in manifest.get("files", [])
        if isinstance(f, dict) and f.get("mode") == "VERBATIM"
    )
    transplant_count = sum(
        1 for f in manifest.get("files", [])
        if isinstance(f, dict) and f.get("mode") == "TRANSPLANT"
    )
    print(
        f"✓ Verified CUT/SHIM source-block provenance for {len(cut_shim_files)} files "
        f"({total_source_blocks} retained blocks); total source-derived files verified: "
        f"{verbatim_count + len(cut_shim_files) + transplant_count}."
    )

    # 5. Coverage check
    cov_errors = verify_repo_coverage(repo_root, manifest)
    if cov_errors:
        print(f"ERROR: Repository coverage check failed with {len(cov_errors)} error(s):")
        for err in cov_errors:
            print(f"  - {err}")
        return 1
    print("✓ Complete repository coverage verified (0 unlisted files).")

    # 6. EVE UI Telegram-native purity & debt-ratchet check across all 8 packages
    admin_ui_errors = verify_admin_ui_purity(repo_root, manifest)
    if admin_ui_errors:
        print(f"ERROR: EVE UI purity check failed with {len(admin_ui_errors)} error(s):")
        for err in admin_ui_errors:
            print(f"  - {err}")
        return 1
    print(f"✓ EVE UI purity verified across all {len(EVE_UI_PACKAGES)} packages (Telegram Java components only; 0 regressions).")

    print("\n✓ ALL INTEGRITY GATES PASSED SUCCESSFULLY.")
    return 0


def main():
    parser = argparse.ArgumentParser(
        description="Verify Telegram Port integrity and fidelity against pinned upstream source."
    )
    parser.add_argument(
        "--repo-root",
        default=".",
        help="Path to the EVE repository root (default: current directory)",
    )
    parser.add_argument(
        "--upstream-root",
        required=True,
        help="Path to the pinned Telegram-Android source root",
    )
    args = parser.parse_args()

    repo_root = os.path.abspath(args.repo_root)
    upstream_root = os.path.abspath(args.upstream_root)

    sys.exit(run_verification(repo_root, upstream_root))


if __name__ == "__main__":
    main()
