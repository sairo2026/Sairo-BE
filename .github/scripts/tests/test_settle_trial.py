from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


BASH = shutil.which("bash")
SCRIPTS = Path(__file__).resolve().parents[1]
RUN = r"""
source "$1"
PUBLISH=. PERF_ENFORCE="$2" HEAD_SHA=bbbb
status=0
shift 2
while (( $# )); do
  mkdir -p "$1"
  settle_trial "$1" "$2" "$3" || status=1
  shift 3
done
exit "$status"
"""


@unittest.skipUnless(BASH, "bash 필요")
class SettleTrialTest(unittest.TestCase):
    def settle(self, *trials, enforce="true"):
        with tempfile.TemporaryDirectory() as work:
            done = subprocess.run(
                [BASH, "-c", RUN, "bash", (SCRIPTS / "settle_trial.sh").as_posix(), enforce,
                 *(str(value) for trial in trials for value in trial)],
                cwd=work, capture_output=True, encoding="utf-8")
            root = Path(work)
            verdicts = {name: (root / name / "verdict.txt").read_text(encoding="utf-8").strip()
                        for name, _, _ in trials}
            return done.returncode, done.stdout, verdicts, (root / "verdicts.txt").read_text(encoding="utf-8")

    def test_failed_control_is_shown_but_does_not_fail_the_candidate(self):
        code, output, verdicts, report = self.settle(("1-s", "aaaa", 1), ("2-t", "bbbb", 0))
        self.assertEqual(0, code)
        self.assertEqual({"1-s": "미달", "2-t": "통과"}, verdicts)
        self.assertIn("::warning title=비교 대상 미달::1-s", output)
        self.assertIn("1-s 비교 대상 aaaa: 미달", report)
        self.assertIn("2-t 후보 bbbb: 통과", report)

    def test_one_failed_candidate_fails_the_run(self):
        code, _, verdicts, _ = self.settle(
            ("1-t", "bbbb", 1), ("2-s", "aaaa", 0), ("3-s", "aaaa", 0), ("4-t", "bbbb", 0))
        self.assertEqual(1, code)
        self.assertEqual("미달", verdicts["1-t"])

    def test_same_source_or_diagnostic_control_still_fails_the_run(self):
        self.assertEqual(1, self.settle(("1-s", "bbbb", 1))[0])
        self.assertEqual(1, self.settle(("1-s", "aaaa", 1), enforce="false")[0])

    def test_only_the_control_waits_longer_for_the_import(self):
        script = (SCRIPTS / "overlap_trials.sh").read_text(encoding="utf-8")
        trial = script.split('for variant in "${ORDER[@]}"; do\n  index=', 1)[1].split("\nset_disk 0 0", 1)[0]
        self.assertIn(
            'unset PERF_IMPORT_WAIT_SECONDS\n  if [[ "$variant" == "s" ]]; then\n'
            "    export PERF_IMPORT_WAIT_SECONDS=600\n  fi\n", trial)
        self.assertEqual(1, trial.count("export PERF_IMPORT_WAIT_SECONDS"))
        self.assertNotRegex(trial.replace("|| status=1\ndone", ""), r"(?<!trial_)status=1")


if __name__ == "__main__":
    unittest.main()
