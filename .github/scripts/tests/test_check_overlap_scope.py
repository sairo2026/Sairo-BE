import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from check_overlap_scope import verify


class ScopeEvidenceTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.write("mixed-import-stages.csv", "stage,start_ms,finish_ms", "import,2,4")
        self.write(
            "mixed-business-account-controls.csv",
            "distinct_accounts,distinct_offices,customer_version_matches",
            "100,26,100",
        )
        self.write("summary.md", "> `mixed-customer-csv` 실행 결과: 상태 COMPLETED, 성공 10000, 실패 0, 제외 0")
        self.write(
            "mixed-http-timeline.csv",
            "kind,segment,status,start_ms,latency_ms,route,failure",
            *(["목록,고객 대형,200,1,12,GET /api/customers,"] * 5799),
            "등록,고객 대형,201,5,35,POST /api/customers,",
        )
        offices = ["large-import", "mid-0", "mid-1", "mid-2", "mid-3"]
        previews = offices + ["large-import-last"]
        self.write(
            "mixed-preview-attempts.csv",
            "who,attempt,status,started_ms,elapsed_ms,retry_after_s",
            *(f"{who},1,200,3,15000," for who in previews),
        )
        self.write(
            "mixed-import-steps.csv",
            "who,step,status,total_ms",
            "large-import,mapping-suggestion,200,30",
            *(f"{who},confirm-mapping,200,17" for who in offices),
            *(f"{who},preview,200,15000" for who in previews),
        )

    def write(self, name, *data):
        (self.root / name).write_text("\n".join(data) + "\n", encoding="utf-8")

    def test_limit_inclusive(self):
        verify(self.root)

    def test_missing_duplicate_slow_and_failed_samples(self):
        changes = [
            ("mixed-http-timeline.csv", "등록,고객 대형,201,5,35,POST /api/customers,", ""),
            ("mixed-http-timeline.csv", ",201,5,", ",403,5,"),
            ("mixed-business-account-controls.csv", "100,26,100", "100,25,100"),
            ("mixed-business-account-controls.csv", "100,26,100", "99,26,99"),
            ("summary.md", "10000", "9999"),
            ("mixed-preview-attempts.csv", "mid-3", "mid-2"),
            ("mixed-preview-attempts.csv", "15000", "15001"),
            ("mixed-preview-attempts.csv", ",1,200,", ",2,200,"),
            ("mixed-preview-attempts.csv", ",1,200,", ",1,429,"),
            ("mixed-import-steps.csv", "large-import-last", "large-import"),
            ("mixed-import-steps.csv", "200,30", "200,15001"),
            ("mixed-import-steps.csv", "200,17", "500,17"),
        ]
        for name, old, new in changes:
            with self.subTest(name=name, change=new):
                file = self.root / name
                original = file.read_text(encoding="utf-8")
                self.assertIn(old, original)
                file.write_text(original.replace(old, new, 1), encoding="utf-8")
                with self.assertRaises(ValueError):
                    verify(self.root)
                file.write_text(original, encoding="utf-8")
