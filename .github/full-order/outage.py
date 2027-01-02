import sys
from datetime import datetime, timedelta, timezone
probe, label, begin, started, end = sys.argv[1], sys.argv[2], *map(float, sys.argv[3:6])
clock = lambda t: datetime.fromtimestamp(t, timezone(timedelta(hours=9))).strftime("%H:%M:%S.%f")[:-4]
rows = [line.split() for line in open(probe) if line.count(" ") == 2]
for path, who in (("/api/me", "member"), ("/api/ops/me", "operator")):
    some = [(float(t), code) for t, p, code in rows if p == path and begin - 1 <= float(t) <= end]
    wrong = [t for t, code in some if code != "401"]
    if not wrong:
        print(f"  {label}: {who} 0 of {len(some)} requests without 401")
        continue
    back = [t for t, code in some if t > wrong[-1]]
    until = back[0] if back else None
    line = f"  {label}: {who} {len(wrong)} of {len(some)} requests without 401, {sorted({c for t, c in some if c != '401'})}, from {clock(wrong[0])} "
    line += f"to {clock(until)}, {until - wrong[0]:.1f}s" if until else "and not back"
    if until and started:
        line += f", back {until - started:.1f}s after the command started" if until > started else ", back before the command started"
    print(line)
