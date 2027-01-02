#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
checkout=$1
export WORK=$2
deploy="$checkout/deploy/deploy.sh"
runtime="$checkout/deploy/db-runtime"
out="$WORK/out"
mkdir -p "$out" "$WORK/server/env" "$WORK/bin" "$WORK/server/public-address" "$WORK/cert" "$WORK/clock" "$WORK/provider"
install -m 755 "$here/docker-shim" "$WORK/bin/docker"
export PATH="$WORK/bin:$PATH"
cp "$checkout/deploy/docker-compose.prod.yml" "$WORK/server/"
touch "$WORK/server/env/"{app,ops,redis}.env "$WORK/provider/calls"
chmod 777 "$WORK/provider" && chmod 666 "$WORK/provider/calls"
echo "+0" > "$WORK/clock/offset"
failures=()
pass() { echo "CHECK_PASS $*"; }
fail() { echo "CHECK_FAIL $*"; failures+=("$*"); }
expect() { if [ "$2" = "$3" ]; then pass "$1: $2"; else fail "$1: $2, expected $3"; fi; }

for tag in prod first next; do
  printf 'FROM sairo-be:%s\nUSER root\nRUN apt-get update -qq && apt-get install -y -qq --no-install-recommends libfaketime >/dev/null && ln -s "$(find /usr/lib -name libfaketimeMT.so.1 | head -1)" /faketime.so\nUSER sairo\n' "$tag" \
    | docker build --quiet -t "sairo-be:$tag-clock" - >/dev/null
  expect "application file of $tag" \
    "$(docker run --rm --entrypoint sha256sum "sairo-be:$tag-clock" /app/app.jar)" \
    "$(docker run --rm --entrypoint sha256sum "sairo-be:$tag" /app/app.jar)"
done
printf 'FROM postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193\nRUN apk add --no-cache libfaketime >/dev/null && ln -s "$(find /usr/lib -name libfaketime.so.1 | head -1)" /faketime.so\n' \
  | docker build --quiet -t pg-clock - >/dev/null
clocked=(-v "$WORK/clock:/clock:ro" -e LD_PRELOAD=/faketime.so -e FAKETIME_TIMESTAMP_FILE=/clock/offset
  -e FAKETIME_CACHE_DURATION=1 -e FAKETIME_DONT_FAKE_MONOTONIC=1 -e DONT_FAKE_MONOTONIC=1 -e FAKETIME_DISABLE_SHM=1)

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=pg -keyout "$WORK/cert/server.key" -out "$WORK/cert/server.crt" 2>/dev/null
sudo chown 70:70 "$WORK/cert/server.key" && sudo chmod 600 "$WORK/cert/server.key"
docker network create --internal apps >/dev/null
docker run -d --name pg --user 70:70 -p 5432:5432 "${clocked[@]}" -e POSTGRES_USER=boundary_admin \
  -e POSTGRES_PASSWORD=isolated-admin -v "$WORK/cert:/cert:ro" pg-clock \
  -c ssl=on -c ssl_cert_file=/cert/server.crt -c ssl_key_file=/cert/server.key -c max_connections=300 >/dev/null
docker network connect apps pg
for version in prod first next; do docker run -d --name "redis-$version" --network apps redis:7-alpine >/dev/null; done
for _ in $(seq 60); do docker exec pg pg_isready -q -h 127.0.0.1 -U boundary_admin && break; sleep 1; done
docker exec pg pg_isready -h 127.0.0.1 -U boundary_admin || { docker logs pg; exit 1; }

admin() { local db=$1; shift; docker exec -i -e PGPASSWORD=isolated-admin pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d "$db" "$@"; }
state() {
  admin "$1" -c "SELECT (SELECT max(version::int) FROM public.flyway_schema_history WHERE success)
    || ' ' || (SELECT count(*) FROM public.flyway_schema_history WHERE NOT success)
    || ' ' || coalesce(obj_description('public.flyway_schema_history'::regclass, 'pg_class'), 'none')
    || ' ' || (SELECT count(*) FROM pg_index WHERE NOT indisvalid)"
}
prepare() {
  admin postgres -c "CREATE DATABASE $1 OWNER boundary_migrator TEMPLATE $2"
  admin "$1" < "$runtime/revoke-public.sql"
  admin "$1" -c "GRANT CONNECT ON DATABASE $1 TO sairo_member_runtime, sairo_operator_runtime"
}
step() {
  local label=$1 status=0
  shift
  STEP_LOG="$out/$label.steps" bash "$here/step.sh" "$deploy" "$@" > "$out/$label.log" 2>&1 || status=$?
  grep -E "^\[(deploy|split|rehearsal)\]|ERROR|Successfully applied|No migration necessary|up to date" "$out/$label.log" | cut -c1-300 || true
  echo "STEP $label exit $status"
  return "$status"
}
admin postgres -c "CREATE ROLE boundary_migrator LOGIN NOINHERIT PASSWORD 'isolated-migrator'"
admin postgres -c "CREATE DATABASE prod OWNER boundary_migrator"
admin prod -c "CREATE EXTENSION pgcrypto"
admin prod < "$runtime/revoke-public.sql"
docker exec -i -e PGPASSWORD=isolated-admin \
  -e SAIRO_MEMBER_VERIFIER="$(SAIRO_SCRAM_PASSWORD=isolated-member python3 "$runtime/scram_verifier.py")" \
  -e SAIRO_OPERATOR_VERIFIER="$(SAIRO_SCRAM_PASSWORD=isolated-operator python3 "$runtime/scram_verifier.py")" \
  pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d prod < "$runtime/create-runtime-roles.sql"
step fresh prod 132 prod fresh
expect "schema of the production source" "$(state prod)" "132 0 sairo-split-grants-through=132 0"
admin prod < "$here/seed.sql"

docker run -d --name provider --network apps -v "$here/provider.py:/provider.py:ro" -v "$WORK/provider:/calls" \
  -v "$WORK/clock:/clock:ro" python:3.13-alpine python /provider.py /calls/calls >/dev/null
address() { docker inspect -f '{{.NetworkSettings.Networks.apps.IPAddress}}' "$1"; }
for _ in $(seq 30); do curl -fsS -m 2 "http://$(address provider):8080/ready" >/dev/null 2>&1 && break; sleep 1; done
live_key="live_sk_"synthetic
live_client="live_ck_"synthetic
start() {
  local version=$1 mode=$2 role batch=false
  role=$(tr '[:upper:]' '[:lower:]' <<<"$mode")
  [ "$mode" = OPERATOR ] && batch=true
  docker run -d --name "$version-$role" --network apps "${clocked[@]}" \
    -e SPRING_PROFILES_ACTIVE=db-runtime-smoke -e SPRING_DATASOURCE_URL="jdbc:postgresql://pg:5432/$version" \
    -e SPRING_DATASOURCE_USERNAME="sairo_${role}_runtime" -e SPRING_DATASOURCE_PASSWORD="isolated-$role" \
    -e SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=10 -e SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE=1 \
    -e SPRING_FLYWAY_ENABLED=false -e REDIS_HOST="redis-$version" -e TOSS_API_BASE_URL=http://provider:8080 \
    -e TOSS_LIVE_SECRET_KEY="$live_key" -e TOSS_LIVE_CLIENT_KEY="$live_client" \
    -e TOSS_LIVE_MERCHANT_ID=synthetic-merchant -e TOSS_LIVE_ROUTING_ENABLED=true \
    -e SAIRO_BILLING_CHARGING_STARTED=true -e SAIRO_BILLING_LEGACY_PURCHASE_ENABLED=false \
    -e SAIRO_BILLING_LAUNCH_OFFER_PUBLISHED=true -e SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=true \
    -e SAIRO_BILLING_LAUNCH_PAID_PROMOTION_STATEMENT_VERSION=V2 \
    -e SAIRO_BILLING_REFUND_SUBSCRIPTION_END_ENABLED=true \
    -e SPRING_APPLICATION_JSON='{"sairo.integrations.kakao-oauth":"stub","sairo.launch.customer-intake":true,"sairo.launch.office-admission":true}' \
    -e JAVA_TOOL_OPTIONS=-Xmx512m \
    "sairo-be:$version-clock" "--sairo.db.runtime-mode=$mode" "--sairo.batch.enabled=$batch" >/dev/null
}
collect() {
  local name
  for name in $(docker ps -a --format '{{.Names}}'); do
    docker logs "$name" 2>&1 | grep -v RepositoryConfigurationExtensionSupport > "$out/app-$name.log" || true
  done
}
trap collect EXIT
healthy() {
  local name=$1 began_at=$SECONDS
  while [ $((SECONDS - began_at)) -lt 600 ]; do
    if curl -fsS -m 5 "http://$(address "$name"):8080/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; then
      echo "$name is up after $((SECONDS - began_at)) seconds"
      return 0
    fi
    [ "$(docker inspect -f '{{.State.Running}}' "$name")" = true ] || break
    sleep 2
  done
  docker logs "$name" 2>&1 | grep -v RepositoryConfigurationExtensionSupport | tail -60
  return 1
}
launch() {
  local version
  for version in "$@"; do
    start "$version" MEMBER
    healthy "$version-member" || exit 1
  done
  for version in "$@"; do
    start "$version" OPERATOR
    healthy "$version-operator" || exit 1
  done
}
clock() {
  local target=$1 offset
  offset=$((target - $(date +%s)))
  echo "+$offset" > "$WORK/clock/offset"
  sleep 3
  began=$(admin postgres -c "SELECT clock_timestamp()")
  local seen
  seen=$(admin postgres -c "SELECT floor(extract(epoch FROM clock_timestamp()))::bigint")
  [ $((seen - target)) -ge 0 ] && [ $((seen - target)) -lt 60 ] || { echo "the clock did not move: $began"; exit 1; }
}
cycle() {
  local version waited=$SECONDS
  for version in "$@"; do
    for _ in $(seq 240); do
      [ -z "$(admin "$version" -c "SELECT 1 FROM shedlock WHERE name = 'billing-cycle' AND locked_at >= '$began' AND lock_until < locked_at + interval '10 minutes'")" ] || continue 2
      sleep 2
    done
    docker logs "$version-operator" 2>&1 | grep -v RepositoryConfigurationExtensionSupport | tail -60
    echo "no billing cycle finished in $version"
    exit 1
  done
  echo "billing cycles finished after $((SECONDS - waited)) seconds"
}
rows() {
  admin "$1" -c "SELECT s.office_id || ' ' || s.status || ' end=' || to_char(s.current_period_end AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI')
      || ' invoices=' || (SELECT string_agg(i.status || ':' || i.amount || ':' || i.price_version, ',' ORDER BY i.id) FROM billing_invoice i WHERE i.office_id = s.office_id)
      || ' attempts=' || (SELECT count(*) FROM billing_charge_attempt a JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.office_id = s.office_id)
      || ' notices=' || (SELECT count(*) FROM system_job_run j WHERE j.office_id = s.office_id AND j.job_name = 'billing-launch-renewal-consent-notice')
      FROM subscription s ORDER BY s.office_id"
}
sent() { grep -c ' charge ' "$WORK/provider/calls" || true; }
