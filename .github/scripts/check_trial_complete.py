"""Fail closed unless a trial was measured to the end, whether or not it met its limits."""
import math
import re
import sys
from pathlib import Path

from check_overlap_scope import IMPORT_STEPS, PREVIEWS, rows
from overlap_compare import load_trial, missing_samples, required_kinds

STAGES = {"upload", "mapping-suggestion", "confirm-mapping", "preview-page0", "preview-last", "execute"}


def verify(path):
    summary = (path / "summary.md").read_text(encoding="utf-8").splitlines()
    aborted = [line for line in summary if re.match(r"구간 `[^`]+` 실패:", line)]
    if aborted:
        raise ValueError(f"A section stopped early: {aborted[0]}")
    if summary.count("## 실패한 구간") != 1:
        raise ValueError("Missing final verdict section")
    footer = [line for line in summary[summary.index("## 실패한 구간") + 1:] if line.strip()]
    if len(footer) != 1 or not re.fullmatch(r"- 없음|- 실패 구간 [1-9]\d*개, 위 본문 참고", footer[0]):
        raise ValueError("Invalid final verdict section")
    code = (path / "exit-code.txt").read_text(encoding="utf-8").strip()
    if code not in ("0", "1") or (code == "0") != (footer[0] == "- 없음"):
        raise ValueError("The process result does not match the final verdict")
    trial = load_trial(path)
    if len(trial[2]) != 5800:
        raise ValueError(f"Expected 5800 mixed requests, found {len(trial[2])}")
    if set(trial[1]) != STAGES or any(
        not all(map(math.isfinite, stage)) or not 0 <= stage[0] <= stage[1] for stage in trial[1].values()
    ):
        raise ValueError("Missing or invalid import stages")
    gaps = list(missing_samples(trial, required_kinds()))
    if gaps:
        raise ValueError(f"Missing samples: {', '.join(gaps)}")
    if sum(line.startswith("> `mixed-customer-csv` 실행 결과: ") for line in summary) != 1:
        raise ValueError("Missing import outcome")
    if len(rows(path, "business-account-controls")) != 1:
        raise ValueError("Missing account controls")
    if len(rows(path, "office-exposure")) != 1:
        raise ValueError("Missing office exposure result")
    for name in ("first-requests", "sweep-timeline"):
        if not rows(path, name):
            raise ValueError(f"Empty {name}")
    if {row["who"] for row in rows(path, "preview-attempts")} != set(PREVIEWS):
        raise ValueError("Missing preview attempts")
    if {(row["who"], row["step"]) for row in rows(path, "import-steps")} != IMPORT_STEPS:
        raise ValueError("Missing import steps")


if __name__ == "__main__":
    try:
        verify(Path(sys.argv[1]))
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(f"{sys.argv[1]} 미완결: {error}", file=sys.stderr)
        sys.exit(1)
