#!/usr/bin/env python3
import argparse
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

MIGRATIONS = "src/main/resources/db/migration"
PURGER = "src/main/java/com/sairo/be/domain/legal/service/OfficeDataPurger.java"
RUNNER = "deploy/scripts/run-ci-gradle.sh"
SHARED = (MIGRATIONS, "deploy/db-runtime", "Dockerfile", ".dockerignore", RUNNER)
UNCHECKED = ("deploy", MIGRATIONS, "Dockerfile", ".dockerignore")
PIN = "deploy/db-runtime/compat-runtime-sha"
DIFFERENCES = ".github/compat-runtime-differences"
KEPT = ".github/compat-runtime-kept-tables"
SHA = re.compile(r"[0-9a-f]{40}")


class Refused(Exception):
    pass


def git(repo, *args, data=None, env=None):
    done = subprocess.run(["git", "-C", str(repo), *args], input=data, capture_output=True,
                          env={**os.environ, **(env or {})})
    if done.returncode:
        raise Refused(f"git {args[0]} failed: {done.stderr.decode('utf-8', 'replace').strip()}")
    return done.stdout


def commit(repo, ref):
    value = git(repo, "rev-parse", "--verify", f"{ref}^{{commit}}").decode().strip()
    if not SHA.fullmatch(value):
        raise Refused("a full commit is required")
    return value


def entries(repo, revision, *paths):
    found = {}
    for record in git(repo, "ls-tree", "-r", "-z", revision, "--", *paths).split(b"\0"):
        if record:
            meta, path = record.split(b"\t", 1)
            mode, kind, blob = meta.decode().split()
            if kind != "blob" or mode == "120000":
                raise Refused(f"unexpected entry {path.decode()}")
            found[path.decode()] = (mode, blob)
    return found


def text(repo, revision, path):
    if path not in entries(repo, revision, path):
        return ""
    return git(repo, "show", f"{revision}:{path}").decode("utf-8")


def differences(content):
    result = {}
    for line in content.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) != 3 or not parts[2].strip():
            raise Refused("each different file needs a path, a source and a reason")
        path, source, reason = parts
        if (path in result or path.startswith("/") or ".." in path.split("/")
                or not path.startswith("src/") or path.startswith(MIGRATIONS + "/") or path == PURGER):
            raise Refused(f"unsupported different file {path}")
        if source != "candidate" and not re.fullmatch(r"reviewed:[0-9a-f]{40}", source):
            raise Refused(f"unsupported source for {path}")
        result[path] = (source, reason.strip())
    return result


def expected_tree(repo, server, candidate):
    before, after = entries(repo, server), entries(repo, candidate)
    for path, entry in before.items():
        if path.startswith(MIGRATIONS + "/") and after.get(path) != entry:
            raise Refused(f"the candidate changed or removed the applied migration {path}")
    tree = {path: entry for path, entry in before.items()
            if not any(path == shared or path.startswith(shared + "/") for shared in SHARED)}
    for path, entry in after.items():
        if any(path == shared or path.startswith(shared + "/") for shared in SHARED):
            tree[path] = entry
    tree[PURGER] = after[PURGER]
    for path, (source, _) in differences(text(repo, candidate, DIFFERENCES)).items():
        if source == "candidate":
            if path not in after:
                raise Refused(f"{path} is not in the candidate")
            entry = after[path]
        else:
            entry = (before.get(path, ("100644", ""))[0], source.split(":")[1])
        if before.get(path) == entry:
            raise Refused(f"{path} does not differ from the server")
        tree[path] = entry
    return tree


def prepare(repo, server, candidate, branch):
    server, candidate = commit(repo, server), commit(repo, candidate)
    tree = expected_tree(repo, server, candidate)
    for _, blob in tree.values():
        if not SHA.fullmatch(blob):
            raise Refused("unexpected object")
    with tempfile.TemporaryDirectory() as work:
        env = {"GIT_INDEX_FILE": str(Path(work) / "index")}
        lines = b"".join(f"{mode} {blob}\t{path}".encode() + b"\0" for path, (mode, blob) in sorted(tree.items()))
        git(repo, "update-index", "-z", "--index-info", data=lines, env=env)
        written = git(repo, "write-tree", env=env).decode().strip()
    message = (f"복귀용 서버를 새 스키마에서 돌릴 수 있게 묶는다\n\n서버 {server}\n스키마 {candidate}\n\n"
               "Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>\n"
               "Claude-Session: https://claude.ai/code/session_012NL1kH3yqUesnrN9CboXsR\n")
    made = git(repo, "commit-tree", written, "-p", server, data=message.encode()).decode().strip()
    git(repo, "branch", branch, made)
    return made


def replace_once(path, pattern, value):
    content = path.read_bytes().decode("utf-8")
    changed, count = re.subn(pattern, lambda _: value, content, flags=re.M)
    if count != 1:
        raise Refused(f"{path.name} has {count} places to pin")
    path.write_bytes(changed.encode("utf-8"))


def pin(root, server, runtime):
    server, runtime = commit(root, server), commit(root, runtime)
    if commit(root, f"{runtime}^") != server:
        raise Refused("the rollback source must be one commit on the server")
    (root / PIN).write_bytes(f"{runtime}\n".encode())
    replace_once(root / ".github/workflows/deploy.yml",
                 r'\[\[ "\$sha" == "[0-9a-f]{40}" \]\]', f'[[ "$sha" == "{runtime}" ]]')
    replace_once(root / "deploy/scripts/verify_rollback.py", r'^REVISION = "[0-9a-f]{40}"', f'REVISION = "{runtime}"')
    replace_once(root / "deploy/scripts/verify_rollback.py", r'^MANIFEST = "[^"]*"', 'MANIFEST = ""')
    replace_once(root / "deploy/scripts/verify_rollback.py", r'^CONFIG = "[^"]*"', 'CONFIG = ""')
    replace_once(root / "deploy/scripts/verify-runtime-sources.sh", r"^deployed_sha=[0-9a-f]{40}$", f"deployed_sha={server}")


def verify(repo, server, candidate, runtime):
    server, candidate, runtime = (commit(repo, value) for value in (server, candidate, runtime))
    if commit(repo, f"{runtime}^") != server:
        raise Refused("the rollback source must be one commit on the server")
    expected, actual = expected_tree(repo, server, candidate), entries(repo, runtime)
    expected.pop(PIN, None)
    actual.pop(PIN, None)
    if expected != actual:
        wrong = sorted(path for path in expected.keys() | actual.keys() if expected.get(path) != actual.get(path))
        raise Refused("the rollback source differs from the reviewed recipe: " + ", ".join(wrong[:20]))
    return differences(text(repo, candidate, DIFFERENCES))


def created_tables(sql):
    sql = re.sub(r"--[^\n]*|/\*.*?\*/", " ", sql, flags=re.S)
    for match in re.finditer(r"\bCREATE\s+(?:UNLOGGED\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(?:public\.)?\"?(\w+)\"?\s*\(",
                             sql, flags=re.I):
        depth, end = 1, match.end()
        while depth and end < len(sql):
            depth += {"(": 1, ")": -1}.get(sql[end], 0)
            end += 1
        yield match.group(1).lower(), sql[match.end():end]


def purge_gaps(steps, added, kept):
    gaps = {}
    covered = set(steps)
    bodies = {name: body for sql in added.values() for name, body in created_tables(sql)}
    changed = True
    while changed:
        changed = False
        for name, body in bodies.items():
            parents = {parent.lower() for parent in re.findall(
                r"REFERENCES\s+(?:public\.)?\"?(\w+)\"?[^,]*?ON\s+DELETE\s+CASCADE", body, flags=re.I)}
            if name not in covered and parents & covered:
                covered.add(name)
                changed = True
    for path, sql in added.items():
        for name, _ in created_tables(sql):
            if name not in covered and name not in kept:
                gaps[name] = path
    unused = sorted(set(kept) - (bodies.keys() - covered))
    if unused:
        raise Refused("kept tables that are purged or not new: " + ", ".join(unused))
    return gaps


def purge(repo, server, candidate):
    server, candidate = commit(repo, server), commit(repo, candidate)
    before, after = entries(repo, server, MIGRATIONS), entries(repo, candidate, MIGRATIONS)
    added = {path: text(repo, candidate, path) for path in after if path not in before}
    steps = re.findall(r'new Step\(\s*"(\w+)"', text(repo, candidate, PURGER))
    if len(steps) < 50:
        raise Refused("the purge steps could not be read")
    kept = {}
    for line in text(repo, candidate, KEPT).splitlines():
        if line.strip():
            name, _, reason = line.partition("\t")
            if not reason.strip() or name in kept:
                raise Refused("each kept table needs one reason")
            kept[name] = reason.strip()
    gaps = purge_gaps(steps, added, kept)
    if gaps:
        raise Refused("new tables are neither purged nor listed with a reason: "
                      + ", ".join(f"{name} ({Path(path).name})" for name, path in sorted(gaps.items())))
    return sorted({name for sql in added.values() for name, _ in created_tables(sql)}), kept


def main(argv=None):
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    for name, options in (("prepare", ("server", "candidate", "branch")), ("pin", ("server", "runtime")),
                          ("verify", ("server", "candidate", "runtime")), ("purge", ("server", "candidate"))):
        command = commands.add_parser(name)
        for option in options:
            command.add_argument(f"--{option}", required=True)
    args = parser.parse_args(argv)
    try:
        root = Path(git(".", "rev-parse", "--show-toplevel").decode().strip())
        if args.command == "prepare":
            print(prepare(root, args.server, args.candidate, args.branch))
        elif args.command == "pin":
            pin(root, args.server, args.runtime)
        elif args.command == "verify":
            for path, (source, reason) in verify(root, args.server, args.candidate, args.runtime).items():
                print(f"different {path} ({source}): {reason}")
            print("rollback source matches the reviewed recipe")
        else:
            tables, kept = purge(root, args.server, args.candidate)
            for name in tables:
                print(f"new table {name}: {'kept, ' + kept[name] if name in kept else 'purged'}")
    except Refused as error:
        print(f"refused: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
