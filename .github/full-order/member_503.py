import sys

label, probe = sys.argv[1:3]
rows = [line.split() for line in open(probe) if line.count(" ") == 2]
for path, who in (("/api/me", "member"), ("/api/ops/me", "operator")):
    stretches, since, last, count = [], None, None, 0
    for moment, _, code in (row for row in rows if row[1] == path):
        last = float(moment)
        if code != "401":
            count += 1
            since = last if since is None else since
        elif since is not None:
            stretches.append(last - since)
            since = None
    still = "" if since is None else ", still not answering at the end"
    if since is not None:
        stretches.append(last - since)
    print(f"RESULT {label}: {who} without 401 for {sum(stretches):.1f}s in {len(stretches)} stretches, longest {max(stretches, default=0):.1f}s, {count} requests{still}")
