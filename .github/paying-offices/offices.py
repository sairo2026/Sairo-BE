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
PASSWORD = "Boundary-smoke-420!"
PEOPLE = {"first-owner": (201, 201), "second-owner": (202, 202), "second-staff": (203, 203)}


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


def pay(host):
    for name in ("first-owner", "second-owner"):
        client = Client(host, PEOPLE[name][0])
        offer = client.ok("GET", PROMOTION + "?planCode=PRO")["offer"]
        if not offer:
            raise SystemExit(f"no offer {json.dumps(client.ok('GET', PROMOTION + '?planCode=PRO'), ensure_ascii=False)}")
        body = {k: offer[k] for k in (
            "planCode", "policyRevisionId", "monthlyAmountWon", "firstPaymentAmountWon", "discountPercent",
            "freeMonths", "memberLimit", "termsVersion", "termsContentHash", "statementHash")}
        client.ok("POST", PROMOTION + "/contract", body | {"confirmed": True, "refundTermsAcknowledged": True})
        register_card(client, f"synthetic-auth-{PEOPLE[name][0] % 10}")
        status, body = agree(client)
        contract = client.ok("GET", PROMOTION)["contract"]
        paid = client.ok("POST", "/api/subscriptions/first-payment", {
            "contractId": contract["contractId"], "expectedPriceRevision": contract["priceRevision"],
            "expectedAmountWon": contract["firstPaymentAmountWon"]})
        print(name, "consent", status, "first payment", json.dumps(paid, ensure_ascii=False))


def capture(host, target):
    seen = {}
    for name, (user, membership) in PEOPLE.items():
        client = Client(host, user)
        paths = ["/api/auth/context", "/api/customers", "/api/properties", "/api/tasks"]
        if name.endswith("owner"):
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


def refunds(host, target):
    seen = {}
    for name in ("first-owner", "second-owner"):
        client, answers = Client(host, PEOPLE[name][0]), {}
        seen[name] = answers
        invoice = client.ok("GET", "/api/billing/invoices")["items"][0]["invoiceId"]
        reasons = recorded(client, answers, "reasons", "GET", "/api/refund-request-reasons")[1]["reasons"]
        for reason in (item["code"] for item in reasons):
            _, made = recorded(client, answers, reason, "POST", "/api/refund-requests",
                               {"invoiceId": invoice, "reasonCode": reason})
            detail = {}
            if made.get("refundId"):
                _, detail = recorded(client, answers, reason + " detail", "GET",
                                     f"/api/refund-requests/{made['refundId']}")
            print("REFUND", name, reason, answers[reason]["status"], made.get("code") or "", "amount",
                  detail.get("refundAmount"), "entitlement", detail.get("entitlementAmount"), detail.get("status"))
        recorded(client, answers, "invoice", "GET", f"/api/billing/invoices/{invoice}")
        recorded(client, answers, "current", "GET", "/api/subscriptions/current")
    save(target, seen)


def consent_without_card(host, name):
    client = Client(host, PEOPLE[name][0])
    before = client.ok("GET", PROMOTION)
    status, body = agree(client, with_card=False)
    after = client.ok("GET", PROMOTION)
    print(name, "consent without the card time", status, (body or {}).get("code"), "card time offered",
          before["consent"].get("cardRegisteredAt"), "last digits",
          client.ok("GET", "/api/subscriptions/current")["paymentMethod"]["cardLast4"])
    refused = status == 409 and body["code"] == "CONSENT_TERMS_MISMATCH"
    sys.exit(0 if refused and before == after and before["consent"].get("cardRegisteredAt") else 1)


def finished(seen, problems, target, label):
    save(target, seen)
    print("CHECK_FAIL" if problems else "CHECK_PASS", label, "; ".join(problems) or "all accepted")
    sys.exit(1 if problems else 0)


def staff(host, target):
    first, second = Client(host, 201), Client(host, 202)
    seen, problems = {"first-owner": {}, "second-owner": {}}, []

    def admit(owner, name, user, label):
        answers = seen[name]
        status, invited = recorded(owner, answers, label + " invite", "POST", "/api/offices/current/memberships/invite",
                                   {"email": f"paying{user}@boundary.invalid", "role": "STAFF"})
        steps = [status]
        if status == 201:
            person = Client(host, user)
            membership = invited["membershipId"]
            steps.append(recorded(person, answers, label + " accept", "POST",
                                  f"/api/memberships/{membership}/accept-invitation", {})[0])
            status, body = recorded(owner, answers, label + " approve", "POST",
                                    f"/api/memberships/{membership}/approve", {})
            steps.append(status)
            if status == 200:
                condition = recorded(Client(host, user), answers, label + " context", "GET",
                                     "/api/auth/context")[1].get("accessCondition")
                steps.append(condition)
        print("STAFF", name, label, *steps, "" if status in (200, 201) else answers[[*answers][-1]]["body"])
        return steps

    def seats(owner, name):
        found = recorded(owner, seen[name], "seats", "GET", "/api/subscriptions/seat-capacity")[1]
        print("SEATS", name, json.dumps(found, ensure_ascii=False))

    admitted = [201, 200, 200, "ACTIVE"]
    for owner, name, user, label, wanted in (
            (first, "first-owner", 204, "second member", True), (first, "first-owner", 205, "third member", True),
            (first, "first-owner", 206, "fourth member", False), (second, "second-owner", 207, "third member", True),
            (second, "second-owner", 208, "fourth member", False)):
        if (admit(owner, name, user, label) == admitted) != wanted:
            problems.append(f"{name} {label}")
        seats(owner, name)
    finished(seen, problems, target, "staff")


def change(host, target):
    first, second = Client(host, 201), Client(host, 202)
    seen, problems = {"first-owner": {}, "second-owner": {}}, []
    answers = seen["first-owner"]
    first.step_up()
    status, body = recorded(first, answers, "cancel", "POST", "/api/subscriptions/cancel")
    booked = recorded(first, answers, "current while cancelled", "GET", "/api/subscriptions/current")[1]
    access = recorded(first, answers, "context while cancelled", "GET", "/api/auth/context")[1]
    print("CANCEL", status, booked["status"], "effective", booked["cancellationEffectiveAt"], access["accessCondition"])
    if status != 200 or booked["status"] != "ACTIVE" or access["accessCondition"] != "ACTIVE" \
            or booked["cancellationEffectiveAt"] != booked["currentPeriodEnd"]:
        problems.append("cancel")
    status, body = recorded(first, answers, "withdraw", "POST", "/api/subscriptions/cancel/withdraw")
    after = recorded(first, answers, "current after withdrawal", "GET", "/api/subscriptions/current")[1]
    print("WITHDRAW", status, after["status"], "effective", after["cancellationEffectiveAt"])
    if status != 200 or after["status"] != "ACTIVE" or after["cancellationEffectiveAt"]:
        problems.append("withdraw")

    answers = seen["second-owner"]
    before = second.ok("GET", "/api/subscriptions/current")["paymentMethod"]
    register_card(second, "synthetic-auth-9")
    after = recorded(second, answers, "current after the new card", "GET", "/api/subscriptions/current")[1]
    promotion = recorded(second, answers, "promotion after the new card", "GET", PROMOTION)[1]
    print("CARD", json.dumps(before), "->", json.dumps(after["paymentMethod"]), after["status"], promotion["state"])
    if after["status"] != "ACTIVE" or after["paymentMethod"]["registeredAt"] == before["registeredAt"]:
        problems.append("card")
    finished(seen, problems, target, "cancellation and card")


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


def compare(before, after, label):
    left, right = (json.loads(Path(p).read_text(encoding="utf-8")) for p in (before, after))
    missing, count = object(), 0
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
                show = lambda v: "(없음)" if v is missing else json.dumps(v, ensure_ascii=False)[:160]
                print(f"DIFF {label} {name} {path} {key}: {show(a)} -> {show(b)}")
    print(f"DIFF {label} total {count}")


def check(source, label, ended):
    seen, problems = json.loads(Path(source).read_text(encoding="utf-8")), []
    for name, answers in seen.items():
        over = name.startswith(ended)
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
        current = answers.get("/api/subscriptions/current", {}).get("body")
        if current:
            promotion = answers[PROMOTION]["body"]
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
    print("CHECK_FAIL" if problems else "CHECK_PASS", label, "; ".join(problems) or "nobody is stopped")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    {"pay": pay, "capture": capture, "consent": consent, "consent-without-card": consent_without_card, "compare": compare, "check": check,
     "refunds": refunds, "staff": staff, "change": change}[sys.argv[1]](*sys.argv[2:])
