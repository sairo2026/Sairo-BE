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
import time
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
APPROVAL_END = dt.datetime(2027, 1, 11, 7, tzinfo=KST)


MAX_ATTEMPTS = 3
RUNNING = ("in_progress", "queued")
API_TRIES = 6
API_WAIT_SECONDS = 5


def ask(api, path, ready, pause=time.sleep):
    answer = None
    for attempt in range(API_TRIES):
        if attempt:
            pause(API_WAIT_SECONDS)
        try:
            answer = api(path)
        except OSError:
            if attempt == API_TRIES - 1:
                raise
            continue
        if ready(answer):
            break
    if answer is None:
        raise ValueError("no answer")
    return answer


def current_run(env, api, workflow, pause):
    run_id, attempt = env["GITHUB_RUN_ID"], env["GITHUB_RUN_ATTEMPT"]
    repo = env["GITHUB_REPOSITORY"]
    if not (re.fullmatch(r"[1-9][0-9]*", run_id) and re.fullmatch(r"[1-9][0-9]*", attempt)
            and int(attempt) <= MAX_ATTEMPTS and repo.lower() == "sairo2026/sairo-be"):
        raise ValueError("unexpected run")
    run = ask(api, f"actions/runs/{run_id}",
              lambda run: run["status"] in RUNNING and run["run_attempt"] == int(attempt), pause)
    if not (
        str(run["id"]) == run_id and run["run_attempt"] == int(attempt)
        and run["status"] in RUNNING and run["event"] == "push"
        and run["path"].split("@")[0] == f".github/workflows/{workflow}"
        and run["head_branch"] == env["GITHUB_REF"].removeprefix("refs/heads/")
        and run["head_sha"] == env["GITHUB_SHA"]
        and run["head_repository"]["full_name"].lower() == repo.lower()
        and (attempt == "1" or run["triggering_actor"]["type"] == "User")
    ):
        raise ValueError("stale or different execution")
    return run


def check_run(env, event, api, checkout, pause=time.sleep):
    sha = env["GITHUB_SHA"]
    if not (
        re.fullmatch(r"[0-9a-f]{40}", sha)
        and env["GITHUB_EVENT_NAME"] == "push"
        and env["GITHUB_REF"] == event["ref"] == "refs/heads/main"
        and event["after"] == checkout == sha
        and event["forced"] is False and event["deleted"] is False and event["created"] is False
    ):
        raise ValueError("not a main push")
    run = current_run(env, api, "deploy.yml", pause)
    data = ask(api, f"actions/workflows/deploy.yml/runs?head_sha={sha}&event=push&per_page=5", lambda _: True, pause)
    if any(str(other["id"]) != env["GITHUB_RUN_ID"] for other in data["workflow_runs"]) or data["total_count"] > 1:
        raise ValueError("duplicate deployment")
    current = ask(api, "commits/main", lambda commit: commit["sha"] != event["before"], pause)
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


def rehearse():
    if os.environ["GITHUB_REF"] == "refs/heads/main" or os.environ["GITHUB_EVENT_NAME"] != "push":
        raise ValueError("a rehearsal never runs on main")
    require_split_apply(Path.cwd())
    current_run(os.environ, fetch, "release-rehearsal.yml", time.sleep)
    ask(fetch, "commits/main", lambda commit: len(commit["parents"]) > 0)
    return trusted_clocks(remote_time(), dt.datetime.now(dt.timezone.utc))


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--need-minutes", type=int, required=True)
    parser.add_argument("--step", required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--release", action="store_true")
    mode.add_argument("--rehearse", action="store_true")
    args = parser.parse_args(argv)
    if args.rehearse:
        try:
            rehearse()
        except Exception as error:
            print(f"::error::{args.step} rehearsal failed: {type(error).__name__}: {error}")
            return 1
        print(f"{args.step} rehearsed, this run cannot publish")
        return 0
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
