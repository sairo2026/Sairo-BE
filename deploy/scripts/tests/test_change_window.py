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

    def test_retry_after_the_final_date_and_dates_that_disagree(self):
        self.assertIsNone(change_window.refusal(at(2027, 1, 3, 4, 45), 135 * 60))
        for instant, duration in [
            (at(2027, 1, 3, 4, 45, 1), 135 * 60),
            (at(2027, 1, 3, 7), 1),
            (at(2027, 1, 4, 0), 1),
            (at(2026, 12, 31, 0), 0),
            (at(2026, 12, 31, 0), -1),
        ]:
            self.assertIsNotNone(change_window.refusal(instant, duration))
        with self.assertRaises(ValueError):
            change_window.trusted_clocks(at(2026, 12, 31, 23, 59, 59), at(2027, 1, 1, 0))

    def test_naive_time_and_clock_skew_are_rejected(self):
        with self.assertRaises(ValueError):
            change_window.refusal(dt.datetime(2026, 12, 30, 1), 0)
        now = at(2026, 12, 30, 1)
        later = now + dt.timedelta(seconds=60)
        self.assertEqual(change_window.trusted_clocks(now, later), (now, later))
        with self.assertRaises(ValueError):
            change_window.trusted_clocks(now, now + dt.timedelta(seconds=61))

    def test_both_clocks_must_be_inside_the_window(self):
        original = change_window.trusted_clocks
        self.addCleanup(setattr, change_window, "trusted_clocks", original)
        self.addCleanup(setattr, change_window, "remote_time", change_window.remote_time)
        change_window.remote_time = lambda: None
        before, inside = at(2026, 12, 29, 23, 59, 40), at(2026, 12, 30, 0, 0, 10)
        for clocks, code in (((before, inside), 1), ((inside, before), 1), ((inside, inside), 0)):
            with self.subTest(clocks=clocks):
                change_window.trusted_clocks = lambda *_, pair=clocks: pair
                self.assertEqual(change_window.main(["--need-minutes", "1", "--step", "test"]), code)

    def test_missing_clock_refuses(self):
        original = change_window.remote_time
        self.addCleanup(setattr, change_window, "remote_time", original)

        def unavailable():
            raise OSError("offline")

        change_window.remote_time = unavailable
        self.assertEqual(change_window.main(["--need-minutes", "1", "--step", "test"]), 1)


class VerifiedTreeTests(unittest.TestCase):
    def answer(self, artifact=None, run=None):
        source = {"id": 7, "head_sha": "h", "repository_id": 1, "head_repository_id": 1}
        item = {"name": "tested-tree-t", "expired": False, "workflow_run": source}
        good = {
            "head_sha": "h", "event": "pull_request", "status": "completed",
            "conclusion": "success", "path": ".github/workflows/ci.yml",
        }
        artifact, run = artifact or {}, run or {}
        item.update({k: v for k, v in artifact.items() if k in item})
        item["workflow_run"] = {**source, **{k: v for k, v in artifact.items() if k in source}}

        def fetch(path):
            return {"artifacts": [item]} if path.startswith("actions/artifacts") else {**good, **run}

        return verified_tree.tree_was_tested("t", "h", fetch)

    def test_the_exact_tree_tested_by_a_successful_pull_request_ci_is_reused(self):
        self.assertTrue(self.answer())

    def test_any_doubt_runs_the_tests_again(self):
        for artifact in (
            {"name": "tested-tree-x"}, {"expired": True}, {"head_sha": "x"}, {"head_repository_id": 2},
        ):
            with self.subTest(artifact=artifact):
                self.assertFalse(self.answer(artifact=artifact))
        for run in (
            {"head_sha": "x"}, {"event": "workflow_dispatch"}, {"status": "in_progress"},
            {"conclusion": "failure"}, {"path": ".github/workflows/other.yml"},
        ):
            with self.subTest(run=run):
                self.assertFalse(self.answer(run=run))
        self.assertFalse(verified_tree.tree_was_tested("t", None, lambda path: {}))
        self.assertFalse(verified_tree.tree_was_tested("t", "h", lambda path: {}))

    def test_only_a_merge_commit_has_a_merged_head(self):
        self.assertEqual(verified_tree.merged_head(lambda *_: "m b h"), "h")
        self.assertIsNone(verified_tree.merged_head(lambda *_: "m b"))


if __name__ == "__main__":
    unittest.main()
