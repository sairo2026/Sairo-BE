import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("first", SCRIPTS / "contract_first.py")
first = importlib.util.module_from_spec(spec)
spec.loader.exec_module(first)

LOG = """1970-01-01 00:00:01.000 UTC [1] LOG:  duration: 500.0 ms  plan:
\tQuery Text: SELECT count(*) FROM (
\t  SELECT c.office_id FROM contract c
\t  WHERE c.office_id BETWEEN $1 AND $2 AND c.duplicate_excluded_at IS NULL
\t) listed
\tBuffers: shared hit=5 read=100
\tI/O Timings: shared read=430.5
\t-> Index Only Scan using ix_contract_office_created_active on contract c  (actual time=0.8..500.0 rows=200000 loops=1)
"""


class ContractFirstTest(unittest.TestCase):
    def test_only_logged_matching_request_is_credited(self):
        self.assertEqual(
            first.logged_count(LOG.splitlines(True), 490, 1050),
            (500, first.INDEX["s"], 5, 100, 430.5),
        )
        self.assertEqual(first.logged_count(LOG.splitlines(True), 510, 1050), (None,) * 5)
        self.assertEqual(first.logged_count(LOG.splitlines(True), 490, 950), (None,) * 5)
        small = LOG.replace("200000", "2000")
        self.assertEqual(first.logged_count(small.splitlines(True), 490, 1050), (None,) * 5)
        with self.assertRaises(ValueError):
            first.logged_count((LOG + LOG).splitlines(True), 490, 1050)

    def test_replay_never_supplies_missing_first_request(self):
        replay = LOG.replace(" read=100", "").replace(first.INDEX["s"], first.INDEX["t"])
        self.assertEqual(first.actual_scan(replay), (first.INDEX["t"], 5, 0))
        self.assertEqual(first.logged_count([], 490, 1050), (None,) * 5)
        with self.assertRaises(ValueError):
            first.actual_scan(replay.replace("200000", "199999"))

    def trial(self, migrated=False, **changes):
        shell = (SCRIPTS / "overlap_trials.sh").read_text(encoding="utf-8")
        settings = shell[shell.index("contract_only="):shell.index('if [[ -z "$' + '{BASE_SHA:-}"')]
        clones = shell[shell.index('for i in "$' + '{!ORDER[@]}"'):shell.index("cap_root=")]
        script = """
set -eu
git() { echo HEAD; }
psql() { echo "$*"; }
HEAD_DIR=.
IFS=, read -ra ORDER <<< "$TRIAL_ORDER"
""" + settings + clones
        env = dict(os.environ, PERF_CONTRACT_ONLY="true", DIAGNOSTICS="true",
                   PERF_26_OFFICES="true", CPU_CAP_PERCENT="200", TRIAL_ORDER="s,t",
                   DB_LATENCY_US="1000", PRODUCTION_DB_SETTINGS="rds-20261230",
                   ENFORCE_OVERLAP_SLO="false", BASE_SHA="")
        env.update(changes)
        with tempfile.TemporaryDirectory() as work:
            if migrated:
                sql = Path(work) / "src/main/resources/db/migration/V148__index_active_contract_count.sql"
                sql.parent.mkdir(parents=True)
                sql.touch()
            return subprocess.run(
                [shutil.which("bash"), "-c", script], env=env, cwd=work, stdin=subprocess.DEVNULL,
                capture_output=True, text=True, timeout=10,
            )

    def test_migrated_runtime_does_not_receive_diagnostic_indexes(self):
        for order in ("s,t", "t,s"):
            result = self.trial(migrated=True, PERF_CONTRACT_ONLY="false", TRIAL_ORDER=order)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.count(" TEMPLATE sairo"), 2)
            self.assertNotIn("perf_read_template", result.stdout)
        self.assertNotEqual(self.trial(migrated=True).returncode, 0)
        self.assertNotEqual(self.trial(migrated=True, PERF_CONTRACT_ONLY="false",
                                       CPU_CAP_PERCENT="100").returncode, 0)

    def test_index_follows_candidate_in_both_orders(self):
        for order in ("s,t", "t,s"):
            result = self.trial(TRIAL_ORDER=order)
            self.assertEqual(result.returncode, 0, result.stderr)
            for index, variant in enumerate(order.split(","), 1):
                template = "sairo" if variant == "s" else "perf_read_template"
                self.assertIn(f"sairo_trial_{index} TEMPLATE {template}", result.stdout)

    def test_contract_fixture_is_never_a_release_or_different_source(self):
        for option in ({"BASE_SHA": "other"}, {"DIAGNOSTICS": "false"},
                       {"TRIAL_ORDER": "s,t,t"}, {"ENFORCE_OVERLAP_SLO": "true"},
                       {"CPU_CAP_PERCENT": "0"}):
            with self.subTest(option=option):
                self.assertNotEqual(self.trial(**option).returncode, 0)
        result = self.trial(TRIAL_ORDER="t,s", DIAGNOSTICS="false",
                            ENFORCE_OVERLAP_SLO="true", PERF_CONTRACT_ONLY="false")
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stdout.count(" TEMPLATE sairo"), 2)
        self.assertNotIn("perf_read_template", result.stdout)
