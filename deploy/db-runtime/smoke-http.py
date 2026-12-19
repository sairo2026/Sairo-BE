"""Probe the real API processes from the disposable Compose network."""

import http.client
import json
import sys
import time
from http.cookies import SimpleCookie


class Client:
    def __init__(self, host):
        self.host = host
        self.cookies = SimpleCookie()

    def request(self, method, path, payload=None, upstream=None, statuses=(200,)):
        conn = http.client.HTTPConnection(self.host, 8080, timeout=5)
        headers = {"Cookie": "; ".join(cookie.OutputString(attrs=[]) for cookie in self.cookies.values())}
        if payload is not None:
            headers["Content-Type"] = "application/json"
        if "XSRF-TOKEN" in self.cookies:
            headers["X-XSRF-TOKEN"] = self.cookies["XSRF-TOKEN"].value
        try:
            conn.request(method, path, json.dumps(payload) if payload is not None else None, headers)
            response = conn.getresponse()
            if response.status not in statuses:
                raise RuntimeError(f"{self.host} {method} {path} returned {response.status}, expected {statuses}")
            if upstream and response.getheader("X-Boundary-Upstream") != upstream:
                raise RuntimeError(f"{method} {path} missed the expected upstream {upstream}")
            for name, value in response.getheaders():
                if name.lower() == "set-cookie":
                    self.cookies.load(value)
            raw = response.read()
            return json.loads(raw) if raw and "json" in response.getheader("Content-Type", "") else None
        finally:
            conn.close()


def wait_for_health(host):
    client = Client(host)
    until = time.monotonic() + 120
    while time.monotonic() < until:
        try:
            if client.request("GET", "/actuator/health")["status"] == "UP":
                return
        except (OSError, RuntimeError, http.client.HTTPException):
            pass
        time.sleep(2)
    raise RuntimeError(f"{host} did not become healthy")


def smoke_http():
    wait_for_health("operator")
    router = Client("router")
    ops_auth = "/api/ops/auth/kakao/start"
    router.request("GET", ops_auth, upstream="operator", statuses=(302,))
    Client("member").request("GET", ops_auth, statuses=(401, 403))
    router.request("GET", "/api/public/launch-offer", upstream="member")
    Client("operator").request("GET", "/api/public/launch-offer", statuses=(401, 403))
    router.request("POST", "/api/archive-grants", {}, upstream="operator", statuses=(401, 403))
    router.request("GET", "/api/archive-grants/current", upstream="member", statuses=(401, 403))
    print("HTTP_PASS router, separate JVMs, and wrong-runtime denials")

    # Reuse cookies explicitly on this isolated HTTP network so HTTPS-only cookies remain
    # required in the application while the smoke test needs no certificate infrastructure.
    router.request("GET", "/actuator/health", upstream="member")
    router.request(
        "POST",
        "/api/auth/login",
        {"email": "owner@boundary.invalid", "password": "Boundary-smoke-420!"},
        upstream="member",
    )
    quotes = "/api/subscriptions/flat-rate-quotes"
    quote = router.request("POST", quotes, {"planCode": "PERSONAL"}, "member", (201,))
    quote_id = quote["quoteId"]
    router.request(
        "POST",
        f"{quotes}/{quote_id}/accept",
        {
            "totalAmountWon": quote["totalAmountWon"],
            "termsVersion": quote["termsVersion"],
            "termsContentHash": quote["termsContentHash"],
            "agreed": True,
        },
        "member",
    )
    promotion = "/api/subscriptions/launch-promotion"
    assert router.request("GET", f"{promotion}?quoteId={quote_id}", upstream="member")["application"]["canApply"]
    request = {"quoteId": quote_id}
    first = router.request("POST", f"{promotion}/apply", request, "member")
    assert first["chargedAmountWon"] == 0 and first["monthlyAmountWon"] == 39000
    assert router.request("POST", f"{promotion}/apply", request, "member") == first
    status = router.request("GET", promotion, upstream="member")["application"]
    assert status["issuedTrial"]["status"] == "ACTIVE" and not status["canApply"]
    print("HTTP_PASS owner login, quote, accept, V52 issuance, replay and readback")

    catalog = router.request("GET", "/api/terms?context=SIGNUP", upstream="member")["items"]
    tos = [item["version"] for item in catalog if item["termsCode"] == "TOS"]
    if tos != ["1.1"]:
        raise RuntimeError(f"signup catalog serves TOS {tos}, expected only 1.1")
    print("HTTP_PASS signup catalog keeps TOS 1.1")


if __name__ == "__main__":
    if sys.argv[1:] == ["wait-member"]:
        wait_for_health("member")
    elif not sys.argv[1:]:
        smoke_http()
    else:
        raise SystemExit("Usage: smoke-http.py [wait-member]")
