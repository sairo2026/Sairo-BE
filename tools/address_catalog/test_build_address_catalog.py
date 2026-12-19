from contextlib import closing, redirect_stderr, redirect_stdout
import io
from pathlib import Path
import sqlite3
import tempfile
import unittest

from build_address_catalog import APPLICATION_ID, MAX_LINE_BYTES, SCHEMA_VERSION, main


FIRST = "0" * 25 + "1"
SECOND = "0" * 25 + "2"
ROAD_CODE = "0" * 11 + "8"
DISTRICT_CODE = "0" * 9 + "7"
PROVINCE = "가상특별자치도"
MUNICIPALITY = "모형시 모형구"
TOWNSHIP = "예제읍"
VILLAGE = "실험리"
CONFIDENTIAL_MARKER = "합성건물명검증표식"


def road(building_id=FIRST, *, locality=TOWNSHIP, village=VILLAGE, mountain="0", lot="12",
         lot_sub="7", placement="0", major="00007", minor="00004", change=""):
    return "|".join((
        building_id, DISTRICT_CODE, PROVINCE, MUNICIPALITY, locality, village, mountain, lot,
        lot_sub, ROAD_CODE, "테스트로", placement, major, minor, "", "", "00000", "",
        "20261201", "0", change, CONFIDENTIAL_MARKER, "101동 900호", "실험메모",
    ))


def related(building_id=FIRST, *, locality="표본동", village="", mountain="0",
            lot="14", lot_sub="0", placement="0", major="7", minor="4", change=""):
    return "|".join((
        building_id, DISTRICT_CODE, PROVINCE, MUNICIPALITY, locality, village, mountain,
        lot, lot_sub, ROAD_CODE, placement, major, minor, change,
    ))


class AddressCatalogTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="sairo-address-synthetic-")
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.road_file = self.directory / "테스트_도로명.txt"
        self.jibun_file = self.directory / "테스트_관련지번.txt"
        self.output = self.directory / "catalog.sqlite"

    def text(self, path, rows, encoding="cp949"):
        path.write_bytes(("\r\n".join(rows) + "\r\n").encode(encoding))

    def build(self, *, related_path=None, encoding="cp949", replace=False, snapshot="2026-12-01"):
        args = [
            "--road", str(self.road_file), "--encoding", encoding, "--snapshot", snapshot,
            "--output", str(self.output),
        ]
        if related_path is not None:
            args += ["--jibun", str(related_path)]
        if replace:
            args.append("--replace")
        error = io.StringIO()
        output = io.StringIO()
        with redirect_stderr(error), redirect_stdout(output):
            result = main(args)
        return result, output.getvalue(), error.getvalue()

    def query(self, sql, args=()):
        with closing(sqlite3.connect(self.output.as_uri() + "?mode=ro", uri=True)) as db:
            return db.execute(sql, args).fetchall()

    def find(self, phrase):
        return self.query(
            """
            SELECT DISTINCT a.building_id, a.road_address, a.jibun_address
            FROM address_fts JOIN address a USING (building_id)
            WHERE address_fts MATCH ?
            ORDER BY a.road_address, a.building_id
            """, (phrase,)
        )

    def test_one_basic_road_with_multiple_related_lots_is_searchable(self):
        self.text(self.road_file, [
            road(),
            road(SECOND, locality="모형동", village="", lot="", lot_sub="",
                 placement="1", major="00021", minor="0"),
        ])
        self.text(self.jibun_file, [
            related(), related(), related(mountain="1", lot="28", lot_sub="2"),
        ])
        rc, output, error = self.build(related_path=self.jibun_file)
        self.assertEqual(rc, 0, error)
        self.assertIn("input_rows=5 buildings=2", output)
        self.assertEqual(self.query("PRAGMA application_id"), [(APPLICATION_ID,)])
        self.assertEqual(self.query("PRAGMA user_version"), [(SCHEMA_VERSION,)])

        road_address = f"{PROVINCE} {MUNICIPALITY} {TOWNSHIP} 테스트로 7-4"
        primary = f"{PROVINCE} {MUNICIPALITY} {TOWNSHIP} {VILLAGE} 12-7"
        self.assertEqual(self.find('"테스트로 7-4"'), [(FIRST, road_address, primary)])
        self.assertEqual(self.find('"실험리 12-7"'), [(FIRST, road_address, primary)])
        self.assertEqual(self.find('"표본동 14"'), [(FIRST, road_address, primary)])
        self.assertEqual(self.find('"표본동 산28-2"'), [(FIRST, road_address, primary)])
        self.assertEqual(
            self.find('"테스트로 지하 21"'),
            [(SECOND, f"{PROVINCE} {MUNICIPALITY} 테스트로 지하 21", None)],
        )
        self.assertEqual(self.query("SELECT count(*) FROM address_jibun"), [(3,)])
        self.assertEqual(self.query("SELECT count(*) FROM address_fts"), [(4,)])
        self.assertEqual(self.find(CONFIDENTIAL_MARKER), [])
        self.assertEqual(self.find('"101동 900호"'), [])
        self.assertEqual(self.find("실험메모"), [])
        with self.assertRaisesRegex(sqlite3.OperationalError, "readonly"):
            self.query("DELETE FROM address")

    def test_explicit_utf8_bom_with_one_road_only(self):
        self.text(self.road_file, [road()], encoding="utf-8-sig")
        rc, _, error = self.build(encoding="utf-8-sig")
        self.assertEqual(rc, 0, error)
        self.assertEqual(self.find(TOWNSHIP)[0][0], FIRST)
        self.assertEqual(self.query(
            "SELECT value FROM catalog_metadata WHERE key='source_encoding'"
        ), [("utf-8-sig",)])

    def test_unnumbered_mountain_land_does_not_hide_the_road_address(self):
        self.text(self.road_file, [road(mountain="1", lot="0", lot_sub="0")])
        rc, _, error = self.build()
        self.assertEqual(rc, 0, error)
        address = f"{PROVINCE} {MUNICIPALITY} {TOWNSHIP} 테스트로 7-4"
        self.assertEqual(self.find('"테스트로 7-4"'), [(FIRST, address, None)])
        self.assertEqual(self.query("SELECT count(*) FROM address_jibun"), [(0,)])
        self.assertEqual(self.find("산0"), [])

    def test_explicit_zero_main_lot_with_a_subnumber_is_preserved(self):
        self.text(self.road_file, [road(lot="0", lot_sub="8")])
        rc, _, error = self.build()
        self.assertEqual(rc, 0, error)
        primary = f"{PROVINCE} {MUNICIPALITY} {TOWNSHIP} {VILLAGE} 0-8"
        self.assertEqual(self.find('"실험리 0-8"')[0][2], primary)

        self.text(self.road_file, [road(SECOND, lot="", lot_sub="8")])
        rc, _, error = self.build(replace=True)
        self.assertEqual(rc, 1)
        self.assertIn("invalid lot number or mountain flag", error)
        self.assertEqual(self.query("SELECT building_id FROM address"), [(FIRST,)])

    def test_search_rows_are_stable_when_snapshot_input_order_changes(self):
        first = road(placement="2")
        second = road(SECOND, placement="3")
        self.text(self.road_file, [first, second])
        rc, _, error = self.build()
        self.assertEqual(rc, 0, error)
        select_rows = "SELECT rowid, building_id, road_address FROM address_fts ORDER BY rowid"
        baseline = self.query(select_rows)
        self.text(self.road_file, [second, first])
        rc, _, error = self.build(replace=True)
        self.assertEqual(rc, 0, error)
        self.assertEqual(self.query(select_rows), baseline)
        self.assertEqual(self.find('"공중 7-4"')[0][0], FIRST)
        self.assertEqual(self.find('"수상 7-4"')[0][0], SECOND)

    def test_undecodable_input_is_rejected_without_copying_raw_bytes(self):
        self.road_file.write_bytes(b"\xff\xfe\x80 short\x00\r\n")
        rc, _, error = self.build()
        self.assertEqual(rc, 1)
        self.assertIn(":1: invalid cp949 bytes", error)
        self.assertNotIn("short", error)
        self.assertFalse(self.output.exists())

    def test_full_snapshot_requires_exact_schema_and_rejects_change_rows(self):
        for row, message in (
            ("bad|data", "expected 24 pipe-delimited fields"),
            (road(change="63"), "change rows are unsupported"),
            (road(placement="4"), "unknown building placement"),
            ("a" * (MAX_LINE_BYTES + 1), "line exceeds the byte limit"),
        ):
            with self.subTest(message=message):
                self.text(self.road_file, [row])
                rc, _, error = self.build()
                self.assertEqual(rc, 1)
                self.assertIn(message, error)
                self.assertFalse(self.output.exists())

    def test_unmatched_mismatched_and_duplicate_keys_abort_the_build(self):
        self.text(self.road_file, [road()])
        for record in (related(SECOND), related(major="8")):
            self.text(self.jibun_file, [record])
            rc, _, error = self.build(related_path=self.jibun_file)
            self.assertEqual(rc, 1)
            self.assertIn("lot has no matching road address key", error)
            self.assertFalse(self.output.exists())
        self.text(self.road_file, [road(), road(major="8")])
        rc, _, error = self.build()
        self.assertEqual(rc, 1)
        self.assertIn(":2: repeated road address ID", error)
        self.assertFalse(self.output.exists())

    def test_publication_is_atomic_and_replacement_is_explicit(self):
        self.text(self.road_file, [road()])
        rc, _, error = self.build()
        self.assertEqual(rc, 0, error)
        old_value = self.output.read_bytes()
        self.text(self.road_file, [road(SECOND), "invalid|late|record"])
        rc, _, error = self.build(replace=True)
        self.assertEqual(rc, 1)
        self.assertIn(":2: expected 24 pipe-delimited fields", error)
        self.assertEqual(old_value, self.output.read_bytes())
        self.assertEqual(list(self.directory.glob(".address-catalog-*")), [])

        self.text(self.road_file, [road(SECOND)])
        rc, _, error = self.build()
        self.assertEqual(rc, 1)
        self.assertIn("output already exists", error)
        self.assertEqual(old_value, self.output.read_bytes())
        rc, _, error = self.build(replace=True, snapshot="2026-12-02")
        self.assertEqual(rc, 0, error)
        self.assertEqual(self.query("SELECT building_id FROM address"), [(SECOND,)])
        self.assertEqual(self.query(
            "SELECT value FROM catalog_metadata WHERE key='snapshot_date'"
        ), [("2026-12-02",)])

    def test_unrelated_file_cannot_be_replaced(self):
        self.text(self.road_file, [road()])
        self.output.write_bytes(b"existing unrelated data")
        rc, _, error = self.build(replace=True)
        self.assertEqual(rc, 1)
        self.assertIn("not a SAIRO address catalog", error)
        self.assertEqual(self.output.read_bytes(), b"existing unrelated data")


if __name__ == "__main__":
    unittest.main()
