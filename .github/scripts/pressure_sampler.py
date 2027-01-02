import csv
from pathlib import Path
import sys
import time


def counters(root, device):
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
    io = {"rbytes": 0, "wbytes": 0, "rios": 0, "wios": 0}
    for line in (root / "io.stat").read_text().splitlines():
        name, *pairs = line.split()
        if name != device:
            continue
        for pair in pairs:
            key, _, value = pair.partition("=")
            if key in io:
                io[key] += int(value)
    return [*result, *io.values()]


NAMES = (
    "usage_us", "throttle_count", "throttle_us", "cpu_some", "cpu_full", "mem_some", "mem_full",
    "io_some", "io_full", "read_bytes", "write_bytes", "read_ios", "write_ios",
)


if __name__ == "__main__":
    app, db = Path(sys.argv[1]), Path(sys.argv[2])
    assert Path("/proc/self/cgroup").read_text().strip() == "0::/" + str(app.relative_to("/sys/fs/cgroup"))
    with open(sys.argv[4], "w", buffering=1, newline="") as handle:
        out = csv.writer(handle)
        out.writerow(["epoch_ms", *(f"app_{n}" for n in NAMES), *(f"db_{n}" for n in NAMES)])
        while True:
            out.writerow([time.time_ns() // 1000000, *counters(app, sys.argv[3]), *counters(db, sys.argv[3])])
            time.sleep(0.05)
