import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path

EXCLUDED_PATHS = {"/api/demo/login", "/api/ops/auth/demo/login"}
UUID_SAMPLE = "00000000-0000-0000-0000-000000000001"
EVIL_ORIGIN = "https://evil.example"
RISK_NAMES = {"0": "Informational", "1": "Low", "2": "Medium", "3": "High"}
MEMBER_PERSONAS = ["owner", "agent", "agent2", "assistant", "paid-owner", "paid-agent"]
OPERATOR_PERSONAS = ["ops", "billing"]
OFFICE_OF = {
    "owner": "A",
    "agent": "A",
    "agent2": "A",
    "assistant": "A",
    "paid-owner": "B",
    "paid-agent": "B",
}


LOOPBACK_HOSTS = {"127.0.0.1", "localhost", "::1"}


def require_loopback(url, label="대상"):
    parsed = urllib.parse.urlparse(url)
    try:
        host = parsed.hostname
        parsed.port
    except ValueError:
        host = None
    if (
        parsed.scheme not in ("http", "https")
        or host not in LOOPBACK_HOSTS
        or parsed.username is not None
        or parsed.password is not None
    ):
        sys.stderr.write(f"{label} 주소가 loopback이 아니어서 요청 없이 종료합니다: host={host}\n")
        raise SystemExit(2)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def call(base, path, headers=None, proxy=None, method="GET", timeout=20):
    require_loopback(base + path)
    if proxy:
        require_loopback(proxy, "프록시")
    handlers = [NoRedirect()]
    handlers.append(
        urllib.request.ProxyHandler({"http": proxy}) if proxy else urllib.request.ProxyHandler({})
    )
    opener = urllib.request.build_opener(*handlers)
    request = urllib.request.Request(base + path, method=method, headers=headers or {})
    try:
        with opener.open(request, timeout=timeout) as response:
            return response.status, response.headers, response.read(2_000_000)
    except urllib.error.HTTPError as error:
        return error.code, error.headers, error.read(2_000_000)
    except Exception as error:
        return 0, {}, str(error).encode()


def cookie_header(headers):
    pairs = []
    for value in headers.get_all("Set-Cookie") or []:
        pairs.append(value.split(";", 1)[0])
    return "; ".join(pairs)


def parse_tokens():
    tokens = {}
    for entry in re.split(r"[,;\s]+", os.environ.get("SAIRO_DEMO_LOGIN_TOKENS", "")):
        if "=" in entry:
            persona, token = entry.split("=", 1)
            tokens[persona] = token
    return tokens


def login(base, persona):
    tokens = parse_tokens()
    if persona in OPERATOR_PERSONAS:
        path = "/api/ops/auth/demo/login"
    else:
        path = "/api/demo/login"
    query = urllib.parse.urlencode({"persona": persona, "token": tokens[persona]})
    status, headers, _ = call(base, f"{path}?{query}")
    cookie = cookie_header(headers)
    if status not in (302, 303) or not cookie:
        raise SystemExit(f"로그인 실패 persona={persona} status={status}")
    return {"Cookie": cookie}


def sample_for(parameter):
    schema = parameter.get("schema", {})
    if schema.get("type") in ("integer", "number"):
        return "1"
    if schema.get("format") == "uuid":
        return UUID_SAMPLE
    return "x"


def load_spec(base):
    status, _, body = call(base, "/v3/api-docs")
    if status != 200:
        raise SystemExit(f"OpenAPI 명세를 읽지 못했습니다 status={status}")
    return json.loads(body)


def get_operations(spec):
    operations = []
    for path, item in spec.get("paths", {}).items():
        operation = item.get("get")
        if operation is None:
            continue
        parameters = item.get("parameters", []) + operation.get("parameters", [])
        path_parameters = [p for p in parameters if p.get("in") == "path"]
        required_query = [p for p in parameters if p.get("in") == "query" and p.get("required")]
        if path in EXCLUDED_PATHS:
            continue
        operations.append(
            {
                "path": path,
                "path_parameters": [p["name"] for p in path_parameters],
                "samples": {p["name"]: sample_for(p) for p in path_parameters},
                "required_query": {p["name"]: sample_for(p) for p in required_query},
            }
        )
    return operations


def render(operation, values=None):
    values = values or operation["samples"]
    path = operation["path"]
    for name in operation["path_parameters"]:
        path = path.replace("{" + name + "}", urllib.parse.quote(str(values.get(name, "x"))))
    if operation["required_query"]:
        path += "?" + urllib.parse.urlencode(operation["required_query"])
    return path


def summarize_spec(spec):
    counts = Counter()
    for item in spec.get("paths", {}).values():
        for method in item:
            if method in ("get", "post", "put", "patch", "delete"):
                counts[method] += 1
    return counts


def zap_api(zap, path):
    require_loopback(zap + path, "ZAP")
    with urllib.request.urlopen(zap + path, timeout=60) as response:
        return json.loads(response.read())


def wait_passive(zap, timeout=180):
    deadline = time.time() + timeout
    while time.time() < deadline:
        remaining = int(zap_api(zap, "/JSON/pscan/view/recordsToScan/")["recordsToScan"])
        if remaining == 0:
            return True
        time.sleep(2)
    return False


def header_checks(label, observations):
    findings = []
    for path, status, headers in observations:
        lowered = {key.lower(): value for key, value in headers.items()}
        if "x-powered-by" in lowered:
            findings.append(f"{label} {path}: X-Powered-By 노출")
        server = lowered.get("server", "")
        if re.search(r"\d+\.\d+", server):
            findings.append(f"{label} {path}: Server 헤더에 버전 노출")
        if status != 0 and lowered.get("x-content-type-options", "").lower() != "nosniff":
            findings.append(f"{label} {path}: X-Content-Type-Options nosniff 없음")
        allow_origin = lowered.get("access-control-allow-origin")
        if allow_origin in (EVIL_ORIGIN, "*"):
            findings.append(f"{label} {path}: CORS 허용 {allow_origin}")
        if status >= 500:
            findings.append(f"{label} {path}: 서버 오류 {status}")
    return findings


PII_PLUGIN = "10062"
REQUEST_ID = re.compile(
    r'"traceId"\s*:\s*"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"'
)


def only_in_request_id(body, evidence):
    return bool(evidence) and evidence in body and evidence not in REQUEST_ID.sub("", body)


def inside_request_id(zap, alert):
    if alert["pluginId"] != PII_PLUGIN:
        return False
    message = zap_api(zap, f"/JSON/core/view/message/?id={int(alert['messageId'])}")["message"]
    return only_in_request_id(message["responseBody"], alert.get("evidence", ""))


def command_scan(args):
    base = args.target
    operations = json.loads(Path(args.operations).read_text(encoding="utf-8"))
    headers = login(base, args.persona) if args.persona else {}
    zap = args.zap
    zap_api(zap, "/JSON/core/action/newSession/?name=&overwrite=true")
    proxy = zap
    observations = []
    statuses = Counter()
    for operation in operations:
        path = render(operation)
        status, response_headers, _ = call(base, path, headers=headers, proxy=proxy)
        observations.append((path, status, response_headers))
        statuses[status] += 1
        origin_headers = dict(headers)
        origin_headers["Origin"] = EVIL_ORIGIN
        _, origin_response, _ = call(base, path, headers=origin_headers, proxy=proxy)
        observations.append((path + " [Origin]", 200, origin_response))
    settled = wait_passive(zap)
    query = urllib.parse.urlencode({"baseurl": base, "start": 0, "count": 5000})
    alerts = zap_api(zap, f"/JSON/alert/view/alerts/?{query}")["alerts"]
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    (out / f"{args.label}.alerts.json").write_text(
        json.dumps(alerts, ensure_ascii=False, indent=1), encoding="utf-8"
    )
    grouped = defaultdict(list)
    random_ids = 0
    for alert in alerts:
        if inside_request_id(zap, alert):
            random_ids += 1
            continue
        grouped[(alert["risk"], alert["alert"], alert["pluginId"])].append(alert["url"])
    findings = header_checks(args.label, observations)
    print(f"### {args.label}")
    print(f"- 요청 {len(operations)}개 경로, 상태 분포 {dict(sorted(statuses.items()))}")
    print(f"- 패시브 스캔 대기 완료: {settled}")
    high = 0
    medium = 0
    for (risk, name, plugin), urls in sorted(
        grouped.items(), key=lambda item: item[0][0], reverse=True
    ):
        print(f"- ZAP {risk} {name} (plugin {plugin}) {len(urls)}건, 예: {urls[0]}")
        high += 1 if risk == "High" else 0
        medium += 1 if risk == "Medium" else 0
    if not grouped:
        print("- ZAP 경고 없음")
    if random_ids:
        print(f"- 무작위 추적 번호(traceId) 안의 숫자를 카드 번호로 본 경고 {random_ids}건은 세지 않음")
    for finding in findings:
        print(f"- 점검 {finding}")
    (out / f"{args.label}.findings.json").write_text(
        json.dumps({"high": high, "medium": medium, "checks": findings}, ensure_ascii=False),
        encoding="utf-8",
    )
    if not settled:
        return 3
    return 1 if (high or any("CORS" in f or "서버 오류" in f for f in findings)) else 0


def command_spec(args):
    spec = load_spec(args.target)
    operations = get_operations(spec)
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    Path(args.operations).write_text(json.dumps(operations, ensure_ascii=False), encoding="utf-8")
    counts = summarize_spec(spec)
    print(f"- OpenAPI 작업 수: {dict(counts)}; GET 경로 {len(operations)}개")
    return 0 if operations else 1


def collect_ids(node, found, depth=0):
    if depth > 6 or len(found) >= 400:
        return
    if isinstance(node, dict):
        for key, value in node.items():
            is_key = key == "id" or (key.endswith("Id") and key != "Id")
            if is_key and isinstance(value, (int, str)) and not isinstance(value, bool):
                found.append((key, str(value)))
            else:
                collect_ids(value, found, depth + 1)
    elif isinstance(node, list):
        for item in node[:60]:
            collect_ids(item, found, depth + 1)


def command_tenants(args):
    base = args.target
    operations = json.loads(Path(args.operations).read_text(encoding="utf-8"))
    sessions = {persona: login(base, persona) for persona in MEMBER_PERSONAS}
    lists = [op for op in operations if not op["path_parameters"]]
    singles = [op for op in operations if len(op["path_parameters"]) == 1]
    ids = {"A": defaultdict(set), "B": defaultdict(set)}
    role_matrix = {}
    server_errors = []
    for operation in lists:
        path = render(operation)
        for persona, headers in sessions.items():
            status, _, body = call(base, path, headers=headers)
            role_matrix[(persona, operation["path"])] = status
            if status >= 500:
                server_errors.append(f"{persona} {operation['path']} {status}")
            if status == 200:
                found = []
                try:
                    collect_ids(json.loads(body), found)
                except ValueError:
                    pass
                for key, value in found:
                    ids[OFFICE_OF[persona]][key].add(value)
    violations = []
    verified = set()
    unverified = set()
    checked = 0
    for operation in singles:
        parameter = operation["path_parameters"][0]
        for office, other in (("A", "B"), ("B", "A")):
            foreign_ids = sorted(ids[other][parameter] - ids[office][parameter])[:4]
            own_ids = sorted(ids[office][parameter])[:3]
            if not foreign_ids:
                unverified.add(operation["path"])
                continue
            control_ok = False
            for own in own_ids:
                owner = "owner" if office == "A" else "paid-owner"
                status, _, _ = call(
                    base, render(operation, {parameter: own}), headers=sessions[owner]
                )
                control_ok = control_ok or status == 200
            for persona in [p for p in MEMBER_PERSONAS if OFFICE_OF[p] == office]:
                for foreign in foreign_ids:
                    status, _, _ = call(
                        base, render(operation, {parameter: foreign}), headers=sessions[persona]
                    )
                    checked += 1
                    if status >= 500:
                        server_errors.append(f"{persona} {operation['path']} {status}")
                    if 200 <= status < 300:
                        violations.append(
                            f"{persona}(사무소 {office}) -> 사무소 {other}의 {operation['path']} 상태 {status}"
                        )
            (verified if control_ok else unverified).add(operation["path"])
    print("### 사무소 간 격리 탐침(합성 데이터, 읽기 전용 GET)")
    print(f"- 목록 경로 {len(lists)}개, 단일 id 경로 {len(singles)}개, 다른 사무소 id 요청 {checked}건")
    print(f"- 본인 id 200 대조까지 성공한 경로 {len(verified)}개, 대조하지 못한 경로 {len(unverified - verified)}개")
    for path in sorted(verified):
        print(f"  - 대조 성공 {path}")
    for item in violations:
        print(f"- 위반 {item}")
    for item in server_errors:
        print(f"- 서버 오류 {item}")
    if not violations:
        print("- 다른 사무소 id 요청은 모두 2xx가 아니었다")
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    matrix = {f"{persona} {path}": status for (persona, path), status in role_matrix.items()}
    (out / "role-matrix.json").write_text(
        json.dumps(matrix, ensure_ascii=False, indent=1), encoding="utf-8"
    )
    (out / "tenant-probe.json").write_text(
        json.dumps(
            {
                "checked": checked,
                "verified": sorted(verified),
                "unverified": sorted(unverified - verified),
                "violations": violations,
                "serverErrors": server_errors,
            },
            ensure_ascii=False,
            indent=1,
        ),
        encoding="utf-8",
    )
    return 1 if violations or checked == 0 else 0


def command_unauth(args):
    base = args.target
    operations = json.loads(Path(args.operations).read_text(encoding="utf-8"))
    open_paths = []
    server_errors = []
    for operation in operations:
        path = render(operation)
        status, _, _ = call(base, path)
        if 200 <= status < 300:
            open_paths.append(f"{operation['path']} {status}")
        if status >= 500:
            server_errors.append(f"{operation['path']} {status}")
    print(f"### 비로그인 GET 접근(대상 {args.target})")
    print(f"- 인증 없이 2xx를 반환한 GET 경로 {len(open_paths)}개")
    for item in open_paths:
        print(f"  - {item}")
    for item in server_errors:
        print(f"- 서버 오류 {item}")
    return 1 if server_errors else 0


def command_closed(args):
    base = args.target
    failures = []
    for path in args.paths:
        status, _, _ = call(base, path)
        print(f"- {path} -> {status}")
        if status == 200:
            failures.append(path)
    return 1 if failures else 0


def main():
    os.environ.pop("no_proxy", None)
    os.environ.pop("NO_PROXY", None)
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("spec", "scan", "tenants", "unauth", "closed"):
        command = sub.add_parser(name)
        command.add_argument("--target", required=True)
        command.add_argument("--out", default="zap-out")
        command.add_argument("--operations", default="zap-out/operations.json")
        if name == "scan":
            command.add_argument("--zap", required=True)
            command.add_argument("--label", required=True)
            command.add_argument("--persona")
        if name == "closed":
            command.add_argument("paths", nargs="+")
    args = parser.parse_args()
    require_loopback(args.target)
    if getattr(args, "zap", None):
        require_loopback(args.zap, "ZAP")
    handler = {
        "spec": command_spec,
        "scan": command_scan,
        "tenants": command_tenants,
        "unauth": command_unauth,
        "closed": command_closed,
    }[args.command]
    return handler(args)


if __name__ == "__main__":
    sys.exit(main())
