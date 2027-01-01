import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import compat_runtime as tool

M = tool.MIGRATIONS
STEPS = "".join(f'new Step("table_{index}", "office_id = :o", null),\n' for index in range(50))


class CompatRuntimeTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.git("init", "-q")
        self.git("config", "user.name", "t")
        self.git("config", "user.email", "t@invalid.example")
        self.git("config", "core.autocrlf", "false")
        self.write({
            f"{M}/V1__one.sql": "SELECT 1;\n", "Dockerfile": "old\n", ".dockerignore": "x\n", tool.RUNNER: "run\n",
            tool.PURGER: STEPS, "src/main/java/App.java": "old app\n", "src/test/java/CountTest.java": "one\n",
            "deploy/db-runtime/split-apply.sh": "old\n", tool.PIN: "0" * 40 + "\n", "deploy/deploy.sh": "old\n",
        })
        self.server = self.save()
        self.write({
            f"{M}/V2__two.sql": "CREATE TABLE table_new (id bigint, office_id bigint);\n", "Dockerfile": "new\n",
            tool.PURGER: STEPS + 'new Step("table_new", "office_id = :o", null)\n',
            "src/main/java/App.java": "new app\n", "src/test/java/CountTest.java": "two\n",
            "deploy/db-runtime/split-apply.sh": "new\n", "deploy/deploy.sh": "new\n",
            tool.DIFFERENCES: "src/test/java/CountTest.java\tcandidate\ttable count\n",
        })
        self.candidate = self.save()

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.root), *args], check=True, capture_output=True,
                              text=True).stdout.strip()

    def write(self, files):
        for name, content in files.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content.encode())

    def save(self):
        self.git("add", "-A")
        self.git("commit", "-qm", "save")
        return self.git("rev-parse", "HEAD")

    def show(self, revision, path):
        return self.git("show", f"{revision}:{path}")

    def test_server_code_is_kept_and_only_the_schema_side_is_replaced(self):
        made = tool.prepare(self.root, self.server, self.candidate, "rollback-source")
        self.assertEqual(self.show(made, "src/main/java/App.java"), "old app")
        self.assertEqual(self.show(made, "deploy/deploy.sh"), "old")
        self.assertEqual(self.show(made, "Dockerfile"), "new")
        self.assertEqual(self.show(made, "deploy/db-runtime/split-apply.sh"), "new")
        self.assertIn("table_new", self.show(made, tool.PURGER))
        self.assertEqual(self.show(made, "src/test/java/CountTest.java"), "two")
        self.assertIn("V2__two.sql", self.git("ls-tree", "-r", "--name-only", made))
        self.assertEqual(self.git("rev-parse", f"{made}^"), self.server)
        self.assertEqual(self.git("rev-parse", "HEAD"), self.candidate)
        self.assertEqual(self.git("status", "--porcelain"), "")
        self.assertEqual(
            tool.verify(self.root, self.server, self.candidate, made),
            {"src/test/java/CountTest.java": ("candidate", "table count")})
        with self.assertRaises(tool.Refused):
            tool.prepare(self.root, self.server, self.candidate, "rollback-source")

    def test_any_other_source_is_refused(self):
        made = tool.prepare(self.root, self.server, self.candidate, "rollback-source")
        self.git("checkout", "-q", made)
        self.write({"src/main/java/App.java": "changed\n"})
        self.git("add", "-A")
        self.git("commit", "-q", "--amend", "-m", "changed")
        with self.assertRaisesRegex(tool.Refused, "App.java"):
            tool.verify(self.root, self.server, self.candidate, "HEAD")
        self.git("checkout", "-q", made)
        self.write({"src/main/java/App.java": "changed\n"})
        with self.assertRaisesRegex(tool.Refused, "one commit"):
            tool.verify(self.root, self.server, self.candidate, self.save())

    def test_later_grant_change_needs_a_new_rollback_source(self):
        made = tool.prepare(self.root, self.server, self.candidate, "rollback-source")
        self.write({"deploy/db-runtime/split-apply.sh": "newer\n"})
        with self.assertRaisesRegex(tool.Refused, "split-apply.sh"):
            tool.verify(self.root, self.server, self.save(), made)

    def test_applied_migrations_and_undocumented_differences_are_refused(self):
        self.write({f"{M}/V1__one.sql": "SELECT 2;\n"})
        with self.assertRaisesRegex(tool.Refused, "V1__one.sql"):
            tool.prepare(self.root, self.server, self.save(), "rollback-source")
        for content in ("src/test/java/CountTest.java\tcandidate\t\n", "src/test/java/CountTest.java\n",
                        "../x\tcandidate\treason\n", f"{tool.PURGER}\tcandidate\treason\n",
                        "src/test/java/CountTest.java\tother\treason\n"):
            with self.subTest(content=content), self.assertRaises(tool.Refused):
                tool.differences(content)

    def test_reviewed_file_can_carry_a_fix_that_is_in_neither_source(self):
        fixed = subprocess.run(["git", "-C", str(self.root), "hash-object", "-w", "--stdin"], input="fixed app\n",
                               capture_output=True, text=True, check=True).stdout.strip()
        self.write({tool.DIFFERENCES: f"src/main/java/App.java\treviewed:{fixed}\treads the new column\n"})
        candidate = self.save()
        made = tool.prepare(self.root, self.server, candidate, "rollback-source")
        self.assertEqual(self.show(made, "src/main/java/App.java"), "fixed app")
        self.assertIn("src/main/java/App.java", tool.verify(self.root, self.server, candidate, made))

    def test_new_table_must_be_purged_or_explained(self):
        self.assertEqual(tool.purge(self.root, self.server, self.candidate), (["table_new"], {}))
        self.write({
            f"{M}/V3__three.sql": "-- CREATE TABLE ignored (id bigint);\n"
                                  "CREATE TABLE child (id bigint, p bigint REFERENCES table_new (id) ON DELETE CASCADE);\n"
                                  "CREATE TABLE IF NOT EXISTS public.ledger (id bigint, n numeric(3, 1));\n"})
        with self.assertRaisesRegex(tool.Refused, r"reason: ledger \(V3__three.sql\)$"):
            tool.purge(self.root, self.server, self.save())
        self.write({tool.KEPT: "ledger\tpayment record kept by law\n"})
        self.assertEqual(tool.purge(self.root, self.server, self.save())[1], {"ledger": "payment record kept by law"})
        for content in ("ledger\n", "ledger\treason\nchild\treason\n"):
            self.write({tool.KEPT: content})
            with self.subTest(content=content), self.assertRaises(tool.Refused):
                tool.purge(self.root, self.server, self.save())

    def test_pin_updates_every_place_once(self):
        source = Path(__file__).resolve().parents[3]
        names = (".github/workflows/deploy.yml", "deploy/scripts/verify_rollback.py",
                 "deploy/scripts/verify-runtime-sources.sh")
        self.write({name: (source / name).read_text(encoding="utf-8") for name in names})
        made = tool.prepare(self.root, self.server, self.candidate, "rollback-source")
        tool.pin(self.root, self.server, made)
        flow, rollback, sources = ((self.root / name).read_text(encoding="utf-8") for name in names)
        self.assertIn(f'[[ "$sha" == "{made}" ]]', flow)
        self.assertIn(f'REVISION = "{made}"\nMANIFEST = ""\nCONFIG = ""\n', rollback)
        self.assertIn(f"deployed_sha={self.server}\n", sources)
        self.assertEqual((self.root / tool.PIN).read_text(encoding="utf-8"), made + "\n")
        with self.assertRaises(tool.Refused):
            tool.pin(self.root, self.server, self.candidate + "~1")

    def test_publication_is_refused_until_the_reviewed_source_is_pinned(self):
        source = Path(__file__).resolve().parents[3]
        flow = (source / ".github/workflows/deploy.yml").read_text(encoding="utf-8")
        package, publish = flow.split("\n  publish:\n")
        self.assertIn("needs: package\n", publish.split("steps:")[0])
        self.assertLess(package.index("- name: Pin the reviewed rollback source"),
                        package.index("bash deploy/scripts/verify-runtime-sources.sh"))
        self.assertIn('[[ "$(cat deploy/db-runtime/compat-runtime-sha)" == "$ROLLBACK_SHA" ]]', publish)
        self.assertNotIn("continue-on-error", flow)
        names = (".github/workflows/deploy.yml", "deploy/scripts/verify_rollback.py",
                 "deploy/scripts/verify-runtime-sources.sh", "deploy/scripts/compat_runtime.py")
        self.write({name: (source / name).read_text(encoding="utf-8") for name in names})
        candidate = self.save()
        made = tool.prepare(self.root, self.server, candidate, "rollback-source")
        self.git("checkout", "-q", "-b", "other", self.server)
        self.write({"src/main/java/App.java": "older\n"})
        older = self.save()
        other = tool.prepare(self.root, older, candidate, "other-source")
        self.git("checkout", "-q", candidate)

        def accepted(runtime, server=self.server):
            tool.pin(self.root, server, runtime)
            return self.publication(runtime)

        self.assertTrue(accepted(made))
        (self.root / tool.PIN).write_text(other + "\n", encoding="utf-8")
        self.assertFalse(self.publication(other))
        self.assertTrue(accepted(made))
        text = (self.root / names[2]).read_text(encoding="utf-8")
        (self.root / names[2]).write_text(text.replace(self.server, older), encoding="utf-8", newline="\n")
        self.assertFalse(self.publication(made))

    def publication(self, runtime):
        flow = (self.root / ".github/workflows/deploy.yml").read_text(encoding="utf-8")
        step = flow.split("- name: Pin the reviewed rollback source for split deployment")[1].split("\n\n")[0]
        script = "\n".join(line[10:] for line in step.split("run: |\n")[1].splitlines())
        shutil.rmtree(self.root / "runtime-app", ignore_errors=True)
        self.git("worktree", "prune")
        self.git("worktree", "add", "-q", "--detach", "runtime-app", runtime)
        self.addCleanup(self.git, "worktree", "prune")
        done = subprocess.run(
            [shutil.which("bash"), "-c", script + "\nbash deploy/scripts/verify-runtime-sources.sh"], cwd=self.root,
            env={**os.environ, "GITHUB_OUTPUT": str(self.root / "output")}, capture_output=True, text=True)
        return done.returncode == 0


if __name__ == "__main__":
    unittest.main()
