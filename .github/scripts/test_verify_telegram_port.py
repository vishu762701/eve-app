#!/usr/bin/env python3
"""
Unit tests for verify_telegram_port.py.
Exercises every failure mode using temporary file fixtures without network access.
"""

import hashlib
import json
import os
import shutil
import tempfile
import unittest

from verify_telegram_port import (
    EVE_UI_PACKAGES,
    EVE_UI_ROOT_REL,
    PINNED_UPSTREAM_REVISION,
    measure_eve_ui_debt,
    run_verification,
    validate_manifest_structure,
    verify_admin_ui_purity,
    verify_blocks,
    verify_cut_shim_provenance,
    verify_manifest_files,
    verify_repo_coverage,
)


def sha256_text(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


class TestTelegramPortVerifier(unittest.TestCase):

    def setUp(self):
        self.test_dir = tempfile.mkdtemp()
        self.repo_root = os.path.join(self.test_dir, "repo")
        self.upstream_root = os.path.join(self.test_dir, "upstream")
        os.makedirs(self.repo_root)
        os.makedirs(self.upstream_root)

        # Initialize mock upstream git head
        git_dir = os.path.join(self.upstream_root, ".git")
        os.makedirs(git_dir)
        with open(os.path.join(git_dir, "HEAD"), "w") as f:
            f.write(PINNED_UPSTREAM_REVISION + "\n")

        # Actual Android module path fixtures
        self.up_file_rel = "TMessagesProj/src/main/java/org/telegram/Sample.java"
        self.repo_file_rel = "android/TMessagesProj/src/main/java/org/telegram/Sample.java"

        up_file_abs = os.path.join(self.upstream_root, self.up_file_rel)
        os.makedirs(os.path.dirname(up_file_abs), exist_ok=True)
        self.sample_content = (
            "package org.telegram;\n"
            "public class Sample {\n"
            "    public static final int CONSTANT = 42;\n"
            "}\n"
        )
        with open(up_file_abs, "w", encoding="utf-8") as f:
            f.write(self.sample_content)

        repo_file_abs = os.path.join(self.repo_root, self.repo_file_rel)
        os.makedirs(os.path.dirname(repo_file_abs), exist_ok=True)
        with open(repo_file_abs, "w", encoding="utf-8") as f:
            f.write(self.sample_content)

        self.sample_hash = sha256_text(self.sample_content)

        # Standard block fixture
        block_bytes = "    public static final int CONSTANT = 42;\n".encode("utf-8")
        self.block_hash = hashlib.sha256(block_bytes).hexdigest()

        manifest_files = [
            {
                "path": self.repo_file_rel,
                "upstream_path": self.up_file_rel,
                "upstream_sha256": self.sample_hash,
                "mode": "VERBATIM",
                "eve_sha256": self.sample_hash,
            }
        ]

        # Populate all 8 EVE UI packages so baseline fixture satisfies full package coverage
        for pkg in EVE_UI_PACKAGES:
            pkg_file_rel = f"{EVE_UI_ROOT_REL}/{pkg}/Sample_{pkg}_Fragment.java"
            pkg_content = (
                f"package org.telegram.ui.eve.{pkg};\n"
                f"public class Sample_{pkg}_Fragment extends BaseFragment {{}}\n"
            )
            self._write_eve_ui_file(pkg, f"Sample_{pkg}_Fragment.java", pkg_content)
            manifest_files.append(
                {
                    "path": pkg_file_rel,
                    "upstream_path": None,
                    "upstream_sha256": None,
                    "mode": "COMPOSED",
                    "reason": f"EVE {pkg} fragment",
                    "eve_sha256": sha256_text(pkg_content),
                }
            )

        self.valid_manifest = {
            "pinned_revision": PINNED_UPSTREAM_REVISION,
            "schema_version": 2,
            "ui_purity_baseline": {
                "gradient_drawable_count": 0,
                "hardcoded_hex_color_count": 0,
                "custom_view_subclass_count": 0,
                "legacy_progress_bar_files": [],
                "per_package": {
                    pkg: {
                        "gradient_drawable": 0,
                        "hardcoded_hex_color": 0,
                        "custom_view_subclass": 0,
                    }
                    for pkg in EVE_UI_PACKAGES
                },
            },
            "files": manifest_files,
            "blocks": [
                {
                    "target_path": self.repo_file_rel,
                    "upstream_path": self.up_file_rel,
                    "upstream_lines": "3-3",
                    "sha256": self.block_hash,
                }
            ],
        }

        with open(os.path.join(self.repo_root, "PORT_MANIFEST.json"), "w", encoding="utf-8") as f:
            json.dump(self.valid_manifest, f)

    def tearDown(self):
        shutil.rmtree(self.test_dir)

    def _write_admin_ui_file(self, rel_name, content):
        return self._write_eve_ui_file("admin", rel_name, content)

    def _write_eve_ui_file(self, pkg, rel_name, content):
        target = os.path.join(self.repo_root, EVE_UI_ROOT_REL, pkg, rel_name)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as f:
            f.write(content)
        return target

    def test_valid_manifest_and_files_pass(self):
        code = run_verification(self.repo_root, self.upstream_root)
        self.assertEqual(code, 0)

    def test_wrong_upstream_revision_fails(self):
        with open(os.path.join(self.upstream_root, ".git", "HEAD"), "w") as f:
            f.write("0000000000000000000000000000000000000000\n")
        code = run_verification(self.repo_root, self.upstream_root)
        self.assertNotEqual(code, 0)

    def test_empty_files_or_blocks_fail_validation(self):
        no_files = json.loads(json.dumps(self.valid_manifest))
        no_files["files"] = []
        self.assertTrue(any("cannot be empty" in e for e in validate_manifest_structure(no_files)))

        no_blocks = json.loads(json.dumps(self.valid_manifest))
        no_blocks["blocks"] = []
        self.assertTrue(any("cannot be empty" in e for e in validate_manifest_structure(no_blocks)))

    def test_missing_upstream_file_fails(self):
        os.remove(os.path.join(self.upstream_root, self.up_file_rel))
        errors = verify_manifest_files(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("Upstream file does not exist" in e for e in errors))

    def test_missing_target_file_fails(self):
        os.remove(os.path.join(self.repo_root, self.repo_file_rel))
        errors = verify_manifest_files(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("Target file does not exist" in e for e in errors))

    def test_modified_verbatim_file_fails(self):
        with open(os.path.join(self.repo_root, self.repo_file_rel), "a") as f:
            f.write("// modified\n")
        errors = verify_manifest_files(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("hash mismatch" in e for e in errors))

    def test_stale_eve_or_upstream_sha_fails(self):
        bad_manifest = json.loads(json.dumps(self.valid_manifest))
        bad_manifest["files"][0]["eve_sha256"] = "a" * 64
        errors = verify_manifest_files(self.repo_root, self.upstream_root, bad_manifest)
        self.assertTrue(any("Target file hash mismatch" in e for e in errors))

        bad_up_manifest = json.loads(json.dumps(self.valid_manifest))
        bad_up_manifest["files"][0]["upstream_sha256"] = "b" * 64
        errors = verify_manifest_files(self.repo_root, self.upstream_root, bad_up_manifest)
        self.assertTrue(any("Upstream file hash mismatch" in e for e in errors))

    def test_wrong_source_line_range_or_hash_fails(self):
        bad_manifest = json.loads(json.dumps(self.valid_manifest))
        bad_manifest["blocks"][0]["upstream_lines"] = "99-100"
        errors = verify_blocks(self.repo_root, self.upstream_root, bad_manifest)
        self.assertTrue(any("out of bounds" in e for e in errors))

        bad_hash = json.loads(json.dumps(self.valid_manifest))
        bad_hash["blocks"][0]["sha256"] = "c" * 64
        errors = verify_blocks(self.repo_root, self.upstream_root, bad_hash)
        self.assertTrue(any("hash mismatch" in e for e in errors))

    def test_transplant_mode_requires_upstream_and_matching_block(self):
        transplant_manifest = json.loads(json.dumps(self.valid_manifest))
        transplant_rel = "android/TMessagesProj/src/main/java/org/telegram/Extracted.java"
        extracted_content = (
            "package org.telegram;\n"
            "public class Extracted {\n"
            "    public static final int CONSTANT = 42;\n"
            "}\n"
        )
        abs_path = os.path.join(self.repo_root, transplant_rel)
        with open(abs_path, "w", encoding="utf-8") as f:
            f.write(extracted_content)

        transplant_manifest["files"].append(
            {
                "path": transplant_rel,
                "upstream_path": self.up_file_rel,
                "upstream_sha256": self.sample_hash,
                "mode": "TRANSPLANT",
                "reason": "Extracted class",
                "eve_sha256": sha256_text(extracted_content),
            }
        )
        # Missing block for TRANSPLANT must fail structure validation
        struct_errs = validate_manifest_structure(transplant_manifest)
        self.assertTrue(any("missing corresponding block entry" in e for e in struct_errs))

        # Adding valid block passes structure, file, and block checks
        transplant_manifest["blocks"].append(
            {
                "target_path": transplant_rel,
                "upstream_path": self.up_file_rel,
                "upstream_lines": "3-3",
                "sha256": self.block_hash,
            }
        )
        self.assertEqual(validate_manifest_structure(transplant_manifest), [])
        self.assertEqual(verify_manifest_files(self.repo_root, self.upstream_root, transplant_manifest), [])
        self.assertEqual(verify_blocks(self.repo_root, self.upstream_root, transplant_manifest), [])

    def test_transplant_target_bytes_differ_fails(self):
        with open(os.path.join(self.repo_root, self.repo_file_rel), "w") as f:
            f.write("class CompletelyDifferent {}\n")
        errors = verify_blocks(self.repo_root, self.upstream_root, self.valid_manifest)
        self.assertTrue(any("not found verbatim" in e for e in errors))

    def test_untracked_telegram_file_in_actual_android_tree_fails_coverage(self):
        extra_file = os.path.join(
            self.repo_root, "android/TMessagesProj/src/main/java/org/telegram/Extra.java"
        )
        with open(extra_file, "w") as f:
            f.write("package org.telegram;\n")
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("Untracked Telegram source file" in e for e in errors))

        app_extra = os.path.join(
            self.repo_root, "android/TMessagesProj_App/src/main/java/org/telegram/AppExtra.java"
        )
        os.makedirs(os.path.dirname(app_extra), exist_ok=True)
        with open(app_extra, "w") as f:
            f.write("package org.telegram;\n")
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("TMessagesProj_App/src/main/java/org/telegram/AppExtra.java" in e for e in errors))

    def test_untracked_external_android_file_importing_telegram_fails_coverage(self):
        extra_ext = os.path.join(
            self.repo_root, "android/TMessagesProj/src/main/java/androidx/MyHelper.java"
        )
        os.makedirs(os.path.dirname(extra_ext), exist_ok=True)
        with open(extra_ext, "w") as f:
            f.write("package androidx;\nimport org.telegram.Sample;\n")
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("Untracked Android file importing org.telegram" in e for e in errors))

    def test_missing_or_unlisted_eve_package_coverage_fails(self):
        # Removing one of the 8 EVE UI packages must fail coverage
        shutil.rmtree(os.path.join(self.repo_root, EVE_UI_ROOT_REL, "rooms"))
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("Missing EVE UI package coverage: 'rooms'" in e for e in errors))

        # Empty package directory also fails
        os.makedirs(os.path.join(self.repo_root, EVE_UI_ROOT_REL, "rooms"))
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("contains no source files" in e for e in errors))

        # Unlisted 9th package directory fails
        os.makedirs(os.path.join(self.repo_root, EVE_UI_ROOT_REL, "rogue"))
        errors = verify_repo_coverage(self.repo_root, self.valid_manifest)
        self.assertTrue(any("Unlisted EVE UI package directory: 'rogue'" in e for e in errors))

        # Missing package in ui_purity_baseline.per_package fails schema validation
        bad_baseline = json.loads(json.dumps(self.valid_manifest))
        del bad_baseline["ui_purity_baseline"]["per_package"]["notifications"]
        struct_errs = validate_manifest_structure(bad_baseline)
        self.assertTrue(any("missing package 'notifications'" in e for e in struct_errs))

    def test_path_traversal_fails(self):
        bad_manifest = json.loads(json.dumps(self.valid_manifest))
        bad_manifest["files"][0]["path"] = "android/../../secret"
        errors = validate_manifest_structure(bad_manifest)
        self.assertTrue(any("illegal path traversal" in e for e in errors))

    def test_duplicate_paths_fail(self):
        bad_manifest = json.loads(json.dumps(self.valid_manifest))
        bad_manifest["files"].append(dict(bad_manifest["files"][0]))
        errors = validate_manifest_structure(bad_manifest)
        self.assertTrue(any("Duplicate path" in e for e in errors))

    def test_admin_ui_guard_passes_pure_telegram_fragment(self):
        self._write_admin_ui_file(
            "PureTelegramSampleFragment.java",
            "package org.telegram.ui.eve.admin;\n"
            "public class PureTelegramSampleFragment extends BaseFragment {\n"
            "  // Mentioning R.layout or Material in comments is ignored.\n"
            "}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root)
        self.assertEqual(errors, [])

    def test_admin_ui_guard_rejects_non_telegram_base_view(self):
        self._write_admin_ui_file(
            "BadActivity.java",
            "package org.telegram.ui.eve.admin;\n"
            "public class BadActivity extends AppCompatActivity {}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root)
        self.assertTrue(any("Disallowed base class 'AppCompatActivity'" in e for e in errors))

    def test_admin_ui_guard_rejects_xml_compose_material_and_checkbox(self):
        self._write_admin_ui_file(
            "BadUiFragment.java",
            "package org.telegram.ui.eve.admin;\n"
            "import com.google.android.material.card.MaterialCardView;\n"
            "import android.widget.CheckBox;\n"
            "import androidx.compose.runtime.Composable;\n"
            "public class BadUiFragment extends BaseFragment {\n"
            "  void init() { setContentView(R.layout.bad_screen); }\n"
            "}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root)
        joined = "\n".join(errors)
        self.assertIn("Material Components", joined)
        self.assertIn("android.widget.CheckBox", joined)
        self.assertIn("Jetpack Compose", joined)
        self.assertIn("XML setContentView", joined)
        self.assertIn("XML R.layout reference", joined)

    def test_eve_ui_guard_scans_all_eight_packages_for_forbidden_ui_and_base_classes(self):
        self.assertEqual(
            set(EVE_UI_PACKAGES),
            {"admin", "auth", "exams", "media", "notifications", "polls", "premium", "rooms", "storage"},
        )
        for pkg in EVE_UI_PACKAGES:
            self._write_eve_ui_file(
                pkg,
                f"Bad_{pkg}_Fragment.java",
                f"package org.telegram.ui.eve.{pkg};\n"
                "import android.widget.ProgressBar;\n"
                "import android.widget.CheckBox;\n"
                "import com.google.android.material.button.MaterialButton;\n"
                f"public class Bad_{pkg}_Fragment extends AppCompatActivity {{\n"
                "  void x() { LayoutInflater.from(null); setContentView(R.layout.x); }\n"
                "}\n",
            )
        errors = verify_admin_ui_purity(self.repo_root)
        joined = "\n".join(errors)
        for pkg in EVE_UI_PACKAGES:
            self.assertIn(f"eve/{pkg}/Bad_{pkg}_Fragment.java", joined)
        self.assertIn("android.widget.ProgressBar", joined)
        self.assertIn("android.widget.CheckBox", joined)
        self.assertIn("Material Components", joined)
        self.assertIn("XML LayoutInflater", joined)
        self.assertIn("XML setContentView", joined)
        self.assertIn("XML R.layout reference", joined)

    def test_eve_ui_guard_allows_android_framework_r_layout_only(self):
        self._write_eve_ui_file(
            "media",
            "LegacySpinnerFragment.java",
            "package org.telegram.ui.eve.media;\n"
            "public class LegacySpinnerFragment extends BaseFragment {\n"
            "  int id = android.R.layout.simple_spinner_dropdown_item;\n"
            "}\n",
        )
        self.assertEqual(verify_admin_ui_purity(self.repo_root), [])

    def test_eve_ui_debt_ratchet_rejects_any_increase_above_baseline_and_allows_burndown(self):
        self._write_eve_ui_file(
            "exams",
            "DebtSampleView.java",
            "package org.telegram.ui.eve.exams;\n"
            "public class DebtSampleView extends LinearLayout {\n"
            "  void paint() { new GradientDrawable(); int c = 0xFF123456; }\n"
            "}\n",
        )
        self._write_eve_ui_file(
            "auth",
            "LegacyAuthFragment.java",
            "package org.telegram.ui.eve.auth;\n"
            "import android.widget.ProgressBar;\n"
            "public class LegacyAuthFragment extends BaseFragment {}\n",
        )
        debt, pb_files = measure_eve_ui_debt(self.repo_root)
        self.assertEqual(debt["gradient_drawable_count"], 1)
        self.assertEqual(debt["hardcoded_hex_color_count"], 1)
        self.assertEqual(debt["custom_view_subclass_count"], 1)
        self.assertEqual(
            pb_files,
            ["android/TMessagesProj/src/main/java/org/telegram/ui/eve/auth/LegacyAuthFragment.java"],
        )

        baseline_manifest = json.loads(json.dumps(self.valid_manifest))
        baseline_manifest["ui_purity_baseline"] = {
            "gradient_drawable_count": 1,
            "hardcoded_hex_color_count": 1,
            "custom_view_subclass_count": 1,
            "legacy_progress_bar_files": pb_files,
        }
        self.assertEqual(verify_admin_ui_purity(self.repo_root, baseline_manifest), [])

        # Burning debt down passes
        higher_cap_manifest = json.loads(json.dumps(self.valid_manifest))
        higher_cap_manifest["ui_purity_baseline"] = {
            "gradient_drawable_count": 2,
            "hardcoded_hex_color_count": 2,
            "custom_view_subclass_count": 2,
            "legacy_progress_bar_files": pb_files,
        }
        self.assertEqual(verify_admin_ui_purity(self.repo_root, higher_cap_manifest), [])

        # Adding one more GradientDrawable, hex color, custom View, and ProgressBar fails
        self._write_eve_ui_file(
            "polls",
            "ExtraDebtView.java",
            "package org.telegram.ui.eve.polls;\n"
            "import android.widget.ProgressBar;\n"
            "public class ExtraDebtView extends FrameLayout {\n"
            "  void paint() { new GradientDrawable(); int c = 0xFFABCDEF; }\n"
            "}\n",
        )
        errors = verify_admin_ui_purity(self.repo_root, baseline_manifest)
        joined = "\n".join(errors)
        self.assertIn("UI debt regression for 'gradient_drawable_count'", joined)
        self.assertIn("UI debt regression for 'hardcoded_hex_color_count'", joined)
        self.assertIn("UI debt regression for 'custom_view_subclass_count'", joined)
        self.assertIn("android.widget.ProgressBar", joined)
        self.assertIn("UI debt regression for 'legacy_progress_bar_files'", joined)

    def _add_cut_or_shim_fixture(self, mode, rel_name, up_content, target_content, source_blocks, provenance_status="verified", base_manifest=None):
        up_rel = f"TMessagesProj/src/main/java/org/telegram/{rel_name}"
        repo_rel = f"android/{up_rel}"
        up_abs = os.path.join(self.upstream_root, up_rel)
        repo_abs = os.path.join(self.repo_root, repo_rel)
        os.makedirs(os.path.dirname(up_abs), exist_ok=True)
        os.makedirs(os.path.dirname(repo_abs), exist_ok=True)
        with open(up_abs, "w", encoding="utf-8") as f:
            f.write(up_content)
        with open(repo_abs, "w", encoding="utf-8") as f:
            f.write(target_content)

        manifest = json.loads(json.dumps(base_manifest if base_manifest is not None else self.valid_manifest))
        rec = {
            "path": repo_rel,
            "upstream_path": up_rel,
            "upstream_sha256": sha256_text(up_content),
            "mode": mode,
            "reason": f"{mode} test fixture",
            "eve_sha256": sha256_text(target_content),
        }
        if provenance_status is not None:
            rec["provenance_status"] = provenance_status
        if source_blocks is not None:
            rec["source_blocks"] = source_blocks
        manifest["files"].append(rec)
        with open(os.path.join(self.repo_root, "PORT_MANIFEST.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f)
        return manifest, repo_rel

    def test_valid_cut_and_shim_source_blocks_pass(self):
        up_lines = [
            "package org.telegram;\n",
            "public class Derived {\n",
            "    private final int a = 1;\n",
            "    private final int b = 2;\n",
            "    private final int c = 3;\n",
            "    public int sum() {\n",
            "        return a + b + c;\n",
            "    }\n",
            "}\n",
        ]
        up_content = "".join(up_lines)
        cut_content = "".join(up_lines[:5] + ["}\n"])
        block_bytes = "".join(up_lines[:5]).encode("utf-8")
        cut_blocks = [
            {
                "upstream_lines": "1-5",
                "target_lines": "1-5",
                "sha256": hashlib.sha256(block_bytes).hexdigest(),
            }
        ]
        manifest, _ = self._add_cut_or_shim_fixture("CUT", "DerivedCut.java", up_content, cut_content, cut_blocks)
        self.assertEqual(validate_manifest_structure(manifest), [])
        self.assertEqual(verify_manifest_files(self.repo_root, self.upstream_root, manifest), [])
        self.assertEqual(verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest), [])
        self.assertEqual(run_verification(self.repo_root, self.upstream_root), 0)

        shim_content = "".join(up_lines[:5] + ["    public int eveHook() { return 99; }\n", "}\n"])
        manifest2, _ = self._add_cut_or_shim_fixture(
            "SHIM", "DerivedShim.java", up_content, shim_content, cut_blocks, base_manifest=manifest
        )
        self.assertEqual(validate_manifest_structure(manifest2), [])
        self.assertEqual(verify_manifest_files(self.repo_root, self.upstream_root, manifest2), [])
        self.assertEqual(verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest2), [])
        self.assertEqual(run_verification(self.repo_root, self.upstream_root), 0)

    def test_unrelated_replacement_content_cannot_pass_as_cut_or_shim(self):
        up_lines = [
            "package org.telegram;\n",
            "public class UpstreamOrig {\n",
            "    private int x = 10;\n",
            "    private int y = 20;\n",
            "    private int z = 30;\n",
            "    public int compute() { return x + y + z; }\n",
            "}\n",
        ]
        up_content = "".join(up_lines)
        unrelated_content = (
            "package org.telegram;\n"
            "public class CompletelyUnrelated {\n"
            "    public String hello() { return \"unrelated\"; }\n"
            "    public int other() { return 12345; }\n"
            "    public void noop() {}\n"
            "}\n"
        )
        valid_up_block_hash = hashlib.sha256("".join(up_lines[1:6]).encode("utf-8")).hexdigest()

        for mode in ("CUT", "SHIM"):
            # 1. Merely differing hashes without source_blocks fails structure, file, provenance, and full run
            manifest_no_blocks, _ = self._add_cut_or_shim_fixture(
                mode, f"NoBlocks{mode}.java", up_content, unrelated_content, None, provenance_status=None
            )
            self.assertTrue(any("source_blocks" in e for e in validate_manifest_structure(manifest_no_blocks)))
            self.assertTrue(any("source_blocks" in e for e in verify_manifest_files(self.repo_root, self.upstream_root, manifest_no_blocks)))
            self.assertTrue(any("source_blocks" in e for e in verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest_no_blocks)))
            self.assertNotEqual(run_verification(self.repo_root, self.upstream_root), 0)

            # 2. Forged source_blocks pointing to real upstream hash fails target byte comparison
            forged_blocks = [
                {
                    "upstream_lines": "2-6",
                    "target_lines": "2-6",
                    "sha256": valid_up_block_hash,
                }
            ]
            manifest_forged, _ = self._add_cut_or_shim_fixture(
                mode, f"Forged{mode}.java", up_content, unrelated_content, forged_blocks
            )
            errs = verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest_forged)
            self.assertTrue(any("do not match upstream" in e for e in errs))
            self.assertNotEqual(run_verification(self.repo_root, self.upstream_root), 0)

            # 3. Trivial 1-line boilerplate match ('package org.telegram;') fails derivation sufficiency
            trivial_blocks = [
                {
                    "upstream_lines": "1-1",
                    "target_lines": "1-1",
                    "sha256": hashlib.sha256(up_lines[0].encode("utf-8")).hexdigest(),
                }
            ]
            manifest_trivial, _ = self._add_cut_or_shim_fixture(
                mode, f"Trivial{mode}.java", up_content, unrelated_content, trivial_blocks
            )
            errs = verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest_trivial)
            self.assertTrue(any("too trivial" in e for e in errs))
            self.assertNotEqual(run_verification(self.repo_root, self.upstream_root), 0)

    def test_unverified_and_overlapping_and_insufficient_ratio_cut_shim_fail(self):
        up_lines = [f"    int line{i} = {i};\n" for i in range(1, 31)]
        up_content = "".join(up_lines)
        # Target has 5 retained lines and 35 unrelated lines (5/40 = 12.5% < 15%)
        target_lines = up_lines[:5] + [f"    int custom{i} = {i};\n" for i in range(1, 36)]
        target_content = "".join(target_lines)
        blk_hash = hashlib.sha256("".join(up_lines[:5]).encode("utf-8")).hexdigest()

        # Insufficient ratio fails
        manifest_low_ratio, _ = self._add_cut_or_shim_fixture(
            "SHIM",
            "LowRatio.java",
            up_content,
            target_content,
            [{"upstream_lines": "1-5", "target_lines": "1-5", "sha256": blk_hash}],
        )
        errs = verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest_low_ratio)
        self.assertTrue(any("derivation sufficiency" in e for e in errs))

        # Overlapping target ranges cannot inflate retention
        manifest_overlap, _ = self._add_cut_or_shim_fixture(
            "SHIM",
            "Overlap.java",
            up_content,
            target_content,
            [
                {"upstream_lines": "1-5", "target_lines": "1-5", "sha256": blk_hash},
                {"upstream_lines": "1-5", "target_lines": "1-5", "sha256": blk_hash},
            ],
        )
        errs = verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest_overlap)
        self.assertTrue(any("overlaps earlier target range" in e for e in errs))

        # Explicitly unverified file is rejected and never accepted as complete provenance
        manifest_unverified, _ = self._add_cut_or_shim_fixture(
            "CUT",
            "Unverified.java",
            up_content,
            target_content,
            [],
            provenance_status="unverified",
        )
        self.assertTrue(any("Unverified source provenance" in e for e in verify_cut_shim_provenance(self.repo_root, self.upstream_root, manifest_unverified)))
        self.assertNotEqual(run_verification(self.repo_root, self.upstream_root), 0)

    def test_shim_requires_upstream_and_new_composed_stay_separate(self):
        # SHIM without upstream_path must fail structure validation
        bad_shim = json.loads(json.dumps(self.valid_manifest))
        bad_shim["files"][1]["mode"] = "SHIM"
        self.assertTrue(any("missing 'upstream_path'" in e for e in validate_manifest_structure(bad_shim)))

        # COMPOSED / NEW with upstream_path or source_blocks must fail structure validation
        for mode in ("COMPOSED", "NEW"):
            bad = json.loads(json.dumps(self.valid_manifest))
            bad["files"][1]["mode"] = mode
            bad["files"][1]["upstream_path"] = self.up_file_rel
            self.assertTrue(any("separate from upstream-derived provenance" in e for e in validate_manifest_structure(bad)))

    def test_missing_malformed_and_bool_ui_purity_baseline_fail_safely(self):
        # Missing ui_purity_baseline fails both structure validation and UI purity check
        no_base = json.loads(json.dumps(self.valid_manifest))
        del no_base["ui_purity_baseline"]
        self.assertTrue(any("ui_purity_baseline" in e for e in validate_manifest_structure(no_base)))
        self.assertTrue(any("ui_purity_baseline" in e for e in verify_admin_ui_purity(self.repo_root, no_base)))

        # Boolean and negative aggregate values fail
        for bad_val in (True, False, -1):
            bad_agg = json.loads(json.dumps(self.valid_manifest))
            bad_agg["ui_purity_baseline"]["hardcoded_hex_color_count"] = bad_val
            self.assertTrue(any("hardcoded_hex_color_count" in e for e in validate_manifest_structure(bad_agg)))
            self.assertTrue(any("hardcoded_hex_color_count" in e for e in verify_admin_ui_purity(self.repo_root, bad_agg)))

        # Boolean and negative per_package values fail
        for bad_val in (True, -1):
            bad_pkg = json.loads(json.dumps(self.valid_manifest))
            bad_pkg["ui_purity_baseline"]["per_package"]["exams"]["custom_view_subclass"] = bad_val
            self.assertTrue(any("per_package" in e for e in validate_manifest_structure(bad_pkg)))
            self.assertTrue(any("per_package" in e for e in verify_admin_ui_purity(self.repo_root, bad_pkg)))

        # Missing EVE UI source root fails explicitly
        shutil.rmtree(os.path.join(self.repo_root, EVE_UI_ROOT_REL))
        self.assertTrue(verify_admin_ui_purity(self.repo_root, self.valid_manifest))

    def test_per_package_regression_cannot_be_concealed_by_aggregate_ceiling(self):
        manifest = json.loads(json.dumps(self.valid_manifest))
        manifest["ui_purity_baseline"]["custom_view_subclass_count"] = 1
        manifest["ui_purity_baseline"]["per_package"]["exams"]["custom_view_subclass"] = 1
        manifest["ui_purity_baseline"]["per_package"]["admin"]["custom_view_subclass"] = 0

        # Placement inside budgeted package passes
        exams_view = self._write_eve_ui_file(
            "exams",
            "AllowedCustomView.java",
            "package org.telegram.ui.eve.exams;\npublic class AllowedCustomView extends View {}\n",
        )
        self.assertEqual(verify_admin_ui_purity(self.repo_root, manifest), [])

        # Moving the same custom view to unbudgeted admin package keeps aggregate == 1 but MUST fail per-package
        os.remove(exams_view)
        self._write_eve_ui_file(
            "admin",
            "MovedCustomView.java",
            "package org.telegram.ui.eve.admin;\npublic class MovedCustomView extends View {}\n",
        )
        errs = verify_admin_ui_purity(self.repo_root, manifest)
        self.assertTrue(
            any("admin" in e and "custom_view_subclass" in e for e in errs),
            f"Expected per-package regression error for admin, got: {errs}",
        )

    def test_url_literal_does_not_hide_hex_color_or_gradient_violation(self):
        self._write_eve_ui_file(
            "exams",
            "UrlAndDebt.java",
            "package org.telegram.ui.eve.exams;\n"
            "public class UrlAndDebt extends BaseFragment {\n"
            '  String u = "https://example.test"; int c = 0xFF123456;\n'
            "}\n",
        )
        errs = verify_admin_ui_purity(self.repo_root, self.valid_manifest)
        self.assertTrue(any("hardcoded_hex_color_count" in e for e in errs), f"Got: {errs}")

    def test_narrow_exceptions_android_r_layout_and_superclass_allowlist(self):
        ok_path = self._write_eve_ui_file(
            "media",
            "SpinnerOk.java",
            "package org.telegram.ui.eve.media;\n"
            "public class SpinnerOk extends BaseFragment {\n"
            "  int id = android.R.layout.simple_spinner_dropdown_item;\n"
            "}\n",
        )
        self.assertEqual(verify_admin_ui_purity(self.repo_root, self.valid_manifest), [])
        os.remove(ok_path)

        self._write_eve_ui_file(
            "media",
            "BadLayoutAndBase.java",
            "package org.telegram.ui.eve.media;\n"
            "public class BadLayoutAndBase extends CustomBaseActivity {\n"
            "  int id = R.layout.activity_main;\n"
            "}\n",
        )
        errs = verify_admin_ui_purity(self.repo_root, self.valid_manifest)
        self.assertTrue(any("Disallowed base class 'CustomBaseActivity'" in e for e in errs))
        self.assertTrue(any("XML R.layout reference" in e for e in errs))

    def test_block_comment_does_not_hide_custom_view_or_hex_in_measurement_and_enforcement(self):
        # Block comments separating tokens must NOT join them into classX / return0xFF123456
        self._write_eve_ui_file(
            "exams",
            "CommentBoundary.java",
            "package org.telegram.ui.eve.exams;\n"
            "public class/**/X extends View {\n"
            "  int f() { return/**/0xFF123456; }\n"
            "  // fake 0xFFAAAAAA\n"
            "  /* multi\n"
            "     class Fake extends View {} 0xFFBBBBBB */\n"
            '  String u = "https://example.test";\n'
            '  String q = "a\\"/*keep*/";\n'
            "}\n",
        )
        debt, _ = measure_eve_ui_debt(self.repo_root)
        self.assertEqual(debt["custom_view_subclass_count"], 1, debt)
        self.assertEqual(debt["hardcoded_hex_color_count"], 1, debt)

        errs = verify_admin_ui_purity(self.repo_root, self.valid_manifest)
        joined = "\n".join(errs)
        self.assertIn("custom_view_subclass_count", joined)
        self.assertIn("hardcoded_hex_color_count", joined)

        # In Java, single-line // without a newline comments out the rest of the line (real count = 0)
        comment_only = os.path.join(self.repo_root, EVE_UI_ROOT_REL, "exams", "CommentBoundary.java")
        with open(comment_only, "w", encoding="utf-8") as f:
            f.write(
                "package org.telegram.ui.eve.exams;\n"
                "class//X extends View {}\n"
                "return//0xFF123456;\n"
            )
        debt_line_comment, _ = measure_eve_ui_debt(self.repo_root)
        self.assertEqual(debt_line_comment["custom_view_subclass_count"], 0, debt_line_comment)
        self.assertEqual(debt_line_comment["hardcoded_hex_color_count"], 0, debt_line_comment)


if __name__ == "__main__":
    unittest.main()
