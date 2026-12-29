#!/usr/bin/env python3
import json
import os
import subprocess
import urllib.request


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout.strip()


def merged_head(run=git):
    parents = run("rev-list", "--parents", "-n", "1", "HEAD").split()[1:]
    return parents[1] if len(parents) == 2 else None


def source_run_ids(payload, tree, head):
    return [
        item["workflow_run"]["id"]
        for item in payload.get("artifacts", [])
        if item.get("name") == f"tested-tree-{tree}"
        and not item.get("expired")
        and item.get("workflow_run", {}).get("head_sha") == head
        and item["workflow_run"].get("repository_id")
        == item["workflow_run"].get("head_repository_id")
    ]


def full_ci_passed(item, head):
    return (
        item.get("head_sha") == head
        and item.get("event") == "pull_request"
        and item.get("status") == "completed"
        and item.get("conclusion") == "success"
        and item.get("path", "").split("@")[0] == ".github/workflows/ci.yml"
    )


def fetch(path):
    request = urllib.request.Request(
        f"{os.environ['GITHUB_API_URL']}/repos/{os.environ['GITHUB_REPOSITORY']}/{path}",
        headers={
            "Authorization": f"Bearer {os.environ['GH_TOKEN']}",
            "Accept": "application/vnd.github+json",
        },
    )
    with urllib.request.urlopen(request, timeout=20) as response:
        return json.load(response)


def tree_was_tested(tree, head, fetch=fetch):
    if head is None:
        return False
    artifacts = fetch(f"actions/artifacts?name=tested-tree-{tree}&per_page=50")
    return any(
        full_ci_passed(fetch(f"actions/runs/{run_id}"), head)
        for run_id in source_run_ids(artifacts, tree, head)
    )


def main():
    verified = False
    try:
        verified = tree_was_tested(git("rev-parse", "HEAD^{tree}"), merged_head())
    except Exception as error:
        print(f"verified tree lookup failed: {type(error).__name__}")
    print(f"identical tree already passed CI: {verified}")
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"verified={'true' if verified else 'false'}\n")


if __name__ == "__main__":
    main()
