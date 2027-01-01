import hashlib
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import verify_rollback as target


class ReviewedPins(unittest.TestCase):
    def test_source_and_digest_pins(self):
        pin = Path(target.__file__).resolve().parents[1] / "db-runtime" / "compat-runtime-sha"
        self.assertEqual(pin.read_text().strip(), target.REVISION)
        self.assertRegex(target.REVISION, r"^[a-f0-9]{40}$")
        self.assertEqual(bool(target.MANIFEST), bool(target.CONFIG))
        if target.MANIFEST:
            self.assertRegex(target.MANIFEST, r"^sha256:[a-f0-9]{64}$")
            self.assertRegex(target.CONFIG, r"^sha256:[a-f0-9]{64}$")
            self.assertNotEqual(target.MANIFEST, target.CONFIG)


class RollbackVerification(unittest.TestCase):
    def setUp(self):
        config = "sha256:" + "a" * 64
        body = json.dumps({"config": {"digest": config}})
        digest = "sha256:" + hashlib.sha256(body.encode()).hexdigest()
        self.image = {"repositoryName": "sairo-be", "imageManifest": body,
                      "imageId": {"imageTag": target.REVISION, "imageDigest": digest}}
        self.response = {"images": [self.image], "failures": []}
        pins = patch.multiple(target, CONFIG=config, MANIFEST=digest)
        pins.start()
        self.addCleanup(pins.stop)

    def test_matching_image(self):
        target.verify(self.response, target.REVISION)

    def test_source_must_match(self):
        with self.assertRaises(ValueError):
            target.verify(self.response, "0" * 40)

    def test_empty_duplicate_and_partial_failure(self):
        for images, failures in [([], []), ([self.image] * 2, []),
                                 ([self.image], [{"failureCode": "ImageNotFound"}])]:
            with self.assertRaises(ValueError):
                target.verify({"images": images, "failures": failures}, target.REVISION)

    def test_tag_repository_and_digest(self):
        for obj, key in [(self.image, "repositoryName"), (self.image["imageId"], "imageTag"),
                         (self.image["imageId"], "imageDigest")]:
            with patch.dict(obj, {key: "unexpected"}), self.assertRaises(ValueError):
                target.verify(self.response, target.REVISION)

    def test_changed_manifest_with_same_config(self):
        self.image["imageManifest"] += " "
        with self.assertRaises(ValueError):
            target.verify(self.response, target.REVISION)

    def test_first_publication_requires_the_locally_built_config(self):
        config = json.loads(self.image["imageManifest"])["config"]["digest"]
        with patch.multiple(target, CONFIG="", MANIFEST=""):
            digest = target.verify(self.response, target.REVISION, config)
            self.assertEqual(digest, self.image["imageId"]["imageDigest"])
            for wrong in ("", "sha256:" + "b" * 64):
                with self.assertRaises(ValueError):
                    target.verify(self.response, target.REVISION, wrong)

    def test_lookup_separates_first_publication_reuse_and_a_lost_image(self):
        missing = {"images": [], "failures": [
            {"failureCode": "ImageNotFound", "imageId": {"imageTag": target.REVISION}}]}
        self.assertEqual(target.lookup(self.response, target.REVISION), "pinned")
        with self.assertRaises(ValueError):
            target.lookup(missing, target.REVISION)
        with patch.multiple(target, CONFIG="", MANIFEST=""):
            self.assertEqual(target.lookup(missing, target.REVISION), "missing")
            self.assertEqual(
                target.lookup(self.response, target.REVISION), self.image["imageId"]["imageDigest"])
            for broken in (
                {"images": [], "failures": []},
                {"images": [], "failures": [{"failureCode": "AccessDenied", "imageId": {"imageTag": target.REVISION}}]},
                {"images": [], "failures": [{"failureCode": "ImageNotFound", "imageId": {"imageTag": "0" * 40}}]},
                {"images": [self.image] * 2, "failures": []},
            ):
                with self.subTest(broken=broken), self.assertRaises(ValueError):
                    target.lookup(broken, target.REVISION)
            with self.assertRaises(ValueError):
                target.lookup(missing, "0" * 40)

    def test_partial_or_conflicting_pins(self):
        with patch.object(target, "MANIFEST", ""), self.assertRaises(ValueError):
            target.verify(self.response, target.REVISION)
        with self.assertRaises(ValueError):
            target.verify(self.response, target.REVISION, "sha256:" + "b" * 64)

    def test_wrong_config_pin(self):
        with patch.object(target, "CONFIG", "sha256:" + "b" * 64), self.assertRaises(ValueError):
            target.verify(self.response, target.REVISION)


if __name__ == "__main__":
    unittest.main()
