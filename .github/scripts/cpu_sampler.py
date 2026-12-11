import os
import sys
import time


def read_total():
    with open("/proc/stat") as handle:
        fields = handle.readline().split()[1:]
    values = [int(value) for value in fields]
    return sum(values), values[3] + (values[4] if len(values) > 4 else 0)


def read_processes():
    result = {}
    for entry in os.listdir("/proc"):
        if not entry.isdigit():
            continue
        try:
            with open(f"/proc/{entry}/stat") as handle:
                raw = handle.read()
        except OSError:
            continue
        end = raw.rfind(")")
        comm = raw[raw.find("(") + 1 : end]
        rest = raw[end + 2 :].split()
        ticks = int(rest[11]) + int(rest[12])
        result[int(entry)] = (comm, ticks)
    return result


def main():
    target = sys.argv[1]
    interval = 1.0
    with open(target, "w") as out:
        out.write("epoch_ms,total_busy_pct,java_pct,postgres_pct,other_pct\n")
        previous_total, previous_idle = read_total()
        previous = read_processes()
        while True:
            time.sleep(interval)
            total, idle = read_total()
            current = read_processes()
            span = total - previous_total
            if span <= 0:
                continue
            groups = {"java": 0, "postgres": 0, "other": 0}
            for pid, (comm, ticks) in current.items():
                before = previous.get(pid)
                delta = ticks - (before[1] if before else 0)
                if delta <= 0:
                    continue
                if comm == "java":
                    groups["java"] += delta
                elif comm.startswith("postgres") or comm == "postmaster":
                    groups["postgres"] += delta
                else:
                    groups["other"] += delta
            cpus = os.cpu_count() or 1
            scale = 100.0 * cpus / span
            busy = 100.0 * (1 - (idle - previous_idle) / span)
            out.write(
                "%d,%.1f,%.1f,%.1f,%.1f\n"
                % (
                    int(time.time() * 1000),
                    busy,
                    groups["java"] * scale,
                    groups["postgres"] * scale,
                    groups["other"] * scale,
                )
            )
            out.flush()
            previous_total, previous_idle, previous = total, idle, current


if __name__ == "__main__":
    main()
