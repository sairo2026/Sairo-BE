#!/usr/bin/env python3
import base64
import contextlib
import gzip
import io
import json
import re
import sys
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "deploy" / "scripts"))
import send_connection_limits as sender

ARGUMENTS = ["--commit", "a" * 40, "--account", "111122223333", "--instance-name", "example-db",
             "--db-resource-id", "db-EXAMPLE", "--database", "exampledb", "--server", "i-0example"]
LOCK = ["--cluster", "42", "--gate", "gate.py", "--run-id", "7", "--release-sha", "b" * 40]
DATABASE = {"DbiResourceId": "db-EXAMPLE", "DBInstanceStatus": "available", "DBName": "exampledb",
            "Endpoint": {"Address": "db.example.internal", "Port": 5432},
            "MasterUserSecret": {"SecretArn": "arn:aws:secretsmanager:example"}}


class SenderTests(unittest.TestCase):
    def setUp(self):
        self.calls = []
        self.account = "111122223333"
        self.database = dict(DATABASE)
        self.invocation = {"Status": "Success", "StandardOutputContent": "result=original\n", "StandardErrorContent": ""}

    def aws(self, *command):
        self.calls.append(command)
        if command[0] == "sts":
            return {"Account": self.account}
        if command[0] == "rds":
            return {"DBInstances": [self.database]}
        if command[1] == "send-command":
            return {"Command": {"CommandId": "c-1"}}
        return self.invocation

    def run_main(self, mode, extra=(), lock=0, window=None):
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.object(sender, "aws", self.aws), \
                mock.patch.object(sender.target_database, "__defaults__", (self.aws,)), \
                mock.patch.object(sender.wait_for, "__defaults__", (self.aws, lambda seconds: None)), \
                mock.patch.object(sender, "reviewed_files", lambda commit: {"connection-limits.sh": b"exit 0\n"}), \
                mock.patch.object(sender, "require_window", mock.Mock(side_effect=window)) as clock, \
                mock.patch.object(sender.subprocess, "run",
                                  return_value=mock.Mock(returncode=lock)) as gate, \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = sender.main([mode, *ARGUMENTS, *extra])
        return code, out.getvalue() + err.getvalue(), clock, gate

    def sent(self):
        return [call for call in self.calls if call[1] == "send-command"]

    def test_check_needs_no_lock_and_never_names_the_admin_secret(self):
        code, output, clock, gate = self.run_main("check")
        self.assertEqual(code, 0)
        self.assertIn("result=original", output)
        clock.assert_not_called()
        gate.assert_not_called()
        self.assertNotIn("arn:aws:secretsmanager", json.dumps(self.sent()))

    def test_change_checks_the_lock_and_the_window_before_sending(self):
        code, _, clock, gate = self.run_main("apply", LOCK)
        self.assertEqual(code, 0)
        clock.assert_called_once()
        command = gate.call_args.args[0]
        self.assertEqual(command[1:3], ["gate.py", "verify"])
        self.assertIn("b" * 40, command)
        line = json.loads(self.sent()[0][-1])["commands"][-1]
        self.assertIn("apply --account 111122223333 --host db.example.internal --database exampledb --cluster 42", line)
        self.assertRegex(line, r"--not-after [0-9]{10}$")

    def test_nothing_is_sent_when_a_condition_differs(self):
        cases = [
            ("account", {}, LOCK, 0, None),
            ("resource", {"DbiResourceId": "db-OTHER"}, LOCK, 0, None),
            ("name", {"DBName": "otherdb"}, LOCK, 0, None),
            ("state", {"DBInstanceStatus": "modifying"}, LOCK, 0, None),
            ("lock", {}, LOCK, 1, None),
            ("window", {}, LOCK, 0, sender.Refused("outside the window")),
            ("clock", {}, LOCK, 0, ValueError("clocks disagree")),
            ("no lock arguments", {}, ["--cluster", "42"], 0, None),
            ("no cluster", {}, LOCK[2:], 0, None),
        ]
        for mode in ("apply", "rollback"):
            for name, change, extra, lock, window in cases:
                with self.subTest(mode=mode, case=name):
                    self.setUp()
                    self.database.update(change)
                    if name == "account":
                        self.account = "999999999999"
                    code, output, _, _ = self.run_main(mode, extra, lock, window)
                    self.assertEqual(code, 1)
                    self.assertIn("refused", output)
                    self.assertEqual(self.sent(), [])

    def test_failure_and_missing_answer_are_not_success(self):
        self.invocation = {"Status": "Failed", "StandardOutputContent": "", "StandardErrorContent": "[limits] refused\n"}
        self.assertEqual(self.run_main("apply", LOCK)[0], 1)
        self.invocation = {"Status": "InProgress"}
        code, output, _, _ = self.run_main("apply", LOCK)
        self.assertEqual(code, 3)
        self.assertIn("result unknown", output)

    def test_files_arrive_unchanged(self):
        files = {name: (ROOT / path).read_bytes() for name, path in sender.FILES.items()}
        lines = sender.commands(files, ["check"])
        for name, body in files.items():
            packed = next(re.search(r"printf '%s' '([^']+)'", line).group(1) for line in lines if line.endswith(f'/{name}"'))
            self.assertEqual(gzip.decompress(base64.b64decode(packed)), body)
        self.assertLess(len(json.dumps(lines)), 60_000)

    def test_defaults_for_new_roles_match_the_raised_limits(self):
        roles = (ROOT / "deploy/db-runtime/create-runtime-roles.sql").read_text(encoding="utf-8")
        limits = (ROOT / "deploy/db-runtime/connection-limits.sql").read_text(encoding="utf-8")
        created = [int(re.search(rf"ALTER ROLE {role} .*CONNECTION LIMIT (\d+)", roles).group(1))
                   for role in ("sairo_member_runtime", "sairo_operator_runtime")]
        raised = [int(value) for value in re.search(r"new_limits .*ARRAY\[(\d+), (\d+)\]", limits).groups()]
        self.assertEqual(created, raised)


if __name__ == "__main__":
    unittest.main()
