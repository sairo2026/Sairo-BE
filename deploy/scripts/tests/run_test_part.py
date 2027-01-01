import os
import re
import subprocess
import sys
import xml.etree.ElementTree as et
from pathlib import Path

MARK = re.compile(r"@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate|ArchTest)\b")


def test_classes(root):
    source = root / "src/test/java"
    return sorted(".".join(path.relative_to(source).with_suffix("").parts) for path in source.rglob("*.java")
                  if MARK.search(path.read_text(encoding="utf-8")))


def results(root):
    counts = {"passed": 0, "failed": 0, "skipped": 0}
    failed = []
    for path in sorted((root / "build/test-results/test").glob("TEST-*.xml")):
        for case in et.parse(path).getroot().findall("testcase"):
            problem = next((case.find(tag) for tag in ("failure", "error") if case.find(tag) is not None), None)
            if problem is not None:
                counts["failed"] += 1
                failed.append((case.get("classname"), case.get("name"), (problem.text or "").splitlines()[:12]))
            elif case.find("skipped") is not None:
                counts["skipped"] += 1
                print("SKIPPED", case.get("classname"), case.get("name"))
            else:
                counts["passed"] += 1
    return counts, failed


def main(argv):
    root = Path(argv[0]).resolve()
    if len(argv) > 1:
        names = Path(argv[1]).read_text(encoding="utf-8").split()
    else:
        every = test_classes(root)
        names = every[int(os.environ["PART"])::int(os.environ["PARTS"])]
        print(f"classes {len(names)} of {len(every)}")
    if not names:
        return 1
    arguments = [value for name in names for value in ("--tests", name, "--tests", f"{name}$*")]
    done = subprocess.run(["bash", "deploy/scripts/run-ci-gradle.sh", "test", *arguments, "--no-daemon",
                           "--continue", "-PtestMaxHeapSize=2g"], cwd=root)
    counts, failed = results(root)
    for classname, name, lines in failed:
        print("FAILED", classname, name)
        print("\n".join(lines))
    (root / "failed-classes.txt").write_text(
        "\n".join(sorted({item[0].split("$")[0] for item in failed})) + "\n", encoding="utf-8")
    line = " ".join(f"{key} {value}" for key, value in counts.items())
    print(line)
    if "GITHUB_STEP_SUMMARY" in os.environ:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write(f"{root.name} part {os.environ.get('PART')}: {line}\n\n")
            summary.writelines(f"- {item[0]} {item[1]}\n" for item in failed)
    return 1 if done.returncode or failed or not counts["passed"] else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
