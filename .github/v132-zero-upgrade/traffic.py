import http.client
import json
import random
import signal
import sys
import threading
import time
from http.cookies import SimpleCookie

member, operator, output = sys.argv[1:4]
running = threading.Event()
running.set()
signal.signal(signal.SIGTERM, lambda *_: running.clear())
lock = threading.Lock()
log = open(output, "w", buffering=1)


class Client:
    def __init__(self, host):
        self.host = host
        self.cookies = SimpleCookie()

    def send(self, kind, method, path, payload=None, version=None, record=True):
        headers = {"Cookie": "; ".join(c.OutputString(attrs=[]) for c in self.cookies.values())}
        if payload is not None:
            headers["Content-Type"] = "application/json"
        if version is not None:
            headers["If-Match"] = str(version)
        if "XSRF-TOKEN" in self.cookies:
            headers["X-XSRF-TOKEN"] = self.cookies["XSRF-TOKEN"].value
        started, clock = time.time(), time.monotonic()
        status, body, note = 0, None, ""
        connection = http.client.HTTPConnection(self.host, 8080, timeout=60)
        try:
            connection.request(method, path, json.dumps(payload) if payload is not None else None, headers)
            response = connection.getresponse()
            raw = response.read()
            status = response.status
            for name, value in response.getheaders():
                if name.lower() == "set-cookie":
                    self.cookies.load(value)
            if raw and "json" in response.getheader("Content-Type", ""):
                body = json.loads(raw)
            if not 200 <= status < 300:
                note = raw.decode("utf-8", "replace")[:300]
        except (OSError, http.client.HTTPException, ValueError) as error:
            note = type(error).__name__
        finally:
            connection.close()
        if record:
            with lock:
                log.write(json.dumps([started, time.monotonic() - clock, kind, status, note], ensure_ascii=False) + "\n")
        return body if 200 <= status < 300 else None


def login():
    client = Client(member)
    client.send("health", "GET", "/actuator/health", record=False)
    client.send("login", "POST", "/api/auth/login",
                {"email": "owner@boundary.invalid", "password": "Boundary-smoke-420!"})
    return client


def repeat(action, pause):
    while running.is_set():
        action()
        time.sleep(pause)


def health(host, kind):
    client = Client(host)
    repeat(lambda: client.send(kind, "GET", "/actuator/health"), 0.25)


def reads(paths, seed):
    client = login()
    choose = random.Random(seed)

    def once():
        kind, method, path, payload = choose.choice(paths)
        client.send(kind, method, path(choose) if callable(path) else path, payload)
    repeat(once, 0.05)


def writes(seed):
    client = login()
    count = 0
    while running.is_set():
        count += 1
        name = f"통신 {seed}-{count}"
        customer = client.send("write customer create", "POST", "/api/customers", {
            "isCorporation": False, "name": name, "managingMembershipId": 1, "dataSource": "합성",
            "processingBasis": "CONSENT", "dataPurpose": "합성 시험", "retentionUntil": "2028-01-01",
            "phone": f"010{seed}{count:07d}"})
        if customer:
            number = customer["customerId"]
            detail = client.send("read customer detail", "GET", f"/api/customers/{number}")
            if detail:
                client.send("write customer update", "PATCH", f"/api/customers/{number}", {"memo": "고침"}, detail["version"])
            client.send("write demand condition", "POST", f"/api/customers/{number}/demand-conditions",
                        {"dealType": "SALE", "priceMax": 500000000, "regions": ["합성동"]})
            consultation = client.send("write consultation", "POST", f"/api/customers/{number}/consultations", {
                "occurredAt": "2027-01-01T10:00:00+09:00", "content": "합성 상담", "consultationType": "FIRST_INQUIRY"})
            if consultation:
                client.send("write consultation fix", "PATCH",
                            f"/api/customer-consultations/{consultation['consultationId']}",
                            {"content": "합성 정정", "correctionReason": "오타"}, consultation["version"])
        item = client.send("write property create", "POST", "/api/properties", {"name": name, "categoryId": 1001})
        if item:
            client.send("write property update", "PATCH", f"/api/properties/{item['propertyId']}",
                        {"memo": "고침"}, item["version"])
        client.send("write task create", "POST", "/api/tasks",
                    {"title": name, "assigneeMembershipId": 1, "dueDate": "2027-02-01"})
        time.sleep(0.2)


READS = [
    ("read home", "GET", "/api/home", None),
    ("read calendar", "GET", "/api/home/calendar?date=2027-01-02", None),
    ("read tasks", "GET", "/api/tasks", None),
    ("read notifications", "GET", "/api/notifications", None),
    ("read customers", "GET", "/api/customers", None),
    ("read customer slice", "POST", "/api/customers/slice", {"criteria": {"keyword": "고객 12"}, "size": 25}),
    ("read customer detail", "GET", lambda r: f"/api/customers/{r.randrange(1, 19)}", None),
    ("read properties", "GET", "/api/properties", None),
    ("read property slice", "POST", "/api/properties/slice", {"criteria": {"keyword": "매물 12"}, "size": 25}),
    ("read property detail", "GET", lambda r: f"/api/properties/{r.randrange(901, 925)}", None),
    ("read contracts", "GET", "/api/contracts", None),
    ("read contract detail", "GET", lambda r: f"/api/contracts/{r.randrange(1, 300)}", None),
    ("read consultations", "GET", lambda r: f"/api/customers/{r.randrange(1, 19)}/consultations", None),
    ("read subscription", "GET", "/api/subscriptions/current", None),
    ("read invoices", "GET", "/api/billing/invoices", None),
]
threads = [threading.Thread(target=health, args=(member, "health member")),
           threading.Thread(target=health, args=(operator, "health operator"))]
threads += [threading.Thread(target=reads, args=(READS, seed)) for seed in range(4)]
threads += [threading.Thread(target=writes, args=(seed,)) for seed in (1, 2)]
for thread in threads:
    thread.start()
for thread in threads:
    thread.join()
