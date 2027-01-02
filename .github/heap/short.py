import collections
import re

rows = [line.split() for line in open("/tmp/answers.txt", encoding="utf-8")]
start = int(rows[0][0]) / 1000
print("SHORT 겹침 시작 %.1fs, 마지막 답 %.1fs" % (start, max(int(r[0]) + int(r[1]) for r in rows) / 1000))
buckets = collections.OrderedDict()
for asked, took, status, path in rows:
    key = (int(asked) // 5000 * 5, path)
    buckets.setdefault(key, []).append((int(took), status))
for (second, path), values in buckets.items():
    times = sorted(v[0] for v in values)
    codes = dict(collections.Counter(v[1] for v in values))
    print("SHORT %ds %s %d건 중간 %dms 최대 %dms %s" % (second, path, len(times), times[len(times) // 2], times[-1], codes))
pauses = []
for line in open("/tmp/gc.log", encoding="utf-8", errors="replace"):
    found = re.match(r"\[([0-9.]+)s\].*(Pause \w+).*? (\d+)M->(\d+)M\((\d+)M\) ([0-9.]+)ms", line)
    if found and float(found[1]) >= start:
        pauses.append((float(found[1]), found[2], int(found[4]), float(found[6])))
tight = [p for p in pauses if p[2] >= 608]
print("SHORT 수거 %d회 %.0fms, 전체 수거 %d회, 수거 뒤 608MB 이상이 처음 %s, 마지막 수거 %.1fs" % (
    len(pauses), sum(p[3] for p in pauses), sum("Full" in p[1] for p in pauses), tight[0][0] if tight else "-", pauses[-1][0]))
for p in [p for p in pauses if "Full" in p[1]][:5] + [p for p in pauses if "Full" in p[1]][-10:]:
    print("SHORT 전체 수거 %.1fs %dMB %.0fms" % (p[0], p[2], p[3]))
