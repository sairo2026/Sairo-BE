import re
import sys

last = {}
groups = []
for line in open(sys.argv[1], encoding="utf-8", errors="replace"):
    found = re.match(r"\[([0-9.]+)s\].*?\] (.+): Stall until clear", line)
    if not found:
        continue
    at, thread = float(found[1]), found[2]
    group = last.get(thread)
    if group and at - group[2] < 0.1:
        group[2] = at
        group[3] += 1
    else:
        group = [thread, at, at, 1]
        last[thread] = group
        groups.append(group)
counts = {}
for group in groups:
    counts[group[3]] = counts.get(group[3], 0) + 1
print("STALL 기다린 묶음 %d개, 이어진 횟수별: %s" % (len(groups), dict(sorted(counts.items()))))
for group in sorted(groups, key=lambda g: -g[3])[:8]:
    print("STALL %d회 %.0fms %s %.1fs" % (group[3], (group[2] - group[1]) * 1000, group[0], group[1]))
