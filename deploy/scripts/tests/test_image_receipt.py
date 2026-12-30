import hashlib
from io import BytesIO
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from image_receipt import receipt


class ImageReceiptTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.folder = Path(directory.name)

    def save(self, tags=None, revision="a"*40, missing=False, duplicate=False):
        config = json.dumps({"config": {"Labels": {"org.opencontainers.image.revision": revision,
                                                     "agency.sairo.db-runtime-split": "v1"}}}).encode()
        manifest = [{"Config": "config.json", "Layers": ["layer"], "RepoTags": tags}]
        with tarfile.open(self.folder / "image.tar", "w") as output:
            def add(name, data):
                header = tarfile.TarInfo(name)
                header.size = len(data)
                output.addfile(header, BytesIO(data))
            add("manifest.json", json.dumps(manifest).encode())
            add("config.json", config)
            if not missing:
                add("layer", b"isolated")
            if duplicate:
                add("layer", b"duplicate")
        return "sha256:" + hashlib.sha256(config).hexdigest()

    def check(self, config, commit="a"*40):
        return receipt(self.folder, "100", commit, "b"*40, "c"*40, config)

    def test_archive_binds_build_image_and_tree(self):
        report = self.check(self.save())
        self.assertEqual(report["run_id"], "100")
        self.assertEqual(report["tree"], "c"*40)
        self.assertRegex(report["archive"], "^sha256:[0-9a-f]{64}$")

    def test_unknown_contents_do_not_qualify(self):
        for case in (dict(tags=["alias:wrong"]), dict(revision="d"*40), dict(missing=True),
                     dict(duplicate=True)):
            with self.subTest(case=case), self.assertRaises((KeyError, ValueError)):
                self.check(self.save(**case))
        with self.assertRaises(ValueError):
            self.check("sha256:"+"f"*64)
        with self.assertRaises(ValueError):
            self.check(self.save(), "")

    def test_preparation_has_no_publish_or_deploy_identity(self):
        text = (Path(__file__).resolve().parents[3] / ".github/workflows/deploy.yml").read_text(encoding="utf-8")
        self.assertIn("image_receipt.py", text)
        self.assertIn("manual-split-apply", text)
        for name in ("id-token:", "aws-actions/", "aws ssm", "docker push", "secrets.", "workflow_dispatch:"):
            self.assertNotIn(name, text)


if __name__ == "__main__":
    unittest.main()
