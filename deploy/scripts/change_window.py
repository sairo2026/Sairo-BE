#!/usr/bin/env python3
import argparse
import datetime as dt
import email.utils
import sys
import urllib.error
import urllib.request

import json
import os
import re
from pathlib import Path
from verified_tree import fetch, git

KST = dt.timezone(dt.timedelta(hours=9))
CLOCK_URL = "https://sts.ap-northeast-2.amazonaws.com/"
MAX_SKEW_SECONDS = 60


def remote_time(url=CLOCK_URL, opener=urllib.request.urlopen):
    try:
        with opener(urllib.request.Request(url, method="HEAD"), timeout=5) as response:
            header = response.headers["Date"]
    except urllib.error.HTTPError as error:
        header = error.headers["Date"]
    value = email.utils.parsedate_to_datetime(header)
    if value.tzinfo is None:
        raise ValueError("clock response has no time zone")
    return value


def trusted_clocks(remote, local):
    if abs((remote - local).total_seconds()) > MAX_SKEW_SECONDS:
        raise ValueError("clocks disagree")
    return remote, local


def refusal(now, need_seconds):
    if now.tzinfo is None:
        raise ValueError("time zone is required")
    local = now.astimezone(KST)
    if local.hour >= 7:
        return "production changes are allowed only from 00:00 to 07:00 KST"
    end = local.replace(hour=7, minute=0, second=0, microsecond=0)
    left = int((end - local).total_seconds())
    if left < need_seconds:
        return f"{left}s left in the production change window, {need_seconds}s needed"
    return None


# These bounds are specific to this approval. The daily window is checked independently.
APPROVAL_START = dt.datetime(2027, 1, 1, tzinfo=KST)
APPROVAL_END = dt.datetime(2027, 1, 3, 7, tzinfo=KST)


def check_run(env, event, api, checkout):
    sha = env["GITHUB_SHA"]
    run_id = env["GITHUB_RUN_ID"]
    repo = env["GITHUB_REPOSITORY"]
    if not (
        re.fullmatch(r"[0-9a-f]{40}", sha)
        and re.fullmatch(r"[1-9][0-9]*", run_id)
        and repo.lower() == "sairo2026/sairo-be"
        and env["GITHUB_RUN_ATTEMPT"] == "1"
        and env["GITHUB_EVENT_NAME"] == "push"
        and env["GITHUB_REF"] == event["ref"] == "refs/heads/main"
        and event["after"] == checkout == sha
        and event["forced"] is False and event["deleted"] is False and event["created"] is False
    ):
        raise ValueError("not the initial main push")
    data = api(f"actions/workflows/deploy.yml/runs?head_sha={sha}&event=push&per_page=2")
    if data["total_count"] != 1 or len(data["workflow_runs"]) != 1:
        raise ValueError("missing or duplicate deployment")
    run = data["workflow_runs"][0]
    if not (
        str(run["id"]) == run_id and run["run_attempt"] == 1
        and run["status"] == "in_progress" and run["event"] == "push"
        and run["head_branch"] == "main" and run["head_sha"] == sha
        and run["head_repository"]["full_name"].lower() == repo.lower()
    ):
        raise ValueError("stale or different execution")
    current = api("commits/main")
    if (current["sha"] != sha or len(current["parents"]) != 2
            or current["parents"][0]["sha"] != event["before"]):
        raise ValueError("unexpected merge or changed main")
    return dt.datetime.fromisoformat(run["created_at"].replace("Z", "+00:00"))


def require_release_window(created, clocks, need):
    if need <= 0 or created.tzinfo is None:
        raise ValueError("missing time budget or timestamp")
    if not APPROVAL_START <= created < APPROVAL_END or refusal(created, need):
        raise ValueError("push outside the approved window")
    for now in clocks:
        if (now.tzinfo is None or not APPROVAL_START <= now < APPROVAL_END
                or now.astimezone(KST).date() != created.astimezone(KST).date()
                or now + dt.timedelta(seconds=MAX_SKEW_SECONDS) < created
                or refusal(now, need)):
            raise ValueError("expired or insufficient release window")


def require_split_apply(root):
    marker = root / "deploy/db-runtime/staged-rollout"
    if (marker.is_symlink() or not marker.is_file()
            or marker.read_text(encoding="utf-8") != "manual-split-apply\n"):
        raise ValueError("manual split-apply is required")


def release_time(need):
    require_split_apply(Path.cwd())
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf8"))
    created = check_run(os.environ, event, fetch, git("rev-parse", "HEAD"))
    clocks = trusted_clocks(remote_time(), dt.datetime.now(dt.timezone.utc))
    require_release_window(created, clocks, need)
    return clocks


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--need-minutes", type=int, required=True)
    parser.add_argument("--step", required=True)
    parser.add_argument("--release", action="store_true")
    args = parser.parse_args(argv)
    try:
        if args.need_minutes < 1:
            raise ValueError("a positive budget is required")
        clocks = (release_time(args.need_minutes * 60) if args.release else
                  trusted_clocks(remote_time(), dt.datetime.now(dt.timezone.utc)))
        now = max(clocks)
        reason = next(filter(None, (refusal(c, args.need_minutes * 60) for c in clocks)), None)
    except Exception as error:
        cause = "release context or time unavailable" if args.release else "clock unavailable"
        print(f"::error::{args.step} refused: {cause} ({type(error).__name__})")
        return 1
    if reason:
        print(f"::error::{args.step} refused: {reason}")
        return 1
    print(f"{args.step} allowed at {now.astimezone(KST).isoformat(timespec='seconds')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
