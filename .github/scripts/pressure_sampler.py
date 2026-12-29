"""Only numeric counters from this disposable trial's shared cgroup."""
import csv
from pathlib import Path
import sys
import time


def counters(root):
    cpu = dict(row.split() for row in (root / "cpu.stat").read_text().splitlines())
    result = [int(cpu[k]) for k in ("usage_usec", "nr_throttled", "throttled_usec")]
    for key in ("cpu.pressure", "memory.pressure", "io.pressure"):
        path = root / key
        values = {}
        if path.exists():
            for line in path.read_text().splitlines():
                group, _, fields = line.partition(" ")
                values[group] = int(fields.split("total=")[1])
        result.extend(values.get(group, -1) for group in ("some", "full"))
    io = {"rbytes": 0, "wbytes": 0}
    for line in (root / "io.stat").read_text().splitlines():
        for pair in line.split()[1:]:
            key, _, value = pair.partition("=")
            if key in io:
                io[key] += int(value)
    return [*result, io["rbytes"], io["wbytes"]]


if __name__ == "__main__":
    root = Path(sys.argv[1])
    assert Path("/proc/self/cgroup").read_text().strip() == "0::/" + str(root.relative_to("/sys/fs/cgroup"))
    with open(sys.argv[2], "w", buffering=1, newline="") as handle:
        out = csv.writer(handle)
        out.writerow(["epoch_ms", "usage_us", "throttle_count", "throttle_us", "cpu_some", "cpu_full", "mem_some", "mem_full", "io_some", "io_full", "read_bytes", "write_bytes"])
        while True:
            out.writerow([time.time_ns() // 1000000, *counters(root)])
            time.sleep(0.05)
