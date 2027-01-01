import json
import re
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone, timedelta

title, traffic_path, steps_path, locks_path, *flyway_paths = sys.argv[1:]
KST = timezone(timedelta(hours=9))


def clock(value):
    return datetime.fromtimestamp(value, KST).strftime("%H:%M:%S.%f")[:-3]


work = []
for path in flyway_paths:
    found = []
    last = None
    for line in open(path, encoding="utf-8", errors="replace"):
        stamp = re.match(r"(\d{4}-\d\d-\d\dT\S+)\s", line)
        if stamp:
            last = datetime.fromisoformat(stamp.group(1).replace("Z", "+00:00")).timestamp()
            if found and found[-1][1] is None:
                found[-1][1] = last
        name = re.search(r'Migrating schema .* to version "(\d+)', line)
        if name and stamp:
            found.append([last, None, f"V{name.group(1)}"])
    work += [(start, end or start, name) for start, end, name in found]
for line in open(steps_path):
    start, end, name, status = line.rstrip("\n").split("\t")
    work.append((float(start), float(end), name if status == "0" else f"{name}(exit {status})"))
work.sort()


def during(start, end):
    names = [name for first, last, name in work if first < end and last > start]
    if names:
        return ", ".join(names if len(names) < 5 else names[:2] + ["..."] + names[-2:])
    return "before" if not work or end <= work[0][0] else "after" if start >= max(w[1] for w in work) else "between files"


print(f"== {title}: files")
for start, end, name in work:
    print(f"FILE {clock(start)} {end - start:7.3f}s {name}")
calls = [json.loads(line) for line in open(traffic_path, encoding="utf-8")]
first, last = (work[0][0], max(w[1] for w in work)) if work else (0, 0)
phases = defaultdict(list)
for call in calls:
    start, took = call[0], call[1]
    phases["before" if start + took <= first else "after" if start >= last else "during"].append(call)
print(f"== {title}: requests")
bad = 0
for phase in ("before", "during", "after"):
    group = phases[phase]
    if not group:
        print(f"REQUESTS {phase}: none")
        continue
    wrong = [call for call in group if not 200 <= call[3] < 300]
    bad += len(wrong)
    times = sorted(call[1] for call in group)
    worst = max(group, key=lambda call: call[1])
    print(f"REQUESTS {phase}: {len(group)} sent, {len(wrong)} failed, median {times[len(times) // 2]:.3f}s, "
          f"p99 {times[int(len(times) * 0.99)]:.3f}s, longest {worst[1]:.3f}s {worst[2]} at {clock(worst[0])} "
          f"during {during(worst[0], worst[0] + worst[1])}")
    kinds = Counter(call[2] for call in group)
    print("  " + ", ".join(f"{kind} {count}" for kind, count in sorted(kinds.items())))
for call in sorted(calls, key=lambda call: -call[1])[:15]:
    print(f"SLOW {clock(call[0])} {call[1]:.3f}s {call[3]} {call[2]} during {during(call[0], call[0] + call[1])}")
wrong = [call for call in calls if not 200 <= call[3] < 300]
for (kind, status), count in Counter((call[2], call[3]) for call in wrong).most_common():
    print(f"FAILED {count} x {kind} status {status}")
for call in wrong[:20]:
    print(f"FAILED_AT {clock(call[0])} {call[1]:.3f}s {call[2]} {call[3]} during {during(call[0], call[0] + call[1])}: {call[4]}")
locks = json.load(open(locks_path))
print(f"== {title}: locks ({locks['polls']} samples, widest gap {locks['widest_gap']:.3f}s)")
for pid, user, transaction, relation, mode, start, end, _ in sorted(locks["held"], key=lambda e: e[5] - e[6])[:20]:
    print(f"HELD {clock(start)} {end - start:.3f}s {relation} {mode} during {during(start, end)}")
strong = [e for e in locks["held"] if e[4] in ("AccessExclusiveLock", "ShareRowExclusiveLock", "ShareLock", "ExclusiveLock")]
for pid, user, transaction, relation, mode, start, end, _ in sorted(strong, key=lambda e: e[5] - e[6])[:15]:
    print(f"HELD_STRONG {clock(start)} {end - start:.3f}s {relation} {mode} during {during(start, end)}")
for pid, user, transaction, relation, mode, start, end, blockers in sorted(locks["waits"], key=lambda e: e[5] - e[6])[:15]:
    print(f"WAIT {clock(start)} {end - start:.3f}s {user} {relation} {mode} blocked by {blockers} during {during(start, end)}")
print(f"TRAFFIC_{'FAIL' if bad or not calls else 'PASS'} {title}: {len(calls)} requests, {bad} failed")
sys.exit(1 if bad or not calls else 0)
