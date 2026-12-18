import csv
import math
from pathlib import Path


def rows(path):
    with path.open(newline="", encoding="utf-8") as source:
        return list(csv.DictReader(source))


root = Path("v93-scale-proof")
stages = rows(root / "stages.csv")
required = {
    "v94-v114", "v115-deferred-ddl", "v116-deferred-ddl",
    "backfill-v101.sql", "build-v101.sql", "build-v114.sql",
    "build-customer-search-v103", "build-customer-search-v107",
    "build-customer-search-v109", "build-customer-search-v111",
    "backfill-v109.sql", "backfill-v110.sql", "reconcile-v112.sql",
    "backfill-v115.sql", "build-v116.sql", "v115-backfill-v116-index-and-grants",
}
missing = required - {stage["phase"] for stage in stages}
if missing:
    raise SystemExit(f"미수집 실행 구간: {', '.join(sorted(missing))}")
failed = []
for relation in ("customer", "property", "contract", "role", "task"):
    required_samples = (
        {"build-v116.sql"} if relation == "task"
        else {"backfill-v101.sql", "backfill-v109.sql", "backfill-v110.sql", "backfill-v115.sql"}
    )
    writes = rows(root / f"{relation}.csv")
    v109_writes = root / f"v109-{relation}.csv"
    if v109_writes.is_file():
        writes.extend(rows(v109_writes))
    for stage in stages:
        start = int(stage["started_epoch_ms"])
        end = start + int(stage["elapsed_ms"])
        measured = [write for write in writes if start <= int(write["epoch_ms"]) < end]
        if not measured:
            print(f"{stage['phase']} {relation}: 표본 0")
            if stage["phase"] in required_samples:
                failed.append(f"{stage['phase']} {relation} 쓰기 표본 없음")
            continue
        durations = sorted(int(write["elapsed_ms"]) for write in measured)
        p95 = durations[math.ceil(0.95 * len(durations)) - 1]
        errors = sum(write["outcome"] != "ok" for write in measured)
        sql_durations = sorted(
            float(write["postgres_statement_ms"]) for write in measured
            if write.get("postgres_statement_ms")
        )
        postgres_p95 = (
            f"{sql_durations[math.ceil(0.95 * len(sql_durations)) - 1]:.3f}ms"
            if sql_durations else "표본 없음"
        )
        print(
            f"{stage['phase']} {relation}: {len(durations)}건 p95 {p95}ms 최대 {durations[-1]}ms 오류 {errors}건, "
            f"PostgreSQL 문장 합계 p95 {postgres_p95} ({len(sql_durations)}건)"
        )
        if stage["phase"] in required and (errors or p95 > 500):
            failed.append(f"{stage['phase']} {relation} 쓰기 미달")
if failed:
    raise SystemExit("\n".join(failed))
