"""Accept only the selected image or an explicit miss for its tag."""
import hashlib
import json
import re
import sys


def check(reply, revision, config, allow_missing=False):
    if not (re.fullmatch("[0-9a-f]{40}", revision)
            and (allow_missing if config is None else re.fullmatch("sha256:[0-9a-f]{64}", config))):
        raise ValueError("invalid local identity")
    images, failures = reply["images"], reply["failures"]
    if allow_missing and images == [] and isinstance(failures, list) and len(failures) == 1:
        failure = failures[0]
        if (failure["failureCode"] == "ImageNotFound"
                and failure["imageId"] == {"imageTag": revision}):
            return "missing"
    if failures != [] or not isinstance(images, list) or len(images) != 1:
        raise ValueError("ambiguous registry result")
    image = images[0]
    if image["repositoryName"] != "sairo-be" or image["imageId"]["imageTag"] != revision:
        raise ValueError("wrong candidate")
    raw = image["imageManifest"]
    digest = "sha256:" + hashlib.sha256(raw.encode("utf-8")).hexdigest()
    if digest != image["imageId"]["imageDigest"]:
        raise ValueError("manifest does not match its digest")
    manifest = json.loads(raw)
    if (manifest["schemaVersion"] != 2 or (config is not None and manifest["config"]["digest"] != config)
            or not isinstance(manifest["layers"], list) or not manifest["layers"]):
        raise ValueError("image does not match the locally verified build")
    return digest


if __name__ == "__main__":
    try:
        if sys.argv[1:2] == ["lookup"] and len(sys.argv) == 3:
            print(check(json.load(sys.stdin), sys.argv[2], None, True))
        elif sys.argv[1:2] == ["verify"] and len(sys.argv) == 4:
            print(check(json.load(sys.stdin), sys.argv[2], sys.argv[3]))
        else:
            raise ValueError("invalid invocation")
    except (ValueError, KeyError, TypeError, AttributeError):
        sys.exit("Registry identity unavailable or inconsistent")
