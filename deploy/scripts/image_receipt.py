"""Create and validate the receipt for an unprivileged image build. No registry access."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tarfile


def require(ok):
    if not ok:
        raise ValueError("unverified image receipt")


def checksum(path):
    with path.open("rb") as stream:
        return "sha256:" + hashlib.file_digest(stream, "sha256").hexdigest()


def receipt(folder, run_id, commit, parent, tree, config):
    require(re.fullmatch("[1-9][0-9]*", run_id))
    require(all(re.fullmatch("[a-f0-9]{40}", s) for s in (commit, parent, tree)))
    require(re.fullmatch("sha256:[0-9a-f]{64}", config))
    image = folder / "image.tar"
    with tarfile.open(image, "r:") as archive:
        entries = archive.getmembers()
        require(len(entries) == len({m.name for m in entries}))
        require(all(m.isfile() or m.isdir() for m in entries))
        require(all(not m.name.startswith("/") and ".." not in m.name.split("/") for m in entries))
        def read(name):
            entry = archive.getmember(name)
            require(entry.isfile() and 0 < entry.size < 2 ** 20)
            return archive.extractfile(entry).read()
        manifest = json.loads(read("manifest.json"))
        require(isinstance(manifest, list) and len(manifest) == 1)
        require(not manifest[0].get("RepoTags"))
        body = read(manifest[0]["Config"])
        require("sha256:" + hashlib.sha256(body).hexdigest() == config)
        labels = json.loads(body)["config"]["Labels"]
        require(labels["org.opencontainers.image.revision"] == commit)
        require(labels["agency.sairo.db-runtime-split"] == "v1")
        layers = manifest[0]["Layers"]
        require(layers and all(archive.getmember(p).isfile() for p in layers))
    return dict(run_id=run_id, commit=commit, parent=parent, tree=tree, config=config,
                archive=checksum(image))


def rev(expr):
    return subprocess.check_output(["git", "rev-parse", "--verify", expr], text=True).strip()


if __name__ == "__main__":
    config, directory = sys.argv[1:]
    folder = Path(directory)
    require(os.environ["GITHUB_SHA"] == rev("HEAD"))
    report = receipt(folder, os.environ["GITHUB_RUN_ID"], rev("HEAD"), rev("HEAD^2"),
                     rev("HEAD^{tree}"), config)
    (folder / "receipt.json").write_text(json.dumps(report, sort_keys=True), encoding="ascii")
    print("Verified local image", report["config"], report["archive"])
