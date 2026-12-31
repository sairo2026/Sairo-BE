"""Check a CI-only V132 fallback without moving the approved deployment pin."""
import subprocess
from pathlib import Path


CANDIDATE = "52047780185fa983d1106448e306fb76844b0d1f"
BILLING_BASE = "157b7d7e79da873491a04f814c63c9590a8bd215"
MARKER = ".github/compat-runtime-candidate-sha"
SAME_TREES = (
    "src/main",
    "src/test",
    "gradle",
    "gradlew",
    "gradlew.bat",
    "deploy/scripts/change_window.py",
    "deploy/scripts/verify_rollback.py",
    "deploy/scripts/rebuild-package.sh",
    "deploy/scripts/package-digest.sh",
    "deploy/ssm-document.yml",
    "deploy/deploy.sh",
    "deploy/docker-compose.prod.yml",
    "Dockerfile",
    ".dockerignore",
    "build.gradle",
    "settings.gradle",
    "deploy/db-runtime",
    "deploy/scripts/run-ci-gradle.sh",
)


def git(directory, *args):
    return subprocess.check_output(["git", "-C", str(directory), *args]).decode().strip()


def verify(root, runtime, read=git):
    marker = root / MARKER
    if marker.is_symlink() or not marker.is_file() or marker.read_text().strip() != CANDIDATE:
        raise ValueError("unrecognized CI-only runtime")
    if read(runtime, "rev-parse", "HEAD") != CANDIDATE:
        raise ValueError("runtime checkout does not match")
    for folder in (root, runtime):
        if read(folder, "status", "--porcelain", "--untracked-files=no"):
            raise ValueError("dirty runtime source")
    for folder in SAME_TREES:
        if read(root, "rev-parse", "HEAD:" + folder) != read(runtime, "rev-parse", "HEAD:" + folder):
            raise ValueError("incompatible fallback tree: " + folder)
    # The candidate verifies the registry response before accepting an image.
    # Check both workflow blobs explicitly and keep the runtime package identical.
    for folder, expected in (
        (root, "dfa3c3f458f97f57458ec86a3ee8c81f70af8ee1"),
        (runtime, "dfa3c3f458f97f57458ec86a3ee8c81f70af8ee1"),
    ):
        if read(folder, "rev-parse", "HEAD:.github/workflows/deploy.yml") != expected:
            raise ValueError("unexpected publication workflow")
    migrations = "src/main/resources/db/migration"
    for folder in (root, runtime):
        if read(folder, "rev-parse", "HEAD:" + migrations) != read(
            root, "rev-parse", BILLING_BASE + ":" + migrations
        ):
            raise ValueError("unexpected database change")
    workflow = (root / ".github/workflows/deploy.yml").read_text(encoding="utf8")
    if "if [[ -e " + MARKER + " || -L " + MARKER + " ]]; then" not in workflow:
        raise ValueError("missing release interlock")
    print("CI-only V132 fallback matches. No production pin or digest is approved.")


if __name__ == "__main__":
    verify(Path.cwd(), Path.cwd() / "runtime-app")
