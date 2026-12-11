import json
import sys
from collections import Counter
from pathlib import Path

HIGH_THRESHOLD = 7.0
TRIAGE_FILE = Path(".github/codeql-triage.json")


def load_rules(run):
    rules = {}
    driver = run.get("tool", {}).get("driver", {})
    for rule in driver.get("rules", []):
        rules[rule["id"]] = rule
    for extension in run.get("tool", {}).get("extensions", []):
        for rule in extension.get("rules", []):
            rules.setdefault(rule["id"], rule)
    return rules


def classify(result, rule):
    properties = (rule or {}).get("properties", {})
    problem = properties.get("problem.severity", result.get("level", "warning"))
    try:
        score = float(properties.get("security-severity", "0"))
    except ValueError:
        score = 0.0
    blocking = problem == "error" or score >= HIGH_THRESHOLD
    return problem, score, blocking


def load_triage():
    if not TRIAGE_FILE.exists():
        return {}
    entries = json.loads(TRIAGE_FILE.read_text(encoding="utf-8"))
    triage = {}
    for entry in entries:
        if not entry.get("reason", "").strip():
            raise SystemExit(f"분류 사유가 없는 항목은 허용하지 않습니다: {entry}")
        triage[(entry["ruleId"], entry["path"])] = entry["reason"]
    return triage


def main(directory):
    triage = load_triage()
    used = set()
    triaged_rows = []
    files = sorted(Path(directory).glob("*.sarif"))
    if not files:
        print(f"SARIF 결과 파일이 없습니다: {directory}")
        return 2
    total = Counter()
    blocking_rows = []
    other_rows = []
    for file in files:
        document = json.loads(file.read_text(encoding="utf-8"))
        for run in document.get("runs", []):
            rules = load_rules(run)
            for result in run.get("results", []):
                rule = rules.get(result.get("ruleId"))
                problem, score, blocking = classify(result, rule)
                location = (result.get("locations") or [{}])[0].get("physicalLocation", {})
                uri = location.get("artifactLocation", {}).get("uri", "?")
                line = location.get("region", {}).get("startLine", 0)
                row = (result.get("ruleId", "?"), problem, score, f"{uri}:{line}")
                total[problem] += 1
                key = (result.get("ruleId", "?"), uri)
                if blocking and key in triage:
                    used.add(key)
                    triaged_rows.append((*row, triage[key]))
                    continue
                (blocking_rows if blocking else other_rows).append(row)
    print(f"## CodeQL 결과 ({', '.join(file.name for file in files)})")
    print(f"- 전체 {sum(total.values())}건: " + ", ".join(f"{k}={v}" for k, v in sorted(total.items())))
    print(f"- Error 또는 보안 심각도 {HIGH_THRESHOLD} 이상: {len(blocking_rows)}건")
    for rule_id, problem, score, where in blocking_rows:
        print(f"  - BLOCKING {rule_id} {problem} security-severity={score} {where}")
    for rule_id, problem, score, where, reason in triaged_rows:
        print(f"  - TRIAGED(오탐 분류) {rule_id} {problem} security-severity={score} {where} 사유: {reason}")
    for key in sorted(set(triage) - used):
        print(f"  - 경고: 분류 목록에 있으나 이번 결과에 없는 항목 {key}")
    for rule_id, problem, score, where in other_rows[:200]:
        print(f"  - {rule_id} {problem} security-severity={score} {where}")
    return 1 if blocking_rows else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
