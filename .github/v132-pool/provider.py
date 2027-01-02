import json
import sys
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Lock
from urllib.parse import parse_qs, unquote, urlparse

orders, replies, lock = {}, {}, Lock()
log = open(sys.argv[1], "a", buffering=1)


def note(kind, order, customer="-"):
    log.write(f"{time.strftime('%H:%M:%S', time.gmtime())} {kind} {order} {customer}\n")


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
        with lock:
            if path.endswith("/cancel"):
                note("cancel", path)
                return self.reply(500, {"code": "UNEXPECTED_CANCEL"})
            if not path.startswith("/v1/billing/"):
                note("other", path)
                return self.reply(404, {"code": "NOT_FOUND"})
            key = self.headers.get("Idempotency-Key")
            note("charge", body["orderId"], body["customerKey"])
            if key not in replies:
                at = datetime.now(timezone(timedelta(hours=9))).isoformat(timespec="seconds")
                orders[body["orderId"]] = replies[key] = {
                    "orderId": body["orderId"], "paymentKey": "fixture-" + body["orderId"], "status": "DONE",
                    "totalAmount": body["amount"], "balanceAmount": body["amount"], "approvedAt": at}
            return self.reply(200, replies[key])

    def do_GET(self):
        url = urlparse(self.path)
        with lock:
            if url.path == "/ready":
                return self.reply(200, {})
            if url.path == "/v1/transactions":
                if "startingAfter" in parse_qs(url.query):
                    return self.reply(200, [])
                return self.reply(200, [
                    {"orderId": o["orderId"], "status": "DONE", "amount": o["totalAmount"],
                     "transactionKey": o["paymentKey"], "transactionAt": o["approvedAt"]} for o in orders.values()])
            order = unquote(url.path.rsplit("/", 1)[-1])
            note("inquire", order)
            found = orders.get(order)
            return self.reply(200, found) if found else self.reply(404, {"code": "NOT_FOUND_PAYMENT"})


ThreadingHTTPServer(("0.0.0.0", 8080), Handler).serve_forever()
