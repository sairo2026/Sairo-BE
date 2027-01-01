"""Validate the reviewed immutable ECR image, without pulling layers or rebuilding."""
import hashlib
import json
import sys

# 새 복귀 기준은 main 배포가 처음 게시한다. 게시 뒤 MANIFEST와 CONFIG를 함께 고정한다.
REVISION = "1cc9d84b7e9dc00dce8a62f0d7dda4c7cf656528"
MANIFEST = "sha256:d33e7ecd55178b94e3f3d54b64c825a07efe6f89bfe041ebab3ef74402fa0c1a"
CONFIG = "sha256:7816fceb963aed2c7def1763be5f3d7618dd7594e712971061e809b8adbc7777"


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


def lookup(result, revision):
    if revision != REVISION or bool(MANIFEST) != bool(CONFIG):
        raise ValueError("Inconsistent rollback pins")
    images, failures = result["images"], result["failures"]
    if images == [] and len(failures) == 1:
        failure = failures[0]
        if failure["failureCode"] != "ImageNotFound" or failure["imageId"] != {"imageTag": revision}:
            raise ValueError("Rollback image lookup failed")
        if MANIFEST:
            raise ValueError("The reviewed rollback image is missing from the registry")
        return "missing"
    if MANIFEST:
        verify(result, revision)
        return "pinned"
    if len(images) != 1:
        raise ValueError("Missing or ambiguous rollback image")
    return verify(result, revision, json.loads(images[0]["imageManifest"])["config"]["digest"])


def main(arguments):
    if arguments[:1] == ["lookup"]:
        print(lookup(json.load(sys.stdin), arguments[1]))
        return
    digest = verify(json.load(sys.stdin), *arguments[:2])
    print(f"Verified rollback image {REVISION} digest {digest}")


if __name__ == "__main__":
    main(sys.argv[1:])
