import csv
import json
import os
import sys
from pathlib import Path

signals, backend = map(Path, sys.argv[1:])


def rows(file):
    with file.open(encoding="utf-8", newline="") as source:
        return list(csv.DictReader(source))


report = json.loads((signals / "results.json").read_text(encoding="utf-8"))
start = json.loads((signals / "start.json").read_text(encoding="utf-8"))
stopped = json.loads((signals / "load-stopped.json").read_text(encoding="utf-8"))
actors = rows(backend / "g10-actor-windows.csv")
imports = rows(backend / "mixed-import-verification.csv")
errors = list(report["issues"])

if (
    report["backendExecutionSha"] != os.environ["PERF_G10_EXECUTION_SHA"]
    or report["backendProductSha"] != os.environ["PERF_G10_PRODUCT_SHA"]
    or report["frontendSha"] != os.environ["PERF_G10_FRONTEND_SHA"]
    or start["activeHttpUsers"] != 99
    or len({actor["actor"] for actor in actors}) != 99
    or len(actors) != 99
    or any(int(actor["http_count"]) < 120 for actor in actors)
):
    errors.append("고정 SHA 또는 99명 활동 HTTP 원본 미충족")

expected = {(path, cache) for path in ("/customers", "/properties", "/home") for cache in ("fresh", "warm")}
suites = report["suites"]
actual = {(suite["path"], suite["cache"]) for suite in suites}
if (
    actual != expected
    or len(suites) != len(expected)
    or any(len(suite["samples"]) != 20 or suite["rejected"] for suite in suites)
):
    errors.append("고객·매물·홈의 새 프로필과 예열 표본이 각각 20건이 아닙니다.")

active_from = max(int(actor["first_epoch_ms"] or 0) for actor in actors)
active_through = min(int(actor["last_response_epoch_ms"] or 0) for actor in actors)
from_ms = max(active_from, start["startedAtEpochMs"])
through_ms = min(active_through, stopped["stoppedAtEpochMs"])
samples = [sample for suite in suites for sample in suite["samples"]]
if any(not from_ms <= s["startEpochMs"] <= s["endEpochMs"] <= through_ms for s in samples):
    errors.append("브라우저 표본이 99명 활동 HTTP의 공통 구간을 벗어났습니다.")

if len(imports) != 1 or (
    imports[0]["status"], imports[0]["succeeded"], imports[0]["failed"], imports[0]["skipped"]
) != ("COMPLETED", "10000", "0", "0"):
    errors.append("원본 CSV 실제 1만 행 저장과 실패·제외 0이 확인되지 않습니다.")
    during_write = 0
else:
    write_from = float(imports[0]["first_write_epoch"]) * 1000
    write_through = float(imports[0]["last_write_epoch"]) * 1000
    during_write = sum(s["startEpochMs"] <= write_through and s["endEpochMs"] >= write_from for s in samples)
    if during_write == 0:
        errors.append("CSV DB 쓰기와 실제로 겹치는 브라우저 표본이 없습니다.")

print(json.dumps(
    {"actors": len(actors), "samples": len(samples), "samplesOverlappingImportWrites": during_write,
     "activeFromEpochMs": from_ms, "activeThroughEpochMs": through_ms, "errors": errors},
    ensure_ascii=False,
))
raise SystemExit(bool(errors))
