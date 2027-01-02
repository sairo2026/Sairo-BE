#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
checkout=$1
export WORK=$2
deploy="$checkout/deploy/deploy.sh"
runtime="$checkout/deploy/db-runtime"
out="$WORK/out"
mkdir -p "$WORK"
export CLOCK_FILE="$WORK/clock/offset.bin"
mkdir -p "$out" "$WORK/server/env" "$WORK/bin" "$WORK/server/public-address" "$WORK/cert" "$WORK/clock" "$WORK/provider"
install -m 755 "$here/docker-shim" "$WORK/bin/docker"
export PATH="$WORK/bin:$PATH"
cp "$checkout/deploy/docker-compose.prod.yml" "$WORK/server/"
touch "$WORK/server/env/"{app,ops,redis}.env "$WORK/provider/"{calls,orders.json}
chmod 777 "$WORK/provider" && chmod 666 "$WORK/provider/"*
move_clock() { python3 -c 'import struct, sys; open(sys.argv[1], "r+b").write(struct.pack("<q", int(sys.argv[2])))' "$CLOCK_FILE" "$1"; }
head -c 8 /dev/zero > "$CLOCK_FILE"
failures=()
for name in ADMIN_WORD MIGRATOR_WORD MEMBER_WORD OPERATOR_WORD PERSON_WORD CHARGE_WORD; do
  printf -v "$name" %s "Aa1!$(openssl rand -hex 16)"
  echo "::add-mask::${!name}"
  export "${name?}"
done
pass() { echo "CHECK_PASS $*"; }
fail() { echo "CHECK_FAIL $*"; failures+=("$*"); }
expect() { if [ "$2" = "$3" ]; then pass "$1: $2"; else fail "$1: $2, expected $3"; fi; }
quiet() { grep -v RepositoryConfigurationExtensionSupport || true; }
collect() {
  local name
  for name in $(docker ps -a --format '{{.Names}}'); do docker logs "$name" 2>&1 | quiet > "$out/app-$name.log"; done
  cp "$WORK/provider/calls" "$out/provider.calls"
  if declare -F cycles > /dev/null; then admin live -c "SELECT id || ' ' || at || ' ' || name || ' ' || owner || ' ' || kind FROM audit.lock_event ORDER BY id" > "$out/lock-events.txt" 2>&1 || true; fi
  if declare -F changed > /dev/null; then { changed && contract_choice; } > "$out/changes.txt" 2>&1 || true; fi
}
trap collect EXIT

postgres=postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193
if [ ! -f "$WORK/lib/musl.so" ]; then
  mkdir -p "$WORK/lib"
  gcc -shared -fPIC -O2 -o "$WORK/lib/glibc.so" "$here/clock.c"
  docker run --rm -v "$here:/source:ro" -v "$WORK/lib:/lib-out" "$postgres" \
    sh -c 'apk add --no-cache gcc musl-dev >/dev/null && gcc -shared -fPIC -O2 -o /lib-out/musl.so /source/clock.c'
fi
clocked() { printf '%s\n' -v "$WORK/clock:/clock:ro" -v "$WORK/lib/$1.so:/clock.so:ro" -e LD_PRELOAD=/clock.so; }
mapfile -t musl < <(clocked musl)
mapfile -t glibc < <(clocked glibc)

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=pg -keyout "$WORK/cert/server.key" -out "$WORK/cert/server.crt" 2>/dev/null
sudo chown 70:70 "$WORK/cert/server.key" && sudo chmod 600 "$WORK/cert/server.key"
sudo mkdir -p "$WORK/pgdata" && sudo chown 70:70 "$WORK/pgdata" && sudo chmod 700 "$WORK/pgdata"
docker network create --internal apps >/dev/null
docker run -d --name pg --user 70:70 -p 5432:5432 "${musl[@]}" -e POSTGRES_USER=boundary_admin \
  -e POSTGRES_PASSWORD="$ADMIN_WORD" -v "$WORK/cert:/cert:ro" -v "$WORK/pgdata:/var/lib/postgresql/data" "$postgres" \
  -c ssl=on -c ssl_cert_file=/cert/server.crt -c ssl_key_file=/cert/server.key -c max_connections=200 >/dev/null
docker network connect apps pg
docker run -d --name redis --network apps "${musl[@]}" redis:7-alpine >/dev/null
docker run -d --name provider --network apps -v "$here/provider.py:/provider.py:ro" -v "$WORK/provider:/calls" \
  -v "$WORK/clock:/clock:ro" python:3.13-alpine python /provider.py /calls >/dev/null
address() { docker inspect -f '{{.NetworkSettings.Networks.apps.IPAddress}}' "$1"; }
for _ in $(seq 60); do docker exec pg pg_isready -q -h 127.0.0.1 -U boundary_admin && break; sleep 1; done
docker exec pg pg_isready -h 127.0.0.1 -U boundary_admin || { docker logs pg; exit 1; }
for _ in $(seq 30); do curl -fsS -m 2 "http://$(address provider):8080/ready" >/dev/null 2>&1 && break; sleep 1; done

admin() { local db=$1; shift; docker exec -i -e PGPASSWORD="$ADMIN_WORD" pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d "$db" "$@"; }
state() {
  admin "$1" -c "SELECT (SELECT max(version::int) FROM public.flyway_schema_history WHERE success)
    || ' ' || (SELECT count(*) FROM public.flyway_schema_history WHERE NOT success)
    || ' ' || coalesce(obj_description('public.flyway_schema_history'::regclass, 'pg_class'), 'none')
    || ' ' || (SELECT count(*) FROM pg_index WHERE NOT indisvalid)"
}
step() {
  local label=$1 status=0
  shift
  STEP_LOG="$out/$label.steps" bash "$here/step.sh" "$deploy" "$@" > "$out/$label.log" 2>&1 || status=$?
  grep -E "^\[(deploy|split|rehearsal)\]|ERROR|Successfully applied|No migration necessary|up to date" "$out/$label.log" | cut -c1-300 || true
  echo "STEP $label exit $status"
  return "$status"
}
live_key="live_sk_${CHARGE_WORD:4}"
live_client="live_ck_${CHARGE_WORD:4}"
start() {
  local version=$1 mode=$2 role batch=false
  role=$(tr '[:upper:]' '[:lower:]' <<<"$mode")
  local word=$MEMBER_WORD
  if [ "$mode" = OPERATOR ]; then batch=true word=$OPERATOR_WORD; fi
  docker run -d --name "$version-$role" --network apps "${glibc[@]}" \
    -e SPRING_PROFILES_ACTIVE=db-runtime-smoke -e SPRING_DATASOURCE_URL="jdbc:postgresql://pg:5432/live" \
    -e SPRING_DATASOURCE_USERNAME="sairo_${role}_runtime" -e SPRING_DATASOURCE_PASSWORD="$word" \
    -e SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=10 -e SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE=1 \
    -e SPRING_FLYWAY_ENABLED=false -e REDIS_HOST=redis -e TOSS_API_BASE_URL=http://provider:8080 \
    -e TOSS_LIVE_SECRET_KEY="$live_key" -e TOSS_LIVE_CLIENT_KEY="$live_client" \
    -e TOSS_LIVE_MERCHANT_ID=synthetic-merchant -e TOSS_LIVE_ROUTING_ENABLED=true \
    -e SAIRO_BILLING_CHARGING_STARTED=true -e SAIRO_BILLING_LEGACY_PURCHASE_ENABLED=false \
    -e SAIRO_BILLING_LAUNCH_OFFER_PUBLISHED=true -e SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=false \
    -e SAIRO_BILLING_LAUNCH_PAID_PROMOTION_STATEMENT_VERSION=V2 \
    -e SAIRO_BILLING_REFUND_SUBSCRIPTION_END_ENABLED=true \
    -e SAIRO_BILLING_FLAT_RATE_PAID_CONVERSION_ENABLED=true \
    -e SAIRO_BILLING_RESUBSCRIPTION_OFFICE_IDS=206,210,211 \
    -e SPRING_APPLICATION_JSON='{"sairo.integrations.kakao-oauth":"stub","sairo.launch.customer-intake":true,"sairo.launch.office-admission":true}' \
    -e JAVA_TOOL_OPTIONS=-Xmx512m \
    "sairo-be:$version" "--sairo.db.runtime-mode=$mode" "--sairo.batch.enabled=$batch" \
    "--sairo.batch.lease-period-scan.cron=0 * * * * *" >/dev/null
}
healthy() {
  local name=$1 began_at=$SECONDS
  while [ $((SECONDS - began_at)) -lt 300 ]; do
    if curl -fsS -m 5 "http://$(address "$name"):8080/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; then
      echo "$name is up after $((SECONDS - began_at)) seconds"
      return 0
    fi
    [ "$(docker inspect -f '{{.State.Running}}' "$name")" = true ] || break
    sleep 1
  done
  docker logs "$name" 2>&1 | quiet | tail -60
  return 1
}
offices() { python3 "$here/offices.py" "$@"; }
rows() {
  admin "$1" -c "SELECT s.office_id || ' ' || s.status || ' end=' || to_char(s.current_period_end AT TIME ZONE 'Asia/Seoul', 'YYYY-MM-DD HH24:MI')
      || ' invoices=' || (SELECT string_agg(i.status || ':' || i.amount || ':' || i.price_version, ',' ORDER BY i.id) FROM billing_invoice i WHERE i.office_id = s.office_id)
      || ' attempts=' || (SELECT count(*) FROM billing_charge_attempt a JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.office_id = s.office_id)
      || ' notices=' || (SELECT count(*) FROM system_job_run j WHERE j.office_id = s.office_id AND j.job_name = 'billing-launch-renewal-consent-notice')
      FROM subscription s ORDER BY s.office_id"
}
sent() { grep -c " charge " "$WORK/provider/calls" || true; }
