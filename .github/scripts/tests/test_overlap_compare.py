import contextlib
import importlib.util
import io
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("compare", SCRIPTS / "overlap_compare.py")
compare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compare)


class OverlapTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        config = patch.dict(
            os.environ,
            PERF_26_OFFICES="true",
            PERF_PROPERTY_FE_PATHS="true",
            PERF_COUNT_LIMIT="10000",
            TRIAL_ORDER="a,b,b",
        )
        config.start()
        self.addCleanup(config.stop)
        for name in ("1-a", "2-b", "3-b"):
            self.trial(name)

    def trial(self, name, skip=lambda start, size, kind: False):
        path = self.root / name
        path.mkdir(exist_ok=True)
        (path / "sha.txt").write_text("abc\n", encoding="utf-8")
        (path / "mixed-import-stages.csv").write_text("import,10,20\n", encoding="utf-8")
        rows = ["kind,segment,status,start_ms,latency_ms,route,failure"]
        for size in ("대형", "중형", "소형"):
            for start in (9, 10, 20, 21):
                for kind in (["목록"] if start == 9 else compare.required_kinds()):
                    if not skip(start, size, kind):
                        status = 201 if kind == "등록" else 200
                        rows.append(f"{kind},고객 {size},{status},{start},12,/api/customers,")
        (path / "mixed-http-timeline.csv").write_text("\n".join(rows), encoding="utf-8")

    def report(self):
        stream = io.StringIO()
        with patch.object(sys, "argv", ["compare", str(self.root)]), contextlib.redirect_stdout(stream):
            code = compare.main()
        return code, stream.getvalue()

    def test_all_three_phases_and_enabled_kinds(self):
        code, report = self.report()
        self.assertEqual(0, code)
        self.assertIn("## CSV 반입 전", report)
        for label in ("소형 계약", "소형 고객 검색", "중형 방문", "전체 정확 건수", "홈 달력", "알림 건수"):
            self.assertEqual(3, report.count(f"| {label} |"), label)
        self.assertIn("| 소형 방문 | 2건", report)  # Both window boundaries are inclusive.

    def test_missing_samples_are_not_hidden_by_other_trials(self):
        for start, phase in ((9, "before"), (10, "overlap"), (21, "after")):
            with self.subTest(phase=phase):
                self.trial(
                    "2-b",
                    lambda t, size, kind: size == "소형"
                    and (t in (10, 20) if start == 10 else t == start)
                    and (start == 9 or kind == "계약"),
                )
                code, report = self.report()
                self.assertEqual(1, code)
                self.assertIn(f"2-b {phase} 소형", report)

    def test_legacy_profile_does_not_require_small_office(self):
        os.environ["PERF_26_OFFICES"] = "false"
        for name in ("1-a", "2-b", "3-b"):
            self.trial(name, lambda t, size, kind: size == "소형")
        self.assertEqual(0, self.report()[0])

    def test_archived_26_office_run_uses_seed_manifest_without_ci_variables(self):
        (self.root / "seed-counts.csv").write_text("GENERAL,26,1000,1000,1000,1000\n")
        self.trial("1-a", lambda t, size, kind: size == "소형" and kind == "정확 건수")
        with patch.dict(os.environ, {}, clear=True):
            code, report = self.report()
        self.assertEqual(1, code)
        self.assertIn("1-a overlap 소형 정확 건수", report)

    def test_missing_trial_is_not_silently_skipped(self):
        (self.root / "2-b" / "mixed-import-stages.csv").unlink()
        code, report = self.report()
        self.assertEqual(1, code)
        self.assertIn("2-b 시도 자료 오류", report)

    def test_release_statistics_leave_out_incomplete_trials(self):
        os.environ["PERF_ENFORCE"] = "true"
        for name, verdict in (("1-a", "미달"), ("2-b", "통과"), ("3-b", "통과")):
            (self.root / name / "verdict.txt").write_text(verdict + "\n", encoding="utf-8")
        code, report = self.report()
        self.assertEqual(0, code)
        self.assertIn("시도 1-a", report)
        (self.root / "1-a" / "verdict.txt").write_text("미완결\n", encoding="utf-8")
        (self.root / "2-b" / "verdict.txt").unlink()
        code, report = self.report()
        self.assertEqual(1, code)
        for name in ("1-a", "2-b"):
            self.assertIn(f"{name} 시도 자료 오류", report)
            self.assertNotIn(f"- 시도 {name}", report)

    def test_archived_release_keeps_its_plan_without_ci_variables(self):
        for name in ("1-a", "2-b", "3-b"):
            (self.root / name / "verdict.txt").write_text("통과\n", encoding="utf-8")
        (self.root / "3-b" / "verdict.txt").write_text("미완결\n", encoding="utf-8")
        with patch.dict(os.environ, {}, clear=True):
            code, report = self.report()
            self.assertEqual(1, code)
            self.assertIn("3-b 시도 자료 오류 (미완결)", report)
            self.assertNotIn("- 시도 3-b", report)
            (self.root / "3-b" / "verdict.txt").write_text("통과\n", encoding="utf-8")
            (self.root / "trial-plan.txt").write_text("enforce=true\norder=a,b,b\n", encoding="utf-8")
            self.assertEqual(0, self.report()[0])
            (self.root / "2-b" / "verdict.txt").unlink()
            code, report = self.report()
            self.assertEqual(1, code)
            self.assertIn("2-b 시도 자료 오류", report)
            (self.root / "trial-plan.txt").write_text("enforce=true\norder=a,b,b,a\n", encoding="utf-8")
            self.assertIn("4-a 시도 자료 오류", self.report()[1])

    def test_summary_uses_contract_and_visit_300_ms_limit(self):
        script = (SCRIPTS / "overlap_trials.sh").read_text(encoding="utf-8")
        awk = script.split("awk -F'|' '$2 ~ ", 1)[1].split("}' ", 1)[0]
        summary = "\n".join(
            f"| {phase} | {kind} | 소형 | 1 | 0 | 100 | {ms} | {ms} | 통과 |"
            for phase in ("before", "overlap", "after")
            for kind, ms in (("계약", 300), ("방문", 301), ("계약", 301), ("검색", 500))
        )
        result = subprocess.run(
            ["awk", "-F|", "$2 ~ " + awk + "}"],
            input=summary + "\n",
            encoding="utf-8",
            capture_output=True,
            check=True,
        )
        self.assertEqual(6, result.stdout.count("p95 기준 300ms"))
        self.assertEqual(6, result.stdout.count("| 301 | 301 |"))
        self.assertNotIn("검색", result.stdout)


if __name__ == "__main__":
    unittest.main()
