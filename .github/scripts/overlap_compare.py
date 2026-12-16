import csv
import json
import math
import os
import sys


def nearest_rank(values, quantile):
    if not values:
        return float("nan")
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, math.ceil(quantile * len(ordered)) - 1))
    return ordered[index]


def load_trial(path):
    window = None
    stages = {}
    with open(os.path.join(path, "mixed-import-stages.csv"), encoding="utf-8") as handle:
        for line in handle:
            parts = line.strip().split(",")
            if len(parts) == 3 and parts[0] not in ("stage",):
                stages[parts[0]] = (float(parts[1]), float(parts[2]))
    window = stages.pop("import")
    rows = []
    with open(os.path.join(path, "mixed-http-timeline.csv"), encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            rows.append(
                (
                    row["kind"],
                    row["segment"],
                    int(row["status"]),
                    float(row["start_ms"]),
                    float(row["latency_ms"]),
                )
            )
    return window, stages, rows


def ok(kind, status):
    return status == (201 if kind == "등록" else 200)


def phase_of(start, window):
    if start < window[0]:
        return "before"
    if start <= window[1]:
        return "overlap"
    return "after"


SCOPES = [
    ("대형 고객 검색", lambda k, s: k == "검색" and s == "고객 대형"),
    ("대형 고객 검색 건수", lambda k, s: k == "검색 건수" and s == "고객 대형"),
    ("대형 매물 검색", lambda k, s: k == "검색" and s == "매물 대형"),
    ("대형 목록", lambda k, s: k == "목록" and s.endswith("대형")),
    ("전체 검색", lambda k, s: k == "검색"),
    ("전체 목록", lambda k, s: k == "목록"),
    ("홈", lambda k, s: k == "홈"),
    ("계약 조회", lambda k, s: k == "계약"),
    ("방문 조회", lambda k, s: k == "방문"),
    ("등록", lambda k, s: k == "등록"),
    ("수정", lambda k, s: k == "수정"),
]


def describe(rows, window, phase, predicate):
    chosen = [r for r in rows if phase_of(r[3], window) == phase and predicate(r[0], r[1])]
    times = [r[4] for r in chosen if ok(r[0], r[2])]
    errors = len(chosen) - len(times)
    return len(chosen), errors, times


def format_cell(rows_by_trial, phase, predicate):
    pooled = []
    count = 0
    errors = 0
    for window, _, rows in rows_by_trial:
        n, e, times = describe(rows, window, phase, predicate)
        count += n
        errors += e
        pooled.extend(times)
    if not count:
        return "-"
    return "%d건 p50 %.0f / p95 %.0f / p99 %.0f / 실패 %d" % (
        count,
        nearest_rank(pooled, 0.5),
        nearest_rank(pooled, 0.95),
        nearest_rank(pooled, 0.99),
        errors,
    )


def main():
    root = sys.argv[1]
    trials = []
    for name in sorted(os.listdir(root)):
        path = os.path.join(root, name)
        if os.path.isfile(os.path.join(path, "mixed-http-timeline.csv")) and os.path.isfile(
            os.path.join(path, "mixed-import-stages.csv")
        ):
            variant = name.split("-", 1)[1]
            sha = open(os.path.join(path, "sha.txt")).read().strip() if os.path.exists(os.path.join(path, "sha.txt")) else ""
            trials.append((name, variant, sha, load_trial(path)))
    variants = sorted({t[1] for t in trials})
    print("# 겹침 구간 비교\n")
    print("분위수는 최근접 순위법이며 같은 변형의 시도는 요청을 합쳐서 계산한다. 구간은 요청 시작 시각 기준 반입 업로드 시작~실행 종료.\n")
    for name, variant, sha, (window, stages, rows) in trials:
        print(
            "- 시도 %s 변형 %s %s: 반입 전체 %.1f초, 단계 %s, 요청 %d"
            % (
                name,
                variant,
                sha[:10],
                (window[1] - window[0]) / 1000.0,
                ", ".join("%s %.1f초" % (k, (v[1] - v[0]) / 1000.0) for k, v in stages.items()),
                len(rows),
            )
        )
    for phase in ("overlap", "after"):
        print("\n## %s\n" % ("CSV 겹침 구간" if phase == "overlap" else "CSV 종료 뒤"))
        print("| 대상 | " + " | ".join("변형 " + v for v in variants) + " |")
        print("|---|" + "---|" * len(variants))
        for label, predicate in SCOPES:
            cells = []
            for variant in variants:
                chosen = [t[3] for t in trials if t[1] == variant]
                cells.append(format_cell(chosen, phase, predicate))
            print("| %s | %s |" % (label, " | ".join(cells)))
    print("\n## 시도별 겹침 구간 대형 검색 p95\n")
    print("| 시도 | 변형 | 대형 고객 검색 | 대형 매물 검색 | 전체 목록 | 등록 |")
    print("|---|---|---|---|---|---|")
    for name, variant, sha, trial in trials:
        cells = [format_cell([trial], "overlap", SCOPES[i][1]) for i in (0, 1, 4, 6)]
        print("| %s | %s | %s |" % (name, variant, " | ".join(cells)))


if __name__ == "__main__":
    main()
