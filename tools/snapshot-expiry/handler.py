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
    if until is not None:
        return "EXPIRED", until
    expires = created + datetime.timedelta(days=RETAIN_DAYS)
    if expires <= now:
        return "EXPIRED", expires.date()
    if expires <= now + datetime.timedelta(days=SOON_DAYS):
        return "EXPIRING_SOON", expires.date()
    return "OK", expires.date()


def short(identifier):
    return "…" + identifier[-6:]


def run(rds, sns, topic_arn, now, delete_enabled, max_delete):
    buckets = {}
    paginator = rds.get_paginator("describe_db_snapshots")
    for page in paginator.paginate(SnapshotType="manual"):
        for snapshot in page["DBSnapshots"]:
            tags = None
            try:
                listed = rds.list_tags_for_resource(ResourceName=snapshot["DBSnapshotArn"])
                tags = {t["Key"]: t["Value"] for t in listed["TagList"]}
            except Exception:
                tags = None
            kind, when = classify(snapshot, tags, now)
            buckets.setdefault(kind, []).append((snapshot, when))
    expired = sorted(
        buckets.get("EXPIRED", []), key=lambda item: item[0]["SnapshotCreateTime"]
    )
    deleted, failed = [], []
    if delete_enabled:
        for snapshot, _ in expired[:max_delete]:
            try:
                rds.delete_db_snapshot(DBSnapshotIdentifier=snapshot["DBSnapshotIdentifier"])
                deleted.append(snapshot)
            except Exception:
                failed.append(snapshot)
    lines = []
    mode = "삭제 모드" if delete_enabled else "알림만(삭제 안 함)"
    for title, key in (
        ("만료되어 삭제 대상", "EXPIRED"),
        ("예외 보관 기간이 끝나 검토 필요", "REVIEW_EXCEPTION_EXPIRED"),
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
            "- 삭제함: " + ", ".join(short(s["DBSnapshotIdentifier"]) for s in deleted)
        )
    if failed:
        lines.append(
            "- 삭제 실패: " + ", ".join(short(s["DBSnapshotIdentifier"]) for s in failed)
        )
    protected = len(buckets.get("PROTECT_EXCEPTION", []))
    summary = {k: len(v) for k, v in buckets.items()}
    alert = bool(
        buckets.get("EXPIRED")
        or buckets.get("REVIEW_EXCEPTION_EXPIRED")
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
    return run(
        rds,
        sns,
        os.environ["TOPIC_ARN"],
        datetime.datetime.now(datetime.timezone.utc),
        os.environ.get("DELETE_ENABLED", "false") == "true",
        int(os.environ.get("MAX_DELETE_PER_RUN", "2")),
    )
