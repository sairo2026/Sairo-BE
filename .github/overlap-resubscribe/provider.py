import json
import struct
import sys
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Lock
from urllib.parse import parse_qs, unquote, urlparse

folder, replies, declined, lock = Path(sys.argv[1]), {}, set(), Lock()
orders = json.loads((folder / "orders.json").read_text() or "{}")
log = open(folder / "calls", "a", buffering=1)


def now():
    offset = struct.unpack("<q", Path("/clock/offset.bin").read_bytes())[0]
    return (datetime.now(timezone(timedelta(hours=9))) + timedelta(seconds=offset)).isoformat(timespec="seconds")


def note(*parts):
    log.write(" ".join([now(), *map(str, parts)]) + "\n")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def reply(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        path = urlparse(self.path).path
        if "orderId" in body:
            time.sleep(1)
        with lock:
            if path == "/v1/billing/authorizations/issue":
                note("issue", body["customerKey"])
                return self.reply(200, {
                    "mId": "synthetic-merchant", "customerKey": body["customerKey"],
                    "billingKey": "synthetic-billing-key-" + body["authKey"], "method": "카드",
                    "card": {"issuerCode": "61", "number": f"12345678****{body['authKey'][-1]}23*"}})
            if path.endswith("/cancel"):
                note("cancel", path)
                return self.reply(500, {"code": "UNEXPECTED_CANCEL"})
            if not path.startswith("/v1/billing/"):
                note("other", path)
                return self.reply(404, {"code": "NOT_FOUND"})
            key = self.headers.get("Idempotency-Key")
            note("charge", body["orderId"], body["customerKey"], body["amount"])
            if body["amount"] == 79000 and not declined:
                declined.add(key)
            if key in declined:
                return self.reply(403, {"code": "REJECT_CARD_PAYMENT", "message": "declined"})
            if key not in replies:
                orders[body["orderId"]] = replies[key] = {
                    "mId": "synthetic-merchant", "orderId": body["orderId"],
                    "paymentKey": "fixture-" + body["orderId"], "status": "DONE", "totalAmount": body["amount"],
                    "balanceAmount": body["amount"], "approvedAt": now(),
                    "receipt": {"url": "https://receipt.invalid/" + body["orderId"]}}
                (folder / "orders.json").write_text(json.dumps(orders))
            return self.reply(200, replies[key])

    def do_DELETE(self):
        with lock:
            note("delete", "billing-key")
            return self.reply(200, {})

    def do_GET(self):
        url = urlparse(self.path)
        with lock:
            if url.path == "/ready":
                return self.reply(200, {})
            if url.path == "/v1/transactions":
                if "startingAfter" in parse_qs(url.query):
                    return self.reply(200, [])
                return self.reply(200, [
                    {"mId": "synthetic-merchant", "orderId": o["orderId"], "status": "DONE", "amount": o["totalAmount"],
                     "transactionKey": o["paymentKey"], "transactionAt": o["approvedAt"]} for o in orders.values()])
            order = unquote(url.path.rsplit("/", 1)[-1])
            note("inquire", order)
            found = orders.get(order)
            return self.reply(200, found) if found else self.reply(404, {"code": "NOT_FOUND_PAYMENT"})


ThreadingHTTPServer(("0.0.0.0", 8080), Handler).serve_forever()
