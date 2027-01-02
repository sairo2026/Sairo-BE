#!/usr/bin/env python3
"""Behaviour tests for deploy/deploy.sh using stubbed aws, docker, curl and sleep.

Runs with the stdlib only. Needs bash and jq on PATH. Invoke directly:
`python3 deploy/scripts/tests/test_deploy_script.py -v`
"""
import base64
import gzip
import json
import os
import re
import secrets
import shutil
import subprocess
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

DEPLOY_SCRIPT = Path(__file__).resolve().parents[2] / "deploy.sh"
NEW_TAG = "a" * 40
OLD_TAG = "b" * 40
REPO = "632154834220.dkr.ecr.ap-northeast-2.amazonaws.com/sairo-be"
# 2026-12-01 00:00 KST, when the purchase terms 1.1 revision is in force (V40).
CONSENT_RULE_IN_FORCE_EPOCH = 1796050800
WINDOW_EPOCH = CONSENT_RULE_IN_FORCE_EPOCH + 3600
BEFORE_CONSENT_RULE_EPOCH = CONSENT_RULE_IN_FORCE_EPOCH - 18 * 3600


def kst_epoch(*parts):
    return int(datetime(*parts, tzinfo=timezone(timedelta(hours=9))).timestamp())

AWS_STUB = """#!/usr/bin/env bash
case "$1" in
  ecr) echo token ;;
  sts) echo 111122223333 ;;
  secretsmanager)
    while [ $# -gt 0 ]; do
      if [ "$1" = "--secret-id" ]; then secret="$2"; fi
      shift
    done
    echo "${secret}" >> "${STUB_DIR}/aws-secrets.log"
    name=$(printf '%s' "${secret}" | tr '/' '_')
    jq -c --arg name "${name}" 'if has($name) then .[$name] else error("missing test fixture") end' \
      <<<"${STUB_SECRETS_JSON}"
    ;;
esac
"""

DOCKER_STUB = """#!/usr/bin/env bash
echo "IMAGE_TAG=${IMAGE_TAG:-} $*" >> "${STUB_DIR}/docker.log"
if [ "$1" = "login" ]; then cat > /dev/null; exit 0; fi
if [ -f "${STUB_DIR}/docker-hook" ]; then . "${STUB_DIR}/docker-hook"; fi
case "$*" in
  *" ps -q api"*)
    if [ ! -f "${STUB_DIR}/no-runtime-container" ]; then echo "stub-container-${*: -1}"; fi ;;
  "inspect --format {{.Config.Image}} {{.Image}} "*)
    last="${*: -1}"
    if [ -f "${STUB_DIR}/inspect-hangs" ]; then exec /bin/sleep 60; fi
    counter="${STUB_DIR}/inspect-answers-${last}"
    if [ -f "${counter}" ]; then
      left="$(cat "${counter}")"
      [ "${left}" -gt 0 ] || exit 1
      echo $((left - 1)) > "${counter}"
    fi
    echo "632154834220.dkr.ecr.ap-northeast-2.amazonaws.com/sairo-be:$(cat "${STUB_DIR}/running-${last#stub-}") $(cat "${STUB_DIR}/image-id-${last}" 2>/dev/null || echo sha256:5555555555555555555555555555555555555555555555555555555555555555)" ;;
  "inspect --format {{.Config.Image}}| "*)
    if [ -f "${STUB_DIR}/wrong-member-only" ] && [ "${*: -1}" = stub-container-api-alt ]; then
      echo "example.invalid/other:tag|"
    elif [ -f "${STUB_DIR}/wrong-runtime-image" ]; then echo "example.invalid/other:tag|"
    else echo "${STUB_EXPECTED_IMAGE}|"; fi ;;
  *" ps --status running --status restarting --status paused -q "*)
    if [ -f "${STUB_DIR}/ps-fails" ]; then exit 1; fi
    for word in "$@"; do
      if [ -f "${STUB_DIR}/running-${word}" ]; then echo "stub-${word}"; fi
    done ;;
  "inspect --format {{.Config.Hostname}}| "*) echo "host-${*: -1}|" ;;
  "inspect --format {{.Image}} "*)
    if [ -f "${STUB_DIR}/wrong-image-id" ]; then echo sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
    else echo sha256:5555555555555555555555555555555555555555555555555555555555555555; fi ;;
  "inspect --format {{index .Config.Labels "*agency.sairo.tos-1-2-notice-guard*)
    last="${*: -1}"
    if [ -f "${STUB_DIR}/terms-guard-${last}" ]; then echo true; fi ;;
  "image inspect --format {{index .Config.Labels "*)
    last="${*: -1}"
    case "$*" in
      *agency.sairo.launch-access-gate*)
        if [ ! -f "${STUB_DIR}/unlabelled-launch-${last##*:}" ]; then echo v1; fi ;;
      *agency.sairo.runtime-schema-through*)
        if [ -f "${STUB_DIR}/runtime-schema-unreadable" ]; then exit 1; fi
        if [ -f "${STUB_DIR}/runtime-schema-${last##*:}" ]; then cat "${STUB_DIR}/runtime-schema-${last##*:}"; fi ;;
      *agency.sairo.db-runtime-split*)
        if [ ! -f "${STUB_DIR}/unlabelled-split-${last##*:}" ]; then echo v1; fi ;;
      *)
        if [ ! -f "${STUB_DIR}/unlabelled-${last##*:}" ]; then echo reconsent-aware; fi ;;
    esac ;;
  "image inspect --format {{.Id}} "*)
    if [ -f "${STUB_DIR}/image-id-changes" ]; then . "${STUB_DIR}/image-id-changes"; fi
    if [ ! -f "${STUB_DIR}/image-id-unreadable" ]; then echo sha256:5555555555555555555555555555555555555555555555555555555555555555; fi ;;
  "image inspect --format {{range .RepoDigests}}{{println .}}{{end}} "*)
    echo 'example.invalid/other@sha256:foreign-digest'
    if [ ! -f "${STUB_DIR}/no-ecr-digest" ]; then
      echo '632154834220.dkr.ecr.ap-northeast-2.amazonaws.com/sairo-be@sha256:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd'
    fi ;;
  "exec "*)
    if [ -f "${STUB_DIR}/runtime-metadata-fails" ]; then exit 1; fi
    echo 'IMPLEMENTOR="Eclipse Adoptium"'
    if [ -f "${STUB_DIR}/old-jvm-version" ]; then
      echo 'JAVA_RUNTIME_VERSION="21.0.13+9-LTS"'
    else
      echo 'JAVA_RUNTIME_VERSION="21.0.13.1+2-LTS"'
    fi ;;
  "pull -q "*) exit 0 ;;
  "create --network none "*)
    echo "${4##*:}" > "${STUB_DIR}/created-tag"
    echo "sairo-runtime-grant-fixture" ;;
  "cp sairo-runtime-grant-fixture:/app/app.jar "*)
    if [ -f "${STUB_DIR}/jar-copy-fails" ]; then exit 1; fi
    cat "${STUB_DIR}/classes-$(cat "${STUB_DIR}/created-tag")" > "$3" 2>/dev/null || echo plain > "$3" ;;
  "cp sairo-runtime-grant-fixture:"*)
    cat > "$3/split-apply.sh" <<'RULE'
#!/usr/bin/env bash
set -eu
[ -n "${SAIRO_DB_MIGRATOR_USER}" ]
[ -n "${SAIRO_DB_MIGRATOR_PASSWORD}" ]
if [ "$1" = plan ]; then
  echo "SPLIT plan $2" >> "${STUB_DIR}/docker.log"
  if [ -f "${STUB_DIR}/split-plan-fails" ]; then exit 1; fi
  exit 0
fi
test -f "${STUB_DIR}/migrated"
echo "SPLIT $1" >> "${STUB_DIR}/docker.log"
case "$1" in
  verify)
    if [ -f "${STUB_DIR}/split-verify-fails" ]; then
      [ -f "${STUB_DIR}/reviewed-grants-applied" ]
    fi ;;
  apply)
    [ -f "${STUB_DIR}/reviewed-grant-bundle" ]
    touch "${STUB_DIR}/reviewed-grants-applied" ;;
  *) exit 1 ;;
esac
RULE
    ;;
  *"ps --all --status "*)
    for service in api api-alt api-ops api-ops-alt; do
      if [ -f "${STUB_DIR}/running-${service}" ]; then echo "stub-${service}"; fi
    done ;;
  "run --rm -i "*)
    IFS= read -r opening || true
    if [[ "${opening}" == *"LOCK TABLE public.shedlock, public.import_batch, public.billing_charge_attempt, public.refund_request, public.system_job_run IN SHARE ROW EXCLUSIVE MODE NOWAIT;"* ]]; then
      while IFS= read -r line; do
        if [[ "${line}" == "SELECT 'opened:'"*";" ]]; then break; fi
      done
      echo "FENCE held" >> "${STUB_DIR}/docker.log"
      answers="${STUB_DIR}/fenced-work"
      if [ -s "${answers}" ]; then
        head -n 1 "${answers}"
        sed -i 1d "${answers}"
      else
        echo "imports:0;locks:0;charges:0"
      fi
      echo "opened:'7/42'"
      if IFS= read -r line; then
        [[ "${line}" == *"virtualtransaction IN ('7/42');" ]] || exit 1
        if [ -f "${STUB_DIR}/late-connection" ]; then echo 1 > "${STUB_DIR}/open-connections"; fi
        echo "remaining:$(head -n 1 "${STUB_DIR}/open-transactions" 2>/dev/null || echo 0)"
        if [ -s "${STUB_DIR}/open-transactions" ]; then sed -i 1d "${STUB_DIR}/open-transactions"; fi
        if [ -f "${STUB_DIR}/break-fence" ]; then
          IFS= read -r line
          echo held
          for _ in $(seq 200); do
            if [ -f "${STUB_DIR}/fence-broken" ]; then rm -f "${STUB_DIR}/fence-broken"; exit 1; fi
            /bin/sleep 0.1
          done
        fi
      fi
      answers="$(cat "${STUB_DIR}/hold-lost" 2>/dev/null || echo 9)"
      while IFS= read -r line; do
        if [ "${line}" = "SELECT 'held';" ]; then
          [ "${answers}" -gt 0 ] || break
          answers=$((answers - 1))
          echo held
        fi
      done
      echo "FENCE released" >> "${STUB_DIR}/docker.log"
      exit 0
    fi
    statement="$(printf '%s\n' "${opening}"; cat)"
    case "${statement}" in
      *"SELECT 'exports:'"*) gate=exports; idle=exports:0:0 ;;
      *"SELECT 'connection-limits:'"*) gate=connection-limits; idle=connection-limits:35:25 ;;
      *"SELECT 'free-connections:'"*"'sairo_member_runtime'"*) gate=member-connections; idle=free-connections:12 ;;
      *"SELECT 'free-connections:'"*"'sairo_operator_runtime'"*) gate=operator-connections; idle=free-connections:5 ;;
      *) gate="" ;;
    esac
    if [ -n "${gate}" ]; then
      echo "GATE ${gate}" >> "${STUB_DIR}/docker.log"
      if [ -f "${STUB_DIR}/${gate}-changes" ]; then . "${STUB_DIR}/${gate}-changes"; fi
      if [ -f "${STUB_DIR}/${gate}" ]; then
        head -n 1 "${STUB_DIR}/${gate}"
        if [ "$(wc -l < "${STUB_DIR}/${gate}")" -gt 1 ]; then sed -i 1d "${STUB_DIR}/${gate}"; fi
      else
        echo "${idle}"
      fi
      if [ -f "${STUB_DIR}/${gate}-client-fails" ]; then exit 2; fi
      exit 0
    fi
    printf '%s\n' "${statement}" > "${STUB_DIR}/psql-last-input"
    echo "${PGUSER:-}" >> "${STUB_DIR}/psql-users"
    echo "${PGPASSWORD:-}" >> "${STUB_DIR}/psql-passwords"
    if grep -q "payment-gate:busy" "${STUB_DIR}/psql-last-input"; then
      answers="${STUB_DIR}/payment-gate"
      if [ -f "${answers}" ]; then
        head -n 1 "${answers}"
        if [ "$(wc -l < "${answers}")" -gt 1 ]; then sed -i 1d "${answers}"; fi
      else
        echo "payment-gate:idle"
      fi
      echo "GATE payment" >> "${STUB_DIR}/docker.log"
      if [ -f "${STUB_DIR}/payment-changes" ]; then . "${STUB_DIR}/payment-changes"; fi
      if [ -f "${STUB_DIR}/payment-gate-client-fails" ]; then exit 2; fi
    elif grep -q "WHERE l.name = 'billing-cycle'" "${STUB_DIR}/psql-last-input"; then
      echo "BILLING CYCLE checked" >> "${STUB_DIR}/docker.log"
      [ -z "${STUB_ANSWER_SECONDS:-}" ] || /bin/sleep "${STUB_ANSWER_SECONDS}"
      answers="${STUB_DIR}/billing-cycle"
      if [ -s "${answers}" ]; then
        head -n 1 "${answers}"
        if [ "$(wc -l < "${answers}")" -gt 1 ]; then sed -i 1d "${answers}"; fi
      else
        echo "billing-cycle:idle"
      fi
      if [ -f "${STUB_DIR}/billing-cycle-client-fails" ]; then exit 2; fi
    elif grep -q "FROM public.import_batch b" "${STUB_DIR}/psql-last-input"; then
      if grep -q 'host-stub-api-ops-alt' "${STUB_DIR}/psql-last-input"; then
        echo "checked ops" >> "${STUB_DIR}/work-checks"
      else
        echo "checked app" >> "${STUB_DIR}/work-checks"
      fi
      [ -z "${STUB_ANSWER_SECONDS:-}" ] || /bin/sleep "${STUB_ANSWER_SECONDS}"
      answers="${STUB_DIR}/running-imports"
      if [ -s "${answers}" ]; then
        head -n 1 "${answers}"
        if [ "$(wc -l < "${answers}")" -gt 1 ]; then sed -i 1d "${answers}"; fi
      else
        echo "imports:0;locks:0;charges:0"
      fi
      if [ -f "${STUB_DIR}/running-imports-client-fails" ]; then exit 2; fi
    elif grep -qx "SELECT COALESCE(max(version::int), 0) FROM public.flyway_schema_history" "${STUB_DIR}/psql-last-input"; then
      cat "${STUB_DIR}/flyway-version" 2>/dev/null || echo 63
    elif grep -q "to_regclass('public.customer_exact_phone_pair')" "${STUB_DIR}/psql-last-input"; then
      if [ -f "${STUB_DIR}/v115-pending" ]; then echo t; else echo f; fi
    elif [ -f "${STUB_DIR}/db-check-fail-${PGUSER:-}" ]; then echo f
    elif grep -q 'sairo-split-grants-through' "${STUB_DIR}/psql-last-input" &&
        [ -f "${STUB_DIR}/migrated" ] && [ -f "${STUB_DIR}/db-check-fail-after-migrate" ] && [ ! -f "${STUB_DIR}/reviewed-grants-applied" ]; then echo f
    else echo t; fi ;;
  *"run --rm migrate"*|*"run --rm -e SPRING_FLYWAY_INIT_SQLS="*" migrate"*)
    touch "${STUB_DIR}/migrated"
    if [ -f "${STUB_DIR}/route-lost-after-migrate" ]; then
      printf 'upstream sairo_ops {\n}\n' > "${SAIRO_NGINX_DIR}/conf.d/$(cd "${SAIRO_NGINX_DIR}/conf.d" && grep -l 'upstream sairo_ops' ./* | head -n 1)"
    fi
    exit "$(cat "${STUB_DIR}/migrate-exit" 2>/dev/null || echo 0)" ;;
  *"up -d api-ops-alt"*)
    echo "${IMAGE_TAG}" > "${STUB_DIR}/running-api-ops-alt" ;;
  *"up -d api-ops"*)
    echo "${IMAGE_TAG}" > "${STUB_DIR}/running-api-ops" ;;
  *"up -d api-alt"*)
    echo "${IMAGE_TAG}" > "${STUB_DIR}/current-tag"
    echo "${IMAGE_TAG}" > "${STUB_DIR}/running-api-alt" ;;
  *"up -d api"*)
    echo "${IMAGE_TAG}" > "${STUB_DIR}/current-tag"
    echo "${IMAGE_TAG}" > "${STUB_DIR}/running-api" ;;
  *" stop "*)
    if [ -f "${STUB_DIR}/stop-fails" ]; then
      if [ "$(cat "${STUB_DIR}/stop-fails")" = ended ]; then rm -f "${STUB_DIR}/running-${*: -1}"; fi
      if [ "$(cat "${STUB_DIR}/stop-fails")" = unreadable ]; then touch "${STUB_DIR}/ps-fails"; fi
      if [ "$(cat "${STUB_DIR}/stop-fails")" = hangs ]; then exec /bin/sleep 120; fi
      exit 1
    fi
    if [ -f "${STUB_DIR}/break-fence" ]; then touch "${STUB_DIR}/fence-broken"; /bin/sleep 2; fi
    for word in "$@"; do
      case "${word}" in api|api-alt|api-ops|api-ops-alt) rm -f "${STUB_DIR}/running-${word}" ;; esac
    done ;;
  "image ls "*) cat "${STUB_DIR}/images" 2>/dev/null ;;
  "ps -a "*) cat "${STUB_DIR}/in-use" 2>/dev/null ;;
  "info "*) exit 1 ;;
  "ps -q --filter label=com.docker.compose.service=migrate") cat "${STUB_DIR}/migrate-leftover" 2>/dev/null ;;
  "rmi "*)
    if [ -f "${STUB_DIR}/rmi-fails" ]; then exit 1; fi
    if grep -qxF "$2" "${STUB_DIR}/in-use" 2>/dev/null; then exit 1; fi
    echo "$2" >> "${STUB_DIR}/removed" ;;
  "image prune"*) echo prune >> "${STUB_DIR}/removed" ;;
esac
exit 0
"""

CURL_STUB = """#!/usr/bin/env bash
url=""
for arg in "$@"; do
  case "${arg}" in http*) url="${arg}" ;; esac
done
if [ -f "${STUB_DIR}/curl-hook" ]; then . "${STUB_DIR}/curl-hook"; fi
case "${url}" in
  https://sts.*)
    schedule="${STUB_DIR}/clock-schedule"
    [ -s "${schedule}" ] || exit 28
    case "$(head -n 1 "${schedule}")" in
      down)
        if [ -f "${STUB_DIR}/uptime-when-down" ]; then cp "${STUB_DIR}/uptime-when-down" "${SAIRO_PROC_DIR}/uptime"; fi
        exit 28 ;;
      skewed | garbled | undated | skewed-cut | dated-cut)
        case "$(head -n 1 "${schedule}")" in
          dated-cut) LC_ALL=C date -u -d "@$(cat "${STUB_DIR}/clock-epoch")" '+Date: %a, %d %b %Y %H:%M:%S GMT' ;;
          skewed | skewed-cut) LC_ALL=C date -u -d "@$(( $(cat "${STUB_DIR}/clock-epoch") + 61 ))" '+Date: %a, %d %b %Y %H:%M:%S GMT' ;;
          garbled) echo "Date: not a time" ;;
          undated) echo "HTTP/1.1 200 OK" ;;
        esac
        case "$(head -n 1 "${schedule}")" in *-cut) status=28 ;; *) status=0 ;; esac
        if [ "$(wc -l < "${schedule}")" -gt 1 ]; then sed -i 1d "${schedule}"; fi
        exit "${status}" ;;
    esac
    head -n 1 "${schedule}" > "${STUB_DIR}/clock-epoch"
    if [ "$(wc -l < "${schedule}")" -gt 1 ]; then sed -i 1d "${schedule}"; fi
    remote=$(( $(cat "${STUB_DIR}/clock-epoch") + $(cat "${STUB_DIR}/clock-skew" 2>/dev/null || echo 0) ))
    LC_ALL=C date -u -d "@${remote}" '+Date: %a, %d %b %Y %H:%M:%S GMT'
    exit 0 ;;
  *:8099/route)
    if [ -f "${STUB_DIR}/late-connection-at-route" ] && [ "$(grep '^FENCE ' "${STUB_DIR}/docker.log" | tail -n 1)" = "FENCE held" ]; then
      echo 1 > "${STUB_DIR}/open-connections"
    fi
    if [ -f "${STUB_DIR}/stale-route" ] && grep -qF "$(cat "${STUB_DIR}/stale-route")" "${SAIRO_NGINX_DIR}/conf.d/"*; then
      echo stale
    else
      sed -n 's/^ *return 200 "\\(route-[0-9a-z-]*\\)";$/\\1/p' "${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf"
    fi
    exit 0 ;;
  *:8099/*)
    printf '%s' "$(cat "${STUB_DIR}/maintenance-code" 2>/dev/null || echo 503)"
    exit 0 ;;
esac
case "${url}" in
  *:8081/*) slot=running-api-alt ;;
  *:8082/*) slot=running-api-ops ;;
  *:8083/*) slot=running-api-ops-alt ;;
  *) slot=running-api ;;
esac
current=$(cat "${STUB_DIR}/${slot}" 2>/dev/null || echo none)
healthy="${STUB_DIR}/healthy-tags"
if [[ "${slot}" == running-api-ops* ]] && [ -f "${STUB_DIR}/healthy-ops-tags" ]; then
  healthy="${STUB_DIR}/healthy-ops-tags"
fi
ready=true
grep -qx "${current}" "${healthy}" 2>/dev/null || ready=false
if [ -f "${STUB_DIR}/not-ready" ] && [[ "${url}" == *":$(cat "${STUB_DIR}/not-ready")/"* ]]; then ready=false; fi
failing=false
if [ -f "${STUB_DIR}/fail-after-member-switch" ] && grep -q '127.0.0.1:8081 max_fails=0;' "${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf"; then
  touch "${STUB_DIR}/member-switched"
fi
if [ -f "${STUB_DIR}/member-switched" ] && grep -qF ":$(printf '%s' "${url}" | sed 's/.*:\\([0-9]*\\)\\/.*/\\1/')" "${STUB_DIR}/fail-after-member-switch"; then
  failing=true
elif [ -f "${STUB_DIR}/probe-fail-once" ] && [[ "${url}" == *":$(cat "${STUB_DIR}/probe-fail-once")/"* ]]; then
  rm -f "${STUB_DIR}/probe-fail-once"
  failing=true
elif [ -f "${STUB_DIR}/probe-fail" ] && [[ "${url}" == *":$(cat "${STUB_DIR}/probe-fail")/"* ]]; then
  failing=true
fi
case "$* " in
  *"%{http_code}"*)
    if [ -f "${STUB_DIR}/abort-probe" ] && [[ "${url}" == *":$(cat "${STUB_DIR}/abort-probe")/"* ]]; then
      printf 401
      exit 28
    fi
    if [ "${failing}" = true ]; then
      printf 500
    elif [ "${current}" = none ]; then
      printf 000
    elif [[ "${url}" == */actuator/health/readiness ]]; then
      if [ "${ready}" = true ]; then printf 200; else printf 503; fi
    else
      printf 401
    fi
    exit 0 ;;
esac
count=$(cat "${STUB_DIR}/curl-count" 2>/dev/null || echo 0)
echo $((count + 1)) > "${STUB_DIR}/curl-count"
if grep -qx "$((count + 1))" "${STUB_DIR}/curl-fail-calls" 2>/dev/null; then exit 1; fi
[ "${ready}" = true ] && [ "${failing}" = false ] || exit 1
if [ -f "${STUB_DIR}/health-down" ] && [[ "${url}" == *":$(cat "${STUB_DIR}/health-down")/actuator/health" ]]; then exit 22; fi
if [ -f "${STUB_DIR}/invalid-url" ] && [[ "${url}" == *"$(cat "${STUB_DIR}/invalid-url")" ]]; then
  cat "${STUB_DIR}/health-reply"
else
  printf '%s\\n200' '{"status":"UP","groups":["readiness"]}'
fi
"""

# `nginx -t` fails while the file named by the stub's `nginx-reject` token
# appears anywhere under the nginx directory.
NGINX_STUB = """#!/usr/bin/env bash
case "$1" in
  -t)
    if [ -f "${STUB_DIR}/nginx-reject" ] \\
      && grep -rqF "$(cat "${STUB_DIR}/nginx-reject")" "${SAIRO_NGINX_DIR}"; then
      echo "nginx: configuration file test failed" >&2
      exit 1
    fi
    if [ -f "${STUB_DIR}/slow-nginx" ]; then mv "${STUB_DIR}/slow-nginx" "${STUB_DIR}/clock-epoch"; fi
    echo "NGINX test" >> "${STUB_DIR}/docker.log" ;;
  -s) echo "NGINX reload" >> "${STUB_DIR}/docker.log" ;;
esac
exit 0
"""

SYSTEMCTL_STUB = """#!/usr/bin/env bash
echo "NGINX reload" >> "${STUB_DIR}/docker.log"
if [ -f "${STUB_DIR}/reload-hook" ]; then . "${STUB_DIR}/reload-hook"; fi
exit 0
"""

DF_STUB = """#!/usr/bin/env bash
if [ -f "${STUB_DIR}/removed" ] && [ -f "${STUB_DIR}/df-free-mb-after-prune" ]; then
  free=$(cat "${STUB_DIR}/df-free-mb-after-prune")
else
  free=$(cat "${STUB_DIR}/df-free-mb" 2>/dev/null || echo 999999)
fi
echo "Filesystem 1024-blocks Used Available Capacity Mounted"
echo "x 0 0 $((free * 1024)) 0% /"
"""

SLEEP_STUB = """#!/usr/bin/env bash
exit 0
"""

DATE_STUB = """#!/usr/bin/env bash
if [ "$*" = "-u +%s" ] && [ -s "${STUB_DIR}/clock-epoch" ]; then
  cat "${STUB_DIR}/clock-epoch"
  exit 0
fi
exec /usr/bin/date "$@"
"""

SS_STUB = """#!/usr/bin/env bash
echo "SS $*" >> "${STUB_DIR}/docker.log"
if [ -f "${STUB_DIR}/ss-fails" ]; then exit 1; fi
remaining=$(cat "${STUB_DIR}/open-connections" 2>/dev/null || echo 0)
if [ "${remaining}" -gt 0 ]; then
  echo "ESTAB 0 0 127.0.0.1:50000 127.0.0.1:8080"
  echo $((remaining - 1)) > "${STUB_DIR}/open-connections"
fi
"""

DB_SECRET = {
    "host": "db.invalid",
    "port": 5432,
    "dbname": "sairo",
    "username": "user",
    "password": "pw",
}

APP_SECRETS = {
    "restApiKey": "k",
    "clientSecret": "k",
    "hmacSecret": "k",
    "adminKey": "k",
    "appId": 1,
    "authTicketSecret": "k",
    "authRateLimitHmacSecret": "k",
    "authKakaoKeyHmacSecret": "k",
    "authUnsubscribeSecret": "k",
    "authKakaoKeyEncryptionSecret": "k",
    "billingKeyEncryptionSecret": "k",
    "redisPassword": "Zy9_-" * 8,
    "mailProvider": "ses",
}


@unittest.skipUnless(
    shutil.which("bash") and shutil.which("jq"), "bash and jq are required"
)
class DeployScriptTests(unittest.TestCase):
    default_clock = None

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="deploy-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.stub = self.tmp / "stub"
        self.bin = self.tmp / "bin"
        self.deploy_dir = self.tmp / "deploy"
        self.nginx_dir = self.tmp / "nginx"
        for directory in (self.stub, self.bin, self.deploy_dir, self.nginx_dir):
            directory.mkdir()
        (self.nginx_dir / "conf.d").mkdir()
        for name, body in (
            ("aws", AWS_STUB),
            ("docker", DOCKER_STUB),
            ("curl", CURL_STUB),
            ("sleep", SLEEP_STUB),
            ("df", DF_STUB),
            ("nginx", NGINX_STUB),
            ("systemctl", SYSTEMCTL_STUB),
            ("date", DATE_STUB),
            ("ss", SS_STUB),
        ):
            path = self.bin / name
            path.write_text(body, encoding="utf-8", newline="\n")
            path.chmod(0o755)
        self.secrets = {
            "sairo_db_app": DB_SECRET,
            "sairo_db_migrator": DB_SECRET,
            "sairo_be_app-secrets": APP_SECRETS,
        }

    def write_secret(self, name, value):
        self.secrets[name] = value

    def set_healthy(self, *tags):
        (self.stub / "healthy-tags").write_text("\n".join(tags) + "\n", encoding="utf-8")

    def set_clock(self, epoch):
        schedule = self.stub / "clock-schedule"
        current = schedule.read_text(encoding="utf-8") if schedule.exists() else None
        if (self.stub / "clock-missing").exists() or current not in (None, self.default_clock):
            return
        self.default_clock = f"{epoch if epoch.isdigit() else WINDOW_EPOCH}\n"
        schedule.write_text(self.default_clock, encoding="utf-8")

    def run_deploy(self, tag=NEW_TAG, extra_env=None, *, ssm_lock=False, script=DEPLOY_SCRIPT):
        env = dict(os.environ)
        env.update(
            {
                "PATH": f"{self.bin}{os.pathsep}{env['PATH']}",
                "STUB_DIR": self.stub.as_posix(),
                "SAIRO_DEPLOY_DIR": self.deploy_dir.as_posix(),
                "SAIRO_NGINX_DIR": self.nginx_dir.as_posix(),
                "SAIRO_PROC_DIR": (self.tmp / "proc").as_posix(),
                "SAIRO_MEMINFO_FILE": (self.stub / "meminfo").as_posix(),
                "STUB_EXPECTED_IMAGE": f"{REPO}:{tag}",
                "STUB_SECRETS_JSON": json.dumps(self.secrets),
                "SAIRO_DEPLOY_NOW_EPOCH": str(WINDOW_EPOCH),
            }
        )
        env.update(extra_env or {})
        self.set_clock(env["SAIRO_DEPLOY_NOW_EPOCH"])
        bash = os.environ.get("DEPLOY_TEST_BASH", "bash")
        command = [bash, script.as_posix(), tag]
        if ssm_lock:
            command = [
                bash, "-ec",
                'exec 9>"$SAIRO_DEPLOY_DIR/.sairo-deploy.lock"; flock -n 9; exec "$@"',
                "ssm-installer",
                *command,
            ]
        return subprocess.run(
            command,
            env=env,
            capture_output=True,
            text=True,
            timeout=300,
        )

    def docker_log(self):
        path = self.stub / "docker.log"
        return path.read_text(encoding="utf-8") if path.exists() else ""

    def curl_count(self):
        path = self.stub / "curl-count"
        return int(path.read_text(encoding="utf-8")) if path.exists() else 0

    def read(self, name):
        return (self.deploy_dir / name).read_text(encoding="utf-8").strip()

    def test_healthy_deploy_records_last_good_and_verified_marker(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)
        self.assertEqual(self.read("last-good-verified"), NEW_TAG)

    def test_deploy_continues_with_the_lock_held_by_ssm_installer(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy(ssm_lock=True)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("last-good-verified"), NEW_TAG)

    def test_missing_runtime_container_is_reported_without_blocking_deploy(self):
        self.set_healthy(NEW_TAG)
        (self.stub / "no-runtime-container").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("runtime identity unavailable", result.stdout)
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_runtime_metadata_failure_is_not_reported_as_verified_jvm(self):
        self.set_healthy(NEW_TAG)
        (self.stub / "runtime-metadata-fails").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("runtime JVM release metadata unavailable", result.stdout)
        self.assertNotIn("runtime JVM: JAVA_RUNTIME_VERSION", result.stdout)
        self.assertNotIn("runtime identity VERIFIED", result.stdout)

    def test_wrong_runtime_image_is_not_reported_as_verified(self):
        self.set_healthy(NEW_TAG)
        (self.stub / "wrong-runtime-image").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("runtime identity UNVERIFIED", result.stdout)
        self.assertNotIn("runtime identity VERIFIED", result.stdout)

    def test_wrong_runtime_image_id_is_not_reported_as_verified(self):
        self.set_healthy(NEW_TAG)
        (self.stub / "wrong-image-id").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("runtime identity UNVERIFIED", result.stdout)

    def test_missing_ecr_digest_is_not_reported_as_verified(self):
        self.set_healthy(NEW_TAG)
        (self.stub / "no-ecr-digest").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("runtime image digest: unavailable", result.stdout)
        self.assertIn("runtime identity UNVERIFIED", result.stdout)

    def test_old_jvm_version_is_not_reported_as_verified(self):
        self.set_healthy(NEW_TAG)
        (self.stub / "old-jvm-version").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("runtime identity UNVERIFIED", result.stdout)
        self.assertNotIn("runtime identity VERIFIED", result.stdout)

    def test_unverified_previous_tag_is_not_used_for_rollback(self):
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertNotIn(f"IMAGE_TAG={OLD_TAG} compose", self.docker_log())
        self.assertIn("no verified rollback target", result.stderr)
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)
        self.assertFalse((self.deploy_dir / "last-good-verified").exists())

    def test_first_deploy_without_any_previous_tag_reports_failure_and_leaves_api_running(self):
        self.set_healthy()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("no verified rollback target", result.stderr)
        self.assertIn("logs --tail 80 api", self.docker_log())
        self.assertNotIn("stop api", self.docker_log())

    def test_verified_previous_tag_is_rolled_back_to(self):
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn(f"rolling back to {OLD_TAG}", result.stdout)
        self.assertIn(f"rollback to {OLD_TAG} is healthy", result.stdout)
        self.assertEqual((self.stub / "current-tag").read_text(encoding="utf-8").strip(), OLD_TAG)

    def test_verified_marker_for_a_different_tag_does_not_authorize_rollback(self):
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text("c" * 40 + "\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertNotIn("rolling back", result.stdout)

    def test_image_without_consent_rule_is_refused_once_the_revision_is_in_force(self):
        self.set_healthy(NEW_TAG)
        (self.stub / f"unlabelled-{NEW_TAG}").touch()

        result = self.run_deploy(
            extra_env={"SAIRO_DEPLOY_NOW_EPOCH": str(CONSENT_RULE_IN_FORCE_EPOCH)}
        )

        self.assertEqual(result.returncode, 1)
        self.assertIn("predates the reconsent-aware purchase consent check", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertNotIn("up -d", self.docker_log())

    def test_image_without_consent_rule_is_allowed_before_the_revision_and_any_labelled_deploy(self):
        self.set_healthy(NEW_TAG)
        (self.stub / f"unlabelled-{NEW_TAG}").touch()

        result = self.run_deploy(
            extra_env={"SAIRO_DEPLOY_NOW_EPOCH": str(BEFORE_CONSENT_RULE_EPOCH)}
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((self.deploy_dir / "consent-rule-required").exists())

    def test_healthy_labelled_deploy_makes_later_unlabelled_images_refused(self):
        self.set_healthy(NEW_TAG, OLD_TAG)
        early = {"SAIRO_DEPLOY_NOW_EPOCH": str(BEFORE_CONSENT_RULE_EPOCH)}

        first = self.run_deploy(extra_env=early)
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertTrue((self.deploy_dir / "consent-rule-required").exists())

        (self.stub / f"unlabelled-{OLD_TAG}").touch()
        second = self.run_deploy(tag=OLD_TAG, extra_env=early)

        self.assertEqual(second.returncode, 1)
        self.assertIn("predates the reconsent-aware purchase consent check", second.stderr)
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_override_allows_an_image_without_consent_rule(self):
        self.set_healthy(NEW_TAG)
        (self.stub / f"unlabelled-{NEW_TAG}").touch()

        result = self.run_deploy(
            extra_env={
                "SAIRO_DEPLOY_NOW_EPOCH": str(CONSENT_RULE_IN_FORCE_EPOCH),
                "ALLOW_PRE_CONSENT_RULE_IMAGE": "true",
            }
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("allowed by ALLOW_PRE_CONSENT_RULE_IMAGE", result.stderr)

    def test_automatic_rollback_to_an_image_without_consent_rule_is_refused(self):
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.stub / f"unlabelled-{OLD_TAG}").touch()
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(
            extra_env={"SAIRO_DEPLOY_NOW_EPOCH": str(CONSENT_RULE_IN_FORCE_EPOCH)}
        )

        self.assertEqual(result.returncode, 1)
        self.assertIn(f"automatic rollback to {OLD_TAG} refused", result.stderr)
        self.assertNotIn(f"IMAGE_TAG={OLD_TAG} compose", self.docker_log())
        self.assertEqual((self.stub / "current-tag").read_text(encoding="utf-8").strip(), NEW_TAG)

    def test_target_without_launch_gate_is_refused_before_running_migrations(self):
        (self.stub / f"unlabelled-launch-{NEW_TAG}").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("cannot enforce the external launch gates", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertNotIn("up -d", self.docker_log())

    def test_initial_launch_gate_rollout_refuses_to_replace_legacy_slot_in_place(self):
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.stub / f"unlabelled-launch-{OLD_TAG}").touch()

        result = self.run_deploy(extra_env={"DEPLOY_MODE": "in-place"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("initial launch-gate rollout requires blue/green", result.stderr)
        self.assertNotIn("up -d", self.docker_log())

    def test_failed_initial_launch_gate_rollout_leaves_legacy_slot_running_and_reports_hold(self):
        self.prepare_managed_nginx(port="8080")
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.stub / f"unlabelled-launch-{OLD_TAG}").touch()
        self.set_healthy(OLD_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("keep external onboarding on hold", result.stderr)
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual(self.started(), ["api-alt"])
        self.assertNotIn(["api"], self.stopped())

    def test_invalid_deploy_clock_override_is_rejected(self):
        result = self.run_deploy(extra_env={"SAIRO_DEPLOY_NOW_EPOCH": "soon"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("SAIRO_DEPLOY_NOW_EPOCH must be", result.stderr)

    def test_default_health_wait_allows_sixty_attempts(self):
        self.set_healthy()

        self.run_deploy()

        self.assertEqual(self.curl_count(), 60)

    def test_health_wait_can_be_set_by_environment(self):
        self.set_healthy()

        self.run_deploy(extra_env={"HEALTH_WAIT_SECONDS": "30"})

        self.assertEqual(self.curl_count(), 10)

    def test_health_wait_can_be_set_by_secret_field(self):
        self.set_healthy()
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "healthWaitSeconds": 45})

        self.run_deploy()

        self.assertEqual(self.curl_count(), 15)

    def test_out_of_range_health_wait_is_rejected_before_deploying(self):
        for value in ("5", "901", "abc"):
            with self.subTest(value=value):
                result = self.run_deploy(extra_env={"HEALTH_WAIT_SECONDS": value})

                self.assertEqual(result.returncode, 1)
                self.assertIn("health wait must be an integer", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def read_env_lines(self):
        return (self.deploy_dir / "env" / "app.env").read_text(encoding="utf-8").splitlines()

    def test_enterprise_quote_acceptance_defaults_to_closed_on_production_target(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(
            "SAIRO_SUPPORT_ENTERPRISE_QUOTE_ACCEPTANCE_ENABLED=false", self.read_env_lines()
        )

    def test_enterprise_quote_acceptance_requires_boolean_secret_field(self):
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "enterpriseQuoteAcceptanceEnabled": "true"}
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("enterpriseQuoteAcceptanceEnabled must be a boolean", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_enabled_enterprise_quote_acceptance_requires_split_runtime(self):
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "enterpriseQuoteAcceptanceEnabled": True}
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn(
            "enterprise quote acceptance requires the separated database runtimes", result.stderr
        )
        self.assertNotIn("up -d api", self.docker_log())

    def test_enterprise_lead_intake_defaults_to_closed(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(
            "SAIRO_SUPPORT_ENTERPRISE_LEAD_INTAKE_ENABLED=false", self.read_env_lines()
        )

    def test_enterprise_lead_intake_rejects_invalid_or_unseparated_settings(self):
        for value, expected in (
            ("true", "enterpriseLeadIntakeEnabled must be a boolean"),
            (True, "enterprise lead intake requires the separated database runtimes"),
        ):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets", {**APP_SECRETS, "enterpriseLeadIntakeEnabled": value}
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(expected, result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_startup_warmup_defaults_to_on(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_WARMUP_ENABLED=true", self.read_env_lines())

    def test_startup_warmup_can_be_switched_off_from_the_secret(self):
        self.set_healthy(NEW_TAG)
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "startupWarmupEnabled": False})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_WARMUP_ENABLED=false", self.read_env_lines())

    def test_startup_warmup_switch_must_be_a_boolean(self):
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "startupWarmupEnabled": "false"})

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("startupWarmupEnabled must be a boolean", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_deferred_visit_customer_defaults_to_off(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_VISIT_DEFERRED_CUSTOMER_ENABLED=false", self.read_env_lines())

    def test_deferred_visit_customer_can_be_switched_on_from_the_secret(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "visitDeferredCustomerEnabled": True}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_VISIT_DEFERRED_CUSTOMER_ENABLED=true", self.read_env_lines())

    def test_deferred_visit_customer_switch_must_be_a_boolean(self):
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "visitDeferredCustomerEnabled": "true"}
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("visitDeferredCustomerEnabled must be a boolean", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_toss_fields_are_delivered_to_app_env(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "tossSecretKey": "test_sk_fakeKey123", "tossWebhookSecret": "fake-hook"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("TOSS_SECRET_KEY=test_sk_fakeKey123", lines)
        self.assertIn("TOSS_WEBHOOK_SECRET=fake-hook", lines)
        self.assertNotIn("test_sk_fakeKey123", result.stdout + result.stderr)

    def test_missing_toss_fields_become_empty_values(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("TOSS_SECRET_KEY=", lines)
        self.assertIn("TOSS_WEBHOOK_SECRET=", lines)

    def test_single_toss_credential_cannot_switch_to_live_even_without_charging(self):
        for charging_started in (False, True):
            with self.subTest(charging_started=charging_started):
                key = "live_sk_fakeKey123"
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "tossSecretKey": key, "billingChargingStarted": charging_started},
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("LIVE requires routing", result.stderr)
                self.assertNotIn(key, result.stdout + result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_live_credentials_are_a_separate_gateway_with_routing_closed_by_default(self):
        self.set_healthy(NEW_TAG)
        key = "live_sk_fakeKey123"
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "tossLiveSecretKey": key, "tossLiveMerchantId": "mid_fake1"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn(f"TOSS_LIVE_SECRET_KEY={key}", lines)
        self.assertIn("TOSS_LIVE_MERCHANT_ID=mid_fake1", lines)
        self.assertIn("TOSS_LIVE_ROUTING_ENABLED=false", lines)
        self.assertIn("TOSS_SECRET_KEY=", lines)
        self.assertIn("SAIRO_BILLING_CHARGING_STARTED=false", lines)
        self.assertNotIn(key, result.stdout + result.stderr)

    def test_file_retention_delete_switch_defaults_to_off(self):
        self.set_healthy(NEW_TAG)
        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_FILE_RETENTION_DELETE_ENABLED=false", self.read_env_lines())

    def test_file_retention_delete_switch_is_delivered_when_on(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "fileRetentionDeleteEnabled": True}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_FILE_RETENTION_DELETE_ENABLED=true", self.read_env_lines())

    def test_file_retention_delete_switch_rejects_other_values(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "fileRetentionDeleteEnabled": "yes"}
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("fileRetentionDeleteEnabled must be true or false", result.stderr)

    def test_legal_notice_enforcement_defaults_to_off(self):
        self.set_healthy(NEW_TAG)
        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_LEGAL_NOTICE_ENFORCED=false", self.read_env_lines())

    def test_legal_notice_enforcement_is_delivered_when_on(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "legalNoticeEnforced": True}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_LEGAL_NOTICE_ENFORCED=true", self.read_env_lines())

    def test_legal_notice_enforcement_rejects_other_values(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "legalNoticeEnforced": "yes"}
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("legalNoticeEnforced must be true or false", result.stderr)

    def test_live_routing_and_blocked_issuers_are_delivered(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {
                **APP_SECRETS,
                "tossLiveSecretKey": "live_sk_fakeKey123",
                "tossLiveMerchantId": "mid_fake1",
                "tossLiveRoutingEnabled": True,
                "tossLiveClientKey": "live_ck_fakePub2",
                "billingBlockedCardIssuers": ["51", "삼성"],
            },
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("TOSS_LIVE_ROUTING_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_BLOCKED_CARD_ISSUERS=51,삼성", lines)

    def test_public_client_keys_are_delivered_and_validated(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "tossClientKey": "test_ck_fakePub1", "tossLiveClientKey": "live_ck_fakePub2"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("TOSS_CLIENT_KEY=test_ck_fakePub1", lines)
        self.assertIn("TOSS_LIVE_CLIENT_KEY=live_ck_fakePub2", lines)

    def test_invalid_public_client_keys_are_rejected(self):
        for extra, message in (
            ({"tossClientKey": "live_ck_fakePub"}, "tossClientKey must start with"),
            ({"tossLiveClientKey": "test_ck_fakePub"}, "tossLiveClientKey must start with"),
            ({"tossLiveClientKey": "live_ck_bad!key"}, "tossLiveClientKey must start with"),
        ):
            with self.subTest(message=message):
                self.set_healthy(NEW_TAG)
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, **extra})

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
    def test_blocked_issuers_default_to_empty(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_BILLING_BLOCKED_CARD_ISSUERS=", self.read_env_lines())

    def test_invalid_live_credentials_are_rejected_without_echoing_the_value(self):
        cases = (
            ({"tossLiveSecretKey": "test_sk_fakeKey123", "tossLiveMerchantId": "m"}, "tossLiveSecretKey must start with"),
            ({"tossLiveSecretKey": "live_sk_fake!Key", "tossLiveMerchantId": "m"}, "tossLiveSecretKey must start with"),
            ({"tossLiveSecretKey": "live_sk_fakeKey123"}, "tossLiveMerchantId is required"),
            ({"tossLiveRoutingEnabled": True}, "tossLiveRoutingEnabled requires tossLiveSecretKey"),
            (
                {
                    "tossLiveSecretKey": "live_sk_fakeKey123",
                    "tossLiveMerchantId": "m",
                    "tossLiveRoutingEnabled": True,
                },
                "tossLiveRoutingEnabled requires tossLiveClientKey",
            ),
            (
                {
                    "tossLiveSecretKey": "live_sk_fakeKey123",
                    "tossLiveMerchantId": "m",
                    "tossLiveRoutingEnabled": "yes",
                },
                "tossLiveRoutingEnabled must be true or false",
            ),
        )
        for extra, message in cases:
            with self.subTest(message=message, extra=sorted(extra)):
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, **extra})

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn(message, result.stderr)
                self.assertNotIn("fakeKey", result.stdout + result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_guest_consent_controls_default_to_closed(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_PRIVACY_GUEST_CONSENT_ENABLED=false", lines)
        self.assertIn("SAIRO_PRIVACY_GUEST_CONSENT_CUSTOMER_EMAIL_GATE=false", lines)
        self.assertIn("SAIRO_PRIVACY_GUEST_CONSENT_SUBJECT_HMAC_SECRET=", lines)

    def test_guest_consent_controls_are_delivered_when_configured(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {
                **APP_SECRETS,
                "privacyGuestConsentEnabled": True,
                "privacyGuestConsentCustomerEmailGate": True,
                "guestConsentSubjectHmacSecret": "guest-subject-key",
            },
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_PRIVACY_GUEST_CONSENT_ENABLED=true", lines)
        self.assertIn("SAIRO_PRIVACY_GUEST_CONSENT_CUSTOMER_EMAIL_GATE=true", lines)
        self.assertIn("SAIRO_PRIVACY_GUEST_CONSENT_SUBJECT_HMAC_SECRET=guest-subject-key", lines)

    def test_guest_consent_enabled_without_a_subject_key_is_refused(self):
        for extra in (
            {},
            {"guestConsentSubjectHmacSecret": ""},
            {"guestConsentSubjectHmacSecret": "   "},
        ):
            with self.subTest(extra=extra):
                self.set_healthy(NEW_TAG)
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "privacyGuestConsentEnabled": True, **extra},
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(
                    "privacyGuestConsentEnabled requires guestConsentSubjectHmacSecret",
                    result.stderr,
                )
                self.assertNotIn("up -d api", self.docker_log())

    def test_guest_consent_disabled_without_a_subject_key_still_deploys(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "privacyGuestConsentEnabled": False}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)

    def test_retention_extended_targets_default_to_closed(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_PRIVACY_RETENTION_EXTENDED_TARGETS_ENABLED=false", self.read_env_lines())

    def test_retention_extended_targets_are_delivered_when_configured(self):
        for value in (True, False):
            with self.subTest(value=value):
                self.set_healthy(NEW_TAG)
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "privacyRetentionExtendedTargetsEnabled": value},
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(
                    f"SAIRO_PRIVACY_RETENTION_EXTENDED_TARGETS_ENABLED={str(value).lower()}",
                    self.read_env_lines(),
                )

    def test_retention_extended_targets_reach_both_split_runtimes(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split(privacyRetentionExtendedTargetsEnabled=True)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        line = "SAIRO_PRIVACY_RETENTION_EXTENDED_TARGETS_ENABLED=true"
        self.assertIn(line, self.env_lines("app.env"))
        self.assertIn(line, self.env_lines("ops.env"))

    def test_retention_extended_targets_reject_non_boolean_values(self):
        for value in ("true", "yes", 1, "false"):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "privacyRetentionExtendedTargetsEnabled": value},
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(
                    "privacyRetentionExtendedTargetsEnabled must be a boolean", result.stderr
                )
                self.assertNotIn("up -d api", self.docker_log())

    def test_privacy_subprocessing_controls_default_to_closed(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_ENABLED=false", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_CUSTOMER_EMAIL_GATE=false", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_GRACE_ENDS_ON=", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_EFFECTIVE_ON=", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_POST_GRACE_POLICY=UNDECIDED", lines)

    def test_privacy_subprocessing_controls_are_delivered_when_configured(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {
                **APP_SECRETS,
                "launchCustomerIntake": True,
                "privacySubprocessingConsentEnabled": True,
                "privacySubprocessingCustomerEmailGate": True,
                "privacySubprocessingGraceEndsOn": "2027-01-31",
                "privacySubprocessingEffectiveOn": "2027-01-01",
                "privacySubprocessingPostGracePolicy": "RESTRICT_NEW_CUSTOMER_DATA_WRITES",
            },
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_LAUNCH_CUSTOMER_INTAKE=true", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_ENABLED=true", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_CUSTOMER_EMAIL_GATE=true", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_GRACE_ENDS_ON=2027-01-31", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_EFFECTIVE_ON=2027-01-01", lines)
        self.assertIn("SAIRO_PRIVACY_SUBPROCESSING_CONSENT_POST_GRACE_POLICY=RESTRICT_NEW_CUSTOMER_DATA_WRITES", lines)

    def test_customer_intake_requires_the_subprocessing_restriction_and_dates(self):
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "launchCustomerIntake": True})

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("launchCustomerIntake requires an active subprocessing restriction", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_tos12_notice_and_publication_are_separate(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_LEGAL_TOS_12_NOTICE_ENABLED=false", self.read_env_lines())
        self.assertIn("SAIRO_LEGAL_TOS_12_PUBLICATION_ENABLED=false", self.read_env_lines())

        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "tos12PublicationEnabled": True}
        )
        result = self.run_deploy()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("terms 1.2 publication requires the approved notice stage", result.stderr)

        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "tos12NoticeEnabled": True})
        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_LEGAL_TOS_12_NOTICE_ENABLED=true", self.read_env_lines())
        self.assertIn("SAIRO_LEGAL_TOS_12_PUBLICATION_ENABLED=false", self.read_env_lines())

        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "tos12NoticeEnabled": "true"})
        result = self.run_deploy()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("tos12NoticeEnabled must be a boolean", result.stderr)

    def test_privacy_subprocessing_controls_reject_malformed_values(self):
        for key, value in (
            ("privacySubprocessingConsentEnabled", "yes"),
            ("privacySubprocessingGraceEndsOn", "2027/01/31"),
            ("privacySubprocessingEffectiveOn", "soon"),
            ("privacySubprocessingPostGracePolicy", "block"),
        ):
            with self.subTest(key=key):
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, key: value})

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(key, result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_photo_and_import_controls_default_to_closed(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_PROPERTY_PHOTO_PART_UPLOAD_ENABLED=false", lines)
        self.assertIn("SAIRO_PROPERTY_PHOTO_DELETION_RETRY_ENABLED=false", lines)
        self.assertIn("SAIRO_MIGRATION_SESSIONS_ENABLED=false", lines)
        self.assertIn("SAIRO_IMPORT_LARGE_UPLOAD_ENABLED=false", lines)
        self.assertIn("SAIRO_IMPORT_XLS_CHUNKS_ENABLED=false", lines)
        self.assertIn("SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES=52428800", lines)
        self.assertIn("SAIRO_MIGRATION_PREVIEW_SLOTS=2", lines)

    def test_photo_deletion_retry_opens_alone(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "propertyPhotoDeletionRetryEnabled": True}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_PROPERTY_PHOTO_DELETION_RETRY_ENABLED=true", lines)
        self.assertIn("SAIRO_PROPERTY_PHOTO_PART_UPLOAD_ENABLED=false", lines)

    def test_import_controls_are_delivered_when_configured(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {
                **APP_SECRETS,
                "migrationSessionsEnabled": True,
                "importLargeUploadEnabled": True,
                "importXlsChunksEnabled": True,
                "importLargeUploadMaxBytes": 209715200,
                "migrationPreviewSlots": 1,
            },
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_MIGRATION_SESSIONS_ENABLED=true", lines)
        self.assertIn("SAIRO_IMPORT_LARGE_UPLOAD_ENABLED=true", lines)
        self.assertIn("SAIRO_IMPORT_XLS_CHUNKS_ENABLED=true", lines)
        self.assertIn("SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES=209715200", lines)
        self.assertIn("SAIRO_MIGRATION_PREVIEW_SLOTS=1", lines)

    IMPORT_SWITCHES = {
        "SAIRO_MIGRATION_SESSIONS_ENABLED": ("false", "true"),
        "SAIRO_IMPORT_LARGE_UPLOAD_ENABLED": ("false", "true"),
        "SAIRO_IMPORT_XLS_CHUNKS_ENABLED": ("false", "true"),
        "SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES": ("52428800", "104857600"),
        "SAIRO_MIGRATION_PREVIEW_SLOTS": ("2", "1"),
    }

    def deploy_split_imports(self, **fields):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split(**fields)
        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        return [sorted(line for line in self.env_lines(name) if line.split("=")[0] in self.IMPORT_SWITCHES)
                for name in ("app.env", "ops.env")]

    def test_import_defaults_reach_both_runtimes(self):
        member, operator = self.deploy_split_imports()
        self.assertEqual(member, sorted(f"{name}={off}" for name, (off, _) in self.IMPORT_SWITCHES.items()))
        self.assertEqual(operator, member)

    def test_import_values_reach_both_runtimes(self):
        member, operator = self.deploy_split_imports(
            migrationSessionsEnabled=True, importLargeUploadEnabled=True, importXlsChunksEnabled=True,
            importLargeUploadMaxBytes=104857600, migrationPreviewSlots=1)
        self.assertEqual(member, sorted(f"{name}={on}" for name, (_, on) in self.IMPORT_SWITCHES.items()))
        self.assertEqual(operator, member)

    def test_photo_and_import_controls_reject_invalid_secret_fields(self):
        cases = (
            ("propertyPhotoPartUploadEnabled", "true", "propertyPhotoPartUploadEnabled must be a boolean"),
            ("propertyPhotoDeletionRetryEnabled", 1, "propertyPhotoDeletionRetryEnabled must be a boolean"),
            ("migrationSessionsEnabled", "true", "migrationSessionsEnabled must be a boolean"),
            ("importLargeUploadEnabled", True, "importLargeUploadEnabled requires migrationSessionsEnabled"),
            ("importXlsChunksEnabled", "true", "importXlsChunksEnabled must be a boolean"),
            ("migrationSessionsEnabled", "", "migrationSessionsEnabled must be a boolean"),
            ("importLargeUploadEnabled", "", "importLargeUploadEnabled must be a boolean"),
            ("importXlsChunksEnabled", "", "importXlsChunksEnabled must be a boolean"),
            ("importLargeUploadMaxBytes", "", "importLargeUploadMaxBytes must be an integer"),
            ("importLargeUploadMaxBytes", "52428800", "importLargeUploadMaxBytes must be an integer"),
            ("importLargeUploadMaxBytes", 0, "importLargeUploadMaxBytes must be an integer"),
            ("importLargeUploadMaxBytes", 1.5, "importLargeUploadMaxBytes must be an integer"),
            ("importLargeUploadMaxBytes", 209715201, "importLargeUploadMaxBytes must be an integer"),
            ("migrationPreviewSlots", "", "migrationPreviewSlots must be 1 or 2"),
            ("migrationPreviewSlots", 3, "migrationPreviewSlots must be 1 or 2"),
            ("migrationPreviewSlots", "1", "migrationPreviewSlots must be 1 or 2"),
        )
        for field, value, message in cases:
            with self.subTest(field=field, value=value):
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, field: value})

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    SHARED_LATER_SWITCHES = {
        "migrationNewFieldsEnabled": "SAIRO_MIGRATION_NEW_FIELDS_ENABLED",
        "migrationPropertyDealFieldsEnabled": "SAIRO_MIGRATION_PROPERTY_DEAL_FIELDS_ENABLED",
        "migrationCustomerDemandFieldsEnabled": "SAIRO_MIGRATION_CUSTOMER_DEMAND_FIELDS_ENABLED",
        "migrationContractImportEnabled": "SAIRO_MIGRATION_CONTRACT_IMPORT_ENABLED",
        "propertyActivationEnabled": "SAIRO_PROPERTY_ACTIVATION_ENABLED",
        "importActivationUndoEnabled": "SAIRO_IMPORT_ACTIVATION_UNDO_ENABLED",
        "notificationImportResultEnabled": "SAIRO_NOTIFICATION_IMPORT_RESULT_ENABLED",
        "demandConditionEndEnabled": "SAIRO_DEMAND_CONDITION_END_ENABLED",
        "taskSiteVisitKindEnabled": "SAIRO_TASK_SITE_VISIT_KIND_ENABLED",
        "workAssignedEditOnly": "SAIRO_WORK_ASSIGNED_EDIT_ONLY",
        "exportScheduleEnabled": "SAIRO_EXPORT_SCHEDULE_ENABLED",
        "exportStandardWorkbooksEnabled": "SAIRO_EXPORT_STANDARD_WORKBOOKS_ENABLED",
        "migrationRelationRecoveryEnabled": "SAIRO_MIGRATION_RELATION_RECOVERY_ENABLED",
    }
    MEMBER_LATER_SWITCHES = {
        "mobileDeviceRegistrationEnabled": "SAIRO_MOBILE_DEVICE_REGISTRATION_ENABLED",
        "notificationVisitEventsEnabled": "SAIRO_NOTIFICATION_VISIT_EVENTS_ENABLED",
        "pushEnabled": "SAIRO_PUSH_ENABLED",
        "taskStoredViewsEnabled": "SAIRO_TASK_STORED_VIEWS_ENABLED",
    }
    PUSH_PROJECT = "synthetic-push-project"

    def push_account(self, **changes):
        body = {
            "type": "service_account", "project_id": self.PUSH_PROJECT, "client_email": "push@synthetic.invalid",
            "private_key": "-----BEGIN " + "SYNTHETIC-----\n" + secrets.token_hex(64) + "\n", **changes,
        }
        return base64.b64encode(json.dumps(body).encode("utf-8")).decode("ascii")

    def record_arguments(self):
        for name in ("jq", "grep", "sed", "awk", "cat", "cp", "mv", "tr", "cut", "head", "tail", "mktemp"):
            path = self.bin / name
            path.write_text(
                "#!/usr/bin/env bash\n"
                f'printf "%s\\n" "{name} $*" >> "${{STUB_DIR}}/arguments.log"\n'
                f'exec "{shutil.which(name)}" "$@"\n', encoding="utf-8", newline="\n")
            path.chmod(0o755)

    def deploy_split_with(self, **fields):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split(**fields)
        return self.run_deploy()

    def test_later_switches_stay_closed_without_values(self):
        result = self.deploy_split_with()

        self.assertEqual(result.returncode, 0, result.stderr)
        member, operator = self.env_lines("app.env"), self.env_lines("ops.env")
        for name in self.SHARED_LATER_SWITCHES.values():
            self.assertEqual([line for line in member if line.startswith(f"{name}=")], [f"{name}=false"])
            self.assertEqual([line for line in operator if line.startswith(f"{name}=")], [f"{name}=false"])
        for name in self.MEMBER_LATER_SWITCHES.values():
            self.assertEqual([line for line in member if line.startswith(f"{name}=")], [f"{name}=false"])
        for line in ("SAIRO_PUSH_AUDIENCE=LISTED", "SAIRO_PUSH_OFFICE_IDS=", "SAIRO_PUSH_FCM_PROJECT_ID=",
                     "SAIRO_PUSH_FCM_SERVICE_ACCOUNT="):
            self.assertIn(line, member)
        self.assertNotIn("SAIRO_NOTIFICATION_VISIT_", "\n".join(operator))
        self.assertNotIn("SAIRO_PUSH_", "\n".join(operator))
        self.assertNotIn("SAIRO_MOBILE_", "\n".join(operator))
        self.assertNotIn("SAIRO_TASK_STORED_VIEWS_", "\n".join(operator))

    def test_each_later_switch_opens_alone(self):
        names = self.SHARED_LATER_SWITCHES | {
            field: name for field, name in self.MEMBER_LATER_SWITCHES.items() if field != "pushEnabled"}
        for field, opened in names.items():
            with self.subTest(field=field):
                self.reset_run_state()
                self.set_healthy(NEW_TAG)
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, field: True})

                result = self.run_deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                lines = self.read_env_lines()
                for name in names.values():
                    self.assertIn(f"{name}={'true' if name == opened else 'false'}", lines)
                self.assertIn("SAIRO_PUSH_ENABLED=false", lines)

    def test_push_account_reaches_only_the_member_runtime_and_no_output(self):
        account = self.push_account()
        self.record_arguments()

        result = self.deploy_split_with(
            mobileDeviceRegistrationEnabled=True, pushEnabled=True, pushFcmProjectId=self.PUSH_PROJECT,
            pushFcmServiceAccount=account, notificationVisitEventsEnabled=True, pushOfficeIds=[900001, 900002],
            **{field: True for field in self.SHARED_LATER_SWITCHES})

        self.assertEqual(result.returncode, 0, result.stderr)
        member, operator = self.env_lines("app.env"), "\n".join(self.env_lines("ops.env"))
        self.assertIn("SAIRO_PUSH_ENABLED=true", member)
        self.assertIn(f"SAIRO_PUSH_FCM_PROJECT_ID={self.PUSH_PROJECT}", member)
        self.assertEqual([line for line in member if account in line], [f"SAIRO_PUSH_FCM_SERVICE_ACCOUNT={account}"])
        self.assertIn("SAIRO_PUSH_AUDIENCE=LISTED", member)
        self.assertIn("SAIRO_PUSH_OFFICE_IDS=900001,900002", member)
        self.assertIn("SAIRO_NOTIFICATION_VISIT_EVENTS_ENABLED=true", member)
        self.assertNotIn("SAIRO_PUSH_", operator)
        self.assertNotIn("SAIRO_NOTIFICATION_VISIT_", operator)
        self.assertNotIn("900001", result.stdout + result.stderr)
        self.assertNotIn(account, operator)
        for name in self.SHARED_LATER_SWITCHES.values():
            self.assertIn(f"{name}=true", member)
            self.assertIn(f"{name}=true", operator.splitlines())
        self.assertNotIn(account, result.stdout + result.stderr)
        self.assertIn("jq ", "\n".join(self.lines("arguments.log")))
        for path in self.stub.rglob("*"):
            if path.is_file():
                self.assertNotIn(account, path.read_text(encoding="utf-8", errors="replace"), path.name)
        if os.name == "posix":
            self.assertEqual((self.deploy_dir / "env" / "app.env").stat().st_mode & 0o777, 0o600)

    def test_push_account_can_be_stored_before_push_is_opened(self):
        account = self.push_account()

        result = self.deploy_split_with(pushFcmProjectId=self.PUSH_PROJECT, pushFcmServiceAccount=account)

        self.assertEqual(result.returncode, 0, result.stderr)
        member = self.env_lines("app.env")
        self.assertIn("SAIRO_PUSH_ENABLED=false", member)
        self.assertIn(f"SAIRO_PUSH_FCM_SERVICE_ACCOUNT={account}", member)

    def test_push_audience_opens_to_everyone_only_when_it_is_named(self):
        for value, ids, audience, listed in (
            ("ALL", None, "ALL", ""), ("LISTED", [900001], "LISTED", "900001"), (None, [], "LISTED", ""),
        ):
            with self.subTest(value=value, ids=ids):
                self.reset_run_state()

                result = self.deploy_split_with(pushAudience=value, pushOfficeIds=ids)

                self.assertEqual(result.returncode, 0, result.stderr)
                member, operator = self.env_lines("app.env"), "\n".join(self.env_lines("ops.env"))
                self.assertIn(f"SAIRO_PUSH_AUDIENCE={audience}", member)
                self.assertIn(f"SAIRO_PUSH_OFFICE_IDS={listed}", member)
                self.assertIn("SAIRO_PUSH_ENABLED=false", member)
                self.assertNotIn("SAIRO_PUSH_", operator)

    def test_wrong_push_values_stop_the_deployment_without_printing_them(self):
        account = self.push_account()
        mark = secrets.token_hex(16)
        together = "pushFcmProjectId and pushFcmServiceAccount must be set together"
        shape = "pushFcmServiceAccount must be the base64 service account of pushFcmProjectId"
        cases = [
            ({"pushEnabled": True}, "pushEnabled requires pushFcmProjectId and pushFcmServiceAccount"),
            ({"pushEnabled": "true"}, "pushEnabled must be a boolean"),
            ({"pushFcmProjectId": self.PUSH_PROJECT}, together),
            ({"pushFcmServiceAccount": account}, shape),
            ({"pushFcmProjectId": self.PUSH_PROJECT + "\n"}, "pushFcmProjectId must be a Firebase project id"),
            ({"pushFcmProjectId": 1}, "pushFcmProjectId must be a Firebase project id"),
        ] + [
            ({"pushAudience": value}, "pushAudience must be LISTED or ALL")
            for value in ("all", "", mark, "ALL\n", True, ["ALL"])
        ] + [
            ({"pushOfficeIds": value}, "pushOfficeIds must be at most 20 positive integers")
            for value in ("900001", [0], [-1], [1.5], ["900001"], [mark], 900001, list(range(1, 22)))
        ] + [
            ({"pushFcmProjectId": self.PUSH_PROJECT, "pushFcmServiceAccount": value}, shape) for value in (
                mark + "!", account + "\n", mark + "A" * 20000, base64.b64encode(mark.encode()).decode("ascii"),
                mark, 7, self.push_account(project_id="another-project"), self.push_account(type="authorized_user"),
                self.push_account(private_key=""), self.push_account(client_email=None))
        ]
        for fields, message in cases:
            with self.subTest(fields=sorted(fields), message=message):
                self.reset_run_state()
                self.set_healthy(NEW_TAG)
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, **fields})

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertNotIn("up -d api", self.docker_log())
                output = result.stdout + result.stderr
                value = fields.get("pushFcmServiceAccount")
                if isinstance(value, str):
                    self.assertNotIn(value.strip()[:24], output)
                self.assertNotIn(mark, output)

    def test_later_switches_reject_other_values(self):
        for field in (*self.SHARED_LATER_SWITCHES, *self.MEMBER_LATER_SWITCHES):
            for value in ("true", 1, ""):
                with self.subTest(field=field, value=value):
                    self.reset_run_state()
                    self.set_healthy(NEW_TAG)
                    self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, field: value})

                    result = self.run_deploy()

                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(f"{field} must be a boolean", result.stderr)
                    self.assertNotIn("up -d api", self.docker_log())

    OFFICE_SWITCHES = {
        "officeCoOwnerEnabled": "SAIRO_OFFICE_CO_OWNER_ENABLED",
        "authAccountMergeEnabled": "SAIRO_AUTH_ACCOUNT_MERGE_ENABLED",
        "membershipResultNoticeEnabled": "SAIRO_MEMBERSHIP_RESULT_NOTICE_ENABLED",
        "officeRegistrationResultNoticeEnabled": "SAIRO_OFFICE_REGISTRATION_RESULT_NOTICE_ENABLED",
        "officePrivateInvitationsEnabled": "SAIRO_OFFICE_PRIVATE_INVITATIONS_ENABLED",
    }

    def test_office_controls_default_to_closed(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        for name in self.OFFICE_SWITCHES.values():
            self.assertIn(f"{name}=false", lines)

    def test_office_controls_reject_non_boolean_values(self):
        for field in self.OFFICE_SWITCHES:
            with self.subTest(field=field):
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, field: "true"})

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(f"{field} must be a boolean", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_switches_reach_only_the_runtime_that_uses_them(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split(
            propertyPhotoPartUploadEnabled=True, propertyPhotoDeletionRetryEnabled=True,
            **{field: True for field in self.OFFICE_SWITCHES},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        member = "\n".join(self.env_lines("app.env"))
        operator = "\n".join(self.env_lines("ops.env"))
        self.assertIn("SAIRO_OFFICE_CO_OWNER_ENABLED=true", member)
        self.assertIn("SAIRO_OFFICE_CO_OWNER_ENABLED=true", operator)
        for name in (
            "SAIRO_PROPERTY_PHOTO_PART_UPLOAD_ENABLED",
            "SAIRO_AUTH_ACCOUNT_MERGE_ENABLED",
            "SAIRO_MEMBERSHIP_RESULT_NOTICE_ENABLED",
            "SAIRO_OFFICE_PRIVATE_INVITATIONS_ENABLED",
        ):
            self.assertIn(f"{name}=true", member)
            self.assertNotIn(name, operator)
        for name in (
            "SAIRO_PROPERTY_PHOTO_DELETION_RETRY_ENABLED",
            "SAIRO_OFFICE_REGISTRATION_RESULT_NOTICE_ENABLED",
        ):
            self.assertIn(f"{name}=true", operator)
            self.assertNotIn(name, member)

    def test_different_co_owner_values_stop_the_deployment(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split(officeCoOwnerEnabled=True)
        source = DEPLOY_SCRIPT.read_text(encoding="utf-8")
        body = source[source.index("shared_switches_match() {"):source.index("\nwrite_runtime_env() {")]
        member, operator = self.stub / "member.env", self.stub / "operator.env"
        on, off = "SAIRO_OFFICE_CO_OWNER_ENABLED=true\n", "SAIRO_OFFICE_CO_OWNER_ENABLED=false\n"
        for left, right, same in (
            (on, on, True), (off, off, True), ("", "", True), ("", off, True),
            (on, off, False), (off, on, False), (on, "", False), ("", on, False), (on + off, on, False),
        ):
            with self.subTest(left=left, right=right):
                member.write_text(left, encoding="utf-8")
                operator.write_text(right, encoding="utf-8")
                done = subprocess.run(
                    ["bash", "-c", body + '\nshared_switches_match "$1" "$2"', "check", str(member), str(operator)])
                self.assertEqual(done.returncode == 0, same)
        for name, value in (
            ("SAIRO_CONTRACT_FOLLOWUP_EXTENDED_ENABLED", "true"),
            ("SAIRO_CONTRACT_FOLLOWUP_EXTENDED_FROM", "2027-02-01"),
            ("SAIRO_CONTRACT_NOTICE_TIMING_ENABLED", "true"),
            *((name, on) for name, (_, on) in self.IMPORT_SWITCHES.items()),
        ):
            for left, right, same in ((value, value, True), (value, "", False), ("", value, False), ("", "", True)):
                with self.subTest(name=name, left=left, right=right):
                    member.write_text(f"{name}={left}\n" if left else "", encoding="utf-8")
                    operator.write_text(f"{name}={right}\n" if right else "", encoding="utf-8")
                    done = subprocess.run(
                        ["bash", "-c", body + '\nshared_switches_match "$1" "$2"', "check", str(member), str(operator)])
                    self.assertEqual(done.returncode == 0, same)
        broken = self.stub / "deploy-differs.sh"
        broken.write_text(
            source.replace("  if ! shared_switches_match ",
                           "  sed -i '/^SAIRO_OFFICE_CO_OWNER_ENABLED=/d' \"${OPS_ENV_FILE}.next\"\n"
                           "  if ! shared_switches_match "), encoding="utf-8")

        result = self.run_deploy(script=broken)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SAIRO_OFFICE_CO_OWNER_ENABLED differs", result.stderr)
        self.assertNotIn("up -d", self.docker_log())
        self.assertNotIn("migrate", self.docker_log())

    FOLLOWUP_CLASS = "BOOT-INF/classes/com/sairo/be/global/config/ContractFollowupSettings.class"
    TIMING_CLASS = "BOOT-INF/classes/com/sairo/be/domain/contract/service/ContractNoticeTimings.class"

    def contract_split(self, images, *, unreadable=False, **switches):
        self.reset_run_state()
        if unreadable:
            (self.stub / "jar-copy-fails").touch()
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        for tag, classes in images.items():
            (self.stub / f"classes-{tag}").write_text("\n".join(("PK", *classes)) + "\n", encoding="utf-8")
        self.enable_split(**switches)
        return self.run_deploy()

    def test_contract_controls_default_to_closed_in_both_runtimes(self):
        result = self.contract_split({})

        self.assertEqual(result.returncode, 0, result.stderr)
        for name in ("app.env", "ops.env"):
            lines = self.env_lines(name)
            self.assertIn("SAIRO_CONTRACT_FOLLOWUP_EXTENDED_ENABLED=false", lines)
            self.assertIn("SAIRO_CONTRACT_FOLLOWUP_EXTENDED_FROM=", lines)
            self.assertIn("SAIRO_CONTRACT_NOTICE_TIMING_ENABLED=false", lines)
        self.assertNotIn("/app/app.jar", self.docker_log())

    def test_contract_controls_reject_a_missing_or_wrong_start_date(self):
        enabled = {"contractFollowupExtendedEnabled": True}
        for extra, message in (
            (enabled, "contractFollowupExtendedEnabled requires contractFollowupExtendedFrom"),
            ({**enabled, "contractFollowupExtendedFrom": ""}, "requires contractFollowupExtendedFrom"),
            *(({**enabled, "contractFollowupExtendedFrom": value}, "must be a yyyy-MM-dd date")
              for value in ("2027-2-1", "2027-02-30", "2027-13-01", "20270201", "2027-02-01 ", "2027-02-01\n", "2027-02-29", "2027-02-01\nX=1", 20270201, True)),
            ({"contractFollowupExtendedFrom": "tomorrow"}, "must be a yyyy-MM-dd date"),
            ({"contractFollowupExtendedEnabled": "true"}, "contractFollowupExtendedEnabled must be a boolean"),
            ({"contractNoticeTimingEnabled": 1}, "contractNoticeTimingEnabled must be a boolean"),
        ):
            with self.subTest(extra=extra):
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, **extra})

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertEqual(self.started(), [])
                self.assertNotIn("run --rm migrate", self.docker_log())

    def test_contract_controls_open_only_when_the_image_to_return_to_knows_them(self):
        followup = {"contractFollowupExtendedEnabled": True, "contractFollowupExtendedFrom": "2027-02-01"}
        timing = {"contractNoticeTimingEnabled": True}
        for switches, known, name in (
            (followup, self.FOLLOWUP_CLASS, "SAIRO_CONTRACT_FOLLOWUP_EXTENDED_ENABLED"),
            (timing, self.TIMING_CLASS, "SAIRO_CONTRACT_NOTICE_TIMING_ENABLED"),
        ):
            with self.subTest(name=name, previous="unaware"):
                result = self.contract_split({NEW_TAG: [known], OLD_TAG: []}, **switches)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(f"{name} must stay off", result.stderr)
                self.assertEqual(self.started(), [])
                self.assertNotIn("run --rm migrate", self.docker_log())
            with self.subTest(name=name, previous="aware"):
                result = self.contract_split({NEW_TAG: [known], OLD_TAG: [known]}, **switches)
                self.assertEqual(result.returncode, 0, result.stderr)
                for target in ("app.env", "ops.env"):
                    self.assertIn(f"{name}=true", self.env_lines(target))
            with self.subTest(name=name, previous="returning"):
                result = self.contract_split({NEW_TAG: [], OLD_TAG: [known]}, **switches)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("the switch has no effect on it", result.stderr)
        result = self.contract_split(
            {NEW_TAG: [self.TIMING_CLASS], OLD_TAG: [self.TIMING_CLASS]}, unreadable=True, **timing)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SAIRO_CONTRACT_NOTICE_TIMING_ENABLED must stay off", result.stderr)
        self.assertEqual(self.started(), [])

    def test_new_billing_launch_controls_default_to_closed(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_BILLING_FLAT_RATE_QUOTE_ACCEPTANCE_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_FLAT_RATE_CONTRACT_CONFIRMATION_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_OFFER_PUBLISHED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PROMOTION_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_TRIAL_ENTITLEMENT_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_FLAT_RATE_PAID_CONVERSION_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_FLAT_RATE_GENERAL_FIRST_PAID_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_TEST_OFFICE_IDS=", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_CONVERSION_NOTICE_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_STATEMENT_VERSION=V1", lines)
        self.assertIn("SAIRO_BILLING_LEGACY_PURCHASE_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_REFUND_SUBSCRIPTION_END_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_HELD_ORDER_RELEASE_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_REVOKED_OFFICE_SETTLEMENT_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_INTERNAL_TEST_OFFICE_CLASSIFIABLE_IDS=", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PROMOTION_SERVICE_AVAILABLE_AT=", lines)

    def test_internal_test_office_classifiable_ids_are_delivered(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "internalTestOfficeClassifiableIds": [1, 4]}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_BILLING_INTERNAL_TEST_OFFICE_CLASSIFIABLE_IDS=1,4", self.read_env_lines())

    def test_launch_paid_promotion_test_offices_are_delivered_without_opening_the_switch(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "launchPaidPromotionTestOfficeIds": [12, 7]}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_TEST_OFFICE_IDS=12,7", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=false", lines)

    def test_live_billing_is_closed_when_only_promotion_test_offices_are_configured(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "launchPaidPromotionTestOfficeIds": [4]}
        )
        result = self.run_deploy(NEW_TAG)
        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_BILLING_PUBLIC_LIVE_BILLING_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_LIVE_BILLING_TEST_OFFICE_IDS=", lines)

    def test_live_billing_rejects_simultaneous_public_and_trial_scopes(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "publicLiveBillingEnabled": True, "liveBillingTestOfficeIds": [4]},
        )
        result = self.run_deploy(NEW_TAG)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("publicLiveBillingEnabled conflicts with liveBillingTestOfficeIds", result.stderr)

    OPEN_BILLING_SECRETS = {
        "tossLiveSecretKey": "live_sk_fakeKey123",
        "tossLiveMerchantId": "mid_fake1",
        "tossLiveClientKey": "live_ck_fakePub2",
        "tossLiveRoutingEnabled": True,
        "billingChargingStarted": True,
        "publicLiveBillingEnabled": True,
        "launchPaidPromotionEnabled": True,
    }

    def test_open_promotion_with_complete_live_billing_chain_deploys(self):
        self.set_healthy(NEW_TAG)
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, **self.OPEN_BILLING_SECRETS})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_CHARGING_STARTED=true", lines)
        self.assertIn("SAIRO_BILLING_PUBLIC_LIVE_BILLING_ENABLED=true", lines)
        self.assertIn("TOSS_LIVE_ROUTING_ENABLED=true", lines)

    def test_global_open_promotion_with_only_test_office_billing_is_refused(self):
        secrets = {**self.OPEN_BILLING_SECRETS, "publicLiveBillingEnabled": False, "liveBillingTestOfficeIds": [4]}
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, **secrets})

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("launchPaidPromotionEnabled requires publicLiveBillingEnabled", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_promotion_scoped_to_live_billing_test_offices_deploys(self):
        self.set_healthy(NEW_TAG)
        secrets = {
            **self.OPEN_BILLING_SECRETS,
            "launchPaidPromotionEnabled": False,
            "publicLiveBillingEnabled": False,
            "launchPaidPromotionTestOfficeIds": [4],
            "liveBillingTestOfficeIds": [4],
        }
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, **secrets})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_PUBLIC_LIVE_BILLING_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_TEST_OFFICE_IDS=4", lines)
        self.assertIn("SAIRO_BILLING_LIVE_BILLING_TEST_OFFICE_IDS=4", lines)

    def test_open_promotion_without_a_complete_live_billing_chain_is_refused(self):
        cases = (
            ("billingChargingStarted", False, "launchPaidPromotionEnabled requires billingChargingStarted"),
            ("tossLiveRoutingEnabled", False, "launchPaidPromotionEnabled requires tossLiveRoutingEnabled"),
            ("publicLiveBillingEnabled", False, "launchPaidPromotionEnabled requires publicLiveBillingEnabled"),
        )
        for field, value, message in cases:
            with self.subTest(field=field):
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, **self.OPEN_BILLING_SECRETS, field: value},
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_public_live_billing_without_live_routing_is_refused(self):
        self.write_secret(
            "sairo_be_app-secrets",
            {
                **APP_SECRETS,
                "tossLiveSecretKey": "live_sk_fakeKey123",
                "tossLiveMerchantId": "mid_fake1",
                "billingChargingStarted": True,
                "publicLiveBillingEnabled": True,
            },
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("publicLiveBillingEnabled requires tossLiveRoutingEnabled", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_closed_promotion_and_unstarted_billing_still_deploy(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {
                **APP_SECRETS,
                "launchPaidPromotionEnabled": False,
                "publicLiveBillingEnabled": False,
                "billingChargingStarted": False,
                "tossLiveRoutingEnabled": False,
            },
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_CHARGING_STARTED=false", lines)

    def test_internal_test_office_classifiable_ids_reject_invalid_values(self):
        for value in ("12", [0], [-1], [1.5], ["7"], [True], list(range(1, 22))):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "internalTestOfficeClassifiableIds": value},
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("internalTestOfficeClassifiableIds", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_launch_paid_promotion_test_offices_reject_invalid_values(self):
        for value in ("12", [0], [-1], [1.5], ["7"], [True], list(range(1, 22))):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "launchPaidPromotionTestOfficeIds": value},
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("launchPaidPromotionTestOfficeIds", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_billing_launch_controls_accept_explicit_policy_without_enabling_charges(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {
                **APP_SECRETS,
                "flatRateQuoteAcceptanceEnabled": True,
                "flatRateContractConfirmationEnabled": True,
                "launchOfferPublished": True,
                "launchPromotionEnabled": True,
                "launchTrialEntitlementEnabled": True,
                "flatRatePaidConversionEnabled": True,
                "flatRateGeneralFirstPaidEnabled": True,
                "refundSubscriptionEndEnabled": True,
                "launchConversionNoticeEnabled": True,
                "legacyPurchaseEnabled": False,
                "launchPromotionServiceAvailableAt": "2026-12-07T00:00:00Z",
            },
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_BILLING_FLAT_RATE_QUOTE_ACCEPTANCE_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_FLAT_RATE_CONTRACT_CONFIRMATION_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_OFFER_PUBLISHED=true", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PROMOTION_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_TRIAL_ENTITLEMENT_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_FLAT_RATE_PAID_CONVERSION_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_FLAT_RATE_GENERAL_FIRST_PAID_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_REFUND_SUBSCRIPTION_END_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_CONVERSION_NOTICE_ENABLED=true", lines)
        self.assertIn("SAIRO_BILLING_LEGACY_PURCHASE_ENABLED=false", lines)
        self.assertIn("SAIRO_BILLING_CHARGING_STARTED=false", lines)
        self.assertIn("SAIRO_BILLING_LAUNCH_PROMOTION_SERVICE_AVAILABLE_AT=2026-12-07T00:00:00Z", lines)

    def test_launch_paid_promotion_statement_version_is_delivered_as_v2_only_when_set(self):
        for value, expected in (("V2", "V2"), ("V1", "V1"), (None, "V1")):
            with self.subTest(value=value):
                self.reset_run_state()
                self.set_healthy(NEW_TAG)
                secrets = dict(APP_SECRETS)
                if value is not None:
                    secrets["launchPaidPromotionStatementVersion"] = value
                if value == "V2":
                    secrets["refundSubscriptionEndEnabled"] = True
                self.write_secret("sairo_be_app-secrets", secrets)

                result = self.run_deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(
                    f"SAIRO_BILLING_LAUNCH_PAID_PROMOTION_STATEMENT_VERSION={expected}",
                    self.read_env_lines(),
                )

    def test_launch_paid_promotion_v2_requires_refund_subscription_end(self):
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "launchPaidPromotionStatementVersion": "V2"},
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("V2 requires refundSubscriptionEndEnabled", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_launch_paid_promotion_statement_version_rejects_anything_but_v1_or_v2(self):
        for value in ("", "v2", "V3", "V2 ", 2, True, ["V2"], {"v": "V2"}):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "launchPaidPromotionStatementVersion": value},
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("launchPaidPromotionStatementVersion must be V1 or V2", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_billing_launch_controls_reject_invalid_secret_fields(self):
        cases = (
            ("launchOfferPublished", "true", "launchOfferPublished must be a boolean"),
            ("flatRateContractConfirmationEnabled", "true", "flatRateContractConfirmationEnabled must be a boolean"),
            ("flatRatePaidConversionEnabled", "true", "flatRatePaidConversionEnabled must be a boolean"),
            ("flatRateGeneralFirstPaidEnabled", "true", "flatRateGeneralFirstPaidEnabled must be a boolean"),
            ("launchPaidPromotionEnabled", "true", "launchPaidPromotionEnabled must be a boolean"),
            ("launchConversionNoticeEnabled", "true", "launchConversionNoticeEnabled must be a boolean"),
            ("legacyPurchaseEnabled", "true", "legacyPurchaseEnabled must be a boolean"),
            ("heldOrderReleaseEnabled", "true", "heldOrderReleaseEnabled must be a boolean"),
            ("revokedOfficeSettlementEnabled", "true", "revokedOfficeSettlementEnabled must be a boolean"),
            ("legacyPurchaseEnabled", True, "legacyPurchaseEnabled cannot be true for a production deployment"),
            ("launchPromotionServiceAvailableAt", True, "must be a UTC instant"),
        )
        for field, value, message in cases:
            with self.subTest(field=field):
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, field: value})

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_toss_key_with_wrong_prefix_is_rejected_without_echoing_the_value(self):
        for value in ("test_gsk_fakeKey123", "fakeKey123", "test_sk_", "test_sk_fake!Key"):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets", {**APP_SECRETS, "tossSecretKey": value}
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("tossSecretKey must start with", result.stderr)
                self.assertNotIn("fake", result.stdout + result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_multiline_toss_webhook_secret_is_rejected(self):
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "tossWebhookSecret": "a\nb"}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("tossWebhookSecret must be a single line", result.stderr)

    def test_edge_token_is_delivered_to_app_env(self):
        self.set_healthy(NEW_TAG)
        token = "a" * 64
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "edgeToken": token})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"SAIRO_CLIENT_IP_EDGE_TOKEN={token}", self.read_env_lines())

    def test_missing_edge_token_is_not_written(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(
            any(line.startswith("SAIRO_CLIENT_IP_EDGE_TOKEN") for line in self.read_env_lines())
        )

    def test_ops_alert_email_is_delivered_to_app_env_and_keeps_other_lines(self):
        self.set_healthy(NEW_TAG)
        token = "b" * 64
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "edgeToken": token, "opsAlertEmail": "ops-alert@example.invalid"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_OPS_ALERT_EMAIL=ops-alert@example.invalid", lines)
        self.assertIn(f"SAIRO_CLIENT_IP_EDGE_TOKEN={token}", lines)
        self.assertEqual(sum(line.startswith("SAIRO_OPS_ALERT_EMAIL=") for line in lines), 1)

    def test_support_lead_notify_email_is_delivered_to_app_env(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "supportLeadNotifyEmail": "lead-desk@example.invalid"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertEqual(
            sum(line == "SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL=lead-desk@example.invalid" for line in lines),
            1,
        )

    def test_missing_support_lead_notify_email_is_not_written(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(
            any(line.startswith("SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL") for line in self.read_env_lines())
        )

    def test_invalid_support_lead_notify_email_stops_the_deploy(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "supportLeadNotifyEmail": "not-an-email"}
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("supportLeadNotifyEmail must be a single email address", result.stderr)
    def test_missing_mail_provider_key_stops_the_deploy_instead_of_defaulting(self):
        self.set_healthy(NEW_TAG)
        without = {k: v for k, v in APP_SECRETS.items() if k != "mailProvider"}
        self.write_secret("sairo_be_app-secrets", without)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("mailProvider is required", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_mail_provider_ses_uses_the_transactional_configuration_set_by_default(self):
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "resendApiKey": "re_test_legacy"}
        )
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_MAIL_PROVIDER=ses", lines)
        self.assertIn("SAIRO_MAIL_SES_CONFIGURATION_SET=sairo-transactional", lines)
        self.assertIn("RESEND_API_KEY=", lines)
        self.assertNotIn("re_test_legacy", "\n".join(lines))

    def test_public_address_catalog_defaults_off_and_requires_verified_file_to_enable(self):
        self.set_healthy(NEW_TAG)
        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_PROPERTY_ADDRESS_CATALOG_PATH=", self.read_env_lines())
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "publicAddressCatalogEnabled": True,
             "publicAddressCatalogSha256": "a" * 64},
        )
        result = self.run_deploy()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("requires a verified local catalog", result.stderr)

    def test_building_lookup_defaults_off_and_never_delivers_keys_while_off(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "buildingHubApiKey": "fakeHubKey0123456789abcd",
             "jusoSearchApiKey": "fakeJusoKey0123456789abc"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_PROPERTY_BUILDING_LOOKUP_ENABLED=false", lines)
        self.assertIn("SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY=", lines)
        self.assertIn("SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY=", lines)
        self.assertNotIn("fakeHubKey", "\n".join(lines))
        self.assertNotIn("fakeJusoKey", "\n".join(lines))

    def test_building_lookup_delivers_both_keys_only_when_enabled_and_hides_them_from_logs(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "buildingLookupEnabled": True,
             "buildingHubApiKey": "fakeHubKey0123456789abcd",
             "jusoSearchApiKey": "fakeJusoKey0123456789abc"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_PROPERTY_BUILDING_LOOKUP_ENABLED=true", lines)
        self.assertIn(
            "SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY=fakeHubKey0123456789abcd", lines
        )
        self.assertIn(
            "SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY=fakeJusoKey0123456789abc", lines
        )
        self.assertNotIn("fakeHubKey", result.stdout + result.stderr)
        self.assertNotIn("fakeJusoKey", result.stdout + result.stderr)

    def test_building_lookup_switch_must_be_a_boolean(self):
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "buildingLookupEnabled": "true"}
        )

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("buildingLookupEnabled must be a boolean", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_building_lookup_requires_both_keys_and_a_plain_key_format(self):
        cases = (
            ({"buildingHubApiKey": "fakeHubKey0123456789abcd"}, "requires both approved API keys"),
            ({"jusoSearchApiKey": "fakeJusoKey0123456789abc"}, "requires both approved API keys"),
            (
                {"buildingHubApiKey": "fakeHub Key 0123456789", "jusoSearchApiKey": "fakeJusoKey0123456789abc"},
                "buildingHubApiKey has an unsupported format",
            ),
            (
                {"buildingHubApiKey": "fakeHubKey0123456789abcd", "jusoSearchApiKey": "short"},
                "jusoSearchApiKey has an unsupported format",
            ),
        )
        for keys, message in cases:
            with self.subTest(message=message, keys=sorted(keys)):
                self.write_secret(
                    "sairo_be_app-secrets",
                    {**APP_SECRETS, "buildingLookupEnabled": True, **keys},
                )

                result = self.run_deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertNotIn("fakeHub", result.stdout + result.stderr)
                self.assertNotIn("fakeJuso", result.stdout + result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_mail_provider_resend_is_kept_when_the_secret_says_so(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "mailProvider": "resend", "resendApiKey": "re_test_key"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_MAIL_PROVIDER=resend", lines)
        self.assertIn("RESEND_API_KEY=re_test_key", lines)

    def test_mail_configuration_set_from_the_secret_is_delivered(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets",
            {**APP_SECRETS, "mailProvider": "ses", "mailSesConfigurationSet": "other-set_1"},
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_MAIL_SES_CONFIGURATION_SET=other-set_1", self.read_env_lines())

    def test_unknown_mail_provider_stops_the_deploy_before_any_container_change(self):
        self.set_healthy(NEW_TAG)
        for bad in ("sendgrid", "", "SES"):
            with self.subTest(value=bad):
                self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "mailProvider": bad})

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("mailProvider must be ses or resend", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_resend_without_api_key_stops_the_deploy(self):
        self.set_healthy(NEW_TAG)
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "mailProvider": "resend"})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("mailProvider resend requires resendApiKey", result.stderr)
        self.assertNotIn("up -d api", self.docker_log())

    def test_invalid_mail_configuration_set_stops_the_deploy_without_echoing_it(self):
        self.set_healthy(NEW_TAG)
        for bad in ("bad set", "x" * 65, "set;rm", ""):
            with self.subTest(value=bad):
                self.write_secret(
                    "sairo_be_app-secrets", {**APP_SECRETS, "mailSesConfigurationSet": bad}
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("mailSesConfigurationSet must be", result.stderr)
                self.assertNotIn("set;rm", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_missing_ops_alert_email_is_not_written(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(
            any(line.startswith("SAIRO_OPS_ALERT_EMAIL") for line in self.read_env_lines())
        )

    def test_invalid_ops_alert_email_stops_the_deploy_before_any_container_change(self):
        self.set_healthy(NEW_TAG)
        for bad in ("not-an-email", "a@b.invalid,c@d.invalid", "ops@example.invalid\nX=1"):
            with self.subTest(value=bad):
                self.write_secret(
                    "sairo_be_app-secrets", {**APP_SECRETS, "opsAlertEmail": bad}
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("opsAlertEmail must be a single email address", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_terms_source_base_url_defaults_to_the_production_frontend(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy(extra_env={"SAIRO_TERMS_SOURCE_BASE_URL": ""})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_TERMS_SOURCE_BASE_URL=https://app.sairo.agency", self.read_env_lines())

    def test_terms_source_base_url_from_the_calling_environment_is_delivered(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy(
            extra_env={"SAIRO_TERMS_SOURCE_BASE_URL": "https://staging.example.invalid"}
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_TERMS_SOURCE_BASE_URL=https://staging.example.invalid", lines)
        self.assertEqual(
            sum(line.startswith("SAIRO_TERMS_SOURCE_BASE_URL=") for line in lines), 1
        )

    def test_manual_terms_source_base_url_in_app_env_survives_the_rewrite(self):
        self.set_healthy(NEW_TAG)
        env_dir = self.deploy_dir / "env"
        env_dir.mkdir()
        (env_dir / "app.env").write_text(
            "DB_HOST=old\nSAIRO_TERMS_SOURCE_BASE_URL=https://manual.example.invalid\n",
            encoding="utf-8",
        )

        result = self.run_deploy(extra_env={"SAIRO_TERMS_SOURCE_BASE_URL": ""})

        self.assertEqual(result.returncode, 0, result.stderr)
        lines = self.read_env_lines()
        self.assertIn("SAIRO_TERMS_SOURCE_BASE_URL=https://manual.example.invalid", lines)
        self.assertNotIn("DB_HOST=old", lines)

    def test_invalid_terms_source_base_url_is_rejected_before_deploying(self):
        for value in ("http://app.sairo.agency", "https://app.sairo.agency/?x=1", "app.sairo.agency"):
            with self.subTest(value=value):
                result = self.run_deploy(extra_env={"SAIRO_TERMS_SOURCE_BASE_URL": value})

                self.assertEqual(result.returncode, 1)
                self.assertIn("SAIRO_TERMS_SOURCE_BASE_URL must be", result.stderr)
                self.assertNotIn("run --rm migrate", self.docker_log())

    def test_short_edge_token_is_rejected_before_deploying(self):
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "edgeToken": "short"})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("edgeToken must be", result.stderr)

    def test_lease_period_scan_cron_is_delivered_to_app_env(self):
        self.set_healthy(NEW_TAG)
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "leasePeriodScanCron": "0 */10 * * * *"}
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SAIRO_LEASE_PERIOD_SCAN_CRON=0 */10 * * * *", self.read_env_lines())

    def test_missing_lease_period_scan_cron_is_not_written(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(
            any(line.startswith("SAIRO_LEASE_PERIOD_SCAN_CRON") for line in self.read_env_lines())
        )

    def test_invalid_lease_period_scan_cron_is_rejected_before_deploying(self):
        for value in (
            "0 0 0 * *",
            "0 0 0 * * * *",
            "0 0 0 * * $(id)",
            "0 0 0 * * *;x",
            "a b c d e f",
        ):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets", {**APP_SECRETS, "leasePeriodScanCron": value}
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("leasePeriodScanCron must be", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def read_redis_env(self):
        return (self.deploy_dir / "env" / "redis.env").read_text(encoding="utf-8").splitlines()

    def test_redis_password_is_delivered_to_app_and_redis_env(self):
        self.set_healthy(NEW_TAG)
        password = "Ab1_-" * 8
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "redisPassword": password})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"REDIS_PASSWORD={password}", self.read_env_lines())
        self.assertIn(f"SPRING_DATA_REDIS_PASSWORD={password}", self.read_env_lines())
        self.assertEqual(self.read_redis_env(), [f"REDIS_PASSWORD={password}"])
        self.assertNotIn(password, result.stdout + result.stderr)
        if os.name == "posix":
            mode = (self.deploy_dir / "env" / "redis.env").stat().st_mode & 0o777
            self.assertEqual(mode, 0o600)

    def test_missing_or_empty_redis_password_is_refused_before_anything_changes(self):
        self.set_healthy(NEW_TAG)
        (self.deploy_dir / "env").mkdir()
        (self.deploy_dir / "env" / "redis.env").write_text("REDIS_PASSWORD=stale\n", encoding="utf-8")
        without = {k: v for k, v in APP_SECRETS.items() if k != "redisPassword"}
        for secrets in (without, {**APP_SECRETS, "redisPassword": ""}, {**APP_SECRETS, "redisPassword": None}):
            with self.subTest(secrets=secrets.get("redisPassword", "<absent>")):
                self.write_secret("sairo_be_app-secrets", secrets)

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("redisPassword is required", result.stderr)
                self.assertEqual(self.read_redis_env(), ["REDIS_PASSWORD=stale"])
                self.assertNotIn("up -d", self.docker_log())
                self.assertNotIn("run --rm migrate", self.docker_log())

    def test_weak_or_unsafe_redis_password_is_rejected_without_echo(self):
        for value in ("short", "a" * 31, "a" * 31 + " ", "a" * 31 + "$", "a" * 31 + "\n"):
            with self.subTest(value=value):
                self.write_secret(
                    "sairo_be_app-secrets", {**APP_SECRETS, "redisPassword": value}
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("redisPassword must be", result.stderr)
                self.assertNotIn("up -d api", self.docker_log())

    def test_migration_failure_leaves_api_untouched(self):
        (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertNotIn("up -d api", self.docker_log())

    def set_images(self, *tags):
        (self.stub / "images").write_bytes(("\n".join(tags) + "\n").encode())

    def set_in_use(self, *tags):
        (self.stub / "in-use").write_bytes(
            ("\n".join(f"{REPO}:{tag}" for tag in tags) + "\n").encode()
        )

    def removed(self):
        path = self.stub / "removed"
        return path.read_text(encoding="utf-8").split() if path.exists() else []

    def removed_images(self):
        return [item for item in self.removed() if item != "prune"]

    def test_successful_deploy_keeps_new_last_good_and_previous_images_only(self):
        (self.deploy_dir / "last-good-tag").write_bytes((OLD_TAG + "\n").encode())
        self.set_healthy(NEW_TAG)
        extra = ["d" * 40, "e" * 40]
        self.set_images(NEW_TAG, OLD_TAG, *extra, "latest")
        self.set_in_use(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"runtime image digest: {REPO}@sha256:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd", result.stdout)
        self.assertIn('runtime JVM: JAVA_RUNTIME_VERSION="21.0.13.1+2-LTS"', result.stdout)
        self.assertIn("runtime identity VERIFIED", result.stdout)
        self.assertEqual(
            sorted(self.removed_images()), sorted(f"{REPO}:{tag}" for tag in extra)
        )

    def test_image_used_by_a_container_is_never_removed(self):
        self.set_healthy(NEW_TAG)
        busy = "d" * 40
        self.set_images(NEW_TAG, busy)
        self.set_in_use(NEW_TAG, busy)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.removed_images(), [])

    def test_failed_removal_does_not_fail_a_healthy_deploy(self):
        self.set_healthy(NEW_TAG)
        self.set_images(NEW_TAG, "d" * 40)
        self.set_in_use()
        (self.stub / "rmi-fails").write_text("1", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_failed_deploy_does_not_prune(self):
        (self.deploy_dir / "last-good-tag").write_bytes((OLD_TAG + "\n").encode())
        self.set_healthy()
        self.set_images(NEW_TAG, OLD_TAG, "d" * 40)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.removed(), [])

    def test_enough_free_disk_skips_pre_pull_prune(self):
        self.set_healthy()
        self.set_images("d" * 40)
        (self.stub / "df-free-mb").write_text("100000", encoding="utf-8")

        self.run_deploy()

        self.assertEqual(self.removed(), [])

    def test_low_disk_prunes_before_pulling_and_keeps_last_good(self):
        (self.deploy_dir / "last-good-tag").write_bytes((OLD_TAG + "\n").encode())
        self.set_healthy(NEW_TAG)
        stale = "d" * 40
        self.set_images(OLD_TAG, stale)
        self.set_in_use(OLD_TAG)
        (self.stub / "df-free-mb").write_text("500", encoding="utf-8")
        (self.stub / "df-free-mb-after-prune").write_text("9000", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        log = self.docker_log()
        self.assertLess(log.index("rmi"), log.index("pull migrate"))
        self.assertIn(f"{REPO}:{stale}", self.removed_images())
        self.assertNotIn(f"{REPO}:{OLD_TAG}", self.removed_images())

    def test_still_low_disk_after_prune_aborts_without_touching_api(self):
        self.set_images("d" * 40)
        (self.stub / "df-free-mb").write_text("500", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("still below", result.stderr)
        log = self.docker_log()
        self.assertNotIn("pull", log)
        self.assertNotIn("up -d api", log)
        self.assertNotIn("stop api", log)

    def test_invalid_min_free_disk_is_rejected(self):
        result = self.run_deploy(extra_env={"MIN_FREE_DISK_MB": "lots"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("MIN_FREE_DISK_MB", result.stderr)

    # ---- zero-downtime deploy: nginx upstream and blue/green ----

    APP_CONF = (
        "server {\n"
        "  listen 443 ssl;\n"
        "  location /api/ {\n"
        "    proxy_set_header Host $host;\n"
        "    proxy_pass http://127.0.0.1:8080;\n"
        "  }\n"
        "  location / {\n"
        "    proxy_pass http://127.0.0.1:3000;\n"
        "  }\n"
        "}\n"
    )

    def write_app_conf(self, text=None):
        path = self.nginx_dir / "app.conf"
        path.write_bytes((text or self.APP_CONF).encode())
        return path

    def upstream_conf(self):
        return self.nginx_dir / "conf.d" / "sairo-api-upstream.conf"

    def upstream_port(self):
        for line in self.upstream_conf().read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line.startswith("server 127.0.0.1:") and "max_fails=0" in line:
                return line.split(":")[1].split()[0]
        return None

    def set_memory(self, available_mb):
        (self.stub / "meminfo").write_text(
            f"MemTotal: 2000000 kB\nMemAvailable: {available_mb * 1024} kB\n", encoding="utf-8"
        )

    def prepare_managed_nginx(self, port="8080", running=None, memory_mb=4000):
        """nginx already switched to the managed upstream, as after the first deploy."""
        self.write_app_conf(self.APP_CONF.replace("127.0.0.1:8080", "sairo_api"))
        text = (
            "upstream sairo_api {\n"
            f"    server 127.0.0.1:{port} max_fails=0;\n"
            "    server 127.0.0.1:8099 backup;\n"
            "}\n"
        )
        self.upstream_conf().write_text(text, encoding="utf-8")
        service = "api-alt" if port == "8081" else "api"
        (self.stub / f"running-{service}").write_text((running or OLD_TAG) + "\n", encoding="utf-8")
        self.set_memory(memory_mb)

    def docker_lines(self):
        return self.docker_log().splitlines()

    def index_of(self, needle, start=0):
        for index, line in enumerate(self.docker_lines()):
            if index >= start and needle in line:
                return index
        self.fail(f"{needle!r} not found in docker log:\n{self.docker_log()}")

    def started(self):
        return [
            line.rsplit(" ", 1)[1]
            for line in self.docker_lines()
            if " up -d " in line and not line.startswith("NGINX")
        ]

    def stopped(self):
        return [
            line.split(" stop ", 1)[1].split()
            for line in self.docker_lines()
            if " stop " in line
        ]

    def reloads(self):
        return [line for line in self.docker_lines() if line == "NGINX reload"]

    def assert_waited(self, message, seconds, output, times=1):
        waited = re.findall(re.escape(message) + r" ([0-9]+)s\b", output)
        self.assertEqual(len(waited), times, output)
        for value in waited:
            self.assertGreaterEqual(int(value), seconds, output)
            self.assertLess(int(value), seconds + 5, output)

    def reloads_around_starts(self):
        counts = [0]
        for line in self.docker_lines():
            if line == "NGINX reload":
                counts[-1] += 1
            elif " up -d " in line and not line.startswith("NGINX"):
                counts.append(0)
        return counts

    def test_first_deploy_points_nginx_at_the_managed_upstream_and_keeps_other_proxies(self):
        self.write_app_conf()
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        text = (self.nginx_dir / "app.conf").read_text(encoding="utf-8")
        self.assertIn("proxy_pass http://sairo_api;", text)
        self.assertIn("proxy_pass http://127.0.0.1:3000;", text)
        self.assertNotIn("127.0.0.1:8080", text)
        self.assertEqual(self.upstream_port(), "8080")
        # bootstrap, maintenance answer on for the in-place recreate, routing restored
        self.assertEqual(len(self.reloads()), 3)
        manifests = list((self.deploy_dir / "nginx-backup").glob("*/manifest"))
        self.assertEqual(len(manifests), 1)
        saved = manifests[0].parent / "0"
        self.assertEqual(saved.read_bytes(), self.APP_CONF.encode())

    def test_upstream_conf_has_backup_with_json_503_and_retry_after(self):
        self.write_app_conf()
        self.set_healthy(NEW_TAG)

        self.run_deploy()

        text = self.upstream_conf().read_text(encoding="utf-8")
        self.assertIn("server 127.0.0.1:8080 max_fails=0;", text)
        self.assertIn("server 127.0.0.1:8099 backup;", text)
        self.assertIn("listen 127.0.0.1:8099;", text)
        self.assertIn("default_type application/json;", text)
        self.assertIn("add_header Retry-After 5 always;", text)
        self.assertIn("return 503 ", text)
        self.assertIn('"code":"SERVICE_UNAVAILABLE"', text)

    def test_bootstrap_is_idempotent(self):
        self.write_app_conf()
        self.set_healthy(NEW_TAG)
        self.run_deploy()
        first = (self.nginx_dir / "app.conf").read_bytes()
        reloads = len(self.reloads())

        self.run_deploy()

        self.assertEqual((self.nginx_dir / "app.conf").read_bytes(), first)
        self.assertEqual(len(list((self.deploy_dir / "nginx-backup").glob("*/manifest"))), 1)
        # No bootstrap again; only the maintenance on/off pair of the in-place recreate.
        self.assertEqual(len(self.reloads()), reloads + 2)

    def test_rejected_nginx_config_is_restored_and_deploy_continues_in_place(self):
        self.write_app_conf()
        (self.stub / "nginx-reject").write_text("sairo_api", encoding="utf-8")
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.nginx_dir / "app.conf").read_bytes(), self.APP_CONF.encode())
        self.assertFalse(self.upstream_conf().exists())
        self.assertIn("restoring the previous configuration", result.stderr)
        self.assertEqual(self.started(), ["api"])

    def test_failed_probe_of_the_maintenance_listener_restores_nginx(self):
        self.write_app_conf()
        (self.stub / "maintenance-code").write_text("000", encoding="utf-8")
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.nginx_dir / "app.conf").read_bytes(), self.APP_CONF.encode())
        self.assertFalse(self.upstream_conf().exists())

    def test_nginx_proxy_without_explicit_host_header_is_left_alone(self):
        original = self.APP_CONF.replace("    proxy_set_header Host $host;\n", "")
        self.write_app_conf(original)
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.nginx_dir / "app.conf").read_bytes(), original.encode())
        self.assertFalse(self.upstream_conf().exists())
        self.assertEqual(self.reloads(), [])

    def test_no_matching_nginx_proxy_leaves_nginx_untouched(self):
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(self.upstream_conf().exists())
        self.assertEqual(self.reloads(), [])
        self.assertEqual(self.started(), ["api"])

    def test_migration_failure_does_not_touch_nginx(self):
        self.write_app_conf()
        (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual((self.nginx_dir / "app.conf").read_bytes(), self.APP_CONF.encode())
        self.assertFalse(self.upstream_conf().exists())

    def test_blue_green_starts_idle_slot_switches_nginx_then_stops_old_slot(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api-alt"])
        self.assertEqual(self.upstream_port(), "8081")
        self.assertEqual(self.stopped(), [["api"]])
        up = self.index_of("up -d api-alt")
        reload_index = self.index_of("NGINX reload", up)
        stop = self.index_of(" stop api", reload_index)
        self.assertLess(up, reload_index)
        self.assertLess(reload_index, stop)
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)
        self.assertEqual(self.read("last-good-verified"), NEW_TAG)

    def test_blue_green_waits_for_both_health_and_readiness_of_the_new_slot_port(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        # health + readiness on each of three consecutive checks
        self.assertEqual(self.curl_count(), 6)

    def test_a_probe_that_drops_out_again_restarts_the_stability_count(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG)
        # Call 5 is the health probe of the third check; it fails once.
        (self.stub / "curl-fail-calls").write_text("5\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        # two passing checks (4 calls), one failed health probe, three more passing checks (6 calls)
        self.assertEqual(self.curl_count(), 11)

    def test_never_stable_probe_is_not_promoted(self):
        self.prepare_managed_nginx(port="8080")
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(NEW_TAG, OLD_TAG)
        # Every second call fails, so no check pair ever passes three times in a row.
        calls = "\n".join(str(n) for n in range(2, 400, 2)) + "\n"
        (self.stub / "curl-fail-calls").write_text(calls, encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_next_blue_green_deploy_flips_back_to_the_primary_slot(self):
        self.prepare_managed_nginx(port="8081", running=OLD_TAG)
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api"])
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual(self.stopped(), [["api-alt"]])

    def test_unready_new_slot_never_touches_nginx_or_the_live_slot(self):
        self.prepare_managed_nginx(port="8080")
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)
        conf_before = self.upstream_conf().read_bytes()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.upstream_conf().read_bytes(), conf_before)
        self.assertEqual(self.reloads(), [])
        self.assertEqual(self.stopped(), [["api-alt"]])
        self.assertEqual(self.started(), ["api-alt"])
        self.assertNotIn("rolling back", result.stdout)
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)
        self.assertEqual(
            (self.stub / "running-api").read_text(encoding="utf-8").strip(), OLD_TAG
        )
        self.assertIn("keeps serving the previous version", result.stderr)

    def test_unready_new_slot_warns_when_the_live_slot_lacks_the_consent_rule_in_force(self):
        self.prepare_managed_nginx(port="8080")
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.stub / f"unlabelled-{OLD_TAG}").touch()
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(
            extra_env={"SAIRO_DEPLOY_NOW_EPOCH": str(CONSENT_RULE_IN_FORCE_EPOCH)}
        )

        self.assertEqual(result.returncode, 1)
        self.assertEqual(
            (self.stub / "running-api").read_text(encoding="utf-8").strip(), OLD_TAG
        )
        self.assertIn("keeps serving the previous version", result.stderr)
        self.assertIn("ACTION REQUIRED", result.stderr)

    def test_unready_new_slot_does_not_warn_when_the_live_slot_has_the_consent_rule(self):
        self.prepare_managed_nginx(port="8080")
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(
            extra_env={"SAIRO_DEPLOY_NOW_EPOCH": str(CONSENT_RULE_IN_FORCE_EPOCH)}
        )

        self.assertEqual(result.returncode, 1)
        self.assertNotIn("ACTION REQUIRED", result.stderr)

    def test_unready_new_slot_does_not_prune(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(OLD_TAG)
        self.set_images(NEW_TAG, OLD_TAG, "d" * 40)

        self.run_deploy()

        self.assertEqual(self.removed(), [])

    def test_rejected_switch_restores_nginx_and_keeps_the_live_slot(self):
        self.prepare_managed_nginx(port="8080")
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / "nginx-reject").write_text("127.0.0.1:8081", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual(self.stopped(), [["api-alt"]])
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)
        self.assertIn("restoring the previous upstream", result.stderr)

    def test_low_memory_recreates_the_live_slot_in_place_without_switching(self):
        self.prepare_managed_nginx(port="8081", memory_mb=300)
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api-alt"])
        self.assertEqual(self.stopped(), [])
        self.assertEqual(self.upstream_port(), "8081")
        self.assertIn("in-place", result.stdout)
        self.assertIn("300MB available", result.stdout)
        # Maintenance answer on before the slot is recreated, routing restored after.
        up = self.index_of("up -d api-alt")
        self.assertEqual(len(self.reloads()), 2)
        self.assertLess(self.index_of("NGINX reload"), up)
        self.assertGreater(self.index_of("NGINX reload", up), up)
        self.assertNotIn(" down;", self.upstream_conf().read_text(encoding="utf-8"))

    def test_in_place_marks_the_live_slot_down_while_it_is_recreated(self):
        self.prepare_managed_nginx(port="8080", memory_mb=300)
        self.set_healthy(NEW_TAG)
        seen = self.stub / "conf-during-up"
        docker = self.bin / "docker"
        original = docker.read_text(encoding="utf-8")
        docker.write_text(
            original.replace(
                '*"up -d api"*)',
                '*"up -d api"*)\n    cp "${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf" "${STUB_DIR}/conf-during-up"',
                1,
            ),
            encoding="utf-8",
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("server 127.0.0.1:8080 max_fails=0 down;", seen.read_text(encoding="utf-8"))
        self.assertEqual(self.upstream_port(), "8080")

    def test_in_place_aborts_before_recreating_live_slot_if_maintenance_switch_fails(self):
        self.prepare_managed_nginx(port="8080", memory_mb=300)
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.stub / "nginx-reject").write_text(" down;", encoding="utf-8")
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("maintenance", result.stderr)
        self.assertEqual(self.started(), [])
        self.assertEqual(self.upstream_port(), "8080")
        self.assertNotIn(" down;", self.upstream_conf().read_text(encoding="utf-8"))
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_failed_in_place_deploy_without_rollback_target_restores_routing(self):
        self.prepare_managed_nginx(port="8080", memory_mb=300)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        conf = self.upstream_conf().read_text(encoding="utf-8")
        self.assertNotIn(" down;", conf)
        self.assertEqual(self.upstream_port(), "8080")

    def test_unreadable_memory_falls_back_to_in_place(self):
        self.prepare_managed_nginx(port="8080")
        (self.stub / "meminfo").unlink()
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api"])
        self.assertEqual(self.stopped(), [])

    def test_memory_threshold_can_be_tuned_by_environment(self):
        self.prepare_managed_nginx(port="8080", memory_mb=500)
        self.set_healthy(NEW_TAG)

        result = self.run_deploy(extra_env={"OVERLAP_MIN_AVAILABLE_MB": "400"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api-alt"])

    def test_in_place_mode_can_be_forced(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG)

        result = self.run_deploy(extra_env={"DEPLOY_MODE": "in-place"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api"])
        self.assertEqual(self.stopped(), [])

    def test_disabled_marker_forces_in_place_and_skips_bootstrap(self):
        self.write_app_conf()
        (self.deploy_dir / "zero-downtime-disabled").write_text("", encoding="utf-8")
        self.set_memory(4000)
        self.set_healthy(NEW_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.nginx_dir / "app.conf").read_bytes(), self.APP_CONF.encode())
        self.assertEqual(self.started(), ["api"])

    def test_invalid_deploy_mode_is_rejected_before_deploying(self):
        result = self.run_deploy(extra_env={"DEPLOY_MODE": "fast"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("DEPLOY_MODE", result.stderr)
        self.assertNotIn("up -d", self.docker_log())

    def test_in_place_failure_still_rolls_back_to_the_verified_tag_on_the_live_slot(self):
        self.prepare_managed_nginx(port="8081", memory_mb=300)
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.started(), ["api-alt", "api-alt"])
        self.assertIn(f"rollback to {OLD_TAG} is healthy", result.stdout)

    def test_blue_green_prune_keeps_new_previous_and_running_images(self):
        self.prepare_managed_nginx(port="8080")
        (self.deploy_dir / "last-good-tag").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.set_healthy(NEW_TAG, OLD_TAG)
        stale = "d" * 40
        self.set_images(NEW_TAG, OLD_TAG, stale)
        self.set_in_use(NEW_TAG, OLD_TAG)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.removed_images(), [f"{REPO}:{stale}"])

    def test_api_disabled_marker_stops_both_slots(self):
        (self.deploy_dir / "api-deploy-disabled").write_text("", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.stopped(), [["api", "api-alt"]])
        self.assertNotIn("up -d", self.docker_log())

    # ---- database runtime split ----

    MEMBER_PASSWORD = "member" + "m" * 34
    OPERATOR_PASSWORD = "operator" + "o" * 32

    def enable_split(self, **fields):
        self.write_secret(
            "sairo_be_app-secrets", {**APP_SECRETS, "dbRuntimeSplit": True, **fields}
        )
        self.write_secret(
            "sairo_db_member-runtime",
            {**DB_SECRET, "username": "sairo_member_runtime", "password": self.MEMBER_PASSWORD},
        )
        self.write_secret(
            "sairo_db_operator-runtime",
            {**DB_SECRET, "username": "sairo_operator_runtime", "password": self.OPERATOR_PASSWORD},
        )

    def route_conf(self):
        return self.nginx_dir / "conf.d" / "sairo-api-route.conf"

    def split_app_conf(self):
        return self.APP_CONF.replace("127.0.0.1:8080", "$sairo_upstream")

    def prepare_split_nginx(self, port="8080", running=None, memory_mb=4000, ops_port="8082"):
        """nginx already routes operator paths to api-ops, as after the first split deploy."""
        self.prepare_managed_nginx(port=port, running=running, memory_mb=memory_mb)
        self.write_app_conf(self.split_app_conf())
        with self.upstream_conf().open("a", encoding="utf-8") as upstream:
            upstream.write(
                "server {\n"
                "    listen 127.0.0.1:8099;\n"
                f'        return 200 "route-{OLD_TAG[:12]}-{port}-{ops_port}-1";\n'
                "}\n"
            )
        self.route_conf().write_text(
            'map "$request_method:$uri" $sairo_upstream {\n'
            "    default  sairo_api;\n"
            "}\n"
            "upstream sairo_ops {\n"
            f"    server 127.0.0.1:{ops_port} max_fails=0;\n"
            "    server 127.0.0.1:8099 backup;\n"
            "}\n",
            encoding="utf-8",
        )
        operator = "api-ops-alt" if ops_port == "8083" else "api-ops"
        (self.stub / f"running-{operator}").write_text((running or OLD_TAG) + "\n", encoding="utf-8")

    def mark_verified(self, tag=OLD_TAG):
        (self.deploy_dir / "last-good-tag").write_text(tag + "\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").write_text(tag + "\n", encoding="utf-8")

    def env_lines(self, name):
        return (self.deploy_dir / "env" / name).read_text(encoding="utf-8").splitlines()

    def lines(self, name):
        path = self.stub / name
        return path.read_text(encoding="utf-8").splitlines() if path.exists() else []

    def reset_run_state(self):
        for directory in (self.stub, self.deploy_dir, self.nginx_dir):
            shutil.rmtree(directory)
            directory.mkdir()
        (self.nginx_dir / "conf.d").mkdir()
        self.write_secret("sairo_db_app", DB_SECRET)
        self.write_secret("sairo_db_migrator", DB_SECRET)
        self.write_secret("sairo_be_app-secrets", APP_SECRETS)

    def blue_green_artifacts(self, secrets):
        self.write_secret("sairo_be_app-secrets", secrets)
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        files = sorted(
            path.relative_to(self.tmp).as_posix()
            for root in (self.deploy_dir, self.nginx_dir)
            for path in root.rglob("*")
        )
        return {
            "stdout": result.stdout,
            "docker": self.docker_log(),
            "app_env": (self.deploy_dir / "env" / "app.env").read_bytes(),
            "upstream": self.upstream_conf().read_bytes(),
            "app_conf": (self.nginx_dir / "app.conf").read_bytes(),
            "files": files,
            "secrets": self.lines("aws-secrets.log"),
        }

    def test_split_flag_false_is_identical_to_an_absent_flag(self):
        absent = self.blue_green_artifacts(APP_SECRETS)
        self.reset_run_state()
        explicit = self.blue_green_artifacts({**APP_SECRETS, "dbRuntimeSplit": False})

        self.assertEqual(explicit, absent)

    def test_split_off_keeps_the_compose_calls_and_nginx_rendering(self):
        artifacts = self.blue_green_artifacts(APP_SECRETS)

        base = f"compose -f {self.deploy_dir.as_posix()}/docker-compose.prod.yml --project-directory {self.deploy_dir.as_posix()}"
        compose_calls = [
            line for line in artifacts["docker"].splitlines() if " compose " in line
        ]
        self.assertEqual(
            compose_calls,
            [
                f"IMAGE_TAG={NEW_TAG} {base} pull migrate",
                f"IMAGE_TAG={NEW_TAG} {base} run --rm migrate",
                f"IMAGE_TAG={NEW_TAG} {base} pull api-alt",
                f"IMAGE_TAG={NEW_TAG} {base} up -d api-alt",
                f"IMAGE_TAG={NEW_TAG} {base} stop api",
                f"IMAGE_TAG={NEW_TAG} {base} ps -q api-alt",
            ],
        )
        self.assertEqual(
            [line for line in artifacts["docker"].splitlines() if line.startswith("NGINX")],
            ["NGINX test", "NGINX reload"],
        )
        self.assertEqual(
            artifacts["upstream"].decode(),
            "# Managed by deploy.sh from the Sairo-BE repository. Do not edit by hand.\n"
            "# sairo_api points at the live api slot. The backup server below only answers\n"
            "# when that slot refuses connections, so a deploy gap is a retryable 503.\n"
            "upstream sairo_api {\n"
            "    server 127.0.0.1:8081 max_fails=0;\n"
            "    server 127.0.0.1:8099 backup;\n"
            "}\n"
            "\n"
            "server {\n"
            "    listen 127.0.0.1:8099;\n"
            "    access_log off;\n"
            "\n"
            "    location = /route {\n"
            "        default_type text/plain;\n"
            f'        return 200 "route-{NEW_TAG[:12]}-8081-8082-1";\n'
            "    }\n"
            "\n"
            "    location / {\n"
            "        default_type application/json;\n"
            "        add_header Retry-After 5 always;\n"
            '        add_header Cache-Control "no-store" always;\n'
            "        return 503 '{\"code\":\"SERVICE_UNAVAILABLE\",\"message\":\"서버를 업데이트하는 중입니다. 잠시 후 다시 시도해 주세요.\"}';\n"
            "    }\n"
            "}\n",
        )
        self.assertEqual(
            artifacts["app_conf"].decode(), self.APP_CONF.replace("127.0.0.1:8080", "sairo_api")
        )
        self.assertEqual(
            artifacts["secrets"], ["sairo/db/app", "sairo/db/migrator", "sairo/be/app-secrets"]
        )
        self.assertNotIn("api-ops", artifacts["docker"])
        self.assertNotIn("run --rm -i", artifacts["docker"])
        for name in ("deploy/env/ops.env", "deploy/env/legacy.env", "nginx/conf.d/sairo-api-route.conf"):
            self.assertNotIn(name, artifacts["files"])
        app_env = artifacts["app_env"].decode()
        for key in ("SAIRO_DB_RUNTIME_MODE", "JAVA_TOOL_OPTIONS", "SPRING_DATASOURCE_HIKARI"):
            self.assertNotIn(key, app_env)
        self.assertIn("DB_APP_USERNAME=user\n", app_env)

    def test_split_flag_must_be_a_boolean(self):
        self.write_secret("sairo_be_app-secrets", {**APP_SECRETS, "dbRuntimeSplit": "true"})

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("dbRuntimeSplit must be a boolean", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_first_split_starts_the_operator_then_the_member_and_routes_operator_paths(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api-ops", "api-alt"])
        self.assertLess(self.index_of("run --rm migrate"), self.index_of("up -d api-ops"))
        self.assertLess(self.index_of("up -d api-ops"), self.index_of("up -d api-alt"))
        self.assertEqual(self.stopped(), [["api"]])
        self.assertEqual(self.upstream_port(), "8081")
        app_conf = (self.nginx_dir / "app.conf").read_text(encoding="utf-8")
        self.assertIn("proxy_pass http://$sairo_upstream;", app_conf)
        self.assertIn("proxy_pass http://127.0.0.1:3000;", app_conf)
        route = self.route_conf().read_text(encoding="utf-8")
        self.assertIn('map "$request_method:$uri" $sairo_upstream {', route)
        self.assertIn("~^[^:]+:/api/ops(?:/|$)  sairo_ops;", route)
        self.assertIn('"POST:/api/archive-grants"  sairo_ops;', route)
        self.assertIn("default  sairo_api;", route)
        self.assertIn("server 127.0.0.1:8082 max_fails=0;", route)
        self.assertIn("server 127.0.0.1:8099 backup;", route)

        member = self.env_lines("app.env")
        self.assertIn("DB_APP_USERNAME=sairo_member_runtime", member)
        self.assertIn(f"DB_APP_PASSWORD={self.MEMBER_PASSWORD}", member)
        self.assertIn("SAIRO_DB_RUNTIME_MODE=MEMBER", member)
        self.assertIn("SAIRO_BATCH_ENABLED=false", member)
        self.assertIn("SAIRO_BOOTSTRAP_OPERATOR_ENABLED=false", member)
        self.assertIn("JAVA_TOOL_OPTIONS=-Xmx1024m -XX:+ExitOnOutOfMemoryError -XX:+UnlockDiagnosticVMOptions -XX:GCLockerRetryAllocationCount=1000", member)
        self.assertIn("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=10", member)
        self.assertFalse(
            [line for line in member if line.startswith("SAIRO_INDEPENDENT_POOL_MAXIMUM_SIZE=")]
        )
        self.assertNotIn("DB_APP_USERNAME=user", member)
        operator = self.env_lines("ops.env")
        self.assertIn("DB_APP_USERNAME=sairo_operator_runtime", operator)
        self.assertIn(f"DB_APP_PASSWORD={self.OPERATOR_PASSWORD}", operator)
        self.assertIn("SAIRO_DB_RUNTIME_MODE=OPERATOR", operator)
        self.assertIn("JAVA_TOOL_OPTIONS=-Xmx384m -XX:+ExitOnOutOfMemoryError", operator)
        self.assertIn("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=5", operator)
        self.assertIn("SAIRO_INDEPENDENT_POOL_MAXIMUM_SIZE=3", operator)
        self.assertNotIn("SAIRO_BATCH_ENABLED=false", operator)
        self.assertIn("DB_APP_USERNAME=user", self.env_lines("legacy.env"))
        self.assertFalse((self.deploy_dir / "env" / "app.env.next").exists())

        self.assertEqual(
            self.lines("psql-users"),
            ["sairo_member_runtime", "sairo_operator_runtime", "user", "user", "user", "user"],
        )
        self.assertEqual(
            self.lines("aws-secrets.log"),
            [
                "sairo/db/app",
                "sairo/db/migrator",
                "sairo/be/app-secrets",
                "sairo/db/member-runtime",
                "sairo/db/operator-runtime",
            ],
        )
        for secret in (self.MEMBER_PASSWORD, self.OPERATOR_PASSWORD):
            self.assertNotIn(secret, self.docker_log() + result.stdout + result.stderr)
            self.assertIn(secret, self.lines("psql-passwords"))
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_split_route_follows_the_operator_path_constants(self):
        resolver = (
            DEPLOY_SCRIPT.parents[1]
            / "src/main/java/com/sairo/be/global/security/PathAwareSessionIdResolver.java"
        ).read_text(encoding="utf-8")
        self.assertIn('OPERATOR_PATH_PREFIX = "/api/ops/";', resolver)
        self.assertIn('OPERATOR_ARCHIVE_GRANT_PATH = "/api/archive-grants";', resolver)
        self.assertIn('"POST".equals(request.getMethod()) && OPERATOR_ARCHIVE_GRANT_PATH', resolver)

    def test_v68_migration_requires_the_guarded_installer(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("68\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("63\n", encoding="utf-8")
        (self.deploy_dir / "api-deploy-disabled").touch()
        for name in ("api", "api-alt", "api-ops"):
            (self.stub / f"running-{name}").unlink(missing_ok=True)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": ""})

        self.assertEqual(result.returncode, 1)
        self.assertIn("requires the default SSM installer", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())

    def test_v68_migration_refuses_missing_hold_and_running_old_slots(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("68\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("63\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
        self.assertEqual(result.returncode, 1)
        self.assertIn("migration-only mode", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

        (self.deploy_dir / "api-deploy-disabled").touch()
        self.assertTrue((self.stub / "running-api").is_file())
        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
        self.assertEqual(result.returncode, 1)
        self.assertIn("old API runtime slots are still running", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())

    def test_v68_migration_requires_a_compatible_rollback_after_slots_are_drained(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("68\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("63\n", encoding="utf-8")
        disabled = self.deploy_dir / "api-deploy-disabled"
        disabled.touch()
        for name in ("api", "api-alt", "api-ops"):
            (self.stub / f"running-{name}").unlink(missing_ok=True)

        migration = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
        self.assertEqual(migration.returncode, 0, migration.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "68")
        self.assertEqual(self.started(), [])

        disabled.unlink()
        (self.stub / "flyway-version").write_text("68\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)
        recovery = self.run_deploy(
            extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"}
        )
        self.assertEqual(recovery.returncode, 1)
        self.assertIn("api-ops-alt never became ready", recovery.stderr)
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(starts)
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_v69_first_deploy_from_a_v68_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("69\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("68\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "69")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v115_split_migration_defers_backfill_until_after_flyway_commits(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        for service in ("api", "api-alt", "api-ops"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("115\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("114\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        log = self.docker_log()
        migration = "SPRING_FLYWAY_INIT_SQLS=SET lock_timeout = '3s'; SET statement_timeout = '900s'; SET sairo.defer_customer_phone_pair_backfill = 'on'"
        self.assertLess(log.index(migration), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api-ops"))
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        self.assertEqual(self.read("minimum-runtime-schema"), "115")

    def test_v115_split_migration_resumes_pending_grants_before_any_slot_changes(self):
        self.assert_v115_resume_before_slot_changes("115", "115")

    def test_v116_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("116", "116")

    def test_v117_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("117", "117")

    def test_v118_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("118", "118")

    def test_v119_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("119", "119")

    def test_v120_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("120", "120")

    def test_v121_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("121", "121")

    def test_v122_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("122", "122")

    def test_v123_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("123", "123")

    def test_v124_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("124", "124")

    def test_v125_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("125", "125")

    def test_v126_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("126", "126")

    def test_v127_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("127", "127")

    def test_v128_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("128", "128")

    def test_v130_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("130", "130")

    def test_v131_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("131", "131")

    def test_v132_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("132", "132")

    def test_v137_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("137", "137")

    def test_v138_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("138", "138")

    def test_v145_split_migration_resumes_v115_backfill_after_floor_is_written(self):
        self.assert_v115_resume_before_slot_changes("145", "145")

    def test_v149_resume_requires_recorded_v132_upgrade_and_matching_image_and_floor(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        for service in ("api", "api-alt", "api-ops"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("149\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("148\n", encoding="utf-8")
        for flag in ("migrated", "db-check-fail-after-migrate", "reviewed-grant-bundle", "v115-pending"):
            (self.stub / flag).touch()
        env = {"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"}
        pending = self.deploy_dir / "pending-split-schema"
        floor = self.deploy_dir / "minimum-runtime-schema"
        floor.write_text("149\n", encoding="utf-8")
        recorded = f"132 149 {NEW_TAG}\n"
        for invalid in (None, f"132 149 {OLD_TAG}\n", f"129 149 {NEW_TAG}\n", f"132 148 {NEW_TAG}\n",
                        recorded + recorded, recorded.rstrip(), recorded.strip() + " extra\n"):
            if invalid is not None:
                pending.write_text(invalid, encoding="utf-8")
            result = self.run_deploy(extra_env=env)
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn("no resumable V115 transition", result.stderr)
            self.assertEqual(self.started(), [])
            self.assertFalse((self.stub / "reviewed-grants-applied").exists())
        pending.write_text(recorded, encoding="utf-8")
        floor.write_text("132\n", encoding="utf-8")
        result = self.run_deploy(extra_env=env)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("no resumable V115 transition", result.stderr)
        self.assertEqual(self.started(), [])
        floor.write_text("149\n", encoding="utf-8")
        result = self.run_deploy(extra_env=env)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        self.assertFalse(pending.exists())
        log = self.docker_log()
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api-ops"))

    def test_v129_target_is_not_resumable_until_the_resume_range_is_reviewed(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        for service in ("api", "api-alt", "api-ops"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("129\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("115\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("129\n", encoding="utf-8")
        (self.stub / "migrated").touch()
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()
        (self.stub / "v115-pending").touch()

        blocked = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(blocked.returncode, 1, blocked.stderr)
        self.assertIn("no resumable V115 transition", blocked.stderr)
        self.assertEqual(self.started(), [])
        self.assertFalse((self.stub / "reviewed-grants-applied").is_file())

    def test_v116_split_migration_resumes_a_recorded_transition_before_v115(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        for service in ("api", "api-alt", "api-ops"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("116\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("93\n", encoding="utf-8")
        (self.stub / "migrate-exit").write_text("1\n", encoding="utf-8")
        env = {"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"}

        failed = self.run_deploy(extra_env=env)
        self.assertEqual(failed.returncode, 1, failed.stderr)
        self.assertIn("migration failed", failed.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "116")
        self.assertEqual(self.read("pending-split-schema"), f"93 116 {NEW_TAG}")
        self.assertEqual(self.started(), [])

        (self.stub / "migrate-exit").unlink()
        (self.stub / "flyway-version").write_text("114\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()
        (self.stub / "v115-pending").touch()
        resumed = self.run_deploy(extra_env=env)
        self.assertEqual(resumed.returncode, 0, resumed.stderr)
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        self.assertFalse((self.deploy_dir / "pending-split-schema").exists())

    def test_v149_migration_stopped_partway_keeps_old_slots_and_resumes_with_the_same_image(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        for service in ("api", "api-alt", "api-ops"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("149\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
        (self.stub / "migrate-exit").write_text("1\n", encoding="utf-8")
        env = {"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"}

        stopped = self.run_deploy(extra_env=env)

        self.assertEqual(stopped.returncode, 1, stopped.stderr)
        self.assertIn("migration failed", stopped.stderr)
        self.assertEqual(self.started(), [])
        self.assertEqual(self.read("pending-split-schema"), f"132 149 {NEW_TAG}")

        (self.stub / "migrate-exit").unlink()
        (self.stub / "flyway-version").write_text("145\n", encoding="utf-8")
        for flag in ("db-check-fail-after-migrate", "reviewed-grant-bundle", "v115-pending"):
            (self.stub / flag).touch()
        resumed = self.run_deploy(extra_env=env)

        self.assertEqual(resumed.returncode, 0, resumed.stderr)
        log = self.docker_log()
        self.assertEqual(log.count("SPRING_FLYWAY_INIT_SQLS=SET lock_timeout = '3s';"), 2)
        self.assertLess(log.rindex("SPRING_FLYWAY_INIT_SQLS="), log.index("up -d api-ops"))
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        self.assertFalse((self.deploy_dir / "pending-split-schema").exists())

    def assert_v115_resume_before_slot_changes(self, target, floor):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        for service in ("api", "api-alt", "api-ops"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text(f"{target}\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("115\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text(f"{floor}\n", encoding="utf-8")
        (self.stub / "migrated").touch()
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        blocked = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(blocked.returncode, 1, blocked.stderr)
        self.assertIn("no resumable V115 transition", blocked.stderr)
        self.assertEqual(self.started(), [])
        self.assertFalse((self.stub / "reviewed-grants-applied").is_file())

        (self.stub / "v115-pending").touch()
        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("resuming the reviewed V115 data and grants", result.stdout)
        log = self.docker_log()
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api-ops"))
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())

    def test_v69_image_can_be_redeployed_once_the_database_is_at_v69(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("69\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("69\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("69\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "69")

    def test_v68_labelled_image_is_refused_once_the_database_is_at_v69(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("68\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("69\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v68_image_is_refused_after_the_v69_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("69\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("68\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("68\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "69")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def assert_refused_while_the_database_keeps_v103(self, label, database="103"):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text(f"{label}\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text(f"{database}\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_v101_image_is_refused_while_the_database_keeps_v103(self):
        self.assert_refused_while_the_database_keeps_v103("101")

    def test_v93_image_is_refused_while_the_database_keeps_v103(self):
        self.assert_refused_while_the_database_keeps_v103("93")

    def test_v103_image_is_refused_while_the_database_keeps_v104(self):
        self.assert_refused_while_the_database_keeps_v103("103", database="104")

    def test_v104_image_is_refused_while_the_database_keeps_v105(self):
        self.assert_refused_while_the_database_keeps_v103("104", database="105")

    def test_v105_image_is_refused_while_the_database_keeps_v106(self):
        self.assert_refused_while_the_database_keeps_v103("105", database="106")

    def test_v103_fix_forward_image_redeploys_at_the_v103_floor(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("103\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("103\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("103\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "103")

    def test_v101_image_redeploys_only_after_v103_is_reverted_and_the_floor_is_lowered(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("101\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("101\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("103\n", encoding="utf-8")

        blocked = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(blocked.returncode, 1)
        self.assertIn("cannot serve the database runtime schema", blocked.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

        (self.deploy_dir / "minimum-runtime-schema").write_text("101\n", encoding="utf-8")
        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "101")

    def test_v70_first_deploy_from_a_v69_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("70\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("69\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "70")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v70_image_can_be_redeployed_once_the_database_is_at_v70(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("70\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("70\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("70\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "70")

    def test_v69_labelled_image_is_refused_once_the_database_is_at_v70(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("69\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("70\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v69_image_is_refused_after_the_v70_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("70\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("69\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("69\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "70")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_v73_first_deploy_from_a_v70_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("73\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("70\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "73")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v73_image_can_be_redeployed_once_the_database_is_at_v73(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("73\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("73\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("73\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "73")

    def test_v70_labelled_image_is_refused_once_the_database_is_at_v73(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("70\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("73\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v70_image_is_refused_after_the_v73_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("73\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("70\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("70\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "73")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_v74_first_deploy_from_a_v73_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("74\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("73\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "74")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v74_image_can_be_redeployed_once_the_database_is_at_v74(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("74\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("74\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("74\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "74")

    def test_v73_labelled_image_is_refused_once_the_database_is_at_v74(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("73\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("74\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v73_image_is_refused_after_the_v74_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("74\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("73\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("73\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "74")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_v76_first_deploy_from_a_v74_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("76\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("74\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "76")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v76_image_can_be_redeployed_once_the_database_is_at_v76(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("76\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("76\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("76\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "76")

    def test_v74_labelled_image_is_refused_once_the_database_is_at_v76(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("74\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("76\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v74_image_is_refused_after_the_v76_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("76\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("74\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("74\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "76")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_v77_first_deploy_from_a_v76_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("77\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("76\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "77")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v77_image_can_be_redeployed_once_the_database_is_at_v77(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("77\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("77\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("77\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "77")

    def test_v76_labelled_image_is_refused_once_the_database_is_at_v77(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("76\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("77\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v76_image_is_refused_after_the_v77_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("77\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("76\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("76\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "77")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_v78_first_deploy_from_a_v77_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("78\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("77\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "78")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v78_image_can_be_redeployed_once_the_database_is_at_v78(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("78\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("78\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("78\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "78")

    def test_v77_labelled_image_is_refused_once_the_database_is_at_v78(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("77\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("78\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v77_image_is_refused_after_the_v78_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("78\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("77\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("77\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "78")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_v85_first_deploy_from_a_v80_database_prepares_migrates_and_applies_grants(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("85\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("80\n", encoding="utf-8")
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "85")
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_v85_image_can_be_redeployed_once_the_database_is_at_v85(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("85\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("85\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("85\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("minimum-runtime-schema"), "85")

    def test_v80_labelled_image_is_refused_once_the_database_is_at_v85(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("80\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("85\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("exceeds the target runtime coverage", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_rollback_to_a_v80_image_is_refused_after_the_v85_floor_is_recorded(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("85\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("80\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("80\n", encoding="utf-8")
        self.set_healthy(OLD_TAG)

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.read("minimum-runtime-schema"), "85")
        self.assertIn("api-ops and api keep serving", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        starts = [line for line in self.docker_lines() if "up -d " in line]
        self.assertTrue(all(f"IMAGE_TAG={NEW_TAG} " in line for line in starts))

    def test_upgrade_from_v93_waits_for_guarded_member_and_operator_slots_before_migrating(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("94\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("93\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("93\n", encoding="utf-8")
        (self.stub / "running-api").touch()
        (self.stub / "running-api-ops").touch()
        (self.stub / "terms-guard-stub-api").touch()

        blocked = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
        self.assertEqual(blocked.returncode, 1, blocked.stderr)
        self.assertIn("every existing API slot needs the terms 1.2 notice guard", blocked.stderr)
        self.assertFalse((self.stub / "migrated").exists())
        self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())

        (self.stub / "terms-guard-stub-api-ops").touch()
        deployed = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
        self.assertEqual(deployed.returncode, 0, deployed.stderr)
        self.assertTrue((self.stub / "migrated").is_file())
        self.assertEqual(self.read("minimum-runtime-schema"), "94")

    def test_upgrade_from_below_v93_into_later_schema_waits_for_guarded_slots(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("100\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("80\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("80\n", encoding="utf-8")
        (self.stub / "running-api").touch()

        blocked = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
        self.assertEqual(blocked.returncode, 1, blocked.stderr)
        self.assertIn("every existing API slot needs the terms 1.2 notice guard", blocked.stderr)
        self.assertFalse((self.stub / "migrated").exists())

    def test_every_later_upgrade_still_waits_for_guarded_slots(self):
        self.prepare_split_nginx(port="8080")
        self.enable_split()
        self.mark_verified()
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("101\n", encoding="utf-8")
        (self.stub / f"runtime-schema-{OLD_TAG}").write_text("100\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("100\n", encoding="utf-8")
        (self.stub / "running-api").touch()
        (self.stub / "running-api-ops").touch()
        (self.stub / "terms-guard-stub-api-ops").touch()

        blocked = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
        self.assertEqual(blocked.returncode, 1, blocked.stderr)
        self.assertIn("every existing API slot needs the terms 1.2 notice guard", blocked.stderr)
        self.assertFalse((self.stub / "migrated").exists())
        self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())

    def test_split_preflight_failure_stops_before_migration_and_keeps_app_env(self):
        for user in ("sairo_member_runtime", "sairo_operator_runtime", "user"):
            with self.subTest(user=user):
                self.reset_run_state()
                self.prepare_managed_nginx(port="8080")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.enable_split()
                (self.deploy_dir / "env").mkdir()
                (self.deploy_dir / "env" / "app.env").write_text("SENTINEL=1\n", encoding="utf-8")
                (self.stub / f"db-check-fail-{user}").touch()

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("before migration", result.stderr)
                self.assertNotIn("run --rm migrate", self.docker_log())
                self.assertNotIn("up -d", self.docker_log())
                self.assertEqual(self.env_lines("app.env"), ["SENTINEL=1"])
                self.assertFalse(self.route_conf().exists())

    def test_grant_coverage_failure_after_migration_leaves_containers_untouched(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.enable_split()
        (self.stub / "db-check-fail-after-migrate").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("run --rm migrate", self.docker_log())
        self.assertIn("split-apply.sh apply", result.stderr)
        self.assertNotIn("up -d", self.docker_log())
        self.assertFalse(self.route_conf().exists())
        self.assertFalse((self.deploy_dir / "env" / "app.env").exists())

    def test_reviewed_grants_cover_migration_before_split_containers_start(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.enable_split()
        (self.stub / "db-check-fail-after-migrate").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.stub / "reviewed-grants-applied").is_file())
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("cp sairo-runtime-grant-fixture:"))
        self.assertLess(log.index("cp sairo-runtime-grant-fixture:"), log.index("up -d api"))

    def test_covered_schema_is_verified_before_split_containers_start(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        log = self.docker_log()
        self.assertLess(log.index("run --rm migrate"), log.index("SPLIT verify"))
        self.assertLess(log.index("SPLIT verify"), log.index("up -d api"))
        self.assertNotIn("SPLIT apply", log)

    def test_covered_schema_that_fails_verification_is_repaired_before_split_containers_start(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.enable_split()
        (self.stub / "split-verify-fails").touch()
        (self.stub / "reviewed-grant-bundle").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        log = self.docker_log()
        self.assertLess(log.index("SPLIT verify"), log.index("SPLIT apply"))
        self.assertLess(log.index("SPLIT apply"), log.index("up -d api"))

    def test_covered_schema_that_cannot_be_repaired_leaves_containers_untouched(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.enable_split()
        (self.stub / "split-verify-fails").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("SPLIT apply", self.docker_log())
        self.assertIn("split-apply.sh apply", result.stderr)
        self.assertNotIn("up -d", self.docker_log())
        self.assertFalse(self.route_conf().exists())

    def test_split_refuses_an_image_without_the_split_label(self):
        self.prepare_managed_nginx(port="8080")
        self.enable_split()
        (self.stub / f"unlabelled-split-{NEW_TAG}").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("cannot run the separated member and operator database runtimes", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertEqual(self.lines("psql-users"), [])

    def test_split_rejects_runtime_secrets_for_other_roles_or_weak_passwords(self):
        cases = {
            "username": {**DB_SECRET, "username": "sairo_app", "password": self.MEMBER_PASSWORD},
            "password": {**DB_SECRET, "username": "sairo_member_runtime", "password": "short"},
            "host": {**DB_SECRET, "host": "other.invalid", "username": "sairo_member_runtime", "password": self.MEMBER_PASSWORD},
        }
        for name, secret in cases.items():
            with self.subTest(case=name):
                self.reset_run_state()
                self.enable_split()
                self.write_secret("sairo_db_member-runtime", secret)

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertNotIn("run --rm migrate", self.docker_log())
                self.assertNotIn("short", result.stdout + result.stderr)

    def test_split_requires_managed_nginx(self):
        self.set_healthy(NEW_TAG)
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("needs the managed nginx upstream", result.stderr)
        self.assertNotIn("up -d", self.docker_log())

    def test_split_refuses_a_proxy_pass_with_a_uri(self):
        self.prepare_managed_nginx(port="8080")
        self.write_app_conf(self.APP_CONF.replace("127.0.0.1:8080;", "sairo_api/;"))
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("carries a URI", result.stderr)
        self.assertFalse(self.route_conf().exists())
        self.assertEqual(self.upstream_port(), "8080")
        self.assertIn(["api-ops"], self.stopped())

    def test_failed_first_operator_keeps_the_legacy_runtime_on_every_route(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / "healthy-ops-tags").write_text("", encoding="utf-8")
        self.mark_verified()
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.started(), ["api-ops"])
        self.assertEqual(self.stopped(), [["api-ops"]])
        self.assertFalse(self.route_conf().exists())
        self.assertIn("proxy_pass http://sairo_api;", (self.nginx_dir / "app.conf").read_text(encoding="utf-8"))
        self.assertIn("DB_APP_USERNAME=user", self.env_lines("app.env"))
        self.assertNotIn("SAIRO_DB_RUNTIME_MODE=MEMBER", self.env_lines("app.env"))
        self.assertEqual((self.stub / "running-api").read_text(encoding="utf-8").strip(), OLD_TAG)
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_failed_first_member_stops_the_operator_and_restores_the_legacy_env(self):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(OLD_TAG)
        (self.stub / "healthy-ops-tags").write_text(f"{NEW_TAG}\n{OLD_TAG}\n", encoding="utf-8")
        self.mark_verified()
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.started(), ["api-ops", "api-alt"])
        self.assertEqual(self.stopped(), [["api-alt"], ["api-ops"]])
        self.assertFalse(self.route_conf().exists())
        self.assertEqual(self.upstream_port(), "8080")
        self.assertIn("DB_APP_USERNAME=user", self.env_lines("app.env"))
        self.assertEqual((self.stub / "running-api").read_text(encoding="utf-8").strip(), OLD_TAG)

    def test_failed_first_in_place_member_rolls_back_with_the_legacy_env(self):
        self.prepare_managed_nginx(port="8080", memory_mb=500)
        self.set_healthy(OLD_TAG)
        (self.stub / "healthy-ops-tags").write_text(f"{NEW_TAG}\n{OLD_TAG}\n", encoding="utf-8")
        self.mark_verified()
        self.enable_split()
        seen = self.stub / "env-at-rollback"
        docker = self.bin / "docker"
        docker.write_text(
            docker.read_text(encoding="utf-8").replace(
                '*"up -d api"*)',
                '*"up -d api"*)\n    cp "${SAIRO_DEPLOY_DIR}/env/app.env" "${STUB_DIR}/env-at-rollback"',
                1,
            ),
            encoding="utf-8",
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.started(), ["api-ops", "api", "api"])
        self.assertIn(f"rollback to {OLD_TAG} is healthy", result.stdout)
        self.assertIn("DB_APP_USERNAME=user", seen.read_text(encoding="utf-8"))
        self.assertIn(["api-ops"], self.stopped())
        self.assertFalse(self.route_conf().exists())
        self.assertNotIn(" down;", self.upstream_conf().read_text(encoding="utf-8"))

    def test_failed_split_operator_keeps_the_previous_one_at_the_v114_floor(self):
        self.prepare_split_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        (self.stub / "healthy-ops-tags").write_text(OLD_TAG + "\n", encoding="utf-8")
        self.mark_verified()
        self.enable_split()
        for tag in (NEW_TAG, OLD_TAG):
            (self.stub / f"runtime-schema-{tag}").write_text("114\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("114\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("114\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.stopped(), [["api-ops-alt"]])
        self.assertEqual((self.stub / "running-api-ops").read_text(encoding="utf-8").strip(), OLD_TAG)
        self.assertNotIn(" down;", self.route_conf().read_text(encoding="utf-8"))
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)
        self.assertEqual(self.read("minimum-runtime-schema"), "114")

    def test_split_deploy_overlaps_the_operator_and_stops_it_after_the_member_switch(self):
        for current, target, old, new in (
            ("8082", "8083", "api-ops", "api-ops-alt"),
            ("8083", "8082", "api-ops-alt", "api-ops"),
        ):
            with self.subTest(current=current):
                self.reset_run_state()
                self.prepare_split_nginx(port="8080", ops_port=current)
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                self.enable_split()

                result = self.run_deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.started(), [new, "api-alt"])
                self.assertEqual(self.stopped(), [["api"], [old]])
                self.assertLess(self.index_of("up -d api-alt"), self.index_of(f" stop {old}"))
                route = self.route_conf().read_text(encoding="utf-8")
                self.assertIn(f"server 127.0.0.1:{target} max_fails=0;", route)
                self.assertNotIn(f"127.0.0.1:{current}", route)
                self.assertNotIn(" down;", route)
                self.assertEqual(self.upstream_port(), "8081")

                for phase in (f"operator-ready {new}", "member-ready api-alt", f"operator-live {new}",
                              "member-final api-alt", f"operator-final {new}"):
                    self.assertIn(f"verified {phase} {NEW_TAG} sha256:" + "d"*64, result.stdout)
                self.assertIn(f"split complete {NEW_TAG} sha256:" + "d"*64, result.stdout)

    def test_unverified_live_split_runtime_cannot_be_promoted(self):
        for name in ("no-runtime-container", "wrong-runtime-image", "wrong-image-id",
                     "no-ecr-digest", "old-jvm-version", "runtime-metadata-fails", "wrong-member-only"):
            with self.subTest(failure=name):
                self.reset_run_state()
                self.prepare_split_nginx(port="8080")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                self.enable_split()
                (self.stub / name).touch()
                result = self.run_deploy()
                unread = name == "runtime-metadata-fails"
                self.assertEqual(result.returncode, 3 if unread else 1, result.stderr)
                self.assertNotIn("split complete", result.stdout)
                self.assertIn("could not be read for operator-ready" if unread else "runtime identity missing or inconsistent",
                              result.stderr)
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("server 127.0.0.1:8082 max_fails=0;", self.route_conf().read_text())
                if name == "wrong-member-only":
                    self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])
                else:
                    self.assertEqual(self.started(), ["api-ops-alt"])
                    self.assertEqual(self.stopped(), [] if unread else [["api-ops-alt"]])

    def test_unready_operator_leaves_both_live_slots_untouched(self):
        for name in ("health", "probe"):
            with self.subTest(failure=name):
                self.reset_run_state()
                self.prepare_split_nginx(port="8080")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                self.enable_split()
                if name == "health":
                    (self.stub / "healthy-ops-tags").write_text(OLD_TAG + "\n", encoding="utf-8")
                else:
                    (self.stub / "probe-fail").write_text("8083", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertEqual(self.started(), ["api-ops-alt"])
                self.assertEqual(self.stopped(), [["api-ops-alt"]])
                route = self.route_conf().read_text(encoding="utf-8")
                self.assertIn("server 127.0.0.1:8082 max_fails=0;", route)
                self.assertNotIn("8083", route)
                self.assertTrue((self.stub / "running-api-ops").is_file())
                self.assertEqual(self.upstream_port(), "8080")
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_split_never_switches_on_invalid_health_or_aborted_auth_probes(self):
        for slot, path, response in (
            (8083, "/actuator/health", "\n200"),
            (8083, "/actuator/health/readiness", '{"status":"DOWN"}\n200'),
            (8083, "/actuator/health", '{"status":"UP"}\n302'),
            (8083, "/actuator/health", '{"status":"UP"}{}\n200'),
            (8081, "/actuator/health/readiness", 'not JSON\n200'),
            (8081, "/actuator/health", '{"status":"UNKNOWN"}\n200'),
            (8081, "/actuator/health/readiness", '{}\n200'),
            (8083, "/api/ops/me", None),
            (8081, "/api/me", None),
        ):
            with self.subTest(slot=slot, path=path, response=response):
                self.reset_run_state()
                self.prepare_split_nginx(port="8080")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                self.enable_split()
                if response is None:
                    (self.stub / "abort-probe").write_text(str(slot), encoding="utf-8")
                else:
                    (self.stub / "invalid-url").write_text(f":{slot}{path}", encoding="utf-8")
                    (self.stub / "health-reply").write_text(response, encoding="utf-8")
                result = self.run_deploy()
                self.assertEqual(result.returncode, 1)
                expected = ["api-ops-alt"] if slot == 8083 else ["api-ops-alt", "api-alt"]
                self.assertEqual(self.started(), expected)
                self.assertEqual(self.stopped(), [[s] for s in reversed(expected)])
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("server 127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_failed_member_returns_the_operator_paths_to_the_previous_operator(self):
        self.prepare_split_nginx(port="8080")
        self.set_healthy(OLD_TAG)
        (self.stub / "healthy-ops-tags").write_text(NEW_TAG + "\n" + OLD_TAG + "\n", encoding="utf-8")
        self.mark_verified()
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.started(), ["api-ops-alt", "api-alt"])
        self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])
        self.assertIn("server 127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual((self.stub / "running-api-ops").read_text(encoding="utf-8").strip(), OLD_TAG)
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_split_deploy_refuses_before_migration_when_both_runtimes_cannot_overlap(self):
        self.prepare_split_nginx(port="8080", memory_mb=2500)
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.enable_split()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("2500MB available, 2600MB needed", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertEqual(self.started(), [])
        self.assertEqual(self.stopped(), [])

    def split_ready(self, **options):
        self.prepare_split_nginx(port="8080", **options)
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split()

    def test_previous_instances_wait_for_requests_imports_and_scheduled_jobs(self):
        self.split_ready()
        (self.stub / "open-connections").write_text("3", encoding="utf-8")
        (self.stub / "running-imports").write_text(
            "imports:2;locks:0;charges:0\nimports:1;locks:1;charges:0\nimports:0;locks:2;charges:0\nimports:0;locks:0;charges:0\n", encoding="utf-8"
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.stub / "open-connections").read_text(encoding="utf-8").strip(), "0")
        self.assertIn("dst 127.0.0.1:8080", self.docker_log())
        query = (self.stub / "psql-last-input").read_text(encoding="utf-8")
        self.assertIn("l.locked_by IN ('host-stub-api-ops')", query)
        self.assertIn("j.job_name = 'import-support-payment' AND j.status = 'RUNNING'", query)
        self.assertIn("waiting for running imports, scheduled jobs and charges", result.stdout)
        self.assertEqual(self.stopped(), [["api"], ["api-ops"]])

    def test_instances_with_unfinished_or_unknown_work_are_never_stopped(self):
        for name in ("import", "job", "charge", "database", "sockets", "requests"):
            with self.subTest(work=name):
                self.reset_run_state()
                self.split_ready()
                if name == "sockets":
                    (self.stub / "ss-fails").touch()
                elif name == "requests":
                    (self.stub / "open-connections").write_text("100000", encoding="utf-8")
                else:
                    answer = {"import": "imports:1;locks:0;charges:0", "job": "imports:0;locks:1;charges:0", "charge": "imports:0;locks:0;charges:1", "database": "failed"}[name]
                    (self.stub / "running-imports").write_text(answer + "\n", encoding="utf-8")

                result = self.run_deploy(
                    extra_env={"WORK_DRAIN_SECONDS": "10", "DRAIN_MAX_SECONDS": "5"}
                )

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("this deployment is not finished", result.stderr)
                self.assertEqual(self.read("last-good-tag"), NEW_TAG)
                self.assertIn("ACTION REQUIRED: api is left running", result.stderr)
                self.assertIn("ACTION REQUIRED: api-ops is left running", result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.upstream_port(), "8081")

    def test_each_switch_refuses_unresolved_payments_and_empty_results(self):
        steps = {1: [], 2: ["api-ops-alt"], 3: ["api-ops-alt", "api-alt"], 4: ["api-ops-alt", "api-alt"]}
        for answer in ("", "payment-gate:busy", "payment-gate:idle\npayment-gate:busy",
                       "payment-gate:idle\npayment-gate:idle\npayment-gate:busy",
                       "payment-gate:idle\npayment-gate:idle\npayment-gate:idle\npayment-gate:busy"):
            with self.subTest(answer=answer):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "payment-gate").write_text(answer + "\n", encoding="utf-8")
                result = self.run_deploy()
                self.assertEqual(result.returncode, 1, result.stderr)
                if answer == "":
                    self.assertIn("payment state is unavailable", result.stderr)
                elif answer.count("\n") == 3:
                    waited = re.findall(r"a payment is still being sent after ([0-9]+)s, refusing route change", result.stderr)
                    self.assertEqual(len(waited), 2, result.stderr)
                    self.assertLess(int(waited[0]), 5, result.stderr)
                    self.assertGreaterEqual(int(waited[1]), 60, result.stderr)
                    self.assertLess(int(waited[1]), 65, result.stderr)
                    lines = self.docker_lines()
                    checks = [index for index, line in enumerate(lines) if line == "GATE payment"]
                    self.assertGreater(len(checks), 4)
                    self.assertEqual([line for line in lines[checks[3]:checks[-1]] if line.startswith("NGINX")], [])
                    self.assertEqual(lines[checks[-1]:].count("NGINX reload"), 1)
                    self.assertIn("nginx routes the operator paths back to api-ops", result.stderr)
                else:
                    self.assert_waited("a payment is still being sent after", 60, result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text())
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)
                self.assertEqual(self.started(), steps[answer.count("\n") + 1])
                self.assertEqual("run --rm migrate" in self.docker_log(), "\n" in answer)

    def test_last_payment_check_is_directly_before_each_route_change(self):
        self.split_ready()
        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        log = self.docker_lines()
        checks = [index for index, line in enumerate(log) if line == "GATE payment"]
        self.assertEqual(len(checks), 4)
        self.assertLess(checks[0], self.index_of("run --rm migrate"))
        for check in (checks[1], checks[3]):
            self.assertEqual(log[check + 1:check + 3], ["NGINX test", "NGINX reload"])

    def test_answer_of_a_database_client_that_then_fails_is_never_trusted(self):
        for gate, message, migrated in (
            ("payment-gate", "payment state is unavailable", False),
            ("exports", "running exports could not be checked", False),
            ("connection-limits", "connection limits of the runtime roles could not be checked", False),
            ("operator-connections", "could not be checked", False),
            ("member-connections", "could not be checked", False),
            ("billing-cycle", "previous billing cycle could not be checked", True),
        ):
            with self.subTest(gate=gate):
                self.reset_run_state()
                self.split_ready()
                (self.stub / f"{gate}-client-fails").touch()
                env = {}
                if gate == "exports":
                    (self.stub / f"runtime-schema-{NEW_TAG}").write_text("149\n", encoding="utf-8")
                    (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
                    for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
                        (self.stub / f"terms-guard-stub-{service}").touch()
                    env["SAIRO_SSM_RUNTIME_SCHEMA_GUARD"] = "1"

                result = self.run_deploy(extra_env=env)

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn(message, result.stderr)
                self.assertEqual((self.stub / "migrated").exists(), migrated)
                self.assertEqual(self.started(), [])
                self.assertEqual(self.stopped(), [])
        with self.subTest(gate="running work"):
            self.reset_run_state()
            self.split_ready()
            (self.stub / "running-imports-client-fails").touch()
            result = self.run_deploy()
            self.assertEqual(result.returncode, 3, result.stderr)
            self.assertEqual(self.stopped(), [])

    def test_role_limits_must_hold_two_instances_before_the_database_changes(self):
        for limits, allowed in (("35:25", True), ("30:20", True), ("-1:-1", True), ("25:25", False),
                                ("35:10", False), ("0:0", False), ("35", False)):
            with self.subTest(limits=limits):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "connection-limits").write_text(f"connection-limits:{limits}\n", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode == 0, allowed, result.stderr)
                self.assertEqual("run --rm migrate" in self.docker_log(), allowed)
                if not allowed:
                    self.assertEqual((self.started(), self.stopped(), self.reloads()), ([], [], []))
                    self.assertEqual(self.upstream_port(), "8080")
                    if limits != "35":
                        self.assertIn("ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35", result.stderr)

    def test_switch_waits_for_a_payment_being_sent_and_continues_once_it_ends(self):
        self.split_ready()
        (self.stub / "payment-gate").write_text(
            "payment-gate:busy\npayment-gate:busy\npayment-gate:idle\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.upstream_port(), "8081")
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_payment_gate_counts_only_payments_being_sent(self):
        script = DEPLOY_SCRIPT.read_text(encoding="utf-8")
        sending = script[script.index("sending_payments() {"):script.index("work_query() {")]
        self.assertIn("application_name = 'sairo-payment-send-lock'", sending)
        self.assertNotIn("VERIFYING", sending)
        self.assertNotIn("billing_invoice", sending)
        self.assertEqual(script.count("$(sending_payments)"), 2)

    def unfinished_release(self):
        self.split_ready()
        (self.stub / "running-imports").write_text("imports:0;locks:1;charges:0\n", encoding="utf-8")
        result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})
        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertEqual(self.stopped(), [])
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)
        for service, tag in (("api", OLD_TAG), ("api-ops", OLD_TAG), ("api-alt", NEW_TAG), ("api-ops-alt", NEW_TAG)):
            self.assertEqual(self.lines(f"running-{service}"), [tag])
        (self.stub / "docker.log").unlink()

    def test_rerun_after_unstopped_previous_instances_stops_them_first(self):
        self.unfinished_release()
        (self.stub / "running-imports").unlink()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.stopped(), [["api"], ["api-ops"], ["api-alt"], ["api-ops-alt"]])
        self.assertLess(self.index_of(" stop api-ops"), self.index_of("run --rm migrate"))
        self.assertEqual(self.upstream_port(), "8080")

    def test_next_release_never_starts_while_previous_instances_are_unstopped(self):
        self.unfinished_release()
        following = "c" * 40
        self.set_healthy(NEW_TAG, following)

        result = self.run_deploy(following, extra_env={"WORK_DRAIN_SECONDS": "10"})

        self.assertEqual(result.returncode, 1)
        self.assertIn(f"refusing {following} before migration", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertEqual(self.started(), [])
        self.assertEqual(self.stopped(), [])
        self.assertEqual(self.upstream_port(), "8081")
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_second_instances_need_free_database_connections(self):
        for gate, answers, started, migrated in (
            ("operator-connections", "free-connections:3\n", [], False),
            ("member-connections", "free-connections:6\n", [], False),
            ("member-connections", "unreadable\n", [], False),
            ("operator-connections", "free-connections:4\nfree-connections:3\n", [], True),
            ("member-connections", "free-connections:7\nfree-connections:6\n", ["api-ops-alt"], True),
        ):
            with self.subTest(gate=gate, answers=answers):
                self.reset_run_state()
                self.split_ready()
                (self.stub / gate).write_text(answers, encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("free database connections", result.stderr)
                self.assertEqual(self.started(), started)
                self.assertEqual(self.stopped(), [[name] for name in started])
                self.assertEqual("run --rm migrate" in self.docker_log(), migrated)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_live_pair_that_fails_after_the_switch_returns_to_the_previous_pair(self):
        for failing in ("8081", "8083"):
            with self.subTest(failing=failing):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "fail-after-member-switch").write_text(f":{failing}\n", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("nginx routes every path back to api and api-ops", result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)
                self.assertEqual(self.read("last-good-verified"), OLD_TAG)

    RECORDED = f'grep -qx {NEW_TAG} "${{SAIRO_DEPLOY_DIR}}/last-good-tag" 2>/dev/null'

    def instance_dies(self, port, when, code=7):
        (self.stub / "curl-hook").write_text(
            f'if {when}; then touch "${{STUB_DIR}}/gone"; fi\n'
            f'if [ -f "${{STUB_DIR}}/gone" ]; then case "${{url}}" in *:{port}/*) exit {code} ;; esac; fi\n',
            encoding="utf-8")

    def deploy_on_schema(self, previous="114", **env):
        self.split_ready()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("114\n", encoding="utf-8")
        if previous:
            for name in (OLD_TAG, "5" * 64):
                (self.stub / f"runtime-schema-{name}").write_text(previous + "\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("114\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("114\n", encoding="utf-8")
        return lambda: self.run_deploy(
            extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1", "WORK_DRAIN_SECONDS": "10", **env})

    def test_instance_that_dies_after_it_was_recorded_returns_the_route_by_itself(self):
        for dead in ("8081", "8083"):
            for code in (7, 52, 56):
                with self.subTest(dead=dead, code=code):
                    self.reset_run_state()
                    deploy = self.deploy_on_schema()
                    self.instance_dies(dead, self.RECORDED, code)

                    result = deploy()

                    self.assertEqual(result.returncode, 1, result.stderr)
                    self.assertIn(f"the new instance on port {dead} stopped answering", result.stderr)
                    self.assertIn("nginx routes every path back to api and api-ops", result.stderr)
                    self.assertEqual(self.upstream_port(), "8080")
                    self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                    self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])
                    self.assertEqual(self.read("last-good-tag"), OLD_TAG)
                    self.assertEqual(self.read("last-good-verified"), OLD_TAG)

    def test_route_is_not_returned_to_an_image_that_does_not_cover_the_database(self):
        for previous in ("113", "", "unknown"):
            with self.subTest(previous=previous):
                self.reset_run_state()
                deploy = self.deploy_on_schema(previous)
                self.instance_dies("8081", self.RECORDED)

                result = deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("not confirmed to support the current database", result.stderr)
                self.assertIn("no further instance is stopped", result.stderr)
                self.assertEqual(self.upstream_port(), "8081")
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_route_is_not_returned_to_a_pair_that_does_not_answer(self):
        for dead in ("8080", "8082"):
            with self.subTest(dead=dead):
                self.reset_run_state()
                deploy = self.deploy_on_schema()
                self.instance_dies(f"8081/*|*:{dead}", self.RECORDED)

                result = deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("not one running and answering pair", result.stderr)
                self.assertEqual(self.upstream_port(), "8081")
                self.assertEqual(self.stopped(), [])

    def test_route_is_not_returned_once_a_previous_instance_was_stopped(self):
        for dead in ("8081", "8083"):
            with self.subTest(dead=dead):
                self.reset_run_state()
                deploy = self.deploy_on_schema()
                self.instance_dies(dead, 'grep -q " stop api$" "${STUB_DIR}/docker.log"')

                result = deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertEqual(self.upstream_port(), "8081")
                self.assertEqual(self.stopped(), [["api"]])
                self.assertNotIn("nginx routes every path back", result.stderr)

    def test_short_break_or_slow_answer_does_not_return_the_route(self):
        deploy = self.deploy_on_schema()
        (self.stub / "curl-hook").write_text(
            f'if {self.RECORDED} && [[ "${{url}}" == *:8081/actuator/health/readiness && "$*" == *"%{{http_code}}"* ]]; then\n'
            '  seen=$(cat "${STUB_DIR}/misses" 2>/dev/null || echo 0)\n'
            '  if [ "${seen}" -lt 2 ]; then echo $((seen + 1)) > "${STUB_DIR}/misses"; exit 7; fi\n'
            'fi\n', encoding="utf-8")

        result = deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.lines("misses"), ["2"])
        self.assertEqual(self.upstream_port(), "8081")
        self.assertEqual(self.stopped(), [["api"], ["api-ops"]])

        self.reset_run_state()
        deploy = self.deploy_on_schema()
        self.instance_dies("8081", self.RECORDED, 28)

        result = deploy()

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertIn("a routed instance does not answer, port 8080 is kept", result.stderr)
        self.assertNotIn("nginx routes every path back", result.stderr)
        self.assertEqual(self.upstream_port(), "8081")
        self.assertEqual(self.stopped(), [])

    def test_operator_that_dies_before_the_member_switch_returns_its_route_at_once(self):
        switched = 'grep -q "127.0.0.1:8083 max_fails=0;" "${SAIRO_NGINX_DIR}/conf.d/sairo-api-route.conf"'
        started = 'grep -q "up -d api-alt$" "${STUB_DIR}/docker.log"'
        for when, stopped in ((switched, [["api-ops-alt"]]), (started, [["api-alt"], ["api-ops-alt"]])):
            with self.subTest(when=when):
                self.reset_run_state()
                deploy = self.deploy_on_schema(HEALTH_WAIT_SECONDS="180")
                (self.stub / "not-ready").write_text("8081", encoding="utf-8")
                self.instance_dies("8083", when)

                result = deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("the new instance on port 8083 stopped answering", result.stderr)
                self.assertIn("nginx routes the operator paths back to api-ops", result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.stopped(), stopped)
                self.assertLess(self.curl_count(), 60)
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_no_instance_is_stopped_when_neither_pair_answers_after_the_switch(self):
        self.split_ready()
        (self.stub / "fail-after-member-switch").write_text(":8081\n:8080\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertIn("all of them are left running", result.stderr)
        self.assertEqual(self.stopped(), [])
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_instance_is_kept_while_an_earlier_nginx_worker_still_drains(self):
        self.split_ready()
        worker = self.tmp / "proc" / "4242"
        worker.mkdir(parents=True)
        (worker / "cmdline").write_bytes(b"nginx: worker process is shutting down\0")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assert_waited("1 nginx workers of an earlier route remain after", 240, result.stderr, times=2)
        self.assertEqual(self.stopped(), [])
        self.assertEqual(self.upstream_port(), "8081")

    def test_connection_opened_during_the_hold_keeps_the_instance(self):
        for moment in ("late-connection", "late-connection-at-route"):
            with self.subTest(moment=moment):
                self.reset_run_state()
                self.split_ready()
                (self.stub / moment).touch()

                result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertIn("ACTION REQUIRED: api is left running", result.stderr)

    def test_hold_lost_while_stopping_is_reported_as_stopped_without_protection(self):
        for lost in ("break-fence", "hold-lost"):
            with self.subTest(lost=lost):
                self.reset_run_state()
                self.split_ready()
                (self.stub / lost).write_text("1", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("api is stopped but was not protected until it ended", result.stderr)
                self.assertNotIn("ACTION REQUIRED: api is left running", result.stderr)

    def test_hold_lost_before_the_stop_leaves_the_instance_running(self):
        self.split_ready()
        (self.stub / "hold-lost").write_text("0", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertEqual(self.stopped(), [])
        self.assertIn("ACTION REQUIRED: api is left running", result.stderr)

    def test_hold_lost_while_a_failed_instance_is_stopped_keeps_its_exit_code(self):
        self.split_ready()
        self.set_healthy(OLD_TAG)
        (self.stub / "hold-lost").write_text("1", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertIn("api-ops-alt is stopped but was not protected until it ended", result.stderr)
        self.assertEqual(self.upstream_port(), "8080")

    def test_limits_are_explained_before_the_runtime_logins(self):
        self.split_ready()
        (self.stub / "connection-limits").write_text("connection-limits:25:10\n", encoding="utf-8")
        for user in ("sairo_member_runtime", "sairo_operator_runtime"):
            (self.stub / f"db-check-fail-{user}").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35", result.stderr)

    def test_hold_lost_before_the_release_keeps_its_exit_code(self):
        self.cut_after_switch()
        (self.stub / "hold-lost").write_text("1", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertIn("api is stopped but was not protected until it ended", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_payment_started_during_the_export_wait_stops_the_schema_change(self):
        self.split_ready()
        for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("168\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
        (self.stub / "exports").write_text("exports:1:3\nexports:0:0\n", encoding="utf-8")
        (self.stub / "payment-gate").write_text("payment-gate:idle\npayment-gate:busy\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("a payment is still being sent", result.stderr)
        self.assertNotIn("SPRING_FLYWAY_INIT_SQLS", self.docker_log())
        self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())
        self.assertFalse((self.deploy_dir / "pending-split-schema").exists())

    def test_grants_are_not_applied_again_when_no_migration_was_pending(self):
        self.split_ready()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("168\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("168\n", encoding="utf-8")
        (self.stub / "split-verify-fails").touch()
        (self.deploy_dir / "pending-split-schema").write_text(f"132 168 {NEW_TAG}\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("no migration was pending, the grants are not applied again", result.stderr)
        self.assertNotIn("SPLIT apply", self.docker_log())
        self.assertEqual((self.started(), self.stopped()), ([], []))

    def test_unrestorable_nginx_files_are_kept_and_nothing_is_stopped(self):
        self.split_ready()
        (self.stub / "stale-route").write_text("127.0.0.1:8083", encoding="utf-8")
        real = shutil.which("mv")
        (self.bin / "mv").write_text(
            '#!/usr/bin/env bash\n'
            'if [[ "${*: -1}" == "${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf" ]] '
            '&& grep -qF 127.0.0.1:8083 "${SAIRO_NGINX_DIR}/conf.d/sairo-api-route.conf"; then exit 1; fi\n'
            f'exec {real} "$@"\n', encoding="utf-8", newline="\n")
        (self.bin / "mv").chmod(0o755)

        result = self.run_deploy()

        self.assertNotEqual(result.returncode, 0)
        kept = re.search(r"could not be restored, it is kept in (\S+)", result.stderr)
        self.assertIsNotNone(kept, result.stderr)
        self.addCleanup(shutil.rmtree, kept.group(1), ignore_errors=True)
        self.assertTrue((Path(kept.group(1)) / "upstream").is_file())
        self.assertEqual(self.stopped(), [])

    def finished_split(self):
        self.split_ready()
        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.upstream_port(), "8081")
        (self.stub / "docker.log").unlink()

    def test_truncated_nginx_files_are_restored_from_the_last_confirmed_ones(self):
        for name in ("sairo-api-upstream.conf", "sairo-api-route.conf"):
            for cut in (0, 60):
                with self.subTest(name=name, cut=cut):
                    self.reset_run_state()
                    self.finished_split()
                    path = self.nginx_dir / "conf.d" / name
                    path.write_bytes(path.read_bytes()[:cut])

                    result = self.run_deploy()

                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertIn("restoring the last confirmed ones", result.stderr)
                    self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])
                    self.assertEqual(self.upstream_port(), "8080")
                    self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))

    def test_truncated_nginx_files_are_not_guessed_from_an_uncertain_copy(self):
        for name in ("copy", "route"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.finished_split()
                kept = self.deploy_dir / "nginx-last-good"
                if name == "copy":
                    (kept / "route").write_text("upstream sairo_ops {\n", encoding="utf-8")
                else:
                    text = (kept / "route").read_text(encoding="utf-8").replace("8083", "8082")
                    (kept / "route").write_text(text, encoding="utf-8")
                self.route_conf().write_bytes(b"")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("ACTION REQUIRED: the nginx route files", result.stderr)
                self.assertEqual(self.route_conf().read_bytes(), b"")
                self.assertNotIn("run --rm migrate", self.docker_log())
                self.assertEqual(self.stopped(), [])

    def test_nginx_files_are_complete_whenever_they_are_replaced(self):
        self.split_ready()
        real = shutil.which("mv")
        (self.bin / "mv").write_text(
            '#!/usr/bin/env bash\n'
            'case "${*: -1}" in "${SAIRO_NGINX_DIR}/conf.d/"*)\n'
            '  for file in "${@: -2:1}" "${*: -1}"; do\n'
            '    [ "$(tail -n 1 "${file}")" = "}" ] || echo "incomplete ${file}" >> "${STUB_DIR}/incomplete"\n'
            '  done; echo replaced >> "${STUB_DIR}/replaced" ;;\n'
            'esac\n'
            f'exec {real} "$@"\n', encoding="utf-8", newline="\n")
        (self.bin / "mv").chmod(0o755)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.lines("incomplete"), [])
        self.assertEqual(len(self.lines("replaced")), 6)
        self.assertEqual([path.name for path in (self.nginx_dir / "conf.d").glob(".*")], [])
        script = DEPLOY_SCRIPT.read_text(encoding="utf-8")
        self.assertEqual(script.count('> "${NGINX_UPSTREAM_CONF}"'), 1)
        self.assertEqual(script.count('> "${NGINX_ROUTE_CONF}"'), 0)

    def cut_after_switch(self, member="8081", ops="8083"):
        self.prepare_split_nginx(port=member, ops_port=ops, running=NEW_TAG)
        self.set_healthy(OLD_TAG, NEW_TAG)
        self.mark_verified()
        self.enable_split()
        for service in ("api", "api-ops"):
            (self.stub / f"running-{service}").write_text(OLD_TAG + "\n", encoding="utf-8")

    def test_dead_new_instance_after_an_interrupted_switch_returns_to_the_recorded_pair(self):
        for member, ops, dead in (("8081", "8083", "8081"), ("8081", "8083", "8083"), ("8080", "8083", "8083")):
            with self.subTest(member=member, ops=ops, dead=dead):
                self.reset_run_state()
                self.cut_after_switch(member, ops)
                if member == "8080":
                    (self.stub / "running-api").write_text(OLD_TAG + "\n", encoding="utf-8")
                (self.stub / "probe-fail").write_text(dead, encoding="utf-8")
                (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("migration failed", result.stderr)
                self.assertIn("returning to the recorded pair on ports 8080 and 8082", result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(
                    self.stopped(), [["api-ops-alt"]] if member == "8080" else [["api-alt"], ["api-ops-alt"]])
                self.assertEqual(self.lines("running-api"), [OLD_TAG])
                self.assertEqual(self.lines("running-api-ops"), [OLD_TAG])

    def test_new_pair_that_is_not_ready_returns_to_the_recorded_pair(self):
        for port in ("8081", "8083"):
            with self.subTest(port=port):
                self.reset_run_state()
                self.cut_after_switch()
                (self.stub / "not-ready").write_text(port, encoding="utf-8")
                (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("returning to the recorded pair on ports 8080 and 8082", result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])

    def test_previous_pair_stays_a_way_back_after_the_new_one_is_recorded(self):
        for verified, pair in ((NEW_TAG, "stub-api stub-api-ops"), (OLD_TAG, "stub-api stub-api-ops"),
                               (NEW_TAG, "stub-replaced-api stub-api-ops"), (NEW_TAG, "stub-api"), (NEW_TAG, "")):
            with self.subTest(verified=verified, pair=pair):
                self.reset_run_state()
                self.cut_after_switch()
                (self.deploy_dir / "earlier-good-pair").write_text(pair + "\n", encoding="utf-8")
                (self.deploy_dir / "last-good-tag").write_text(NEW_TAG + "\n", encoding="utf-8")
                (self.deploy_dir / "last-good-verified").write_text(verified + "\n", encoding="utf-8")
                (self.stub / "probe-fail").write_text("8081", encoding="utf-8")
                (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                if pair != "stub-api stub-api-ops":
                    self.assertIn("the live route is ambiguous", result.stderr)
                    self.assertEqual((self.reloads(), self.stopped()), ([], []))
                    continue
                self.assertIn("returning to the recorded pair on ports 8080 and 8082", result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])

    def first_step_cut_with_the_oldest_pair_running(self):
        oldest, step = "c" * 40, OLD_TAG
        self.prepare_split_nginx(port="8081", ops_port="8083", running=step)
        self.set_healthy(oldest, step, NEW_TAG)
        self.mark_verified(step)
        self.enable_split()
        for service in ("api", "api-ops"):
            (self.stub / f"running-{service}").write_text(oldest + "\n", encoding="utf-8")
            (self.stub / f"image-id-stub-{service}").write_text("sha256:0000000000000000000000000000000000000000000000000000000000000000\n", encoding="utf-8")
        for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.deploy_dir / "earlier-good-pair").write_text("stub-api stub-api-ops\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("168\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("168\n", encoding="utf-8")
        for image, through in (("0" * 64, "132"), ("5" * 64, "168"), (step, "168"), (NEW_TAG, "168")):
            (self.stub / f"runtime-schema-{image}").write_text(through + "\n", encoding="utf-8")
        (self.stub / "running-api-alt").unlink()
        return step

    def test_next_release_never_returns_to_a_pair_older_than_the_database(self):
        for name in ("older", "label unreadable", "last good missing", "floor missing"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.first_step_cut_with_the_oldest_pair_running()
                if name == "label unreadable":
                    (self.stub / f"runtime-schema-{'0' * 64}").unlink()
                elif name == "last good missing":
                    (self.deploy_dir / "last-good-tag").unlink()
                elif name == "floor missing":
                    (self.deploy_dir / "minimum-runtime-schema").unlink()

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("is not confirmed to support the current database and is not used", result.stderr)
                self.assertIn("the live route is ambiguous", result.stderr)
                self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
                self.assertFalse((self.stub / "migrated").exists())
                self.assertEqual(self.upstream_port(), "8081")
                self.assertIn("127.0.0.1:8083 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))

    def test_same_release_returns_to_the_oldest_pair_and_finishes(self):
        step = self.first_step_cut_with_the_oldest_pair_running()

        result = self.run_deploy(tag=step, extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertIn("returning to the recorded pair on ports 8080 and 8082", result.stderr)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.stopped(), [["api-ops-alt"], ["api"], ["api-ops"]])
        self.assertEqual(self.upstream_port(), "8081")
        self.assertIn("127.0.0.1:8083 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
        self.assertEqual(self.read("last-good-tag"), step)

    def test_release_records_the_pair_it_replaced(self):
        self.split_ready()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("earlier-good-pair"), "stub-api stub-api-ops")
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_release_records_the_serving_pair_even_when_it_was_never_recorded(self):
        self.cut_after_switch()

        result = self.run_deploy(tag=OLD_TAG)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("earlier-good-pair"), "stub-api-alt stub-api-ops-alt")
        self.assertEqual(self.upstream_port(), "8080")

    def test_broken_or_mixed_serving_pair_stops_a_schema_change(self):
        for name in ("member not ready", "operator not ready", "mixed", "nothing runs"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
                    (self.stub / f"terms-guard-stub-{service}").touch()
                (self.stub / f"runtime-schema-{NEW_TAG}").write_text("168\n", encoding="utf-8")
                (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
                if name == "mixed":
                    (self.stub / "running-api-ops").write_text(NEW_TAG + "\n", encoding="utf-8")
                elif name == "nothing runs":
                    (self.stub / "running-api").unlink()
                    (self.stub / "running-api-ops").unlink()
                else:
                    (self.stub / "not-ready").write_text("8080" if name.startswith("member") else "8082", encoding="utf-8")

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                self.assertEqual(result.returncode, 1)
                self.assertIn("repair them before the database is changed", result.stderr)
                self.assertNotIn("SPRING_FLYWAY_INIT_SQLS", self.docker_log())
                self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())
                self.assertEqual((self.started(), self.stopped()), ([], []))
                self.assertEqual(self.upstream_port(), "8080")

    def test_missing_routed_instance_switches_both_new_ones_together(self):
        for missing in ("api", "api-ops"):
            with self.subTest(missing=missing):
                self.reset_run_state()
                self.split_ready()
                (self.stub / f"running-{missing}").unlink()

                result = self.run_deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("both are switched together", result.stdout)
                self.assertEqual(self.started(), ["api-ops-alt", "api-alt"])
                self.assertEqual(self.reloads_around_starts(), [1, 0, 1])
                self.assertEqual(self.upstream_port(), "8081")
                self.assertIn("127.0.0.1:8083 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertFalse((self.deploy_dir / "earlier-good-pair").exists())
                self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_missing_routed_instance_keeps_the_route_when_the_joint_switch_fails(self):
        for failure, value, reloads in (("not-ready", "8081", [1, 0, 0]), ("stale-route", "127.0.0.1:8081", [1, 0, 2])):
            with self.subTest(failure=failure):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "running-api").unlink()
                (self.stub / failure).write_text(value, encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertEqual(self.reloads_around_starts(), reloads)
                self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])
                self.assertTrue((self.stub / "running-api-ops").is_file())
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def interrupted_repair(self, waiting, image=NEW_TAG):
        self.split_ready()
        (self.stub / "running-api").unlink()
        (self.stub / f"running-{waiting}").write_text(image + "\n", encoding="utf-8")

    def test_repair_cut_before_the_second_start_continues_with_the_same_image(self):
        for waiting, routed_operator in (("api-ops-alt", True), ("api-ops-alt", False), ("api-alt", True)):
            with self.subTest(waiting=waiting, routed_operator=routed_operator):
                self.reset_run_state()
                self.interrupted_repair(waiting)
                if not routed_operator:
                    (self.stub / "running-api-ops").unlink()

                result = self.run_deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("no complete pair runs and only", result.stderr)
                self.assertEqual(self.started(), ["api-ops-alt", "api-alt"])
                self.assertEqual(self.reloads_around_starts(), [1, 0, 1])
                self.assertEqual(self.stopped(), [[waiting], ["api-ops"]] if routed_operator else [[waiting]])
                self.assertEqual(self.upstream_port(), "8081")
                self.assertIn("127.0.0.1:8083 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_repair_is_not_continued_with_another_image_or_while_a_pair_serves(self):
        for name in ("another image", "two images wait", "new pair serves", "crossed pair serves"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.interrupted_repair("api-ops-alt", "c" * 40 if name == "another image" else NEW_TAG)
                self.set_healthy(NEW_TAG, OLD_TAG, "c" * 40)
                if name == "two images wait":
                    (self.stub / "running-api-alt").write_text("c" * 40 + "\n", encoding="utf-8")
                elif name == "new pair serves":
                    (self.stub / "running-api-alt").write_text(NEW_TAG + "\n", encoding="utf-8")
                elif name == "crossed pair serves":
                    (self.stub / "running-api-alt").write_text(NEW_TAG + "\n", encoding="utf-8")
                    (self.stub / "running-api-ops").write_text(NEW_TAG + "\n", encoding="utf-8")
                    (self.stub / "running-api-ops-alt").unlink()

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("the live route is ambiguous", result.stderr)
                self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
                self.assertNotIn("run --rm migrate", self.docker_log())

    def test_repair_stops_nothing_when_an_instance_or_its_image_cannot_be_read(self):
        for name in ("later read fails", "other image id", "release id unreadable", "release id empty"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.interrupted_repair("api-ops-alt")
                if name == "later read fails":
                    (self.stub / "running-api-alt").write_text(NEW_TAG + "\n", encoding="utf-8")
                    (self.stub / "image-id-changes").write_text(
                        'case "${last:-$*}" in *' + NEW_TAG + ') echo 1 > "${STUB_DIR}/inspect-answers-stub-api-ops-alt" ;; esac\n',
                        encoding="utf-8", newline="\n")
                elif name == "other image id":
                    (self.stub / "image-id-stub-api-ops-alt").write_text("sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n", encoding="utf-8")
                else:
                    self.hook(f'[ "$*" = "image inspect --format {{{{.Id}}}} {REPO}:{NEW_TAG}" ]',
                              "exit 0" if name == "release id empty" else "exit 1")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("the live route is ambiguous", result.stderr)
                if name == "later read fails":
                    self.assertIn("could not be read, no waiting instance is stopped", result.stderr)
                elif name.startswith("release id"):
                    self.assertIn(f"the identity of {NEW_TAG} could not be read", result.stderr)
                self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
                self.assertNotIn("run --rm migrate", self.docker_log())

    def test_repair_never_stops_a_waiting_instance_that_works(self):
        for answer in ("imports:1;locks:0;charges:0", "imports:0;locks:1;charges:0", "imports:0;locks:0;charges:1", "failed"):
            with self.subTest(answer=answer):
                self.reset_run_state()
                self.interrupted_repair("api-ops-alt")
                (self.stub / "running-imports").write_text(answer + "\n", encoding="utf-8")

                result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("ACTION REQUIRED: api-ops-alt is left running", result.stderr)
                self.assertEqual((self.started(), self.stopped()), ([], []))
                self.assertNotIn("run --rm migrate", self.docker_log())
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))

    def test_routed_pair_is_checked_again_after_the_waits_before_migration(self):
        changes = {
            "gone": 'rm -f "${STUB_DIR}/running-api"',
            "other image": f'echo {NEW_TAG} > "${{STUB_DIR}}/running-api-ops"',
            "not ready": 'echo 8082 > "${STUB_DIR}/not-ready"',
            "cannot be read": 'touch "${STUB_DIR}/inspect-hangs"',
        }
        for name, change in changes.items():
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
                    (self.stub / f"terms-guard-stub-{service}").touch()
                (self.stub / f"runtime-schema-{NEW_TAG}").write_text("168\n", encoding="utf-8")
                (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
                (self.stub / "exports-changes").write_text(change + "\n", encoding="utf-8", newline="\n")

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                self.assertEqual(result.returncode, 1)
                self.assertIn(
                    "could not be read after the waits" if name == "cannot be read" else "changed or are not healthy after the waits",
                    result.stderr)
                self.assertNotIn("SPRING_FLYWAY_INIT_SQLS", self.docker_log())
                self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())
                self.assertFalse((self.deploy_dir / "pending-split-schema").exists())
                self.assertEqual((self.started(), self.stopped()), ([], []))

    def test_recorded_pair_of_two_images_is_never_returned_to(self):
        self.cut_after_switch()
        (self.deploy_dir / "earlier-good-pair").write_text("stub-api stub-api-ops\n", encoding="utf-8")
        (self.deploy_dir / "last-good-verified").unlink()
        (self.stub / "running-api-ops").write_text("c" * 40 + "\n", encoding="utf-8")
        self.set_healthy(OLD_TAG, NEW_TAG, "c" * 40)
        (self.stub / "probe-fail").write_text("8081", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("the live route is ambiguous", result.stderr)
        self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
        self.assertEqual(self.upstream_port(), "8081")

    def test_failed_stop_command_is_judged_by_the_container_and_the_hold(self):
        for state, lost, code, message in (
            ("ended", False, 0, ""),
            ("running", False, 3, "api was asked to stop and may still end without protection"),
            ("hangs", False, 3, "api was asked to stop and may still end without protection"),
            ("unreadable", False, 3, "could not be confirmed"),
            ("ended", True, 3, "api is stopped but was not protected until it ended"),
            ("running", True, 3, "api was asked to stop and may still end without protection"),
        ):
            with self.subTest(state=state, lost=lost):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "stop-fails").write_text(state, encoding="utf-8")
                if lost:
                    (self.stub / "hold-lost").write_text("1", encoding="utf-8")

                result = self.run_deploy(extra_env={"STOP_COMMAND_SECONDS": "2"} if state == "hangs" else None)

                self.assertEqual(result.returncode, code, result.stderr)
                self.assertIn(message, result.stderr)
                self.assertEqual(self.upstream_port(), "8081")

    def test_unfinished_stop_before_the_migration_keeps_its_exit_code(self):
        self.split_ready()
        (self.stub / "running-api-alt").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.stub / "stop-fails").write_text("running", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertIn("api-alt was asked to stop and may still end without protection", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertEqual(self.started(), [])
        self.assertEqual(self.upstream_port(), "8080")

    def test_new_pair_is_checked_again_after_the_last_payment_wait(self):
        changes = {
            "member not ready": 'echo 8081 > "${STUB_DIR}/not-ready"',
            "operator health down": 'echo 8083 > "${STUB_DIR}/health-down"',
            "operator gone": 'rm -f "${STUB_DIR}/running-api-ops-alt"',
            "other image": 'echo ' + "c" * 40 + ' > "${STUB_DIR}/running-api-alt"',
        }
        for name, change in changes.items():
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                self.set_healthy(NEW_TAG, OLD_TAG, "c" * 40)
                (self.stub / "running-api").unlink()
                (self.stub / "payment-changes").write_text(
                    f'if [ -f "${{STUB_DIR}}/running-api-alt" ]; then {change}; fi\n', encoding="utf-8", newline="\n")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("changed or are not healthy after the payment wait", result.stderr)
                self.assertEqual(self.reloads_around_starts(), [1, 0, 0])
                self.assertEqual(self.upstream_port(), "8080")
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    HANGING_IDENTITY = 'case "$*" in "inspect --format {{.Config.Image}} {{.Image}} "*) exec /bin/sleep 60 ;; esac\n'

    def hook(self, condition, action):
        (self.stub / "docker-hook").write_text(f"if {condition}; then\n{action}\nfi\n", encoding="utf-8", newline="\n")

    def assert_quick(self, started):
        self.assertLess(time.monotonic() - started, 50)

    def test_new_pair_that_cannot_be_read_is_left_running(self):
        for name in ("first read", "after the payment wait"):
            for member_runs in (True, False):
                with self.subTest(name=name, member_runs=member_runs):
                    self.reset_run_state()
                    self.split_ready()
                    if not member_runs:
                        (self.stub / "running-api").unlink()
                    if name == "first read":
                        begins = ('case "$*" in "inspect --format {{.Config.Image}} {{.Image}} "*) '
                                  '[ ! -f "${STUB_DIR}/running-api-alt" ] || touch "${STUB_DIR}/docker-stuck" ;; esac\n')
                    else:
                        begins = ""
                        (self.stub / "payment-changes").write_text(
                            'if [ -f "${STUB_DIR}/running-api-alt" ]; then touch "${STUB_DIR}/docker-stuck"; fi\n',
                            encoding="utf-8", newline="\n")
                    (self.stub / "docker-hook").write_text(
                        begins + 'if [ -f "${STUB_DIR}/docker-stuck" ]; then exec /bin/sleep 60; fi\n', encoding="utf-8", newline="\n")
                    started = time.monotonic()

                    result = self.run_deploy()

                    self.assert_quick(started)
                    self.assertEqual(result.returncode, 3, result.stderr)
                    self.assertIn("api-alt and api-ops-alt could not be read, refusing route change and leaving both running", result.stderr)
                    self.assertEqual(self.stopped(), [])
                    self.assertEqual(self.reloads_around_starts(), [1, 1, 1] if member_runs else [1, 0, 0])
                    self.assertEqual(self.upstream_port(), "8080")
                    self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                    self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_serving_pair_that_cannot_be_read_stops_the_release_before_any_switch(self):
        self.split_ready()
        self.hook('[ -f "${STUB_DIR}/running-api-ops-alt" ]', self.HANGING_IDENTITY)
        started = time.monotonic()

        result = self.run_deploy()

        self.assert_quick(started)
        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertIn("api-ops-alt is left running without traffic", result.stderr)
        self.assertEqual(self.started(), ["api-ops-alt"])
        self.assertEqual(self.reloads_around_starts(), [1, 0])
        self.assertEqual(self.stopped(), [])
        self.assertFalse((self.deploy_dir / "earlier-good-pair").exists())
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)
        (self.stub / "docker-hook").unlink()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.read("earlier-good-pair"), "stub-api stub-api-ops")
        self.assertEqual(self.stopped(), [["api-ops-alt"], ["api"], ["api-ops"]])
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_returned_pair_that_cannot_be_read_stops_nothing(self):
        self.split_ready()
        (self.stub / "fail-after-member-switch").write_text(":8081\n", encoding="utf-8")
        self.hook('[ "$(grep -c "^NGINX reload" "${STUB_DIR}/docker.log")" -ge 4 ]', self.HANGING_IDENTITY)
        started = time.monotonic()

        result = self.run_deploy()

        self.assert_quick(started)
        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertIn("nginx routes every path back to api and api-ops", result.stderr)
        self.assertIn("serve again but could not be read, no instance is stopped", result.stderr)
        self.assertEqual(self.stopped(), [])
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_waiting_instance_stays_when_a_read_fails_after_the_route_is_confirmed(self):
        for name in ("no complete pair", "complete pair"):
            with self.subTest(name=name):
                self.reset_run_state()
                if name == "complete pair":
                    self.split_ready()
                    (self.stub / "running-api-ops-alt").write_text(NEW_TAG + "\n", encoding="utf-8")
                else:
                    self.interrupted_repair("api-ops-alt")
                self.hook('grep -q "^NGINX reload" "${STUB_DIR}/docker.log"', self.HANGING_IDENTITY)
                started = time.monotonic()

                result = self.run_deploy()

                self.assert_quick(started)
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("the routed instances could not be read, no waiting instance is stopped", result.stderr)
                self.assertEqual((len(self.reloads()), self.started(), self.stopped()), (1, [], []))
                self.assertFalse((self.stub / "migrated").exists())

    def two_recorded_pairs(self):
        oldest = "c" * 40
        self.prepare_split_nginx(port="8081", ops_port="8082", running=OLD_TAG)
        self.set_healthy(oldest, OLD_TAG, NEW_TAG)
        self.mark_verified()
        self.enable_split()
        (self.stub / "running-api-ops-alt").write_text(OLD_TAG + "\n", encoding="utf-8")
        for service in ("api", "api-ops"):
            (self.stub / f"running-{service}").write_text(oldest + "\n", encoding="utf-8")
            (self.stub / f"image-id-stub-{service}").write_text("sha256:0000000000000000000000000000000000000000000000000000000000000000\n", encoding="utf-8")
        for image in ("0" * 64, "5" * 64, OLD_TAG, NEW_TAG):
            (self.stub / f"runtime-schema-{image}").write_text("132\n", encoding="utf-8")
        (self.deploy_dir / "earlier-good-pair").write_text("stub-api stub-api-ops\n", encoding="utf-8")
        (self.deploy_dir / "minimum-runtime-schema").write_text("132\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
        (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

    def test_recorded_pair_that_cannot_be_read_is_not_replaced_by_an_older_one(self):
        for name, chosen in (("both answer", "8081 and 8083"), ("last good is gone", "8080 and 8082"),
                             ("last good image is gone", "8080 and 8082"), ("identity of the release", None),
                             ("identity fails at once", None), ("identity and list fail", None), ("identity is empty", None),
                             ("instance", None)):
            with self.subTest(name=name):
                self.reset_run_state()
                self.two_recorded_pairs()
                message = f"returning to the recorded pair on ports {chosen}"
                if name == "last good is gone":
                    (self.stub / "running-api-ops-alt").unlink()
                elif name == "instance":
                    (self.stub / "image-id-changes").write_text('touch "${STUB_DIR}/fails-once"\n', encoding="utf-8", newline="\n")
                    self.hook(
                        '[ "$*" = "inspect --format {{.Config.Image}} {{.Image}} stub-api-alt" ] && [ -f "${STUB_DIR}/fails-once" ]',
                        'rm "${STUB_DIR}/fails-once"; exit 1')
                    message = "the recorded instances could not be read"
                elif name == "last good image is gone":
                    (self.stub / "image-id-changes").write_text("exit 1\n", encoding="utf-8", newline="\n")
                elif name.startswith("identity ") and name != "identity of the release":
                    message = f"the identity of {OLD_TAG} could not be read"
                    if name == "identity is empty":
                        (self.stub / "image-id-unreadable").touch()
                    else:
                        (self.stub / "image-id-changes").write_text("exit 1\n", encoding="utf-8", newline="\n")
                    if name == "identity fails at once":
                        (self.stub / "images").write_text("sha256:5555555555555555555555555555555555555555555555555555555555555555\n", encoding="utf-8")
                    elif name == "identity and list fail":
                        self.hook('[[ "$*" == "image ls -q "* ]]', "exit 1")
                elif name == "identity of the release":
                    (self.stub / "image-id-changes").write_text(
                        'rm "${STUB_DIR}/image-id-changes"; exec /bin/sleep 60\n', encoding="utf-8", newline="\n")
                    message = f"the identity of {OLD_TAG} could not be read"
                started = time.monotonic()

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                self.assert_quick(started)
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn(message, result.stderr)
                if chosen:
                    self.assertEqual(self.upstream_port(), chosen[:4])
                    self.assertIn(f"127.0.0.1:{chosen[-4:]} max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                else:
                    self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
                    self.assertEqual(self.upstream_port(), "8081")
                    self.assertFalse((self.stub / "migrated").exists())

    def test_new_instance_that_cannot_be_read_before_the_switch_is_left_running(self):
        digests = '[[ "$*" == "image inspect --format {{range .RepoDigests}}"* ]]'
        for service, phase, condition, action, reloads in (
            ("api-ops-alt", "operator-ready", '[[ "$*" == *" ps -q api-ops-alt" ]]', "exit 1", [1, 0]),
            ("api-alt", "member-ready", '[[ "$*" == *" ps -q api-alt" ]]', "exit 1", [1, 1, 1]),
            ("api-alt", "member-ready", '[[ "$*" == *" ps -q api-alt" ]]', "exec /bin/sleep 60", [1, 1, 1]),
            ("api-alt", "member-ready", '[[ "$*" == "inspect --format {{.Image}} stub-container-api-alt" ]]', "exit 1", [1, 1, 1]),
            ("api-alt", "member-ready", digests + ' && [ -f "${STUB_DIR}/running-api-alt" ]', "exit 1", [1, 1, 1]),
            ("api-alt", "member-ready", '[[ "$*" == "exec stub-container-api-alt "* ]]', "exit 1", [1, 1, 1]),
            ("api-ops-alt", "operator-live", '[[ "$*" == *" ps -q api-ops-alt" ]] && [ -f "${STUB_DIR}/running-api-alt" ]',
             "exit 1", [1, 1, 1]),
        ):
            with self.subTest(phase=phase, condition=condition, action=action):
                self.reset_run_state()
                self.split_ready()
                self.hook(condition, action)
                started = time.monotonic()

                result = self.run_deploy()

                self.assert_quick(started)
                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn(f"{service} could not be read for {phase}, no instance is stopped", result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.reloads_around_starts(), reloads)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_first_split_start_that_never_ends_stops_nothing(self):
        for service in ("api-ops", "api-alt"):
            with self.subTest(service=service):
                self.reset_run_state()
                self.prepare_managed_nginx(port="8080")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                self.enable_split()
                self.hook(f'[[ "$*" == *" up -d {service}" ]]', "exec /bin/sleep 60")
                started = time.monotonic()

                result = self.run_deploy(extra_env={"START_COMMAND_SECONDS": "5"})

                self.assert_quick(started)
                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn(f"the start of {service} was not confirmed in 5s", result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertFalse(self.route_conf().exists())
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("DB_APP_USERNAME=user", self.env_lines("app.env"))

    def test_route_that_cannot_be_read_after_the_switch_changes_nothing_more(self):
        for name, action in (
            ("operator port", ': > "${SAIRO_NGINX_DIR}/conf.d/sairo-api-route.conf"'),
            ("operator file", 'rm -f "${SAIRO_NGINX_DIR}/conf.d/sairo-api-route.conf"'),
            ("member port", ': > "${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf"'),
            ("running route", "exit 28"),
            ("marker", 'sed -i "/return 200/d" "${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf"'),
        ):
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "curl-hook").write_text(
                    'if [[ "${url}" == *:8099/route ]] && { [ -f "${STUB_DIR}/switched-reads" ] \\\n'
                    '  || grep -q "127.0.0.1:8081 max_fails=0;" "${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf"; }; then\n'
                    '  echo read >> "${STUB_DIR}/switched-reads"\n'
                    f'  if [ "$(wc -l < "${{STUB_DIR}}/switched-reads")" -ge 4 ]; then\n{action}\nfi\nfi\n',
                    encoding="utf-8", newline="\n")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("the route could not be read afterwards, it is not changed again", result.stderr)
                self.assertNotIn("nginx routes every path back", result.stderr)
                self.assertEqual(self.started(), ["api-ops-alt", "api-alt"])
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.reloads_around_starts(), [1, 1, 1])
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_split_sites_without_a_route_file_are_refused_before_migration(self):
        for split in (True, False):
            with self.subTest(split=split):
                self.reset_run_state()
                self.split_ready()
                if not split:
                    self.fail_reading("grep", self.nginx_dir, 2)
                self.route_conf().unlink()

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("is missing without a kept copy", result.stderr)
                self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
                self.assertNotIn("run --rm migrate", self.docker_log())

    def fail_reading(self, tool, path, status):
        wrapper = self.bin / tool
        wrapper.write_text(
            "#!/usr/bin/env bash\n"
            f'if [ "${{*: -1}}" = "{path.as_posix()}" ]; then exit {status}; fi\n'
            f'exec /bin/{tool} "$@"\n',
            encoding="utf-8", newline="\n")
        wrapper.chmod(0o755)
        self.addCleanup(wrapper.unlink, missing_ok=True)

    def test_first_split_without_a_memory_reading_keeps_the_legacy_member(self):
        for reading in ("MemTotal: 1 kB\n", "MemAvailable:", "MemAvailable: 12", "MemAvailable: 12 k"):
            with self.subTest(reading=reading):
                self.reset_run_state()
                self.assert_unread_memory_keeps_the_legacy_member(reading)

    def assert_unread_memory_keeps_the_legacy_member(self, reading):
        self.prepare_managed_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        self.enable_split()
        (self.stub / "meminfo").write_text(reading, encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("available memory could not be read, api is not replaced in place", result.stderr)
        self.assertNotIn(["api"], self.stopped())
        self.assertNotIn("api", self.started())
        self.assertFalse(self.route_conf().exists())
        self.assertEqual(self.upstream_port(), "8080")
        self.assertIn("DB_APP_USERNAME=user", self.env_lines("app.env"))

    def test_marker_that_cannot_be_read_never_confirms_the_member_switch(self):
        for name, condition, stopped, port in (
            ("new configuration", 'grep -q "127.0.0.1:8081 max_fails=0;" "${upstream}"', [["api-alt"], ["api-ops-alt"]], "8082"),
            ("restored configuration too", '[ -f "${STUB_DIR}/running-api-alt" ]', [], "8083"),
        ):
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "reload-hook").write_text(
                    'upstream="${SAIRO_NGINX_DIR}/conf.d/sairo-api-upstream.conf"\n'
                    f'if {condition}; then sed -i "/return 200/d" "${{upstream}}"; fi\n',
                    encoding="utf-8", newline="\n")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("the route marker could not be read from the nginx configuration", result.stderr)
                self.assertEqual(self.started(), ["api-ops-alt", "api-alt"])
                self.assertEqual(self.stopped(), stopped)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn(f"127.0.0.1:{port} max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_missing_nginx_sites_are_refused_before_migration_on_a_server_with_releases(self):
        for folder in ("missing", "empty"):
            for record in ("last-good-tag", "last-good-verified", "minimum-runtime-schema", "container"):
                with self.subTest(folder=folder, record=record):
                    self.reset_run_state()
                    self.split_ready()
                    shutil.rmtree(self.nginx_dir)
                    if folder == "empty":
                        (self.nginx_dir / "conf.d").mkdir(parents=True)
                    for name in ("last-good-tag", "last-good-verified"):
                        (self.deploy_dir / name).unlink()
                    if record == "container":
                        self.hook('[ "$*" = "ps -q" ]', "echo stub-api; exit 0")
                    else:
                        (self.deploy_dir / record).write_text("132\n", encoding="utf-8")

                    result = self.run_deploy()
                    self.nginx_dir.mkdir(exist_ok=True)

                    self.assertEqual(result.returncode, 1, result.stderr)
                    self.assertIn("could not be found on a server that already runs releases", result.stderr)
                    self.assertNotIn("run --rm migrate", self.docker_log())
                    self.assertEqual((self.started(), self.stopped()), ([], []))

    def test_first_migration_of_a_new_server_needs_no_nginx(self):
        self.enable_split()
        (self.deploy_dir / "api-deploy-disabled").touch()
        shutil.rmtree(self.nginx_dir)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("run --rm migrate", self.docker_log())

    def test_damaged_state_files_are_refused_before_anything_changes(self):
        for name in ("last-good-tag", "last-good-verified", "minimum-runtime-schema"):
            for content in ("", "\n", "13", "132\n13"):
                with self.subTest(name=name, content=content):
                    self.reset_run_state()
                    self.split_ready()
                    (self.deploy_dir / name).write_text(content, encoding="utf-8")

                    result = self.run_deploy()

                    self.assertEqual(result.returncode, 1, result.stderr)
                    self.assertIn(f"{name} could not be read, current containers untouched", result.stderr)
                    self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
                    self.assertNotIn("run --rm migrate", self.docker_log())

    def test_empty_identity_of_a_running_instance_is_not_a_different_image(self):
        for answer in ("", "echo sairo-be:cut", "echo sairo-be:cut sha256:a"):
            with self.subTest(answer=answer):
                self.reset_run_state()
                self.split_ready()
                self.hook('[ "$*" = "inspect --format {{.Config.Image}} {{.Image}} stub-api-alt" ]', f"{answer or ':'}\nexit 0")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("could not be read, refusing route change and leaving both running", result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.upstream_port(), "8080")

    def test_empty_list_of_instances_never_reaches_the_migration(self):
        for disabled, message in (
            (False, "the existing API slots could not be listed"),
            (True, "port 8080 still answers while"),
        ):
            with self.subTest(disabled=disabled):
                self.reset_run_state()
                self.split_ready()
                (self.stub / f"runtime-schema-{NEW_TAG}").write_text("149\n", encoding="utf-8")
                (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
                self.hook('[[ "$*" == *" ps --all --status "* ]]', "exit 0")
                if disabled:
                    self.hook('[[ "$*" == *" ps --"*" -q "* ]]', "exit 0")
                    (self.deploy_dir / "api-deploy-disabled").touch()

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn(message, result.stderr)
                self.assertFalse((self.stub / "migrated").exists())
                self.assertEqual((self.started(), self.stopped()), ([], []))

    def test_cut_host_name_stops_no_instance(self):
        for answer in ("echo host-stub", ":"):
            with self.subTest(answer=answer):
                self.reset_run_state()
                self.split_ready()
                self.hook('[[ "$*" == "inspect --format {{.Config.Hostname}}"* ]]', f"{answer}\nexit 0")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("the host name of api could not be read", result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.upstream_port(), "8081")

    def test_cut_identity_of_the_new_instance_stops_nothing(self):
        for query, answer in (
            ("{{.Config.Image}}|", "echo example.invalid/oth"), ("{{.Image}}", "echo sha256:5"), ("{{.Image}}", ":"),
        ):
            with self.subTest(query=query, answer=answer):
                self.reset_run_state()
                self.split_ready()
                self.hook(f'[[ "$*" == "inspect --format {query} "* ]]', f"{answer}\nexit 0")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("api-ops-alt could not be read for operator-ready, no instance is stopped", result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.upstream_port(), "8080")

    def test_memory_that_cannot_be_read_never_stops_the_live_member(self):
        for state in ("split off", "never split"):
            with self.subTest(state=state):
                self.reset_run_state()
                if state == "split off":
                    self.prepare_split_nginx(port="8080")
                else:
                    self.prepare_managed_nginx(port="8080")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                (self.stub / "meminfo").write_text("MemAvailable: 4194304", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("available memory could not be read, api is not replaced in place", result.stderr)
                self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))

    def test_two_step_release_and_the_way_back_run_from_start_to_end(self):
        first, step, last = OLD_TAG, "e" * 40, NEW_TAG
        self.prepare_split_nginx(port="8081", ops_port="8083", running=first)
        self.set_healthy(first, step, last)
        self.mark_verified(first)
        self.enable_split()
        for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
            (self.stub / f"terms-guard-stub-{service}").touch()
        (self.deploy_dir / "minimum-runtime-schema").write_text("132\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
        for tag, through in ((first, "132"), (step, "169"), (last, "169")):
            (self.stub / f"runtime-schema-{tag}").write_text(through + "\n", encoding="utf-8")
        for tag, ports, started, stopped in (
            (step, ("8080", "8082"), ["api-ops", "api"], [["api-alt"], ["api-ops-alt"]]),
            (last, ("8081", "8083"), ["api-ops-alt", "api-alt"], [["api"], ["api-ops"]]),
            (step, ("8080", "8082"), ["api-ops", "api"], [["api-alt"], ["api-ops-alt"]]),
        ):
            with self.subTest(tag=tag, ports=ports):
                (self.stub / "docker.log").unlink(missing_ok=True)
                result = self.run_deploy(tag=tag, extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})
                (self.stub / "flyway-version").write_text("169\n", encoding="utf-8")

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertNotIn("ACTION REQUIRED", result.stderr)
                self.assertEqual((self.started(), self.stopped()), (started, stopped))
                self.assertEqual(self.upstream_port(), ports[0])
                self.assertIn(f"127.0.0.1:{ports[1]} max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual((self.read("last-good-tag"), self.read("last-good-verified")), (tag, tag))
                self.assertEqual(self.read("minimum-runtime-schema"), "169")

    def test_live_port_that_cannot_be_read_replaces_no_instance(self):
        for split in (True, False):
            with self.subTest(split=split):
                self.reset_run_state()
                self.prepare_managed_nginx(port="8081")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                if split:
                    self.enable_split()
                self.upstream_conf().write_text("upstream sairo_api {\n}\n", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("port could not be read from nginx, current containers untouched", result.stderr)
                self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))

    def test_verified_tag_that_cannot_be_read_is_refused_before_migration(self):
        self.split_ready()
        self.fail_reading("cat", self.deploy_dir / "last-good-verified", 1)

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("last-good-verified could not be read, current containers untouched", result.stderr)
        self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
        self.assertNotIn("run --rm migrate", self.docker_log())

    def test_start_that_never_ends_returns_the_route_and_stops_nothing(self):
        for service, reloads in (("api-ops-alt", 1), ("api-alt", 3)):
            with self.subTest(service=service):
                self.reset_run_state()
                self.split_ready()
                self.hook(f'[[ "$*" == *" up -d {service}" ]]', "exec /bin/sleep 60")
                started = time.monotonic()

                result = self.run_deploy(extra_env={"START_COMMAND_SECONDS": "5"})

                self.assert_quick(started)
                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn(f"the start of {service} was not confirmed in 5s and may still finish", result.stderr)
                self.assertEqual((len(self.reloads()), self.stopped()), (reloads, []))
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_pair_that_answers_again_is_handled_as_complete(self):
        for name in ("before the migration", "after the operator start"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                env = {"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"}
                if name == "before the migration":
                    (self.stub / "probe-fail-once").write_text("8080", encoding="utf-8")
                    for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
                        (self.stub / f"terms-guard-stub-{service}").touch()
                    (self.stub / f"runtime-schema-{NEW_TAG}").write_text("168\n", encoding="utf-8")
                    (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
                    (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

                    result = self.run_deploy(extra_env=env)

                    self.assertFalse((self.stub / "probe-fail-once").exists())
                    self.assertEqual(result.returncode, 1, result.stderr)
                    self.assertIn("the routed pair is complete again", result.stdout)
                    self.assertIn("migration failed for", result.stderr)
                    self.assertTrue((self.stub / "migrated").exists())
                    continue
                (self.stub / "not-ready").write_text("8080", encoding="utf-8")
                self.hook('[[ "$*" == *" up -d api-ops-alt" ]]', 'rm -f "${STUB_DIR}/not-ready"')

                result = self.run_deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertNotIn("both are switched together", result.stdout)
                self.assertEqual(self.reloads_around_starts(), [1, 1, 1])
                self.assertEqual(self.read("earlier-good-pair"), "stub-api stub-api-ops")
                self.assertEqual(self.stopped(), [["api"], ["api-ops"]])
                self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_waiting_instance_with_a_broken_health_answer_is_not_a_complete_pair(self):
        self.interrupted_repair("api-ops-alt")
        (self.stub / "running-api-alt").write_text(NEW_TAG + "\n", encoding="utf-8")
        (self.stub / "invalid-url").write_text(":8081/actuator/health", encoding="utf-8")
        (self.stub / "health-reply").write_text("not json\n200", encoding="utf-8")
        self.hook('[[ "$*" == *" up -d api-ops-alt" ]]', 'rm -f "${STUB_DIR}/invalid-url"')

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("no complete pair runs and only", result.stderr)
        self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"], ["api-ops"]])
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_only_steps_before_any_new_instance_call_docker_without_a_limit(self):
        script = re.sub(r"\\\n\s*", " ", DEPLOY_SCRIPT.read_text(encoding="utf-8"))
        unlimited = []
        for line in script.splitlines():
            if line.lstrip().startswith("#"):
                continue
            for call in re.finditer(r"(?<![\w./-])docker (?:ps|rmi?|image|info|login|create|cp|inspect|run|stop|start|compose|pull|exec|logs)\b", line):
                before = re.split(r"\$\(|<\(|;|&&|\|\|?|\bthen\b", line[:call.start()])[-1]
                if "timeout " not in before:
                    unlimited.append(" ".join(line[call.start():].split()[:3]))
        self.assertEqual(sorted(unlimited), sorted([
            "docker info --format", "docker login --username",
            'docker rm "${container}"', "docker create --network",
            'docker rm "${image_container}"', "docker create --network", 'docker cp "${image_container}:/app/runtime-grants/."',
            "docker ps -q", "docker stop -t",
        ]))

    def test_unreadable_operator_route_stops_no_instance(self):
        self.split_ready()
        (self.stub / "running-api-ops-alt").write_text(NEW_TAG + "\n", encoding="utf-8")
        self.hook(
            '[[ "$*" == *" paused -q api-ops-alt" ]] && grep -q "^NGINX reload" "${STUB_DIR}/docker.log"',
            ': > "${SAIRO_NGINX_DIR}/conf.d/sairo-api-route.conf"')

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("the live operator port could not be read from nginx", result.stderr)
        self.assertIn("api-ops-alt is left running", result.stderr)
        self.assertEqual((self.started(), self.stopped()), ([], []))

    def test_name_lookup_that_never_answers_stops_no_instance(self):
        self.split_ready()
        (self.stub / "running-api-alt").write_text(NEW_TAG + "\n", encoding="utf-8")
        self.hook('[[ "$*" == *"{{.Config.Hostname}}"* ]]', "exec /bin/sleep 60")
        started = time.monotonic()

        result = self.run_deploy()

        self.assert_quick(started)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("api-alt is left running", result.stderr)
        self.assertEqual((self.started(), self.stopped()), ([], []))

    def test_terms_label_lookup_that_never_answers_changes_nothing(self):
        self.first_step_cut_with_the_oldest_pair_running()
        for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
            (self.stub / f"running-{service}").write_text(OLD_TAG + "\n", encoding="utf-8")
            (self.stub / f"image-id-stub-{service}").unlink(missing_ok=True)
        (self.stub / "flyway-version").write_text("167\n", encoding="utf-8")
        self.hook('[[ "$*" == "inspect "*tos-1-2-notice-guard* ]]', "exec /bin/sleep 60")
        started = time.monotonic()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assert_quick(started)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("tos-1-2-notice-guard", self.docker_log())
        self.assertEqual(self.started(), [])
        self.assertFalse((self.stub / "migrated").exists())

    def test_pair_with_a_failing_overall_health_is_neither_recorded_nor_chosen(self):
        self.split_ready()
        (self.stub / "health-down").write_text("8080", encoding="utf-8")
        result = self.run_deploy()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("both are switched together", result.stdout)
        self.assertFalse((self.deploy_dir / "earlier-good-pair").exists())
        self.assertEqual(self.upstream_port(), "8081")

        self.reset_run_state()
        self.cut_after_switch()
        (self.stub / "probe-fail").write_text("8081", encoding="utf-8")
        (self.stub / "health-down").write_text("8080", encoding="utf-8")
        result = self.run_deploy()
        self.assertEqual(result.returncode, 1)
        self.assertIn("the live route is ambiguous", result.stderr)
        self.assertEqual((self.reloads(), self.stopped()), ([], []))

    def test_return_to_an_incomplete_pair_is_reported(self):
        for name in ("mixed", "health down"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                self.set_healthy(NEW_TAG, OLD_TAG, "c" * 40)
                if name == "mixed":
                    (self.stub / "running-api-ops").write_text("c" * 40 + "\n", encoding="utf-8")
                else:
                    (self.stub / "health-down").write_text("8080", encoding="utf-8")
                (self.stub / "fail-after-member-switch").write_text(":8081\n", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 3, result.stderr)
                self.assertIn("nginx routes every path back to api and api-ops", result.stderr)
                self.assertIn("serve again but are not one healthy pair of the same image", result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"]])
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_operator_route_returns_without_the_clock_service_only_inside_the_window(self):
        opened = kst_epoch(2026, 12, 30, 5, 10, 0)
        for clock, before, later, back in (("down", 1000, 1000, True), ("down", 1000, 7300, True), ("down", 1000, 7380, False),
                                           ("down", 1000, 900, False), ("down", None, 1000, False), ("skewed", 1000, 1000, False),
                                           ("skewed\ndown", 1000, 1000, False), ("garbled\ndown", 1000, 1000, False),
                                           ("undated\ndown", 1000, 1000, False), ("skewed-cut", 1000, 1000, False),
                                           ("dated-cut\ndown", 1000, 1000, False)):
            with self.subTest(clock=clock, before=before, later=later):
                self.reset_run_state()
                self.split_ready()
                proc = self.tmp / "proc"
                proc.mkdir(exist_ok=True)
                (proc / "uptime").unlink(missing_ok=True)
                if before is not None:
                    (proc / "uptime").write_text(f"{before}.25 1.00\n", encoding="utf-8")
                    (self.stub / "uptime-when-down").write_text(f"{later}.25 1.00\n", encoding="utf-8")
                (self.stub / "clock-schedule").write_text(f"{opened}\n" * 8 + f"{clock}\n", encoding="utf-8", newline="\n")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn("refusing member switch: the production change window clock is unavailable", result.stderr)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertEqual(self.stopped(), [])
                self.assertEqual("nginx routes the operator paths back to api-ops" in result.stderr, back)
                self.assertIn(f"127.0.0.1:{8082 if back else 8083} max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual("both operator instances are left running" in result.stderr, not back)

    def test_nginx_is_not_changed_without_time_to_change_it_back(self):
        end = kst_epoch(2026, 12, 30, 7, 0, 0)
        for left, skew in ((209, 0), (265, 60)):
            with self.subTest(left=left, skew=skew):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "clock-skew").write_text(str(skew), encoding="utf-8")
                (self.stub / "payment-changes").write_text(
                    f'if [ -f "${{STUB_DIR}}/running-api-ops-alt" ]; then echo {end - left} > "${{STUB_DIR}}/clock-epoch"; fi\n',
                    encoding="utf-8", newline="\n")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("less than 210s left in the production change window", result.stderr)
                self.assertEqual(self.reloads_around_starts(), [1, 0])
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))

    def test_slow_nginx_check_never_reloads_after_the_window(self):
        self.split_ready()
        (self.stub / "slow-nginx").write_text(f"{kst_epoch(2026, 12, 30, 7, 0, 1)}\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("nginx was not reloaded and its files are the previous ones again", result.stderr)
        self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))
        self.assertEqual(self.upstream_port(), "8080")

    def test_half_switched_route_returns_to_the_complete_recorded_pair(self):
        self.cut_after_switch("8080", "8083")
        (self.stub / "running-api").write_text(OLD_TAG + "\n", encoding="utf-8")
        (self.stub / "migrate-exit").write_text("1", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("returning to the recorded pair on ports 8080 and 8082", result.stderr)
        self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
        self.assertEqual(self.stopped(), [["api-ops-alt"]])

    def test_unreadable_schema_version_stops_before_anything_changes(self):
        self.split_ready()
        (self.stub / "runtime-schema-unreadable").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn(f"the runtime schema version of {NEW_TAG} could not be read", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertEqual((self.reloads(), self.started(), self.stopped()), ([], [], []))

    def test_interrupted_switch_continues_to_the_end_after_the_return(self):
        self.cut_after_switch()
        self.set_healthy(OLD_TAG, NEW_TAG)
        (self.stub / "probe-fail-once").write_text("8081", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("returning to the recorded", result.stderr)
        self.assertEqual(self.stopped(), [["api-alt"], ["api-ops-alt"], ["api"], ["api-ops"]])
        self.assertEqual(self.upstream_port(), "8081")
        self.assertEqual(self.read("last-good-tag"), NEW_TAG)

    def test_dead_new_instance_is_left_alone_when_the_previous_pair_is_uncertain(self):
        for name in ("image", "record", "no record", "health", "one missing"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.cut_after_switch()
                (self.stub / "probe-fail").write_text("8081", encoding="utf-8")
                if name == "image":
                    (self.stub / "running-api").write_text("c" * 40 + "\n", encoding="utf-8")
                elif name == "record":
                    (self.deploy_dir / "last-good-tag").write_text(NEW_TAG + "\n", encoding="utf-8")
                elif name == "no record":
                    (self.deploy_dir / "last-good-verified").unlink()
                elif name == "health":
                    self.set_healthy(NEW_TAG)
                else:
                    (self.stub / "running-api-ops").unlink()

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("the live route is ambiguous", result.stderr)
                self.assertEqual(self.upstream_port(), "8081")
                self.assertEqual(self.reloads(), [])
                self.assertEqual(self.started(), [])
                self.assertEqual(self.stopped(), [])

    def test_exports_in_progress_stop_the_schema_change_before_anything_is_written(self):
        for answers, allowed in (("exports:1:3\nexports:0:0\n", True), ("exports:2:9\n", False), ("failed\n", False)):
            with self.subTest(answers=answers):
                self.reset_run_state()
                self.split_ready()
                for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
                    (self.stub / f"terms-guard-stub-{service}").touch()
                (self.stub / f"runtime-schema-{NEW_TAG}").write_text("168\n", encoding="utf-8")
                (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
                (self.stub / "exports").write_text(answers, encoding="utf-8")

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                if allowed:
                    self.assertEqual(result.returncode, 0, result.stderr)
                    log = self.docker_log()
                    self.assertLess(log.index("SPLIT plan 168"), log.index("GATE exports"))
                    self.assertLess(log.rindex("GATE exports"), log.index("SPRING_FLYWAY_INIT_SQLS="))
                    continue
                self.assertEqual(result.returncode, 1)
                self.assertNotIn("SPRING_FLYWAY_INIT_SQLS", self.docker_log())
                self.assertFalse((self.deploy_dir / "minimum-runtime-schema").exists())
                self.assertFalse((self.deploy_dir / "pending-split-schema").exists())
                self.assertEqual(self.started(), [])
                self.assertEqual(self.stopped(), [])

    def test_image_without_every_grant_script_is_refused_before_migration(self):
        self.split_ready()
        (self.stub / f"runtime-schema-{NEW_TAG}").write_text("168\n", encoding="utf-8")
        (self.stub / "flyway-version").write_text("132\n", encoding="utf-8")
        (self.stub / "split-plan-fails").touch()

        result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

        self.assertEqual(result.returncode, 1)
        self.assertIn("do not cover its migrations", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertNotIn("SPRING_FLYWAY_INIT_SQLS", self.docker_log())
        self.assertEqual(self.started(), [])
        self.assertEqual(self.stopped(), [])

    def test_disabled_api_marker_never_stops_every_live_instance(self):
        self.split_ready()
        (self.deploy_dir / "api-deploy-disabled").write_text("", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("would stop every one of them", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertEqual(self.stopped(), [])

    def test_completion_line_is_the_last_output_after_old_images_are_removed(self):
        self.split_ready()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            result.stdout.strip().splitlines()[-1],
            f"[deploy] split complete {NEW_TAG} sha256:" + "d" * 64)

    def test_expired_release_refuses_every_image(self):
        for now, allowed in (
            (kst_epoch(2027, 1, 4, 1, 0, 0), True), (kst_epoch(2027, 1, 11, 1, 0, 0), True),
            (kst_epoch(2027, 1, 11, 7, 0, 0), False), (kst_epoch(2027, 1, 12, 1, 0, 0), False),
        ):
            for recorded, verified in ((NEW_TAG, NEW_TAG), (OLD_TAG, OLD_TAG), (NEW_TAG, OLD_TAG)):
                with self.subTest(now=now, recorded=recorded, verified=verified):
                    self.reset_run_state()
                    self.split_ready()
                    (self.deploy_dir / "last-good-tag").write_text(recorded + "\n", encoding="utf-8")
                    (self.deploy_dir / "last-good-verified").write_text(verified + "\n", encoding="utf-8")
                    (self.stub / "clock-schedule").write_text(f"{now}\n", encoding="utf-8")

                    result = self.run_deploy()

                    self.assertEqual(result.returncode == 0, allowed, result.stderr)
                    if not allowed:
                        self.assertIn("release authorization expired", result.stderr)
                        self.assertEqual(self.docker_log(), "")

    def test_split_start_boundary_is_ninety_minutes_for_every_image(self):
        for recorded, minute, second, allowed in (
            (OLD_TAG, 30, 0, True), (OLD_TAG, 30, 1, False), (NEW_TAG, 30, 0, True), (NEW_TAG, 30, 1, False),
        ):
            with self.subTest(recorded=recorded, minute=minute, second=second):
                self.reset_run_state()
                self.split_ready()
                for name in ("last-good-tag", "last-good-verified"):
                    (self.deploy_dir / name).write_text(recorded + "\n", encoding="utf-8")
                (self.stub / "clock-schedule").write_text(
                    f"{kst_epoch(2026, 12, 30, 5, minute, second)}\n", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode == 0, allowed, result.stderr)
                if not allowed:
                    self.assertIn("refusing live route check", result.stderr)
                    self.assertNotIn("run --rm migrate", self.docker_log())

    def test_interrupted_expansion_continues_until_the_start_limit(self):
        for second, allowed in ((0, True), (1, False)):
            with self.subTest(second=second):
                self.reset_run_state()
                self.split_ready()
                for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
                    (self.stub / f"terms-guard-stub-{service}").touch()
                (self.stub / f"runtime-schema-{NEW_TAG}").write_text("149\n", encoding="utf-8")
                (self.stub / "flyway-version").write_text("149\n", encoding="utf-8")
                for flag in ("migrated", "db-check-fail-after-migrate", "reviewed-grant-bundle", "v115-pending"):
                    (self.stub / flag).touch()
                (self.deploy_dir / "minimum-runtime-schema").write_text("149\n", encoding="utf-8")
                (self.deploy_dir / "pending-split-schema").write_text(f"132 149 {NEW_TAG}\n", encoding="utf-8")
                (self.stub / "clock-schedule").write_text(
                    f"{kst_epoch(2027, 1, 11, 5, 30, second)}\n", encoding="utf-8")

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                self.assertEqual(result.returncode == 0, allowed, result.stderr)
                self.assertEqual(self.read("last-good-tag"), NEW_TAG if allowed else OLD_TAG)
                self.assertEqual(self.stopped(), [["api"], ["api-ops"]] if allowed else [])

    def test_later_expansions_resume_only_from_their_own_record(self):
        for target, start, allowed in (
            (154, 132, True), (168, 132, True), (168, 149, True), (168, 131, False), (155, 132, False), (164, 132, False),
        ):
            with self.subTest(target=target, start=start):
                self.reset_run_state()
                self.split_ready()
                for service in ("api", "api-alt", "api-ops", "api-ops-alt"):
                    (self.stub / f"terms-guard-stub-{service}").touch()
                (self.stub / f"runtime-schema-{NEW_TAG}").write_text(f"{target}\n", encoding="utf-8")
                (self.stub / "flyway-version").write_text("150\n", encoding="utf-8")
                for flag in ("migrated", "db-check-fail-after-migrate", "reviewed-grant-bundle", "v115-pending"):
                    (self.stub / flag).touch()
                (self.deploy_dir / "minimum-runtime-schema").write_text(f"{target}\n", encoding="utf-8")
                (self.deploy_dir / "pending-split-schema").write_text(f"{start} {target} {NEW_TAG}\n", encoding="utf-8")

                result = self.run_deploy(extra_env={"SAIRO_SSM_RUNTIME_SCHEMA_GUARD": "1"})

                self.assertEqual(result.returncode == 0, allowed, result.stderr)
                self.assertEqual((self.stub / "reviewed-grants-applied").exists(), allowed)
                if not allowed:
                    self.assertIn("no resumable V115 transition", result.stderr)
                    self.assertEqual(self.started(), [])

    def test_new_operator_waits_until_the_previous_billing_cycle_ends(self):
        self.split_ready()
        (self.stub / "billing-cycle").write_text(
            "billing-cycle:running:1500\nbilling-cycle:running:40\nbilling-cycle:idle\n", encoding="utf-8"
        )

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        log = self.docker_log().splitlines()
        self.assertEqual(log.count("BILLING CYCLE checked"), 3)
        last_check = max(i for i, line in enumerate(log) if line == "BILLING CYCLE checked")
        self.assertLess(last_check, min(i for i, line in enumerate(log) if " up " in line and "api-ops-alt" in line))

    def test_waiting_ends_by_elapsed_time_when_each_check_is_slow(self):
        limits = {"BILLING_CYCLE_WAIT_SECONDS": "20", "WORK_DRAIN_SECONDS": "20", "STUB_ANSWER_SECONDS": "9"}
        with self.subTest(wait="billing cycle"):
            self.split_ready()
            (self.stub / "billing-cycle").write_text("billing-cycle:running:300\n", encoding="utf-8")

            result = self.run_deploy(extra_env=limits)

            self.assertEqual(result.returncode, 1)
            self.assertEqual(self.docker_log().splitlines().count("BILLING CYCLE checked"), 3)
            self.assertEqual(self.started(), [])
        with self.subTest(wait="running work"):
            self.reset_run_state()
            self.split_ready()
            self.set_healthy(OLD_TAG)
            (self.stub / "healthy-ops-tags").write_text(f"{NEW_TAG}\n{OLD_TAG}\n", encoding="utf-8")
            (self.stub / "running-imports").write_text("imports:1;locks:0;charges:0\n", encoding="utf-8")
            (self.stub / "work-checks").unlink(missing_ok=True)

            result = self.run_deploy(extra_env=limits)

            self.assertEqual(result.returncode, 1)
            self.assertIn("ACTION REQUIRED: api-ops-alt is left running", result.stderr)
            self.assertIn("ACTION REQUIRED: api-alt is left running", result.stderr)
            checks = (self.stub / "work-checks").read_text(encoding="utf-8").splitlines()
            self.assertEqual(checks.count("checked ops"), 3)
            self.assertEqual(checks.count("checked app"), 3)
            self.assertEqual(self.stopped(), [])

    def test_new_operator_never_starts_beside_an_unfinished_billing_cycle(self):
        for answer in ("billing-cycle:running:300", "billing-cycle:overrun", "failed"):
            with self.subTest(answer=answer):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "billing-cycle").write_text(answer + "\n", encoding="utf-8")

                result = self.run_deploy(extra_env={"BILLING_CYCLE_WAIT_SECONDS": "10"})

                self.assertEqual(result.returncode, 1)
                self.assertIn("previous billing cycle", result.stderr)
                self.assertEqual(self.started(), [])
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.upstream_port(), "8080")

    def test_stopping_outlasts_the_payment_wait_inside_the_window(self):
        root = DEPLOY_SCRIPT.parents[1]
        script = DEPLOY_SCRIPT.read_text(encoding="utf-8")
        compose = (root / "deploy" / "docker-compose.prod.yml").read_text(encoding="utf-8")
        settings = (root / "src/main/resources/application-prod.yml").read_text(encoding="utf-8")
        lock = (root / "src/main/java/com/sairo/be/global/support/PaymentSendLock.java").read_text(encoding="utf-8")

        def seconds(pattern, text):
            return int(re.search(pattern, text).group(1))

        payment = seconds(r"FINISH_WAIT = Duration\.ofSeconds\((\d+)\)", lock)
        phase = seconds(r"timeout-per-shutdown-phase: (\d+)s", settings)
        grace = seconds(r"stop_grace_period: (\d+)s", compose)
        idle = seconds(r"idle_in_transaction_session_timeout = '(\d+)s'", script)
        statement = seconds(r"SET LOCAL statement_timeout = '(\d+)s'; LOCK TABLE", script)
        self.assertLess(statement, 45)
        hold = seconds(r"DB_QUERY_LIMIT_SECONDS=(\d+) db_split_query", script)
        stopping = seconds(r'require_change_window (\d+) "stopping', script)
        answers = 45 + 15 + 3 + 15
        self.assertLess(payment, phase)
        self.assertLess(phase, grace)
        self.assertLess(grace, idle)
        self.assertLess(answers + grace, hold)
        confirm = seconds(r"STOP_CONFIRM_SECONDS=(\d+)", script)
        last_state = 3 + 12
        route = 33
        self.assertLess(seconds(r"STOP_COMMAND_SECONDS:-(\d+)", script) + 5, confirm)
        self.assertLess(confirm + last_state, idle)
        self.assertLess(answers + route + 15 + confirm + last_state + 15, hold)
        self.assertLessEqual(answers + grace, stopping)
        drain = 5 + 120 + seconds(r"REQUEST_SETTLE_SECONDS=(\d+)", script)
        work = seconds(r"WORK_DRAIN_SECONDS:-(\d+)", script)
        cycle = seconds(r"BILLING_CYCLE_WAIT_SECONDS:-(\d+)", script)
        migration = seconds(r"MIGRATION_LIMIT_SECONDS=(\d+)", script)
        last_check = 5 + seconds(r"WAIT_QUERY_LIMIT_SECONDS=(\d+)", script) + 5
        total = migration + 3 * 180 + cycle + last_check + 2 * (drain + work + last_check + answers + grace)
        self.assertLessEqual(total, 3600)
        identity = 5 * 6 * (15 + 5)
        probes = 2 * 10
        query = seconds(r"WAIT_QUERY_LIMIT_SECONDS=(\d+)", script) + 5
        payments = 3 * (seconds(r"PAYMENT_SWITCH_WAIT_SECONDS=(\d+)", script) + query)
        connections = 4 * (seconds(r"CONNECTION_WAIT_SECONDS=(\d+)", script) + query) + query
        exports = seconds(r"EXPORT_WAIT_SECONDS=(\d+)", script) + query
        workers = 2 * (seconds(r"OLD_WORKER_MAX_SECONDS=(\d+)", script) - 120)
        routes = 3 * 45 + 2 * 30
        self.assertLessEqual(
            total + identity + probes + payments + connections + exports + workers + routes,
            seconds(r"SPLIT_WINDOW_SECONDS=(\d+)", script))
        retiring = 2 * (drain + work + last_check + answers + grace) + workers
        self.assertLessEqual(
            retiring + 2 * 6 * 20 + probes + routes + payments // 3, seconds(r'require_change_window (\d+) "member switch"', script))

    def test_reverted_operator_with_running_work_is_left_running(self):
        self.split_ready()
        self.set_healthy(OLD_TAG)
        (self.stub / "healthy-ops-tags").write_text(f"{NEW_TAG}\n{OLD_TAG}\n", encoding="utf-8")
        (self.stub / "running-imports").write_text("imports:1;locks:0;charges:0\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.stopped(), [])
        self.assertIn("ACTION REQUIRED: api-alt is left running", result.stderr)
        self.assertIn("ACTION REQUIRED: api-ops-alt is left running", result.stderr)
        self.assertEqual(self.read("last-good-tag"), OLD_TAG)
        self.assertEqual(self.upstream_port(), "8080")
        self.assertIn("server 127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))

    def test_idle_member_can_stop_when_only_the_reverted_operator_is_busy(self):
        self.split_ready()
        self.set_healthy(OLD_TAG)
        (self.stub / "healthy-ops-tags").write_text(f"{NEW_TAG}\n{OLD_TAG}\n", encoding="utf-8")
        (self.stub / "running-imports").write_text(
            "imports:0;locks:0;charges:0\nimports:0;locks:1;charges:0\n", encoding="utf-8")
        result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})
        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.stopped(), [["api-alt"]])
        self.assertIn("ACTION REQUIRED: api-ops-alt is left running", result.stderr)
        self.assertIn("server 127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))

    def test_leftover_idle_instance_is_retired_first_or_the_deploy_is_refused(self):
        for busy in (False, True):
            for leftover in ("api-alt", "api-ops-alt"):
                with self.subTest(leftover=leftover, busy=busy):
                    self.reset_run_state()
                    self.split_ready()
                    (self.stub / f"running-{leftover}").write_text(OLD_TAG + "\n", encoding="utf-8")
                    if busy:
                        (self.stub / "running-imports").write_text("imports:1;locks:0;charges:0\n", encoding="utf-8")

                    result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})

                    if busy:
                        self.assertEqual(result.returncode, 1)
                        self.assertNotIn("run --rm migrate", self.docker_log())
                        self.assertEqual(self.started(), [])
                        self.assertEqual(self.stopped(), [])
                    else:
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertEqual(self.stopped()[0], [leftover])
                        self.assertLess(self.index_of(f" stop {leftover}"), self.index_of("run --rm migrate"))

    def test_in_place_replacement_of_live_split_runtimes_needs_explicit_permission(self):
        for option in ("mode", "file"):
            with self.subTest(option=option):
                self.reset_run_state()
                self.split_ready()
                env = {"DEPLOY_MODE": "in-place"} if option == "mode" else {}
                if option == "file":
                    (self.deploy_dir / "zero-downtime-disabled").touch()

                result = self.run_deploy(extra_env=env)

                self.assertEqual(result.returncode, 1)
                self.assertIn("interrupts the live runtimes", result.stderr)
                self.assertNotIn("run --rm migrate", self.docker_log())
                self.assertEqual(self.started(), [])

    def test_route_must_be_confirmed_before_anything_changes(self):
        for name in ("maintenance", "stale"):
            with self.subTest(name=name):
                self.reset_run_state()
                self.split_ready()
                if name == "maintenance":
                    (self.stub / "maintenance-code").write_text("000", encoding="utf-8")
                else:
                    (self.stub / "stale-route").write_text("route-", encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn("live nginx route could not be confirmed", result.stderr)
                self.assertNotIn("run --rm migrate", self.docker_log())
                self.assertEqual(self.started(), [])
                self.assertEqual(self.stopped(), [])

    def test_failed_route_switches_return_to_the_previous_instances(self):
        for token, started, stopped in (
            ("127.0.0.1:8083", ["api-ops-alt"], [["api-ops-alt"]]),
            ("127.0.0.1:8081", ["api-ops-alt", "api-alt"], [["api-alt"], ["api-ops-alt"]]),
        ):
            with self.subTest(token=token):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "stale-route").write_text(token, encoding="utf-8")

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertEqual(self.started(), started)
                self.assertEqual(self.stopped(), stopped)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))

    def test_unanswering_live_instance_is_replaced_only_when_the_route_is_clear(self):
        for leftover in (None, "c" * 40):
            with self.subTest(leftover=leftover):
                self.reset_run_state()
                self.split_ready()
                (self.stub / "probe-fail").write_text("8080", encoding="utf-8")
                if leftover:
                    (self.stub / "running-api-alt").write_text(leftover + "\n", encoding="utf-8")

                result = self.run_deploy()

                if leftover:
                    self.assertEqual(result.returncode, 1)
                    self.assertIn("the live route is ambiguous", result.stderr)
                    self.assertEqual(self.started(), [])
                    self.assertEqual(self.stopped(), [])
                else:
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(self.upstream_port(), "8081")

    def test_no_scheduled_job_can_start_while_an_instance_is_stopped(self):
        self.split_ready()
        (self.stub / "fenced-work").write_text("imports:0;locks:1;charges:0\nimports:0;locks:0;charges:0\n", encoding="utf-8")

        result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})

        self.assertEqual(result.returncode, 0, result.stderr)
        held, stops, opened = False, 0, 0
        for line in self.docker_log().splitlines():
            if line == "FENCE held":
                held, opened = True, opened + 1
            elif line == "FENCE released":
                held = False
            elif " stop " in line:
                self.assertTrue(held, line)
                stops += 1
        self.assertFalse(held)
        self.assertEqual((stops, opened), (2, 3))

    def test_open_transactions_release_the_hold_until_they_end(self):
        self.split_ready()
        (self.stub / "open-transactions").write_text("2\n1\n0\n0\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.stopped(), [["api"], ["api-ops"]])
        self.assertEqual(self.docker_log().count("FENCE held"), 4)

    def test_work_that_never_ends_under_the_hold_keeps_the_instance(self):
        self.split_ready()
        (self.stub / "fenced-work").write_text("imports:0;locks:1;charges:0\n" * 20, encoding="utf-8")

        result = self.run_deploy(extra_env={"WORK_DRAIN_SECONDS": "10"})

        self.assertEqual(result.returncode, 3, result.stderr)
        self.assertEqual(self.stopped(), [])
        self.assertIn("is left running", result.stderr)

    def test_a_route_that_changes_after_the_check_is_never_guessed(self):
        self.split_ready()
        (self.stub / "route-lost-after-migrate").touch()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("no longer matches the confirmed one", result.stderr)
        self.assertEqual(self.started(), [])
        self.assertEqual(self.stopped(), [])

    def test_migration_that_outlives_its_limit_is_stopped_before_any_replacement(self):
        self.split_ready()
        (self.stub / "migrate-exit").write_text("124", encoding="utf-8")
        (self.stub / "migrate-leftover").write_text("stub-migrate\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("stopping the unfinished migration", result.stderr)
        self.assertIn("stop -t 30 stub-migrate", self.docker_log())
        self.assertEqual(self.started(), [])

    def test_silent_previous_operator_never_gets_the_route_back(self):
        self.split_ready()
        (self.stub / "payment-changes").write_text(
            'if grep -q 8083 "${SAIRO_NGINX_DIR}/conf.d/sairo-api-route.conf"; then echo 8082 > "${STUB_DIR}/probe-fail"; fi\n',
            encoding="utf-8", newline="\n")
        (self.stub / "stale-route").write_text("127.0.0.1:8081", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("127.0.0.1:8083 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
        self.assertTrue((self.stub / "running-api-ops-alt").is_file())
        self.assertNotIn(["api-ops-alt"], self.stopped())

    def test_unreadable_live_ports_are_refused_before_migration(self):
        self.split_ready()
        self.route_conf().write_text("upstream sairo_ops {\n}\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertIn("ports could not be read", result.stderr)
        self.assertNotIn("run --rm migrate", self.docker_log())
        self.assertEqual(self.started(), [])

    def test_change_window_boundaries(self):
        cases = (
            (kst_epoch(2026, 12, 29, 23, 59, 59), False),
            (kst_epoch(2026, 12, 30, 0, 0, 0), True),
            (kst_epoch(2026, 12, 30, 6, 0, 0), True),
            (kst_epoch(2026, 12, 30, 6, 0, 1), False),
            (kst_epoch(2026, 12, 30, 6, 59, 59), False),
            (kst_epoch(2026, 12, 30, 7, 0, 0), False),
            (kst_epoch(2026, 12, 31, 23, 59, 59), False),
            (kst_epoch(2027, 1, 1, 0, 0, 0), True),
            (kst_epoch(2027, 1, 4, 1, 0, 0), True),
            (kst_epoch(2027, 1, 11, 1, 0, 0), True),
            (kst_epoch(2027, 1, 11, 7, 0, 0), False),
            (kst_epoch(2027, 1, 12, 1, 0, 0), False),
        )
        for epoch, allowed in cases:
            with self.subTest(epoch=epoch):
                self.reset_run_state()
                self.set_healthy(NEW_TAG)
                result = self.run_deploy(extra_env={"SAIRO_DEPLOY_NOW_EPOCH": str(epoch)})
                if allowed:
                    self.assertEqual(result.returncode, 0, result.stderr)
                else:
                    self.assertEqual(result.returncode, 1)
                    self.assertIn("refusing deployment start", result.stderr)
                    self.assertEqual(self.docker_log(), "")
                    self.assertEqual(self.lines("aws-secrets.log"), [])

    def test_change_window_uses_the_remote_clock_and_refuses_doubtful_time(self):
        midnight = kst_epoch(2026, 12, 30, 0, 0, 10)
        for name, now, skew, allowed in (
            ("agreed", WINDOW_EPOCH, 60, True),
            ("ahead", WINDOW_EPOCH, 61, False),
            ("behind", WINDOW_EPOCH, -61, False),
            ("missing", WINDOW_EPOCH, None, False),
            ("remote before midnight", midnight, -30, False),
            ("local before midnight", midnight - 30, 30, False),
        ):
            with self.subTest(clock=name):
                self.reset_run_state()
                self.set_healthy(NEW_TAG)
                if skew is None:
                    (self.stub / "clock-missing").touch()
                else:
                    (self.stub / "clock-schedule").write_text(f"{now}\n", encoding="utf-8")
                    (self.stub / "clock-skew").write_text(str(skew), encoding="utf-8")
                result = self.run_deploy()
                if allowed:
                    self.assertEqual(result.returncode, 0, result.stderr)
                else:
                    self.assertEqual(result.returncode, 1)
                    self.assertIn("refusing deployment start", result.stderr)
                    self.assertEqual(self.docker_log(), "")

    def test_a_supplied_time_never_opens_the_change_window(self):
        self.set_healthy(NEW_TAG)
        (self.stub / "clock-schedule").write_text(
            f"{kst_epoch(2026, 12, 30, 12, 0, 0)}\n", encoding="utf-8"
        )

        result = self.run_deploy(extra_env={"SAIRO_DEPLOY_NOW_EPOCH": str(WINDOW_EPOCH)})

        self.assertEqual(result.returncode, 1)
        self.assertIn("refusing deployment start", result.stderr)
        self.assertEqual(self.docker_log(), "")

    def test_live_split_needs_more_than_the_legacy_one_hour(self):
        self.split_ready()
        for_left = kst_epoch(2026, 12, 30, 6, 0, 0)
        (self.stub / "clock-schedule").write_text(f"{for_left}\n", encoding="utf-8")
        result = self.run_deploy()
        self.assertEqual(result.returncode, 1)
        self.assertIn("refusing live route check", result.stderr)
        self.assertEqual(self.started(), [])
        self.assertEqual(self.stopped(), [])

    def test_window_that_runs_out_mid_deploy_keeps_the_previous_instances(self):
        opened = kst_epoch(2026, 12, 30, 5, 20, 0)
        late = kst_epoch(2026, 12, 30, 6, 55, 30)
        steps = (
            ("live route check", 1, [], []),
            ("migration", 2, [], []),
            ("operator start", 3, [], []),
            ("starting api-ops-alt", 4, [], []),
            ("operator switch", 5, ["api-ops-alt"], [["api-ops-alt"]]),
            ("member start", 6, ["api-ops-alt"], [["api-ops-alt"]]),
            ("starting api-alt", 7, ["api-ops-alt"], [["api-ops-alt"]]),
            ("member switch", 8, ["api-ops-alt", "api-alt"], [["api-alt"], ["api-ops-alt"]]),
        )
        for step, passed, started, stopped in steps:
            with self.subTest(step=step):
                self.reset_run_state()
                self.prepare_split_nginx(port="8080")
                self.set_healthy(NEW_TAG, OLD_TAG)
                self.mark_verified()
                self.enable_split()
                (self.stub / "clock-schedule").write_text(
                    f"{opened}\n" * passed + f"{late}\n", encoding="utf-8"
                )

                result = self.run_deploy()

                self.assertEqual(result.returncode, 1)
                self.assertIn(f"refusing {step}", result.stderr)
                self.assertEqual(self.started(), started)
                self.assertEqual(self.stopped(), stopped)
                self.assertEqual("run --rm migrate" in self.docker_log(), passed > 2)
                self.assertIn("127.0.0.1:8082 max_fails=0;", self.route_conf().read_text(encoding="utf-8"))
                self.assertEqual(self.upstream_port(), "8080")
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)

    def test_late_recovery_never_stops_running_slots_without_time(self):
        for late in (kst_epoch(2026, 12, 30, 6, 56, 1), kst_epoch(2026, 12, 30, 7, 0, 0)):
            with self.subTest(late=late):
                self.reset_run_state()
                self.split_ready()
                opened = kst_epoch(2026, 12, 30, 5, 10, 0)
                (self.stub / "clock-schedule").write_text(f"{opened}\n" * 8 + f"{late}\n")
                result = self.run_deploy()
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("refusing member switch", result.stderr)
                self.assertIn("refusing stopping api-alt", result.stderr)
                self.assertEqual(self.stopped(), [])
                self.assertEqual(self.read("last-good-tag"), OLD_TAG)
                self.assertEqual(self.upstream_port(), "8080")
                self.assertIn("refusing operator route recovery", result.stderr)
                self.assertIn("127.0.0.1:8083 max_fails=0;", self.route_conf().read_text())

    def test_turning_split_off_returns_every_route_to_the_legacy_runtime(self):
        self.prepare_split_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        (self.deploy_dir / "env").mkdir()
        (self.deploy_dir / "env" / "ops.env").write_text("OLD=1\n", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.started(), ["api-alt"])
        self.assertEqual(self.stopped(), [["api"], ["api-ops"]])
        self.assertFalse(self.route_conf().exists())
        self.assertEqual(
            (self.nginx_dir / "app.conf").read_text(encoding="utf-8"),
            self.APP_CONF.replace("127.0.0.1:8080", "sairo_api"),
        )
        self.assertEqual(self.upstream_port(), "8081")
        self.assertIn("DB_APP_USERNAME=user", self.env_lines("app.env"))
        self.assertFalse((self.deploy_dir / "env" / "ops.env").exists())
        self.assertEqual(len(self.lines("aws-secrets.log")), 3)
        self.assertEqual(set(self.lines("psql-users")), {DB_SECRET["username"]})

    def test_rejected_return_to_legacy_routing_keeps_the_split_routing(self):
        self.prepare_split_nginx(port="8080")
        self.set_healthy(NEW_TAG, OLD_TAG)
        self.mark_verified()
        (self.stub / "nginx-reject").write_text("127.0.0.1:8081", encoding="utf-8")
        route_before = self.route_conf().read_bytes()

        result = self.run_deploy()

        self.assertEqual(result.returncode, 1)
        self.assertEqual(self.route_conf().read_bytes(), route_before)
        self.assertEqual((self.nginx_dir / "app.conf").read_text(encoding="utf-8"), self.split_app_conf())
        self.assertEqual(self.upstream_port(), "8080")
        self.assertEqual(self.stopped(), [["api-alt"]])
        self.assertEqual((self.stub / "running-api-ops").read_text(encoding="utf-8").strip(), OLD_TAG)

    def test_api_disabled_marker_also_stops_the_operator_runtime(self):
        self.enable_split()
        (self.deploy_dir / "api-deploy-disabled").write_text("", encoding="utf-8")

        result = self.run_deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.stopped(), [["api", "api-alt"], ["api-ops", "api-ops-alt"]])
        self.assertNotIn("up -d", self.docker_log())


SSM_DOCUMENT = DEPLOY_SCRIPT.parent / "ssm-document.yml"


class SsmDocumentTests(unittest.TestCase):
    """Runs the SSM document's install commands against a temp install dir.

    docker is stubbed and the final exec is replaced by a line that records the
    tag, so nothing is deployed.
    """

    def run_install(self, payload, *, schema_floor=None, lock_held=False, now=WINDOW_EPOCH, clock=True, last_good=None):
        tmp = Path(tempfile.mkdtemp(prefix="ssm-install-"))
        self.addCleanup(shutil.rmtree, tmp, ignore_errors=True)
        installed = tmp / "deploy.sh"
        installed.write_bytes(b"#!/usr/bin/env bash\necho installed-before\n")
        installed_compose = tmp / "docker-compose.prod.yml"
        installed_compose.write_bytes(b"previous compose\n")
        if schema_floor is not None:
            (tmp / "minimum-runtime-schema").write_text(f"{schema_floor}\n", encoding="utf-8")
        for name, tag in zip(("last-good-tag", "last-good-verified"), last_good or ()):
            (tmp / name).write_text(f"{tag}\n", encoding="utf-8")
        compose = DEPLOY_SCRIPT.parent / "docker-compose.prod.yml"
        commands = [
            line[len("        - "):]
            for line in SSM_DOCUMENT.read_text(encoding="utf-8").splitlines()
            if line.startswith("        - ")
        ]
        self.assertTrue(commands[0].startswith("set -eu"))
        self.assertTrue(commands[-1].startswith("exec "))
        commands = [
            f'install_dir="{tmp.as_posix()}"' if c.startswith("install_dir=") else c
            for c in commands
        ]
        commands[-1] = 'echo "WOULD_EXEC ${install_dir}/deploy.sh {{ imageTag }} ${SAIRO_SSM_RUNTIME_SCHEMA_GUARD:-}"'
        header = f"Date: $(LC_ALL=C command date -u -d @{now} '+%a, %d %b %Y %H:%M:%S GMT')" if clock else ""
        script = (
            "docker() { return 0; }\n"
            f'curl() {{ echo "{header}"; }}\n'
            f'date() {{ if [ "$*" = "-u +%s" ]; then echo {now}; else command date "$@"; fi; }}\n'
            + "\n".join(commands)
            + "\n"
        )
        script = (
            script.replace("{{ imageTag }}", NEW_TAG)
            .replace("{{ deployScriptGzipBase64 }}", base64.b64encode(gzip.compress(payload)).decode())
            .replace("{{ composeGzipBase64 }}", base64.b64encode(gzip.compress(compose.read_bytes())).decode())
        )
        script_file = tmp / "ssm-install.sh"
        script_file.write_text(script, encoding="utf-8", newline="\n")
        with (tmp / ".sairo-deploy.lock").open("a") as lock:
            if lock_held:
                import fcntl

                fcntl.flock(lock, fcntl.LOCK_EX)
            result = subprocess.run(
                [shutil.which("bash") or "bash", script_file.as_posix()],
                capture_output=True,
                text=True,
                encoding="utf-8",
                timeout=60,
            )
        if result.returncode != 0:
            self.assertEqual(installed_compose.read_bytes(), b"previous compose\n")
        return result, installed.read_bytes()

    def test_current_deploy_script_is_installed_and_executed(self):
        payload = DEPLOY_SCRIPT.read_bytes()

        result, installed = self.run_install(payload)

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(installed, payload)
        self.assertIn("WOULD_EXEC", result.stdout)
        self.assertIn(f"{NEW_TAG} 1", result.stdout)

    def test_install_is_refused_outside_the_change_window_or_without_a_clock(self):
        payload = DEPLOY_SCRIPT.read_bytes()
        same, other, mixed = (NEW_TAG, NEW_TAG), (OLD_TAG, OLD_TAG), (NEW_TAG, OLD_TAG)
        for now, clock, last_good, allowed in (
            (kst_epoch(2026, 12, 29, 23, 59, 59), True, None, False),
            (kst_epoch(2026, 12, 30, 0, 0, 0), True, None, True),
            (kst_epoch(2026, 12, 30, 5, 30, 0), True, other, True),
            (kst_epoch(2026, 12, 30, 5, 30, 1), True, other, False),
            (kst_epoch(2026, 12, 30, 5, 30, 1), True, mixed, False),
            (kst_epoch(2026, 12, 30, 5, 30, 0), True, same, True),
            (kst_epoch(2026, 12, 30, 5, 30, 1), True, same, False),
            (kst_epoch(2026, 12, 30, 7, 0, 0), True, same, False),
            (kst_epoch(2026, 12, 30, 1, 0, 0), False, None, False),
            (kst_epoch(2027, 1, 4, 1, 0, 0), True, None, True),
            (kst_epoch(2027, 1, 11, 1, 0, 0), True, None, True),
            (kst_epoch(2027, 1, 12, 1, 0, 0), True, other, False),
            (kst_epoch(2027, 1, 12, 1, 0, 0), True, mixed, False),
            (kst_epoch(2027, 1, 12, 1, 0, 0), True, same, False),
            (kst_epoch(2027, 1, 11, 7, 0, 0), True, same, False),
        ):
            with self.subTest(now=now, clock=clock, last_good=last_good):
                result, installed = self.run_install(payload, now=now, clock=clock, last_good=last_good)
                self.assertEqual(result.returncode == 0, allowed, result.stderr)
                self.assertEqual("WOULD_EXEC" in result.stdout, allowed)
                self.assertEqual(installed == payload, allowed)

    def test_script_without_the_change_window_guard_is_refused(self):
        partial = DEPLOY_SCRIPT.read_text(encoding="utf-8").replace(
            'if ! require_change_window 3600 "deployment start"; then', "if false; then"
        )

        result, installed = self.run_install(partial.encode("utf-8"))

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("without the production change window guard", result.stderr)
        self.assertEqual(installed, b"#!/usr/bin/env bash\necho installed-before\n")

    def test_concurrent_ssm_install_refuses_before_replacing_shared_files(self):
        result, installed = self.run_install(DEPLOY_SCRIPT.read_bytes(), lock_held=True)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("another deployment is already running", result.stderr)
        self.assertNotIn("WOULD_EXEC", result.stdout)
        self.assertEqual(installed, b"#!/usr/bin/env bash\necho installed-before\n")

    def test_schema_floor_rejects_past_deploy_replay_but_allows_guarded_recovery(self):
        current = DEPLOY_SCRIPT.read_text(encoding="utf-8")
        previous = current.replace('RUNTIME_SCHEMA_FLOOR_FILE="${COMPOSE_DIR}/minimum-runtime-schema"', "")

        before_v68, _ = self.run_install(previous.encode("utf-8"))
        self.assertEqual(before_v68.returncode, 0, before_v68.stderr)

        for outdated in (previous, current.replace('runtime_schema_allows "${ROLLBACK_TAG}"', "true")):
            result, installed = self.run_install(outdated.encode("utf-8"), schema_floor=68)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("runtime schema deployment and rollback guard", result.stderr)
            self.assertNotIn("WOULD_EXEC", result.stdout)
            self.assertEqual(installed, b"#!/usr/bin/env bash\necho installed-before\n")

        recovery, installed = self.run_install(current.encode("utf-8"), schema_floor=68)
        self.assertEqual(recovery.returncode, 0, recovery.stderr)
        self.assertIn(f"{NEW_TAG} 1", recovery.stdout)
        self.assertEqual(installed, current.encode("utf-8"))

    def test_deploy_script_without_the_consent_guard_is_refused_and_not_installed(self):
        old_style = DEPLOY_SCRIPT.read_text(encoding="utf-8")
        old_style = old_style.replace('CONSENT_RULE_LABEL="agency.sairo.purchase-consent-rule"', "")
        old_style = old_style.replace('consent_rule_allows "${IMAGE_TAG}"', "true")

        result, installed = self.run_install(old_style.encode("utf-8"))

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("purchase consent image guard", result.stderr)
        self.assertNotIn("WOULD_EXEC", result.stdout)
        self.assertEqual(installed, b"#!/usr/bin/env bash\necho installed-before\n")

    def test_script_keeping_the_label_but_skipping_the_deploy_check_is_refused(self):
        partial = DEPLOY_SCRIPT.read_text(encoding="utf-8").replace(
            'consent_rule_allows "${IMAGE_TAG}"', "true"
        )

        result, _ = self.run_install(partial.encode("utf-8"))

        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("WOULD_EXEC", result.stdout)

    def test_script_with_purchase_consent_guard_but_without_launch_guard_is_refused(self):
        partial = DEPLOY_SCRIPT.read_text(encoding="utf-8").replace(
            'launch_gate_allows "${IMAGE_TAG}"', "true"
        )

        result, installed = self.run_install(partial.encode("utf-8"))

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("launch access image guard", result.stderr)
        self.assertNotIn("WOULD_EXEC", result.stdout)
        self.assertEqual(installed, b"#!/usr/bin/env bash\necho installed-before\n")

    def test_script_without_the_database_runtime_split_guard_is_refused(self):
        partial = DEPLOY_SCRIPT.read_text(encoding="utf-8").replace(
            "db_split_preflight; then", "true; then"
        )

        result, installed = self.run_install(partial.encode("utf-8"))

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("database runtime split guard", result.stderr)
        self.assertNotIn("WOULD_EXEC", result.stdout)
        self.assertEqual(installed, b"#!/usr/bin/env bash\necho installed-before\n")


COMPOSE_FILE = DEPLOY_SCRIPT.parent / "docker-compose.prod.yml"


def compose_available():
    if not shutil.which("docker"):
        return False
    try:
        return (
            subprocess.run(
                ["docker", "compose", "version"], capture_output=True, timeout=60
            ).returncode
            == 0
        )
    except (OSError, subprocess.TimeoutExpired):
        return False


@unittest.skipUnless(compose_available(), "docker with the compose plugin is required")
class ApiSlotComposeTests(unittest.TestCase):
    def rendered(self, *options, env_files=None):
        tmp = Path(tempfile.mkdtemp(prefix="slot-compose-"))
        self.addCleanup(shutil.rmtree, tmp, ignore_errors=True)
        shutil.copy(COMPOSE_FILE, tmp / "docker-compose.prod.yml")
        (tmp / "env").mkdir()
        for name, text in {"app.env": "", "migrate.env": "", **(env_files or {})}.items():
            (tmp / "env" / name).write_text(text, encoding="utf-8")
        env = dict(os.environ)
        env.update({"ECR_REPOSITORY_URI": "example.invalid/sairo-be", "IMAGE_TAG": NEW_TAG})
        result = subprocess.run(
            [
                "docker", "compose",
                "-f", (tmp / "docker-compose.prod.yml").as_posix(),
                "--project-directory", tmp.as_posix(),
                *options,
                "config", "--format", "json",
            ],
            env=env,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout)["services"]

    def test_both_slots_run_the_same_image_on_distinct_loopback_ports(self):
        services = self.rendered()

        self.assertEqual(services["api"]["image"], services["api-alt"]["image"])
        self.assertEqual(services["api"]["image"], f"example.invalid/sairo-be:{NEW_TAG}")
        ports = {
            name: [(p["host_ip"], int(p["published"]), p["target"]) for p in services[name]["ports"]]
            for name in ("api", "api-alt")
        }
        self.assertEqual(ports["api"], [("127.0.0.1", 8080, 8080)])
        self.assertEqual(ports["api-alt"], [("127.0.0.1", 8081, 8080)])

    def test_app_services_drop_capabilities_and_forbid_privilege_gain(self):
        services = self.rendered("--profile", "db-split", "--profile", "migration")

        for name in ("api", "api-alt", "api-ops", "api-ops-alt", "migrate"):
            with self.subTest(service=name):
                self.assertEqual(services[name]["cap_drop"], ["ALL"])
                self.assertEqual(services[name]["security_opt"], ["no-new-privileges:true"])
                self.assertNotIn("cap_add", services[name])
                self.assertNotIn("privileged", services[name])

    def test_scanner_image_is_pinned_by_digest(self):
        image = self.rendered()["scanner"]["image"]

        self.assertRegex(image, r"^clamav/clamav:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}$")

    def test_slots_share_runtime_settings_and_allow_graceful_shutdown(self):
        services = self.rendered()

        for name in ("api", "api-alt"):
            with self.subTest(service=name):
                service = services[name]
                self.assertEqual(service["environment"]["SPRING_PROFILES_ACTIVE"], "prod")
                self.assertEqual(service["restart"], "unless-stopped")
                self.assertEqual(service["stop_grace_period"], "2m30s")
                self.assertIn("redis", service["depends_on"])
                self.assertEqual(service["volumes"][0]["source"], "bootstrap-data")

    def test_operator_runtime_is_an_opt_in_service_with_its_own_env_and_port(self):
        services = self.rendered(
            "--profile",
            "db-split",
            env_files={
                "app.env": "SAIRO_DB_RUNTIME_MODE=MEMBER\n",
                "ops.env": "SAIRO_DB_RUNTIME_MODE=OPERATOR\n",
            },
        )

        ops = services["api-ops"]
        self.assertEqual(ops["image"], services["api"]["image"])
        self.assertEqual(
            [(p["host_ip"], int(p["published"]), p["target"]) for p in ops["ports"]],
            [("127.0.0.1", 8082, 8080)],
        )
        alternate = services["api-ops-alt"]
        self.assertEqual(
            [(p["host_ip"], int(p["published"]), p["target"]) for p in alternate["ports"]],
            [("127.0.0.1", 8083, 8080)],
        )
        for key in ("image", "environment", "mem_limit", "stop_grace_period", "restart"):
            self.assertEqual(alternate[key], ops[key])
        self.assertEqual(ops["environment"]["SAIRO_DB_RUNTIME_MODE"], "OPERATOR")
        self.assertEqual(ops["environment"]["SPRING_PROFILES_ACTIVE"], "prod")
        self.assertEqual(ops["stop_grace_period"], "2m30s")
        self.assertTrue(ops.get("mem_limit"))
        for name in ("api", "api-alt"):
            self.assertEqual(services[name]["environment"]["SAIRO_DB_RUNTIME_MODE"], "MEMBER")

    def test_compose_renders_without_an_operator_env_file(self):
        services = self.rendered("--profile", "db-split")

        self.assertIn("api-ops", services)
        self.assertNotIn("SAIRO_DB_RUNTIME_MODE", services["api-ops"]["environment"])


def load_tests(loader, tests, pattern):
    part = os.environ.get("DEPLOY_TEST_PART")
    if not part:
        return tests
    index, count = (int(value) for value in part.split("/"))
    if not 1 <= index <= count:
        raise ValueError("DEPLOY_TEST_PART must be between 1/n and n/n")

    def flatten(suite):
        for item in suite:
            if isinstance(item, unittest.TestSuite):
                yield from flatten(item)
            else:
                yield item

    return unittest.TestSuite(list(flatten(tests))[index - 1::count])


if __name__ == "__main__":
    unittest.main()
