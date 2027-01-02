#!/usr/bin/env python3
import datetime as dt
import re
import sys
import tempfile
import unittest
from unittest import mock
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
            (at(2026, 12, 30, 7, 20, 0), 2400, True),
            (at(2026, 12, 30, 7, 20, 1), 2400, False),
            (at(2026, 12, 30, 7, 59, 59), 2400, False),
            (at(2026, 12, 30, 7, 59, 59), 1, True),
            (at(2026, 12, 30, 8, 0, 0), 0, False),
            (at(2026, 12, 31, 23, 59, 59), 1, False),
            (at(2027, 1, 1, 0, 0, 0), 2400, True),
            (dt.datetime(2026, 12, 31, 15, 0, 0, tzinfo=dt.timezone.utc), 2400, True),
            (dt.datetime(2026, 12, 31, 22, 0, 0, tzinfo=dt.timezone.utc), 0, True),
            (dt.datetime(2026, 12, 31, 23, 0, 0, tzinfo=dt.timezone.utc), 0, False),
        ]
        for now, need, allowed in cases:
            with self.subTest(now=now, need=need):
                self.assertEqual(change_window.refusal(now, need) is None, allowed)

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


class ReleaseWindowTests(unittest.TestCase):
    def setUp(self):
        self.sha = "1" * 40
        self.base = "2" * 40
        self.repo = "sairo2026/Sairo-BE"
        self.env = dict(GITHUB_SHA=self.sha, GITHUB_REPOSITORY=self.repo, GITHUB_RUN_ID="123",
                        GITHUB_RUN_ATTEMPT="1", GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main")
        self.event = dict(ref="refs/heads/main", after=self.sha, before=self.base,
                          created=False, forced=False, deleted=False)
        self.created = at(2027, 1, 1, 0)
        self.run = dict(id=123, run_attempt=1, status="in_progress", event="push",
                        head_branch="main", head_sha=self.sha,
                        path=".github/workflows/deploy.yml",
                        triggering_actor=dict(type="User"),
                        head_repository=dict(full_name=self.repo), created_at="2026-12-31T15:00:00Z")
        self.commit = dict(sha=self.sha, parents=[dict(sha=self.base), dict(sha="3" * 40)])

    def check(self, *, event=None, env=None, commit=None, run=None, listed=(123,), checkout=None, replies=None):
        replies = {key: list(value) for key, value in (replies or {}).items()}
        self.asked = []

        def api(url):
            self.asked.append(url)
            kind = ("main" if url == "commits/main" else "run" if url == "actions/runs/123" else "list")
            if kind == "list":
                self.assertEqual(
                    url, f"actions/workflows/deploy.yml/runs?head_sha={self.sha}&event=push&per_page=5")
            if replies.get(kind):
                reply = replies[kind].pop(0)
                if isinstance(reply, Exception):
                    raise reply
            else:
                reply = {}
            if kind == "main":
                return {**self.commit, **(commit or {}), **reply}
            if kind == "run":
                return {**self.run, **(run or {}), **reply}
            return {**dict(total_count=len(listed), workflow_runs=[dict(id=value) for value in listed]), **reply}

        self.pauses = []
        return change_window.check_run({**self.env, **(env or {})}, {**self.event, **(event or {})},
                                       api, checkout or self.sha, self.pauses.append)

    def test_only_current_merge_is_eligible(self):
        self.assertEqual(self.check(), self.created)
        self.assertEqual(self.pauses, [])
        for kwargs in (
            dict(env=dict(GITHUB_RUN_ATTEMPT="4"), run=dict(run_attempt=4)), dict(run=dict(run_attempt=2)),
            dict(env=dict(GITHUB_RUN_ATTEMPT="2")), dict(env=dict(GITHUB_RUN_ATTEMPT="0")),
            dict(env=dict(GITHUB_EVENT_NAME="workflow_dispatch")), dict(event=dict(forced=True)),
            dict(event=dict(created=True)), dict(run=dict(head_branch="dev")),
            dict(run=dict(head_repository=dict(full_name="example/fork"))),
            dict(run=dict(path=".github/workflows/other.yml")), dict(run=dict(head_sha=self.base)),
            dict(run=dict(status="completed")), dict(run=dict(id=999)), dict(listed=(123, 124)),
            dict(listed=(124,)), dict(checkout=self.base), dict(commit=dict(sha=self.base)),
            dict(commit=dict(sha="4" * 40)),
            dict(commit=dict(parents=[])), dict(event=dict(before="f" * 40)),
        ):
            with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                self.check(**kwargs)

    def test_rerun_of_the_same_merge_keeps_the_original_start(self):
        for attempt in (2, 3):
            self.assertEqual(
                self.check(env=dict(GITHUB_RUN_ATTEMPT=str(attempt)), run=dict(run_attempt=attempt)), self.created)

    def test_a_run_with_a_waiting_job_is_still_the_current_run(self):
        self.assertEqual(self.check(run=dict(status="queued")), self.created)
        self.assertEqual(self.pauses, [])
        for status in ("completed", "waiting", "requested", None):
            with self.subTest(status=status), self.assertRaises(ValueError):
                self.check(run=dict(status=status))

    def test_only_a_person_can_start_a_rerun(self):
        for attempt in (2, 3):
            for actor in (dict(type="Bot"), dict(type="Organization")):
                with self.subTest(attempt=attempt, actor=actor), self.assertRaises(ValueError):
                    self.check(env=dict(GITHUB_RUN_ATTEMPT=str(attempt)),
                               run=dict(run_attempt=attempt, triggering_actor=actor))
        root = Path(__file__).resolve().parents[3]
        automation = [*(root / ".github").rglob("*.yml"), *(root / "deploy").rglob("*.sh"),
                      *(path for path in (root / "deploy").rglob("*.py") if path != Path(__file__).resolve())]
        self.assertTrue(any(path.name == "deploy.yml" for path in automation))
        for path in automation:
            with self.subTest(path=path.name):
                text = path.read_text(encoding="utf8")
                self.assertNotRegex(text, r"run\s+rerun|/rerun|rerun-failed-jobs|actions:\s*write|write-all")
        workflow = (root / ".github/workflows/deploy.yml").read_text(encoding="utf8")
        triggers = workflow[workflow.index("\non:"):workflow.index("\npermissions:")]
        self.assertEqual(triggers.split(), ["on:", "push:", "branches:", "-", "main"])

    def test_late_answers_from_github_do_not_refuse_a_normal_merge(self):
        self.assertEqual(self.check(listed=()), self.created)
        self.assertEqual(self.check(replies=dict(
            run=[OSError("503"), dict(status="completed"), {}],
            main=[dict(sha=self.base, parents=[]), OSError("timeout"), {}])), self.created)
        self.assertEqual(self.pauses, [5, 5, 5, 5])
        self.assertEqual(self.asked.count("actions/runs/123"), 3)
        self.assertEqual(self.asked.count("commits/main"), 3)
        with self.assertRaises(OSError):
            self.check(replies=dict(run=[OSError("503")] * 6))
        self.assertEqual(len(self.pauses), 5)
        with self.assertRaises(ValueError):
            self.check(replies=dict(main=[dict(sha=self.base)] * 6))

    def test_rehearsal_never_runs_on_main_and_never_replaces_the_release_check(self):
        for name, ref, event in (("main", "refs/heads/main", "push"), ("manual", "refs/heads/x", "workflow_dispatch")):
            with self.subTest(name=name), mock.patch.dict(
                change_window.os.environ, dict(GITHUB_REF=ref, GITHUB_EVENT_NAME=event)
            ), mock.patch.object(change_window, "fetch") as fetch:
                self.assertEqual(change_window.main(["--need-minutes", "1", "--step", "test", "--rehearse"]), 1)
                fetch.assert_not_called()
        root = Path(__file__).resolve().parents[3]
        deploy = (root / ".github/workflows/deploy.yml").read_text(encoding="utf8")
        rehearsal = (root / ".github/workflows/release-rehearsal.yml").read_text(encoding="utf8")
        self.assertNotIn("--rehearse", deploy)
        self.assertNotIn("--release", rehearsal)
        for forbidden in ("id-token", "aws-actions", "amazonaws", "secrets."):
            self.assertNotIn(forbidden, rehearsal)
        steps = re.findall(r'--release (--need-minutes \d+) --step "([^"]+)"', deploy)
        self.assertEqual(len(steps), 6)
        for minutes, step in steps:
            with self.subTest(step=step):
                self.assertTrue(f'--rehearse {minutes} --step "{step}"' in rehearsal
                                or f'"{minutes.split()[1]}:{step}"' in rehearsal)
        for command in (
            "verify-runtime-sources.sh", "package-digest.sh candidate", "package-digest.sh fallback",
            'rebuild-package.sh "$GITHUB_SHA" "$EXPECTED"', 'rebuild-package.sh "$ROLLBACK_SHA" "$FALLBACK"',
            "compare-image.sh",
        ):
            self.assertIn(command, deploy)
            self.assertIn(command, rehearsal)

    def test_a_release_stays_within_the_window_of_its_own_day(self):
        require = change_window.require_release_window
        for day in (1, 2, 3, 4, 10):
            start = at(2027, 1, day, 0)
            require(start, (start, start), 150 * 60)
            require(start, (start, at(2027, 1, day, 5, 30)), 150 * 60)
        for start, now in (
            (self.created, at(2027, 1, 2, 1)), (self.created, at(2027, 1, 1, 5, 30, 1)),
            (self.created, at(2027, 1, 1, 7, 59, 59)),
            (at(2027, 1, 4, 0), at(2027, 1, 4, 8)), (at(2027, 1, 4, 8), at(2027, 1, 4, 8)),
            (at(2026, 12, 31, 23, 59, 59), self.created),
        ):
            with self.subTest(start=start, now=now), self.assertRaises(ValueError):
                require(start, (start, now), 150 * 60)
        with self.assertRaises(ValueError):
            require(self.created, (self.created, self.created), 0)

    def test_only_the_fresh_publish_runner_can_obtain_a_role(self):
        root = Path(__file__).resolve().parents[3]
        workflow = (root / ".github/workflows/deploy.yml").read_text(encoding="utf8")
        package, publish = workflow.split("\n  publish:\n")
        self.assertNotIn("id-token:", package)
        self.assertNotIn("aws-actions/", package)
        self.assertIn("needs: package", publish)
        self.assertEqual(publish.count("id-token: write"), 1)
        self.assertNotIn("run-ci-gradle.sh", publish)
        self.assertNotIn("upload-artifact", workflow)
        self.assertIn("package-digest.sh candidate", package)
        self.assertIn("package-digest.sh fallback", package)
        self.assertEqual(publish.count("rebuild-package.sh"), 2)
        self.assertLess(publish.rindex("rebuild-package.sh"), publish.index("configure-aws-credentials"))
        self.assertLess(publish.index("before isolated reconstruction"), publish.index("rebuild-package.sh"))
        self.assertNotIn("docker build ", publish)

    def test_staged_rollout_is_mandatory_for_this_release(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            marker = root / "deploy/db-runtime/staged-rollout"
            marker.parent.mkdir(parents=True)
            with self.assertRaises(ValueError):
                change_window.require_split_apply(root)
            for value in ("", "auto\n", "manual-split-apply\n\n", "manual-split-apply\nother"):
                marker.write_text(value, encoding="ascii")
                with self.assertRaises(ValueError):
                    change_window.require_split_apply(root)
            marker.write_text("manual-split-apply\n", encoding="ascii")
            change_window.require_split_apply(root)

    def test_publication_has_a_final_check_and_runner_cannot_replace_servers(self):
        root = Path(__file__).resolve().parents[3]
        workflow = (root / ".github/workflows/deploy.yml").read_text(encoding="utf8").splitlines()
        writes = [i for i, line in enumerate(workflow)
                  if line.strip().startswith(("docker push ", 'command_id="$('))]
        self.assertEqual(len(writes), 2)
        self.assertTrue(all(workflow[i].strip().startswith("docker push ") for i in writes))
        flow = "\n".join(workflow)
        for name in ("aws ssm", "send-command", "StandardOutputContent", "StandardErrorContent",
                     "EC2_INSTANCE_ID", "SSM_DOCUMENT", "staged=false"):
            self.assertNotIn(name, flow)
        self.assertIn("manual split-apply", flow)
        with mock.patch.object(
            change_window, "require_split_apply", side_effect=ValueError("split required")
        ) as check:
            with self.assertRaisesRegex(ValueError, "split required"):
                change_window.release_time(100)
            check.assert_called_once()
        for index in writes:
            self.assertIn("change_window.py --release --need-minutes", workflow[index - 2])
            self.assertEqual(workflow[index - 1].strip(), "unset GH_TOKEN")
        daily = "$((28800 - (clock + 32400) % 86400))"
        doc = (root / "deploy/ssm-document.yml").read_text(encoding="utf8")
        self.assertEqual(doc.count(daily), 2)
        self.assertLess(doc.index("flock -n 9"), doc.rindex(daily))
        self.assertLess(doc.rindex(daily), doc.index("mv -f"))
        script = (root / "deploy/deploy.sh").read_text(encoding="utf8")
        self.assertEqual(script.count("$((28800 - (now + 32400) % 86400))"), 2)
        for text in (doc, script):
            self.assertNotIn("25200", text)
            self.assertNotIn("1798927200", text)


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
