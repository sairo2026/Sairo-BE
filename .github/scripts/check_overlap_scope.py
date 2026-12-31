"""Fail closed on incomplete full-scale overlap evidence, including diagnostics."""
import csv
import sys
from collections import Counter
from pathlib import Path

from overlap_compare import load_trial, ok


def rows(path, name):
    with (path / f"mixed-{name}.csv").open(encoding="utf-8", newline="") as handle:
        return list(csv.DictReader(handle))


def verify(path):
    _, _, traffic = load_trial(path)
    if len(traffic) != 5800 or any(not ok(kind, status) for kind, _, status, _, _ in traffic):
        raise ValueError("Expected 5800 successful mixed requests")
    if rows(path, "business-account-controls") != [
        {"distinct_accounts": "100", "distinct_offices": "26", "customer_version_matches": "100"}
    ]:
        raise ValueError("Expected 100 accounts with matching versions across 26 offices")
    summary = (path / "summary.md").read_text(encoding="utf-8").splitlines()
    if summary.count("> `mixed-customer-csv` 실행 결과: 상태 COMPLETED, 성공 10000, 실패 0, 제외 0") != 1:
        raise ValueError("Missing or inconsistent 10000-row import outcome")
    expected = {"large-import", "large-import-last", *(f"mid-{i}" for i in range(4))}
    attempts = rows(path, "preview-attempts")
    if Counter(row["who"] for row in attempts) != Counter(expected) or any(
        row["status"] != "200" or row["attempt"] != "1" or not 0 <= int(row["elapsed_ms"]) <= 15000
        for row in attempts
    ):
        raise ValueError("Expected six successful first preview attempts within 15 seconds")
    steps = rows(path, "import-steps")
    controls = {("large-import", "mapping-suggestion")}
    controls.update((who, "confirm-mapping") for who in expected if who != "large-import-last")
    controls.update((who, "preview") for who in expected)
    if Counter((row["who"], row["step"]) for row in steps) != Counter(controls) or any(
        row["status"] != "200" or not 0 <= int(row["total_ms"]) <= 15000 for row in steps
    ):
        raise ValueError("Missing, invalid or slow mapping/preview step")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
