"""Loopback only. Use the two upstream renderers from the deployed shell source."""
import concurrent.futures
import contextlib
import http.client
import http.server
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import statistics
import subprocess
import tempfile
import threading
import time
import unittest

SOURCE = Path(__file__).resolve().parents[2] / "deploy.sh"
HOST = "127.0.0.1"


def render(app, ops, maintenance, revision):
    text = SOURCE.read_text(encoding="utf-8")
    def function(name):
        offset = text.index(name + "() {")
        return text[offset:text.index("\nEOF\n}\n", offset) + len("\nEOF\n}\n")]
    # Only the two pure configuration generators are loaded. Never source deploy.sh.
    code = (
        'set -eu\nIMAGE_TAG=aaaaaaaaaaaa\nNGINX_REVISION="$1"\n'
        'MAINTENANCE_PORT="$2"\nOPS_ROUTE_PORT="$3"\n'
        + function("render_upstream_conf") + function("render_route_conf")
        + 'render_upstream_conf "$4"\nrender_route_conf\n'
    )
    return subprocess.check_output(
        [shutil.which("bash"), "-s", "--", str(revision), str(maintenance), str(ops), str(app)],
        input=code.encode("utf-8"), timeout=8,
    ).decode("utf-8")


def validate_and_reload(work, conf, maintenance):
    text = SOURCE.read_text(encoding="utf-8")
    validate = ""
    for name in ("nginx_route_marker() {", "nginx_validate_and_reload() {"):
        start = text.index(name)
        validate += text[start:text.index("\n}\n", start) + 3]
    code = """
set -eu
NGINX_UPSTREAM_CONF="$1"
MAINTENANCE_PORT="$2"
test_args=(-p "$3" -c "$NGINX_UPSTREAM_CONF" -e stderr)
nginx() { "$NGINX_BIN" "${test_args[@]}" "$@"; }
nginx_reload() { nginx -s reload; }
NGINX_RELOAD_SECONDS=35
nginx_time_left() { :; }
timeout() { shift 3; "$@"; }
""" + validate + "nginx_validate_and_reload\n"
    subprocess.run([shutil.which("bash"), "-s", "--", str(conf),str(maintenance),str(work)],
                   input=code.encode(),check=True,timeout=12)


def request(port, path, method="GET", slow=False):
    conn = http.client.HTTPConnection(HOST, port, timeout=6)
    try:
        headers = {"Cookie": "fixture=one", "Connection": "close"}
        if slow:
            headers["X-Slow"] = "yes"
        conn.request(method, path, headers=headers)
        response = conn.getresponse()
        return response.status, response.read().decode("utf-8"), response.getheader("Retry-After")
    finally:
        conn.close()


class Fixture(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.headers.get("Cookie") != "fixture=one":
            self.send_error(401)
            return
        if self.headers.get("X-Slow") == "yes":
            self.server.started.set()
            if not self.server.complete.wait(5):
                self.send_error(504)
                return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(self.server.label.encode())

    do_POST = do_GET

    def log_message(self, *args):
        pass


def until(predicate):
    end = time.monotonic() + 4
    while time.monotonic() < end:
        try:
            if predicate():
                return
        except ConnectionRefusedError:
            pass
        time.sleep(0.015)
    raise AssertionError("listener or reload not ready")


class SwitchTest(unittest.TestCase):
    def test_split_reload_drain_and_rollback(self):
        with contextlib.ExitStack() as stack:
            work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            for subdir in ("client", "proxy", "scgi", "fastcgi", "uwsgi", "logs"):
                (work / subdir).mkdir()

            def fixture(name):
                server = stack.enter_context(http.server.ThreadingHTTPServer((HOST, 0), Fixture))
                server.label = name
                server.started = threading.Event()
                server.complete = threading.Event()
                thread = threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True)
                thread.start()
                stack.callback(server.shutdown)
                return server

            old_app, old_ops = fixture("app-old"), fixture("ops-old")
            new_app, new_ops = fixture("app-new"), fixture("ops-new")
            # Reserve distinct ports including a deliberately unavailable single OPS.
            def reserve():
                sock = stack.enter_context(socket.socket())
                sock.bind((HOST, 0))
                return sock

            api, backup, unavailable = reserve(), reserve(), reserve()
            port, maintenance, down = [s.getsockname()[1] for s in (api, backup, unavailable)]
            conf = work / "test.conf"
            base = f"""
daemon off;
pid {work}/nginx.pid;
error_log stderr warn;
worker_processes 1;
events {{ worker_connections 512; }}
http {{
  access_log off;
  client_body_temp_path {work}/client;
  proxy_temp_path {work}/proxy;
  scgi_temp_path {work}/scgi;
  fastcgi_temp_path {work}/fastcgi;
  uwsgi_temp_path {work}/uwsgi;
  server {{
    listen 127.0.0.1:{port};
    location / {{ proxy_pass http://$sairo_upstream; }}
  }}
"""
            def configure(app, ops, revision):
                conf.write_text(base + render(app, ops, maintenance, revision) + "}\n", encoding="utf-8")
            configure(old_app.server_port, down, 0)
            api.close()
            backup.close()
            proc = subprocess.Popen([os.environ["NGINX_BIN"], "-p", str(work), "-c", str(conf), "-e", "stderr"])
            def stop():
                if proc.poll() is None:
                    proc.send_signal(signal.SIGQUIT)
                    proc.wait(timeout=8)
            stack.callback(stop)
            until(lambda: request(port, "/api/me")[:2] == (200, "app-old"))
            code, message, retry = request(port, "/api/ops/me")
            self.assertEqual((code, json.loads(message)["code"], retry), (503, "SERVICE_UNAVAILABLE", "5"))

            def switch(app, ops, revision):
                configure(app.server_port, ops.server_port, revision)
                start = time.monotonic()
                validate_and_reload(work, conf, maintenance)
                expected = f"route-aaaaaaaaaaaa-{app.server_port}-{ops.server_port}-{revision+1}"
                self.assertEqual(request(maintenance, "/route")[:2], (200, expected))
                for _ in range(10):
                    self.assertEqual(request(port, "/api/me")[:2], (200, app.label))
                    self.assertEqual(request(port, "/api/ops/me")[:2], (200, ops.label))
                    self.assertEqual(request(port, "/api/archive-grants", "POST")[:2], (200, ops.label))
                return round((time.monotonic()-start)*1000, 1)

            switch(old_app, old_ops, 1)
            samples = {"app": [], "ops": []}
            periods = []

            def measured_switch(label, app, ops, revision):
                begin = time.monotonic()
                duration = switch(app, ops, revision)
                periods.append((label, begin, time.monotonic()))
                return duration
            done = threading.Event()
            def observe(role, path):
                while not done.is_set():
                    start = time.monotonic()
                    response = request(port, path)
                    finish = time.monotonic()
                    samples[role].append((response[0], response[1], (finish - start) * 1000, start, finish))
                    time.sleep(0.006)

            with concurrent.futures.ThreadPoolExecutor(4) as pool:
                readers = [pool.submit(observe, "app", "/api/me"), pool.submit(observe, "ops", "/api/ops/me")]
                try:
                    durations = []
                    for role, path, old, app, ops, revision in [
                        ("ops", "/api/ops/me", old_ops, old_app, new_ops, 2),
                        ("app", "/api/me", old_app, new_app, new_ops, 3),
                    ]:
                        slow = pool.submit(request, port, path, "GET", True)
                        self.assertTrue(old.started.wait(2))
                        durations.append(measured_switch(role, app, ops, revision))
                        self.assertFalse(slow.done())
                        old.complete.set()
                        self.assertEqual(slow.result(timeout=2)[:2], (200, old.label))
                        until(lambda: any(s[1] == role+"-new" for s in samples[role]))
                    rollback = measured_switch("rollback", old_app, old_ops, 4)
                    for role in samples:
                        until(lambda: len(samples[role]) >= 15 and samples[role][-1][1] == role+"-old")
                finally:
                    old_ops.complete.set()
                    old_app.complete.set()
                    done.set()
                for reader in readers:
                    reader.result()
            for role, results in samples.items():
                self.assertEqual(set(r[0] for r in results), {200})
                self.assertEqual(set(r[1] for r in results), {role+"-old", role+"-new"})
                for phase, begin, end in periods:
                    interval = [item for item in results if begin <= item[3] and item[4] <= end]
                    self.assertGreater(len(interval), 1, (phase, role))
                    failed = sum(item[0] != 200 for item in interval)
                    self.assertEqual(failed, 0)
                    times = [begin, *(item[4] for item in interval), end]
                    gap = max(b - a for a, b in zip(times, times[1:]))
                    print("phase", phase, "route", role, "interval_ms", round((end - begin) * 1000, 1),
                          "reads", len(interval), "errors", failed, "max_sample_gap_ms", round(gap * 1000, 2))
                print(role, "reads",len(results), "errors",0, "max_ms",round(max(r[2] for r in results),2),
                      "p95_ms",round(statistics.quantiles([r[2] for r in results], n=20, method="inclusive")[18],2))
            print("isolated single OPS 503, recovery header 5, split reload ms", durations,
                  "rollback ms",rollback,"requests drained",2)


if __name__ == "__main__":
    unittest.main()
