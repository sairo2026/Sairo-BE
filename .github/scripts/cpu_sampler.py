import os
import re
import sys
import time
from decimal import Decimal

DIGITS = re.compile(r"[0-9]+")


def read_total():
    with open("/proc/stat") as handle:
        fields = handle.readline().split()[1:]
    values = [int(value) for value in fields]
    return sum(values), values[3] + (values[4] if len(values) > 4 else 0)


def stat_ticks(path):
    with open(path) as handle:
        raw = handle.read()
    end = raw.rfind(")")
    comm = raw[raw.find("(") + 1 : end]
    rest = raw[end + 2 :].split()
    # /proc/[pid]/stat fields 14, 15 and 22. rest starts at field 3.
    return comm, int(rest[11]) + int(rest[12]), int(rest[19])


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
            comm, ticks, started = stat_ticks(f"/proc/{entry}/stat")
        except (OSError, ValueError, IndexError):
            continue
        if comm == "java":
            try:
                tasks = os.listdir(f"/proc/{entry}/task")
            except OSError:
                continue
            for task in tasks:
                try:
                    name, task_ticks, task_started = stat_ticks(f"/proc/{entry}/task/{task}/stat")
                except (OSError, ValueError, IndexError):
                    continue
                key = "java:" + DIGITS.sub("N", name)
                groups[(entry + "/" + task, task_started)] = (key, task_ticks)
        elif comm.startswith("postgres") or comm == "postmaster":
            groups[(entry, started)] = (postgres_group(entry), ticks)
        else:
            groups[(entry, started)] = ("other:" + DIGITS.sub("N", comm), ticks)
    return groups


def uptime_ticks():
    with open("/proc/uptime") as handle:
        return int(Decimal(handle.read().split()[0]) * os.sysconf("SC_CLK_TCK"))


def interval_ticks(previous, current, previous_uptime):
    totals = {}
    for identity, (group, ticks) in current.items():
        # Labels can change between samples, notably for kworkers and JVM threads.
        # Assign only the interval delta to the label observed at the end.
        prior = previous.get(identity)
        if prior is None and identity[1] <= previous_uptime:
            # A missed read is not a new task. Its lifetime ticks are not a delta.
            continue
        delta = ticks - (prior[1] if prior is not None else 0)
        if delta > 0:
            totals[group] = totals.get(group, 0) + delta
    return totals


def main():
    target = sys.argv[1]
    cpus = os.cpu_count() or 1
    with open(target, "w") as out:
        out.write("epoch_ms,group,core_pct\n")
        previous_total, previous_idle = read_total()
        previous_uptime = uptime_ticks()
        previous = snapshot()
        while True:
            time.sleep(1.0)
            total, idle = read_total()
            uptime = uptime_ticks()
            current = snapshot()
            span = total - previous_total
            if span <= 0:
                continue
            scale = 100.0 * cpus / span
            totals = interval_ticks(previous, current, previous_uptime)
            now = int(time.time() * 1000)
            busy = 100.0 * (1 - (idle - previous_idle) / span)
            out.write("%d,total-busy-pct-of-all-cpus,%.1f\n" % (now, busy))
            for group, ticks in totals.items():
                value = ticks * scale
                if value >= 1.0:
                    out.write("%d,%s,%.1f\n" % (now, group, value))
            out.flush()
            previous_total, previous_idle, previous = total, idle, current
            previous_uptime = uptime


if __name__ == "__main__":
    main()
