import contextlib
import importlib.util
import io
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / "dynamic_security.py"
spec = importlib.util.spec_from_file_location("dynamic_security", SCRIPT)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class LoopbackGuardTest(unittest.TestCase):
    def test_loopback_targets_pass(self):
        for url in (
            "http://127.0.0.1:18089",
            "http://localhost:18090/api/terms",
            "http://[::1]:18091",
            "https://127.0.0.1",
        ):
            module.require_loopback(url)

    def test_non_loopback_targets_exit_immediately(self):
        for url in (
            "https://example.com",
            "http://10.0.0.5:8080",
            "http://127.0.0.2:8080",
            "http://localhost.evil.example",
            "http://127.0.0.1@evil.example",
            "http://127.0.0.1:80@evil.example/",
            "http://evil.example/http://127.0.0.1",
            "ftp://127.0.0.1",
            "127.0.0.1:18089",
            "",
        ):
            with self.subTest(url=url):
                with self.assertRaises(SystemExit) as raised:
                    module.require_loopback(url)
                self.assertEqual(raised.exception.code, 2)

    def test_path_cannot_redirect_the_request_to_another_host(self):
        with self.assertRaises(SystemExit) as raised:
            module.call("http://127.0.0.1:18089", "@evil.example/x")
        self.assertEqual(raised.exception.code, 2)

    def test_command_line_exits_with_status_2_before_any_request(self):
        for command in (
            ["spec", "--target", "https://example.com"],
            ["unauth", "--target", "http://10.1.2.3:8080"],
            [
                "scan",
                "--target",
                "http://127.0.0.1:18089",
                "--zap",
                "http://zap.example:8080",
                "--label",
                "x",
            ],
        ):
            with self.subTest(command=command):
                result = subprocess.run(
                    [sys.executable, "-B", str(SCRIPT), *command],
                    capture_output=True,
                    text=True,
                    timeout=30,
                )
                self.assertEqual(result.returncode, 2)
                self.assertIn("loopback", result.stderr)


class TenantControlTest(unittest.TestCase):
    detail = "/api/customers/{customerId}"

    def run_controls(self, second_owner_status=200, foreign_status=404):
        operations = [
            {"path": "/api/customers", "path_parameters": [], "samples": {}, "required_query": []},
            {"path": self.detail, "path_parameters": ["customerId"], "samples": {}, "required_query": []},
        ]

        def call(_base, path, headers):
            office = module.OFFICE_OF[headers["fixture"]]
            own = 11 if office == "A" else 21
            if path == "/api/customers":
                return 200, {}, json.dumps({"customerId": own}).encode()
            if path == f"/api/customers/{own}":
                return (200 if office == "A" else second_owner_status), {}, b"{}"
            return foreign_status, {}, b"{}"

        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            manifest = folder / "operations.json"
            manifest.write_text(json.dumps(operations), encoding="utf-8")
            with (
                patch.object(module, "login", side_effect=lambda _, persona: {"fixture": persona}),
                patch.object(module, "call", side_effect=call),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                status = module.command_tenants(SimpleNamespace(
                    target="http://127.0.0.1:18089", operations=manifest, out=folder,
                ))
            return status, json.loads((folder / "tenant-probe.json").read_text(encoding="utf-8"))

    def test_both_offices_must_have_positive_controls(self):
        status, result = self.run_controls()
        self.assertEqual(0, status)
        self.assertEqual([self.detail], result["verified"])
        status, result = self.run_controls(second_owner_status=404)
        self.assertEqual(0, status)
        self.assertEqual([self.detail], result["unverified"])
        self.assertEqual([], result["verified"])

    def test_rate_limit_is_not_an_isolation_result(self):
        status, result = self.run_controls(foreign_status=429)
        self.assertEqual(0, status)
        self.assertEqual([self.detail], result["unverified"])

    def test_transport_and_server_errors_fail_the_run(self):
        for foreign_status in (0, 503):
            with self.subTest(foreign_status=foreign_status):
                status, result = self.run_controls(foreign_status=foreign_status)
                self.assertEqual(1, status)
                self.assertTrue(result["serverErrors"])
                self.assertEqual([], result["verified"])


if __name__ == "__main__":
    unittest.main()
