import hashlib
import http.client
import http.server
import itertools
import json
import os
import re
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import threading
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
TESTS = HERE.parents[1] / "deploy" / "scripts" / "tests"
sys.path.insert(0, str(TESTS))
import test_deploy_script as release

release.OLD_TAG = "c5d3b4d84199eb1ed2e3afc37f32a50d40fecb22"
release.NEW_TAG = "4b053317ba104830b46d8e101f9ad20a5d9555dc"

NGINX = Path("/etc/nginx")
HOLD = NGINX / "conf.d" / "sairo-hold.conf"
ROUTE = NGINX / "conf.d" / "sairo-api-route.conf"
UPSTREAM = NGINX / "conf.d" / "sairo-api-upstream.conf"
SAIRO = Path("/opt/sairo")
LOCK = SAIRO / ".sairo-deploy.lock"
FLOOR = SAIRO / "minimum-runtime-schema"
WORKERS = SAIRO / "nginx-hold" / "workers"
OLD = {"api-alt": release.OLD_TAG, "api-ops-alt": release.OLD_TAG}
NEW = {"api": release.NEW_TAG, "api-ops": release.NEW_TAG}
DOMAIN = "api.sairo.agency"
NIGHT = "date -u -d '2027-01-02T16:00:00Z' +%s"
SITE = """server {
    listen 443 ssl;
    server_name api.sairo.agency;
    ssl_certificate /etc/nginx/ssl/test.pem;
    ssl_certificate_key /etc/nginx/ssl/test.key;
    client_max_body_size 10m;
    add_header X-Worker $pid always;
    location /api/import-batches {
        client_max_body_size 25m;
        proxy_set_header Host $host;
        proxy_pass http://$sairo_upstream;
    }
    location / {
        proxy_set_header Host $host;
        proxy_pass http://$sairo_upstream;
    }
}
"""
NAMES = {8080: "member-1", 8081: "member-2", 8082: "ops-1", 8083: "ops-2"}
BLOCKED_ROUTES = {
    "POST /api/exports", "POST /api/import-batches", "POST /api/import-batches/{batchId}/cancel",
    "POST /api/import-batches/{batchId}/execute", "POST /api/import-batches/{batchId}/property-activation",
    "POST /api/import-batches/{batchId}/retry-failed", "PUT /api/import-batches/{batchId}/mapping",
    "PUT /api/import-batches/{batchId}/rows/{rowNumber}/correction", "PUT /api/import-batches/{batchId}/sheet",
    "POST /api/ops/import-support-requests/{requestId}/execute", "POST /api/return-grants/{grantId}/export",
    "POST /api/archive-grants/{grantId}/documents/export",
}


class Backend(http.server.BaseHTTPRequestHandler):
    def answer(self):
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        self.server.seen.append((time.monotonic(), self.command, self.path, len(body)))
        code = 200 if self.headers.get("Cookie") == "session=yes" else 401
        data = json.dumps({"server": NAMES[self.server.server_port], "path": self.path}).encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = do_OPTIONS = answer

    def log_message(self, *args):
        pass


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 128


BACKENDS = {}
REVISION = iter(range(3, 10**6))


def connect():
    context = ssl.create_default_context()
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    conn = http.client.HTTPSConnection("127.0.0.1", 443, timeout=20, context=context)
    conn.connect()
    return conn


def ask(method, path, body=b"", cookie=True):
    conn = connect()
    try:
        conn.putrequest(method, path, skip_host=True)
        conn.putheader("Host", DOMAIN)
        conn.putheader("Content-Length", str(len(body)))
        conn.putheader("Connection", "close")
        if cookie:
            conn.putheader("Cookie", "session=yes")
        conn.endheaders()
        try:
            conn.send(body)
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError):
            pass
        response = conn.getresponse()
        text = response.read().decode()
        return response.status, response.headers, json.loads(text) if text else {}
    finally:
        conn.close()


def held(answer):
    return answer[0] == 503 and str(answer[1]["X-Sairo-Hold"]).startswith("hold-") and "가져오기와 내보내기" in answer[2]["message"]


def tree():
    return {str(p): (hashlib.sha256(p.read_bytes()).hexdigest(), p.stat().st_mode) for p in sorted(NGINX.rglob("*")) if p.is_file()}


def old_workers():
    found = 0
    for path in Path("/proc").glob("[0-9]*/cmdline"):
        try:
            found += path.read_bytes().startswith(b"nginx: worker process is shutting down")
        except OSError:
            pass
    return found


def until(check, seconds=20):
    end = time.monotonic() + seconds
    while not check():
        if time.monotonic() > end:
            raise AssertionError("not reached in time")
        time.sleep(0.05)


def functions(*names):
    lines, out = (TESTS.parents[1] / "deploy.sh").read_text(encoding="utf-8").split("\n"), []
    for name in names:
        quoted = False
        for line in lines[lines.index(f"{name}() {{"):]:
            out.append(line)
            if quoted:
                quoted = line != "EOF"
            elif re.search(r"<<'?EOF'?$", line):
                quoted = True
            elif line == "}":
                break
    return "\n".join(out) + "\n"


def serve(member, ops, tag):
    write_routes(member, ops, tag)
    subprocess.run(["nginx", "-t"], check=True, capture_output=True)
    subprocess.run(["systemctl", "reload", "nginx"], check=True)
    wanted = re.search(r'return 200 "(route-[^"]*)"', UPSTREAM.read_text()).group(1)
    def settled():
        seen = [subprocess.run(["curl", "-s", "--max-time", "2", url], capture_output=True, text=True).stdout
                for url in ("http://127.0.0.1:8099/route", "http://127.0.0.1:8098/")]
        return seen == [wanted, ""] and old_workers() == 0
    for _ in range(3):
        until(settled)
        time.sleep(0.2)


def write_routes(member, ops, tag):
    revision = next(REVISION)
    code = functions("render_upstream_conf", "render_route_conf") + (
        f'IMAGE_TAG={tag} MAINTENANCE_PORT=8099 OPS_ROUTE_PORT={ops} NGINX_REVISION={revision}\n'
        f'render_upstream_conf {member} > {UPSTREAM}\nrender_route_conf > {ROUTE}\n')
    subprocess.run(["bash", "-euc", code], check=True)


class Base(unittest.TestCase):
    def setUp(self):
        for path in (*NGINX.glob("sites-enabled/*"), *NGINX.glob("conf.d/*"), *NGINX.glob("conf.d/.s*")):
            path.unlink()
        shutil.rmtree(SAIRO, ignore_errors=True)
        SAIRO.mkdir()
        LOCK.touch()
        FLOOR.write_text("132\n")
        (NGINX / "sites-available" / "sairo").write_text(SITE)
        (NGINX / "sites-enabled" / "sairo").symlink_to("../sites-available/sairo")
        serve(8081, 8083, release.OLD_TAG)
        until(lambda: self.server("GET", "/api/me") == "member-2" and self.server("GET", "/api/ops/me") == "ops-2")
        for backend in BACKENDS.values():
            backend.seen.clear()
        self.before = tree()

    def server(self, method, path):
        try:
            return ask(method, path)[2].get("server")
        except OSError:
            return None

    def script(self, *edits, clock=NIGHT, wait=60):
        text = (HERE / "hold.sh").read_text(encoding="utf-8")
        for old, new in (("clock() { date -u +%s; }", f"clock() {{ {clock}; }}"), ("WORKER_WAIT=240", f"WORKER_WAIT={wait}"), *edits):
            self.assertEqual(text.count(old), 1, old)
            text = text.replace(old, new)
        path = SAIRO / "hold-test.sh"
        path.write_text(text, encoding="utf-8")
        return path

    def run_hold(self, *args, edits=(), **options):
        result = subprocess.run(["bash", self.script(*edits, **options), *args], capture_output=True, text=True, timeout=400)
        print(f"--- {self._testMethodName}: hold {' '.join(args)[:40]} -> {result.returncode}\n{result.stdout}{result.stderr}", flush=True)
        return result

    def turn_on(self):
        result = self.run_hold("on")
        self.assertEqual(result.returncode, 0)
        self.assertIn("ON and complete", result.stdout)

    def assert_off(self, member="member-2", ops="ops-2"):
        self.assertFalse(HOLD.exists())
        self.assertEqual(self.server("POST", "/api/exports"), member)
        self.assertEqual(self.server("POST", "/api/import-batches"), member)
        self.assertEqual(self.server("POST", "/api/ops/import-support-requests/3/execute"), ops)
        self.assertEqual(self.server("GET", "/api/me"), member)
        self.assertEqual(self.server("GET", "/api/ops/me"), ops)

    def assert_on(self, member="member-2", ops="ops-2"):
        for path in ("/api/exports", "/api/import-batches", "/api/ops/import-support-requests/3/execute"):
            self.assertTrue(held(ask("POST", path)), path)
        self.assertEqual(self.server("GET", "/api/me"), member)
        self.assertEqual(self.server("GET", "/api/ops/me"), ops)
        self.assertEqual(self.server("POST", "/api/archive-grants"), ops)


    def remove_containers(self):
        names = subprocess.run(["docker", "ps", "-aq", "--filter", "name=sairo-"], capture_output=True, text=True).stdout.split()
        if names:
            subprocess.run(["docker", "rm", "-f", *names], check=True, capture_output=True)

    def stop_containers(self, *names):
        subprocess.run(["docker", "stop", "-t", "1", *(f"sairo-{name}-1" for name in names)], check=True, capture_output=True)

    def start_containers(self, containers):
        self.addCleanup(self.remove_containers)
        self.remove_containers()
        for name, tag in containers.items():
            subprocess.run(["docker", "tag", "busybox", f"r.x/sairo-be:{tag}"], check=True)
            subprocess.run(["docker", "run", "-d", "--init", "--name", f"sairo-{name}-1", f"r.x/sairo-be:{tag}", "sleep", "600"], check=True, capture_output=True)


class HoldTest(Base):
    def test_on_twice_and_off_twice_leave_every_nginx_file_as_before(self):
        self.assertEqual(self.run_hold("status").returncode, 0)
        self.turn_on()
        first = HOLD.read_bytes()
        self.assertEqual({k: v for k, v in tree().items() if k != str(HOLD)}, self.before)
        self.assertEqual(self.run_hold("status").returncode, 10)
        self.assert_on()
        self.turn_on()
        self.assertEqual(HOLD.read_bytes(), first)
        off = self.run_hold("off")
        self.assertEqual(off.returncode, 0)
        self.assertIn("byte for byte", off.stdout)
        self.assertEqual(tree(), self.before)
        self.assert_off()
        again = self.run_hold("off")
        self.assertEqual(again.returncode, 0)
        self.assertIn("already off", again.stdout)
        self.assertEqual(self.run_hold("status").returncode, 0)
        self.assertEqual(tree(), self.before)

    def test_the_answer_has_the_error_format_of_the_server(self):
        self.turn_on()
        seen = set()
        for _ in range(3):
            code, headers, body = ask("POST", "/api/exports", b"{}")
            self.assertEqual((code, headers["Retry-After"], headers["Content-Type"], headers["Cache-Control"]), (503, "60", "application/json", "no-store"))
            self.assertEqual(set(body), {"code", "message", "traceId", "retryable", "retryAfterSeconds"})
            self.assertEqual((body["code"], body["retryable"], body["retryAfterSeconds"]), ("SERVICE_UNAVAILABLE", True, 60))
            self.assertRegex(body["traceId"], r"^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")
            seen.add(body["traceId"])
        self.assertEqual(len(seen), 3)

    def test_every_route_of_the_running_version(self):
        self.turn_on()
        blocked, wrong = set(), []
        routes = (HERE / "routes.txt").read_text(encoding="utf-8").split("\n")[:-1]
        self.assertGreater(len(routes), 670)
        for route in routes:
            method, path = route.split(" ")
            answer = ask(method, re.sub(r"\{[^}]*\}", "7", path))
            if held(answer):
                blocked.add(route)
            elif answer[0] != 200 or answer[2]["server"] != ("ops-2" if path.startswith("/api/ops/") or route == "POST /api/archive-grants" else "member-2"):
                wrong.append((route, answer[0], answer[2]))
        self.assertEqual(wrong, [])
        self.assertEqual(blocked, BLOCKED_ROUTES)
        print("routes", len(routes), "blocked", len(blocked))

    def test_path_variants_do_not_pass(self):
        self.turn_on()
        targets = ["/api/exports", "/api/import-batches", "/api/import-batches/7/execute", "/api/import-batches/7/retry-failed",
                   "/api/ops/import-support-requests/7/execute", "/api/return-grants/7/export", "/api/archive-grants/7/documents/export"]
        count = 0
        for backend in BACKENDS.values():
            backend.seen.clear()
        for path in targets:
            last = path.rsplit("/", 1)
            encoded = "".join("%%%02X" % ord(c) if c.isalpha() else c for c in path)
            for variant in (path, path + "/", path + "//", "/" + path, path.replace("/", "//"), path.replace("/api/", "/api/./"),
                            path.replace("/api/", "/api/me/../"), encoded, encoded.lower(), path.replace("/api/", "/api%2F"), last[0] + "%2f" + last[1],
                            path + "?a=1", path + "/?a=1", path + "?", path + "?/api/me", path + ";a=1", path + "%3Ba=1", path + "#x"):
                answer = ask("POST", variant)
                self.assertTrue(held(answer), (variant, answer[0], answer[2]))
                count += 1
        for method in ("PUT", "PATCH", "DELETE"):
            for path in ("/api/import-batches/7/sheet", "/api//import-batches/7/mapping?x=1", "/api/import%2dbatches/7"):
                self.assertTrue(held(ask(method, path)), (method, path))
                count += 1
        self.assertEqual([s for b in BACKENDS.values() for s in b.seen], [])
        for method, path in (("GET", "/api/exports"), ("GET", "/api/exports/7?a=/api/import-batches"), ("HEAD", "/api/import-batches"), ("OPTIONS", "/api/exports"),
                             ("OPTIONS", "/api/import-batches/7/execute"), ("GET", "/api/import-batches/7/rows"), ("POST", "/api/exportsx"), ("POST", "/api/import-batchesx"),
                             ("POST", "/api/import-support-requests/7/payment/confirm"), ("POST", "/api/me?next=/api/exports"), ("PUT", "/api/offices/current/export-policy")):
            answer = ask(method, path)
            self.assertEqual(answer[0], 200, (method, path))
            self.assertFalse(answer[1]["X-Sairo-Hold"])
        print("variants blocked", count)

    def test_large_bodies(self):
        self.turn_on()
        for size in (9 << 20, 20 << 20):
            self.assertTrue(held(ask("POST", "/api/import-batches", b"x" * size)), size)
        self.assertEqual(ask("POST", "/api/customers", b"x" * (9 << 20))[2]["server"], "member-2")

    def test_what_a_client_sees_when_it_sends_a_real_file(self):
        self.turn_on()
        upload = SAIRO / "upload.xlsx"
        upload.write_bytes(os.urandom(4 << 20))
        for backend in BACKENDS.values():
            backend.seen.clear()
        for protocol in ("--http1.1", "--http2"):
            for rate in ("100M", "1M"):
                result = subprocess.run(["curl", "-sk", protocol, "--limit-rate", rate, "--resolve", f"{DOMAIN}:443:127.0.0.1", "-o", "/dev/null", "-F", f"file=@{upload}",
                                         "-w", "code %{http_code} sent %{size_upload} seconds %{time_total} http %{http_version}", f"https://{DOMAIN}/api/import-batches"], capture_output=True, text=True)
                print("4 MiB upload", protocol, rate, "curl exit", result.returncode, result.stdout, flush=True)
                self.assertEqual(result.returncode, 0)
                self.assertIn("code 503", result.stdout)
        self.assertEqual([s for b in BACKENDS.values() for s in b.seen], [])

    def slow_upload(self):
        conn = connect()
        conn.putrequest("POST", "/api/import-batches", skip_host=True)
        for name, value in (("Host", DOMAIN), ("Cookie", "session=yes"), ("Content-Length", str(4 << 20))):
            conn.putheader(name, value)
        conn.endheaders()
        conn.send(b"x" * (1 << 20))
        time.sleep(0.5)
        return conn

    def finish(self, conn):
        conn.send(b"x" * (3 << 20))
        response = conn.getresponse()
        body = json.loads(response.read())
        conn.close()
        return response.status, body["server"]

    def test_an_upload_that_outlasts_the_wait_makes_it_give_up(self):
        conn = self.slow_upload()
        result = self.run_hold("on", wait=6)
        self.assertEqual(result.returncode, 3)
        self.assertIn("giving up. Do not start the release", result.stderr)
        self.assertNotIn("complete", result.stdout)
        self.assertEqual(tree(), self.before)
        self.assert_off()
        self.assertEqual(self.finish(conn), (200, "member-2"))
        until(lambda: old_workers() == 0)
        self.turn_on()

    def test_completion_waits_for_an_upload_in_progress(self):
        conn = self.slow_upload()
        script = self.script()
        process = subprocess.Popen(["bash", script, "on"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        self.addCleanup(process.kill)
        until(lambda: HOLD.exists() and held(ask("POST", "/api/import-batches")))
        time.sleep(8)
        self.assertIsNone(process.poll())
        self.assertEqual(self.run_hold("status").returncode, 11)
        self.assertEqual(self.finish(conn), (200, "member-2"))
        arrived = [s[0] for s in BACKENDS[8081].seen if s[3] == 4 << 20]
        output = process.communicate(timeout=60)[0]
        self.assertEqual((process.returncode, len(arrived)), (0, 1), output)
        self.assertLess(arrived[0], time.monotonic())
        self.assertIn("ON and complete", output)
        self.assert_on()

    def test_a_stopped_run_is_undone_and_a_killed_run_can_be_turned_off(self):
        conn = self.slow_upload()
        for sign, code in ((signal.SIGTERM, 3), (signal.SIGKILL, -9)):
            process = subprocess.Popen(["bash", self.script(), "on"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            until(lambda: HOLD.exists() and held(ask("POST", "/api/import-batches")))
            time.sleep(5)
            process.send_signal(sign)
            self.assertEqual(process.wait(timeout=60), code)
            self.assertEqual(subprocess.run(["flock", "-w", "35", str(LOCK), "true"]).returncode, 0)
            if sign == signal.SIGTERM:
                self.assertEqual(tree(), self.before)
                self.assert_off()
        self.assertEqual(self.run_hold("status").returncode, 11)
        self.assertEqual(self.finish(conn), (200, "member-2"))
        until(lambda: old_workers() == 0)
        self.assertEqual(self.run_hold("status").returncode, 10)
        with subprocess.Popen(["flock", str(LOCK), "sleep", "5"]):
            time.sleep(0.5)
            self.assertEqual(self.run_hold("off").returncode, 0)
        self.assertEqual(self.run_hold("off").returncode, 0)
        self.assertEqual(tree(), self.before)
        self.assert_off()

    def test_a_hold_that_nginx_rejects_or_does_not_apply_is_undone(self):
        for name, edit, text in (("rejected", ("    server_name _;\n", "    server_nam _;\n"), "nginx -t rejects the hold"),
                                 ("not applied", ("HOLD=$CONF/sairo-hold.conf", "HOLD=$CONF/a-hold.conf"), "expected"),
                                 ("reload fails", ("nginx_reload() { if", "nginx_reload() { if [ ! -e /opt/sairo/once ]; then touch /opt/sairo/once; return 1; fi; if"), "the reload failed")):
            with self.subTest(name):
                result = self.run_hold("on", edits=(edit,))
                self.assertEqual(result.returncode, 3)
                self.assertIn(text, result.stderr)
                self.assertIn("the earlier configuration serves", result.stderr)
                self.assertEqual(tree(), self.before)
                self.assert_off()
                until(lambda: old_workers() == 0)

    def test_refusals_change_nothing(self):
        noon = "date -u -d '2027-01-03T03:00:00Z' +%s"
        late = "date -u -d '2027-01-02T21:10:00Z' +%s"
        for mode, clock in (("on", noon), ("on", late), ("off", noon)):
            self.assertEqual(self.run_hold(mode, clock=clock).returncode, 1)
        with subprocess.Popen(["flock", str(LOCK), "sleep", "300"], start_new_session=True) as holder:
            time.sleep(0.5)
            for mode in ("on", "off"):
                result = self.run_hold(mode)
                self.assertEqual(result.returncode, 1)
                self.assertIn("a deployment is running", result.stderr)
            os.killpg(holder.pid, signal.SIGKILL)
        with socket.create_server(("127.0.0.1", 8098)):
            result = self.run_hold("on")
            self.assertEqual(result.returncode, 1)
            self.assertIn("port 8098 is in use", result.stderr)
        self.assertEqual(tree(), self.before)
        write_routes(8080, 8082, release.NEW_TAG)
        for mode in ("on", "off"):
            result = self.run_hold(mode)
            self.assertEqual(result.returncode, 1)
            self.assertIn("not the running route", result.stderr)
        self.assertEqual(self.server("GET", "/api/me"), "member-2")

    def test_every_cut_of_the_file_is_rejected_or_has_no_effect(self):
        self.turn_on()
        whole = HOLD.read_bytes()
        rejected = harmless = 0
        for size in sorted({*range(0, len(whole), 61), *(m.end() for m in re.finditer(b"\n", whole)), len(whole) - 2}):
            if size >= len(whole) - 1:
                continue
            HOLD.write_bytes(whole[:size])
            if subprocess.run(["nginx", "-t"], capture_output=True).returncode:
                rejected += 1
            else:
                self.assertNotIn(b"$sairo_upstream", whole[:size])
                harmless += 1
        print("cuts rejected", rejected, "accepted without a routing rule", harmless)
        self.assertGreater(rejected, 20)
        HOLD.write_bytes(whole[: len(whole) // 2])
        result = self.run_hold("status")
        self.assertEqual(result.returncode, 11)
        self.assertIn("BROKEN", result.stdout)
        self.assert_on()
        self.assertEqual(self.run_hold("on").returncode, 1)
        self.assertEqual(self.run_hold("off").returncode, 0)
        self.assertEqual(tree(), self.before)
        HOLD.write_bytes(whole[: len(whole) // 2])
        self.turn_on()

    def test_old_servers(self):
        new = {"api": release.NEW_TAG, "api-ops": release.NEW_TAG}
        old = {"api-alt": release.OLD_TAG, "api-ops-alt": release.OLD_TAG}
        start = self.start_containers
        def check(code):
            self.assertEqual(self.run_hold("retired", release.OLD_TAG).returncode, code)
        start({**new, **old})
        check(5)
        subprocess.run(["docker", "stop", "-t", "1", "sairo-api-alt-1"], check=True, capture_output=True)
        check(5)
        subprocess.run(["docker", "pause", "sairo-api-ops-alt-1"], check=True, capture_output=True)
        check(5)
        subprocess.run(["docker", "unpause", "sairo-api-ops-alt-1"], check=True, capture_output=True)
        subprocess.run(["docker", "stop", "-t", "1", "sairo-api-ops-alt-1"], check=True, capture_output=True)
        check(0)
        subprocess.run(["docker", "stop", "-t", "1", "sairo-api-1"], check=True, capture_output=True)
        check(5)
        start({**new, "migrate-run": release.OLD_TAG})
        check(5)
        self.assertEqual(self.run_hold("retired", "abc").returncode, 1)


    def test_off_needs_an_unchanged_schema_or_both_old_servers_stopped(self):
        self.turn_on()
        kept = HOLD.read_bytes()

        def refused(text, **options):
            result = self.run_hold("off", **options)
            self.assertEqual(result.returncode, 1)
            self.assertIn("the hold stays until both servers of c5d3b4d8 are stopped", result.stderr)
            self.assertIn(text, result.stdout)
            self.assertEqual(HOLD.read_bytes(), kept)
            self.assertEqual(self.run_hold("status").returncode, 10)
            self.assert_on()

        self.start_containers({**NEW, **OLD})
        for floor in ("169\n", "133\n", "131\n", "", "0132\n", "132 x\n", None):
            if floor is None:
                FLOOR.unlink()
            else:
                FLOOR.write_text(floor)
            with self.subTest(floor=floor):
                refused("NOT RETIRED")
        FLOOR.write_text("169\n")
        self.stop_containers("api-alt")
        refused("NOT RETIRED")
        self.stop_containers("api-ops-alt")
        refused("docker could not be read", edits=(("told=\"\"\ncase", "docker() { return 1; }\ntimeout() { shift 3; \"$@\"; }\ntold=\"\"\ncase"),))
        self.stop_containers("api")
        refused("NOT RETIRED")
        subprocess.run(["docker", "start", "sairo-api-1"], check=True, capture_output=True)
        off = self.run_hold("off")
        self.assertEqual(off.returncode, 0)
        self.assertIn("RETIRED: no container", off.stdout)
        self.assert_off()
        FLOOR.write_text("132\n")
        self.turn_on()
        self.start_containers(OLD)
        off = self.run_hold("off")
        self.assertEqual(off.returncode, 0)
        self.assertIn("the schema change has not started", off.stdout)
        self.assert_off()
        FLOOR.unlink()
        result = self.run_hold("on")
        self.assertEqual(result.returncode, 1)
        self.assertIn("could not be turned off again", result.stderr)
        self.assertEqual(tree(), self.before)

    def test_a_repeated_on_that_cannot_finish_keeps_the_hold_after_the_schema_change(self):
        self.turn_on()
        kept = HOLD.read_bytes()
        FLOOR.write_text("169\n")
        self.start_containers(OLD)
        conn = connect()
        conn.putrequest("POST", "/api/customers", skip_host=True)
        for name, value in (("Host", DOMAIN), ("Cookie", "session=yes"), ("Content-Length", "4")):
            conn.putheader(name, value)
        conn.endheaders()
        conn.send(b"x")
        time.sleep(0.5)
        subprocess.run(["systemctl", "reload", "nginx"], check=True)
        until(lambda: old_workers() == 1)
        result = self.run_hold("on", wait=4)
        self.assertEqual(result.returncode, 2)
        self.assertIn("it stays", result.stderr)
        self.assertEqual(HOLD.read_bytes(), kept)
        self.assert_on()
        self.assertEqual(self.run_hold("status").returncode, 11)
        conn.send(b"xxx")
        self.assertEqual(conn.getresponse().status, 200)
        conn.close()
        until(lambda: old_workers() == 0)
        self.turn_on()
        self.assertEqual(HOLD.read_bytes(), kept)
        self.assertEqual(self.run_hold("status").returncode, 10)

    def test_a_worker_of_before_that_never_says_it_shuts_down_is_not_overlooked(self):
        master = subprocess.run(["systemctl", "show", "-p", "MainPID", "--value", "nginx"], capture_output=True, text=True).stdout.strip()
        workers = Path(f"/proc/{master}/task/{master}/children").read_text().split()
        self.assertGreater(len(workers), 1)
        frozen = int(workers[0])
        self.addCleanup(lambda: Path(f"/proc/{frozen}").exists() and os.kill(frozen, signal.SIGCONT))
        os.kill(frozen, signal.SIGSTOP)
        result = self.run_hold("on", wait=6)
        self.assertEqual(result.returncode, 3)
        self.assertIn("not confirmed gone: 1 after", result.stderr)
        until(lambda: old_workers() == 0)
        self.assertEqual(Path(f"/proc/{frozen}/cmdline").read_bytes().rstrip(b"\0"), b"nginx: worker process")
        self.assertEqual(tree(), self.before)
        status = self.run_hold("status")
        self.assertEqual(status.returncode, 11)
        self.assertIn("not confirmed gone: 1", status.stdout)
        os.kill(frozen, signal.SIGCONT)
        until(lambda: not Path(f"/proc/{frozen}").exists())
        self.assertEqual(self.run_hold("status").returncode, 0)
        self.turn_on()
        listed = WORKERS.read_text().split("\n")
        self.assertRegex(listed[0], "^before hold-[0-9]{10}$")
        self.assertEqual(listed[-2], f"end {len(workers)}")

    def test_workers_that_cannot_be_read_are_never_taken_as_gone(self):
        fake = SAIRO / "proc"
        edits = (("PROC=/proc", f"PROC={fake}"), ("main_pid() { timeout", "main_pid() { echo 10; return; timeout"))

        def process(pid, title, parent, start):
            folder = fake / str(pid)
            shutil.rmtree(folder, ignore_errors=True)
            folder.mkdir(parents=True)
            (folder / "cmdline").write_bytes(title)
            (folder / "stat").write_text(f"{pid} (a) b) S {parent} " + "0 " * 17 + f"{start} 0 0\n")

        def refused(**options):
            result = self.run_hold("on", **options)
            self.assertEqual(result.returncode, 1)
            self.assertIn("the nginx workers could not be read", result.stderr)
            self.assertEqual(tree(), self.before)

        refused(edits=(("main_pid() { timeout", "main_pid() { echo 1; return; timeout"),))
        refused(edits=(("main_pid() { timeout", "main_pid() { echo; return; timeout"),))
        process(10, b"nginx: master process /usr/sbin/nginx\0", 1, 5)
        process(12, b"", 2, 5)
        refused(edits=edits)
        for name, damage in (("no start time", lambda: (fake / "11/stat").write_text("11 (nginx) S 10\n")),
                             ("stat", lambda: ((fake / "11/stat").unlink(), (fake / "11/stat").mkdir())),
                             ("title", lambda: ((fake / "11/cmdline").unlink(), (fake / "11/cmdline").mkdir()))):
            process(11, b"nginx: worker process\0", 10, 7)
            damage()
            with self.subTest(name):
                refused(edits=edits)
        self.turn_on()
        whole = WORKERS.read_text()
        mark = whole.split("\n")[0].split(" ")[1]
        for name, text in (("cut", whole[:-7]), ("another hold", whole.replace(mark, "hold-1700000000")), ("odd line", whole.replace("\n", "\nx ", 1)), ("none", None)):
            with self.subTest(name):
                if text is None:
                    WORKERS.unlink()
                else:
                    WORKERS.write_text(text)
                self.assertEqual(self.run_hold("status").returncode, 11)
        result = self.run_hold("on", wait=4)
        self.assertEqual(result.returncode, 3)
        self.assertIn("not confirmed gone: unread", result.stderr)
        self.assertEqual(tree(), self.before)

    def test_off_is_not_stated_while_the_lock_is_used_or_the_route_differs(self):
        self.assertEqual(self.run_hold("status").returncode, 0)
        with subprocess.Popen(["flock", str(LOCK), "sleep", "300"], start_new_session=True) as holder:
            time.sleep(0.5)
            status = self.run_hold("status")
            self.assertEqual(status.returncode, 11)
            self.assertIn("the deployment lock is in use", status.stdout)
            os.killpg(holder.pid, signal.SIGKILL)
        self.assertEqual(self.run_hold("status").returncode, 0)
        write_routes(8080, 8082, release.NEW_TAG)
        status = self.run_hold("status")
        self.assertEqual(status.returncode, 11)
        self.assertIn("not the running route", status.stdout)


class ReleaseTest(Base):
    def setUp(self):
        super().setUp()
        self.release = release.DeployScriptTests("test_healthy_deploy_records_last_good_and_verified_marker")
        self.release.setUp()
        self.addCleanup(self.release.doCleanups)
        r = self.release
        r.nginx_dir = NGINX
        (r.bin / "nginx").unlink()
        (r.bin / "systemctl").unlink()
        (r.bin / "ss").rename(r.bin / "ss-stub")
        (r.bin / "curl").rename(r.bin / "curl-stub")
        for name, body in (("curl", 'case "$*" in *:8099/*) exec /usr/bin/curl "$@" ;; esac\nexec curl-stub "$@"\n'), ("sleep", "exec /usr/bin/sleep 0.3\n"),
                           ("ss", 'if [ -f "$STUB_DIR/ss-fails-for" ] && [[ "$*" == *"$(cat "$STUB_DIR/ss-fails-for")"* ]]; then exit 1; fi\nexec ss-stub "$@"\n'),
                           ("systemctl", 'if [ -f "$STUB_DIR/refuse-member" ] && grep -q "127.0.0.1:$(cat "$STUB_DIR/refuse-member") max_fails=0;" /etc/nginx/conf.d/sairo-api-upstream.conf; then rm "$STUB_DIR/refuse-member"; exit 1; fi\nexec /usr/bin/systemctl "$@"\n')):
            (r.bin / name).write_text("#!/usr/bin/env bash\n" + body)
            (r.bin / name).chmod(0o755)
        r.set_memory(4000)
        r.mark_verified()
        r.enable_split()
        (r.stub / f"runtime-schema-{release.NEW_TAG}").write_text("169\n")
        (r.stub / f"runtime-schema-{release.OLD_TAG}").write_text("132\n")
        (r.stub / "flyway-version").write_text("132\n")
        (r.deploy_dir / "minimum-runtime-schema").write_text("132\n")
        for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
            (r.stub / f"terms-guard-stub-{service}").touch()
        self.stop = threading.Event()
        self.failures, self.seen, self.reads, self.holds = [], {"/api/me": {}, "/api/ops/me": {}}, 0, 0

    def running(self, *services):
        for service in services:
            (self.release.stub / f"running-{service}").write_text(release.OLD_TAG + "\n")

    def watch(self):
        while not self.stop.is_set():
            for path, seen in self.seen.items():
                answer = ask("GET", path)
                self.reads += 1
                if answer[0] != 200:
                    self.failures.append((path, answer[0], answer[2]))
                elif seen.setdefault(int(answer[1]["X-Worker"]), answer[2]["server"]) != answer[2]["server"]:
                    self.failures.append((path, "one worker used two routes", answer[2]))
            for path in ("/api/import-batches/7/execute", "/api/ops/import-support-requests/7/execute", "/api/exports"):
                answer = ask("POST", path)
                self.holds += 1
                if not held(answer):
                    self.failures.append((path, answer[0], answer[2]))

    def left_running(self):
        found = {}
        for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
            path = self.release.stub / f"running-{service}"
            if path.exists():
                found[service] = path.read_text().strip()
        return found

    def check_retired(self, code):
        servers = self.left_running()
        print("servers the release left running", servers)
        self.start_containers(servers)
        self.assertEqual(self.run_hold("retired", release.OLD_TAG).returncode, code)
        if code:
            kept = HOLD.read_bytes()
            off = self.run_hold("off")
            self.assertEqual(off.returncode, 1)
            self.assertIn("the hold stays until both servers", off.stderr)
            self.assertEqual(HOLD.read_bytes(), kept)
            self.assertEqual(self.run_hold("status").returncode, 10)

    def deploy(self, migrates=True, **env):
        thread = threading.Thread(target=self.watch)
        thread.start()
        try:
            time.sleep(0.5)
            result = self.release.run_deploy(release.NEW_TAG, extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1", **env})
            time.sleep(0.5)
        finally:
            self.stop.set()
            thread.join()
        self.servers = {path: [name for name, _ in itertools.groupby(seen[pid] for pid in sorted(seen))] for path, seen in self.seen.items()}
        print(f"--- {self._testMethodName}: deploy.sh -> {result.returncode}\n{result.stdout[-3500:]}\n{result.stderr[-3500:]}\nreads {self.reads}, holds {self.holds}, servers {self.servers}", flush=True)
        self.assertEqual(self.failures, [])
        self.assertGreater(self.reads, 20)
        migrated = [line for line in self.release.docker_log().splitlines() if " migrate" in line and " run " in line]
        floor = (self.release.deploy_dir / "minimum-runtime-schema").read_text().strip()
        print("migration commands", len(migrated), "schema floor", floor)
        FLOOR.write_text(floor + "\n")
        self.assertEqual((bool(migrated), floor), (migrates, "169" if migrates else "132"))
        return result

    def test_requests_reach_the_new_servers_while_it_is_on(self):
        self.running("api-alt", "api-ops-alt")
        self.release.set_healthy(release.NEW_TAG, release.OLD_TAG)
        self.turn_on()
        kept = HOLD.read_bytes()
        self.assertEqual(self.deploy().returncode, 0)
        self.assertEqual(self.servers, {"/api/me": ["member-2", "member-1"], "/api/ops/me": ["ops-2", "ops-1"]})
        self.assertEqual(HOLD.read_bytes(), kept)
        self.assertEqual(self.run_hold("status").returncode, 10)
        self.assert_on("member-1", "ops-1")
        self.check_retired(0)
        off = self.run_hold("off")
        self.assertEqual(off.returncode, 0)
        self.assertIn("files that differ from before", off.stdout)
        self.assert_off("member-1", "ops-1")
        after = tree()
        self.assertEqual({k for k in after if after[k] != self.before.get(k)} | (self.before.keys() - after.keys()), {str(UPSTREAM), str(ROUTE)})
        self.assertIn(b"127.0.0.1:8080 max_fails=0;", UPSTREAM.read_bytes())
        self.assertEqual(self.run_hold("status").returncode, 0)

    def leftover(self, env, left):
        self.running("api-alt", "api-ops-alt")
        self.release.set_healthy(release.NEW_TAG, release.OLD_TAG)
        self.turn_on()
        kept = HOLD.read_bytes()
        result = self.deploy(**env)
        self.assertEqual(result.returncode, 3)
        self.assertEqual(self.servers, {"/api/me": ["member-2", "member-1"], "/api/ops/me": ["ops-2", "ops-1"]})
        self.assertEqual({k for k, v in self.left_running().items() if v == release.OLD_TAG}, left)
        self.assertEqual(HOLD.read_bytes(), kept)
        self.assert_on("member-1", "ops-1")
        self.assertEqual(self.run_hold("status").returncode, 10)
        self.check_retired(5)

    def test_both_old_servers_that_are_left_running_are_reported(self):
        (self.release.stub / "running-imports").write_text("imports:1;locks:0;charges:0\n")
        self.leftover({"WORK_DRAIN_SECONDS": "10"}, {"api-alt", "api-ops-alt"})

    def test_an_old_operator_server_that_is_left_running_is_reported(self):
        (self.release.stub / "ss-fails-for").write_text("127.0.0.1:8083")
        self.leftover({}, {"api-ops-alt"})

    def test_a_member_switch_that_nginx_does_not_take_returns_the_operator_route(self):
        self.running("api-alt", "api-ops-alt")
        self.release.set_healthy(release.NEW_TAG, release.OLD_TAG)
        (self.release.stub / "refuse-member").write_text("8080")
        self.turn_on()
        kept = HOLD.read_bytes()
        result = self.deploy()
        self.assertEqual(result.returncode, 1)
        self.assertFalse((self.release.stub / "refuse-member").exists())
        self.assertIn("nginx did not accept the split routing change", result.stderr)
        self.assertEqual(self.servers, {"/api/me": ["member-2"], "/api/ops/me": ["ops-2", "ops-1", "ops-2"]})
        self.after_a_failed_release(kept, "member-2", "ops-2")

    def test_a_new_member_that_never_gets_ready_returns_the_operator_route(self):
        self.running("api-alt", "api-ops-alt")
        self.release.set_healthy(release.OLD_TAG)
        (self.release.stub / "healthy-ops-tags").write_text(release.NEW_TAG + "\n" + release.OLD_TAG + "\n")
        self.turn_on()
        kept = HOLD.read_bytes()
        self.assertEqual(self.deploy().returncode, 1)
        self.assertEqual(self.servers, {"/api/me": ["member-2"], "/api/ops/me": ["ops-2", "ops-1", "ops-2"]})
        self.after_a_failed_release(kept, "member-2", "ops-2")

    def test_a_member_that_fails_after_the_switch_returns_both_routes(self):
        serve(8080, 8082, release.OLD_TAG)
        self.running("api", "api-ops")
        self.release.set_healthy(release.NEW_TAG, release.OLD_TAG)
        (self.release.stub / "fail-after-member-switch").write_text(":8081")
        self.turn_on()
        kept = HOLD.read_bytes()
        self.assertEqual(self.deploy().returncode, 1)
        self.assertEqual(self.servers, {"/api/me": ["member-1", "member-2", "member-1"], "/api/ops/me": ["ops-1", "ops-2", "ops-1"]})
        self.after_a_failed_release(kept, "member-1", "ops-1")

    def after_a_failed_release(self, kept, member, ops):
        self.assertEqual(HOLD.read_bytes(), kept)
        self.assertEqual(self.run_hold("status").returncode, 10)
        self.assert_on(member, ops)
        self.check_retired(5)
        self.assert_on(member, ops)

    def test_a_broken_hold_file_stops_the_switch_and_the_old_servers_keep_serving(self):
        self.running("api-alt", "api-ops-alt")
        self.release.set_healthy(release.NEW_TAG, release.OLD_TAG)
        self.turn_on()
        HOLD.write_bytes(HOLD.read_bytes()[:-3])
        result = self.deploy(migrates=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("nginx did not accept the split routing change", result.stderr)
        self.assertEqual(self.servers, {"/api/me": ["member-2"], "/api/ops/me": ["ops-2"]})
        self.assertEqual(self.run_hold("status").returncode, 11)
        self.assertEqual(self.run_hold("off").returncode, 0)
        self.assert_off()
        self.assertEqual(self.run_hold("status").returncode, 0)


def setUpModule():
    os.umask(0o022)
    (NGINX / "ssl").mkdir(exist_ok=True)
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", f"/CN={DOMAIN}",
                    "-keyout", str(NGINX / "ssl/test.key"), "-out", str(NGINX / "ssl/test.pem")], check=True, capture_output=True)
    for port in NAMES:
        server = Server(("127.0.0.1", port), Backend)
        server.seen = []
        threading.Thread(target=server.serve_forever, daemon=True).start()
        BACKENDS[port] = server


def load_tests(loader, tests, pattern):
    return unittest.TestSuite([loader.loadTestsFromTestCase(HoldTest), loader.loadTestsFromTestCase(ReleaseTest)])


if __name__ == "__main__":
    unittest.main(verbosity=2)
