#!/usr/bin/env python3
import argparse
import base64
import datetime as dt
import gzip
import json
import re
import shlex
import subprocess
import sys
import time

import change_window

REGION = "ap-northeast-2"
FILES = {
    "connection-limits.sh": "deploy/scripts/connection-limits.sh",
    "connection-limits.sql": "deploy/db-runtime/connection-limits.sql",
    "change_window.py": "deploy/scripts/change_window.py",
}
VALID_SECONDS = 240
NEED_MINUTES = 20
RUNNING = ("Pending", "InProgress", "Delayed", "Cancelling")


class Refused(Exception):
    pass


def aws(*command):
    result = subprocess.run(
        ["aws", *command, "--region", REGION, "--output", "json", "--no-cli-pager"],
        capture_output=True, timeout=60)
    if result.returncode:
        raise Refused(f"aws {command[0]} {command[1]} failed")
    return json.loads(result.stdout.decode("utf-8"))


def reviewed_files(commit):
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise Refused("a full commit id is required")
    return {
        name: subprocess.run(["git", "show", f"{commit}:{path}"], capture_output=True, check=True).stdout
        for name, path in FILES.items()
    }


def target_database(args, call=aws):
    if call("sts", "get-caller-identity")["Account"] != args.account:
        raise Refused("this is another AWS account")
    found = call("rds", "describe-db-instances", "--db-instance-identifier", args.instance_name)["DBInstances"]
    if len(found) != 1 or found[0]["DbiResourceId"] != args.db_resource_id:
        raise Refused("this is another database instance")
    if found[0]["DBInstanceStatus"] != "available" or found[0].get("DBName") != args.database:
        raise Refused("the database instance is not the expected one")
    return found[0]["Endpoint"]["Address"], found[0]["MasterUserSecret"]["SecretArn"]


def server_arguments(args, host, secret, now):
    arguments = [args.mode, "--account", args.account, "--host", host, "--database", args.database]
    if args.cluster:
        arguments += ["--cluster", args.cluster]
    if args.mode != "check":
        arguments += ["--admin-secret", secret, "--not-after", str(int(now) + VALID_SECONDS)]
    return arguments


def commands(files, arguments):
    lines = ["set -eu", 'work="$(mktemp -d /run/sairo-limits.XXXXXX)"', "trap 'rm -rf \"$work\"' EXIT"]
    for name, body in files.items():
        packed = base64.b64encode(gzip.compress(body, mtime=0)).decode("ascii")
        lines.append(f"printf '%s' '{packed}' | base64 -d | gzip -dc > \"$work/{name}\"")
    lines.append('bash "$work/connection-limits.sh" ' + shlex.join(arguments))
    return lines


def require_window(need_minutes):
    clocks = change_window.trusted_clocks(change_window.remote_time(), dt.datetime.now(dt.timezone.utc))
    for clock in clocks:
        reason = change_window.refusal(clock, need_minutes * 60)
        if reason:
            raise Refused(reason)


def require_release_lock(args):
    if not (args.gate and args.run_id and args.release_sha):
        raise Refused("--gate, --run-id and --release-sha are required to change the limits")
    held = subprocess.run(
        [sys.executable, args.gate, "verify", "--target", "be", "--run-id", args.run_id,
         "--sha", args.release_sha, "--need-minutes", str(NEED_MINUTES)], timeout=300)
    if held.returncode:
        raise Refused("the shared release lock is not held by this run")


def wait_for(command_id, server, call=aws, pause=time.sleep):
    for _ in range(60):
        pause(5)
        try:
            state = call("ssm", "get-command-invocation", "--command-id", command_id, "--instance-id", server)
        except (Refused, ValueError, subprocess.TimeoutExpired):
            continue
        if state["Status"] not in RUNNING:
            return state
    return None


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("check", "apply", "rollback"))
    parser.add_argument("--commit", required=True)
    parser.add_argument("--account", required=True)
    parser.add_argument("--instance-name", required=True)
    parser.add_argument("--db-resource-id", required=True)
    parser.add_argument("--database", required=True)
    parser.add_argument("--server", required=True)
    parser.add_argument("--cluster", default="")
    parser.add_argument("--gate")
    parser.add_argument("--run-id")
    parser.add_argument("--release-sha")
    args = parser.parse_args(argv)
    try:
        if args.mode != "check" and not args.cluster:
            raise Refused("--cluster is required to change the limits, read it with check first")
        files = reviewed_files(args.commit)
        host, secret = target_database(args)
        if args.mode != "check":
            require_release_lock(args)
            require_window(NEED_MINUTES)
        request = {"commands": commands(files, server_arguments(args, host, secret, time.time())),
                   "executionTimeout": ["180"]}
        sent = aws("ssm", "send-command", "--document-name", "AWS-RunShellScript", "--instance-ids", args.server,
                   "--timeout-seconds", "30", "--comment", f"SAIRO connection limits {args.mode} {args.commit[:8]}",
                   "--parameters", json.dumps(request))["Command"]["CommandId"]
    except (Refused, ValueError, KeyError, OSError, subprocess.SubprocessError) as error:
        print(f"refused: {error if isinstance(error, Refused) else type(error).__name__}", file=sys.stderr)
        return 1
    print("command", sent, flush=True)
    state = wait_for(sent, args.server)
    if state is None:
        print("result unknown, the command may still be running: read it and run check first", file=sys.stderr)
        return 3
    print(state["StandardOutputContent"], end="")
    print(state["StandardErrorContent"], end="", file=sys.stderr)
    return 0 if state["Status"] == "Success" else 1


if __name__ == "__main__":
    sys.exit(main())
