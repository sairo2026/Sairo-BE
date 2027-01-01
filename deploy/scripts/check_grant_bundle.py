import re
import subprocess
import sys

MIGRATIONS = "src/main/resources/db/migration/"
BUNDLE = "deploy/db-runtime/"
STEPS = ("apply", "backfill", "build", "reconcile")


class Incomplete(ValueError):
    pass


def problems(files, read):
    covered = re.findall(r"^COVERED_THROUGH=(\d+)$", read(BUNDLE + "split-apply.sh"), flags=re.M)
    if len(covered) != 1:
        raise Incomplete("the reviewed base version could not be read")
    base, migrations, bundle, found = int(covered[0]), {}, {}, []
    for path in files:
        if path.startswith(MIGRATIONS) and (name := re.fullmatch(r"V(\d+)__\w+\.sql", path[len(MIGRATIONS):])):
            number = int(name.group(1))
            if number in migrations:
                found.append(f"V{number} has two migrations")
            migrations[number] = name.group(0)
        elif path.startswith(BUNDLE) and (name := re.fullmatch(r"([a-z]+)-v(\d+)\.sql", path[len(BUNDLE):])):
            bundle.setdefault(int(name.group(2)), set()).add(name.group(1))
    if not migrations:
        raise Incomplete("no migration was found")
    for number in sorted(set(migrations) | set(bundle)):
        if number <= base:
            continue
        kinds = bundle.get(number, set())
        if number not in migrations:
            found.append(f"V{number} has grant files but no migration")
            continue
        if "verify" not in kinds:
            found.append(f"V{number} has no verify file")
            continue
        lines = read(f"{BUNDLE}verify-v{number}.sql").splitlines()[:3] + [""] * 3
        if lines[0] != f"-- split-migration: {migrations[number]}":
            found.append(f"verify-v{number}.sql does not name {migrations[number]}")
        steps = lines[1].removeprefix("-- split-steps: ").split()
        listed = set() if steps == ["none"] else set(steps)
        if not lines[1].startswith("-- split-steps: ") or not steps or listed != kinds & set(STEPS):
            found.append(f"V{number} steps differ from its files")
        for kind in sorted(listed & kinds):
            if not read(f"{BUNDLE}{kind}-v{number}.sql").strip():
                found.append(f"{kind}-v{number}.sql is empty")
        rollback = lines[2].removeprefix("-- split-rollback: ")
        if not lines[2].startswith("-- split-rollback: ") or rollback not in ("yes", "none"):
            found.append(f"V{number} does not state its rollback")
        elif (rollback == "yes") != ("rollback" in kinds):
            found.append(f"V{number} states rollback {rollback} but its file {'exists' if 'rollback' in kinds else 'is missing'}")
        elif rollback == "yes" and not read(f"{BUNDLE}rollback-v{number}.sql").strip():
            found.append(f"rollback-v{number}.sql is empty")
    return found


def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True).stdout.decode("utf-8")


if __name__ == "__main__":
    listing = git("ls-tree", "-r", "--name-only", "HEAD", MIGRATIONS, BUNDLE).splitlines()
    wrong = problems(listing, lambda path: git("show", f"HEAD:{path}"))
    if wrong:
        sys.exit("Grant scripts do not cover the migrations:\n" + "\n".join(wrong))
    print("Every later migration has its reviewed grant files")
