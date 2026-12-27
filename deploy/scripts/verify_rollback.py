"""Validate the reviewed immutable ECR image, without pulling layers or rebuilding."""
import hashlib
import json
import sys

# Review these three values together after publishing a new rollback baseline.
REVISION = "53e18d695d07c3e721554b1d8e7b881578fb2237"
MANIFEST = "sha256:6630fbd52d3dbe6f1b74bf054ed67696d5e7f69c689a5ed56f7a4c27a333eda0"
CONFIG = "sha256:237d532b1f2ae7d4ddfbf1c384d4afe27b7198f4c98515d72fd6ebde934e8331"


def verify(result, revision):
    if revision != REVISION or result["failures"] or len(result["images"]) != 1:
        raise ValueError("Missing or ambiguous rollback image")
    image = result["images"][0]
    identity = image["imageId"]
    if (image["repositoryName"] != "sairo-be" or identity["imageTag"] != REVISION
            or identity["imageDigest"] != MANIFEST):
        raise ValueError("Unexpected rollback image identity")
    body = image["imageManifest"]
    if "sha256:" + hashlib.sha256(body.encode("utf-8")).hexdigest() != MANIFEST:
        raise ValueError("Rollback manifest digest mismatch")
    if json.loads(body)["config"]["digest"] != CONFIG:
        raise ValueError("Rollback config digest mismatch")


if __name__ == "__main__":
    verify(json.load(sys.stdin), sys.argv[1])
    print(f"Verified rollback image {REVISION} digest {MANIFEST}")
