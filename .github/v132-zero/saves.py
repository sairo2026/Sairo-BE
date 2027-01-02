import http.client
import json
import os
import sys
import threading
import time
import uuid
from collections import Counter
from http.cookies import SimpleCookie
from urllib.parse import parse_qs, urlparse

host, output, label, rounds, seed = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]), int(sys.argv[5])
THREADS = 10
lock = threading.Lock()
log = open(output, "a", buffering=1, encoding="utf-8")
seen = Counter()
CUSTOMER = {"고객번호": "customerSourceId", "성명": "customerName", "연락처": "customerPhone", "이메일": "customerEmail", "메모": "customerMemo"}
PROPERTY = {"매물번호": "propertySourceId", "매물명": "propertyName", "주소": "propertyAddress", "상세주소": "propertyAddressDetail"}


class Client:
    def __init__(self, cookies=None):
        self.cookies = SimpleCookie()
        if cookies:
            self.cookies.load(cookies)

    def text(self):
        return "; ".join(f"{k}={v.value}" for k, v in self.cookies.items())

    def send(self, kind, method, path, payload=None, version=None, raw=None, content="application/json", ok=(200, 201, 202, 204)):
        headers = {"Cookie": self.text()}
        data = raw if raw is not None else json.dumps(payload).encode() if payload is not None else None
        if data is not None:
            headers["Content-Type"] = content
        if version is not None:
            headers["If-Match"] = str(version)
        if "XSRF-TOKEN" in self.cookies:
            headers["X-XSRF-TOKEN"] = self.cookies["XSRF-TOKEN"].value
        status, body, note, location = 0, None, "", ""
        connection = http.client.HTTPConnection(host, 8080, timeout=90)
        try:
            connection.request(method, path, data, headers)
            response = connection.getresponse()
            text = response.read()
            status, location = response.status, response.getheader("Location", "")
            for name, value in response.getheaders():
                if name.lower() == "set-cookie":
                    self.cookies.load(value)
            if text and "json" in response.getheader("Content-Type", ""):
                body = json.loads(text)
            if status not in ok:
                note = text.decode("utf-8", "replace")[:300]
        except (OSError, http.client.HTTPException, ValueError) as error:
            note = type(error).__name__
        finally:
            connection.close()
        with lock:
            seen[(kind, status)] += 1
            log.write(json.dumps([time.time(), label, kind, status, note], ensure_ascii=False) + "\n")
        return (location or body or {}) if status in ok else None


def signup(number):
    client = Client()
    target = client.send("signup start", "GET", "/api/auth/kakao/start", ok=(302,))
    if target:
        state = parse_qs(urlparse(target).query)["state"][0]
        landed = client.send("signup user", "GET", f"/api/auth/kakao/callback?code={number}&state={state}", ok=(302,))
        if landed and "error" in landed:
            with lock:
                seen[("signup refused " + landed.rsplit("=", 1)[-1], 302)] += 1


def saves(client, thread, turn):
    mark = f"{label}-{thread}-{turn}"
    signup(seed * 1000000 + thread * 1000 + turn)
    customer = client.send("customer", "POST", "/api/customers", {
        "isCorporation": False, "name": mark, "managingMembershipId": 1, "dataSource": "합성", "processingBasis": "CONSENT",
        "dataPurpose": "합성 시험", "retentionUntil": "2028-01-01", "phone": f"010{seed}{thread:03d}{turn:04d}"})
    if customer:
        number = customer["customerId"]
        client.send("demand condition", "POST", f"/api/customers/{number}/demand-conditions",
                    {"dealType": "SALE", "priceMax": 500000000, "regions": ["합성동"]})
        talk = client.send("consultation", "POST", f"/api/customers/{number}/consultations", {
            "occurredAt": "2027-01-01T10:00:00+09:00", "content": "합성 상담", "consultationType": "FIRST_INQUIRY"})
        if talk:
            client.send("consultation revision", "PATCH", f"/api/customer-consultations/{talk['consultationId']}",
                        {"content": "합성 정정", "correctionReason": "오타"}, talk["version"])
    client.send("property", "POST", "/api/properties", {"name": mark, "categoryId": 1001})


def upload(client, kind, fields, rows):
    edge = uuid.uuid4().hex
    text = "\n".join([",".join(fields), *(",".join(row) for row in rows)])
    raw = (f'--{edge}\r\nContent-Disposition: form-data; name="targetType"\r\n\r\n{kind}\r\n'
           f'--{edge}\r\nContent-Disposition: form-data; name="file"; filename="a.csv"\r\nContent-Type: application/octet-stream\r\n\r\n{text}\r\n--{edge}--\r\n').encode()
    return client.send("import upload", "POST", "/api/import-batches", raw=raw, content=f"multipart/form-data; boundary={edge}")


def wait(client, kind, path, field, open_states):
    for _ in range(120):
        found = client.send(kind + " read", "GET", path)
        if found and found[field] not in open_states:
            with lock:
                seen[(f"{kind} ended {found[field]}", 0)] += 1
            return found
        time.sleep(0.5)
    with lock:
        seen[(f"{kind} never ended", 0)] += 1


def prepared(client):
    customer, other, wanting = (client.send("customer", "POST", "/api/customers", {
        "isCorporation": False, "name": "먼저", "managingMembershipId": 1, "dataSource": "합성", "processingBasis": "CONSENT",
        "dataPurpose": "합성 시험", "retentionUntil": "2028-01-01", "phone": f"0109999000{n}"})["customerId"] for n in (1, 2, 3))
    talk = client.send("consultation", "POST", f"/api/customers/{customer}/consultations", {
        "occurredAt": "2027-01-01T10:00:00+09:00", "content": "합성 상담", "consultationType": "FIRST_INQUIRY"})
    batch = upload(client, "CUSTOMER", CUSTOMER, [[f"first-{n}", f"먼저 {n}", f"0109999{1000 + n}", "", ""] for n in range(8)])["batchId"]
    version = client.send("import read", "GET", f"/api/import-batches/{batch}")["version"]
    client.send("import mapping", "PUT", f"/api/import-batches/{batch}/mapping",
                {"sourceSystem": "양셀", "mappings": [{"sourceColumn": a, "targetField": b} for a, b in CUSTOMER.items()]}, version)
    return {"other": other, "wanting": wanting, "talk": talk["consultationId"], "version": talk["version"], "batch": batch}


def firsts(cookies, kept):
    other, wanting, batch = kept["other"], kept["wanting"], kept["batch"]
    tasks = [
        lambda c: signup(seed * 1000000 + 999001),
        lambda c: c.send("first consultation", "POST", f"/api/customers/{other}/consultations", {
            "occurredAt": "2027-01-01T11:00:00+09:00", "content": "합성 상담", "consultationType": "FIRST_INQUIRY"}),
        lambda c: c.send("first consultation revision", "PATCH", f"/api/customer-consultations/{kept['talk']}",
                         {"content": "합성 정정", "correctionReason": "오타"}, kept["version"]),
        lambda c: c.send("first demand condition", "POST", f"/api/customers/{wanting}/demand-conditions",
                         {"dealType": "SALE", "priceMax": 400000000, "regions": ["합성동"]}),
        lambda c: c.send("first property", "POST", "/api/properties", {"name": "먼저", "categoryId": 1001}),
        lambda c: upload(c, "CUSTOMER", CUSTOMER, [["first-u", "고객", "01099992000", "", ""]]),
        lambda c: c.send("first export", "POST", "/api/exports", {"scope": "TABLES", "tables": ["CUSTOMER", "PROPERTY"]}),
        lambda c: c.send("first import execute", "POST", f"/api/import-batches/{batch}/execute", raw=b""),
    ]
    gate = threading.Barrier(len(tasks))

    def one(task):
        client = Client(cookies)
        gate.wait()
        task(client)

    running = [threading.Thread(target=one, args=(task,)) for task in tasks]
    for item in running:
        item.start()
    for item in running:
        item.join()
    done = wait(Client(cookies), "first import", f"/api/import-batches/{batch}", "status", ("PENDING", "EXECUTING", "READY", "QUEUED"))
    print("first import answer", json.dumps((done or {}).get("counts")))


def transfers(client, imports, uploads, exports):
    for turn in range(uploads):
        upload(client, "CUSTOMER", CUSTOMER, [[f"{label}-u{turn}", "고객", f"010{seed}8{turn:06d}", "", ""]])
    for turn in range(imports):
        kind, fields = (("CUSTOMER", CUSTOMER), ("PROPERTY", PROPERTY))[turn % 2]
        rows = [[f"{label}-{turn}-{n}", f"고객 {n}", f"010{seed}7{turn:02d}{n:04d}", "", ""] if kind == "CUSTOMER"
                else [f"{label}-{turn}-{n}", f"매물 {n}", f"서울 합성구 합성로 {turn}{n}", ""] for n in range(8)]
        batch = upload(client, kind, fields, rows)
        if not batch:
            continue
        number = batch["batchId"]
        detail = client.send("import read", "GET", f"/api/import-batches/{number}")
        version = (detail or {}).get("version", batch.get("version", 0))
        mapped = client.send("import mapping", "PUT", f"/api/import-batches/{number}/mapping",
                             {"sourceSystem": "양셀", "mappings": [{"sourceColumn": a, "targetField": b} for a, b in fields.items()]}, version)
        if mapped and client.send("import execute", "POST", f"/api/import-batches/{number}/execute", raw=b"") is not None:
            done = wait(client, "import", f"/api/import-batches/{number}", "status", ("PENDING", "EXECUTING", "READY", "QUEUED"))
            if done and turn < 2:
                print("import answer", json.dumps(done, ensure_ascii=False)[:400])
    for _ in range(exports):
        made = client.send("export", "POST", "/api/exports", {"scope": "TABLES", "tables": ["CUSTOMER", "PROPERTY"]})
        if made:
            wait(client, "export", f"/api/exports/{made['exportId']}", "status", ("PENDING",))


owner = Client()
owner.send("health", "GET", "/actuator/health")
if owner.send("login", "POST", "/api/auth/login", {"email": "owner@boundary.invalid", "password": "Boundary-smoke-420!"}) is None:
    sys.exit("login failed")
owner.send("me", "GET", "/api/me")
kept_path = sys.argv[9]
if label == "after":
    with open(kept_path, encoding="utf-8") as handle:
        firsts(owner.text(), json.load(handle))
stop = []


def look():
    stop[:] = [1] if label == "during" and os.path.exists(kept_path + ".stop") else []


barrier = threading.Barrier(THREADS, look)


def work(thread):
    client = Client(owner.text())
    for turn in range(rounds):
        barrier.wait()
        if stop:
            break
        saves(client, thread, turn)
        if label == "warm":
            upload(client, "CUSTOMER", CUSTOMER, [[f"{label}-p{thread}-{turn}", "고객", f"010{seed}9{thread:02d}{turn:04d}", "", ""]])
            client.send("export", "POST", "/api/exports", {"scope": "TABLES", "tables": ["CUSTOMER"]})


threads = [threading.Thread(target=work, args=(n,)) for n in range(THREADS)]
if label == "during":
    threads.append(threading.Thread(target=transfers, args=(Client(owner.text()), *(int(n) for n in sys.argv[6:9]))))
for thread in threads:
    thread.start()
for thread in threads:
    thread.join()
if label != "during":
    transfers(owner, *(int(n) for n in sys.argv[6:9]))
if label == "warm":
    with open(kept_path, "w", encoding="utf-8") as handle:
        json.dump(prepared(owner), handle)
for (kind, status), count in sorted(seen.items()):
    print(f"SENT {label} {count} x {kind} {status or ''}")
