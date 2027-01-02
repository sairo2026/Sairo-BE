#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
checkout=$1
export WORK=$2
deploy="$checkout/deploy/deploy.sh"
runtime="$checkout/deploy/db-runtime"
out="$WORK/out"
mkdir -p "$out" "$WORK/server/env" "$WORK/bin" "$WORK/server/public-address" "$WORK/cert"
install -m 755 "$here/docker-shim" "$WORK/bin/docker"
export PATH="$WORK/bin:$PATH"
cp "$checkout/deploy/docker-compose.prod.yml" "$WORK/server/"
touch "$WORK/server/env/"{app,ops,redis}.env
failures=()
pass() { echo "CHECK_PASS $*"; }
fail() { echo "CHECK_FAIL $*"; failures+=("$*"); }
expect() { if [ "$2" = "$3" ]; then pass "$1: $2"; else fail "$1: $2, expected $3"; fi; }

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=pg -keyout "$WORK/cert/server.key" -out "$WORK/cert/server.crt" 2>/dev/null
sudo chown 70:70 "$WORK/cert/server.key" && sudo chmod 600 "$WORK/cert/server.key"
docker network create --internal apps >/dev/null
docker run -d --name pg -p 5432:5432 -e POSTGRES_USER=boundary_admin -e POSTGRES_PASSWORD=isolated-admin \
  -v "$WORK/cert:/cert:ro" \
  postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193 \
  -c ssl=on -c ssl_cert_file=/cert/server.crt -c ssl_key_file=/cert/server.key -c max_connections=200 \
  -c log_lock_waits=on -c deadlock_timeout=200ms -c "log_line_prefix=%m|%p|%d|%u| " >/dev/null
docker network connect apps pg
docker run -d --name redis --network apps redis:7-alpine >/dev/null
for _ in $(seq 60); do docker exec pg pg_isready -q -h 127.0.0.1 -U boundary_admin && break; sleep 1; done

admin() { local db=$1; shift; docker exec -i -e PGPASSWORD=isolated-admin pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d "$db" "$@"; }
state() {
  admin "$1" -c "SELECT (SELECT max(version::int) FROM public.flyway_schema_history WHERE success)
    || ' ' || (SELECT count(*) FROM public.flyway_schema_history WHERE NOT success)
    || ' ' || coalesce(obj_description('public.flyway_schema_history'::regclass, 'pg_class'), 'none')
    || ' ' || (SELECT count(*) FROM pg_index WHERE NOT indisvalid)"
}
prepare() {
  admin postgres -c "CREATE DATABASE $1 OWNER boundary_migrator ${2:+TEMPLATE $2}"
  admin "$1" < "$runtime/revoke-public.sql"
  admin "$1" -c "GRANT CONNECT ON DATABASE $1 TO sairo_member_runtime, sairo_operator_runtime"
}
dump() { docker exec -e PGPASSWORD=isolated-admin pg pg_dump --schema-only --restrict-key=rehearsal -h 127.0.0.1 -U boundary_admin "$1" > "$out/$1.sql"; }
same_schema() {
  dump "$1"
  if diff -u "$out/$2.sql" "$out/$1.sql" > "$out/$1-$2.diff"; then
    pass "schema of $1 equals $2 ($(grep -c . "$out/$1.sql") lines)"
  else
    fail "schema of $1 differs from $2 ($(grep -c '^[-+][^-+]' "$out/$1-$2.diff") lines)"
    head -80 "$out/$1-$2.diff"
  fi
}
step() {
  local label=$1 status=0
  shift
  STEP_LOG="$out/$label.steps" bash "$here/step.sh" "$deploy" "$@" > "$out/$label.log" 2>&1 || status=$?
  touch "$out/$label.steps"
  grep -E "^\[(deploy|split|rehearsal)\]|ERROR|Successfully applied|No migration necessary|up to date" "$out/$label.log" | cut -c1-300 || true
  echo "STEP $label exit $status"
  return "$status"
}

admin postgres -c "CREATE ROLE boundary_migrator LOGIN NOINHERIT PASSWORD 'isolated-migrator'"
admin postgres -c "ALTER ROLE boundary_migrator SET log_min_duration_statement = 50"
prepare_first() {
  admin postgres -c "CREATE DATABASE base OWNER boundary_migrator"
  admin base -c "CREATE EXTENSION pgcrypto"
  admin base < "$runtime/revoke-public.sql"
  docker exec -i -e PGPASSWORD=isolated-admin \
    -e SAIRO_MEMBER_VERIFIER="$(SAIRO_SCRAM_PASSWORD=isolated-member python3 "$runtime/scram_verifier.py")" \
    -e SAIRO_OPERATOR_VERIFIER="$(SAIRO_SCRAM_PASSWORD=isolated-operator python3 "$runtime/scram_verifier.py")" \
    pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d base < "$runtime/create-runtime-roles.sql"
}
prepare_first
step base prod 132 base fresh
expect "base state" "$(state base)" "132 0 sairo-split-grants-through=132 0"
admin base < "$here/seed.sql"
python3 "$here/columns.py" base base "$out/base.json"
start_app() {
  local name=$1 tag=$2 mode=$3 role=$4 db=$5 batch=$6 pool=$7 idle=$8 extra=""
  if [ "$tag" = prod ] && [ "$unnamed" = yes ]; then extra="?prepareThreshold=0"; fi
  docker run -d --name "$name" --network apps \
    -e SPRING_PROFILES_ACTIVE=db-runtime-smoke -e SPRING_DATASOURCE_URL="jdbc:postgresql://pg:5432/$db$extra" \
    -e SPRING_DATASOURCE_USERNAME="sairo_${role}_runtime" -e SPRING_DATASOURCE_PASSWORD="isolated-$role" \
    -e SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE="$pool" -e SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE="$idle" \
    -e SPRING_FLYWAY_ENABLED=false -e REDIS_HOST=redis -e TOSS_API_BASE_URL=http://provider:8080 \
    -e TOSS_SECRET_KEY="$provider_secret" -e TOSS_MERCHANT_ID=synthetic-merchant \
    -e SPRING_APPLICATION_JSON='{"sairo.integrations.kakao-oauth":"stub","sairo.launch.customer-intake":true,"sairo.launch.member-signup":true}' \
    -e JAVA_TOOL_OPTIONS=-Xmx512m \
    "sairo-be:$tag" "--sairo.db.runtime-mode=$mode" "--sairo.batch.enabled=$batch" >/dev/null
}
address() { docker inspect -f '{{.NetworkSettings.Networks.apps.IPAddress}}' "$1"; }
healthy() {
  local name ip
  for name in "$@"; do
    ip=$(address "$name")
    for _ in $(seq 90); do
      curl -fsS -m 5 "http://$ip:8080/actuator/health" 2>/dev/null | grep -q '"status":"UP"' && continue 2
      sleep 2
    done
    docker logs --tail 60 "$name"
    return 1
  done
}
