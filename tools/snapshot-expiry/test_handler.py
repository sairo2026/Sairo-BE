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

    def describe_db_snapshots(self, DBSnapshotIdentifier, SnapshotType):
        assert SnapshotType == "manual"
        return {"DBSnapshots": [
            item for item in self.snapshots if item["DBSnapshotIdentifier"] == DBSnapshotIdentifier
        ]}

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

    def test_project_tag_is_required(self):
        for tags in ({}, {"Project": "other"}, {"project": "sairo"}):
            self.assertEqual(self.kind(snap("sairo-a", 90), tags), "PROTECT_PROJECT")

    def test_elapsed_date_cannot_shorten_retention(self):
        tags = {**SAIRO, "retention-until": "2026-12-22"}
        self.assertEqual(self.kind(snap("sairo-a", 5), tags), "OK")
        self.assertEqual(self.kind(snap("sairo-a", 29), tags), "EXPIRING_SOON")
        self.assertEqual(self.kind(snap("sairo-a", 30), tags), "EXPIRED")

    def test_not_available_is_skipped(self):
        self.assertEqual(self.kind(snap("sairo-a", 90, "creating"), SAIRO), "SKIP_STATUS")


def guarded_run(rds, sns, limit, daily=2, reserve=lambda now: True, clock=lambda: NOW):
    return handler.run(rds, sns, "t", NOW, True, limit,
                       daily_limit=daily, reserve=reserve, clock=clock)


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
        guarded_run(rds, sns, 2)
        self.assertEqual(rds.deleted, ["sairo-old1", "sairo-old2"])
        self.assertNotIn("sairo-keep", rds.deleted)
        self.assertNotIn("sairo-broken", rds.deleted)

    def test_notification_precedes_recheck_and_result(self):
        rds, sns = self.build(), FakeSns()
        guarded_run(rds, sns, 1)
        self.assertEqual(len(sns.messages), 2)
        self.assertIn("삭제 전 재검증", sns.messages[0])
        self.assertIn("삭제 요청 접수", sns.messages[1])

    def test_no_delete_when_pre_notification_fails(self):
        rds, sns = self.build(), FakeSns()
        def fail(**kwargs):
            raise RuntimeError("unavailable")
        sns.publish = fail
        with self.assertRaises(RuntimeError):
            guarded_run(rds, sns, 1)
        self.assertEqual(rds.deleted, [])

    def test_changed_snapshot_or_hold_protects_after_notification(self):
        for change in ("hold", "permission", "identifier_reuse", "project", "status"):
            with self.subTest(change=change):
                rds, sns = self.build(), FakeSns()
                def notify(**kwargs):
                    name = "sairo-old1"
                    if change == "hold":
                        rds.tags[name] = {**SAIRO, "keep-reason": "hold"}
                    elif change == "permission":
                        rds.fail_tags.add(name)
                    elif change == "identifier_reuse":
                        rds.snapshots[0] = snap(name, 31)
                    elif change == "project":
                        rds.tags[name] = {}
                    else:
                        rds.snapshots[0] = snap(name, 40, "copying")
                sns.publish = notify
                result = guarded_run(rds, sns, 1)
                self.assertEqual(result["failed"], 1)
                self.assertEqual(rds.deleted, [])

    def test_non_positive_limit_never_deletes(self):
        rds, sns = self.build(), FakeSns()
        for limit in (0, -1, True):
            with self.assertRaises(ValueError):
                handler.run(rds, sns, "t", NOW, True, limit)
        self.assertEqual(rds.deleted, [])

    def test_missing_daily_guard_prohibits_deletion(self):
        rds, sns = self.build(), FakeSns()
        with self.assertRaises(ValueError):
            handler.run(rds, sns, "t", NOW, True, 2)
        with self.assertRaises(ValueError):
            guarded_run(rds, sns, 2, daily=0)
        self.assertEqual(rds.deleted, [])

    def test_reservation_failure_is_not_a_grant(self):
        rds, sns = self.build(), FakeSns()

        def unavailable(now):
            raise RuntimeError("offline")

        with self.assertRaises(RuntimeError):
            guarded_run(rds, sns, 2, reserve=unavailable)
        self.assertEqual(rds.deleted, [])

    def test_day_boundary_blocks_old_batch(self):
        rds, sns = self.build(), FakeSns()
        guarded_run(rds, sns, 2, clock=lambda: NOW.replace(hour=15))
        self.assertEqual(rds.deleted, [])

    def test_daily_cap_and_no_second_batch_after_result_notification_failure(self):
        rds, sns = self.build(), FakeSns()

        class Store:
            class exceptions:
                class ConditionalCheckFailedException(Exception):
                    pass

            def __init__(self):
                self.keys = set()

            def put_item(self, TableName, Item, ConditionExpression):
                assert TableName == "synthetic"
                assert ConditionExpression == "attribute_not_exists(batch_id)"
                key = Item["batch_id"]["S"]
                if key in self.keys:
                    raise self.exceptions.ConditionalCheckFailedException()
                self.keys.add(key)

        store = Store()

        def reserve(now):
            return handler.reserve_daily_batch(store, "synthetic", now)

        def notify(**kwargs):
            if "삭제 요청 접수" in kwargs["Message"]:
                raise RuntimeError("result unavailable")

        sns.publish = notify
        with self.assertRaises(RuntimeError):
            guarded_run(rds, sns, 3, daily=1, reserve=reserve)
        guarded_run(rds, sns, 3, daily=1, reserve=reserve)
        self.assertEqual(rds.deleted, ["sairo-old1"])
        self.assertFalse(reserve(NOW.replace(hour=14, minute=59)))
        self.assertTrue(reserve(NOW.replace(hour=15)))

    def test_no_message_when_nothing_to_report(self):
        rds = FakeRds([snap("sairo-young", 3)], {"sairo-young": SAIRO})
        sns = FakeSns()
        handler.run(rds, sns, "t", NOW, False, 2)
        self.assertEqual(sns.messages, [])


if __name__ == "__main__":
    unittest.main()
