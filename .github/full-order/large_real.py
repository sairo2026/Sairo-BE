import csv
import hashlib
import http.client
import io
import json
import os
import random
import string
import sys
import threading
import time
import types
import zipfile

signed_in = types.ModuleType("signed_in")
with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "signed_in.py"), encoding="utf-8") as source:
    exec(source.read().rsplit("\n{", 1)[0], signed_in.__dict__)

PART = 3 * 1024 * 1024
LETTERS = string.ascii_letters
good = True


def check(name, seen, wanted=True):
    global good
    good = good and seen == wanted
    print(f"{'CHECK_PASS' if seen == wanted else 'CHECK_FAIL'} large files for real, {name}: {seen}" + ("" if seen == wanted else f", expected {wanted}"), flush=True)
    return seen == wanted


class Member(signed_in.Person):
    def __init__(self):
        super().__init__("large files", "L", "owner@boundary.invalid", 1, open(os.devnull, "w"), threading.Lock())

    def ask(self, method, path, body=None, version=None, kind="application/json"):
        cookies = self.values()
        headers = {"Cookie": "; ".join(f"{k}={v}" for k, v in cookies.items())}
        if body is not None:
            headers["Content-Type"] = kind
            if kind == "application/json":
                body = json.dumps(body).encode()
        if version is not None:
            headers["If-Match"] = str(version)
        if method != "GET":
            headers["X-XSRF-TOKEN"] = cookies.get("XSRF-TOKEN", "")
        connection = http.client.HTTPConnection("127.0.0.1", 8088, timeout=120)
        begun = time.monotonic()
        try:
            connection.request(method, path, body, headers)
            answer = connection.getresponse()
            for name, value in answer.getheaders():
                if name.lower() == "set-cookie":
                    self.take(value)
            raw, wait = answer.read(), answer.getheader("Retry-After")
        finally:
            connection.close()
        data = json.loads(raw) if raw and "json" in (answer.getheader("Content-Type") or "") else {}
        if answer.status >= 400:
            print(f"  {method} {path} {answer.status} {json.dumps(data, ensure_ascii=False)[:400]}", flush=True)
        return answer.status, data, time.monotonic() - begun, wait


def words(chance, size):
    return "".join(chance.choices(LETTERS, k=size))


def customers(name, rows, seed):
    chance, text = random.Random(seed), io.StringIO()
    out = csv.writer(text)
    out.writerow(["고객명", "연락처", "고객메모"])
    for row in range(rows):
        out.writerow([f"{name}-{row:05d}", f"010{seed}{row:06d}", words(chance, 1700)])
    return text.getvalue().encode("utf-8-sig")


def properties(name, rows, seed, places=8):
    chance, shared, lines = random.Random(seed), [], []
    numbers = [f"참고{i:02d}" for i in range(20)]

    def text(ref, value):
        shared.append(value)
        return f'<c r="{ref}" t="s"><v>{len(shared) - 1}</v></c>'

    column = lambda i: LETTERS[26 + i]
    head = ["매물명", "매물메모", *numbers]
    lines.append('<row r="1">' + "".join(text(f"{column(i)}1", value) for i, value in enumerate(head)) + "</row>")
    for row in range(rows):
        at = row + 2
        cells = text(f"A{at}", f"{name}-{row:05d}") + text(f"B{at}", words(chance, 1610))
        cells += "".join(f'<c r="{column(i + 2)}{at}"><v>{chance.random():.{places}f}</v></c>' for i in range(20))
        lines.append(f'<row r="{at}">{cells}</row>')
    top = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n'
    main, rel = "http://schemas.openxmlformats.org/spreadsheetml/2006/main", "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    pack, kind = "http://schemas.openxmlformats.org/package/2006", "application/vnd.openxmlformats-officedocument.spreadsheetml"
    body = io.BytesIO()
    with zipfile.ZipFile(body, "w", zipfile.ZIP_DEFLATED) as book:
        book.writestr("[Content_Types].xml", f'{top}<Types xmlns="{pack}/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="{kind}.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="{kind}.worksheet+xml"/><Override PartName="/xl/styles.xml" ContentType="{kind}.styles+xml"/><Override PartName="/xl/sharedStrings.xml" ContentType="{kind}.sharedStrings+xml"/></Types>')
        book.writestr("_rels/.rels", f'{top}<Relationships xmlns="{pack}/relationships"><Relationship Id="rId1" Type="{rel}/officeDocument" Target="xl/workbook.xml"/></Relationships>')
        book.writestr("xl/workbook.xml", f'{top}<workbook xmlns="{main}" xmlns:r="{rel}"><sheets><sheet name="목록" sheetId="1" r:id="rId1"/></sheets></workbook>')
        book.writestr("xl/_rels/workbook.xml.rels", f'{top}<Relationships xmlns="{pack}/relationships"><Relationship Id="rId1" Type="{rel}/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="{rel}/styles" Target="styles.xml"/><Relationship Id="rId3" Type="{rel}/sharedStrings" Target="sharedStrings.xml"/></Relationships>')
        book.writestr("xl/styles.xml", f'{top}<styleSheet xmlns="{main}"><fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/></cellXfs></styleSheet>')
        book.writestr("xl/sharedStrings.xml", f'{top}<sst xmlns="{main}" count="{len(shared)}" uniqueCount="{len(shared)}">' + "".join(f"<si><t>{value}</t></si>" for value in shared) + "</sst>")
        book.writestr("xl/worksheets/sheet1.xml", f'{top}<worksheet xmlns="{main}"><sheetData>{"".join(lines)}</sheetData></worksheet>')
        sizes = [item.file_size for item in book.infolist()]
    print(f"  {name}.xlsx: largest inner file {max(sizes)} bytes, all inner files {sum(sizes)} bytes")
    return body.getvalue()


def plain(name, rows, seed):
    text = io.StringIO()
    out = csv.writer(text)
    out.writerow(["고객명", "연락처", "고객메모"])
    for row in range(rows):
        out.writerow([f"{name}-{row:06d}", f"010{seed}{row:06d}", f"합성 {seed}"])
    return text.getvalue().encode("utf-8-sig")


FILES = {"long": ("CUSTOMER", "긴고객", int(os.environ.get("LONG_ROWS", "0")), 44, plain, ".csv"), "csv": ("CUSTOMER", "큰고객", 12000, 41, customers, ".csv"), "xlsx": ("PROPERTY", "큰매물", int(os.environ.get("XLSX_ROWS", "12000")), 42, properties, ".xlsx"), "later": ("CUSTOMER", "이어고객", 6500, 43, customers, ".csv")}


def made(key):
    kind, name, rows, seed, build, ending = FILES[key]
    content = build(name, rows, seed)
    return kind, name + ending, rows, content


def first_error(member, batch, name):
    shown = member.ask("GET", f"/api/import-batches/{batch}/preview?page=0&size=25")[1]
    found = [item for row in shown.get("rows") or [] for item in row.get("warnings") or [] if item.get("severity") == "ERROR"]
    print(f"  {name}: first error {json.dumps({key: found[0].get(key) for key in ('code', 'field', 'message')}, ensure_ascii=False) if found else 'none on the first page'}", flush=True)
    return sorted({item["code"] for item in found})


def small(stage):
    member = Member()
    check(f"login, {stage}", member.login())
    for places, wanted in ((8, [200, 0, []]), (12, [0, 200, ["EXTRA_INFO_SENSITIVE"]])):
        name, edge = f"작은매물{places}.xlsx", "synthetic" + words(random.Random(places), 20)
        content = properties(f"작은매물{places}", 200, 45, places)
        check(f"{name}, {stage}: below 4MB", len(content) < 4 * 1024 * 1024)
        body = b""
        for head, value in ((f'name="targetType"', b"PROPERTY"), (f'name="file"; filename="small{places}.xlsx"\r\nContent-Type: application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', content)):
            body += f"--{edge}\r\nContent-Disposition: form-data; {head}\r\n\r\n".encode() + value + b"\r\n"
        status, batch, _, _ = member.ask("POST", "/api/import-batches", body + f"--{edge}--\r\n".encode(), kind=f"multipart/form-data; boundary={edge}")
        if not check(f"{name}, {stage}: sent in one request", status in (200, 201, 202)):
            continue
        one = f"/api/import-batches/{batch['batchId']}"
        told = member.ask("GET", one + "/mapping-suggestion")[1]
        picked = [{"sourceColumn": item["sourceColumn"], "targetField": item["targetField"]} for item in told.get("suggestedMappings") or []]
        version = member.ask("GET", one)[1].get("version")
        check(f"{name}, {stage}: columns", member.ask("PUT", one + "/mapping", {"mappings": picked, "sourceSystem": "합성"}, version)[0], 200)
        status, shown, _, _ = member.ask("GET", one + "/preview?page=0&size=25")
        seen = shown.get("summary") or {}
        check(f"{name}, {stage}: rows that would be made, rows with an error, codes", [seen.get("newCount"), seen.get("errorRowCount"), first_error(member, batch["batchId"], f"{name}, {stage}")], wanted)


def begin(member, key):
    kind, name, rows, content = made(key)
    print(f"  {name}: {len(content)} bytes, {rows} rows", flush=True)
    status, upload, _, _ = member.ask("POST", "/api/import-uploads", {"fileName": name, "size": len(content), "sha256": hashlib.sha256(content).hexdigest(), "targetType": kind})
    check(f"{name}: started", status, 201)
    return upload, content, rows, name


def send(member, upload, content, indexes, name):
    slowest, begun, wrong = 0, time.monotonic(), []
    for index in indexes:
        status, _, took, _ = member.ask("PUT", f"/api/import-uploads/{upload['uploadId']}/parts/{index}", content[index * PART:(index + 1) * PART], kind="application/octet-stream")
        slowest = max(slowest, took)
        if status != 204:
            wrong.append((index, status))
    print(f"  {name}: parts {list(indexes)} in {time.monotonic() - begun:.1f}s, slowest {slowest:.2f}s", flush=True)
    return check(f"{name}: parts not taken", wrong, [])


def finish(member, upload, rows, name):
    if prepare(member, upload, rows, name) and execute(member, upload, name):
        wait_end(member, upload, rows, name)


def prepare(member, upload, rows, name):
    begun = time.monotonic()
    path = f"/api/import-uploads/{upload['uploadId']}"
    status, seen, _, _ = member.ask("POST", path + "/complete", {})
    check(f"{name}: dividing accepted", status, 200)
    while time.monotonic() - begun < 600:
        status, seen, _, _ = member.ask("GET", path)
        if status != 200 or seen.get("status") in ("COMPLETED", "FAILED", "CANCELLED"):
            break
        time.sleep(1)
    print(f"  {name}: divided in {time.monotonic() - begun:.1f}s into {seen.get('createdFiles')} files, {seen.get('failureCode')}", flush=True)
    if not check(f"{name}: divided, rows", [seen.get("status"), seen.get("totalRows"), seen.get("createdRows")], ["COMPLETED", rows, rows]):
        return False
    session = f"/api/import-sessions/{upload['sessionId']}"
    files = lambda: [item["batch"] for item in member.ask("GET", session)[1].get("files") or []]
    first = files()
    check(f"{name}: files in the group", len(first), seen["createdFiles"])
    one = f"/api/import-batches/{first[0]['batchId']}"
    status, told, took, _ = member.ask("GET", one + "/mapping-suggestion")
    picked = [{"sourceColumn": item["sourceColumn"], "targetField": item["targetField"]} for item in told.get("suggestedMappings") or []]
    print(f"  {name}: columns {json.dumps(picked, ensure_ascii=False)}", flush=True)
    status, _, _, _ = member.ask("PUT", one + "/mapping", {"mappings": picked, "sourceSystem": "합성"}, first[0]["version"])
    check(f"{name}: columns of the first file", status, 200)
    status, put, _, _ = member.ask("POST", session + "/mapping", {"batchId": first[0]["batchId"]})
    check(f"{name}: columns of the other files", [status, len(put.get("applied") or []), put.get("skipped")], [200, len(first) - 1, []])
    fresh, errors, busy, slowest, told_error = 0, 0, 0, 0, False
    for batch in files():
        for _ in range(20):
            status, shown, took, wait = member.ask("GET", f"/api/import-batches/{batch['batchId']}/preview?page=0&size=25")
            slowest = max(slowest, took)
            if status != 429:
                break
            busy += 1
            time.sleep(int(wait or 5))
        if not check(f"{name}: preview of one file", status, 200):
            return False
        fresh, errors = fresh + shown["summary"]["newCount"], errors + shown["summary"]["errorRowCount"]
        if errors and not told_error:
            first_error(member, batch["batchId"], name)
            told_error = True
    print(f"  {name}: slowest preview {slowest:.1f}s, asked to wait {busy} times", flush=True)
    check(f"{name}: rows that would be made and rows with an error", [fresh, errors], [rows, 0])
    return good


def execute(member, upload, name):
    session = f"/api/import-sessions/{upload['sessionId']}"
    files = [item["batch"] for item in member.ask("GET", session)[1].get("files") or []]
    status, _, _, _ = member.ask("POST", session + "/execute", {"managingMembershipId": 1, "files": [{"batchId": item["batchId"], "version": item["version"]} for item in files]})
    return check(f"{name}: run accepted", status in (200, 201, 202))


def wait_end(member, upload, rows, name, most=2400):
    begun, session = time.monotonic(), f"/api/import-sessions/{upload['sessionId']}"
    while time.monotonic() - begun < most:
        status, run, _, _ = member.ask("GET", session)
        if status == 200 and run["status"] == "IDLE":
            break
        time.sleep(3)
    took, total = time.monotonic() - begun, run.get("summary") or {}
    print(f"  {name}: run {took:.0f}s, {rows / took:.0f} rows a second, {json.dumps(total)}", flush=True)
    for batch in [item["batch"] for item in run.get("files") or []] if total.get("failedRows") else []:
        failed = member.ask("GET", f"/api/import-batches/{batch['batchId']}/rows?outcome=FAILED&page=0&size=25")[1].get("rows") or []
        if failed:
            print(f"  {name}: first row not saved, line {failed[0].get('rowNumber')}: {json.dumps([{key: item.get(key) for key in ('code', 'field', 'message')} for item in failed[0].get('issues') or []], ensure_ascii=False)}", flush=True)
            break
    check(f"{name}: saved, failed and skipped rows", [run.get("status"), run.get("stoppedReason"), total.get("succeededRows"), total.get("failedRows"), total.get("skippedRows")], ["IDLE", None, rows, 0, 0])


def whole(key):
    member = Member()
    check("login", member.login())
    upload, content, rows, name = begin(member, key)
    if good and send(member, upload, content, range(upload["partCount"]), name):
        finish(member, upload, rows, name)


def half(state):
    member = Member()
    check("login", member.login())
    upload, content, rows, name = begin(member, "later")
    if good:
        check("parts of the file that is left half done", upload["partCount"] >= 4)
        send(member, upload, content, [0, 2], name)
        json.dump(upload, open(state, "w"))


def kept(state, stage):
    member, upload = Member(), json.load(open(state))
    check(f"login, {stage}", member.login())
    status, seen, _, _ = member.ask("GET", f"/api/import-uploads/{upload['uploadId']}")
    check(f"the half sent file, {stage}", [status, seen.get("status"), seen.get("receivedParts")], [200, "UPLOADING", [0, 2]])
    return member, upload


def off(state):
    member, upload = kept(state, "with large files off")
    content = made("later")[3]
    status = member.ask("PUT", f"/api/import-uploads/{upload['uploadId']}/parts/1", content[PART:2 * PART], kind="application/octet-stream")[0]
    check("a part sent while large files are off", status, 404)
    check("dividing asked while large files are off", member.ask("POST", f"/api/import-uploads/{upload['uploadId']}/complete", {})[0], 404)
    check("a new upload while large files are off", member.ask("POST", "/api/import-uploads", {"fileName": "새.csv", "size": 10, "sha256": "0" * 64, "targetType": "CUSTOMER"})[0], 404)


def again(state):
    member, upload = kept(state, "with large files on again")
    content, rows, name = made("later")[3], FILES["later"][2], "이어고객.csv"
    left = [index for index in range(upload["partCount"]) if index not in (0, 2)]
    if send(member, upload, content, left, name):
        finish(member, upload, rows, name)


def start(state):
    member = Member()
    check("login", member.login())
    upload, content, rows, name = begin(member, "long")
    if good and send(member, upload, content, range(upload["partCount"]), name) and prepare(member, upload, rows, name) and execute(member, upload, name):
        json.dump(upload, open(state, "w"))


def end(state):
    member, upload = Member(), json.load(open(state))
    check("login", member.login())
    wait_end(member, upload, FILES["long"][2], "긴고객.csv", 4800)


{"small": small, "start": start, "end": end, "whole": whole, "half": half, "off": off, "again": again}[sys.argv[1]](*sys.argv[2:])
sys.exit(0 if good else 1)
