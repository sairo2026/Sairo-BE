"""사무소가 선택한 폴더의 스캔 작업을 로컬에서 접수하고 페이지별 검수 자료를 만든다."""
from collections import Counter
from contextlib import closing, contextmanager, suppress
import argparse
import atexit
import hashlib
import json
import os
import re
import queue
import threading
import shutil
import sqlite3
import stat
import subprocess
import sys
import tempfile
import time
import warnings
from pathlib import Path

from PIL import Image, ImageFilter, ImageOps, ImageStat
from pypdf import PdfReader

MAX_FILE_BYTES = 80 * 1024**2
MAX_PAGE_COUNT = 1000
MAX_PAGE_CHARACTERS = 60_000
OCR_MAX_DIMENSION = 2400
MAX_DOCUMENT_REVIEW_CHARACTERS = 20_000_000
IMAGE_TYPES = {".jpg", ".jpeg", ".png", ".tif", ".tiff"}
INPUT_TYPES = IMAGE_TYPES | {".pdf", ".csv", ".xls", ".xlsx"}
Image.MAX_IMAGE_PIXELS = 25_000_000
warnings.filterwarnings("error", category=Image.DecompressionBombWarning)


class WorkspaceLockError(ValueError):
    pass


def linked_file(info):
    return (
        stat.S_ISLNK(info.st_mode)
        or bool(getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)
        or (stat.S_ISREG(info.st_mode) and info.st_nlink != 1)
    )


def check_workspace_file(path):
    try:
        info = path.lstat()
    except FileNotFoundError:
        return
    if linked_file(info) or not stat.S_ISREG(info.st_mode):
        raise WorkspaceLockError(f"작업 폴더의 {path.name} 항목은 독립된 일반 파일이어야 합니다.")


def initialize(database):
    if not database.parent.is_dir():
        raise ValueError("작업 DB의 기존 상위 폴더를 지정하세요.")
    for suffix in ("", "-journal", "-wal", "-shm"):
        check_workspace_file(database.with_name(database.name + suffix))
    conn = sqlite3.connect(database, timeout=5)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS document (
            digest TEXT PRIMARY KEY, format TEXT NOT NULL, state TEXT NOT NULL,
            error TEXT, engine TEXT NOT NULL, updated_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS source (
            name TEXT PRIMARY KEY, digest TEXT NOT NULL REFERENCES document(digest)
        );
        CREATE TABLE IF NOT EXISTS page (
            document_digest TEXT NOT NULL REFERENCES document(digest),
            number INTEGER NOT NULL, content_hash TEXT, state TEXT NOT NULL,
            flags TEXT NOT NULL, content TEXT NOT NULL,
            PRIMARY KEY(document_digest, number)
        );
        CREATE TABLE IF NOT EXISTS page_checkpoint (
            document_digest TEXT NOT NULL, engine TEXT NOT NULL, scope TEXT NOT NULL,
            number INTEGER NOT NULL, content_hash TEXT, state TEXT NOT NULL,
            flags TEXT NOT NULL, content TEXT NOT NULL,
            PRIMARY KEY(document_digest, engine, scope, number)
        );
    """)
    return conn


def file_info(path):
    info = path.stat()
    return info.st_size, info.st_mtime_ns


@contextmanager
def lock_workspace(work):
    lock = work / ".intake.lock"
    check_workspace_file(lock)
    with lock.open("a+b") as handle:
        try:
            if os.name == "nt":
                import msvcrt

                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl

                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as error:
            raise WorkspaceLockError("이 작업 폴더를 다른 실행에서 사용 중이거나 잠글 수 없습니다.") from error
        try:
            yield
        finally:
            if os.name == "nt":
                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(handle, fcntl.LOCK_UN)


def file_digest(path):
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def image_review(image):
    oriented = ImageOps.exif_transpose(image)
    oriented.thumbnail((OCR_MAX_DIMENSION, OCR_MAX_DIMENSION))
    gray = oriented.convert("L")
    inner = gray.crop((2, 2, gray.width - 2, gray.height - 2)) if min(gray.size) > 4 else gray
    edges = inner.filter(ImageFilter.Kernel(
        (3, 3), (0, 1, 0, 1, -4, 1, 0, 1, 0), scale=1, offset=128
    ))
    if min(edges.size) > 2:
        edges = edges.crop((1, 1, edges.width - 1, edges.height - 1))
    flags = []
    contrast = ImageStat.Stat(inner).stddev[0]
    if contrast < 8:
        flags.append("LOW_CONTRAST")
    if ImageStat.Stat(edges).stddev[0] < 0.16 * max(1, contrast):
        flags.append("POSSIBLE_BLUR")
    image_hash = hashlib.sha256(f"{gray.size}".encode("ascii") + gray.tobytes()).hexdigest()
    return oriented, image_hash, flags



class OcrEngineError(Exception):
    def __init__(self, flag):
        self.flag = flag


class OcrProcess:
    def __init__(self, command):
        self.responses = queue.Queue()
        self.process = subprocess.Popen(
            command,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            text=True, encoding="utf-8", errors="strict", bufsize=1)
        threading.Thread(target=self.read_responses, daemon=True).start()

    def read_responses(self):
        try:
            for line in self.process.stdout:
                self.responses.put(line)
        finally:
            self.responses.put(None)

    def read(self):
        try:
            output = self.responses.get(timeout=25)
        except queue.Empty as error:
            raise subprocess.TimeoutExpired("local-ocr", 25) from error
        if output is None:
            raise OcrEngineError("OCR_PROCESS_EXITED")
        result = json.loads(output)
        if not isinstance(result, dict):
            raise OcrEngineError("OCR_INVALID_RESPONSE")
        return result

    def close(self):
        with suppress(OSError):
            self.process.stdin.close()
        try:
            self.process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=2)
        self.process.stdout.close()


_ocr_workers = {}
_rapid_model_directory = None


@atexit.register
def close_ocr():
    while _ocr_workers:
        _, worker = _ocr_workers.popitem()
        worker.close()


def windows_ocr(image_path):
    adapter = Path(__file__).with_name("windows_ocr.ps1")
    powershell = Path(os.environ.get("SystemRoot", "C:/Windows")) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    return local_ocr(image_path, "windows-ko", [
        str(powershell), "-NoLogo", "-NoProfile", "-NonInteractive", "-File", str(adapter), "-Server"])


def rapid_ocr(image_path):
    if _rapid_model_directory is None:
        raise OcrEngineError("OCR_LOCAL_MODELS_MISSING")
    adapter = Path(__file__).with_name("rapid_ocr.py")
    return local_ocr(image_path, "rapid-ko", [
        sys.executable, "-u", str(adapter), str(_rapid_model_directory)])


def handwriting_ocr(image_path):
    adapter = Path(__file__).with_name("rapid_ocr.py")
    return local_ocr(image_path, "handwriting-line", [
        sys.executable, "-u", str(adapter), str(_rapid_model_directory), "--handwriting-line"])


def local_ocr(image_path, engine, command):
    worker = _ocr_workers.get(engine)
    try:
        if worker is None:
            worker = _ocr_workers[engine] = OcrProcess(command)
            startup = worker.read()
            if startup.get("error") in {
                "OCR_KOREAN_LANGUAGE_MISSING", "OCR_LOCAL_MODELS_MISSING",
                "OCR_LOCAL_MODEL_CHECKSUM", "OCR_LOCAL_DEPENDENCIES_MISSING"
            }:
                raise OcrEngineError(startup["error"])
            if startup != {"ready": True}:
                raise OcrEngineError("OCR_PROCESS_START_FAILED")
        worker.process.stdin.write(json.dumps(str(image_path), ensure_ascii=True) + "\n")
        worker.process.stdin.flush()
        response = worker.read()
    except (OSError, ValueError, subprocess.SubprocessError, OcrEngineError):
        worker = _ocr_workers.pop(engine, None)
        if worker is not None:
            worker.close()
        raise
    lines = response.get("lines")
    if not isinstance(lines, list):
        raise OcrEngineError("OCR_ENGINE_FAILED")
    return lines


def image_result(image, directory, engine):
    upright, image_hash, flags = image_review(image)
    if engine == "none":
        return image_hash, "OCR_REQUIRED", flags, {}
    image_path = None
    try:
        descriptor, scratch_name = tempfile.mkstemp(prefix="ocr-", suffix=".png", dir=directory)
        image_path = Path(scratch_name)
        with os.fdopen(descriptor, "wb") as scratch_file:
            upright.convert("RGB").save(scratch_file, format="PNG")
        recognize = {"windows-ko": windows_ocr, "rapid-ko": rapid_ocr}[engine]
        lines = recognize(image_path)
    except OcrEngineError as error:
        return image_hash, "OCR_FAILED", [*flags, error.flag], {}
    except subprocess.TimeoutExpired:
        return image_hash, "OCR_FAILED", [*flags, "OCR_TIMEOUT"], {}
    except (OSError, ValueError):
        return image_hash, "OCR_FAILED", [*flags, "OCR_INPUT_OR_OUTPUT_FAILED"], {}
    finally:
        if image_path is not None:
            image_path.unlink(missing_ok=True)
    if not lines:
        return image_hash, "UNREADABLE", flags, {}
    content = {"engine": engine, "confidence": None,
               "image_width": upright.width, "image_height": upright.height, "lines": lines}
    if len(json.dumps(content, ensure_ascii=False)) > MAX_PAGE_CHARACTERS:
        return image_hash, "UNREADABLE", [*flags, "OUTPUT_LIMIT"], {}
    return image_hash, "REVIEW_REQUIRED", flags, content


def render_pdf_page(path, number, output):
    renderer = shutil.which("pdftoppm")
    if renderer is None:
        raise OcrEngineError("PDF_RENDERER_UNAVAILABLE")
    renderer = Path(renderer).resolve(strict=True)
    subprocess.run(
        [str(renderer), "-f", str(number), "-l", str(number), "-scale-to",
         str(OCR_MAX_DIMENSION), "-png", "-singlefile", str(path), str(output.with_suffix(""))],
        capture_output=True, timeout=25, check=True,
    )


def scanned_pdf_page(path, number, directory, engine):
    if engine == "none":
        return None, "OCR_REQUIRED", [], {}
    output = directory / f"page-{number}.png"
    try:
        render_pdf_page(path, number, output)
        with Image.open(output) as rendered:
            return image_result(rendered, directory, engine)
    except OcrEngineError as error:
        return None, "OCR_FAILED", [error.flag], {}
    except (subprocess.SubprocessError, OSError, ValueError, Image.DecompressionBombError,
            Image.DecompressionBombWarning):
        return None, "OCR_FAILED", ["RASTERIZATION_FAILED"], {}
    finally:
        output.unlink(missing_ok=True)


def pages(path, engine, directory, selected):
    suffix = path.suffix.lower()
    if suffix == ".pdf":
        with path.open("rb") as document:
            pdf = PdfReader(document, strict=True)
            if pdf.is_encrypted and not pdf.decrypt(""):
                raise ValueError("PDF 비밀번호 필요")
            if not 1 <= len(pdf.pages) <= MAX_PAGE_COUNT:
                raise ValueError("PDF 페이지 한도")
            for number, page in enumerate(pdf.pages, 1):
                if selected is not None and number not in selected:
                    continue
                text = page.extract_text().strip()
                if len(text) > MAX_PAGE_CHARACTERS:
                    yield number, None, "UNREADABLE", ["OUTPUT_LIMIT"], {}
                elif text and not len(page.images):
                    yield number, None, "REVIEW_REQUIRED", [], {"engine": "pdf-text", "text": text}
                else:
                    image_hash, state, flags, content = scanned_pdf_page(path, number, directory, engine)
                    if text:
                        flags.append("IMAGE_WITH_TEXT_LAYER")
                        content["pdf_text_layer"] = text
                    yield number, image_hash, state, flags, content
    elif suffix in IMAGE_TYPES:
        with Image.open(path, formats=["JPEG", "PNG", "TIFF"]) as source:
            page_count = getattr(source, "n_frames", 1)
            if not 1 <= page_count <= MAX_PAGE_COUNT:
                raise ValueError("이미지 페이지 한도")
            for number in range(1, page_count + 1):
                if selected is not None and number not in selected:
                    continue
                source.seek(number - 1)
                yield number, *image_result(source, directory, engine)


def consume(conn, path, engine, scratch_root, retry_failed=False):
    before = file_info(path)
    if before[0] == 0 or before[0] > MAX_FILE_BYTES:
        return "FILE_SIZE"
    digest = file_digest(path)
    existing = conn.execute("SELECT state,engine FROM document WHERE digest=?", (digest,)).fetchone()
    selected = None
    refresh = existing is None or (existing["state"] == "FAILED" and retry_failed) or (
        engine != "none" and existing["engine"] != engine
    )
    if not refresh and retry_failed and engine != "none":
        selected = {row[0] for row in conn.execute(
            "SELECT number FROM page WHERE document_digest=? AND state='OCR_FAILED'", (digest,)
        )}
        refresh = bool(selected)
    if not refresh:
        if before != file_info(path):
            return "STILL_WRITING"
        with conn:
            conn.execute("INSERT OR REPLACE INTO source VALUES (?,?)", (path.name, digest))
        return "KNOWN"
    suffix = path.suffix.lower()
    scope = f"v1:{suffix}:full"
    if selected is not None:
        selected_numbers = ",".join(str(number) for number in sorted(selected))
        selection_hash = hashlib.sha256(selected_numbers.encode("ascii")).hexdigest()
        scope = f"v1:{suffix}:retry:{selection_hash}"
    checkpoint_key = (digest, engine, scope)
    state, error = "TABULAR_CANDIDATE", None
    if suffix == ".pdf" or suffix in IMAGE_TYPES:
        try:
            with tempfile.TemporaryDirectory(prefix="page-", dir=scratch_root) as temp:
                directory = Path(temp)
                snapshot = directory / f"source{suffix}"
                shutil.copyfile(path, snapshot)
                if digest != file_digest(snapshot):
                    return "STILL_WRITING"
                checkpoints = conn.execute(
                    """SELECT number, length(content) FROM page_checkpoint
                       WHERE document_digest=? AND engine=? AND scope=?""", checkpoint_key,
                ).fetchall()
                completed = {row[0] for row in checkpoints}
                review_size = sum(row[1] for row in checkpoints)
                pending = selected
                if completed:
                    wanted = selected if selected is not None else range(1, MAX_PAGE_COUNT + 1)
                    pending = set(wanted) - completed
                for number, page_hash, page_state, flags, content in pages(snapshot, engine, directory, pending):
                    encoded_content = json.dumps(content, ensure_ascii=False)
                    review_size += len(encoded_content)
                    if review_size > MAX_DOCUMENT_REVIEW_CHARACTERS:
                        raise ValueError("문서별 검수 자료 한도")
                    with conn:
                        conn.execute(
                            "INSERT OR IGNORE INTO page_checkpoint VALUES (?,?,?,?,?,?,?,?)",
                            (*checkpoint_key, number, page_hash, page_state, json.dumps(flags), encoded_content),
                        )
            state = "PAGE_REVIEW"
        except Exception as exc:
            state, error = "FAILED", type(exc).__name__
    try:
        unchanged = before == file_info(path) and digest == file_digest(path)
    except FileNotFoundError:
        unchanged = False
    if not unchanged:
        with conn:
            conn.execute(
                "DELETE FROM page_checkpoint WHERE document_digest=? AND engine=? AND scope=?",
                checkpoint_key,
            )
        return "STILL_WRITING"
    if existing is not None and existing["state"] != "FAILED" and state == "FAILED":
        return "RETRY_FAILED"
    with conn:
        conn.execute(
            """INSERT INTO document VALUES (?,?,?,?,?,?)
               ON CONFLICT(digest) DO UPDATE SET format=excluded.format, state=excluded.state,
                 error=excluded.error, engine=excluded.engine, updated_at=excluded.updated_at""",
            (digest, suffix, state, error, engine, int(time.time())),
        )
        conn.execute("INSERT OR REPLACE INTO source VALUES (?,?)", (path.name, digest))
        if selected is None:
            conn.execute("DELETE FROM page WHERE document_digest=?", (digest,))
        if state == "PAGE_REVIEW":
            conn.execute(
                """INSERT INTO page
                   SELECT document_digest, number, content_hash, state, flags, content
                   FROM page_checkpoint WHERE document_digest=? AND engine=? AND scope=?
                   ON CONFLICT(document_digest,number) DO UPDATE SET content_hash=excluded.content_hash,
                       state=excluded.state,flags=excluded.flags,content=excluded.content""",
                checkpoint_key,
            )
            conn.execute(
                "DELETE FROM page_checkpoint WHERE document_digest=? AND engine=? AND scope=?",
                checkpoint_key,
            )
    return state


def scan_once(conn, source, engine, scratch_root, retry_failed):
    counts, present = Counter(), set()
    for path in sorted(source.iterdir()):
        suffix = path.suffix.lower()
        try:
            info = path.lstat()
            if linked_file(info):
                outcome = "LINK_SKIPPED"
            elif stat.S_ISDIR(info.st_mode):
                outcome = "SUBFOLDER_SKIPPED"
            elif not stat.S_ISREG(info.st_mode) or suffix not in INPUT_TYPES:
                outcome = "UNSUPPORTED_FILE"
            elif time.time_ns() - info.st_mtime_ns < 2_000_000_000:
                outcome = "STILL_WRITING"
            else:
                outcome = consume(conn, path, engine, scratch_root, retry_failed)
                if outcome in {"KNOWN", "PAGE_REVIEW", "TABULAR_CANDIDATE", "FAILED", "RETRY_FAILED"}:
                    present.add(path.name)
        except FileNotFoundError:
            outcome = "STILL_WRITING"
        except sqlite3.OperationalError:
            outcome = "WORKSPACE_WRITE_FAILED"
        except OSError:
            outcome = "UNREADABLE_FILE"
        counts[outcome] += 1
    return dict(counts), present


def summary(conn, expected_pages, present=None):
    rows = conn.execute("""
        SELECT s.name, s.digest, d.state, d.error, count(p.number) AS pages
        FROM source s JOIN document d ON d.digest=s.digest
        LEFT JOIN page p ON p.document_digest=d.digest
        GROUP BY s.name,s.digest,d.state,d.error ORDER BY s.name
    """).fetchall()
    current = [row for row in rows if present is None or row["name"] in present]
    digests = {row["digest"] for row in current}
    states, duplicate_groups = Counter(), Counter()
    flagged = 0
    for page in conn.execute("SELECT document_digest,state,flags,content_hash FROM page"):
        if page["document_digest"] not in digests:
            continue
        states[page["state"]] += 1
        flagged += page["flags"] != "[]"
        if page["content_hash"]:
            duplicate_groups[page["content_hash"]] += 1
    numbers, unavailable = Counter(), set()
    for row in current:
        name = Path(row["name"])
        match = re.fullmatch(r"([0-9]{1,8})", name.stem)
        if name.suffix.lower() not in IMAGE_TYPES or match is None:
            continue
        number = int(match.group(1))
        if row["state"] == "FAILED" or row["pages"] != 1:
            unavailable.add(number)
        else:
            numbers[number] += 1
    report = {"sources": len(current), "historical_source_references": len(rows) - len(current),
              "duplicate_files": len(current) - len(digests),
              "exact_duplicate_page_groups": sum(v > 1 for v in duplicate_groups.values()),
              "document_states": dict(Counter(row["state"] for row in current)),
              "document_errors": dict(Counter(row["error"] for row in current if row["error"])),
              "page_states": dict(states), "total_flags": flagged}
    if expected_pages is not None:
        expected = set(range(1, expected_pages + 1))
        report.update(missing_numbered_images=sorted(expected - numbers.keys()),
                      unavailable_numbered_images=sorted(unavailable),
                      numbered_image_collisions=sorted(n for n, count in numbers.items() if count > 1),
                      numbered_images_out_of_range=sorted((numbers.keys() | unavailable) - expected))
    return report


def export_review(conn, output, present=None):
    records = conn.execute("""
        SELECT s.name,p.document_digest,p.number,p.state,p.flags,p.content
        FROM source s JOIN page p ON p.document_digest=s.digest
        ORDER BY s.name,p.number
    """)
    def items():
        for record in records:
            if present is not None and record["name"] not in present:
                continue
            item = dict(record)
            item["flags"] = json.loads(item["flags"])
            item["content"] = json.loads(item["content"])
            yield item

    write_review(output, items())


def write_review(output, items):
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=output.parent,
                                         prefix=".scan-review-", delete=False) as out:
            temporary = Path(out.name)
            for item in items:
                out.write(json.dumps(item, ensure_ascii=False) + "\n")
        os.link(temporary, output)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def review_line_region(conn, source, work, name, number, box):
    return review_handwriting(conn, source, work, name, number, box)[0]


def review_handwriting(conn, source, work, name, number, box=None, page_regions=()):
    path = source / name
    suffix = path.suffix.lower()
    if Path(name).name != name or suffix not in IMAGE_TYPES | {".pdf"}:
        raise ValueError("기존 스캔 이미지 또는 PDF 파일 이름을 지정하세요.")
    page = conn.execute("""
        SELECT p.document_digest FROM source s JOIN page p ON p.document_digest=s.digest
        WHERE s.name=? AND p.number=?
    """, (name, number)).fetchone()
    info = path.lstat()
    if (page is None or linked_file(info) or not stat.S_ISREG(info.st_mode)
            or not 0 < info.st_size <= MAX_FILE_BYTES):
        raise ValueError("현재 작업 폴더에 접수된 원본 페이지를 지정하세요.")
    digest = page["document_digest"]
    with tempfile.TemporaryDirectory(prefix="line-", dir=work) as temp:
        directory = Path(temp)
        snapshot = directory / f"source{suffix}"
        shutil.copyfile(path, snapshot)
        if file_digest(snapshot) != digest:
            raise ValueError("원본이 변경되었습니다. 현재 원본을 다시 접수하세요.")
        image_path, frame = snapshot, number - 1
        if suffix == ".pdf":
            image_path, frame = directory / "page.png", 0
            render_pdf_page(snapshot, number, image_path)
        with Image.open(image_path, formats=["JPEG", "PNG", "TIFF"]) as image:
            image.seek(frame)
            upright, image_hash, flags = image_review(image)
        engine = "handwriting-line"
        if box is None:
            from handwriting_page import page_lines, selected_region_lines

            engine = "handwriting-page"
            flags = [*flags, "VERIFY_LAYOUT_AND_MISSING_LINES"]
            if page_regions:
                regions = selected_region_lines(upright, page_regions)
                flags.append("MANUALLY_SELECTED_PAGE_REGIONS")
            else:
                try:
                    found = page_lines(upright)
                except ImportError:
                    raise OcrEngineError("OCR_LOCAL_DEPENDENCIES_MISSING") from None
                regions = [(bounds, region, angle, None) for bounds, region, angle in found]
        else:
            x, y, width, height = box
            if (min(x, y) < 0 or min(width, height) < 1
                    or x + width > upright.width or y + height > upright.height):
                raise ValueError("검수 화면의 페이지 픽셀 범위 안에서 한 줄을 선택하세요.")
            regions = [(box, upright.crop((x, y, x + width, y + height)), 0, None)]
        items = []
        remaining = MAX_PAGE_CHARACTERS
        for bounds, region, angle, selected in regions or [(None, None, 0, None)]:
            lines = []
            if region is not None:
                crop = directory / "line.png"
                region.convert("RGB").save(crop)
                lines = handwriting_ocr(crop)
            text = lines[0].get("text") if len(lines) == 1 and isinstance(lines[0], dict) else None
            if not isinstance(text, str) or not text.strip() or len(text) > remaining:
                text = None
            else:
                remaining -= len(text)
            content = {"engine": engine, "image_width": upright.width,
                       "image_height": upright.height, "box": bounds, "text": text}
            if box is None:
                content["deskew_degrees"] = angle
            if selected is not None:
                content["selected_region"] = list(selected)
            items.append({"name": name, "document_digest": digest, "number": number,
                          "content_hash": image_hash, "state": "REVIEW_REQUIRED" if text else "UNREADABLE",
                          "flags": flags, "content": content})
        return items


def main():
    global _rapid_model_directory
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="사용자가 선택한 한 사무소의 스캔 폴더")
    parser.add_argument("--work", type=Path, required=True, help="접근 제한된 별도 기존 작업 폴더")
    parser.add_argument("--ocr", choices=("none", "windows-ko", "rapid-ko"), default="none")
    parser.add_argument("--rapid-model-dir", type=Path, help="검증된 RapidOCR 모델을 보관한 로컬 폴더")
    parser.add_argument("--expected-numbered-images", type=int, choices=range(1, MAX_PAGE_COUNT + 1),
                        metavar="1-1000")
    parser.add_argument("--watch-seconds", type=int, default=0, help="유한 시간 동안 로컬 폴더 확인")
    parser.add_argument("--retry-failed", action="store_true", help="실패 문서와 OCR 실패 페이지만 다시 처리")
    parser.add_argument("--write-review", metavar="FILE.jsonl",
                        help="작업 폴더에 새 원문 검수 파일 작성")
    handwriting = parser.add_mutually_exclusive_group()
    handwriting.add_argument("--line-region", nargs=6, metavar=("FILE", "PAGE", "X", "Y", "WIDTH", "HEIGHT"),
                             help="접수된 원본의 검수 좌표(이미지 최대 2400px, PDF 긴 변 2400px)로 선택한 한 줄을 별도 기록")
    handwriting.add_argument("--handwriting-page", nargs=2, metavar=("FILE", "PAGE"),
                             help="한 열로 작성된 수기 페이지에서 줄 후보를 찾아 원문 대조용으로 기록")
    parser.add_argument("--page-region", action="append", type=int, nargs=4, default=[],
                        metavar=("X", "Y", "WIDTH", "HEIGHT"),
                        help="수기 페이지에서 줄 후보를 찾을 열·구역을 검수 좌표로 지정. 반복해서 지정할 수 있습니다.")
    args = parser.parse_args()
    if args.page_region and not args.handwriting_page:
        parser.error("--page-region에는 --handwriting-page가 필요합니다.")
    handwriting_request = args.line_region or args.handwriting_page
    if handwriting_request and (not args.write_review or args.watch_seconds or args.retry_failed
                                or args.expected_numbered_images or args.ocr != "none"):
        parser.error("영역 재인식에는 새 --write-review가 필요하며 일반 접수 옵션과 함께 쓸 수 없습니다.")
    if args.ocr == "rapid-ko" or handwriting_request:
        if args.rapid_model_dir is None or not args.rapid_model_dir.is_dir():
            parser.error("RapidOCR에는 기존 --rapid-model-dir이 필요합니다.")
        _rapid_model_directory = args.rapid_model_dir.resolve(strict=True)
    if not 0 <= args.watch_seconds <= 3600:
        parser.error("감시 시간은 0~3600초여야 합니다.")
    source, work = args.source.resolve(strict=True), args.work.resolve(strict=True)
    if not source.is_dir() or not work.is_dir() or source == work or source in work.parents or work in source.parents:
        parser.error("서로 독립적인 기존 원본 폴더와 작업 폴더를 지정하세요.")
    sync_roots = [
        Path(location).resolve() for setting in ("OneDrive", "OneDriveCommercial", "OneDriveConsumer")
        if (location := os.environ.get(setting))
    ]
    if any(folder == root or root in folder.parents
           for root in sync_roots for folder in (source, work)):
        parser.error("동기화 위치 밖에 원본과 접근 제한 작업 폴더를 각각 지정하세요.")
    review = None
    if args.write_review:
        name = Path(args.write_review)
        if name.name != args.write_review or name.suffix.lower() != ".jsonl":
            parser.error("검수 파일은 경로 없이 새 .jsonl 파일 이름으로 지정하세요.")
        review = work / name
        if review.exists() or review.is_symlink():
            parser.error("기존 검수 파일 이름은 사용할 수 없습니다.")
    with lock_workspace(work), closing(initialize(work / "intake.sqlite3")) as conn:
        conn.execute("CREATE TABLE IF NOT EXISTS intake_scope (source_root TEXT PRIMARY KEY)")
        existing = conn.execute("SELECT source_root FROM intake_scope").fetchone()
        if existing is not None and existing["source_root"] != os.path.normcase(str(source)):
            parser.error("기존 작업 DB는 다른 원본 폴더에 속합니다.")
        with conn:
            conn.execute("INSERT OR IGNORE INTO intake_scope VALUES (?)", (os.path.normcase(str(source)),))
        if handwriting_request:
            name, page, *coordinates = handwriting_request
            try:
                box = [int(value) for value in coordinates] if coordinates else None
                items = review_handwriting(
                    conn, source, work, name, int(page), box, args.page_region)
            except ValueError as error:
                parser.error(str(error))
            except OcrEngineError as error:
                parser.error(error.flag)
            except ImportError:
                parser.error("OCR_LOCAL_DEPENDENCIES_MISSING")
            except (OSError, EOFError, subprocess.SubprocessError,
                    Image.DecompressionBombError, Image.DecompressionBombWarning):
                parser.error("영역 재인식에 필요한 로컬 원본 또는 작업 파일을 열 수 없습니다.")
            write_review(review, items)
            print(json.dumps({"line_review": items[0]["state"]} if box is not None
                             else {"handwriting_page_review": dict(Counter(item["state"] for item in items))}))
            return
        expires = time.monotonic() + args.watch_seconds
        retry_failed = args.retry_failed
        while True:
            counts, present = scan_once(conn, source, args.ocr, work, retry_failed)
            retry_failed = False
            if time.monotonic() >= expires:
                break
            time.sleep(min(2, max(0, expires - time.monotonic())))
        if review is not None:
            export_review(conn, review, present)
        print(json.dumps({"last_scan": counts, **summary(conn, args.expected_numbered_images, present)},
                         ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except WorkspaceLockError as error:
        raise SystemExit(str(error)) from None
