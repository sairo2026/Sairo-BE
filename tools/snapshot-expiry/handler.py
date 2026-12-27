import datetime
import os

PREFIX = "sairo-"
RETAIN_DAYS = 30
SOON_DAYS = 7


def classify(snapshot, tags, now):
    identifier = snapshot["DBSnapshotIdentifier"]
    if not identifier.startswith(PREFIX):
        return "SKIP_PREFIX", None
    if snapshot.get("Status") != "available":
        return "SKIP_STATUS", None
    if tags is None:
        return "PROTECT_TAG_READ_FAILED", None
    created = snapshot["SnapshotCreateTime"]
    until_raw = tags.get("retention-until")
    until = None
    if until_raw is not None:
        try:
            until = datetime.date.fromisoformat(until_raw)
        except ValueError:
            return "PROTECT_BAD_RETENTION_TAG", None
    if until is not None and until >= now.date():
        return "PROTECT_EXCEPTION", until
    if "keep-reason" in tags:
        return "REVIEW_EXCEPTION_EXPIRED", until
    if tags.get("Project") != "sairo":
        return "PROTECT_PROJECT", None
    # An elapsed exception cannot shorten the default retention period.
    expires = created + datetime.timedelta(days=RETAIN_DAYS)
    if expires <= now:
        return "EXPIRED", expires.date()
    if expires <= now + datetime.timedelta(days=SOON_DAYS):
        return "EXPIRING_SOON", expires.date()
    return "OK", expires.date()


def short(identifier):
    return "…" + identifier[-6:]


def read_tags(rds, snapshot):
    try:
        listed = rds.list_tags_for_resource(ResourceName=snapshot["DBSnapshotArn"])
        return {t["Key"]: t["Value"] for t in listed["TagList"]}
    except Exception:
        return None


def still_expired(rds, original, now):
    # The identifier may have been reused or a hold added since pagination.
    result = rds.describe_db_snapshots(
        DBSnapshotIdentifier=original["DBSnapshotIdentifier"], SnapshotType="manual"
    )["DBSnapshots"]
    if len(result) != 1:
        return False
    current = result[0]
    fields = ("DBSnapshotIdentifier", "DBSnapshotArn", "SnapshotCreateTime")
    return all(current[k] == original[k] for k in fields) and (
        classify(current, read_tags(rds, current), now)[0] == "EXPIRED"
    )


KST = datetime.timezone(datetime.timedelta(hours=9))


def reserve_daily_batch(store, table, now):
    # Only one attempt per Korean calendar day, even if the final notification
    # or a delete request times out. Never release a reservation on failure.
    key = "snapshot-expiry#" + now.astimezone(KST).date().isoformat()
    try:
        store.put_item(
            TableName=table,
            Item={"batch_id": {"S": key}},
            ConditionExpression="attribute_not_exists(batch_id)",
        )
    except store.exceptions.ConditionalCheckFailedException:
        return False
    return True


def run(rds, sns, topic_arn, now, delete_enabled, max_delete, *,
        daily_limit=None, reserve=None, clock=None):
    if delete_enabled and (type(max_delete) is not int or max_delete <= 0):
        raise ValueError("A positive per-run deletion limit is required")
    if delete_enabled and (
        type(daily_limit) is not int or daily_limit <= 0 or not callable(reserve)
        or not callable(clock) or now.tzinfo is None
    ):
        raise ValueError("Deletion requires a daily limit, reservation and clock")
    buckets = {}
    paginator = rds.get_paginator("describe_db_snapshots")
    for page in paginator.paginate(SnapshotType="manual"):
        for snapshot in page["DBSnapshots"]:
            tags = read_tags(rds, snapshot)
            kind, when = classify(snapshot, tags, now)
            buckets.setdefault(kind, []).append((snapshot, when))
    expired = sorted(
        buckets.get("EXPIRED", []), key=lambda item: item[0]["SnapshotCreateTime"]
    )
    deleted, failed = [], []
    reserved = False
    if delete_enabled and expired:
        reserved = reserve(now) is True
    if reserved:
        candidates = expired[:min(max_delete, daily_limit)]
        # Do not issue a deletion request if the pre-notification fails.
        sns.publish(
            TopicArn=topic_arn,
            Subject="사이로 수동 스냅샷 삭제 전 점검",
            Message="삭제 전 재검증 대상 " + ", ".join(
                short(item["DBSnapshotIdentifier"]) for item, _ in candidates
            ),
        )
        for snapshot, _ in candidates:
            try:
                if not still_expired(rds, snapshot, now):
                    failed.append(snapshot)
                    continue
                # A batch that straddles midnight cannot use tomorrow's allowance.
                if clock().astimezone(KST).date() != now.astimezone(KST).date():
                    failed.append(snapshot)
                    continue
                rds.delete_db_snapshot(DBSnapshotIdentifier=snapshot["DBSnapshotIdentifier"])
                deleted.append(snapshot)
            except Exception:
                failed.append(snapshot)
    lines = []
    if delete_enabled and expired and not reserved:
        lines.append("- 오늘의 삭제 점검이 이미 예약되어 추가 삭제 요청을 보내지 않음")
    mode = "삭제 모드" if delete_enabled else "알림만(삭제 안 함)"
    for title, key in (
        ("만료되어 삭제 대상", "EXPIRED"),
        ("예외 보관 기간이 끝나 검토 필요", "REVIEW_EXCEPTION_EXPIRED"),
        ("프로젝트 태그 확인 필요", "PROTECT_PROJECT"),
        ("태그를 읽지 못해 보호됨", "PROTECT_TAG_READ_FAILED"),
        ("보관 만료일 태그가 잘못되어 보호됨", "PROTECT_BAD_RETENTION_TAG"),
        ("7일 안에 만료", "EXPIRING_SOON"),
    ):
        items = buckets.get(key, [])
        if items:
            ids = ", ".join(
                short(s["DBSnapshotIdentifier"])
                + "("
                + s["SnapshotCreateTime"].strftime("%m-%d")
                + ")"
                for s, _ in items
            )
            lines.append(f"- {title} {len(items)}건: {ids}")
    if deleted:
        lines.append(
            "- 삭제 요청 접수: " + ", ".join(short(s["DBSnapshotIdentifier"]) for s in deleted)
        )
    if failed:
        lines.append(
            "- 재검증 또는 삭제 요청 실패: " + ", ".join(short(s["DBSnapshotIdentifier"]) for s in failed)
        )
    protected = len(buckets.get("PROTECT_EXCEPTION", []))
    summary = {k: len(v) for k, v in buckets.items()}
    alert = bool(
        buckets.get("EXPIRED")
        or buckets.get("REVIEW_EXCEPTION_EXPIRED")
        or buckets.get("PROTECT_PROJECT")
        or buckets.get("PROTECT_TAG_READ_FAILED")
        or buckets.get("PROTECT_BAD_RETENTION_TAG")
        or failed
    )
    if alert or buckets.get("EXPIRING_SOON"):
        message = (
            f"[사이로 수동 스냅샷 정리] 모드: {mode}, 예외 보관 {protected}건 제외\n"
            + "\n".join(lines)
        )
        sns.publish(
            TopicArn=topic_arn,
            Subject="사이로 수동 스냅샷 만료 점검"[:100],
            Message=message,
        )
    return {"summary": summary, "deleted": len(deleted), "failed": len(failed)}


def handler(event, context):
    import boto3

    rds = boto3.client("rds")
    sns = boto3.client("sns")
    delete_enabled = os.environ.get("DELETE_ENABLED", "false") == "true"
    options = {}
    if delete_enabled:
        # An explicitly provisioned table with string partition key batch_id
        # must be shared by every invocation. Notification-only needs no table.
        table = os.environ["DELETE_BATCH_TABLE"]
        store = boto3.client("dynamodb")
        options = dict(
            daily_limit=int(os.environ["MAX_DELETE_PER_DAY"]),
            reserve=lambda now: reserve_daily_batch(store, table, now),
            clock=lambda: datetime.datetime.now(datetime.timezone.utc),
        )
    return run(
        rds,
        sns,
        os.environ["TOPIC_ARN"],
        datetime.datetime.now(datetime.timezone.utc),
        delete_enabled,
        int(os.environ.get("MAX_DELETE_PER_RUN", "2")),
        **options,
    )
