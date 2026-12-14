import json
from importlib.util import find_spec
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from PIL import Image, ImageDraw, ImageFilter
from pypdf import PdfWriter

import scan_intake as intake
import rapid_ocr


class LocalScanIntakeTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.TemporaryDirectory()
        self.addCleanup(self.root.cleanup)
        self.source = Path(self.root.name) / "source"
        self.work = Path(self.root.name) / "work"
        self.source.mkdir()
        self.work.mkdir()
        self.connection = intake.initialize(self.work / "intake.sqlite3")
        self.addCleanup(self.connection.close)

    def image_file(self, name):
        path = self.source / name
        image = Image.new("RGB", (200, 160), "white")
        drawing = ImageDraw.Draw(image)
        drawing.rectangle((10, 10, 80, 40), fill="black")
        image.save(path)
        return path

    def test_direct_csv_and_exact_file_duplicate_keep_both_sources(self):
        first = self.source / "data.csv"
        first.write_text("주소,금액\n가람로,20000\n", encoding="utf-8")
        self.assertEqual("TABULAR_CANDIDATE", intake.consume(self.connection, first, "none", self.work))
        photo = self.image_file("001.png")
        twin = self.source / "003.png"
        shutil.copyfile(photo, twin)
        self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, photo, "none", self.work))
        self.assertEqual("KNOWN", intake.consume(self.connection, twin, "none", self.work))
        report = intake.summary(self.connection, 3)
        self.assertEqual(3, report["sources"])
        self.assertEqual(1, report["duplicate_files"])
        self.assertEqual([2], report["missing_numbered_images"])
        self.assertEqual({"OCR_REQUIRED": 1}, report["page_states"])

    def test_retry_only_failed_pages_and_review_export_preserves_original_reference(self):
        path = self.image_file("001.png")
        frame = Image.new("RGB", (200, 160), "white")
        drawer = ImageDraw.Draw(frame)
        drawer.rectangle((5, 5, 90, 30), fill="black")
        multi = self.source / "batch.tif"
        with Image.open(path) as first:
            first.save(multi, save_all=True, append_images=[frame])
        result = [{"text": "합성", "words": [{"text": "합성", "box": [5, 5, 20, 10]}]}]
        with patch.object(intake, "windows_ocr", side_effect=[result, ValueError()]):
            self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, multi, "windows-ko", self.work))
        before = intake.summary(self.connection, None)
        self.assertEqual({"REVIEW_REQUIRED": 1, "OCR_FAILED": 1}, before["page_states"])
        with patch.object(intake, "windows_ocr", return_value=result) as recognize:
            intake.consume(self.connection, multi, "windows-ko", self.work, retry_failed=True)
            self.assertEqual(1, recognize.call_count)
        output = self.work / "review.jsonl"
        intake.export_review(self.connection, output)
        rows = [json.loads(s) for s in output.read_text(encoding="utf-8").splitlines()]
        self.assertEqual([1, 2], [row["number"] for row in rows])
        self.assertTrue(all(row["state"] == "REVIEW_REQUIRED" for row in rows))
        self.assertTrue(all(row["name"] == multi.name for row in rows))
        self.assertEqual(rows[0]["document_digest"], rows[1]["document_digest"])
        self.assertIsNone(rows[0]["content"]["confidence"])
        with self.assertRaises(FileExistsError):
            intake.export_review(self.connection, output)

    def test_encrypted_pdf_and_incomplete_scanner_write_do_not_create_page_candidates(self):
        writer = PdfWriter()
        writer.add_blank_page(width=200, height=200)
        writer.encrypt("synthetic-only")
        protected = self.source / "protected.pdf"
        with protected.open("wb") as handle:
            writer.write(handle)
        old = time.time() - 5
        os.utime(protected, (old, old))
        self.image_file("001.png")
        stats, present = intake.scan_once(self.connection, self.source, "none", self.work, False)
        self.assertEqual({"STILL_WRITING": 1, "FAILED": 1}, stats)
        self.assertEqual({}, intake.summary(self.connection, None)["page_states"])

    def test_bad_pdf_does_not_stop_later_uploads_or_disappear_from_summary(self):
        damaged = self.source / "001.pdf"
        damaged.write_bytes(b"%PDF-malformed synthetic")
        later = self.source / "002.png"
        later.write_bytes(b"not an image")
        tabular = self.source / "003.csv"
        tabular.write_text("헤더\\n값\\n", encoding="utf-8")
        unsupported = self.source / "004.heic"
        unsupported.touch()
        (self.source / "nested").mkdir()
        old = time.time() - 5
        for file in (damaged, later, tabular):
            os.utime(file, (old, old))
        with patch.object(intake, "PdfReader", side_effect=KeyError("not a log message")):
            counts, present = intake.scan_once(self.connection, self.source, "none", self.work, False)
        self.assertEqual(2, counts["FAILED"])
        self.assertEqual(1, counts["SUBFOLDER_SKIPPED"])
        self.assertEqual(1, counts["UNSUPPORTED_FILE"])
        report = intake.summary(self.connection, 2, present)
        self.assertEqual({"FAILED": 2, "TABULAR_CANDIDATE": 1}, report["document_states"])
        self.assertEqual([1, 2], report["missing_numbered_images"])
        self.assertEqual([2], report["unavailable_numbered_images"])

    def test_numbered_sources_from_previous_scan_do_not_hide_missing_pages(self):
        first = self.image_file("1.png")
        twin = self.image_file("001.png")
        outside = self.image_file("004.png")
        for image in (first, twin, outside):
            intake.consume(self.connection, image, "none", self.work)
        both = intake.summary(self.connection, 3)
        self.assertEqual([1], both["numbered_image_collisions"])
        self.assertEqual([4], both["numbered_images_out_of_range"])
        latest = intake.summary(self.connection, 3, {outside.name})
        self.assertEqual(2, latest["historical_source_references"])
        self.assertEqual([1, 2, 3], latest["missing_numbered_images"])

    def test_image_with_text_layer_needs_ocr_instead_of_only_a_header(self):
        from types import SimpleNamespace

        page = SimpleNamespace(extract_text=lambda: "page header", images=["scan-image"])
        reader = SimpleNamespace(is_encrypted=False, pages=[page])
        document = self.source / "synthetic.pdf"
        document.touch()
        with patch.object(intake, "PdfReader", return_value=reader) as open_pdf:
            pages = intake.pages(document, "none", self.work, None)
            first = next(pages)
            stream, = open_pdf.call_args.args
            self.assertEqual("rb", stream.mode)
            self.assertFalse(stream.closed)
            entries = [first, *pages]
            self.assertTrue(stream.closed)
        self.assertEqual([(1, None, "OCR_REQUIRED", ["IMAGE_WITH_TEXT_LAYER"],
                           {"pdf_text_layer": "page header"})], entries)

    def test_windows_worker_reuses_one_engine_and_closes_on_timeout(self):
        result = [{"text": "합성", "words": []}]
        runner = Mock()
        runner.read.side_effect = [
            {"ready": True},
            {"lines": result},
            {"lines": result},
            subprocess.TimeoutExpired("local-ocr", 25),
        ]
        path = self.work / "합성.png"
        with patch.object(intake, "OcrProcess", return_value=runner) as start:
            self.assertEqual(result, intake.windows_ocr(path))
            self.assertEqual(result, intake.windows_ocr(path))
            self.assertEqual(1, start.call_count)
            with self.assertRaises(subprocess.TimeoutExpired):
                intake.windows_ocr(path)
            runner.close.assert_called_once()
            self.assertNotIn("windows-ko", intake._ocr_workers)

    def test_blur_heuristic_separates_bounded_synthetic_example(self):
        image = Image.new("RGB", (400, 400), "white")
        ImageDraw.Draw(image).rectangle((35, 35, 170, 55), fill="black")
        sharp = intake.image_review(image)[2]
        blurred = intake.image_review(image.filter(ImageFilter.GaussianBlur(12)))[2]
        self.assertNotIn("POSSIBLE_BLUR", sharp)
        self.assertIn("POSSIBLE_BLUR", blurred)

    def test_ocr_scratch_uses_a_fresh_path_even_after_a_failed_page(self):
        paths = []

        def recognize(path):
            self.assertTrue(path.is_file())
            self.assertNotIn(path, paths)
            with Image.open(path) as scratch:
                self.assertEqual("PNG", scratch.format)
            paths.append(path)
            if len(paths) == 1:
                raise OSError("synthetic read failure")
            return [{"text": "synthetic", "words": []}]

        with Image.open(self.image_file("001.png")) as image:
            with patch.object(intake, "windows_ocr", side_effect=recognize):
                self.assertEqual("OCR_FAILED", intake.image_result(image, self.work, "windows-ko")[1])
                self.assertEqual("REVIEW_REQUIRED", intake.image_result(image, self.work, "windows-ko")[1])
        self.assertEqual(2, len(paths))
        self.assertTrue(all(not path.exists() for path in paths))

    def test_rapid_local_result_retains_line_position_and_requires_review(self):
        result = SimpleNamespace(
            boxes=[[(5, 6), (90, 7), (89, 25), (4, 24)]], txts=["서울"])
        lines = rapid_ocr.read_lines(result)
        with Image.open(self.image_file("001.png")) as image:
            with patch.object(intake, "rapid_ocr", return_value=lines):
                _, status, _, content = intake.image_result(image, self.work, "rapid-ko")
        self.assertEqual("REVIEW_REQUIRED", status)
        self.assertEqual("rapid-ko", content["engine"])
        self.assertEqual(
            [{"text": "서울", "box": [4, 6, 86, 19], "words": []}],
            content["lines"])

    def test_local_worker_round_trips_korean_path_with_cp949_standard_input(self):
        path = self.work / "한글 작업" / "페이지.png"
        worker_code = (
            "import json, sys\n"
            "print(json.dumps({'ready': True}), flush=True)\n"
            "received = json.loads(sys.stdin.readline())\n"
            "print(json.dumps({'lines': [received]}), flush=True)\n"
        )
        self.addCleanup(intake.close_ocr)
        with patch.dict(os.environ, {"PYTHONIOENCODING": "cp949:strict"}):
            lines = intake.local_ocr(path, "test-cp949", [sys.executable, "-u", "-c", worker_code])
        self.assertEqual([str(path)], lines)

    def test_rapid_local_worker_refuses_unverified_model(self):
        (self.work / "ppocrv5-det.onnx").write_bytes(b"unverified test model")
        worker = subprocess.run(
            [sys.executable, str(Path(rapid_ocr.__file__)), str(self.work)],
            capture_output=True, text=True, check=False, timeout=10)
        self.assertEqual(2, worker.returncode)
        self.assertEqual({"error": "OCR_LOCAL_MODEL_CHECKSUM"}, json.loads(worker.stdout))

    def test_line_region_is_review_only_and_tied_to_the_original_page(self):
        path = self.image_file("001.png")
        self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "none", self.work))
        original = self.connection.execute("SELECT * FROM page").fetchone()

        def recognize(crop):
            with Image.open(crop) as image:
                self.assertEqual((70, 30), image.size)
            return [{"text": "시험 문구"}]

        with patch.object(intake, "handwriting_ocr", side_effect=recognize) as worker:
            item = intake.review_line_region(self.connection, self.source, self.work, path.name, 1, [10, 10, 70, 30])
            with self.assertRaises(ValueError):
                intake.review_line_region(self.connection, self.source, self.work, path.name, 1, [190, 10, 70, 30])
            with self.assertRaises(ValueError):
                intake.review_line_region(self.connection, self.source, self.work, path.name, 2, [10, 10, 70, 30])
            worker.assert_called_once()
        self.assertEqual("REVIEW_REQUIRED", item["state"])
        self.assertEqual(original["document_digest"], item["document_digest"])
        self.assertEqual(original["content_hash"], item["content_hash"])
        self.assertEqual([10, 10, 70, 30], item["content"]["box"])
        self.assertEqual(original, self.connection.execute("SELECT * FROM page").fetchone())
        with Image.new("RGB", (200, 160), "white") as replacement:
            replacement.save(path)
        with self.assertRaises(ValueError):
            intake.review_line_region(self.connection, self.source, self.work, path.name, 1, [10, 10, 70, 30])

    @unittest.skipUnless(find_spec("numpy"), "Requires the optional local OCR dependencies")
    def test_handwriting_page_returns_source_bounds_and_requires_review(self):
        path = self.source / "001.png"
        page = Image.new("L", (900, 600), 255)
        draw = ImageDraw.Draw(page)
        draw.line((15, 148, 885, 148), fill=120, width=2)
        for y in (70, 200):
            for x in range(80, 430, 32):
                draw.rectangle((x, y, x + 15, y + 30), outline=35, width=3)
        page.rotate(1.5, resample=Image.Resampling.BICUBIC, fillcolor=255).save(path)
        self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "none", self.work))
        original = self.connection.execute("SELECT * FROM page").fetchone()
        with patch.object(intake, "handwriting_ocr", side_effect=[[{"text": "첫 줄"}], []]):
            items = intake.review_handwriting(self.connection, self.source, self.work, path.name, 1)
        self.assertEqual(["REVIEW_REQUIRED", "UNREADABLE"], [item["state"] for item in items])
        for item, center_y in zip(items, (85, 215), strict=True):
            self.assertEqual(original["content_hash"], item["content_hash"])
            self.assertEqual(original["document_digest"], item["document_digest"])
            self.assertIn("VERIFY_LAYOUT_AND_MISSING_LINES", item["flags"])
            x, y, width, height = item["content"]["box"]
            self.assertTrue(x < 200 < x + width and y < center_y < y + height)
        self.assertEqual(original, self.connection.execute("SELECT * FROM page").fetchone())

    @unittest.skipUnless(find_spec("numpy"), "Requires the optional local OCR dependencies")
    def test_selected_handwriting_columns_preserve_independent_source_coordinates(self):
        path = self.source / "001.png"
        image = Image.new("L", (900, 650), 255)
        draw = ImageDraw.Draw(image)
        for origin in (70, 535):
            for left in range(origin, origin + 240, 30):
                draw.rectangle((left, 95, left + 14, 128), outline=30, width=3)
        image.save(path)
        self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "none", self.work))
        original = self.connection.execute("SELECT * FROM page").fetchone()
        selected = [(30, 45, 350, 190), (485, 45, 330, 190), (30, 330, 350, 190)]
        with patch.object(intake, "handwriting_ocr", side_effect=[[{"text": "왼쪽"}], [{"text": "오른쪽"}]]) as model:
            items = intake.review_handwriting(
                self.connection, self.source, self.work, path.name, 1, page_regions=selected)
        self.assertEqual(2, model.call_count)
        self.assertEqual(["REVIEW_REQUIRED", "REVIEW_REQUIRED", "UNREADABLE"],
                         [item["state"] for item in items])
        for item, region in zip(items, selected, strict=True):
            self.assertIn("MANUALLY_SELECTED_PAGE_REGIONS", item["flags"])
            self.assertEqual(list(region), item["content"]["selected_region"])
            self.assertEqual(original["document_digest"], item["document_digest"])
            self.assertEqual(original["content_hash"], item["content_hash"])
        self.assertLess(items[0]["content"]["box"][0], 380)
        self.assertGreaterEqual(items[1]["content"]["box"][0], 485)
        self.assertIsNone(items[2]["content"]["box"])
        self.assertEqual(original, self.connection.execute("SELECT * FROM page").fetchone())

    def test_overlapping_or_out_of_page_handwriting_regions_do_not_invoke_ocr(self):
        path = self.source / "001.png"
        Image.new("L", (900, 600), 255).save(path)
        self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "none", self.work))
        rejected = [[(10, 10, 300, 200), (200, 80, 250, 140)], [(800, 300, 150, 160)]]
        with patch.object(intake, "handwriting_ocr") as recognize:
            for regions in rejected:
                with self.assertRaises(ValueError):
                    intake.review_handwriting(
                        self.connection, self.source, self.work, path.name, 1, page_regions=regions)
        recognize.assert_not_called()

    @unittest.skipUnless(find_spec("numpy"), "Requires the optional local OCR dependencies")
    def test_no_handwriting_line_does_not_call_the_model(self):
        path = self.source / "001.png"
        Image.new("L", (900, 600), 255).save(path)
        self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "none", self.work))
        with patch.object(intake, "handwriting_ocr") as recognize:
            items = intake.review_handwriting(self.connection, self.source, self.work, path.name, 1)
        recognize.assert_not_called()
        self.assertEqual("UNREADABLE", items[0]["state"])
        self.assertIsNone(items[0]["content"]["box"])

    def test_document_error_does_not_publish_staged_pages(self):
        document = self.image_file("001.png")

        def failed_after_page(*args):
            yield 1, None, "REVIEW_REQUIRED", [], {"text": "synthetic"}
            raise MemoryError("synthetic failure after a staged page")

        with patch.object(intake, "pages", side_effect=failed_after_page):
            state = intake.consume(self.connection, document, "none", self.work)

        self.assertEqual("FAILED", state)
        self.assertEqual({"MemoryError": 1}, intake.summary(self.connection, None)["document_errors"])
        self.assertEqual([], self.connection.execute("SELECT number FROM page").fetchall())

    def test_restart_resumes_same_document_after_process_exit(self):
        path = self.source / "three-pages.tif"
        frames = [Image.new("RGB", (180, 140), color) for color in ("white", "gray", "black")]
        frames[0].save(path, save_all=True, append_images=frames[1:])
        self.assert_three_page_document_resumes_after_exit(path)

    def test_pdf_resumes_after_process_exit(self):
        path = self.source / "three-pages.pdf"
        writer = PdfWriter()
        for _ in range(3):
            writer.add_blank_page(width=144, height=144)
        writer.write(path)
        self.assert_three_page_document_resumes_after_exit(path)

    def assert_three_page_document_resumes_after_exit(self, path):
        child = """
import os
import sys
from pathlib import Path
import scan_intake as intake

source, work = map(Path, sys.argv[1:])
read_pages = intake.pages
def exit_before_second(*args):
    for page in read_pages(*args):
        if page[0] == 2:
            os._exit(23)
        yield page
intake.pages = exit_before_second
with intake.lock_workspace(work), intake.initialize(work / 'intake.sqlite3') as conn:
    intake.consume(conn, source, 'none', work)
"""
        worker = subprocess.run(
            [sys.executable, "-c", child, str(path), str(self.work)],
            cwd=Path(intake.__file__).parent, capture_output=True, timeout=15,
        )
        self.assertEqual(23, worker.returncode, worker.stderr.decode(errors="replace"))
        checkpoint = self.connection.execute(
            "SELECT document_digest, number FROM page_checkpoint"
        ).fetchone()
        self.assertEqual((intake.file_digest(path), 1), tuple(checkpoint))
        self.assertEqual([], self.connection.execute("SELECT number FROM page").fetchall())
        with intake.lock_workspace(self.work):
            with patch.object(intake, "pages", wraps=intake.pages) as read_pages:
                self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "none", self.work))
                self.assertNotIn(1, read_pages.call_args.args[-1])
        self.assertEqual([1, 2, 3], [row[0] for row in self.connection.execute(
            "SELECT number FROM page ORDER BY number"
        )])
        self.assertEqual(0, self.connection.execute("SELECT count(*) FROM page_checkpoint").fetchone()[0])

    def test_second_process_cannot_scan_the_same_workspace(self):
        image = self.image_file("001.png")
        stable_time = time.time() - 5
        os.utime(image, (stable_time, stable_time))
        command = [
            sys.executable, str(Path(intake.__file__).resolve()),
            "--source", str(self.source), "--work", str(self.work),
        ]
        with intake.lock_workspace(self.work):
            blocked = subprocess.run(
                command, capture_output=True, timeout=15,
                env={**os.environ, "PYTHONIOENCODING": "utf-8"},
            )
            self.assertNotEqual(0, blocked.returncode)
            self.assertIn("이 작업 폴더", blocked.stderr.decode("utf-8"))
            self.assertNotIn(b"Traceback", blocked.stderr)
            self.assertEqual(0, self.connection.execute("SELECT count(*) FROM document").fetchone()[0])

        for _ in range(2):
            resumed = subprocess.run(command, capture_output=True, timeout=15)
            self.assertEqual(0, resumed.returncode, resumed.stderr.decode(errors="replace"))
        self.assertEqual(1, self.connection.execute("SELECT count(*) FROM document").fetchone()[0])
        self.assertEqual(1, self.connection.execute("SELECT count(*) FROM page").fetchone()[0])

    def test_sync_root_cannot_hold_document_sources_or_review_workspace(self):
        sync_root = Path(self.root.name) / "simulated-sync"
        synced = sync_root / "documents"
        synced.mkdir(parents=True)
        scenarios = ((synced, self.work), (self.source, synced))
        environment = {**os.environ, "OneDrive": str(sync_root), "PYTHONIOENCODING": "utf-8"}
        for source, work in scenarios:
            with self.subTest(source=source, work=work):
                completed = subprocess.run(
                    [sys.executable, str(Path(intake.__file__).resolve()),
                     "--source", str(source), "--work", str(work)],
                    capture_output=True, timeout=15, env=environment,
                )
                self.assertEqual(2, completed.returncode)
                self.assertIn("동기화 위치 밖에", completed.stderr.decode("utf-8"))
        self.assertFalse((synced / "intake.sqlite3").exists())
        self.assertEqual(0, self.connection.execute("SELECT count(*) FROM source").fetchone()[0])

    def test_database_and_sidecars_must_be_independent_regular_files(self):
        database = self.work / "other.sqlite3"
        fixture = Path(self.root.name) / "fixture"
        fixture.touch()
        for suffix in ("", "-journal", "-wal", "-shm"):
            with self.subTest(suffix=suffix):
                candidate = database.with_name(database.name + suffix)
                os.link(fixture, candidate)
                try:
                    with patch.object(intake.sqlite3, "connect") as connect:
                        with self.assertRaises(intake.WorkspaceLockError):
                            intake.initialize(database)
                        connect.assert_not_called()
                finally:
                    candidate.unlink()

    def test_workspace_locks_and_scan_inputs_reject_linked_files(self):
        fixture = self.image_file("001.png")
        lock = self.work / ".intake.lock"
        os.link(fixture, lock)
        with self.assertRaises(intake.WorkspaceLockError), intake.lock_workspace(self.work):
            self.fail("a linked lock file was accepted")
        self.assertEqual(
            ({"LINK_SKIPPED": 1}, set()),
            intake.scan_once(self.connection, self.source, "none", self.work, False),
        )

    def test_replaced_file_never_publishes_pages_from_the_old_checkpoint(self):
        path = self.image_file("001.png")
        old_digest = intake.file_digest(path)
        replacement = self.source / "replacement.png"
        Image.new("RGB", (180, 140), "gray").save(replacement)
        new_digest = intake.file_digest(replacement)
        read_pages = intake.pages

        def replace_during_scan(snapshot, engine, scratch, pending):
            self.assertEqual(old_digest, intake.file_digest(snapshot))
            yield from read_pages(snapshot, engine, scratch, pending)
            os.replace(replacement, path)

        with patch.object(intake, "pages", side_effect=replace_during_scan):
            self.assertEqual("STILL_WRITING", intake.consume(self.connection, path, "none", self.work))
        self.assertEqual([], self.connection.execute("SELECT number FROM page").fetchall())

        self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "none", self.work))
        published = self.connection.execute("SELECT document_digest, number FROM page").fetchone()
        self.assertEqual((new_digest, 1), tuple(published))
        self.assertEqual([], self.connection.execute("SELECT number FROM page_checkpoint").fetchall())

    def test_interrupted_retry_cannot_publish_pages_outside_current_selection(self):
        path = self.source / "two-pages.pdf"
        writer = PdfWriter()
        for _ in range(2):
            writer.add_blank_page(width=144, height=144)
        writer.write(path)
        digest = intake.file_digest(path)
        with patch.object(intake, "scanned_pdf_page", return_value=(None, "OCR_FAILED", [], {})):
            self.assertEqual("PAGE_REVIEW", intake.consume(self.connection, path, "windows-ko", self.work))
        with self.connection:
            self.connection.execute("UPDATE page SET state='REVIEW_REQUIRED' WHERE number=2")

        def interrupted(*args):
            yield 1, None, "REVIEW_REQUIRED", [], {"text": "old retry"}
            raise KeyboardInterrupt

        with patch.object(intake, "pages", side_effect=interrupted), self.assertRaises(KeyboardInterrupt):
            intake.consume(self.connection, path, "windows-ko", self.work, retry_failed=True)
        with self.connection:
            self.connection.execute("UPDATE page SET state='OCR_FAILED' WHERE number=2")
            self.connection.execute(
                "UPDATE page SET state='REVIEW_REQUIRED', content=? WHERE number=1",
                (json.dumps({"text": "confirmed original"}),),
            )

        with patch.object(intake, "scanned_pdf_page",
                          return_value=(None, "REVIEW_REQUIRED", [], {"text": "new retry"})):
            self.assertEqual("PAGE_REVIEW", intake.consume(
                self.connection, path, "windows-ko", self.work, retry_failed=True,
            ))
        contents = self.connection.execute(
            "SELECT content FROM page WHERE document_digest=? ORDER BY number", (digest,),
        ).fetchall()
        self.assertEqual(["confirmed original", "new retry"], [json.loads(row[0])["text"] for row in contents])


if __name__ == "__main__":
    unittest.main()
