#!/usr/bin/env python3
import datetime as dt
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import change_window
import verified_tree

KST = change_window.KST


def at(*parts):
    return dt.datetime(*parts, tzinfo=KST)


class ChangeWindowTests(unittest.TestCase):
    def test_boundaries(self):
        cases = [
            (at(2026, 12, 29, 23, 59, 59), 1, False),
            (at(2026, 12, 30, 0, 0, 0), 2400, True),
            (at(2026, 12, 30, 6, 20, 0), 2400, True),
            (at(2026, 12, 30, 6, 20, 1), 2400, False),
            (at(2026, 12, 30, 6, 59, 59), 2400, False),
            (at(2026, 12, 30, 7, 0, 0), 0, False),
            (at(2026, 12, 31, 23, 59, 59), 1, False),
            (at(2027, 1, 1, 0, 0, 0), 2400, True),
            (dt.datetime(2026, 12, 31, 15, 0, 0, tzinfo=dt.timezone.utc), 2400, True),
            (dt.datetime(2026, 12, 31, 22, 0, 0, tzinfo=dt.timezone.utc), 0, False),
        ]
        for now, need, allowed in cases:
            with self.subTest(now=now, need=need):
                self.assertEqual(change_window.refusal(now, need) is None, allowed)

    def test_naive_time_and_clock_skew_are_rejected(self):
        with self.assertRaises(ValueError):
            change_window.refusal(dt.datetime(2026, 12, 30, 1), 0)
        now = at(2026, 12, 30, 1)
        self.assertEqual(change_window.trusted_now(now, now + dt.timedelta(seconds=60)), now + dt.timedelta(seconds=60))
        with self.assertRaises(ValueError):
            change_window.trusted_now(now, now + dt.timedelta(seconds=61))

    def test_missing_clock_refuses(self):
        original = change_window.remote_time
        self.addCleanup(setattr, change_window, "remote_time", original)

        def unavailable():
            raise OSError("offline")

        change_window.remote_time = unavailable
        self.assertEqual(change_window.main(["--need-minutes", "1", "--step", "test"]), 1)


class VerifiedTreeTests(unittest.TestCase):
    def answers(self, parents="m b h", merge_tree="t", head_tree="t", merge_base="b"):
        return lambda *args: {
            ("rev-list", "--parents", "-n", "1", "HEAD"): parents,
            ("rev-parse", "HEAD^{tree}"): merge_tree,
            ("rev-parse", "h^{tree}"): head_tree,
            ("merge-base", "b", "h"): merge_base,
        }[args]

    def test_only_an_identical_up_to_date_merge_is_reused(self):
        self.assertEqual(verified_tree.merged_head(self.answers()), "h")
        self.assertIsNone(verified_tree.merged_head(self.answers(parents="m b")))
        self.assertIsNone(verified_tree.merged_head(self.answers(head_tree="other")))
        self.assertIsNone(verified_tree.merged_head(self.answers(merge_base="old")))

    def test_only_a_successful_pull_request_ci_of_that_head_counts(self):
        good = {
            "head_sha": "h", "event": "pull_request", "status": "completed",
            "conclusion": "success", "path": ".github/workflows/ci.yml",
        }
        self.assertTrue(verified_tree.ci_passed({"workflow_runs": [good]}, "h"))
        for change in (
            {"head_sha": "x"}, {"event": "workflow_dispatch"}, {"status": "in_progress"},
            {"conclusion": "failure"}, {"path": ".github/workflows/other.yml"},
        ):
            with self.subTest(change=change):
                self.assertFalse(verified_tree.ci_passed({"workflow_runs": [{**good, **change}]}, "h"))
        self.assertFalse(verified_tree.ci_passed({}, "h"))


if __name__ == "__main__":
    unittest.main()
