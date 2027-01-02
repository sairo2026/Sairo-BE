import http.client
import json
import os
import struct
import sys
import time
from datetime import datetime
from email.utils import parsedate_to_datetime
from http.cookies import SimpleCookie
from pathlib import Path

PROMOTION = "/api/subscriptions/launch-paid-promotion"
PASSWORD = os.environ["PERSON_WORD"]
PEOPLE = {"first-owner": (201, 201), "second-owner": (202, 202), "january-personal": (206, 306),
          "january-pro": (207, 307), "january-business": (208, 308), "january-waiting": (209, 309)}


class Client:
    def __init__(self, host, user):
        self.host, self.cookies = host, SimpleCookie()
        for _ in range(60):
            if self.send("GET", "/actuator/health")[0] == 200:
                break
            time.sleep(1)
        offset = struct.unpack("<q", Path(os.environ["CLOCK_FILE"]).read_bytes())[0]
        if abs(parsedate_to_datetime(self.date).timestamp() - time.time() - offset) > 30:
            raise SystemExit(f"the server clock did not move {self.date}")
        self.ok("POST", "/api/auth/login", {"email": f"paying{user}@boundary.invalid", "password": PASSWORD})

    def send(self, method, path, payload=None):
        connection = http.client.HTTPConnection(self.host, 8080, timeout=90)
        headers = {"Cookie": "; ".join(c.OutputString(attrs=[]) for c in self.cookies.values())}
        if payload is not None:
            headers["Content-Type"] = "application/json"
        if "XSRF-TOKEN" in self.cookies:
            headers["X-XSRF-TOKEN"] = self.cookies["XSRF-TOKEN"].value
        try:
            connection.request(method, path, json.dumps(payload) if payload is not None else None, headers)
            response = connection.getresponse()
            for name, value in response.getheaders():
                if name.lower() == "set-cookie":
                    self.cookies.load(value)
            raw, self.date = response.read(), response.getheader("Date")
            is_json = raw and "json" in response.getheader("Content-Type", "")
            return response.status, json.loads(raw) if is_json else None
        finally:
            connection.close()

    def ok(self, method, path, payload=None):
        status, body = self.send(method, path, payload)
        if status not in (200, 201, 204):
            raise SystemExit(f"{method} {path} returned {status} {json.dumps(body, ensure_ascii=False)}")
        return body

    def step_up(self):
        self.ok("POST", "/api/auth/step-up/password", {"password": PASSWORD})


def register_card(client, auth_key):
    client.step_up()
    session = client.ok("POST", "/api/subscriptions/billing-key/session")
    notice = client.ok("GET", "/api/terms?context=CARD_REGISTRATION")["items"][0]["version"]
    client.ok("POST", "/api/subscriptions/billing-key",
              {"authKey": auth_key, "customerKey": session["customerKey"], "cardNoticeVersion": notice})


def agree(client, with_card=True):
    status = client.ok("GET", PROMOTION)
    contract, consent = status["contract"], status["consent"]
    card = {"expectedCardRegisteredAt": consent["cardRegisteredAt"]} if with_card and consent.get("cardRegisteredAt") else {}
    return client.send("POST", PROMOTION + "/consent", card | {
        "contractId": contract["contractId"], "termsVersion": consent["termsVersion"],
        "monthlyAmountWon": contract["monthlyAmountWon"], "firstPaymentAmountWon": contract["firstPaymentAmountWon"],
        "statementHash": consent["statementHash"], "confirmed": True, "refundTermsAcknowledged": True})


def first_payment(client):
    contract = client.ok("GET", PROMOTION)["contract"]
    return client.ok("POST", "/api/subscriptions/first-payment", {
        "contractId": contract["contractId"], "expectedPriceRevision": contract["priceRevision"],
        "expectedAmountWon": contract["firstPaymentAmountWon"]})


def sign(host, *wanted):
    for item in wanted:
        name, plan, then = item.split(":")
        client = Client(host, PEOPLE[name][0])
        answer = client.ok("GET", f"{PROMOTION}?planCode={plan}")
        offer = answer["offer"]
        if not offer:
            raise SystemExit(f"{name} has no offer {json.dumps(answer, ensure_ascii=False)}")
        body = {k: offer[k] for k in (
            "planCode", "policyRevisionId", "monthlyAmountWon", "firstPaymentAmountWon", "discountPercent",
            "freeMonths", "memberLimit", "termsVersion", "termsContentHash", "statementHash")}
        print("OFFER", name, *(offer[k] for k in ("planCode", "monthlyAmountWon", "firstPaymentAmountWon", "freeMonths")))
        client.ok("POST", PROMOTION + "/contract", body | {"confirmed": True, "refundTermsAcknowledged": True})
        register_card(client, f"synthetic-auth-{PEOPLE[name][0] % 10}")
        status, body = agree(client)
        if status != 200:
            raise SystemExit(f"{name} consent returned {status} {json.dumps(body, ensure_ascii=False)}")
        print("SIGNED", name, json.dumps(first_payment(client), ensure_ascii=False) if then == "pay" else "first payment later")


def later_payment(host, name):
    print("PAID_LATER", name, json.dumps(first_payment(Client(host, PEOPLE[name][0])), ensure_ascii=False))


def capture(host, target):
    seen = {}
    for name, (user, membership) in PEOPLE.items():
        client = Client(host, user)
        paths = ["/api/auth/context", "/api/customers", "/api/properties", "/api/tasks"]
        if name.endswith("owner") or name.startswith("january-"):
            paths += ["/api/subscriptions/current", PROMOTION, "/api/subscriptions/seat-capacity",
                      "/api/billing/invoices", "/api/offices/current/memberships", "/api/billing/seat-plan-preview",
                      "/api/refund-requests", "/api/subscriptions/price-change-notices", "/api/billing/tax-recipient",
                      "/api/offices/current/auth-status"]
        answers = {path: client.send("GET", path) for path in paths}
        for item in (answers.get("/api/billing/invoices", (0, None))[1] or {}).get("items", []):
            path = f"/api/billing/invoices/{item['invoiceId'] if 'invoiceId' in item else item['id']}"
            answers[path] = client.send("GET", path)
        status, _ = client.send("POST", "/api/tasks", {
            "title": "합성 업무", "assigneeMembershipId": membership, "dueDate": "2028-01-31"})
        answers["POST /api/tasks"] = (status, None)
        seen[name] = {path: {"status": s, "body": b} for path, (s, b) in answers.items()}
    save(target, seen)


def consent(host, name):
    status, body = agree(Client(host, PEOPLE[name][0]))
    print(name, "renewal consent", status, (body or {}).get("errorCode") or (body or {}).get("code") or "",
          "recorded", ((body or {}).get("schedule") or {}).get("renewalConsentRecorded"))
    sys.exit(0 if status == 200 else 1)


def save(target, seen):
    Path(target).write_text(json.dumps(seen, ensure_ascii=False, indent=1), encoding="utf-8")


def recorded(client, answers, label, method, path, payload=None):
    status, body = client.send(method, path, payload)
    answers[label] = {"status": status, "body": body}
    return status, body or {}


def leaves(value, path=""):
    if isinstance(value, dict):
        for key, item in value.items():
            yield from leaves(item, f"{path}.{key}" if path else key)
    elif isinstance(value, list):
        yield path + "[]", len(value)
        for index, item in enumerate(value):
            yield from leaves(item, f"{path}[{index}]")
    else:
        yield path, value


def moment(value):
    try:
        return datetime.fromisoformat(value) if isinstance(value, str) and "T" in value else None
    except ValueError:
        return None


PERIOD_FIELDS = ("firstPaidServiceStart", "firstPaidServiceEnd")


def periods(seen):
    found = {}
    for name, answers in seen.items():
        for path, answer in answers.items():
            if not path.startswith("/api/billing/invoices"):
                continue
            body = answer["body"] or {}
            for item in body.get("items", []) if path == "/api/billing/invoices" else [body]:
                place = "list" if path == "/api/billing/invoices" else "detail"
                found[name, item["invoiceId"], place] = tuple(item.get(field, "missing") for field in PERIOD_FIELDS)
    return found


def period(before, after, label, without):
    left, right = (periods(json.loads(Path(p).read_text(encoding="utf-8"))) for p in (before, after))
    problems, kept = [], 0
    for key, value in sorted(left.items()):
        if "missing" in value or right.get(key) != value:
            problems.append(f"{key} {value} -> {right.get(key)}")
        elif all(value):
            kept += 1
    for key, value in sorted(right.items()):
        state = "as before the return" if key in left else "made or paid after the capture"
        print("INVOICE_PERIOD", label, *key, *(v or "empty" for v in value), state)
        if key[0] == without and key not in left and key[1] == min(k[1] for k in right if k[0] == without) and value != (None, None):
            problems.append(f"{key} was paid on first and shows {value}")
    wanted = 2 * (3 if without else 4)
    if kept != wanted:
        problems.append(f"{kept} periods kept, expected {wanted}")
    print("CHECK_FAIL" if problems else "CHECK_PASS", label, "; ".join(problems)
          or f"{kept} first paid periods equal the values before the return")
    sys.exit(1 if problems else 0)


def compare(before, after, label, hidden):
    left, right = (json.loads(Path(p).read_text(encoding="utf-8")) for p in (before, after))
    missing, count, changed, unseen = object(), 0, 0, 0
    for name in left:
        for path in left[name]:
            old, new = dict(leaves(left[name][path])), dict(leaves(right[name].get(path)))
            for key in sorted(old.keys() | new.keys()):
                a, b = old.get(key, missing), new.get(key, missing)
                x, y = moment(a), moment(b)
                if key.endswith("Seconds") and isinstance(a, int) and isinstance(b, int) and abs(a - b) < 600:
                    continue
                if a == b or (x and y and abs((x - y).total_seconds()) < 300):
                    continue
                count += 1
                added = a is missing or (a is None and b is missing) or key == "body.userId"
                period_field = path.startswith("/api/billing/invoices") and key.rsplit(".", 1)[-1] in PERIOD_FIELDS
                if not added and period_field and b is missing:
                    unseen += 1
                elif not added and path != "/api/tasks":
                    changed += 1
                show = lambda v: "(없음)" if v is missing else json.dumps(v, ensure_ascii=False)[:160]
                print(f"DIFF {label} {name} {path} {key}: {show(a)} -> {show(b)}")
    print(f"DIFF {label} total {count}, a value changed {changed}")
    read = sum("/api/subscriptions/current" in answers and PROMOTION in answers for answers in right.values())
    passed = not changed and read == 6 and unseen == int(hidden)
    print("CHECK_PASS" if passed else "CHECK_FAIL", label,
          f"{changed} changed values, {unseen} first paid period values the older server does not show, expected {hidden},",
          f"subscription and promotion read for {read} offices")
    sys.exit(0 if passed else 1)


def check(source, label, ended, skip=""):
    seen, problems = json.loads(Path(source).read_text(encoding="utf-8")), []
    for name, answers in seen.items():
        if name in skip.split(","):
            current, promotion = answers["/api/subscriptions/current"], answers[PROMOTION]
            contract = (promotion["body"] or {}).get("contract") or {}
            print("SCREEN", label, name, current["status"], (current["body"] or {}).get("status"), json.dumps(contract, ensure_ascii=False))
            if current["status"] != 200 or current["body"]["status"] != "PRE_PAYMENT" \
                    or contract.get("firstPaymentAmountWon") != 29500 or not contract.get("contractId"):
                problems.append(f"{name} contract that waits for its first payment")
            continue
        over = name in ended.split(",")
        context = answers["/api/auth/context"]["body"]
        wanted = "PAYMENT_OVERDUE" if over else "ACTIVE"
        if context["accessCondition"] != wanted or (not over and context["graceUntil"]):
            problems.append(f"{name} access {context['accessCondition']} grace {context['graceUntil']}")
        for path, answer in answers.items():
            if answer["status"] not in (200, 201):
                if over:
                    print("AFTER_END", label, name, path, answer["status"])
                else:
                    problems.append(f"{name} {path} {answer['status']}")
        screen = answers["/api/subscriptions/current"]
        if screen["status"] != 200 or answers[PROMOTION]["status"] != 200:
            problems.append(f"{name} subscription screen {screen['status']} promotion {answers[PROMOTION]['status']}")
        else:
            current = screen["body"]
            promotion = answers[PROMOTION]["body"] or {}
            schedule = promotion.get("schedule") or {}
            print("SCREEN", label, name, json.dumps({
                **{k: current.get(k) for k in (
                    "status", "plan", "contractPlan", "memberCount", "priceVersion", "currentPeriodEnd", "nextChargeAt",
                    "nextChargeAmount", "pastDueSince", "restrictedAt", "outstandingAmount", "canRetryPayment")},
                "access": context["accessCondition"], "state": promotion.get("state"),
                "reconsentRequired": promotion.get("reconsentRequired"),
                "consentOpensAt": schedule.get("renewalConsentOpensAt"),
                "consentRecorded": schedule.get("renewalConsentRecorded"),
                "seats": answers["/api/subscriptions/seat-capacity"]["body"]}, ensure_ascii=False))
            if current["status"] != ("ENDED" if over else "ACTIVE") or current["pastDueSince"] \
                    or current["restrictedAt"] or current["outstandingAmount"] or current["canRetryPayment"]:
                problems.append(f"{name} subscription {current['status']} {current['outstandingAmount']}")
    read = sum(answers.get("/api/subscriptions/current", {}).get("status") == 200 for answers in seen.values())
    if read != 6:
        problems.append(f"the subscription screen was read for {read} offices")
    print("CHECK_FAIL" if problems else "CHECK_PASS", label, "; ".join(problems) or f"nobody is stopped, {read} subscription screens")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    {"sign": sign, "later-payment": later_payment, "capture": capture, "consent": consent,
     "compare": compare, "check": check, "period": period}[sys.argv[1]](*sys.argv[2:])
