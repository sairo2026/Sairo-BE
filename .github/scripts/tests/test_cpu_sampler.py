import os
import sys
import unittest
from pathlib import Path
from unittest.mock import mock_open, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from cpu_sampler import interval_ticks, snapshot, stat_ticks, uptime_ticks


class CpuSamplerTest(unittest.TestCase):
    @unittest.skipUnless(sys.platform.startswith("linux"), "Requires Linux procfs")
    def test_own_process_has_stable_identity(self):
        _, _, started = stat_ticks("/proc/self/stat")
        identity = (str(os.getpid()), started)
        self.assertIn(identity, snapshot())
        self.assertLessEqual(started, uptime_ticks() + 1)

    def test_uptime_boundary_does_not_round_down_a_tick(self):
        with patch("builtins.open", mock_open(read_data="1.15 0.00")), patch(
            "cpu_sampler.os.sysconf", create=True, return_value=100
        ):
            self.assertEqual(uptime_ticks(), 115)

    def test_stat_fields_with_parentheses_in_comm(self):
        fields = " ".join(str(i) for i in range(4, 24))
        with patch("builtins.open", mock_open(read_data=f"99 (worker) name) S {fields}")):
            self.assertEqual(stat_ticks("stat"), ("worker) name", 29, 22))

    def test_rename_counts_only_increment_in_latest_group(self):
        old = {("34/56", 100): ("java:worker", 501)}
        new = {("34/56", 100): ("java:request", 504)}
        self.assertEqual(interval_ticks(old, new, 120), {"java:request": 3})

    def test_reused_pid_and_new_task_in_same_group(self):
        old = {("3", 2): ("pg-backend", 700)}
        new = {("3", 121): ("pg-backend", 4), ("4", 122): ("pg-backend", 6)}
        self.assertEqual(interval_ticks(old, new, 120), {"pg-backend": 10})

    def test_missing_baseline_does_not_charge_existing_task_lifetime(self):
        current = {("2", 9): ("other:worker", 800), ("4", 120): ("pg-backend", 1)}
        self.assertEqual(interval_ticks({}, current, 120), {})

    def test_group_delta_ignores_departed_and_decreasing_counters(self):
        old = {("1", 12): ("pg-other", 1), ("2", 14): ("pg-other", 3)}
        new = {("2", 14): ("pg-other", 2), ("3", 130): ("pg-other", 1)}
        self.assertEqual(interval_ticks(old, new, 120), {"pg-other": 1})


if __name__ == "__main__":
    unittest.main()
