"""Confirm that critical EVE unit and integration cases actually passed in the full CI run."""
import argparse
from collections import Counter
from pathlib import Path
import re
import sys

# These are execution checks, not a substitute for reviewing coverage of a new feature.
REQUIRED = {
    "backend": {
        "unit": "R1a: central 1..500 bounds and strict blueprint validation reject invalid explicit counts",
        "integration (submission)": "Dot D: true simultaneous duplicate submits yield exactly 1 attempt, 1 leaderboard, and 1 analytics increment",
        "integration (D1)": "History pages seek both cursor keys without reading answers or crossing accounts",
        "phase1 (schema)": "Gate 4A replays migrations 0001-0081 cleanly and detects invalid SQL against migrated schema",
        "phase1 (write budget)": "Gate 4C reproduces new-user counted-submit Q=100 base write budget (209 rows, RED scale readiness)",
        "phase1 (offline guard)": "Caught outbound attempt still fails the Node process exit code under offlineNetworkGuard",
    },
    "android": {
        "unit": "EveAttemptReliabilityTest > w21bClosure_monotonicDeadlineConsumesExact15sAcross20PauseResumeCycles",
        "integration (storage)": "EveAttemptReliabilityTest > r1b_accountSwitchPreservesOwnerPendingAndBlocksCrossAccountReplay",
        "integration (crash details)": "EveAdminControlCenterTest > crashDetail_preparesLatestStackOnceAndPreservesLegacyText",
    },
}


def missing(suite, lines):
    # Match completed tests, not TAP subtest announcements, Gradle tasks or skipped cases.
    pattern = (r"ok \d+ - (.+)" if suite == "backend"
               else r"(?:org\.telegram\.ui\.eve\.(?:exams\.)?)?(\w+ > \w+) PASSED")
    passed = Counter()
    for line in lines:
        match = re.fullmatch(pattern, line.rstrip())
        if match:
            passed[match.group(1)] += 1
    return {label: case for label, case in REQUIRED[suite].items() if passed[case] != 1}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("suite", choices=REQUIRED)
    parser.add_argument("log", type=Path)
    args = parser.parse_args()
    with args.log.open(encoding="utf-8", errors="replace") as stream:
        failures = missing(args.suite, stream)
    for label, case in REQUIRED[args.suite].items():
        status = "missing or duplicate PASS" if label in failures else "PASS"
        print(f"{args.suite} {label}: {status} — {case}")
    sys.exit(int(bool(failures)))
