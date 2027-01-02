"""Report the first large-office HTTP request separately from replayed COUNT plans."""
import csv
from datetime import datetime, timezone
from pathlib import Path
import re
import sys


COUNT = "SELECT c.office_id FROM contract c"
INDEX = {"s": "ix_contract_office_created_active", "t": "ix_contract_active_office_count"}
PLAN = re.compile(r"^(\d+-\d+-\d+ [\d:.]+) UTC .*duration: ([\d.]+) ms  plan:")


def actual_scan(plan):
    scan = re.search(r"Index Only Scan using (\w+) on contract c .*actual time=.* rows=200000 loops=1\)", plan)
    if not scan:
        raise ValueError("Expected the full large-office count on an index-only plan")
    buffers = re.search(r"Buffers: shared (.*)", plan)
    if not buffers:
        raise ValueError("Missing buffer counters")
    counts = dict(re.findall(r"(hit|read)=(\d+)", buffers[1]))
    return scan[1], int(counts.get("hit", 0)), int(counts.get("read", 0))


def plans_during(lines, start, end):
    duration = None
    block = []
    for line in lines:
        if line.startswith(("\t", " ")):
            if duration is not None:
                block.append(line)
            continue
        if duration is not None:
            yield duration, "".join(block)
            duration = None
            block.clear()
        match = PLAN.match(line)
        if match:
            finished = datetime.fromisoformat(match[1]).replace(tzinfo=timezone.utc).timestamp() * 1000
            elapsed = float(match[2])
            if start - 1 <= finished - elapsed <= finished <= end + 1:
                duration = elapsed
    if duration is not None:
        yield duration, "".join(block)


def logged_count(lines, start, end):
    # auto_explain records query completion times. Only accept a single 200k-row
    # COUNT wholly inside this request. A missing slow plan is not a zero time.
    found = []
    for duration, plan in plans_during(lines, start, end):
        if COUNT not in plan or "rows=200000 loops=1)" not in plan:
            continue
        name, hits, reads = actual_scan(plan)
        io = re.search(r"I/O Timings: shared read=([\d.]+)", plan)
        found.append((duration, name, hits, reads, float(io[1]) if io else None))
    if len(found) > 1:
        raise ValueError("Ambiguous first contract COUNT")
    return found[0] if found else (None,) * 5


def report(path, variant):
    with (path / "mixed-import-stages.csv").open(encoding="utf-8") as handle:
        label, epoch = next(csv.reader(handle))
        if label != "began_epoch_ms":
            raise ValueError("Missing mixed run start")
    with (path / "mixed-http-timeline.csv").open(encoding="utf-8") as handle:
        first = min(
            (row for row in csv.DictReader(handle)
             if row["route"] == "GET /api/contracts" and row["segment"] == "계약 대형"),
            key=lambda row: float(row["start_ms"]),
        )
    if first["status"] != "200":
        raise ValueError("First contract request failed")
    start = int(epoch) + float(first["start_ms"])
    elapsed = float(first["latency_ms"])
    with (path / "postgres.log").open(encoding="utf-8", errors="replace") as handle:
        observed = logged_count(handle, start, start + elapsed)
    plans = [file.read_text(encoding="utf-8") for file in (path / "plans").glob("mixed.large.contract.list-*.txt")]
    replay, = [actual_scan(plan) for plan in plans if COUNT in plan]
    if replay[0] != INDEX[variant] or observed[1] not in (None, INDEX[variant]):
        raise ValueError("Unexpected contract count index")
    # The aggregate spans all offices and warm-up. It is never the timing of this HTTP call.
    with (path / "pgss-pre-import.csv").open(encoding="utf-8") as handle:
        totals = [row for row in csv.DictReader(handle) if COUNT in row["query"]]
    combined = (int(totals[0]["calls"]), float(totals[0]["max_ms"])) if len(totals) == 1 else (None, None)
    return [variant, elapsed, *observed, *replay, *combined]


if __name__ == "__main__":
    writer = csv.writer(sys.stdout, lineterminator="\n")
    writer.writerow(["variant", "first_http_ms", "logged_count_ms", "logged_index", "logged_hit",
                     "logged_read", "logged_read_ms", "replay_index", "replay_hit", "replay_read",
                     "pre_import_all_office_calls", "pre_import_all_office_max_ms"])
    writer.writerow(report(Path(sys.argv[1]), sys.argv[2]))
