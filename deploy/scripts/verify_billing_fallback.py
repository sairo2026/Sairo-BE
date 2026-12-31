"""Check a CI-only V132 fallback without moving the approved deployment pin."""
import subprocess
from pathlib import Path


CANDIDATE = "8b06fc89f567a997854f6de238f696d5c4cfdbd6"
BILLING_BASE = "157b7d7e79da873491a04f814c63c9590a8bd215"
MARKER = ".github/compat-runtime-candidate-sha"
SAME_TREES = (
    "src/main",
    "src/test",
    "gradle",
    "gradlew",
    "gradlew.bat",
    ".github/workflows/deploy.yml",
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
