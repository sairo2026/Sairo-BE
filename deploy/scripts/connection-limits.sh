#!/usr/bin/env bash
set -euo pipefail
set +x
ulimit -c 0
umask 077

workdir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
AWS_REGION="${AWS_REGION:-ap-northeast-2}"
DEPLOY_LOCK="${SAIRO_DEPLOY_LOCK:-/opt/sairo/.sairo-deploy.lock}"
DB_CHECK_IMAGE="postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193"
CA_BUNDLE_URL="https://truststore.pki.rds.amazonaws.com/${AWS_REGION}/${AWS_REGION}-bundle.pem"
MAX_WAIT_SECONDS=300

fail() {
  echo "[limits] $*" >&2
  exit 1
}

usage() {
  echo "usage: $0 check|apply|rollback --account ID --host HOST --database NAME [--cluster ID] [--admin-secret ID] [--not-after EPOCH]" >&2
  exit 2
}

mode="${1:-}"
[[ "${mode}" =~ ^(check|apply|rollback)$ ]] || usage
shift
account="" host="" database="" cluster="" admin_secret="" not_after=0
while [ "$#" -gt 0 ]; do
  [ "$#" -ge 2 ] || usage
  case "$1" in
    --account) account="$2" ;;
    --host) host="$2" ;;
    --database) database="$2" ;;
    --cluster) cluster="$2" ;;
    --admin-secret) admin_secret="$2" ;;
    --not-after) not_after="$2" ;;
    *) usage ;;
  esac
  shift 2
done
[[ "${account}" =~ ^[0-9]{12}$ && "${host}" =~ ^[A-Za-z0-9.-]+$ && "${database}" =~ ^[A-Za-z0-9_]+$ ]] || usage
[[ "${cluster}" =~ ^[0-9]*$ && "${not_after}" =~ ^[0-9]+$ ]] || usage
if [ "${mode}" != "check" ] && { [ -z "${cluster}" ] || [ -z "${admin_secret}" ] || [ "${not_after}" -eq 0 ]; }; then
  usage
fi

read_secret() {
  aws secretsmanager get-secret-value --region "${AWS_REGION}" --secret-id "$1" \
    --query SecretString --output text 2>/dev/null
}

field() {
  printf '%s' "$1" | jq -er --arg name "$2" '.[$name] | tostring'
}

require_time() {
  local now
  python3 "${workdir}/change_window.py" --need-minutes 10 --step "connection limit change" || return 1
  now=$(date -u +%s)
  if [ "${now}" -ge "${not_after}" ] || [ "$((not_after - now))" -gt "${MAX_WAIT_SECONDS}" ]; then
    echo "[limits] refused, this request is no longer valid" >&2
    return 1
  fi
}

run_sql() {
  local output status=0
  # shellcheck disable=SC2016
  output=$({ printf '%s\n' "${password}"; cat "${workdir}/connection-limits.sql"; } \
    | PGHOST="${host}" PGPORT="${port}" PGDATABASE="${database}" PGUSER="${username}" \
      PGSSLMODE=verify-full PGSSLROOTCERT=/rds-ca.pem PGCONNECT_TIMEOUT=10 \
      timeout -k 5s 60s docker run --rm -i \
        -e PGHOST -e PGPORT -e PGDATABASE -e PGUSER -e PGSSLMODE -e PGSSLROOTCERT -e PGCONNECT_TIMEOUT \
        -v "${scratch}/ca.pem:/rds-ca.pem:ro" "${DB_CHECK_IMAGE}" \
        sh -c 'IFS= read -r PGPASSWORD && export PGPASSWORD && exec psql "$@" -f -' psql \
        -X -qAt -v ON_ERROR_STOP=1 -v mode="$1" -v expected_db="${database}" \
        -v expected_cluster="${cluster}" -v not_after="${not_after}" \
      2>"${scratch}/errors") || status=$?
  if [ "${status}" -ne 0 ]; then
    grep -oE 'connection limits: [A-Za-z0-9 ,{}()_-]+|tuple concurrently updated|canceling statement due to (lock|statement) timeout|certificate verify failed|does not match host name|password authentication failed|too many connections for role' \
      "${scratch}/errors" | head -n 1 | sed 's/^/[limits] refused, /' >&2 \
      || echo "[limits] the database request failed (exit ${status})" >&2
    return 1
  fi
  printf '%s\n' "${output}" | grep -E '^(result|limits|database|cluster|account|alterable_by|max_connections|open_connections)=[A-Za-z0-9_:,]+$'
}

for command in aws docker jq python3 curl timeout flock; do
  command -v "${command}" >/dev/null || fail "${command} is required"
done
scratch=$(mktemp -d)
trap 'rm -rf -- "${scratch}"' EXIT

actual_account=$(aws sts get-caller-identity --region "${AWS_REGION}" --query Account --output text 2>/dev/null) \
  || fail "the AWS account could not be read"
[ "${actual_account}" = "${account}" ] || fail "refused, this is another AWS account"
app_secret=$(read_secret sairo/db/app) || fail "the application database secret could not be read"
port=$(field "${app_secret}" port)
if [ "$(field "${app_secret}" host)" != "${host}" ] || [ "$(field "${app_secret}" dbname)" != "${database}" ]; then
  fail "refused, the application uses another database"
fi
unset app_secret
login=$(read_secret "${admin_secret:-sairo/db/migrator}") || fail "this server cannot read the database account secret"
username=$(field "${login}" username)
password=$(field "${login}" password)
unset login
curl -fsS --proto '=https' --max-time 20 -o "${scratch}/ca.pem" "${CA_BUNDLE_URL}" \
  || fail "the database certificate bundle could not be downloaded"
grep -q 'BEGIN CERTIFICATE' "${scratch}/ca.pem" || fail "the database certificate bundle is not usable"

if [ "${mode}" = "check" ]; then
  run_sql check
  exit 0
fi

exec 9>"${DEPLOY_LOCK}"
flock -n 9 || fail "refused, a deployment is running"
docker image inspect "${DB_CHECK_IMAGE}" >/dev/null 2>&1 || docker pull -q "${DB_CHECK_IMAGE}" >/dev/null
require_time || exit 1
changed=true
run_sql "${mode}" || changed=false
expected=original
if [ "${mode}" = "apply" ]; then
  expected=raised
fi
state=$(run_sql check) || fail "the limits could not be read after the request, run check before anything else"
echo "[limits] state after the request"
printf '%s\n' "${state}"
[ "${changed}" = "true" ] || fail "the request did not finish, the lines above are the limits now"
grep -qx "result=${expected}" <<<"${state}" || fail "the limits differ from the request"
echo "[limits] ${mode} finished"
