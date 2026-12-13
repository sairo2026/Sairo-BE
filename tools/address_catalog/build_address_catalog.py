"""Build an offline SQLite catalog from the MOIS Korean road-address full snapshot.

Use extracted rnaddrkor_* and jibun_rnaddrkor_* TXT files for the same snapshot.
Repeat --road and --jibun for region files. Standard MOIS TXT uses CP949.
Use --snapshot for the publication's data date, and keep input and output files
outside the source repository. This tool never downloads or sends files.

The runtime opens the catalog in SQLite read-only mode. The address table keeps one
road address and its original primary lot per official 26-digit building_id.
address_jibun stores every associated lot. address_fts indexes the complete basic
road address and the lot aliases. Deduplicate by building_id before limiting search
results. Building names, unit/floor details and source notes are discarded.

Source schema: https://business.juso.go.kr/jst/jstAddressDownload
"""

import argparse
from contextlib import closing
import datetime
import os
from pathlib import Path
import re
import sqlite3
import sys
import tempfile
import unicodedata


APPLICATION_ID = 0x53414952
SCHEMA_VERSION = 1
ENCODINGS = ("cp949", "utf-8", "utf-8-sig")
ROAD_COLUMNS = 24
JIBUN_COLUMNS = 14
MAX_FILES = 128
MAX_BYTES = 16 * 1024**3
MAX_ROWS = 50_000_000
MAX_LINE_BYTES = 8_192
CONTROLS = re.compile(r"[\x00-\x1f\x7f\ufeff]")
PLACEMENT = {"0": "", "1": "지하", "2": "공중", "3": "수상"}

SCHEMA = """
CREATE TABLE catalog_metadata (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
) WITHOUT ROWID;
CREATE TABLE address (
    building_id TEXT PRIMARY KEY,
    road_address TEXT NOT NULL,
    jibun_address TEXT
) WITHOUT ROWID;
CREATE TABLE address_jibun (
    building_id TEXT NOT NULL REFERENCES address(building_id),
    jibun_address TEXT NOT NULL,
    PRIMARY KEY (building_id, jibun_address)
) WITHOUT ROWID;
CREATE TEMP TABLE source_key (
    building_id TEXT PRIMARY KEY,
    road_code TEXT NOT NULL,
    placement TEXT NOT NULL,
    building_main INTEGER NOT NULL,
    building_sub INTEGER NOT NULL
) WITHOUT ROWID;
"""

BUILD_SEARCH = """
CREATE VIRTUAL TABLE address_fts USING fts5(
    building_id UNINDEXED, road_address, jibun_address, tokenize='unicode61'
);
INSERT INTO address_fts(building_id, road_address, jibun_address)
SELECT a.building_id, a.road_address, j.jibun_address
FROM address a
LEFT JOIN address_jibun j ON j.building_id = a.building_id
ORDER BY a.building_id, j.jibun_address;
"""


class CatalogError(ValueError):
    """A rejected source or output, with no raw source values in the error."""


def fixed_digits(value, width, field):
    if not value.isascii() or not value.isdigit() or len(value) != width:
        raise CatalogError(f"invalid {field}")
    return value


def number(value, width, field, *, optional=False):
    if optional and not value:
        return 0
    if not value.isascii() or not value.isdigit() or not 1 <= len(value) <= width:
        raise CatalogError(f"invalid {field}")
    return int(value)


def label(value, width, field, *, required=False):
    if len(value) > width:
        raise CatalogError(f"{field} exceeds its schema width")
    normalized = " ".join(unicodedata.normalize("NFC", value).split())
    if required and not normalized:
        raise CatalogError(f"missing {field}")
    return normalized


def address_key(fields, layout):
    road = layout == ROAD_COLUMNS
    building_id = fixed_digits(fields[0], 26, "road address management ID")
    fixed_digits(fields[1], 10, "legal district code")
    road_code = fixed_digits(fields[9], 12, "road code")
    placement, main, sub = fields[11:14] if road else fields[10:13]
    if placement not in PLACEMENT:
        raise CatalogError("unknown building placement")
    main = number(main, 5, "building main number")
    sub = number(sub, 5, "building sub number")
    if main == 0:
        raise CatalogError("building main number must be positive")
    if fields[20 if road else 13]:
        raise CatalogError("change rows are unsupported. Use a complete current snapshot")
    return building_id, road_code, placement, main, sub


def regions(fields):
    return (
        label(fields[2], 40, "province", required=True),
        label(fields[3], 40, "municipality"),
        label(fields[4], 40, "legal locality"),
        label(fields[5], 40, "legal village"),
    )


def with_subnumber(main, sub):
    return f"{main}-{sub}" if sub else str(main)


def jibun(fields, area, *, required=False):
    mountain = fields[6]
    main = number(fields[7], 4, "lot main number", optional=not required)
    sub = number(fields[8], 4, "lot sub number", optional=not required)
    # A full road row can classify land as mountain without assigning a lot number.
    if not main and not required and not sub and mountain in ("", "0", "1"):
        return None
    # A complete road snapshot also uses explicitly numbered 0-N lots.
    has_number = main > 0 or (not required and fields[7] and sub > 0)
    if not has_number or mountain not in ("0", "1"):
        raise CatalogError("invalid lot number or mountain flag")
    prefix = "산" if mountain == "1" else ""
    lot_number = prefix + with_subnumber(main, sub)
    return " ".join(part for part in (*area, lot_number) if part)


def parse(fields, layout):
    key = address_key(fields, layout)
    area = regions(fields)
    lot = jibun(fields, area, required=layout == JIBUN_COLUMNS)
    if layout == JIBUN_COLUMNS:
        return key, None, lot
    province, municipality, locality, _village = area
    township = locality if locality.endswith(("읍", "면")) else ""
    road_name = label(fields[10], 80, "road name", required=True)
    mark = PLACEMENT[key[2]]
    building_number = with_subnumber(key[3], key[4])
    road_address = " ".join(
        part for part in (province, municipality, township, road_name, mark, building_number)
        if part
    )
    return key, road_address, lot


def iter_records(path, encoding, layout, budget):
    with path.open("rb") as source:
        line_number = 0
        while raw := source.readline(MAX_LINE_BYTES + 1):
            line_number += 1
            try:
                budget[0] += len(raw)
                budget[1] += 1
                if budget[0] > MAX_BYTES or budget[1] > MAX_ROWS:
                    raise CatalogError("input exceeds the build budget")
                if len(raw) > MAX_LINE_BYTES:
                    raise CatalogError("line exceeds the byte limit")
                codec = "utf-8" if encoding == "utf-8-sig" and line_number > 1 else encoding
                text = raw.removesuffix(b"\n").removesuffix(b"\r").decode(codec)
                fields = text.split("|")
                if len(fields) != layout or CONTROLS.search(text):
                    raise CatalogError(f"expected {layout} pipe-delimited fields")
                yield line_number, parse(fields, layout)
            except UnicodeDecodeError:
                raise CatalogError(f"{path.name}:{line_number}: invalid {encoding} bytes") from None
            except CatalogError as error:
                raise CatalogError(f"{path.name}:{line_number}: {error}") from None


def preflight(road_paths, jibun_paths, encoding):
    paths = [path.resolve(strict=True) for path in (*road_paths, *jibun_paths)]
    if not road_paths or len(paths) > MAX_FILES or len(set(paths)) != len(paths):
        raise CatalogError("provide at least one road file and no repeated input files")
    if any(not path.is_file() for path in paths):
        raise CatalogError("inputs must be regular files")
    if sum(path.stat().st_size for path in paths) > MAX_BYTES:
        raise CatalogError("input exceeds the byte limit")
    inputs = [(path, ROAD_COLUMNS) for path in paths[:len(road_paths)]]
    inputs += [(path, JIBUN_COLUMNS) for path in paths[len(road_paths):]]
    for path, layout in inputs:
        with closing(iter_records(path, encoding, layout, [0, 0])) as records:
            if next(records, None) is None and layout == ROAD_COLUMNS:
                raise CatalogError(f"{path.name}: road file is empty")
    return inputs


def ingest(db, inputs, encoding):
    budget = [0, 0]
    for path, layout in inputs:
        for line, (key, road_address, lot) in iter_records(path, encoding, layout, budget):
            building_id = key[0]
            if layout == ROAD_COLUMNS:
                try:
                    db.execute("INSERT INTO address VALUES (?, ?, ?)", (building_id, road_address, lot))
                    db.execute("INSERT INTO source_key VALUES (?, ?, ?, ?, ?)", key)
                except sqlite3.IntegrityError:
                    raise CatalogError(f"{path.name}:{line}: repeated road address ID") from None
            elif db.execute(
                "SELECT road_code, placement, building_main, building_sub "
                "FROM source_key WHERE building_id = ?", (building_id,)
            ).fetchone() != key[1:]:
                raise CatalogError(f"{path.name}:{line}: lot has no matching road address key")
            if lot is not None:
                db.execute(
                    "INSERT INTO address_jibun VALUES (?, ?) "
                    "ON CONFLICT(building_id, jibun_address) DO NOTHING",
                    (building_id, lot),
                )
    return budget[1]


def create_catalog(path, inputs, encoding, snapshot):
    with closing(sqlite3.connect(path)) as db:
        db.executescript(
            "PRAGMA foreign_keys=ON;"
            "PRAGMA journal_mode=OFF;"
            "PRAGMA synchronous=OFF;"
            f"PRAGMA application_id={APPLICATION_ID};"
            f"PRAGMA user_version={SCHEMA_VERSION};"
            + SCHEMA
        )
        with db:
            rows = ingest(db, inputs, encoding)
            buildings = db.execute("SELECT count(*) FROM address").fetchone()[0]
            if not buildings:
                raise CatalogError("catalog contains no road addresses")
            db.executemany(
                "INSERT INTO catalog_metadata VALUES (?, ?)",
                [("snapshot_date", snapshot), ("source_encoding", encoding)],
            )
        db.executescript(BUILD_SEARCH)
        with db:
            db.execute("INSERT INTO address_fts(address_fts) VALUES ('integrity-check')")
        if db.execute("PRAGMA quick_check").fetchone() != ("ok",):
            raise CatalogError("catalog integrity check failed")
        if db.execute("PRAGMA foreign_key_check").fetchone() is not None:
            raise CatalogError("catalog contains unmatched related lots")
    with path.open("r+b") as built:
        os.fsync(built.fileno())
    return rows, buildings


def output_path(requested, inputs):
    target = requested.parent.resolve(strict=True) / requested.name
    if target.is_symlink() or any(target == source for source, _ in inputs):
        raise CatalogError("output must be a separate regular catalog path")
    return target


def require_replaceable(target):
    if target.is_symlink() or not target.is_file():
        raise CatalogError("--replace requires an existing regular SAIRO address catalog")
    try:
        with closing(sqlite3.connect(target.as_uri() + "?mode=ro", uri=True)) as current:
            if current.execute("PRAGMA application_id").fetchone() != (APPLICATION_ID,):
                raise CatalogError("existing output is not a SAIRO address catalog")
    except sqlite3.Error:
        raise CatalogError("existing output is not a SAIRO address catalog") from None


def publish_catalog(requested, inputs, encoding, snapshot, *, replace):
    target = output_path(requested, inputs)
    if replace:
        require_replaceable(target)
    elif target.exists():
        raise CatalogError("output already exists. Use --replace for an existing catalog")
    descriptor, temp_name = tempfile.mkstemp(prefix=".address-catalog-", dir=target.parent)
    os.close(descriptor)
    temporary = Path(temp_name)
    try:
        stats = create_catalog(temporary, inputs, encoding, snapshot)
        if replace:
            require_replaceable(target)
            os.replace(temporary, target)
        else:
            # A hard link creates a complete file atomically and never replaces an existing file.
            os.link(temporary, target)
        return stats
    finally:
        temporary.unlink(missing_ok=True)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--road", action="append", type=Path, required=True, help="road TXT file")
    parser.add_argument(
        "--jibun", action="append", type=Path, default=[], help="related lot TXT file"
    )
    parser.add_argument("--encoding", choices=ENCODINGS, required=True, help="source TXT encoding")
    parser.add_argument(
        "--snapshot", type=datetime.date.fromisoformat, required=True, help="data date in YYYY-MM-DD"
    )
    parser.add_argument("--output", type=Path, required=True, help="new SQLite catalog path")
    parser.add_argument("--replace", action="store_true", help="replace a recognized catalog")
    args = parser.parse_args(argv)
    try:
        inputs = preflight(args.road, args.jibun, args.encoding)
        rows, buildings = publish_catalog(
            args.output, inputs, args.encoding, args.snapshot.isoformat(), replace=args.replace
        )
    except (CatalogError, OSError, sqlite3.Error) as error:
        print(f"catalog build failed: {error}", file=sys.stderr)
        return 1
    print(f"snapshot={args.snapshot} input_rows={rows} buildings={buildings}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
