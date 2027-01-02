import re
import sys
from collections import Counter
from pathlib import Path
from xml.parsers import expat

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


class Refused(ValueError):
    pass


class Report:
    def __init__(self, content):
        self.name = ""
        self.failed = False
        self.outputs = []
        self.path = []
        parser = expat.ParserCreate()
        parser.buffer_text = True
        parser.StartDoctypeDeclHandler = self.refuse
        parser.EntityDeclHandler = self.refuse
        parser.StartElementHandler = self.start
        parser.EndElementHandler = self.end
        parser.CharacterDataHandler = self.text
        parser.Parse(content, True)

    def refuse(self, *_):
        raise Refused("a test report must not declare a document type")

    def start(self, tag, attributes):
        if not self.path:
            self.name = attributes.get("name", "")
        if tag in ("failure", "error") and self.path and self.path[-1] == "testcase":
            self.failed = True
        if tag == "system-out":
            self.outputs.append([])
        self.path.append(tag)

    def end(self, _):
        self.path.pop()

    def text(self, data):
        if self.path[-1] == "system-out":
            self.outputs[-1].append(data)


def summary(reports):
    lines = []
    for report in sorted(reports):
        try:
            suite = Report(report.read_bytes())
        except (expat.ExpatError, Refused, OSError):
            continue
        if not suite.failed:
            continue
        counts = Counter()
        for output in suite.outputs:
            counts.update(error_lines("".join(output)))
        name = re.sub(r"[^\w.$]", "", suite.name)[:200]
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
