#!/usr/bin/env python3
import csv
import glob
import os
import re
import sys

diag = sys.argv[1]
publish = sys.argv[2]


def read(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as handle:
            return handle.read()
    except OSError:
        return ""


def fio_latency_ms():
    rows = {}
    try:
        with open(os.path.join(diag, "runner-fio.csv"), encoding="utf-8") as handle:
            for row in csv.DictReader(handle):
                rows[row["job"].strip('"')] = row
    except OSError:
        return rows, None
    base = rows.get("docker-root:rand8k-qd1")
    return rows, (float(base["clat_p50_us"].strip('"')) / 1000.0 if base else None)


def cold_probe_rows():
    out = []
    for path in sorted(glob.glob(os.path.join(publish, "*", "cold-*", "result.txt"))):
        text = read(path)
        name = os.path.basename(os.path.dirname(path))[5:]
        execution = re.search(r"Execution Time: ([0-9.]+) ms", text)
        planning = re.search(r"Planning Time: ([0-9.]+) ms", text)
        buffers = re.search(r"Buffers: shared([^\n]*)", text)
        top = buffers.group(1) if buffers else ""
        reads = [int(v) for v in re.findall(r"read=(\d+)", top)]
        hits = [int(v) for v in re.findall(r"hit=(\d+)", top)]
        io_read = re.findall(r"I/O Timings: shared read=([0-9.]+)", text)
        out.append(
            {
                "probe": name,
                "exec_ms": float(execution.group(1)) if execution else None,
                "plan_ms": float(planning.group(1)) if planning else None,
                "read_blocks": max(reads) if reads else 0,
                "hit_blocks": max(hits) if hits else 0,
                "io_read_ms": float(io_read[0]) if io_read else None,
            }
        )
    return out


rows, lat_ms = fio_latency_ms()
lines = []
lines.append("# B5 진단 요약 (진단 전용, 통과 증거 아님)")
lines.append("")
lines.append(
    "범위 고지: 이 하네스의 예열 on/off 비교는 JVM·서블릿 초기화 예열 효과만 측정한다. "
    "DB 디스크 cold는 예열이 아니라 읽기 블록 수와 러너 읽기 지연(fio·I/O Timings) 분해로만 결론한다. "
    "운영과 같은 기동→준비 완료 순서의 예열 효과는 이 하네스로는 측정하지 않았다."
)
lines.append("")
failed = read(os.path.join(diag, "diagnostic-failures.txt")).strip()
lines.append("## 진단 실패 표지")
lines.append(failed if failed else "없음")
lines.append("")
lines.append("## 러너 DB 환경")
lines.append("```")
lines.append(read(os.path.join(diag, "runner-db-locale.txt")).strip()[-1500:])
lines.append("```")
info = read(os.path.join(diag, "runner-info.txt"))
tmpfs = [line for line in info.splitlines() if line.startswith("PG_ON_TMPFS")]
lines.append("")
lines.append("PG 데이터 위치: " + (tmpfs[0] if tmpfs else "기록 없음"))
lines.append("")
lines.append("## 러너 디스크 지연 (fio direct=1, docker-root는 DB와 같은 볼륨 필수, instance-store는 선택 진단)")
lines.append("| job | rw | bs | iodepth | IOPS | p50(us) | p95(us) | p99(us) |")
lines.append("|---|---|---|---|---|---|---|---|")
for job, row in rows.items():
    lines.append(
        "| {} | {} | {} | {} | {} | {} | {} | {} |".format(
            job,
            row["rw"].strip('"'),
            row["bs"].strip('"'),
            row["iodepth"].strip('"'),
            row["iops"].strip('"'),
            row["clat_p50_us"].strip('"'),
            row["clat_p95_us"].strip('"'),
            row["clat_p99_us"].strip('"'),
        )
    )
lines.append("")
lines.append("## 냉기 프로브 판정식: 읽기 블록 × 읽기 지연 + 계산")
lines.append(
    "예측 읽기 시간 = 읽기 블록 × fio rand8k-qd1 p50. 잔차 = 실행 시간 − 예측 읽기 시간 "
    "(음수면 읽기 병렬화 또는 선읽기 효과, 큰 양수면 계산·대기). I/O Timings는 track_io_timing 실측."
)
lines.append("")
lines.append("| probe | 실행(ms) | 읽기 블록 | 적중 블록 | I/O 읽기(ms) | 예측 읽기(ms) | 잔차(ms) |")
lines.append("|---|---|---|---|---|---|---|")
for row in cold_probe_rows():
    predicted = row["read_blocks"] * lat_ms if lat_ms is not None else None
    residual = (
        row["exec_ms"] - predicted if row["exec_ms"] is not None and predicted is not None else None
    )

    def fmt(value):
        return "-" if value is None else "{:.1f}".format(value)

    lines.append(
        "| {} | {} | {} | {} | {} | {} | {} |".format(
            row["probe"],
            fmt(row["exec_ms"]),
            row["read_blocks"],
            row["hit_blocks"],
            fmt(row["io_read_ms"]),
            fmt(predicted),
            fmt(residual),
        )
    )
lines.append("")
lines.append("## V119 색인 검증")
for path in sorted(glob.glob(os.path.join(publish, "*", "v119-index-verification.txt"))):
    lines.append("- {}: {}".format(path, read(path).strip().replace("\n", " ")))
with open(os.path.join(diag, "summary.md"), "w", encoding="utf-8") as out:
    out.write("\n".join(lines) + "\n")
