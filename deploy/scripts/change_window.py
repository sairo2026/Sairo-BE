#!/usr/bin/env python3
import argparse
import datetime as dt
import email.utils
import sys
import urllib.error
import urllib.request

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
    if any(t.tzinfo is None or t.utcoffset() is None for t in (remote, local)):
        raise ValueError("ambiguous time zone")
    if remote.astimezone(KST).date() != local.astimezone(KST).date():
        raise ValueError("clocks span different release dates")
    if abs((remote - local).total_seconds()) > MAX_SKEW_SECONDS:
        raise ValueError("clocks disagree")
    return remote, local


def refusal(now, need_seconds):
    if now.tzinfo is None or now.utcoffset() is None:
        raise ValueError("time zone is required")
    local = now.astimezone(KST)
    if type(need_seconds) is not int or need_seconds <= 0:
        return "a positive time budget is required"
    if local >= dt.datetime(2027, 1, 3, 7, tzinfo=KST):
        return "this release has expired"
    if local.hour >= 7:
        return "production changes are allowed only from 00:00 to 07:00 KST"
    end = local.replace(hour=7, minute=0, second=0, microsecond=0)
    left = int((end - local).total_seconds())
    if left < need_seconds:
        return f"{left}s left in the production change window, {need_seconds}s needed"
    return None


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--need-minutes", type=int, required=True)
    parser.add_argument("--step", required=True)
    args = parser.parse_args(argv)
    try:
        clocks = trusted_clocks(remote_time(), dt.datetime.now(dt.timezone.utc))
        now = max(clocks)
        reason = next(filter(None, (refusal(c, args.need_minutes * 60) for c in clocks)), None)
    except Exception as error:
        print(f"::error::{args.step} refused: clock unavailable ({type(error).__name__})")
        return 1
    if reason:
        print(f"::error::{args.step} refused: {reason}")
        return 1
    print(f"{args.step} allowed at {now.astimezone(KST).isoformat(timespec='seconds')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
