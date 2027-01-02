import json
import sys
from threading import Barrier, Thread

from offices import PEOPLE, PROMOTION, Client, agree, first_payment, register_card


LEAVERS = ("january-personal", "leaver-two", "leaver-three")


def log_in(host, name):
    return Client(host, PEOPLE[name][0])


def race(label, path, requests):
    gate, answers = Barrier(len(requests)), [None] * len(requests)

    def send(index, client, body):
        gate.wait()
        answers[index] = client.send("POST", path, body)

    threads = [Thread(target=send, args=(i, c, b)) for i, (c, b) in enumerate(requests)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    shown = [(s, (b or {}).get("errorCode") or (b or {}).get("code")) for s, b in answers]
    print("RACE", label, json.dumps(shown, ensure_ascii=False))
    if not any(s == 200 for s, _ in answers) or any(s >= 500 for s, _ in answers):
        raise SystemExit(f"{label} did not finish")


def contract_body(client, plan):
    offer = client.ok("GET", f"{PROMOTION}?planCode={plan}")["offer"]
    return {k: offer[k] for k in (
        "planCode", "policyRevisionId", "monthlyAmountWon", "firstPaymentAmountWon", "discountPercent",
        "freeMonths", "memberLimit", "termsVersion", "termsContentHash", "statementHash")} | {
        "confirmed": True, "refundTermsAcknowledged": True}


def consent_body(client):
    status = client.ok("GET", PROMOTION)
    contract, consent = status["contract"], status["consent"]
    card = {"expectedCardRegisteredAt": consent["cardRegisteredAt"]} if consent.get("cardRegisteredAt") else {}
    return card | {
        "contractId": contract["contractId"], "termsVersion": consent["termsVersion"],
        "monthlyAmountWon": contract["monthlyAmountWon"], "firstPaymentAmountWon": contract["firstPaymentAmountWon"],
        "statementHash": consent["statementHash"], "confirmed": True, "refundTermsAcknowledged": True}


def payment_body(client):
    contract = client.ok("GET", PROMOTION)["contract"]
    return {"contractId": contract["contractId"], "expectedPriceRevision": contract["priceRevision"],
            "expectedAmountWon": contract["firstPaymentAmountWon"]}


def step_by_step(name, plan, contract, rest, payment):
    contract.ok("POST", PROMOTION + "/contract", contract_body(contract, plan))
    register_card(rest, f"synthetic-auth-{PEOPLE[name][0] % 10}")
    status, body = agree(rest)
    if status != 200:
        raise SystemExit(f"{name} consent returned {status} {json.dumps(body, ensure_ascii=False)}")
    print("PAID", name, json.dumps(first_payment(payment), ensure_ascii=False)[:200])


def sign(first, following):
    for name, plan, hosts in (("january-personal", "PERSONAL", (first, first, first)),
                              ("january-pro", "PRO", (following, following, following)),
                              ("january-waiting", "PRO", (first, following, first)),
                              ("leaver-two", "PERSONAL", (following, following, following)),
                              ("leaver-three", "PERSONAL", (following, first, following))):
        step_by_step(name, plan, *(log_in(host, name) for host in hosts))
    name = "january-business"
    both = [log_in(host, name) for host in (first, following)]
    shared = Client.__new__(Client)
    shared.host, shared.cookies = following, both[0].cookies
    print("SHARED_SESSION", shared.send("GET", "/api/subscriptions/current")[0])
    body = contract_body(both[0], "BUSINESS")
    race("contract", PROMOTION + "/contract", [(client, body) for client in both])
    register_card(both[0], "synthetic-auth-8")
    body = consent_body(both[1])
    race("consent", PROMOTION + "/consent", [(client, body) for client in both])
    body = payment_body(both[0])
    race("first payment", "/api/subscriptions/first-payment", [(client, body) for client in both])


def renewals(first, following):
    for name in ("january-pro", "january-business", "january-waiting"):
        both = [log_in(host, name) for host in (first, following)]
        body = consent_body(both[0])
        race(f"renewal consent {name}", PROMOTION + "/consent", [(client, body) for client in both])


if __name__ == "__main__":
    {"sign": sign, "renewals": renewals}[sys.argv[1]](*sys.argv[2:])
