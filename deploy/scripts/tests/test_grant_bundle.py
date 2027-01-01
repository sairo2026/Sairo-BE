import os
import re
import shutil
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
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

    def test_every_later_migration_has_one_reviewed_grant_check(self):
        named = {}
        for path in BUNDLE.glob("verify-v*.sql"):
            number = re.match(r"verify-v(\d+)", path.name).group(1)
            if int(number) > BASE:
                lines = path.read_text(encoding="utf-8").splitlines()
                named[int(number)] = lines[0].removeprefix("-- split-migration: ")
                if lines[2] == "-- split-rollback: yes":
                    self.assertTrue((BUNDLE / f"rollback-v{number}.sql").is_file(), number)
        self.assertEqual(named, self.added)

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
