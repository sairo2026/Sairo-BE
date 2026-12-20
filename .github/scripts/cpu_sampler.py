import os
import re
import sys
import time
from contextlib import ExitStack

DIGITS = re.compile(r"[0-9]+")


def read_total():
    with open("/proc/stat") as handle:
        fields = handle.readline().split()[1:]
    values = [int(value) for value in fields]
    steal = values[7] if len(values) > 7 else 0
    return sum(values), values[3] + (values[4] if len(values) > 4 else 0), steal


def stat_ticks(path):
    with open(path) as handle:
        raw = handle.read()
    end = raw.rfind(")")
    comm = raw[raw.find("(") + 1 : end]
    rest = raw[end + 2 :].split()
    return comm, int(rest[11]) + int(rest[12])


def postgres_group(pid):
    try:
        with open(f"/proc/{pid}/cmdline", "rb") as handle:
            title = handle.read().replace(b"\0", b" ").decode("utf-8", "replace")
    except OSError:
        return "pg-other"
    if "parallel worker" in title:
        return "pg-parallel-worker"
    for key in ("checkpointer", "background writer", "walwriter", "autovacuum", "logical replication", "walsender", "archiver", "stats"):
        if key in title:
            return "pg-" + key.replace(" ", "-")
    if "sairo" in title:
        return "pg-backend"
    return "pg-other"


def snapshot():
    groups = {}
    for entry in os.listdir("/proc"):
        if not entry.isdigit():
            continue
        try:
            comm, ticks = stat_ticks(f"/proc/{entry}/stat")
        except (OSError, ValueError, IndexError):
            continue
        if comm == "java":
            try:
                tasks = os.listdir(f"/proc/{entry}/task")
            except OSError:
                continue
            for task in tasks:
                try:
                    name, task_ticks = stat_ticks(f"/proc/{entry}/task/{task}/stat")
                except (OSError, ValueError, IndexError):
                    continue
                key = "java:" + DIGITS.sub("N", name)
                groups[(key, entry + "/" + task)] = task_ticks
        elif comm.startswith("postgres") or comm == "postmaster":
            groups[(postgres_group(entry), entry)] = ticks
        else:
            groups[("other:" + DIGITS.sub("N", comm), entry)] = ticks
    return groups


def main():
    target = sys.argv[1]
    cpus = os.cpu_count() or 1
    with ExitStack() as files:
        out = files.enter_context(open(target, "w"))
        cap_path = sys.argv[2] if len(sys.argv) == 4 else None
        cap = files.enter_context(open(sys.argv[3], "w")) if cap_path else None
        if cap:
            cap.write("epoch_ms,usage_usec,nr_periods,nr_throttled,throttled_usec\n")
        out.write("epoch_ms,group,core_pct\n")
        previous_total, previous_idle, previous_steal = read_total()
        previous = snapshot()
        while True:
            time.sleep(1.0)
            total, idle, steal = read_total()
            current = snapshot()
            span = total - previous_total
            if span <= 0:
                continue
            scale = 100.0 * cpus / span
            totals = {}
            for key, ticks in current.items():
                delta = ticks - previous.get(key, 0)
                if delta > 0:
                    totals[key[0]] = totals.get(key[0], 0) + delta
            now = int(time.time() * 1000)
            busy = 100.0 * (1 - (idle - previous_idle) / span)
            out.write("%d,total-busy-pct-of-all-cpus,%.1f\n" % (now, busy))
            out.write("%d,total-steal-pct-of-all-cpus,%.2f\n" % (now, 100.0 * (steal - previous_steal) / span))
            for group, ticks in totals.items():
                value = ticks * scale
                if value >= 1.0:
                    out.write("%d,%s,%.1f\n" % (now, group, value))
            out.flush()
            if cap:
                with open(cap_path) as stat:
                    values = dict(line.split() for line in stat)
                cap.write(
                    f"{now},{values['usage_usec']},{values['nr_periods']},"
                    f"{values['nr_throttled']},{values['throttled_usec']}\n"
                )
                cap.flush()
            previous_total, previous_idle, previous_steal, previous = total, idle, steal, current


if __name__ == "__main__":
    main()
