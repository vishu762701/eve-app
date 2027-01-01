#!/usr/bin/env python3
"""Unit tests for verify_rules.py covering PASS and FAIL for ui_bans and secrets."""

import json
import os
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify_rules as vr


def _make_minimal_repo(root):
    os.makedirs(os.path.join(root, ".github"), exist_ok=True)
    os.makedirs(os.path.join(root, "backend"), exist_ok=True)
    os.makedirs(os.path.join(root, vr.EVE_UI_REL, "exams"), exist_ok=True)

    baseline = {
        "ui_bans": {k: 0 for k in ("kotlin_files",) + tuple(vr.UI_BAN_PATTERNS.keys())},
        "secrets": {"allowlisted_counts": {}},
    }
    with open(os.path.join(root, vr.BASELINE_REL), "w", encoding="utf-8") as f:
        json.dump(baseline, f, indent=2)
    return baseline


class VerifyRulesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="eve_rules_test_")
        self.baseline = _make_minimal_repo(self.tmp)

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_full_run_passes_on_clean_repo(self):
        self.assertEqual(vr.run_verification(self.tmp), 0)

    def test_ui_bans_pass_and_fail(self):
        self.assertEqual(vr.check_ui_bans(self.tmp, self.baseline), [])
        java_file = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "TestFragment.java")
        with open(java_file, "w", encoding="utf-8") as f:
            f.write('class TestFragment { void x() { android.graphics.Color.parseColor("#fff"); } }\n')
        errs = vr.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("color_parse_color" in e for e in errs))

        os.remove(java_file)
        kt_file = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "Bad.kt")
        with open(kt_file, "w", encoding="utf-8") as f:
            f.write("class Bad\n")
        errs = vr.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("kotlin_files" in e for e in errs))

    def test_secrets_pass_and_fail(self):
        self.assertEqual(vr.check_secrets(self.tmp, self.baseline), [])
        fake_pat = "ghp_" + ("AbCdEf123456" * 3)
        leak_path = os.path.join(self.tmp, "backend", "leak.ts")
        with open(leak_path, "w", encoding="utf-8") as f:
            f.write(f"const tok = '{fake_pat}';\n")
        errs = vr.check_secrets(self.tmp, self.baseline)
        self.assertTrue(any("github_pat" in e for e in errs))

    def test_telegram_ui_parity_pass_and_fail(self):
        chrome_path = os.path.join(self.tmp, vr.CHROME_REL)
        os.makedirs(os.path.dirname(chrome_path), exist_ok=True)
        with open(chrome_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveAdminUiChrome {\n"
                "  static void setup() {\n"
                "    contentView.addView(listView, LayoutHelper.createFrame(-1, -1));\n"
                "    BaseFragmentSimpleGlass.setListViewParams(listView, 0, 0, 0, 0);\n"
                "  }\n"
                "  public static PagerTabs attachViewPagerTabs() {\n"
                "    page.addView(pageList, LayoutHelper.createFrame(-1, -1));\n"
                "    BaseFragmentSimpleGlass.setListViewParams(pageList, 0, 0, 0, 0);\n"
                "  }\n"
                "}\n"
            )
        tabbed_path = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "GoodTabbed.java")
        with open(tabbed_path, "w", encoding="utf-8") as f:
            f.write(
                "class GoodTabbed {\n"
                "  protected RecyclerListView getListViewForSimpleGlass() { return null; }\n"
                "  void build() { EveAdminUiChrome.attachViewPagerTabs(); }\n"
                "}\n"
            )
        self.assertEqual(vr.check_telegram_ui_parity(self.tmp), [])

        bad_fallback = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "BadFallback.java")
        with open(bad_fallback, "w", encoding="utf-8") as f:
            f.write("class BadFallback { void x() { createSoftTopFadeFallbackDrawable(); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("createSoftTopFadeFallbackDrawable" in e for e in errs))
        os.remove(bad_fallback)

        with open(tabbed_path, "w", encoding="utf-8") as f:
            f.write(
                "class GoodTabbed {\n"
                "  protected RecyclerListView getListViewForSimpleGlass() { return listView; }\n"
                "  void build() { EveAdminUiChrome.attachViewPagerTabs(); }\n"
                "}\n"
            )
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("must return null" in e for e in errs))
        os.remove(tabbed_path)

        with open(chrome_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveAdminUiChrome {\n"
                "  static void setup() {\n"
                "    LinearGradient g = null;\n"
                "    BaseFragmentSimpleGlass.setListViewParams(listView, 0, 0, 0, 0);\n"
                "    contentView.addView(listView, LayoutHelper.createFrame(-1, -1));\n"
                "  }\n"
                "  public static PagerTabs attachViewPagerTabs() {\n"
                "    pageList.setBackgroundColor(pageBg);\n"
                "  }\n"
                "}\n"
            )
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("LinearGradient" in e for e in errs))
        self.assertTrue(any("overwritten by a later addView" in e for e in errs))
        self.assertTrue(any("pageList.setBackgroundColor" in e for e in errs))

    def test_strip_comments_preserves_string_literals(self):
        src = 'String u = "https://a.test/x"; // real comment\nString b = "/* keep */"; /* drop */'
        out = vr._strip_comments(src)
        self.assertIn('"https://a.test/x"', out)
        self.assertIn('"/* keep */"', out)
        self.assertNotIn("real comment", out)
        self.assertNotIn("drop", out)

    def test_view_pager_and_clip_children_ratchets_pass_and_fail(self):
        detail_rel = "android/TMessagesProj/src/main/java/org/telegram/ui/eve/admin/EveAdminExamDetailFragment.java"
        detail_path = os.path.join(self.tmp, detail_rel)
        os.makedirs(os.path.dirname(detail_path), exist_ok=True)
        with open(detail_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveAdminExamDetailFragment {\n"
                "  void init() {\n"
                "    p = new ViewPagerFixed(ctx, rp) {};\n"
                "    p.setAdapter(new ViewPagerFixed.Adapter() {});\n"
                "    tabsStack.setClipChildren(true);\n"
                "  }\n"
                "}\n"
            )
        pdf_rel = "android/TMessagesProj/src/main/java/org/telegram/ui/eve/exams/EveInAppPdfViewerFragment.java"
        pdf_path = os.path.join(self.tmp, pdf_rel)
        os.makedirs(os.path.dirname(pdf_path), exist_ok=True)
        with open(pdf_path, "w", encoding="utf-8") as f:
            f.write(
                "class EveInAppPdfViewerFragment {\n"
                "  void init() { root.setClipChildren(true); zoom.setClipChildren(true); }\n"
                "}\n"
            )
        self.assertEqual(vr.check_telegram_ui_parity(self.tmp), [])

        new_vp = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "RoguePager.java")
        with open(new_vp, "w", encoding="utf-8") as f:
            f.write("class RoguePager { void init() { new ViewPagerFixed(ctx); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("Raw ViewPagerFixed ratchet exceeded" in e and "RoguePager.java" in e for e in errs))
        os.remove(new_vp)

        new_cc = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "RogueClip.java")
        with open(new_cc, "w", encoding="utf-8") as f:
            f.write("class RogueClip { void init() { root.setClipChildren(true); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("setClipChildren(true) ratchet exceeded" in e and "RogueClip.java" in e for e in errs))
        os.remove(new_cc)

        with open(pdf_path, "a", encoding="utf-8") as f:
            f.write("class Extra { void f() { v.setClipChildren(true); } }\n")
        errs = vr.check_telegram_ui_parity(self.tmp)
        self.assertTrue(any("setClipChildren(true) ratchet exceeded" in e and "EveInAppPdfViewerFragment.java" in e for e in errs))

    def test_missing_or_malformed_baseline_and_source_root_fail_safely(self):
        # Missing baseline file
        os.remove(os.path.join(self.tmp, vr.BASELINE_REL))
        self.assertEqual(vr.run_verification(self.tmp), 1)

        # Malformed JSON baseline
        with open(os.path.join(self.tmp, vr.BASELINE_REL), "w", encoding="utf-8") as f:
            f.write("{invalid json")
        self.assertEqual(vr.run_verification(self.tmp), 1)

        # Boolean, negative, and missing required metric in ui_bans
        bad_bool = json.loads(json.dumps(self.baseline))
        bad_bool["ui_bans"]["hardcoded_hex_color"] = True
        self.assertTrue(vr.check_ui_bans(self.tmp, bad_bool))

        bad_neg = json.loads(json.dumps(self.baseline))
        bad_neg["ui_bans"]["gradient_drawable"] = -1
        self.assertTrue(vr.check_ui_bans(self.tmp, bad_neg))

        missing_key = json.loads(json.dumps(self.baseline))
        del missing_key["ui_bans"]["hardcoded_hex_color"]
        self.assertTrue(vr.check_ui_bans(self.tmp, missing_key))

        # Boolean / negative secret allowlist count
        bad_sec_bool = json.loads(json.dumps(self.baseline))
        bad_sec_bool["secrets"]["allowlisted_counts"] = {"a.txt": {"google_api_key": True}}
        self.assertTrue(vr.check_secrets(self.tmp, bad_sec_bool))

        bad_sec_neg = json.loads(json.dumps(self.baseline))
        bad_sec_neg["secrets"]["allowlisted_counts"] = {"a.txt": {"google_api_key": -2}}
        self.assertTrue(vr.check_secrets(self.tmp, bad_sec_neg))

        # Missing EVE UI source root fails explicitly
        shutil.rmtree(os.path.join(self.tmp, vr.EVE_UI_REL))
        self.assertTrue(vr.check_ui_bans(self.tmp, self.baseline))

    def test_zero_ceiling_enforcement_and_buildsrc_kotlin_allowed(self):
        buildsrc_kt = os.path.join(self.tmp, "android", "buildSrc", "src", "main", "kotlin", "Helper.kt")
        os.makedirs(os.path.dirname(buildsrc_kt), exist_ok=True)
        with open(buildsrc_kt, "w", encoding="utf-8") as f:
            f.write("object Helper\n")
        clean_java = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "CleanFragment.java")
        with open(clean_java, "w", encoding="utf-8") as f:
            f.write("class CleanFragment { int c = Theme.getColor(Theme.key_windowBackgroundWhite); }\n")
        self.assertEqual(vr.check_ui_bans(self.tmp, self.baseline), [])

        with open(clean_java, "w", encoding="utf-8") as f:
            f.write("class CleanFragment { int c = 0xFF123456; Object d = new GradientDrawable(); }\n")
        errs = vr.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("hardcoded_hex_color" in e for e in errs))
        self.assertTrue(any("gradient_drawable" in e for e in errs))

    def test_shared_ui_checks_match_between_verifiers(self):
        import verify_telegram_port as vtp

        manifest = {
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
                    for pkg in vtp.EVE_UI_PACKAGES
                },
            }
        }
        for pkg in vtp.EVE_UI_PACKAGES:
            os.makedirs(os.path.join(self.tmp, vr.EVE_UI_REL, pkg), exist_ok=True)

        sample = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "Sample.java")
        snippets = [
            ('void x() { setContentView(1); }', True),
            ('int x = R.layout.main;', True),
            ('LayoutInflater l = null;', True),
            ('ViewBinding b = null;', True),
            ('@Composable void x() {}', True),
            ('com.google.android.material.button.MaterialButton b;', True),
            ('android.widget.CheckBox cb;', True),
            ('androidx.constraintlayout.widget.ConstraintLayout cl;', True),
            ('android.widget.ProgressBar pb;', True),
            ('String u = "https://x.test"; Object g = new GradientDrawable();', True),
            ('String u = "https://x.test"; int c = 0xFF123456;', True),
            ('int id = android.R.layout.simple_spinner_dropdown_item;', False),
            ('String u = "https://x.test"; // GradientDrawable 0xFF123456', False),
        ]
        for body, should_fail in snippets:
            with open(sample, "w", encoding="utf-8") as f:
                f.write(f"class Sample extends BaseFragment {{ {body} }}\n")
            vr_errs = vr.check_ui_bans(self.tmp, self.baseline)
            vtp_errs = vtp.verify_admin_ui_purity(self.tmp, manifest)
            self.assertEqual(bool(vr_errs), should_fail, f"verify_rules mismatch for: {body} -> {vr_errs}")
            self.assertEqual(bool(vtp_errs), should_fail, f"verify_telegram_port mismatch for: {body} -> {vtp_errs}")

    def test_real_repo_thresholds_reconciled_between_rules_and_manifest(self):
        repo_root = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
        with open(os.path.join(repo_root, vr.BASELINE_REL), "r", encoding="utf-8") as f:
            rules_baseline = json.load(f)
        with open(os.path.join(repo_root, "PORT_MANIFEST.json"), "r", encoding="utf-8") as f:
            manifest = json.load(f)

        ui_bans = rules_baseline["ui_bans"]
        purity = manifest["ui_purity_baseline"]
        self.assertEqual(ui_bans["hardcoded_hex_color"], 0)
        self.assertEqual(purity["hardcoded_hex_color_count"], 0)
        self.assertEqual(ui_bans["gradient_drawable"], 0)
        self.assertEqual(purity["gradient_drawable_count"], 0)
        for pkg, limits in purity["per_package"].items():
            self.assertEqual(limits["hardcoded_hex_color"], 0, f"{pkg} hardcoded_hex_color")
            self.assertEqual(limits["gradient_drawable"], 0, f"{pkg} gradient_drawable")

    def test_comment_replacement_preserves_tokens_positions_and_urls(self):
        # Block comments between tokens must become spaces (not join tokens), while preserving CR/LF offsets
        raw = (
            "class/**/X extends View {}\n"
            "int f() { return/*c*/0xFF123456; }\n"
            'String u = "https://example.test"; int g = 0xFF654321;\n'
            'String q = "a\\"/*keep*/"; /* multi\nline */ int z = 0;\n'
            "// fake 0xFFAAAAAA GradientDrawable\n"
            "class//X extends View {}\n"
            "return//0xFF123456;\n"
        )
        stripped = vr._strip_comments(raw)
        self.assertEqual(len(stripped), len(raw))
        self.assertEqual(stripped.splitlines(), [
            "class    X extends View {}",
            "int f() { return     0xFF123456; }",
            'String u = "https://example.test"; int g = 0xFF654321;',
            'String q = "a\\"/*keep*/";         ',
            "        int z = 0;",
            "                                   ",
            "class                   ",
            "return             ",
        ])
        # Verify exact enforcement path catches return/*c*/0xFF123456; AND URL-followed hex color
        java_file = os.path.join(self.tmp, vr.EVE_UI_REL, "exams", "TokenBoundary.java")
        with open(java_file, "w", encoding="utf-8") as f:
            f.write("class TokenBoundary { int f() { return/**/0xFF123456; } }\n")
        errs = vr.check_ui_bans(self.tmp, self.baseline)
        self.assertTrue(any("hardcoded_hex_color" in e for e in errs), errs)

        # Escaped quote with fake comment-like marker inside string preserved; multiline & line fakes ignored
        with open(java_file, "w", encoding="utf-8") as f:
            f.write(
                'class TokenBoundary {\n'
                '  String q = "a\\"/*keep*/"; /* multi\n'
                '  0xFFBBBBBB GradientDrawable */\n'
                '  // 0xFFCCCCCC GradientDrawable\n'
                '  String u = "https://example.test";\n'
                '}\n'
            )
        self.assertEqual(vr.check_ui_bans(self.tmp, self.baseline), [])

        # Confirm exact line breaks & char length preserved
        sample_crlf = "a/*x\r\ny*/b//z\r\nc"
        out_crlf = vr._strip_comments(sample_crlf)
        self.assertEqual(out_crlf, "a   \r\n   b   \r\nc")
        self.assertEqual(len(out_crlf), len(sample_crlf))

    def test_kotlin_app_modules_and_self_referencing_base_rejected(self):
        # buildSrc Kotlin remains allowed
        bs = os.path.join(self.tmp, "android", "buildSrc", "src", "main", "kotlin", "BuildUtil.kt")
        os.makedirs(os.path.dirname(bs), exist_ok=True)
        with open(bs, "w", encoding="utf-8") as f:
            f.write("object BuildUtil\n")
        self.assertEqual(vr.check_ui_bans(self.tmp, self.baseline), [])

        # .kt/.kts in either app module & any variant are rejected
        for rel in (
            "android/TMessagesProj/src/main/java/org/telegram/messenger/NewHelper.kt",
            "android/TMessagesProj_App/src/debug/kotlin/NewScript.kts",
        ):
            full = os.path.join(self.tmp, rel)
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "w", encoding="utf-8") as f:
                f.write("class Bad\n")
            errs = vr.check_ui_bans(self.tmp, self.baseline)
            self.assertTrue(any("kotlin_files" in e for e in errs), f"Expected failure for {rel}: {errs}")
            os.remove(full)

        # Zero SHA and self-referencing base_sha == HEAD are refused
        import subprocess
        self.assertTrue(vr.check_baseline(self.tmp, self.baseline, base_sha="0" * 40))
        subprocess.run(["git", "-C", self.tmp, "init", "-q"], check=True)
        subprocess.run(["git", "-C", self.tmp, "config", "user.email", "t@eve.test"], check=True)
        subprocess.run(["git", "-C", self.tmp, "config", "user.name", "Test"], check=True)
        bl_path = os.path.join(self.tmp, vr.BASELINE_REL)
        os.makedirs(os.path.dirname(bl_path), exist_ok=True)
        with open(bl_path, "w", encoding="utf-8") as f:
            json.dump(self.baseline, f)
        subprocess.run(["git", "-C", self.tmp, "add", vr.BASELINE_REL], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "init"], check=True)
        head_sha = subprocess.check_output(["git", "-C", self.tmp, "rev-parse", "HEAD"], text=True).strip()
        errs = vr.check_baseline(self.tmp, self.baseline, base_sha=head_sha)
        self.assertTrue(any("Self-referencing" in e for e in errs), errs)

    def test_r5_verify_rules_refuses_implicit_self_base(self):
        import subprocess
        subprocess.run(["git", "-C", self.tmp, "init", "-q", "-b", "main"], check=True)
        subprocess.run(["git", "-C", self.tmp, "config", "user.email", "t@eve.test"], check=True)
        subprocess.run(["git", "-C", self.tmp, "config", "user.name", "Test"], check=True)
        bl_path = os.path.join(self.tmp, vr.BASELINE_REL)
        os.makedirs(os.path.dirname(bl_path), exist_ok=True)
        with open(bl_path, "w", encoding="utf-8") as f:
            json.dump(self.baseline, f)
        subprocess.run(["git", "-C", self.tmp, "add", vr.BASELINE_REL], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "c1"], check=True)
        c1 = subprocess.check_output(["git", "-C", self.tmp, "rev-parse", "HEAD"], text=True).strip()
        with open(os.path.join(self.tmp, "README.md"), "w", encoding="utf-8") as f:
            f.write("hello\n")
        subprocess.run(["git", "-C", self.tmp, "add", "README.md"], check=True)
        subprocess.run(["git", "-C", self.tmp, "commit", "-q", "-m", "c2"], check=True)

        # Clean git repo with omitted base_sha MUST refuse implicit HEAD self-comparison
        implicit_errs = vr.check_baseline(self.tmp, self.baseline, base_sha=None)
        self.assertTrue(implicit_errs, "Expected omitted base_sha in clean git repo to refuse self-comparison")
        # Valid control with explicit ancestor base_sha passes
        self.assertEqual(vr.check_baseline(self.tmp, self.baseline, base_sha=c1), [])



if __name__ == "__main__":
    unittest.main(verbosity=2)
