"""Exercise the actual checks with passing and failing inputs."""
import copy
import json
import subprocess
from pathlib import Path
import tempfile
import unittest

import verify_rules as rules


class EngineeringRulesTest(unittest.TestCase):
    def setUp(self):
        t = tempfile.TemporaryDirectory()
        self.addCleanup(t.cleanup)
        self.root = Path(t.name)
        self.screen = self.root / rules.EVE_UI_REL / "exams" / "Sample.java"
        self.screen.parent.mkdir(parents=True)

    def test_main_thread_boundaries(self):
        self.screen.write_text('''
          class Sample {
            void createView() {
              new org.json.JSONObject(raw);
              queue.postRunnable(() -> new JSONObject(raw));
              String example = "BitmapFactory.decodeFile(path)";
              // new JSONArray(raw);
              button.setOnClickListener(v -> BitmapFactory.decodeFile(path));
            }
            void onBindViewHolder() { db.rawQuery(sql, null); }
            void onPause() { flush(); }
            private void flush() { write(); }
            private void write() { new FileOutputStream(path); }
            void onDraw() { Runnable later = () -> new JSONObject(raw); }
            void onClick() { new URL(link).openConnection(); }
            void onResume() { new Thread(() -> new FileInputStream(path)).start(); }
            void background() {
              AndroidUtilities.runOnUIThread(() -> storage.loadAttempts(25));
              new JSONObject(raw);
            }
          }
        ''')
        errors = rules.check_ui_thread(self.root)
        for token in ["JSONObject", "decodeFile", "rawQuery", "loadAttempts", "FileOutputStream", "openConnection"]:
            self.assertEqual(sum(token in e for e in errors), 1, errors)
        self.assertEqual(len(errors), 6, errors)
        self.screen.write_text('class Sample { void createView(){ queue.postRunnable(() -> new JSONArray(raw)); } }')
        self.assertEqual(rules.check_ui_thread(self.root), [])

    def test_padding_and_list_margins_outside_chrome(self):
        self.screen.write_text('''class Sample {
            void layout(){
              list.setClipToPadding(true);
              BaseFragmentSimpleGlass.setListViewParams(list,0,0,0,0);
              root.addView(list, LayoutHelper.createFrame(-1,-1));
            }
        }''')
        errors = rules.check_telegram_ui_parity(self.root)
        self.assertTrue(any('setClipToPadding' in e for e in errors), errors)
        self.assertTrue(any('overwritten' in e and 'Sample.java' in e for e in errors), errors)
        self.screen.write_text('class Sample { void layout(){ list.setClipToPadding(false); } }')
        self.assertEqual(rules.check_telegram_ui_parity(self.root), [])

    def test_baseline_can_only_tighten(self):
        previous = {"ui_bans": {"compose": 0}, "secrets": {"allowlisted_counts": {"public.json": {"google_api_key": 1}}}}
        candidate = copy.deepcopy(previous)
        candidate["secrets"]["allowlisted_counts"].clear()
        self.assertEqual(rules.compare_limits(previous, candidate), [])
        candidate["ui_bans"]["compose"] = 1
        candidate["secrets"]["allowlisted_counts"]["other.json"] = {"google_api_key": 1}
        self.assertEqual(len(rules.compare_limits(previous, candidate)), 2)

    def test_required_results_are_executed(self):
        from verify_test_results import REQUIRED, missing
        for suite, tests in REQUIRED.items():
            names = list(tests.values())
            lines = [f"ok {i} - {n}" if suite == "backend" else f"{n} PASSED"
                     for i, n in enumerate(names, 1)]
            self.assertFalse(missing(suite, lines))
            self.assertTrue(missing(suite, lines[:-1]))
            self.assertTrue(missing(suite, lines[:-1] + [lines[-1] + " # SKIP"]))
            self.assertTrue(missing(suite, ["# " + line for line in lines]))
            self.assertTrue(missing(suite, lines + lines))

    def test_baseline_from_git(self):
        def git(*args):
            return subprocess.check_output(["git", "-C", str(self.root), *args], text=True).strip()
        # Use a temporary Git object database and an unreferenced tree, no commit or remote.
        git("init", "-q", "-b", "main")
        path = self.root / rules.BASELINE_REL
        path.parent.mkdir()
        limits = {"ui_bans": {"compose": 0}, "secrets": {"allowlisted_counts": {}}}
        path.write_text(json.dumps(limits))
        git("add", rules.BASELINE_REL)
        tree = git("write-tree")
        self.assertFalse(rules.check_baseline(self.root, limits, tree))
        limits["ui_bans"]["compose"] = 1
        self.assertTrue(rules.check_baseline(self.root, limits, tree))
        self.assertTrue(rules.check_baseline(self.root, limits, "0" * 40))
