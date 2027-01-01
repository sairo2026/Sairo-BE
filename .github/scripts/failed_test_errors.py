import re
import sys
import xml.etree.ElementTree as et
from collections import Counter
from pathlib import Path

CLASS_LIMIT = 10
TOTAL_LIMIT = 60
CAUSE_LIMIT = 4
HEAD = re.compile(
    r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}\S* +([A-Z]{4,5}) \[[^\]]*\] ([A-Za-z0-9_.$]{1,80}) : (.*)$"
)
TYPE = r"(?:[A-Za-z_]\w{0,60}\.){1,12}[A-Z][\w$]{0,80}(?:Exception|Error)"
THROWN = re.compile(rf"^(?:Caused by: |Wrapped by: )?({TYPE})(?=:|\s*$)")
FIELDS = (
    re.compile(r"\b(failureType)=([A-Z][A-Za-z]{0,80}(?:Exception|Error))\b"),
    re.compile(r"\b(sqlState)=([0-9A-Z]{5}|UNKNOWN)(?!\S)"),
    re.compile(r"\b(errorCode)=([A-Z]+(?:_[A-Z]+)+)(?!\S)"),
)


def error_lines(output):
    found = []
    causes = None
    for line in output.splitlines():
        head = HEAD.match(line)
        if head:
            causes = None
            if head.group(1) == "ERROR":
                fields = []
                for pattern in FIELDS:
                    field = pattern.search(head.group(3))
                    if field:
                        fields.append("=".join(field.groups()))
                causes = []
                found.append((head.group(2), fields, causes))
        elif causes is not None and len(causes) < CAUSE_LIMIT:
            thrown = THROWN.match(line)
            if thrown and thrown.group(1) not in causes:
                causes.append(thrown.group(1))
    return [" ".join([logger, *fields, *causes]) for logger, fields, causes in found]


def failed(suite):
    return any(
        case.find("failure") is not None or case.find("error") is not None
        for case in suite.iter("testcase")
    )


def summary(reports):
    lines = []
    for report in sorted(reports):
        try:
            suite = et.parse(report).getroot()
        except (et.ParseError, OSError):
            continue
        if not failed(suite):
            continue
        counts = Counter()
        for output in suite.iter("system-out"):
            counts.update(error_lines(output.text or ""))
        name = re.sub(r"[^\w.$]", "", suite.get("name", ""))[:200]
        for text, count in list(counts.items())[:CLASS_LIMIT]:
            lines.append(f"ERROR {name} x{count} {text}")
        if len(counts) > CLASS_LIMIT:
            lines.append(f"ERROR {name} +{len(counts) - CLASS_LIMIT} more kinds")
    if len(lines) > TOTAL_LIMIT:
        lines = lines[:TOTAL_LIMIT] + [f"ERROR +{len(lines) - TOTAL_LIMIT} more lines"]
    return lines


if __name__ == "__main__":
    folder = Path(sys.argv[1] if len(sys.argv) > 1 else "build/test-results/test")
    print("\n".join(summary(folder.glob("TEST-*.xml"))) or "No ERROR lines in failed test classes.")
