import os
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path[:0] = [str(Path(__file__).resolve().parents[1]), str(Path(__file__).resolve().parent)]
import test_check_overlap_scope as scope
from check_trial_complete import STAGES, verify
from overlap_compare import required_kinds


class TrialCompleteTest(unittest.TestCase):
    write = scope.ScopeEvidenceTest.write

    def setUp(self):
        config = patch.dict(os.environ, PERF_PROPERTY_FE_PATHS="true", PERF_COUNT_LIMIT="10000")
        config.start()
        self.addCleanup(config.stop)
        scope.ScopeEvidenceTest.setUp(self)
        rows = [
            f"{kind},고객 {size},{201 if kind == '등록' else 200},{start},12,/api/customers,"
            for start in (1, 3, 5) for size in ("대형", "중형", "소형") for kind in required_kinds()
        ]
        rows += [rows[0]] * (5800 - len(rows))
        self.write(
            "mixed-import-stages.csv", "began_epoch_ms,1", "stage,start_ms,finish_ms", "import,2,4",
            *(f"{stage},2,4" for stage in sorted(STAGES)))
        self.write("mixed-http-timeline.csv", "kind,segment,status,start_ms,latency_ms,route,failure", *rows)
        self.write("mixed-office-exposure.csv", "responses,checked_numbers,other_office,unknown,control_detected", "9,9,0,0,9")
        self.write("mixed-first-requests.csv", "target,route,first_ms", "홈 대형,/api/home,1")
        self.write("mixed-sweep-timeline.csv", "kind,segment,status", "홈,홈 대형,200")
        self.result("- 없음", 0)

    def result(self, footer, code, *body):
        self.write(
            "summary.md", *body, "> `mixed-customer-csv` 실행 결과: 상태 COMPLETED, 성공 10000, 실패 0, 제외 0",
            "", "## 실패한 구간", "", footer)
        self.write("exit-code.txt", str(code))

    def test_finished_trial_is_complete_even_when_it_missed_its_limits(self):
        verify(self.root)
        self.result("- 실패 구간 3개, 위 본문 참고", 1)
        file = self.root / "mixed-preview-attempts.csv"
        file.write_text(file.read_text(encoding="utf-8").replace("15000", "15805"), encoding="utf-8")
        verify(self.root)
        with self.assertRaises(ValueError):
            scope.verify(self.root)

    def test_missed_mixed_limits_differ_from_a_stopped_section(self):
        self.result("- 실패 구간 1개, 위 본문 참고", 1, "- 혼합 부하 SLO 미충족")
        verify(self.root)
        self.result(
            "- 실패 구간 1개, 위 본문 참고", 1, "구간 `mixedActiveUsers` 실패: AssertionError 수정 성공 응답 불일치")
        with self.assertRaisesRegex(ValueError, "stopped early"):
            verify(self.root)
        source = Path(__file__).resolve().parents[3] / "src/test/java/com/sairo/be/perf/ScalePerformanceTest.java"
        self.assertRegex(
            source.read_text(encoding="utf-8"),
            r'if \(!passed\) \{\s+failures\+\+;\s+PerfReport\.line\("- 혼합 부하 SLO 미충족"\);\s+\}\s+\}\);')

    def test_stopped_or_contradictory_trial_is_incomplete(self):
        for footer, code, body in (
            ("- 실패 구간 1개, 위 본문 참고", 1, ["구간 `mixedActiveUsers` 실패: ExecutionException TimeoutException"]),
            ("- 없음", 1, []),
            ("- 없음", 137, []),
            ("- 실패 구간 1개, 위 본문 참고", 0, []),
            ("", 1, []),
        ):
            with self.subTest(footer=footer, code=code):
                self.result(footer, code, *body)
                with self.assertRaises(ValueError):
                    verify(self.root)

    def test_process_stopped_right_after_the_timeline_is_incomplete(self):
        self.write("summary.md", "> `mixed-customer-csv` 실행 결과: 상태 COMPLETED, 성공 10000, 실패 0, 제외 0")
        self.write("exit-code.txt", "1")
        with self.assertRaises(ValueError):
            verify(self.root)

    def test_every_missing_evidence_file_is_incomplete(self):
        names = [file.name for file in self.root.iterdir()]
        self.assertEqual(10, len(names))
        for name in names:
            with self.subTest(name=name):
                file = self.root / name
                original = file.read_bytes()
                file.unlink()
                with self.assertRaises(OSError):
                    verify(self.root)
                file.write_bytes(original)

    def test_lost_samples_are_incomplete(self):
        for name, old, new in (
            ("mixed-http-timeline.csv", "방문,고객 소형,200,5,12,/api/customers,\n", ""),
            ("mixed-http-timeline.csv", "방문,고객 소형,200,5", "홈,고객 소형,200,5"),
            ("mixed-preview-attempts.csv", "mid-3", "mid-2"),
            ("mixed-import-steps.csv", "large-import-last,preview,200,15000\n", ""),
            ("mixed-import-steps.csv", "large-import-last,preview", "large-import,preview"),
            ("mixed-import-steps.csv", "mid-3,confirm-mapping", "mid-2,confirm-mapping"),
            *(("mixed-import-stages.csv", f"{stage},2,4\n", "") for stage in sorted(STAGES)),
            ("mixed-import-stages.csv", "execute,2,4", "execute,2,nan"),
            ("mixed-office-exposure.csv", "9,9,0,0,9\n", ""),
            ("mixed-first-requests.csv", "홈 대형,/api/home,1\n", ""),
        ):
            with self.subTest(name=name, old=old):
                file = self.root / name
                original = file.read_text(encoding="utf-8")
                self.assertIn(old, original)
                file.write_text(original.replace(old, new, 1), encoding="utf-8")
                with self.assertRaises(ValueError):
                    verify(self.root)
                file.write_text(original, encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
