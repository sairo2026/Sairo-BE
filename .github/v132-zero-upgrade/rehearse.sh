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
admin base -c "SELECT relname || ' ' || n_live_tup FROM pg_stat_user_tables WHERE n_live_tup > 0 ORDER BY relname" | paste -sd, -
for name in quiet live stopped; do prepare "$name" base; done
for name in fresh plain; do prepare "$name"; admin "$name" -c "CREATE EXTENSION pgcrypto"; done

echo "== empty database with the first-step image"
step fresh first 169 fresh fresh
REHEARSAL_FLOW=plain step plain first 169 plain fresh
dump fresh
same_schema plain fresh

echo "== seeded database without requests"
step quiet first 169 quiet || fail "quiet upgrade"
expect "quiet state" "$(state quiet)" "169 0 sairo-split-grants-through=169 0"
python3 "$here/columns.py" compare quiet "$out/base.json" || fail "existing columns changed by migrations"
same_schema quiet fresh

start_app() {
  local name=$1 tag=$2 mode=$3 role=$4 db=$5 batch=$6 extra=""
  if [ "$tag" = prod ]; then extra="?prepareThreshold=0"; fi
  docker run -d --name "$name" --network apps \
    -e SPRING_PROFILES_ACTIVE=db-runtime-smoke -e SPRING_DATASOURCE_URL="jdbc:postgresql://pg:5432/$db$extra" \
    -e SPRING_DATASOURCE_USERNAME="sairo_${role}_runtime" -e SPRING_DATASOURCE_PASSWORD="isolated-$role" \
    -e SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=10 -e SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE=1 \
    -e SPRING_FLYWAY_ENABLED=false -e REDIS_HOST=redis -e TOSS_API_BASE_URL=http://127.0.0.1:9 \
    -e SPRING_APPLICATION_JSON='{"sairo.integrations.kakao-oauth":"stub","sairo.launch.customer-intake":true}' \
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
start_pair() {
  start_app "$1-member" "$2" MEMBER member "$3" false
  start_app "$1-operator" "$2" OPERATOR operator "$3" true
  healthy "$1-member" "$1-operator"
}
begin_requests() {
  python3 "$here/traffic.py" "$(address "$2-member")" "$(address "$2-operator")" "$out/$1.calls" &
  requests=$!
}
end_requests() { kill -TERM "$requests"; wait "$requests" || true; }
causes() {
  docker logs pg > "$out/pg.log" 2>&1
  python3 - "$out/pg.log" "$1" "$2" <<'PY'
import json
import re
import sys
from collections import Counter

path, database, calls = sys.argv[1:]
lines = open(path, encoding="utf-8", errors="replace").read().split("\n")
found, other = Counter(), Counter()
for number, line in enumerate(lines):
    parts = line.split("|", 4)
    if len(parts) < 5 or parts[2] != database or "ERROR:" not in parts[4]:
        continue
    text = parts[4].split("ERROR:", 1)[1].strip()
    statement = next((l for l in lines[number + 1:number + 6] if "STATEMENT:" in l and l.split("|")[1] == parts[1]), "")
    target = re.search(r"STATEMENT:\s*(\w+(?: into| from)? \w+)", statement)
    if "cached plan" in text:
        found[(parts[1], target.group(1) if target else "?")] += 1
    else:
        other[(parts[3], text)] += 1
failed = sum(1 for line in open(calls, encoding="utf-8") if not 200 <= json.loads(line)[3] < 300)
print(f"CAUSES {database}: {failed} failed requests, {sum(found.values())} cached plan errors, "
      f"most on one connection and statement {max(found.values(), default=0)}")
for statement, count in Counter(key[1] for key in found.elements()).items():
    print(f"  cached plan {count} x {statement}")
for (user, text), count in other.items():
    print(f"  other {count} x {user} {text}")
PY
}
kept_tables=(billing_ subscription terms_ refund_ promotion_ contract customer_merge_log customer_text_consent privacy_)
attempt() {
  local label=$1 status=0
  python3 "$here/columns.py" save stopped "$out/base.json" "$out/$label.json"
  step "$label" first 169 stopped || status=$?
  python3 "$here/columns.py" compare stopped "$out/$label.json" "${kept_tables[@]}" \
    || fail "money, consent or contract columns changed during $label"
  return "$status"
}
begin_watch() { python3 "$here/watch.py" "$2" "$out/$1.locks" & watching=$!; }
end_watch() { kill -TERM "$watching"; wait "$watching" || fail "lock sampling"; }

echo "== seeded database while the production source answers"
start_pair old prod live
begin_requests live old
sleep 30
python3 "$here/columns.py" save live "$out/base.json" "$out/live-before.json"
begin_watch live live
step live first 169 live || fail "live upgrade"
end_watch
python3 "$here/columns.py" compare live "$out/live-before.json" billing_ subscription terms_ refund_ promotion_ contract \
  customer_merge_log customer_text_consent privacy_ trial_ legal_ app_user office office_membership || fail "money, consent or contract columns changed while requests ran"
sleep 30
end_requests
expect "live state" "$(state live)" "169 0 sairo-split-grants-through=169 0"
python3 "$here/report.py" "live upgrade" "$out/live.calls" "$out/live.steps" "$out/live.locks" "$out/live.log" || fail "requests during the live upgrade"
causes live "$out/live.calls"
same_schema live fresh
echo "== first-step and candidate images on the same database"
start_pair first first live || fail "first-step image did not start"
begin_requests first first
sleep 20
end_requests
python3 "$here/report.py" "first-step image" "$out/first.calls" /dev/null <(echo '{"polls":0,"widest_gap":0,"held":[],"waits":[]}') || fail "requests to the first-step image"
docker logs old-member > "$out/old-member.log" 2>&1
docker rm -f old-member old-operator >/dev/null
step next next 169 live || fail "candidate database step"
grep -qE "No migration necessary|is up to date" "$out/next.log" && pass "candidate applied no migration" || fail "candidate migration count"
expect "state after the candidate" "$(state live)" "169 0 sairo-split-grants-through=169 0"
start_pair next next live || fail "candidate image did not start"
begin_requests next next
sleep 20
end_requests
python3 "$here/report.py" "candidate image" "$out/next.calls" /dev/null <(echo '{"polls":0,"widest_gap":0,"held":[],"waits":[]}') || fail "requests to the candidate image"
docker logs first-member > "$out/first-member.log" 2>&1
docker logs next-member > "$out/next-member.log" 2>&1
docker rm -f first-member first-operator next-member next-operator >/dev/null

echo "== stopped twice by an open transaction, then finished"
docker exec redis redis-cli flushall >/dev/null
start_pair old prod stopped
begin_requests stopped old
begin_watch stopped stopped
sleep 15
hold() {
  (echo "$1"; sleep 900) | docker exec -i -e PGPASSWORD=isolated-member -e PGAPPNAME=holder pg \
    psql -X -qAt -h 127.0.0.1 -U sairo_member_runtime -d stopped >/dev/null 2>&1 &
  sleep 3
  expect "open transaction held" "$(admin stopped -c "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'holder' AND state = 'idle in transaction'")" 1
}
release() { admin stopped -c "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = 'holder'" >/dev/null; sleep 2; }
still_serving() {
  healthy old-member old-operator && pass "old pair answers after $1" || fail "old pair after $1"
  echo "STATE after $1: $(state stopped); pending '$(cat "$WORK/server/pending-split-schema" 2>/dev/null || echo none)'"
}
rm -f "$WORK/server/pending-split-schema"
hold "BEGIN; SELECT count(*) FROM public.property;"
if attempt stop1; then fail "table lock did not stop the migration"; else pass "table lock stopped the migration"; fi
sleep 5
still_serving "the table lock"
release
hold "BEGIN ISOLATION LEVEL REPEATABLE READ; SELECT 1;"
if attempt stop2; then fail "old snapshot did not stop the index build"; else pass "old snapshot stopped the index build"; fi
sleep 5
still_serving "the old snapshot"
release
attempt stop3 || fail "third attempt"
sleep 15
end_requests
end_watch
still_serving "the third attempt"
expect "stopped state" "$(state stopped)" "169 0 sairo-split-grants-through=169 0"
cat "$out"/stop{1,2,3}.steps > "$out/stopped.steps"
python3 "$here/report.py" "stopped upgrade" "$out/stopped.calls" "$out/stopped.steps" "$out/stopped.locks" \
  "$out/stop1.log" "$out/stop2.log" "$out/stop3.log" || fail "requests during the stopped upgrade"
same_schema stopped fresh
causes stopped "$out/stopped.calls"
docker logs pg > "$out/pg.log" 2>&1
grep -cE "still waiting for" "$out/pg.log" | sed 's/^/SERVER_LOCK_WAITS /' || true
echo "== result: ${#failures[@]} failed"
printf 'CHECK_FAIL %s\n' ${failures[@]+"${failures[@]}"}
[ "${#failures[@]}" -eq 0 ]
