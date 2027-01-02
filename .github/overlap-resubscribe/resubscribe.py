import json
import sys

from offices import PROMOTION, register_card
from overlap import LEAVERS, log_in, race

CONTRACT = "/api/subscriptions/flat-rate-contract"
CONVERSION = "/api/subscriptions/flat-rate-paid-conversion"
QUOTES = "/api/subscriptions/flat-rate-quotes"
FIRST_PAYMENT = "/api/subscriptions/first-payment"
CURRENT = "/api/subscriptions/current"
SCREENS = (CURRENT, CONTRACT, CONVERSION, PROMOTION, "/api/auth/context", "/api/subscriptions/seat-capacity",
           "/api/billing/invoices", "/api/billing/seat-plan-preview", "/api/refund-requests")


def short(answer):
    status, body = answer
    body = body or {}
    return status, body.get("errorCode") or body.get("code") or ""


def look(label, hosts):
    broken = 0
    for name in LEAVERS:
        for server, host in hosts:
            client = log_in(host, name)
            answers = {path: client.send("GET", path) for path in SCREENS}
            print("SEEN", label, server, name, json.dumps({p.rsplit("/", 1)[-1]: a[0] for p, a in answers.items()}))
            current, conversion = (answers[path][1] or {} for path in (CURRENT, CONVERSION))
            print("SEEN", label, server, name, json.dumps({
                **{k: current.get(k) for k in ("status", "contractPlan", "nextChargeAmount", "currentPeriodEnd",
                                               "pastDueSince", "outstandingAmount", "canRetryPayment")},
                "contractKind": conversion.get("contractKind"), "state": conversion.get("state")}, ensure_ascii=False))
            broken += sum(status >= 500 for status, _ in answers.values())
    return broken


def confirmation(status):
    offer = status["offer"]
    return {k: offer.get(k) for k in (
        "quoteId", "termsVersion", "termsContentHash", "monthlyAmountWon", "vatAmountWon", "memberLimit",
        "firstChargeEligibleAt", "statementHash")} | acknowledged(offer) | {"confirmed": True}


def acknowledged(shown):
    return {"acknowledgedCheckItems": [{k: item[k] for k in ("code", "sha256")} for item in shown.get("checkItems", [])]}


def come_back(name, following, latest):
    older, newer = log_in(following, name), log_in(latest, name)
    quote = newer.ok("POST", QUOTES, {"planCode": "PERSONAL"})
    newer.ok("POST", f"{QUOTES}/{quote['quoteId']}/accept", {
        "totalAmountWon": quote["totalAmountWon"], "termsVersion": quote["termsVersion"],
        "termsContentHash": quote["termsContentHash"], "agreed": True})
    body = confirmation(newer.ok("GET", f"{CONTRACT}?quoteId={quote['quoteId']}"))
    refused = older.send("POST", CONTRACT, body)
    print("OLDER_CONTRACT", name, *short(refused))
    if not 400 <= refused[0] < 500:
        raise SystemExit(f"{name}: the older server answered {refused[0]} to a new contract")
    contract = newer.ok("POST", CONTRACT, body)
    conversion = newer.ok("GET", CONVERSION)
    if not conversion["cardReady"]:
        register_card(newer, "synthetic-auth-5")
        conversion = newer.ok("GET", CONVERSION)
    if conversion["contractId"] != contract["contractId"]:
        raise SystemExit(f"{name}: the consent is for another contract")
    body = {k: conversion[k] for k in (
        "contractId", "termsVersion", "monthlyAmountWon", "vatAmountWon", "memberLimit", "statementHash",
        "termsContentHash")} | acknowledged(conversion) | {
            "confirmed": True, "expectedCardRegisteredAt": conversion["cardRegisteredAt"]}
    newer.ok("POST", CONVERSION, body)
    payment = {"contractId": contract["contractId"], "expectedPriceRevision": contract["priceRevision"],
               "expectedAmountWon": contract["monthlyAmountWon"]}
    race(f"first payment {name}", FIRST_PAYMENT, [(older, payment), (newer, payment), (newer, payment)])


if __name__ == "__main__":
    action, older_host, newer_host = sys.argv[1:4]
    servers = (("older", older_host), ("newer", newer_host))
    if action == "come-back":
        look("ended", servers)
        for person in LEAVERS:
            come_back(person, older_host, newer_host)
    print("SERVER_ERRORS", look("after" if action == "come-back" else "later", servers))
