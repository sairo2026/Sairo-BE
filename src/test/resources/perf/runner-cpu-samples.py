"""격리 Linux 러너의 프로세스별 CPU 사용량을 기록한다."""

import csv
import os
from pathlib import Path
import sys
import time


GROUPS = {
    "chrome": "chrome",
    "chrome-headless": "chrome",
    "headless_shell": "chrome",
    "java": "jvm",
    "postgres": "postgresql",
    "node": "node",
    "next-server": "node",
    "redis-server": "redis",
}
CLOCK_TICKS = os.sysconf("SC_CLK_TCK")


def snapshot():
    counts = {}
    for stat in Path("/proc").glob("[0-9]*/stat"):
        try:
            raw = stat.read_text()
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        first = raw.index("(")
        last = raw.rindex(")")
        group = GROUPS.get(raw[first + 1:last])
        if group is not None:
            fields = raw[last + 2:].split()
            counts[(stat.parent.name, fields[19])] = (group, int(fields[11]) + int(fields[12]))
    return counts


output = Path(sys.argv[1])
output.parent.mkdir(parents=True, exist_ok=True)
previous = snapshot()
with output.open("w", newline="", encoding="utf-8") as stream:
    writer = csv.writer(stream)
    groups = sorted(set(GROUPS.values()))
    writer.writerow(["epoch_s", "sample_s", *groups])
    tick = time.monotonic()
    while True:
        time.sleep(1)
        now = time.monotonic()
        current = snapshot()
        elapsed = now - tick
        usage = dict.fromkeys(groups, 0)
        for identity, (group, total) in current.items():
            prior = previous.get(identity, (group, 0))[1]
            usage[group] += max(0, total - prior)
        writer.writerow([round(time.time(), 3), round(elapsed, 3),
                         *(round(usage[group] / CLOCK_TICKS / elapsed, 3) for group in groups)])
        stream.flush()
        previous = current
        tick = now

