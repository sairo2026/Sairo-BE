import hashlib
import http.client
import json
import os
import sys
import threading
import time
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from http.cookies import SimpleCookie

KST = timezone(timedelta(hours=9))
REFUSED = "SUBPROCESSING_CONSENT_REQUIRED"
CONSENT = "/api/offices/current/subprocessing-consent"
WRITES = ("customer create", "customer update", "property create", "property update")


def clock(moment):
    return datetime.fromtimestamp(moment, KST).strftime("%H:%M:%S.%f")[:-3]


def accepted(row):
    return 200 <= row["status"] < 300


def bad(row):
    if row["kind"] == "wrong detail":
        return True
    if row.get("refuse"):
        return row["status"] != 403 or f'"code":"{REFUSED}"' not in row["error"]
    return not accepted(row)


def kind_of(row):
    status = row["status"]
    if status == 0:
        return "disconnected " + row["error"]
    if status in (502, 503, 504):
        return f"gateway {status}"
    if status in (401, 403):
        return f"session {status}"
    return f"other {status}"


class Person:
    def __init__(self, name, letter, email, membership, log, lock, office=1, consented=True):
        self.office, self.consented = office, consented
        self.name, self.letter, self.email, self.membership = name, letter, email, membership
        self.cookies, self.guard = SimpleCookie(), threading.Lock()
        self.log, self.lock = log, lock
        self.sent, self.changes, self.logins = 0, [], 0
        self.own = {"customer": None, "property": None}

    def values(self):
        with self.guard:
            return {name: morsel.value for name, morsel in self.cookies.items()}

    def send(self, kind, method, path, payload=None, version=None, number=None, about=None):
        cookies = self.values()
        with self.guard:
            self.sent += 1
            number = number or f"R-{self.letter}-{self.sent:06d}"
        headers = {"User-Agent": number, "Cookie": "; ".join(f"{k}={v}" for k, v in cookies.items())}
        if payload is not None:
            headers["Content-Type"] = "application/json"
        if version is not None:
            headers["If-Match"] = str(version)
        if method != "GET" and "XSRF-TOKEN" in cookies:
            headers["X-XSRF-TOKEN"] = cookies["XSRF-TOKEN"]
        started, tick = time.time(), time.monotonic()
        status, body, error = 0, None, ""
        connection = http.client.HTTPConnection("127.0.0.1", 8088, timeout=90)
        try:
            connection.request(method, path, None if payload is None else json.dumps(payload).encode(), headers)
            response = connection.getresponse()
            status = response.status
            for name, value in response.getheaders():
                if name.lower() == "set-cookie":
                    self.take(value)
            raw = response.read()
            if raw and "json" in response.getheader("Content-Type", ""):
                body = json.loads(raw)
            if not 200 <= status < 300:
                error = raw.decode("utf-8", "replace")[:300]
        except (OSError, http.client.HTTPException, ValueError) as problem:
            error, status = type(problem).__name__, 0
        finally:
            connection.close()
        good = 200 <= status < 300
        row = {"number": number, "who": self.name, "kind": kind, "start": started, "end": started + time.monotonic() - tick,
               "status": status, "error": error, "about": about}
        if kind == "customer create" and not self.consented:
            row["refuse"] = True
        if kind == "consent state" and good:
            row["restricted"] = body["restricted"]
        if good and isinstance(body, dict):
            row["id"] = body.get("customerId") or body.get("propertyId")
            row["version"] = body.get("version")
        with self.lock:
            self.log.write(json.dumps(row, ensure_ascii=False) + "\n")
        return (body if body is not None else {}) if good else None

    def take(self, header):
        fresh = SimpleCookie()
        fresh.load(header)
        with self.guard:
            for name, morsel in fresh.items():
                before = self.cookies[name].value if name in self.cookies else None
                if before != morsel.value:
                    self.changes.append([time.time(), name])
            self.cookies.load(header)

    def login(self):
        self.send("health", "GET", "/actuator/health")
        self.logins += 1
        answer = self.send("login", "POST", "/api/auth/login", {"email": self.email, "password": "Boundary-smoke-420!"})
        seen = self.send("me", "GET", "/api/me")
        return answer is not None and seen is not None and "XSRF-TOKEN" in self.values()

    def consent(self):
        before = self.send("consent state", "GET", CONSENT)
        if before is None or not before["open"]:
            return False
        if not before["restricted"]:
            return True
        now = before["current"]
        made = self.send("consent record", "POST", CONSENT, {"noticeVersion": now["noticeVersion"], "providerListVersion": now["providerListVersion"],
                                                             "copyVersion": before["copy"]["version"], "purposeCodes": ["SERVICE_INFRA"]})
        return made is not None and made["changed"] and not made["status"]["restricted"]

    def write(self, turn, stopped):
        manager = self.membership if turn % 3 or self.office != 1 else 1
        for what, path, key in (("customer", "/api/customers", "customerId"), ("property", "/api/properties", "propertyId")):
            number = f"SW-{self.letter}-{turn:05d}-{what[0]}n"
            payload = {"name": number, "managingMembershipId": manager}
            if what == "customer":
                payload |= {"isCorporation": False, "dataSource": "합성", "processingBasis": "CONSENT", "dataPurpose": "합성 시험",
                            "retentionUntil": "2028-01-01", "phone": f"010{2 if self.letter == 'O' else 3}{turn:07d}"}
            else:
                payload |= {"categoryId": 1000 + self.office}
            made = self.send(f"{what} create", "POST", path, payload, number=number)
            if stopped(1.2):
                return
            if made:
                self.own[what] = (made[key], number)
                change = f"SW-{self.letter}-{turn:05d}-{what[0]}u"
                self.send(f"{what} update", "PATCH", f"{path}/{made[key]}", {"memo": change}, made["version"], number=change, about=number)
                if stopped(1.2):
                    return

    def read(self, turn):
        choices = [("customer list", "GET", "/api/customers", None),
                   ("customer slice", "POST", "/api/customers/slice", {"criteria": {"keyword": "SW"}, "size": 25}),
                   ("property list", "GET", "/api/properties", None),
                   ("property slice", "POST", "/api/properties/slice", {"criteria": {"keyword": "SW"}, "size": 25}),
                   ("me", "GET", "/api/me", None), ("consent state", "GET", CONSENT, None), "customer", "property"]
        if self.name != "staff":
            choices.append(("subscription", "GET", "/api/subscriptions/current", None))
        choice = choices[turn % len(choices)]
        if isinstance(choice, str):
            if self.own[choice] is None:
                return
            number, name = self.own[choice]
            path = {"customer": "/api/customers", "property": "/api/properties"}[choice]
            found = self.send(f"{choice} detail", "GET", f"{path}/{number}")
            if found is not None and found.get("name") != name:
                with self.lock:
                    self.log.write(json.dumps({"number": name, "who": self.name, "kind": "wrong detail", "start": time.time(),
                                               "end": time.time(), "status": 200, "error": "name differs", "about": None}) + "\n")
            return
        self.send(*choice)


def work(output, state, stop):
    log, lock, ended = open(output, "a", buffering=1, encoding="utf-8"), threading.Lock(), threading.Event()
    people = [Person("owner", "O", "owner@boundary.invalid", 1, log, lock), Person("staff", "S", "user11@boundary.invalid", 11, log, lock),
              Person("no consent", "X", "user2@boundary.invalid", 2, log, lock, 2, False)]
    for person in people:
        if not person.login():
            sys.exit(f"{person.name}: login failed")
    if not people[0].consent():
        sys.exit("owner: consent was not recorded")
    unconsented = people[2].send("consent state", "GET", CONSENT)
    if unconsented is None or not unconsented["restricted"]:
        sys.exit("the office without the consent is not restricted")
    kept = {person.name: person.values() for person in people}
    for person in people:
        person.changes.clear()
    open(state + ".ready", "w").close()

    def writer(person):
        turn = 0
        while not ended.is_set():
            turn += 1
            person.write(turn, ended.wait)

    def reader(person):
        turn = 0
        while not ended.wait(0.7):
            person.read(turn)
            turn += 1

    threads = [threading.Thread(target=task, args=(person,)) for person in people for task in (writer, reader)]
    for thread in threads:
        thread.start()
    while not os.path.exists(stop):
        time.sleep(0.5)
    ended.set()
    for thread in threads:
        thread.join()
    short = lambda values: {name: hashlib.sha256(value.encode()).hexdigest()[:10] for name, value in values.items()}
    result = {}
    for person in people:
        last = person.send("me", "GET", "/api/me")
        result[person.name] = {"logins": person.logins, "changes": person.changes, "before": short(kept[person.name]),
                               "after": short(person.values()), "last": last is not None}
    with open(state, "w", encoding="utf-8") as handle:
        json.dump(result, handle)


def gate(output, turn):
    log = open(output, "a", buffering=1, encoding="utf-8")
    lock, good = threading.Lock(), True
    for name, letter, email, membership in (("gate owner", "G", "owner@boundary.invalid", 1), ("gate staff", "H", "user11@boundary.invalid", 11)):
        person = Person(name, letter, email, membership, log, lock)
        if not person.login() or name == "gate owner" and not person.consent():
            print(f"CHECK_FAIL {name}: login or consent")
            good = False
            continue
        person.write(int(turn) + (0 if letter == "G" else 500), lambda seconds: time.sleep(0.2))
    log.close()
    rows = [json.loads(line) for line in open(output, encoding="utf-8")]
    for name in ("gate owner", "gate staff"):
        last = {row["kind"]: row for row in rows if row["who"] == name}
        for kind in WRITES:
            row = last.get(kind)
            passed = row is not None and accepted(row)
            good = good and passed
            print(f"{'CHECK_PASS' if passed else 'CHECK_FAIL'} {name} {kind}: {row and row['status']} {'' if passed else row and row['error'][:300]}")
    sys.exit(0 if good else 1)


def visit(output, stage):
    log = open(output, "a", buffering=1, encoding="utf-8")
    person = Person(f"new login {stage}", "V", "user6@boundary.invalid", 6, log, threading.Lock(), 6, False)
    check = lambda name, good: print(f"{'CHECK_PASS' if good else 'CHECK_FAIL'} office without the consent, {stage}: {name}")
    check("login", person.login())
    state = person.send("consent state", "GET", CONSENT)
    check("still restricted", state is not None and state["restricted"])
    person.write({"original": 1, "setting": 2, "compatible": 3, "next": 4, "returned": 5, "compatible-again": 6, "next-again": 7}[stage], lambda seconds: time.sleep(seconds))
    for turn in range(9):
        person.read(turn)
    log.close()
    rows = [row for row in map(json.loads, open(output, encoding="utf-8")) if row["who"] == person.name]
    made = Counter(row["kind"] for row in rows if not bad(row))
    check("customer create refused for the missing consent only", made["customer create"] == 1)
    check("property create, update and detail", all(made[f"property {what}"] >= 1 for what in ("create", "update", "detail")))
    check(f"all {len(rows)} answers as expected", not any(map(bad, rows)))


def groups(rows, gap=10):
    found = []
    for row in sorted(rows, key=lambda r: r["start"]):
        if found and row["start"] - found[-1][-1]["end"] <= gap:
            found[-1].append(row)
        else:
            found.append([row])
    return found


def compare(log, stored, state, marks):
    rows = [json.loads(line) for line in open(log, encoding="utf-8")]
    saved = [json.loads(line) for line in open(stored, encoding="utf-8") if line.strip()]
    people = json.load(open(state, encoding="utf-8"))
    steps = sorted((float(a), b) for a, b in (line.rstrip("\n").split(" ", 1) for line in open(marks, encoding="utf-8")))
    check = lambda name, count: print(f"{'CHECK_FAIL' if count else 'CHECK_PASS'} {name}: {count}")
    print("== moments")
    for moment, name in steps:
        print(f"  {clock(moment)} {name}")
    print("== requests")
    total = defaultdict(list)
    for row in rows:
        total[(row["who"], row["kind"])].append(row)
    for (who, kind), some in sorted(total.items()):
        took = sorted(row["end"] - row["start"] for row in some)
        wrong = Counter(kind_of(row) for row in some if bad(row) and row["kind"] != "wrong detail")
        print(f"  {who} {kind}: {len(some)} sent, {sum(map(bad, some))} failed {dict(wrong) or ''} middle {took[len(took) // 2]:.2f}s slowest {took[-1]:.2f}s")
    failed = [row for row in rows if bad(row)]
    print("== failures by kind")
    for (area, kind), count in sorted(Counter(("write" if row["kind"] in WRITES else "read", kind_of(row)) for row in failed).items()):
        some = [row for row in failed if ("write" if row["kind"] in WRITES else "read", kind_of(row)) == (area, kind)]
        print(f"  {area} {kind}: {count}, first {clock(min(r['start'] for r in some))}, last {clock(max(r['end'] for r in some))}")
    print("== failures by time")
    for some in groups(failed):
        begin, end = min(r["start"] for r in some), max(r["end"] for r in some)
        before = [name for moment, name in steps if moment <= begin][-1:] or ["before the first mark"]
        print(f"  {clock(begin)} to {clock(end)} ({end - begin:.1f}s) {len(some)} failed, after '{before[0]}': "
              f"{dict(Counter(row['who'] + ' ' + row['kind'] + ' ' + kind_of(row) for row in some))}")
    for row in failed[:60]:
        print(f"  {row['number']} {row['who']} {row['kind']} {clock(row['start'])} {row['end'] - row['start']:.2f}s {row['status']} {row['error'][:160]}")
    print("== longest time without an accepted write, slowest requests")
    for who in people:
        done = sorted(row["end"] for row in rows if row["who"] == who and row["kind"] in WRITES and accepted(row))
        for length, begin in sorted(((b - a, a) for a, b in zip(done, done[1:])), reverse=True)[:3]:
            print(f"  {who}: {length:.1f}s from {clock(begin)}")
    for row in sorted(rows, key=lambda r: r["start"] - r["end"])[:10]:
        print(f"  {row['end'] - row['start']:.2f}s {clock(row['start'])} {row['who']} {row['kind']} {row['status']}")
    print("== every write against the database")
    writes = {row["number"]: row for row in rows if row["kind"] in WRITES}
    check("request numbers used twice", sum(row["kind"] in WRITES for row in rows) - len(writes))
    stored_by_name = defaultdict(list)
    for item in saved:
        stored_by_name[item["name"]].append(item)
    missing, kept, twice, different = [], [], [], []
    for number, row in writes.items():
        what, action = row["kind"].split()
        found = [item for item in stored_by_name[number if action == "create" else row["about"]] if item["kind"] == what]
        if action == "create":
            present = len(found) > 0
            if len(found) > 1:
                twice.append(number)
        else:
            present = any(item["memo"] == number for item in found)
            last = row["version"] if accepted(row) else None
            first = writes[row["about"]]["version"]
            for item in found:
                if last is not None and item["version"] > last or item["version"] > first + 1:
                    twice.append(number)
                elif last is not None and item["version"] != last:
                    different.append(number)
        if accepted(row) and not present:
            missing.append(number)
        if not accepted(row) and present:
            kept.append(number)
        if accepted(row) and present and all(item["id"] != row["id"] for item in found):
            different.append(number)
    for item in saved:
        if item["name"] not in writes or item["memo"] and item["memo"] not in writes:
            different.append(item["name"])
    updated = {row["about"] for row in writes.values() if row["kind"].endswith("update")}
    for item in saved:
        made = writes.get(item["name"])
        if made and item["name"] not in updated and accepted(made) and item["version"] != made["version"]:
            different.append(item["name"])
    taken = Counter(row["kind"] for row in writes.values() if accepted(row))
    print(f"  sent {len(writes)}, accepted {sum(taken.values())} {dict(taken)}, rows {dict(Counter(item['kind'] for item in saved))}, "
          f"rows with an update {dict(Counter(item['kind'] for item in saved if item['memo']))}")
    for name, some in (("accepted but missing", missing), ("refused but saved", kept), ("saved twice", twice), ("number, id or version differs", different)):
        check(name, len(some))
        for number in some[:20]:
            print(f"    {number} {json.dumps(writes.get(number), ensure_ascii=False)}")
    check("writes not answered as expected", sum(bad(row) for row in writes.values()))
    check("other requests not answered as expected", sum(bad(row) for row in rows if row["kind"] not in WRITES))
    print("== the office without the consent and the others, by version")
    moment = {name: at for at, name in steps}
    spans = (("c5d3b4d8 as it runs today", "signed in", "setting start"), ("c5d3b4d8 with the setting", "setting end, exit 0", "compatible start"),
             ("compatible image", "compatible end, exit 0", "next start"), ("next image", "next end, exit 0", None))
    if "return start" in moment:
        moment["setting serves"] = next((at for at, name in steps if name.strip() == "route 8081 8083 8099" and at >= moment.get("setting start", 9e9)), 9e9)
        spans = (spans[0], ("c5d3b4d8 with the setting", "setting serves", "return start"), ("the original servers again", "return end", None))
    for version, begin, end in spans:
        some = [row for row in rows if row["start"] >= moment.get(begin, 9e9) and row["end"] <= (moment.get(end, 0) if end else 9e9) and not bad(row)]
        seen = Counter((row["who"], row["kind"]) for row in some)
        for who, kind in (("owner", "customer create"), ("owner", "customer update"), ("staff", "customer create"), ("staff", "customer update"),
                          ("no consent", "customer create"), ("no consent", "property create"), ("no consent", "property update"), ("no consent", "property slice")):
            print(f"{'CHECK_PASS' if seen[who, kind] else 'CHECK_FAIL'} {version}: {who} {kind} as expected: {seen[who, kind]}")
    check("consent state differs", sum(row["restricted"] != (row["who"] not in ("owner", "staff")) for row in rows
                                       if "restricted" in row and row["start"] >= moment.get("signed in", 0)))
    print("== sessions")
    for who, seen in people.items():
        print(f"  {who}: {json.dumps(seen)}")
        check(f"{who}: logins beyond the first", seen["logins"] - 1)
        check(f"{who}: session or CSRF value changed", int(seen["before"] != seen["after"]) + len(seen["changes"]))
        check(f"{who}: last request with the first session refused", int(not seen["last"]))


def saver(output, stop):
    log = open(output, "a", buffering=1, encoding="utf-8")
    person = Person("saver", "V", "owner@boundary.invalid", 1, log, threading.Lock())
    if not person.login():
        sys.exit("saver: login failed")
    kept = person.values()
    open(stop + ".ready", "w").close()
    threads, turn = [], 0
    while not os.path.exists(stop):
        turn += 1
        number = f"SV-{turn:05d}"
        threads.append(threading.Thread(target=person.send, args=("property create", "POST", "/api/properties", {"name": number, "managingMembershipId": 1, "categoryId": 1001}),
                                        kwargs={"number": number}))
        threads[-1].start()
        time.sleep(1)
    for thread in threads:
        thread.join()
    last = person.send("me", "GET", "/api/me")
    print(f"{'CHECK_PASS' if last is not None and kept == person.values() else 'CHECK_FAIL'} the first login still works at the end with the same session, logins {person.logins}")


def saved(output, stored, label, began, tool, end):
    began, tool, end = float(began), float(tool), float(end)
    rows = [row for row in map(json.loads, open(output, encoding="utf-8")) if row["kind"] == "property create"]
    names = Counter(line.strip() for line in open(stored, encoding="utf-8") if line.strip())
    some = sorted((row for row in rows if began - 5 <= row["start"] <= end), key=lambda row: row["start"])
    good = [row for row in some if accepted(row)]
    wrong = [row for row in some if not accepted(row)]
    print(f"  {label}: saves {len(some)}, accepted {len(good)}, answers of the others {dict(Counter(kind_of(row) for row in wrong))}")
    if wrong:
        back = [row for row in good if row["start"] > max(row["start"] for row in wrong)]
        before = [row for row in good if row["end"] < min(row["end"] for row in wrong)]
        if back:
            since = before[-1]["end"] if before else began
            print(f"RESULT {label}: no accepted save for {back[0]['end'] - since:.1f}s, from {clock(since)} to {clock(back[0]['end'])}, back {back[0]['end'] - tool:.1f}s after the tool started")
        else:
            print(f"RESULT {label}: no accepted save since {clock(before[-1]['end'] if before else began)}, still none at {clock(end)}")
    lost = [row["number"] for row in rows if accepted(row) and names[row["number"]] == 0]
    twice = [name for name, count in names.items() if count > 1]
    kept = [row["number"] for row in rows if not accepted(row) and names[row["number"]]]
    print(f"{'CHECK_FAIL' if lost or twice or kept else 'CHECK_PASS'} {label}: accepted but missing {len(lost)}, saved twice {len(twice)}, refused but saved {len(kept)} {kept[:5]}")


def money(output):
    log = open(output + ".log", "a", buffering=1, encoding="utf-8")
    person = Person("money", "M", "owner@boundary.invalid", 1, log, threading.Lock())
    person.login()
    seen = {}
    for name, path in (("subscription", "/api/subscriptions/current"), ("seats", "/api/subscriptions/seat-capacity"), ("benefit", "/api/subscriptions/launch-promotion"),
                       ("invoices", "/api/billing/invoices"), ("plans", "/api/billing/plans"), ("seat plan", "/api/billing/seat-plan-preview"), ("office", "/api/me")):
        seen[name] = person.send(name, "GET", path)
    log.close()
    last = {row["kind"]: row["status"] for row in map(json.loads, open(output + ".log", encoding="utf-8"))}
    with open(output, "w", encoding="utf-8") as handle:
        json.dump({name: [last[name], value] for name, value in seen.items()}, handle)
    print("  answers", {name: last[name] for name in seen})


def same_money(before, after):
    first, second = (json.load(open(path, encoding="utf-8")) for path in (before, after))
    for name in first:
        one, two = first[name], second[name]
        keys = [] if one == two else sorted(key for key in {*one[1], *two[1]} if one[1].get(key) != two[1].get(key)) if isinstance(one[1], dict) and isinstance(two[1], dict) else ["whole answer"]
        print(f"{'CHECK_PASS' if one == two else 'CHECK_FAIL'} {name}: {one[0]} before, {two[0]} after, names with another value: {keys or 'none'}")


{"money": money, "same_money": same_money, "saver": saver, "saved": saved, "work": work, "gate": gate, "visit": visit, "compare": compare}[sys.argv[1]](*sys.argv[2:])
