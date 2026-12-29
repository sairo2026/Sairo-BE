#!/usr/bin/env python3
import json
import os
import subprocess
import urllib.request


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout.strip()


def merged_head(run=git):
    parents = run("rev-list", "--parents", "-n", "1", "HEAD").split()[1:]
    if len(parents) != 2:
        return None
    base, head = parents
    if run("rev-parse", "HEAD^{tree}") != run("rev-parse", f"{head}^{{tree}}"):
        return None
    if run("merge-base", base, head) != base:
        return None
    return head


def ci_passed(payload, head):
    return any(
        item.get("head_sha") == head
        and item.get("event") == "pull_request"
        and item.get("status") == "completed"
        and item.get("conclusion") == "success"
        and item.get("path", "").split("@")[0] == ".github/workflows/ci.yml"
        for item in payload.get("workflow_runs", [])
    )


def fetch(head):
    request = urllib.request.Request(
        f"{os.environ['GITHUB_API_URL']}/repos/{os.environ['GITHUB_REPOSITORY']}"
        f"/actions/workflows/ci.yml/runs?head_sha={head}&per_page=20",
        headers={
            "Authorization": f"Bearer {os.environ['GH_TOKEN']}",
            "Accept": "application/vnd.github+json",
        },
    )
    with urllib.request.urlopen(request, timeout=20) as response:
        return json.load(response)


def main():
    verified = False
    try:
        head = merged_head()
        verified = head is not None and ci_passed(fetch(head), head)
    except Exception as error:
        print(f"verified tree lookup failed: {type(error).__name__}")
    print(f"identical tree already passed CI: {verified}")
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"verified={'true' if verified else 'false'}\n")


if __name__ == "__main__":
    main()
