import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from report import CATEGORIES, SOURCES, InputError, build_report


HERE = Path(__file__).resolve().parent


def aggregate(metric="visits_by_status", kind="synthetic", counts=(28, 19, 11, 0)):
    return {
        "schema_version": 1,
        "dataset_kind": kind,
        "source": SOURCES[kind],
        "reporting_month": "2026-11",
        "metric": metric,
        "cells": [
            {"category": category, "count": count, "distinct_office_count": min(5, count)}
            for category, count in zip(CATEGORIES[metric], counts)
        ],
    }


def run_cli(path, kind="synthetic"):
    return subprocess.run(
        [sys.executable, "-B", str(HERE / "report.py"), "--dataset-kind", kind, str(path)],
        capture_output=True,
        text=True,
        check=False,
    )


class ReportTests(unittest.TestCase):
    def test_example_cli(self):
        result = run_cli(HERE / "synthetic-example.json")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stderr, "")
        output = json.loads(result.stdout)
        self.assertEqual(output["reporting_month"], "2026-11")
        self.assertEqual(output["dataset_kind"], "synthetic")
        self.assertEqual(output["source"], "synthetic_fixture")
        self.assertEqual(
            output["cells"],
            [
                {"category": "requested", "count_band": "20-49"},
                {"category": "confirmed", "count_band": "10-19"},
                {"category": "cancelled", "count_band": None},
                {"category": "other_or_unknown", "count_band": None},
            ],
        )
        self.assertEqual(
            set(output), {"schema_version", "dataset_kind", "source", "reporting_month", "metric", "cells"}
        )

    def test_distinct_offices_drive_disclosure_in_both_modes(self):
        for kind in SOURCES:
            # Exercise public-mode validation with fabricated totals too.
            with self.subTest(kind=kind):
                payload = aggregate(kind=kind, counts=(10_000, 5, 4, 0))
                payload["cells"][0]["distinct_office_count"] = 4
                report = build_report(payload, kind)
                self.assertEqual(report["dataset_kind"], kind)
                self.assertEqual(report["source"], SOURCES[kind])
                self.assertEqual(
                    [cell["count_band"] for cell in report["cells"]], [None, "5-9", None, None]
                )

    def test_parallel_breakdowns_do_not_expose_exact_totals(self):
        first_region = aggregate("inventory_by_region", counts=(22, 29, 3))
        second_region = aggregate("inventory_by_region", counts=(22, 29, 4))
        first_type = aggregate("inventory_by_property_type", counts=(12, 17, 20, 5))
        second_type = aggregate("inventory_by_property_type", counts=(13, 17, 20, 5))
        self.assertEqual(build_report(first_region, "synthetic"), build_report(second_region, "synthetic"))
        self.assertEqual(build_report(first_type, "synthetic"), build_report(second_type, "synthetic"))

    def test_kind_source_mismatch_and_mixed_batch_are_rejected(self):
        synthetic = aggregate()
        public = aggregate(kind="public")
        for report, kind in ((synthetic, "public"), (public, "synthetic"), ([synthetic, public], "public")):
            with self.subTest(kind=kind), self.assertRaises(InputError):
                build_report(report, kind)
        public["source"] = "synthetic_fixture"
        with self.assertRaises(InputError):
            build_report(public, "public")

    def test_rejects_extra_fields_at_any_level(self):
        for field in ("office_id", "customer_email", "address", "notes", "raw_rows", "total"):
            with self.subTest(level="report", field=field), self.assertRaises(InputError):
                build_report({**aggregate(), field: "private input"}, "synthetic")
            with self.subTest(level="cell", field=field), self.assertRaises(InputError):
                payload = aggregate()
                payload["cells"][0][field] = "private input"
                build_report(payload, "synthetic")

    def test_rejects_duplicate_missing_and_unknown_categories(self):
        duplicate = aggregate()
        duplicate["cells"][1]["category"] = duplicate["cells"][0]["category"]
        missing = aggregate()
        missing["cells"].pop()
        unknown = aggregate()
        unknown["cells"][0]["category"] = "street address"
        for payload in (duplicate, missing, unknown):
            with self.subTest(payload=payload), self.assertRaises(InputError):
                build_report(payload, "synthetic")

    def test_rejects_undeclared_metric_unsupported_version_and_nonmonthly_period(self):
        for field, value in (
            ("metric", "raw_contracts"),
            ("schema_version", True),
            ("schema_version", 2),
            ("reporting_month", "0000-11"),
            ("reporting_month", "2026-00"),
            ("reporting_month", "2026-13"),
            ("reporting_month", "2026-1"),
            ("reporting_month", "2026-11-01"),
            ("reporting_month", "2026-W01"),
        ):
            with self.subTest(field=field, value=value), self.assertRaises(InputError):
                build_report({**aggregate(), field: value}, "synthetic")

    def test_rejects_invalid_counts(self):
        for count, offices in ((True, 1), (5, False), (5.0, 5), ("5", 5), (-1, -1), (4, 5), (5, 0)):
            with self.subTest(count=count, offices=offices), self.assertRaises(InputError):
                payload = aggregate()
                payload["cells"][0].update(count=count, distinct_office_count=offices)
                build_report(payload, "synthetic")

        payload = aggregate("offices_by_workload", counts=(8, 0, 0, 0))
        with self.assertRaises(InputError):
            build_report(payload, "synthetic")
        payload["cells"][0]["distinct_office_count"] = 8
        self.assertEqual(build_report(payload, "synthetic")["cells"][0]["count_band"], "5-9")

    def test_cli_fails_without_echoing_input(self):
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / "sample.json"
            for data in (
                '{"schema_version": 1, "schema_version": 1, "address": "private input"}',
                '{"address": "private input"',
                '{"address": "private input"}',
            ):
                with self.subTest(data=data):
                    file.write_text(data, encoding="utf-8")
                    result = run_cli(file)
                    self.assertEqual(result.returncode, 2)
                    self.assertEqual(result.stdout, "")
                    self.assertNotIn("private input", result.stderr)


if __name__ == "__main__":
    unittest.main()
