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
lines.append("## 설계서 이름과 실제 산출물 대응")
lines.append("| 설계서 이름 | 이 하네스의 실제 산출물 |")
lines.append("|---|---|")
lines.append("| first-call-plans.log | cold-postgres-plans.log (auto_explain JSON, Buffers·I/O Timings) 와 cold-*/result.txt (냉기 프로브 EXPLAIN) |")
lines.append("| first-call-distinct.csv | cold-edge-http.csv (클라이언트 측 요청별 latency) + cold-request-jdbc.csv (서버 측 server_ms·acquire·sql) 를 trace_id로 결합한 아래 분해표 |")
lines.append("| GC·JIT·Tomcat 큐 | jvm-gc-<pid>.log (GC·세이프포인트), JIT·Tomcat은 해당 파일이 있을 때만 (없으면 미수집) |")
lines.append("")
lines.append("## 첫 호출 분해표 (군집별)")
lines.append(
    "분해식: 클라이언트 latency − server_ms = 수신·큐·앞단 대기, server_ms − acquire − sql = 필터·서비스 계산·직렬화·초기화, "
    "sql 합 = DB 실행(냉기 프로브 EXPLAIN과 대조)."
)
lines.append("")
lines.append("| run | route | status | client latency(ms) | server(ms) | 앞단 대기(ms) | acquire(ms) | sql(ms) | 잔차(ms) | sql 횟수 |")
lines.append("|---|---|---|---|---|---|---|---|---|---|")


def csv_rows(path):
    try:
        with open(path, encoding="utf-8", errors="replace", newline="") as handle:
            return list(csv.DictReader(handle))
    except OSError:
        return []


for edge_path in sorted(glob.glob(os.path.join(publish, "*", "cold-edge", "cold-edge-http.csv")) + glob.glob(os.path.join(publish, "*", "cold-edge-http.csv"))):
    run_dir = os.path.dirname(edge_path)
    jdbc = {row["trace_id"]: row for row in csv_rows(os.path.join(run_dir, "cold-request-jdbc.csv"))}
    for row in csv_rows(edge_path):
        server = jdbc.get(row.get("trace_id", ""))
        if not server:
            continue
        try:
            client_ms = float(row["latency_ms"])
            server_ms = float(server["server_ms"])
            acquire_ms = float(server["acquire_total_ms"])
            sql_ms = float(server["sql_total_ms"])
        except (KeyError, ValueError):
            continue
        lines.append(
            "| {} | {} | {} | {:.1f} | {:.1f} | {:.1f} | {:.1f} | {:.1f} | {:.1f} | {} |".format(
                os.path.basename(run_dir),
                row.get("route", ""),
                row.get("status", ""),
                client_ms,
                server_ms,
                client_ms - server_ms,
                acquire_ms,
                sql_ms,
                server_ms - acquire_ms - sql_ms,
                server.get("sql_count", ""),
            )
        )
lines.append("")
lines.append("## JVM 기록 요약 (GC·JIT·클래스 로딩, 시험 JVM과 Gradle JVM 파일이 pid별로 따로 있음)")
for kind, label in (("gc", "GC·세이프포인트 일시정지 줄"), ("jit", "JIT 컴파일 이벤트 줄"), ("classload", "클래스 로딩 줄")):
    for path in sorted(glob.glob(os.path.join(publish, "*", "jvm-" + kind + "-*.log"))):
        text = read(path)
        count = text.count("\n")
        lines.append("- {}: {} = {}".format(os.path.basename(path), label, count))
lines.append("")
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
