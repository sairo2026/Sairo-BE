import collections
import datetime
import re
import subprocess
import sys

START = re.compile(r"startTime = (\d\d):(\d\d):(\d\d)\.(\d+) \((\d{4})-(\d\d)-(\d\d)\)")
THREAD = re.compile(r'sampledThread = "([^"]*)"')
FRAME = re.compile(r"^\s{4}(\S.*?)\s+line:")


def parse(path):
    text = subprocess.run(
        ["jfr", "print", "--events", "jdk.ExecutionSample", "--stack-depth", "40", path],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    for block in text.split("jdk.ExecutionSample {")[1:]:
        start = START.search(block)
        thread = THREAD.search(block)
        if not start or not thread:
            continue
        hour, minute, second, fraction, year, month, day = start.groups()
        moment = datetime.datetime(
            int(year), int(month), int(day), int(hour), int(minute), int(second),
            tzinfo=datetime.timezone.utc,
        ).timestamp() + int(fraction[:3].ljust(3, "0")) / 1000.0
        frames = []
        in_stack = False
        for line in block.splitlines():
            if "stackTrace = [" in line:
                in_stack = True
                continue
            if in_stack:
                if line.strip() == "]":
                    break
                frame = FRAME.match(line)
                if frame:
                    frames.append(frame.group(1))
        yield moment, thread.group(1), frames


def category(thread, frames):
    joined = "\n".join(frames)
    if "ImportRunService.run" in joined or "ImportPreviewService" in joined or "ImportUploadService" in joined or "ImportMappingService" in joined:
        return "import"
    if thread.startswith("http-nio"):
        return "server-request"
    if "ScalePerformanceTest" in joined or "HttpClient" in joined:
        return "loadgen"
    return "other"


def main():
    path = sys.argv[1]
    stages = []
    began = 0.0
    with open(sys.argv[2]) as handle:
        for line in handle:
            parts = line.strip().split(",")
            if parts[0] == "began_epoch_ms":
                began = int(parts[1]) / 1000.0
            elif len(parts) == 3 and parts[0] != "stage":
                stages.append((parts[0], began + float(parts[1]) / 1000.0, began + float(parts[2]) / 1000.0))
    totals = collections.Counter()
    leaf = collections.defaultdict(collections.Counter)
    inclusive = collections.defaultdict(collections.Counter)
    per_stage = collections.defaultdict(collections.Counter)
    for moment, thread, frames in parse(path):
        if not frames:
            continue
        kind = category(thread, frames)
        totals[kind] += 1
        leaf[kind][frames[0]] += 1
        seen = set()
        for frame in frames:
            if frame.startswith(("com.sairo", "org.hibernate", "org.postgresql", "org.springframework.jdbc", "org.springframework.data", "tools.jackson", "org.apache.poi", "java.util.regex")):
                if frame not in seen:
                    inclusive[kind][frame] += 1
                    seen.add(frame)
        for name, begin, end in stages:
            if name != "import" and begin <= moment <= end and kind == "import":
                per_stage[name][frames[0]] += 1
    print("samples by category", dict(totals))
    for kind in ("import", "server-request", "loadgen", "other"):
        print(f"\n== {kind} leaf frames (total {totals[kind]})")
        for frame, count in leaf[kind].most_common(25):
            print(f"{count:6d} {frame}")
        print(f"== {kind} inclusive frames")
        for frame, count in inclusive[kind].most_common(35):
            print(f"{count:6d} {frame}")
    for name, counter in per_stage.items():
        print(f"\n== import stage {name} leaf frames (total {sum(counter.values())})")
        for frame, count in counter.most_common(12):
            print(f"{count:6d} {frame}")


if __name__ == "__main__":
    main()
