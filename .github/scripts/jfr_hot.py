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


DURATION = re.compile(r"duration = ([0-9.,]+) (ns|us|ms|s)\b")
METHOD = re.compile(r"method = (\S+?)\(")
LEVEL = re.compile(r"compileLevel = (\d+)")
UNIT = {"ns": 1e-6, "us": 1e-3, "ms": 1.0, "s": 1000.0}


def moment_of(block):
    start = START.search(block)
    if not start:
        return None
    hour, minute, second, fraction, year, month, day = start.groups()
    return datetime.datetime(
        int(year), int(month), int(day), int(hour), int(minute), int(second),
        tzinfo=datetime.timezone.utc,
    ).timestamp() + int(fraction[:3].ljust(3, "0")) / 1000.0


def compilations(path):
    text = subprocess.run(
        ["jfr", "print", "--events", "jdk.Compilation", path],
        check=True, capture_output=True, text=True,
    ).stdout
    for block in text.split("jdk.Compilation {")[1:]:
        moment, duration = moment_of(block), DURATION.search(block)
        method, level = METHOD.search(block), LEVEL.search(block)
        if moment is None or not duration or not method or not level:
            continue
        yield (moment, float(duration.group(1).replace(",", "")) * UNIT[duration.group(2)],
               method.group(1), int(level.group(1)))


def owner(method):
    parts = method.split(".")
    return ".".join(parts[: 5 if parts[0] == "com" and parts[1:2] == ["sairo"] else 3])


def print_compilations(path, began):
    windows = [(-60, -30), (-30, 0), (0, 3), (3, 10), (10, 20), (20, 60), (60, 240)]
    spent = collections.defaultdict(collections.Counter)
    methods = collections.defaultdict(collections.Counter)
    owners = collections.defaultdict(collections.Counter)
    for moment, millis, method, level in compilations(path):
        offset = moment - began
        for window in windows:
            if window[0] <= offset < window[1]:
                spent[window][f"C{1 if level < 4 else 2}"] += millis
                methods[window][f"{method} L{level}"] += millis
                owners[window][owner(method)] += millis
    for window in windows:
        print(f"\n== compilation {window[0]}s~{window[1]}s ms", {k: round(v) for k, v in spent[window].items()})
        for name, millis in owners[window].most_common(18):
            print(f"{millis:8.0f} {name}")
        print("-- methods")
        for name, millis in methods[window].most_common(18):
            print(f"{millis:8.0f} {name}")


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
    burst = collections.defaultdict(collections.Counter)
    burst_total = collections.Counter()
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
        if "ImportPreviewService" in "\n".join(frames):
            slot = f"{thread} {int(moment - began) // 5 * 5}s"
            burst_total[slot] += 1
            for frame in {f for f in frames if f.startswith("com.sairo")}:
                burst[slot][frame] += 1
            burst[slot]["leaf " + frames[0]] += 1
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
    for slot in sorted(burst_total):
        print(f"\n== preview {slot} samples {burst_total[slot]}")
        for frame, count in burst[slot].most_common(45):
            print(f"{count:6d} {frame}")
    print_compilations(path, began)


if __name__ == "__main__":
    main()
