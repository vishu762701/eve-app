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

PINNED_UPSTREAM_REVISION = "21f7d109da6ab3506c9e9577f98c6a38771ab335"
VALID_MODES = {"VERBATIM", "CUT", "SHIM", "COMPOSED", "TRANSPLANT", "NEW", "REFERENCE"}

EVE_UI_ROOT_REL = "android/TMessagesProj/src/main/java/org/telegram/ui/eve"
EVE_UI_PACKAGES = ("admin", "auth", "exams", "media", "notifications", "polls", "premium", "rooms")
TELEGRAM_SOURCE_ROOTS = (
    "android/TMessagesProj/src/main/java/org/telegram",
    "android/TMessagesProj_App/src/main/java/org/telegram",
)
ANDROID_JAVA_ROOTS = (
    "android/TMessagesProj/src/main/java",
    "android/TMessagesProj_App/src/main/java",
)

ALLOWED_ADMIN_SUPERCLASSES = {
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

FORBIDDEN_ADMIN_UI_PATTERNS = [
    (r"\bsetContentView\s*\(", "XML setContentView"),
    (r"(?<!android\.)\bR\.layout\.", "XML R.layout reference"),
    (r"\bLayoutInflater\b", "XML LayoutInflater"),
    (r"\bDataBindingUtil\b|\bViewBinding\b", "XML DataBinding/ViewBinding"),
    (r"@Composable\b|\bComposeView\b|androidx\.compose\.", "Jetpack Compose"),
    (r"com\.google\.android\.material\.", "Material Components"),
    (r"android\.widget\.CheckBox\b", "android.widget.CheckBox"),
    (r"androidx\.appcompat\.|androidx\.constraintlayout\.", "AppCompat/ConstraintLayout"),
]
PROGRESS_BAR_PATTERN = (r"android\.widget\.ProgressBar\b", "android.widget.ProgressBar")

DEBT_RATCHET_METRICS = (
    ("gradient_drawable_count", r"\bGradientDrawable\b"),
    ("hardcoded_hex_color_count", r"\b0x[Ff][Ff][0-9A-Fa-f]{6}\b"),
    ("custom_view_subclass_count", r"\bclass\s+\w+(?:<[^>]+>)?\s+extends\s+(?:View|LinearLayout|FrameLayout|SizeNotifierFrameLayout)\b"),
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

        if mode in ("VERBATIM", "CUT", "TRANSPLANT") or (mode == "SHIM" and f.get("upstream_path")):
            up_path = f.get("upstream_path")
            if not up_path or not isinstance(up_path, str):
                errors.append(f"File '{path}' (mode {mode}) missing 'upstream_path'")
            elif up_path.startswith("/") or ".." in up_path.split("/"):
                errors.append(f"File '{path}' upstream_path contains illegal traversal")

            up_sha = f.get("upstream_sha256")
            if not up_sha or len(up_sha) != 64:
                errors.append(f"File '{path}' (mode {mode}) missing valid 'upstream_sha256'")

            if mode == "TRANSPLANT" and isinstance(up_path, str):
                transplant_paths[path] = up_path
                if not f.get("reason"):
                    errors.append(f"File '{path}' (mode {mode}) missing 'reason'")
        elif mode in ("NEW", "COMPOSED") or (mode == "SHIM" and not f.get("upstream_path")):
            if not f.get("reason"):
                errors.append(f"File '{path}' (mode {mode}) missing 'reason'")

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
    if baseline is not None:
        if not isinstance(baseline, dict):
            errors.append("'ui_purity_baseline' field must be an object")
        else:
            for metric, _ in DEBT_RATCHET_METRICS:
                val = baseline.get(metric)
                if not isinstance(val, int) or isinstance(val, bool) or val < 0:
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

        if mode in ("NEW", "COMPOSED") or not f.get("upstream_path"):
            continue

        up_rel = f["upstream_path"]
        expected_up_sha = f["upstream_sha256"]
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
            # Verify difference exists and is recorded
            if actual_eve_sha == actual_up_sha:
                errors.append(
                    f"File labeled as '{mode}' is byte-identical to upstream (should be VERBATIM): '{rel_path}'"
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

        try:
            parts = lines_spec.split("-")
            start = int(parts[0])
            end = int(parts[1]) if len(parts) > 1 else start
        except ValueError:
            errors.append(f"Block #{idx} malformed lines specification: '{lines_spec}'")
            continue

        with open(up_path, "rb") as uf:
            ulines = uf.readlines()

        if start < 1 or end > len(ulines) or start > end:
            errors.append(
                f"Block #{idx} line range out of bounds: {lines_spec} (file has {len(ulines)} lines)"
            )
            continue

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


def _strip_comments(raw):
    stripped = re.sub(r"/\*.*?\*/", "", raw, flags=re.S)
    return re.sub(r"//.*", "", stripped)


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
        return manifest.get("ui_purity_baseline")
    manifest_path = os.path.join(repo_root, "PORT_MANIFEST.json")
    if os.path.isfile(manifest_path):
        try:
            with open(manifest_path, "r", encoding="utf-8") as f:
                loaded = json.load(f)
            if isinstance(loaded, dict):
                return loaded.get("ui_purity_baseline")
        except Exception:
            return None
    return None


def verify_admin_ui_purity(repo_root, manifest=None):
    errors = []
    eve_root = os.path.join(repo_root, EVE_UI_ROOT_REL)
    if not os.path.isdir(eve_root):
        return errors

    baseline = _load_ui_baseline(repo_root, manifest)
    allowed_pb_files = set()
    if isinstance(baseline, dict) and isinstance(baseline.get("legacy_progress_bar_files"), list):
        allowed_pb_files = {p.replace("\\", "/") for p in baseline.get("legacy_progress_bar_files", [])}

    actual_debt = {metric: 0 for metric, _ in DEBT_RATCHET_METRICS}
    actual_pb_files = []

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
                    actual_debt[metric] += len(re.findall(pat, stripped))

    if isinstance(baseline, dict):
        for metric, _ in DEBT_RATCHET_METRICS:
            if metric in baseline and isinstance(baseline[metric], int):
                limit = baseline[metric]
                if actual_debt[metric] > limit:
                    errors.append(
                        f"UI debt regression for '{metric}': actual={actual_debt[metric]} > baseline={limit} "
                        f"(use Telegram components / Theme.key_* instead)"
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
