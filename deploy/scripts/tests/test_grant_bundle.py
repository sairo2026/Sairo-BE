import os
import re
import shutil
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "deploy/scripts"))
import check_grant_bundle as check

BUNDLE = ROOT / "deploy/db-runtime"
BASE = 149


class GrantBundleTests(unittest.TestCase):
    def setUp(self):
        self.migrations = {}
        for path in (ROOT / "src/main/resources/db/migration").glob("V*.sql"):
            number = int(re.fullmatch(r"V(\d+)__\w+\.sql", path.name).group(1))
            self.assertNotIn(number, self.migrations)
            self.migrations[number] = path.name
        self.added = {number: name for number, name in self.migrations.items() if number > BASE}

    def test_unused_numbers_stay_unused(self):
        self.assertFalse({129, 155, 164} & self.migrations.keys())

    def test_image_label_is_the_latest_migration(self):
        label = re.findall(r'^LABEL agency\.sairo\.runtime-schema-through="(\d+)"$',
                           (ROOT / "Dockerfile").read_text(encoding="utf-8"), flags=re.M)
        self.assertEqual(label, [str(max(self.migrations))])

    def test_every_later_migration_has_its_reviewed_grant_files(self):
        files = [path.relative_to(ROOT).as_posix() for folder in (check.MIGRATIONS, check.BUNDLE)
                 for path in (ROOT / folder).iterdir()]
        self.assertEqual(check.problems(files, lambda path: (ROOT / path).read_text(encoding="utf-8")), [])

    def test_missing_or_contradicting_grant_files_are_named(self):
        def verify(number, steps="none", rollback="none"):
            return (f"-- split-migration: V{number}__case.sql\n-- split-steps: {steps}\n"
                    f"-- split-rollback: {rollback}\nSELECT true;\n")

        complete = {
            check.BUNDLE + "split-apply.sh": "COVERED_THROUGH=149\n",
            **{f"{check.MIGRATIONS}V{number}__case.sql": "SELECT 1;\n" for number in (149, 150, 151, 152)},
            check.BUNDLE + "verify-v150.sql": verify(150),
            check.BUNDLE + "verify-v151.sql": verify(151, "apply", "yes"),
            check.BUNDLE + "apply-v151.sql": "SELECT 1;\n", check.BUNDLE + "rollback-v151.sql": "SELECT 1;\n",
            check.BUNDLE + "verify-v152.sql": verify(152, "apply build"),
            check.BUNDLE + "apply-v152.sql": "SELECT 1;\n", check.BUNDLE + "build-v152.sql": "SELECT 1;\n",
        }
        self.assertEqual(check.problems(complete, complete.get), [])
        bundle = check.BUNDLE
        for change, expected in (
            ({bundle + "verify-v151.sql": None, bundle + "apply-v151.sql": None, bundle + "rollback-v151.sql": None},
             "V151 has no verify file"),
            ({bundle + "rollback-v151.sql": None}, "V151 states rollback yes but its file is missing"),
            ({bundle + "rollback-v151.sql": "\n"}, "rollback-v151.sql is empty"),
            ({bundle + "rollback-v150.sql": "SELECT 1;\n"}, "V150 states rollback none but its file exists"),
            ({bundle + "build-v152.sql": None}, "V152 steps differ from its files"),
            ({bundle + "apply-v150.sql": "SELECT 1;\n"}, "V150 steps differ from its files"),
            ({bundle + "apply-v152.sql": ""}, "apply-v152.sql is empty"),
            ({check.MIGRATIONS + "V151__case.sql": None}, "V151 has grant files but no migration"),
            ({check.MIGRATIONS + "V151__other.sql": "SELECT 1;\n"}, "V151 has two migrations"),
            ({bundle + "verify-v150.sql": verify(151)}, "verify-v150.sql does not name V150__case.sql"),
            ({bundle + "verify-v150.sql": "SELECT true;\n"}, "V150 does not state its rollback"),
        ):
            with self.subTest(expected=expected):
                files = {path: text for path, text in {**complete, **change}.items() if text is not None}
                self.assertIn(expected, check.problems(files, files.get))
        for files in ({}, {bundle + "split-apply.sh": "COVERED_THROUGH=149\n"}):
            with self.assertRaises((check.Incomplete, TypeError, KeyError)):
                check.problems(files, files.__getitem__)

    def test_bundle_is_complete_for_the_latest_migration(self):
        done = subprocess.run(
            [shutil.which("bash"), (BUNDLE / "split-apply.sh").as_posix(), "plan", str(max(self.migrations))],
            env={**os.environ, "PGHOST": "plan.invalid", "PGDATABASE": "plan"},
            capture_output=True, encoding="utf-8", errors="replace")
        self.assertEqual(done.returncode, 0, done.stderr)

    def test_later_grant_files_reach_the_image(self):
        ignore = (ROOT / ".dockerignore").read_text(encoding="utf-8")
        for kind in ("apply", "backfill", "build", "reconcile", "verify"):
            self.assertIn(f"!deploy/db-runtime/{kind}-*.sql", ignore)


if __name__ == "__main__":
    unittest.main()
