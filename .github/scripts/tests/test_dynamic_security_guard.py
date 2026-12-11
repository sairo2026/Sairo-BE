import importlib.util
import subprocess
import sys
import unittest
from pathlib import Path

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


if __name__ == "__main__":
    unittest.main()
