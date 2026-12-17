#!/usr/bin/env bash
# Runs a Gradle invocation and summarizes ONLY the JUnit reports written by that run.
#
# Usage: scripts/run-tests.sh [gradle tasks/args ...]      (default: :plugin:check)
#
# Environment:
#   RUN_TESTS_RERUN=0  do not pass --rerun-tasks. Up-to-date test tasks then write no
#                      new reports and are reported as "not executed by this run".
#
# Exit code is Gradle's exit code.
set -u -o pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

if [ "$#" -eq 0 ]; then
    GRADLE_ARGS=(":plugin:check")
else
    GRADLE_ARGS=("$@")
fi

RERUN_ARGS=()
if [ "${RUN_TESTS_RERUN:-1}" != "0" ]; then
    RERUN_ARGS=("--rerun-tasks")
fi

now() {
    python3 -c 'import time; print(f"{time.time():.6f}")'
}

RUN_START="$(now)"
echo "==> Running: ./gradlew ${RERUN_ARGS[*]+"${RERUN_ARGS[*]}"} ${GRADLE_ARGS[*]}"

./gradlew ${RERUN_ARGS[@]+"${RERUN_ARGS[@]}"} "${GRADLE_ARGS[@]}"
GRADLE_EXIT=$?

RUN_END="$(now)"
ELAPSED="$(python3 -c 'import sys; print(f"{float(sys.argv[2]) - float(sys.argv[1]):.2f}")' "$RUN_START" "$RUN_END")"

echo ""
echo "==> Gradle command finished in ${ELAPSED}s (exit code: ${GRADLE_EXIT})"

python3 - "$ROOT_DIR/plugin/build/test-results" "$RUN_START" "$GRADLE_EXIT" <<'PY'
import glob
import os
import sys
import xml.etree.ElementTree as ET

results_root = sys.argv[1]
run_start = float(sys.argv[2])
gradle_exit = int(sys.argv[3])

fresh_suites = {}
stale_suites = []
if os.path.isdir(results_root):
    for suite in sorted(os.listdir(results_root)):
        suite_dir = os.path.join(results_root, suite)
        if not os.path.isdir(suite_dir):
            continue
        xml_files = sorted(glob.glob(os.path.join(suite_dir, "TEST-*.xml")))
        fresh = [p for p in xml_files if os.path.getmtime(p) >= run_start]
        if fresh:
            fresh_suites[suite] = fresh
        elif xml_files:
            stale_suites.append(suite)

print("==> JUnit Test Summary (reports written by this run)")
if not fresh_suites:
    print("  No test reports were written by this run.")
    if gradle_exit != 0:
        print("  Tests did not complete: Gradle failed before any test task wrote a report")
        print("  (configuration, compilation, or non-test task failure). See Gradle output above.")
    else:
        print("  No test task executed in this invocation (not requested, or still up-to-date).")
if stale_suites:
    print(f"  Ignored stale reports from earlier runs (not produced by this run): {', '.join(stale_suites)}")

grand = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
grand_time = 0.0
failures = []

for suite, xml_files in fresh_suites.items():
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    suite_time = 0.0
    for xml_path in xml_files:
        try:
            root = ET.parse(xml_path).getroot()
        except ET.ParseError as exc:
            failures.append((suite, os.path.basename(xml_path), "XMLParseError", str(exc), ""))
            continue
        for key in totals:
            totals[key] += int(root.attrib.get(key, "0"))
        suite_time += float(root.attrib.get("time", "0.0"))
        for tc in root.findall("testcase"):
            test_id = f"{tc.attrib.get('classname', '')}#{tc.attrib.get('name', '')}"
            for tag in ("failure", "error"):
                node = tc.find(tag)
                if node is not None:
                    err_type = node.attrib.get("type", tag)
                    err_msg = (node.attrib.get("message") or "").strip()
                    body = (node.text or "").strip()
                    failures.append((suite, test_id, err_type, err_msg, body))
    passed = totals["tests"] - totals["failures"] - totals["errors"] - totals["skipped"]
    print(
        f"  [{suite}] total={totals['tests']} passed={passed} failed={totals['failures']} "
        f"errors={totals['errors']} skipped={totals['skipped']} time={suite_time:.2f}s"
    )
    for key in grand:
        grand[key] += totals[key]
    grand_time += suite_time

if fresh_suites:
    grand_passed = grand["tests"] - grand["failures"] - grand["errors"] - grand["skipped"]
    print(
        f"  [TOTAL] total={grand['tests']} passed={grand_passed} failed={grand['failures']} "
        f"errors={grand['errors']} skipped={grand['skipped']} time={grand_time:.2f}s"
    )

if failures:
    print("")
    print(f"==> Failed Tests ({len(failures)})")
    for idx, (suite, test_id, err_type, err_msg, body) in enumerate(failures, 1):
        print(f"  {idx}. [{suite}] {test_id}")
        print(f"     type: {err_type}")
        if err_msg:
            print(f"     message: {err_msg.splitlines()[0]}")
        if body:
            lines = body.splitlines()
            print("     details:")
            for line in lines[:15]:
                print(f"       {line}")
            if len(lines) > 15:
                print(f"       ... ({len(lines) - 15} more lines)")

print("")
if gradle_exit != 0 and not failures:
    print(f"==> BUILD FAILED (exit code {gradle_exit}) with no failing tests in this run's reports.")
    print("    The failure came from outside the tests (compilation, configuration, another task)")
    print("    or from a test task that stopped before writing reports. See Gradle output above.")
elif gradle_exit != 0:
    print(f"==> BUILD FAILED (exit code {gradle_exit}); see failed tests above.")
elif fresh_suites:
    print("==> BUILD SUCCESSFUL")
PY

exit "$GRADLE_EXIT"
