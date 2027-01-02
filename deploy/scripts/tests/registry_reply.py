import hashlib
import json
import sys
import urllib.error
import urllib.request

registry, repository, tag = sys.argv[1:]
accept = "application/vnd.docker.distribution.manifest.v2+json, application/vnd.oci.image.manifest.v1+json"
request = urllib.request.Request(f"http://{registry}/v2/{repository}/manifests/{tag}", headers={"Accept": accept})
try:
    with urllib.request.urlopen(request, timeout=20) as response:
        body = response.read().decode("utf-8")
    digest = "sha256:" + hashlib.sha256(body.encode("utf-8")).hexdigest()
    reply = {"images": [{"repositoryName": repository, "imageManifest": body,
                         "imageId": {"imageTag": tag, "imageDigest": digest}}], "failures": []}
except urllib.error.HTTPError as error:
    if error.code != 404:
        raise
    reply = {"images": [], "failures": [{"failureCode": "ImageNotFound", "imageId": {"imageTag": tag}}]}
json.dump(reply, sys.stdout)
