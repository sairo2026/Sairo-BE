#!/usr/bin/env bash
set -Eeuo pipefail
trap 'echo "connection limit test failed at line $LINENO" >&2' ERR

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.." && pwd)
image='postgres:17.10@sha256:7958605b474b3d264a969cb3a123d6aa00ad1e1fe9da8a69984dabb704d93317'
export NETWORK="sairo-limits-$$"
export REAL_DOCKER
REAL_DOCKER=$(command -v docker)
work=$(mktemp -d)
database=limits-db
admin_password='synthetic Admin\pass$word%1'
cleanup() {
  "$REAL_DOCKER" rm -f "$database-$$" >/dev/null 2>&1 || true
  "$REAL_DOCKER" network rm "$NETWORK" >/dev/null 2>&1 || true
  rm -rf -- "$work"
}
trap cleanup EXIT

mkdir -p "$work/bin" "$work/tool" "$work/state" "$work/tmp"
export STATE="$work/state"
export TMPDIR="$work/tmp"
for name in good other; do
  openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=limits-$name-ca" \
    -keyout "$work/$name-ca.key" -out "$work/$name-ca.pem" 2>/dev/null
done
openssl req -newkey rsa:2048 -nodes -subj /CN=limits-db -keyout "$work/server.key" -out "$work/server.csr" 2>/dev/null
openssl x509 -req -in "$work/server.csr" -CA "$work/good-ca.pem" -CAkey "$work/good-ca.key" -CAcreateserial -days 2 \
  -extfile <(echo "subjectAltName=DNS:$database") -out "$work/server.pem" 2>/dev/null

"$REAL_DOCKER" network create "$NETWORK" >/dev/null
"$REAL_DOCKER" run -d --name "$database-$$" --network "$NETWORK" --network-alias "$database" --network-alias other-name \
  -e POSTGRES_PASSWORD=isolated-owner -e POSTGRES_DB=limits_test "$image" >/dev/null
sql() {
  "$REAL_DOCKER" exec -i "$database-$$" psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d limits_test "$@"
}
wait_ready() {
  for _ in {1..60}; do
    if "$REAL_DOCKER" exec "$database-$$" pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  return 1
}
wait_ready
for file in server.pem server.key; do
  "$REAL_DOCKER" exec -i "$database-$$" sh -c "cat > /var/lib/postgresql/$file && chown postgres:postgres /var/lib/postgresql/$file && chmod 600 /var/lib/postgresql/$file" < "$work/$file"
done
sql -v password="$admin_password" <<'SQL'
ALTER SYSTEM SET ssl_cert_file = '/var/lib/postgresql/server.pem';
ALTER SYSTEM SET ssl_key_file = '/var/lib/postgresql/server.key';
ALTER SYSTEM SET ssl = on;
SELECT pg_reload_conf() \g /dev/null
CREATE TABLE public.flyway_schema_history (version text);
CREATE ROLE limits_admin LOGIN CREATEROLE PASSWORD :'password';
CREATE ROLE limits_migrator LOGIN PASSWORD 'isolated-migrator';
CREATE ROLE limits_creator LOGIN CREATEROLE PASSWORD 'isolated-creator';
SET ROLE limits_admin;
CREATE ROLE sairo_member_runtime LOGIN NOINHERIT CONNECTION LIMIT 25 PASSWORD 'isolated-member';
CREATE ROLE sairo_operator_runtime LOGIN NOINHERIT CONNECTION LIMIT 10 PASSWORD 'isolated-operator';
RESET ROLE;
SQL
cluster=$(sql -c 'SELECT system_identifier FROM pg_control_system()')

cp "$root/deploy/scripts/connection-limits.sh" "$root/deploy/db-runtime/connection-limits.sql" "$work/tool/"
cat > "$work/tool/change_window.py" <<'PY'
import os
import sys
sys.exit(int(open(os.environ["STATE"] + "/window").read()))
PY
cat > "$work/bin/docker" <<'SH'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STATE/docker"
env >> "$STATE/docker-env"
if [ "$1" = run ]; then
  shift
  exec "$REAL_DOCKER" run --network "$NETWORK" "$@"
fi
exec "$REAL_DOCKER" "$@"
SH
cat > "$work/bin/aws" <<'SH'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STATE/aws"
case "$*" in
  "sts get-caller-identity"*) echo 111122223333 ;;
  *"--secret-id sairo/db/app "*) cat "$STATE/app" ;;
  *"--secret-id sairo/db/migrator "*) cat "$STATE/migrator" ;;
  *"--secret-id admin "*) cat "$STATE/admin" ;;
  *) exit 254 ;;
esac
SH
cat > "$work/bin/curl" <<'SH'
#!/usr/bin/env bash
while [ "$#" -gt 0 ]; do
  if [ "$1" = -o ]; then
    cp "$(cat "$STATE/ca")" "$2"
  fi
  shift
done
SH
chmod +x "$work"/bin/*

reset_state() {
  : > "$STATE/docker"
  : > "$STATE/docker-env"
  echo 0 > "$STATE/window"
  echo "$work/good-ca.pem" > "$STATE/ca"
  printf '{"host":"%s","port":5432,"dbname":"limits_test"}' "$database" > "$STATE/app"
  printf '{"username":"limits_migrator","password":"isolated-migrator"}' > "$STATE/migrator"
  jq -n --arg password "$admin_password" '{username: "limits_admin", password: $password}' > "$STATE/admin"
}
tool() {
  local mode=$1
  shift
  PATH="$work/bin:$PATH" SAIRO_DEPLOY_LOCK="$STATE/deploy.lock" bash "$work/tool/connection-limits.sh" "$mode" \
    --account 111122223333 --host "$database" --database limits_test "$@"
}
change() {
  local mode=$1
  shift
  tool "$mode" --cluster "$cluster" --admin-secret admin --not-after "$(($(date +%s) + 200))" "$@"
}
limits() {
  sql -c "SELECT string_agg(rolconnlimit::text, '/' ORDER BY rolname) FROM pg_roles
          WHERE rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')"
}
set_limits() {
  sql -c "ALTER ROLE sairo_member_runtime CONNECTION LIMIT $1" -c "ALTER ROLE sairo_operator_runtime CONNECTION LIMIT $2"
}
refused() {
  local reason=$1 before output
  shift
  before=$(limits)
  if output=$("$@" 2>&1); then
    echo "accepted although it should be refused: $reason" >&2
    exit 1
  fi
  if [[ "$output" != *"$reason"* ]]; then
    printf 'expected the reason %s, got:\n%s\n' "$reason" "$output" >&2
    exit 1
  fi
  [[ "$(limits)" == "$before" ]]
  reset_state
}

reset_state
output=$(tool check)
grep -qx 'result=original' <<<"$output"
grep -qx 'limits=sairo_member_runtime:25,sairo_operator_runtime:10' <<<"$output"
grep -qx "cluster=$cluster" <<<"$output"
grep -qx 'account=limits_migrator' <<<"$output"
grep -qx 'alterable_by=limits_admin,postgres' <<<"$output"
[[ "$(limits)" == 25/10 ]]
echo "CHECK_PASS the read-only check names the accounts that can change the limits"

refused 'unexpected database server' change apply --cluster 1
refused 'another AWS account' change apply --account 999999999999
refused 'uses another database' change apply --database postgres
refused 'uses another database' change apply --host other-name
echo "$work/other-ca.pem" > "$STATE/ca"
refused 'certificate verify failed' change apply
printf '{"host":"other-name","port":5432,"dbname":"limits_test"}' > "$STATE/app"
refused 'does not match host name' change apply --host other-name
printf '{"host":"%s","port":5432,"dbname":"postgres"}' "$database" > "$STATE/app"
refused 'unexpected database' change apply --database postgres
refused 'cannot read the database account secret' change apply --admin-secret missing
refused 'usage:' tool apply --cluster "$cluster" --admin-secret admin
echo "TARGET_PASS another account, server, certificate or database is refused"

echo 1 > "$STATE/window"
refused '' change apply
refused 'no longer valid' change apply --not-after "$(($(date +%s) - 1))"
refused 'no longer valid' change apply --not-after "$(($(date +%s) + 3600))"
exec 8>"$STATE/deploy.lock"
flock -n 8
refused 'a deployment is running' change apply
flock -u 8
late() {
  sql -v mode=apply -v expected_db=limits_test -v expected_cluster="$cluster" \
    -v not_after="$(($(date +%s) - 1))" -f - < "$root/deploy/db-runtime/connection-limits.sql"
}
refused 'the permitted time has passed' late
echo "TIME_PASS a closed window, a running deployment or an expired request changes nothing"

jq -n '{username: "limits_creator", password: "isolated-creator"}' > "$STATE/admin"
refused 'this account cannot alter the runtime roles' change apply
jq -n '{username: "limits_admin", password: "wrong"}' > "$STATE/admin"
refused 'password authentication failed' change apply
set_limits 26 10
refused 'unexpected current limits {26,10}' change apply
refused 'unexpected current limits {26,10}' change rollback
refused 'unexpected current limits {26,10}' tool check
set_limits 25 10
sql -c 'ALTER ROLE sairo_operator_runtime CREATEDB'
refused 'not plain login roles' change apply
sql -c 'ALTER ROLE sairo_operator_runtime NOCREATEDB'
sql -c 'BEGIN' -c 'ALTER ROLE sairo_operator_runtime CONNECTION LIMIT 11' -c 'SELECT pg_sleep(12)' -c 'COMMIT' >/dev/null &
other=$!
sleep 1
if output=$(change apply 2>&1); then
  echo "a concurrent change was overwritten" >&2
  exit 1
fi
grep -Eq 'lock timeout|tuple concurrently updated' <<<"$output"
wait "$other"
[[ "$(limits)" == 25/11 ]]
set_limits 25 10
sql -c "BEGIN" -c "SELECT pg_advisory_xact_lock(hashtextextended('sairo-connection-limits', 0))" -c 'SELECT pg_sleep(10)' -c 'COMMIT' >/dev/null &
other=$!
sleep 1
refused 'another change is running' change apply
wait "$other"
echo "START_PASS an unexpected or concurrently changed starting value is refused"

sql -c 'ALTER SYSTEM SET max_connections = 70' >/dev/null
"$REAL_DOCKER" restart "$database-$$" >/dev/null
wait_ready
refused 'no room for the new limits' change apply
sql -c 'ALTER SYSTEM RESET max_connections' >/dev/null
"$REAL_DOCKER" restart "$database-$$" >/dev/null
wait_ready
echo "CAPACITY_PASS the server must have room for the raised limits"

output=$(change apply 2>&1)
grep -qx 'result=changed' <<<"$output"
grep -qx 'result=raised' <<<"$output"
grep -qx 'limits=sairo_member_runtime:35,sairo_operator_runtime:25' <<<"$output"
[[ "$(limits)" == 35/25 ]]
for hidden in "$admin_password" isolated-migrator; do
  for place in "$STATE/docker" "$STATE/docker-env" "$STATE/aws"; do
    if grep -Fq -- "$hidden" "$place"; then
      echo "a password reached a command line or an environment" >&2
      exit 1
    fi
  done
  [[ "$output" != *"$hidden"* ]]
done
[[ -z "$(find "$TMPDIR" -mindepth 1 -print -quit)" ]]
grep -qx 'result=unchanged' <<<"$(change apply 2>&1)"
echo "APPLY_PASS both limits are raised together, a repeat changes nothing and no password is left behind"

for _ in {1..11}; do
  "$REAL_DOCKER" exec -d "$database-$$" psql -X -U sairo_operator_runtime -d limits_test -c 'SELECT pg_sleep(60)'
done
for _ in {1..30}; do
  open=$(sql -c "SELECT count(*) FROM pg_stat_activity WHERE usename = 'sairo_operator_runtime'")
  [[ "$open" == 11 ]] && break
  sleep 1
done
refused 'more connections are open than the old limit allows (sairo_operator_runtime 11)' change rollback
sql -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'sairo_operator_runtime'" >/dev/null
sleep 1
output=$(change rollback 2>&1)
grep -qx 'result=changed' <<<"$output"
grep -qx 'result=original' <<<"$output"
[[ "$(limits)" == 25/10 ]]
grep -qx 'result=unchanged' <<<"$(change rollback 2>&1)"
echo "ROLLBACK_PASS the old limits return only when they cover the open connections"

"$REAL_DOCKER" exec -i -e SAIRO_MEMBER_VERIFIER=isolated-member -e SAIRO_OPERATOR_VERIFIER=isolated-operator "$database-$$" \
  psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d limits_test < "$root/deploy/db-runtime/create-runtime-roles.sql"
[[ "$(limits)" == 35/25 ]]
echo "DEFAULT_PASS new runtime roles start with the raised limits"
