from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest


BASH = shutil.which("bash")
SCRIPTS = Path(__file__).resolve().parents[1]
RUN = r"""
source "$1"
PUBLISH=.
base="$2" head="$3" enforce="$4"
status=0
shift 4
while (( $# )); do
  mkdir -p "$1"
  control=false
  if release_control "${1##*-}" "$enforce" "$base" "$head"; then control=true; fi
  echo "$1 control=$control"
  sha=bbbb
  if [[ "${1##*-}" == s ]]; then sha=aaaa; fi
  settle_trial "$1" "$sha" "$control" "$2" "$3" || status=1
  shift 3
done
exit "$status"
"""


@unittest.skipUnless(BASH, "bash 필요")
class SettleTrialTest(unittest.TestCase):
    def settle(self, *trials, base="tree-a", head="tree-b", enforce="true"):
        with tempfile.TemporaryDirectory() as work:
            done = subprocess.run(
                [BASH, "-c", RUN, "bash", (SCRIPTS / "settle_trial.sh").as_posix(), base, head, enforce,
                 *(str(value) for trial in trials for value in trial)],
                cwd=work, capture_output=True, encoding="utf-8")
            root = Path(work)
            verdicts = [(root / name / "verdict.txt").read_text(encoding="utf-8").strip() for name, _, _ in trials]
            return done.returncode, done.stdout, verdicts, (root / "verdicts.txt").read_text(encoding="utf-8")

    def test_control_miss_is_only_a_warning(self):
        code, output, verdicts, report = self.settle(("1-s", "true", 1), ("2-t", "true", 0))
        self.assertEqual((0, ["미달", "통과"]), (code, verdicts))
        self.assertIn("::warning title=비교 대상 미달::1-s", output)
        self.assertIn("1-s 비교 대상 aaaa: 미달", report)
        self.assertIn("2-t 후보 bbbb: 통과", report)

    def test_incomplete_control_fails_the_run(self):
        for failed in (0, 1):
            code, output, verdicts, _ = self.settle(("1-s", "false", failed), ("2-t", "true", 0))
            self.assertEqual((1, ["미완결", "통과"]), (code, verdicts))
            self.assertNotIn("::warning", output)

    def test_any_failed_or_incomplete_candidate_fails_the_run(self):
        code, _, verdicts, report = self.settle(("1-t", "true", 1), ("2-s", "true", 0), ("3-t", "true", 0))
        self.assertEqual((1, ["미달", "통과", "통과"]), (code, verdicts))
        self.assertIn("1-t 후보 bbbb: 미달", report)
        code, _, verdicts, _ = self.settle(("1-t", "false", 0), ("2-s", "true", 0))
        self.assertEqual((1, ["미완결", "통과"]), (code, verdicts))

    def test_same_source_and_diagnostics_get_no_exception(self):
        for change in ({"head": "tree-a"}, {"base": ""}, {"enforce": "false"}):
            with self.subTest(change=change):
                code, output, _, _ = self.settle(("1-s", "true", 1), **change)
                self.assertEqual(1, code)
                self.assertIn("1-s control=false", output)

    def test_wait_and_exception_share_one_decision(self):
        script = (SCRIPTS / "overlap_trials.sh").read_text(encoding="utf-8")
        trial = script.split('for variant in "${ORDER[@]}"; do\n  index=', 1)[1].split("\nset_disk 0 0", 1)[0]
        self.assertIn(
            '  control=false\n  unset PERF_IMPORT_WAIT_SECONDS\n'
            '  if release_control "$variant" "$PERF_ENFORCE" "$base_tree" "$head_tree"; then\n'
            "    control=true\n    export PERF_IMPORT_WAIT_SECONDS=600\n  fi\n", trial)
        self.assertEqual(1, script.count("release_control"))
        self.assertEqual(1, script.count("export PERF_IMPORT_WAIT_SECONDS"))
        self.assertIn('settle_trial "$index-$variant" "$sha" "$control" "$complete" "$trial_status" || status=1', trial)
        self.assertNotRegex(trial.replace("|| status=1\ndone", ""), r"(?<!trial_)status=1")

    def test_an_existing_trial_directory_is_rejected(self):
        script = (SCRIPTS / "overlap_trials.sh").read_text(encoding="utf-8")
        start = script.index('  result="$PUBLISH/${index}-${variant}"')
        create = script[start:script.index("  unset PERF_EXPECTED_INDEXES", start)]
        with tempfile.TemporaryDirectory() as work:
            command = f"PUBLISH=. index=2 variant=t sha=$1\n{create}"
            for sha, code in (("aaaa", 0), ("bbbb", 1)):
                done = subprocess.run([BASH, "-c", command, "bash", sha], cwd=work, capture_output=True)
                self.assertEqual(code, done.returncode)
            self.assertEqual("aaaa\n", (Path(work) / "2-t/sha.txt").read_text(encoding="utf-8"))


@unittest.skipUnless(BASH, "bash 필요")
class ReleaseInputsTest(unittest.TestCase):
    def check(self, **inputs):
        env = {**os.environ, "ENFORCE_OVERLAP_SLO": "true", "MODE": "distinct-same-read-26", "BASE_SHA": "a" * 40, **inputs}
        script = (SCRIPTS / "check_release_inputs.sh").as_posix()
        return subprocess.run([BASH, script], env=env, capture_output=True).returncode

    def test_release_needs_the_overlap_mode_and_an_explicit_base(self):
        self.assertEqual(0, self.check())
        self.assertEqual(0, self.check(ENFORCE_OVERLAP_SLO="false", MODE="current-only", BASE_SHA=""))
        for inputs in ({"MODE": "current-only"}, {"MODE": "contract-count-26"}, {"MODE": ""},
                       {"BASE_SHA": ""}, {"BASE_SHA": "main"}, {"BASE_SHA": "a" * 39}):
            with self.subTest(inputs=inputs):
                self.assertNotEqual(0, self.check(**inputs))

    def test_release_always_runs_the_overlap_job_and_rejects_the_same_source(self):
        workflow = (SCRIPTS.parent / "workflows/scale-performance.yml").read_text(encoding="utf-8")
        measure, overlap = workflow.split("\n  measure:\n", 1)[1].split("\n  overlap:\n", 1)
        self.assertTrue(measure.startswith("    if: ${{ !inputs.enforce_overlap_slo && "))
        self.assertTrue(overlap.startswith("    if: ${{ inputs.enforce_overlap_slo || "))
        self.assertLess(overlap.index("check_release_inputs.sh"), overlap.index("Set up JDK 21"))
        script = (SCRIPTS / "overlap_trials.sh").read_text(encoding="utf-8")
        self.assertLess(script.index("check_release_inputs.sh"), script.index("FETCH_HEAD"))
        same = script.index('"$PERF_ENFORCE" == true && "$base_tree" == "$head_tree"')
        self.assertLess(same, script.index("ScalePerformanceTest.seed"))


if __name__ == "__main__":
    unittest.main()
