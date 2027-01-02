import json
import os
import sys
import threading
import types

signed_in = types.ModuleType("signed_in")
with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "signed_in.py"), encoding="utf-8") as source:
    exec(source.read().rsplit("\n{", 1)[0], signed_in.__dict__)

PATHS = {"list": "/api/import-batches", "sessions": "/api/import-sessions", "session": "/api/import-sessions/900001",
         "upload not finished": "/api/import-uploads/900001", "upload finished": "/api/import-uploads/900002"}


def say(name, good):
    print(f"{'CHECK_PASS' if good else 'CHECK_FAIL'} {name}")


def look(output, stage, most):
    with open(os.devnull, "w") as log:
        person = signed_in.Person("large files", "L", "owner@boundary.invalid", 1, log, threading.Lock())
        say(f"large files, {stage}: login", person.login())
        rows, real = [], person.log
        person.log = type("Rows", (), {"write": lambda self, text: rows.append(json.loads(text))})()
        seen = {}
        for name, path in PATHS.items():
            body = person.send(name, "GET", path)
            seen[name] = [rows[-1]["status"], body]
        refused = person.send("finish while off", "POST", PATHS["upload not finished"] + "/complete", {})
        asked = rows[-1]["status"]
        person.log = real
    json.dump(seen, open(output, "w", encoding="utf-8"), ensure_ascii=False)
    print("  answers: " + ", ".join(f"{name} {status}" for name, (status, _) in seen.items()) + f", finishing an upload {asked}")
    say(f"large files, {stage}: no server error", all(0 < status < 500 for status, _ in seen.values()) and 0 < asked < 500)
    told = seen["list"][1] or {}
    if most == "off":
        say(f"large files, {stage}: nothing larger is offered", seen["list"][0] == 200 and told.get("largeUpload") is None)
    elif most != "any":
        say(f"large files, {stage}: {most} bytes are offered", (told.get("largeUpload") or {}).get("maxBytes") == int(most))
    files = json.dumps(told, ensure_ascii=False)
    say(f"large files, {stage}: both divided files are listed", "큰-1.csv" in files and "큰-2.csv" in files)


def same(before, after, stage):
    one, other = (json.load(open(path, encoding="utf-8")) for path in (before, after))
    for name in PATHS:
        equal = one[name] == other[name]
        if name == "list":
            equal = one[name][0] == other[name][0] and [x for x in one[name][1]["items"]] == [x for x in other[name][1]["items"]]
        say(f"large files, {stage}: {name} as before", equal)
        if not equal:
            print("  before " + json.dumps(one[name], ensure_ascii=False)[:600])
            print("  after  " + json.dumps(other[name], ensure_ascii=False)[:600])


{"look": look, "same": same}[sys.argv[1]](*sys.argv[2:])
