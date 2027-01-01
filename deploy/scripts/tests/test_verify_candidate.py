from pathlib import Path
import hashlib
import json
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_candidate import check

SHA = "1" * 40
CONFIG = "sha256:" + "2" * 64
MISS = {"failureCode": "ImageNotFound", "imageId": {"imageTag": SHA}}


def found():
    raw = json.dumps({"schemaVersion": 2, "config": {"digest": CONFIG},
                      "layers": [{"digest": "sha256:" + "3" * 64}]})
    digest = "sha256:" + hashlib.sha256(raw.encode()).hexdigest()
    return {"images": [{"imageId": {"imageTag": SHA, "imageDigest": digest},
                        "repositoryName": "sairo-be", "imageManifest": raw}], "failures": []}


class CandidateTest(unittest.TestCase):
    def test_reuse_requires_the_rebuilt_config(self):
        data = found()
        self.assertEqual(check(data, SHA, CONFIG, True), check(data, SHA, CONFIG))
        self.assertEqual(check(data, SHA, CONFIG), data["images"][0]["imageId"]["imageDigest"])
        for revision, config in [(SHA, CONFIG[:-1] + "a"), ("a" * 40, CONFIG),
                                 (SHA[:8], CONFIG), (SHA, "")]:
            with self.subTest(revision=revision), self.assertRaises(ValueError):
                check(data, revision, config, True)

    def test_lookup_reports_the_existing_digest_for_a_content_comparison(self):
        data = found()
        digest = data["images"][0]["imageId"]["imageDigest"]
        self.assertEqual(check(data, SHA, None, True), digest)
        with self.assertRaises(ValueError):
            check(data, SHA, None)
        data["images"][0]["imageManifest"] += " "
        with self.assertRaises(ValueError):
            check(data, SHA, None, True)

    def test_unknown_responses_do_not_authorize_a_push(self):
        for data in [{"images": [], "failures": []}, {"images": [], "failures": [MISS, MISS]},
                     {"images": [], "failures": [dict(MISS, failureCode="AccessDenied")]},
                     {"images": [], "failures": [dict(MISS, imageId={"imageTag": "wrong"})]},
                     dict(found(), failures=[MISS]), dict(found(), images=found()["images"] * 2)]:
            with self.subTest(data=data), self.assertRaises(ValueError):
                check(data, SHA, CONFIG, True)

    def test_missing_is_not_an_acceptable_receipt(self):
        data = {"images": [], "failures": [MISS]}
        self.assertEqual(check(data, SHA, CONFIG, True), "missing")
        with self.assertRaises(ValueError):
            check(data, SHA, CONFIG)

    def test_manifest_integrity_and_repository(self):
        for field, value in [("imageManifest", "{}"), ("repositoryName", "other")]:
            data = found()
            data["images"][0][field] = value
            with self.assertRaises(ValueError):
                check(data, SHA, CONFIG)

    def test_both_branches_must_verify_before_rollout(self):
        root = Path(__file__).resolve().parents[3]
        flow = (root / ".github/workflows/deploy.yml").read_text(encoding="utf-8")
        start = flow.index("- name: Publish verified candidate image")
        end = flow.index("- name: Check staged schema rollout", start)
        steps = flow[start:end]
        self.assertLess(steps.index("verify_candidate.py lookup"), steps.index("docker push"))
        self.assertLess(steps.rindex("          fi\n"), steps.index("verify_candidate.py verify"))
        self.assertIn('if [[ "$receipt" == missing ]]', steps)
        existing = steps[steps.rindex("          else\n"):steps.rindex("          fi\n")]
        self.assertIn('compare-image.sh "$local_image" "${image%:*}@$receipt"', existing)
        self.assertNotIn("docker push", existing)


if __name__ == "__main__":
    unittest.main()
