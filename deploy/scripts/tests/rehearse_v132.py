"""Restore both isolated runtimes without re-seeding PostgreSQL, Redis or logging in again."""
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time

ROOT = Path("deploy/db-runtime")
IMAGES = ("sairo-be:previous", "sairo-be:runtime", "sairo-be:ci")
MARKER = "BOUNDARY_SESSION_OK"

# Runs only inside probe. The router client and its cookie jar stay in memory.
CONTINUE = '''
    for phase in ("previous", "runtime", "ci"):
        print("BOUNDARY_SESSION_OK", flush=True)
        if input() != phase:
            raise RuntimeError("unexpected checkpoint")
        wait_for_health("member")
        wait_for_health("operator")
        router.request("GET", ops_auth, upstream="operator", statuses=(302,))
        Client("operator").request("GET", "/api/public/launch-offer", statuses=(401, 403))
        Client("member").request("GET", ops_auth, statuses=(401, 403))
        result = router.request("GET", promotion, upstream="member")["application"]
        if result["issuedTrial"] != status["issuedTrial"] or result["canApply"]:
            raise RuntimeError("issued trial or session changed")
        if router.request("POST", f"{promotion}/apply", request, "member") != first:
            raise RuntimeError("replay changed the original result")
    print("BOUNDARY_SESSION_OK", flush=True)
'''


def augment():
    # Change only the disposable test checkout. Keep every original assertion and cleanup.
    def inject(name, anchor, replacement):
        path = ROOT / name
        source = path.read_text()
        if source.count(anchor) != 1:
            raise RuntimeError("unexpected probe source")
        path.write_text(source.replace(anchor, replacement))

    if Path(".git").exists() or not (ROOT / "compose.smoke.yml").is_file():
        raise RuntimeError("use an isolated archive")
    inject("smoke-http.py", '\n\nif __name__ == "__main__":', CONTINUE + '\n\nif __name__ == "__main__":')
    old = '"${compose[@]}" run --rm --no-deps -T probe\n'
    inject("smoke.sh", old, '''python3 "$REHEARSAL_DRIVER" "$project" "$runtime_bundle" &
probe_pid=$!
for ((i=0; i<320; i++)); do
    if [[ -e "$runtime_bundle/ready" ]]; then break; fi
    kill -0 "$probe_pid" || exit 1
    sleep 1
done
[[ -e "$runtime_bundle/ready" ]]
''')
    anchor = '# Direct SQL readback on the other login'
    inject("smoke.sh", anchor, '''touch "$runtime_bundle/rotate"
wait "$probe_pid"
''' + anchor)
    subprocess.run(["bash", "deploy/db-runtime/smoke.sh"], check=True,
                   env={**os.environ, "REHEARSAL_DRIVER": str(Path(__file__).resolve())})


def rotate(project, sync):
    if not re.fullmatch(r"sairo-db-smoke-\d+-\d+", project):
        raise ValueError("expected disposable smoke project")
    docker = ["docker", "--context", "default"]
    compose = docker + ["compose", "-p", project, "-f", str(ROOT / "compose.smoke.yml")]
    def run(args, env=None):
        return subprocess.check_output(args, text=True, env=env, timeout=150).strip()

    def ids(service):
        value = run(compose + ["ps", "-q", service])
        if not re.fullmatch("[a-f0-9]{12,64}", value):
            raise RuntimeError("runtime not running")
        return value

    def confirm(expected):
        target = run(docker + ["image", "inspect", "-f", "{{.Id}}", expected])
        for service in ("member", "operator"):
            actual = run(docker + ["inspect", "-f", "{{.Image}}", ids(service)])
            if not target or target != actual:
                raise RuntimeError("unexpected running image")

    persistence = (ids("db"), ids("redis"))
    confirm("sairo-be:ci")
    probe = subprocess.Popen(compose + ["run", "--rm", "--no-deps", "-T", "probe"],
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    def read_checkpoint():
        signal.alarm(310)
        try:
            for line in probe.stdout:
                if line.strip() == MARKER:
                    return
                if line.startswith("HTTP_PASS "):
                    print(line.strip(), flush=True)
            raise RuntimeError("missing session checkpoint")
        finally:
            signal.alarm(0)
    try:
        read_checkpoint()
        (sync / "ready").touch()
        for _ in range(100):
            if (sync / "rotate").exists():
                break
            time.sleep(1)
        else:
            raise RuntimeError("scheduler checks incomplete")
        for image in IMAGES:
            before = time.monotonic()
            env = {**os.environ, "SAIRO_DB_SMOKE_RUNTIME_IMAGE": image}
            for services in (["member", "operator"], ["router"]):
                run(compose + ["up", "-d", "--no-deps", "--force-recreate", *services], env)
            probe.stdin.write(image.split(":")[1] + "\n")
            probe.stdin.flush()
            read_checkpoint()
            confirm(image)
            if (ids("db"), ids("redis")) != persistence:
                raise RuntimeError("storage replaced during rehearsal")
            print("REHEARSAL_PASS", image, "APP OPS session and replay", round(time.monotonic()-before, 3), flush=True)
        if probe.wait(timeout=30):
            raise RuntimeError("probe failed")
    finally:
        probe.stdin.close()
        probe.stdout.close()


if __name__ == "__main__":
    if sys.argv[1:]:
        rotate(sys.argv[1], Path(sys.argv[2]))
    else:
        augment()
