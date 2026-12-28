"""Validate the reviewed immutable ECR image, without pulling layers or rebuilding."""
import hashlib
import json
import sys

# 새 복귀 기준은 main 배포가 처음 게시한다. 게시 뒤 MANIFEST와 CONFIG를 함께 고정한다.
REVISION = "7d751c389759e33f46bb82c09ba7fd3723ca7129"
MANIFEST = ""
CONFIG = ""


def verify(result, revision, reviewed_config=""):
    if bool(MANIFEST) != bool(CONFIG) or (CONFIG and reviewed_config not in ("", CONFIG)):
        raise ValueError("Inconsistent rollback pins")
    config = CONFIG or reviewed_config
    if not config.startswith("sha256:") or len(config) != 71:
        raise ValueError("Rollback config digest is not reviewed")
    if revision != REVISION or result["failures"] or len(result["images"]) != 1:
        raise ValueError("Missing or ambiguous rollback image")
    image = result["images"][0]
    identity = image["imageId"]
    if (image["repositoryName"] != "sairo-be" or identity["imageTag"] != REVISION
            or (MANIFEST and identity["imageDigest"] != MANIFEST)):
        raise ValueError("Unexpected rollback image identity")
    body = image["imageManifest"]
    if "sha256:" + hashlib.sha256(body.encode("utf-8")).hexdigest() != identity["imageDigest"]:
        raise ValueError("Rollback manifest digest mismatch")
    if json.loads(body)["config"]["digest"] != config:
        raise ValueError("Rollback config digest mismatch")
    return identity["imageDigest"]


if __name__ == "__main__":
    digest = verify(json.load(sys.stdin), *sys.argv[1:3])
    print(f"Verified rollback image {REVISION} digest {digest}")
