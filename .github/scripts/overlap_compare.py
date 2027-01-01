import csv
import math
import os
import re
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
    if not all(map(math.isfinite, window)) or not 0 <= window[0] < window[1]:
        raise ValueError("invalid import window")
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
    if any(not math.isfinite(t) or t < 0 for row in rows for t in row[3:]):
        raise ValueError("invalid request timing")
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
    ("홈 달력", lambda k, s: k == "홈 달력"),
    ("알림 건수", lambda k, s: k == "알림 건수"),
    ("전체 검색 건수", lambda k, s: k == "검색 건수"),
    ("전체 정확 건수", lambda k, s: k == "정확 건수"),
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
        return "표본 없음"
    if not pooled:
        return f"{count}건 성공 없음 / 실패 {errors}"
    return "%d건 p50 %.0f / p95 %.0f / p99 %.0f / 실패 %d" % (
        count,
        nearest_rank(pooled, 0.5),
        nearest_rank(pooled, 0.95),
        nearest_rank(pooled, 0.99),
        errors,
    )


PHASES = {"before": "CSV 반입 전", "overlap": "CSV 겹침 구간", "after": "CSV 종료 뒤"}
SIZES = ("대형", "중형", "소형")


def required_kinds(observed=()):
    # The 26-office profile always includes distinct business users and post-import actions.
    kinds = ["목록", "검색", "홈", "등록", "수정", "계약", "방문", "검색 건수"]
    if os.getenv("PERF_PROPERTY_FE_PATHS") == "true" or {"홈 달력", "알림 건수"}.intersection(observed):
        kinds.extend(["홈 달력", "알림 건수"])
    if int(os.getenv("PERF_COUNT_LIMIT", "0")) > 0 or "정확 건수" in observed:
        kinds.append("정확 건수")
    return kinds


def missing_samples(trial, kinds):
    window, _, rows = trial
    for phase in PHASES:
        phase_rows = [(k, s) for k, s, _, t, _ in rows if phase_of(t, window) == phase]
        if not phase_rows:
            yield f"{phase} 전체"
        if kinds:
            for size in SIZES:
                seen = {k for k, s in phase_rows if s.endswith(" " + size)}
                if not seen:
                    yield f"{phase} {size}"
                elif phase != "before":
                    for kind in kinds:
                        if kind not in seen:
                            yield f"{phase} {size} {kind}"


def main():
    root = sys.argv[1]
    profile26 = os.getenv("PERF_26_OFFICES") == "true"
    manifest = os.path.join(root, "seed-counts.csv")
    if os.path.isfile(manifest):
        with open(manifest, encoding="utf-8") as handle:
            profile26 = profile26 or any(r and r[0] == "GENERAL" for r in csv.reader(handle))
    plan = {}
    plan_file = os.path.join(root, "trial-plan.txt")
    if os.path.isfile(plan_file):
        with open(plan_file, encoding="utf-8") as handle:
            plan = dict(line.strip().split("=", 1) for line in handle if "=" in line)
    enforced = "true" in (os.getenv("PERF_ENFORCE"), plan.get("enforce"))
    order = os.getenv("TRIAL_ORDER") or plan.get("order")
    names = (
        [f"{i}-{variant}" for i, variant in enumerate(order.split(","), 1)]
        if order
        else sorted(name for name in os.listdir(root) if re.fullmatch(r"\d+-[a-z]", name))
    )
    trials = []
    missing = []
    for name in names:
        path = os.path.join(root, name)
        variant = name.split("-", 1)[1]
        try:
            verdict = os.path.join(path, "verdict.txt")
            if enforced or os.path.isfile(verdict):
                with open(verdict, encoding="utf-8") as handle:
                    if handle.read().strip() not in ("통과", "미달"):
                        raise ValueError("미완결")
            trial = load_trial(path)
            with open(os.path.join(path, "sha.txt"), encoding="utf-8") as handle:
                sha = handle.read().strip()
            if not sha:
                raise ValueError("empty sha")
        except (OSError, ValueError, KeyError, TypeError, csv.Error) as exc:
            missing.append(f"{name} 시도 자료 오류 ({exc})")
            continue
        trials.append((name, variant, sha, trial))
    observed = {row[0] for _, _, _, (_, _, rows) in trials for row in rows}
    kinds = required_kinds(observed) if profile26 else []
    for name, _, _, trial in trials:
        missing.extend(f"{name} {gap} 표본 없음" for gap in missing_samples(trial, kinds))
    if not trials:
        missing.append("비교할 시도가 없습니다.")
    variants = sorted({name.split("-", 1)[1] for name in names})
    print("# 겹침 구간 비교\n")
    print("분위수는 최근접 순위법이며 같은 변형의 시도는 요청을 합쳐서 계산한다. 구간은 요청 시작 시각 기준 반입 업로드 시작~실행 종료.\n")
    for problem in missing:
        print(f"- 비교 미달 · {problem}")
    if not trials:
        return 1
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
    scopes = list(SCOPES)
    if profile26:
        existing = dict(SCOPES)
        for size in SIZES:
            for kind in kinds:
                if f"{size} {kind}" in existing:
                    continue
                scopes.append(
                    (
                        f"{size} {kind}",
                        lambda k, s, size=size, kind=kind: k == kind and s.endswith(" " + size),
                    )
                )
            for entity in ("고객", "매물"):
                for kind in ("검색", "검색 건수", "정확 건수"):
                    label = f"{size} {entity} {kind}"
                    if label not in existing and kind in kinds:
                        scopes.append(
                            (label, lambda k, s, key=(kind, f"{entity} {size}"): (k, s) == key)
                        )
    for phase, title in PHASES.items():
        print(f"\n## {title}\n")
        print("| 대상 | " + " | ".join("변형 " + v for v in variants) + " |")
        print("|---|" + "---|" * len(variants))
        for label, predicate in scopes:
            cells = []
            for variant in variants:
                chosen = [t[3] for t in trials if t[1] == variant]
                cells.append(format_cell(chosen, phase, predicate))
            print("| %s | %s |" % (label, " | ".join(cells)))
    print("\n## 시도별 겹침 구간 대형 검색 p95\n")
    print("| 시도 | 변형 | 대형 고객 검색 | 대형 매물 검색 | 전체 목록 | 등록 |")
    print("|---|---|---|---|---|---|")
    for name, variant, sha, trial in trials:
        cells = [format_cell([trial], "overlap", SCOPES[i][1]) for i in (0, 2, 5, 9)]
        print("| %s | %s | %s |" % (name, variant, " | ".join(cells)))

    return int(bool(missing))


if __name__ == "__main__":
    sys.exit(main())
