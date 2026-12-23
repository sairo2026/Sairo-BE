import datetime
import unittest

import handler

UTC = datetime.timezone.utc
NOW = datetime.datetime(2026, 12, 23, 8, 0, tzinfo=UTC)


def snap(name, days_ago, status="available"):
    return {
        "DBSnapshotIdentifier": name,
        "DBSnapshotArn": "arn:x:" + name,
        "SnapshotCreateTime": NOW - datetime.timedelta(days=days_ago),
        "Status": status,
    }


class FakeRds:
    def __init__(self, snapshots, tags, fail_tags=()):
        self.snapshots = snapshots
        self.tags = tags
        self.fail_tags = set(fail_tags)
        self.deleted = []

    def get_paginator(self, name):
        rds = self

        class Paginator:
            def paginate(self, **kwargs):
                return [{"DBSnapshots": rds.snapshots}]

        return Paginator()

    def list_tags_for_resource(self, ResourceName):
        name = ResourceName.removeprefix("arn:x:")
        if name in self.fail_tags:
            raise RuntimeError("denied")
        return {"TagList": [{"Key": k, "Value": v} for k, v in self.tags.get(name, {}).items()]}

    def delete_db_snapshot(self, DBSnapshotIdentifier):
        self.deleted.append(DBSnapshotIdentifier)


class FakeSns:
    def __init__(self):
        self.messages = []

    def publish(self, **kwargs):
        self.messages.append(kwargs["Message"])


SAIRO = {"Project": "sairo"}


class ClassifyTests(unittest.TestCase):
    def kind(self, snapshot, tags):
        return handler.classify(snapshot, tags, NOW)[0]

    def test_young_snapshot_is_ok(self):
        self.assertEqual(self.kind(snap("sairo-a", 5), SAIRO), "OK")

    def test_thirty_day_old_snapshot_is_expired(self):
        self.assertEqual(self.kind(snap("sairo-a", 31), SAIRO), "EXPIRED")

    def test_future_retention_tag_protects(self):
        tags = {**SAIRO, "keep-reason": "x", "retention-until": "2027-01-31"}
        self.assertEqual(self.kind(snap("sairo-a", 90), tags), "PROTECT_EXCEPTION")

    def test_expired_exception_needs_review_not_delete(self):
        tags = {**SAIRO, "keep-reason": "x", "retention-until": "2026-12-01"}
        self.assertEqual(self.kind(snap("sairo-a", 90), tags), "REVIEW_EXCEPTION_EXPIRED")

    def test_keep_reason_without_date_needs_review(self):
        tags = {**SAIRO, "keep-reason": "x"}
        self.assertEqual(self.kind(snap("sairo-a", 90), tags), "REVIEW_EXCEPTION_EXPIRED")

    def test_bad_date_tag_protects(self):
        tags = {**SAIRO, "retention-until": "soon"}
        self.assertEqual(self.kind(snap("sairo-a", 90), tags), "PROTECT_BAD_RETENTION_TAG")

    def test_tag_read_failure_protects(self):
        self.assertEqual(self.kind(snap("sairo-a", 90), None), "PROTECT_TAG_READ_FAILED")

    def test_foreign_prefix_is_skipped(self):
        self.assertEqual(self.kind(snap("other-a", 90), SAIRO), "SKIP_PREFIX")

    def test_untagged_own_snapshot_follows_default_retention(self):
        self.assertEqual(self.kind(snap("sairo-a", 90), {}), "EXPIRED")
        self.assertEqual(self.kind(snap("sairo-a", 10), {}), "OK")

    def test_not_available_is_skipped(self):
        self.assertEqual(self.kind(snap("sairo-a", 90, "creating"), SAIRO), "SKIP_STATUS")


class RunTests(unittest.TestCase):
    def build(self):
        snapshots = [
            snap("sairo-old1", 40),
            snap("sairo-old2", 35),
            snap("sairo-old3", 33),
            snap("sairo-keep", 90),
            snap("sairo-young", 3),
            snap("sairo-broken", 90),
        ]
        tags = {
            "sairo-old1": SAIRO,
            "sairo-old2": SAIRO,
            "sairo-old3": SAIRO,
            "sairo-keep": {**SAIRO, "keep-reason": "r", "retention-until": "2027-01-31"},
            "sairo-young": SAIRO,
        }
        return FakeRds(snapshots, tags, fail_tags={"sairo-broken"})

    def test_notify_only_never_deletes(self):
        rds, sns = self.build(), FakeSns()
        result = handler.run(rds, sns, "t", NOW, False, 2)
        self.assertEqual(rds.deleted, [])
        self.assertEqual(result["summary"]["EXPIRED"], 3)
        self.assertEqual(len(sns.messages), 1)
        self.assertIn("알림만", sns.messages[0])

    def test_delete_mode_limits_count_and_spares_protected(self):
        rds, sns = self.build(), FakeSns()
        handler.run(rds, sns, "t", NOW, True, 2)
        self.assertEqual(rds.deleted, ["sairo-old1", "sairo-old2"])
        self.assertNotIn("sairo-keep", rds.deleted)
        self.assertNotIn("sairo-broken", rds.deleted)

    def test_no_message_when_nothing_to_report(self):
        rds = FakeRds([snap("sairo-young", 3)], {"sairo-young": SAIRO})
        sns = FakeSns()
        handler.run(rds, sns, "t", NOW, False, 2)
        self.assertEqual(sns.messages, [])


if __name__ == "__main__":
    unittest.main()
