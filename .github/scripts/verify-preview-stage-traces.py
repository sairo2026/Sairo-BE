import csv
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
events = json.loads((root / "request-stages.json").read_text(encoding="utf-8"))["recording"]["events"]
stages = {}
files = {}
for event in events:
    values = event["values"]
    trace = values.get("traceId")
    if not trace:
        continue
    if event["type"] == "agency.sairo.PreviewStages":
        stages.setdefault(trace, []).append(values)
    if event["type"] == "agency.sairo.FileReadStages":
        files.setdefault(trace, []).append(values)

with (root / "mixed-preview-attempts.csv").open(encoding="utf-8", newline="") as preview_csv:
    requests = list(csv.DictReader(preview_csv))

fresh = 0
errors = []
for request in requests:
    if request["status"] != "200":
        continue
    trace = request["trace_id"]
    preview = stages.get(trace, [])
    if len(preview) != 1 or not preview[0]["complete"]:
        errors.append(f"{request['who']} 미리보기 단계 미완료 또는 중복")
        continue
    if preview[0]["reusedSnapshot"]:
        continue
    fresh += 1
    read = files.get(trace, [])
    if len(read) != 1 or not read[0]["complete"]:
        errors.append(f"{request['who']} 원본 읽기·파싱 단계 누락")
    measured = ("slotWait", "fileLoad", "normalize", "lookups", "classify", "relations", "responseSummary")
    if not all(preview[0].get(field) is not None for field in measured):
        errors.append(f"{request['who']} 미리보기 단계 값 누락")

if fresh == 0:
    errors.append("성공한 새 계산의 단계 표본 없음")
if errors:
    raise SystemExit("\n".join(errors))
print(f"HTTP 200 {sum(r['status'] == '200' for r in requests)}건 중 신규 계산 {fresh}건의 단계 확인")
