#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
scenario=$1 released=$2 candidate=$3
export WORK=$4
A=c5d3b4d84199eb1ed2e3afc37f32a50d40fecb22 M=4b053317ba104830b46d8e101f9ad20a5d9555dc N=${NEXT_SHA:-874be453fed22beaffab32256d6230c9073591a6}
out="$WORK/out" server=/opt/sairo runtime="$released/deploy/db-runtime"
fixed="$here/deploy-c5d3b4d8-setting.sh"
mkdir -p "$out" "$WORK/bin" "$WORK/secrets" "$WORK/cert" "$WORK/server/env" "$WORK/server/public-address" "$server/env"
registry=$(sed -n 's/^ECR_REGISTRY="\(.*\)"$/\1/p' "$released/deploy/deploy.sh")
export REGISTRY="$registry/sairo-be"
touch "$WORK/server/env/"{app,ops,redis}.env
printf '%s\n' "prod $A" "first $M" "next $N" > "$WORK/images"
install -m 755 "$here/docker" "$here/aws" "$here/date" "$here/curl" "$here/stat" "$WORK/bin/"
echo $(( $(/usr/bin/date -d '2027-01-04 00:05:00 +0900' +%s) - $(/usr/bin/date +%s) )) > "$WORK/offset"
export PATH="$WORK/bin:$PATH"
failures=()
lock_end=$(/usr/bin/date -d '2027-01-04 07:00:00 +0900' +%s)
booted="$released/deploy/deploy.sh"
pass() { echo "CHECK_PASS $*"; }
fail() { echo "CHECK_FAIL $*"; failures+=("$*"); }
expect() { if [ "$2" = "$3" ]; then pass "$1: $2"; else fail "$1: $2, expected $3"; fi; }

docker login < /dev/null; docker pull "$REGISTRY:none"
wanted=$(sed -n "s/.*'\(JAVA_RUNTIME_VERSION=[^']*\)'.*/\1/p" "$candidate/deploy/deploy.sh")
digests=""
while read -r name sha; do
  release=$(/usr/bin/docker run --rm --network none --entrypoint cat "$REGISTRY:$sha" /opt/java/openjdk/release)
  expect "$name image: java" "$(grep -E '^(IMPLEMENTOR|JAVA_RUNTIME_VERSION)=' <<<"$release" | sort | tr '\n' ' ')" "IMPLEMENTOR=\"Eclipse Adoptium\" $wanted "
  digest=$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$REGISTRY:$sha")
  expect "$name image: one digest in the form the script reads" "$(grep -cE "^$REGISTRY@sha256:[0-9a-f]{64}$" <<<"$digest")" 1
  digests+="$digest"$'\n'
  echo "  $name labels: $(/usr/bin/docker image inspect --format '{{json .Config.Labels}}' "$REGISTRY:$sha" | jq -c 'with_entries(select(.key | startswith("agency.sairo")))')"
done < "$WORK/images"
expect "different digests" "$(grep . <<<"$digests" | sort -u | wc -l)" 3
echo "  memory available $(awk '/^MemAvailable:/ {print int($2 / 1024)}' /proc/meminfo)MB, disk free $(df -Pm / | awk 'NR == 2 {print $4}')MB"

export ADMIN_WORD=$(openssl rand -hex 24) MIGRATOR_WORD=$(openssl rand -hex 24)
member_password=$(openssl rand -hex 24) operator_password=$(openssl rand -hex 24)
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=pg -keyout "$WORK/cert/server.key" -out "$WORK/cert/server.crt" 2>/dev/null
chmod 755 "$WORK" "$WORK/cert"; chmod 644 "$WORK/cert/server.crt"; chown 70:70 "$WORK/cert/server.key"; chmod 600 "$WORK/cert/server.key"
docker run -d --name pg --network host -e POSTGRES_USER=boundary_admin -e POSTGRES_PASSWORD="$ADMIN_WORD" -v "$WORK/cert:/cert:ro" \
  postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193 \
  -c ssl=on -c ssl_cert_file=/cert/server.crt -c ssl_key_file=/cert/server.key -c max_connections=200 \
  -c log_statement=none -c "log_line_prefix=%m|%p|%d|%u| " >/dev/null
for _ in $(seq 60); do docker exec pg pg_isready -q -h 127.0.0.1 -U boundary_admin && break; sleep 1; done
admin() { local db=$1; shift; docker exec -i -e PGPASSWORD="$ADMIN_WORD" pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d "$db" "$@"; }
admin postgres -v word="$MIGRATOR_WORD" <<'SQL'
CREATE ROLE sairo_owner NOLOGIN;
CREATE ROLE boundary_migrator LOGIN NOINHERIT PASSWORD :'word';
GRANT sairo_owner TO boundary_migrator;
ALTER ROLE boundary_migrator SET role = 'sairo_owner';
SQL
admin postgres -c "CREATE DATABASE live OWNER sairo_owner"
admin live -c "CREATE EXTENSION pgcrypto"
admin live < "$runtime/revoke-public.sql"
docker exec -i -e PGPASSWORD="$ADMIN_WORD" \
  -e SAIRO_MEMBER_VERIFIER="$(SAIRO_SCRAM_PASSWORD=$member_password python3 "$runtime/scram_verifier.py")" \
  -e SAIRO_OPERATOR_VERIFIER="$(SAIRO_SCRAM_PASSWORD=$operator_password python3 "$runtime/scram_verifier.py")" \
  pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_admin -d live < "$runtime/create-runtime-roles.sql"
admin postgres -c "ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35" -c "ALTER ROLE sairo_operator_runtime CONNECTION LIMIT 25"
expect "role of the migration account" "$(docker exec -e PGPASSWORD="$MIGRATOR_WORD" pg psql -X -qAt -h 127.0.0.1 -U boundary_migrator -d live -c "SELECT current_user || ':' || session_user")" "sairo_owner:boundary_migrator"
cp "$candidate/deploy/docker-compose.prod.yml" "$WORK/server/"
status=0
bash "$here/step.sh" "$candidate/deploy/deploy.sh" prod 132 live fresh > "$out/base.log" 2>&1 || status=$?
expect "first migration and grants" "$status" 0
[ "$status" = 0 ] || { tail -40 "$out/base.log"; exit 1; }
for file in seed consent; do admin live < "$here/$file.sql" > "$out/$file.log" 2>&1 || { tail -5 "$out/$file.log"; exit 1; }; done
admin live <<'SQL'
UPDATE public.import_batch SET status = 'COMPLETED', succeeded_count = 80, failed_count = 120, skipped_duplicate_count = 0 WHERE status = 'EXECUTING';
UPDATE public.export_job SET status = 'FAILED', failure_reason = '합성 실패' WHERE status = 'PENDING';
SQL
expect "seeded work that is still open" "$(admin live -c "SELECT (SELECT count(*) FROM public.import_batch WHERE status = 'EXECUTING') || ' ' || (SELECT count(*) FROM public.export_job WHERE status = 'PENDING')
  || ' ' || (SELECT count(*) FROM public.billing_charge_attempt WHERE result = 'PROCESSING') || ' ' || (SELECT count(*) FROM public.refund_request WHERE status = 'PROCESSING')
  || ' ' || (SELECT count(*) FROM public.system_job_run WHERE status = 'RUNNING')")" "0 0 0 0 0"

python3 - "$WORK/secrets" "$member_password" "$operator_password" "$MIGRATOR_WORD" <<'PY'
import hashlib, json, sys
folder, member, operator, migrator = sys.argv[1:]
where = {"host": "172.17.0.1", "port": 5432, "dbname": "live"}
def put(name, body): open(f"{folder}/{name}.json", "w").write(json.dumps(body))
for name, user, word in (("sairo_db_app", "unused_app", "unused"), ("sairo_db_migrator", "boundary_migrator", migrator),
                         ("sairo_db_member-runtime", "sairo_member_runtime", member), ("sairo_db_operator-runtime", "sairo_operator_runtime", operator)):
    put(name, {**where, "username": user, "password": word})
key = lambda name: hashlib.sha256(("synthetic-" + name).encode()).hexdigest()
app = {name: key(name) for name in ("restApiKey", "clientSecret", "hmacSecret", "adminKey", "authTicketSecret", "authRateLimitHmacSecret",
       "authKakaoKeyHmacSecret", "authUnsubscribeSecret", "authKakaoKeyEncryptionSecret", "billingKeyEncryptionSecret", "redisPassword")}
put("sairo_be_app-secrets", {**app, "appId": 1, "mailProvider": "ses", "dbRuntimeSplit": True, "batchEnabled": True,
     "launchMemberSignup": True, "launchOfficeAdmission": True, "launchCustomerIntake": True, "launchCustomerEmailVerification": False,
     "privacySubprocessingConsentEnabled": True, "privacySubprocessingPostGracePolicy": "RESTRICT_NEW_CUSTOMER_DATA_WRITES",
     "privacySubprocessingEffectiveOn": "2026-12-01", "privacySubprocessingGraceEndsOn": "2026-12-15"})
PY

install_compose() {
  python3 - "$1" "$server/docker-compose.prod.yml" <<'PY'
import os, re, sys
text = open(sys.argv[1]).read()
def change(pattern, new):
    global text
    text, count = re.subn(pattern, new, text, flags=re.M)
    assert count == 1, (pattern, count)
change(r"^    driver: awslogs$", "    driver: json-file")
change(r"^      awslogs-region: .*\n", "")
change(r"^      awslogs-group: .*\n", "")
change(r"^    AWS_REGION: ap-northeast-2$", '    AWS_REGION: ap-northeast-2\n    AWS_EC2_METADATA_DISABLED: "true"\n    AWS_ACCESS_KEY_ID: synthetic\n    AWS_SECRET_ACCESS_KEY: synthetic')
if os.environ.get("STORE_WORD"):
    change(r"^    AWS_SECRET_ACCESS_KEY: synthetic$", f'    AWS_SECRET_ACCESS_KEY: {os.environ["STORE_WORD"]}\n    AWS_ENDPOINT_URL_S3: http://172.17.0.1:9000')
redis = re.search(r"^    image: (redis:\S+)$", text, flags=re.M).group(1)
change(r"^    image: clamav/\S+$", f'    image: {redis}\n    entrypoint: ["sleep", "infinity"]')
open(sys.argv[2], "w").write(text)
PY
}
export SAIRO_SSM_RUNTIME_SCHEMA_GUARD=1 SAIRO_TERMS_SOURCE_BASE_URL=https://terms.invalid
systemctl stop nginx 2>/dev/null || true
rm -f /etc/nginx/sites-enabled/default
cat > /etc/nginx/sites-enabled/sairo.conf <<'CONF'
server {
    listen 127.0.0.1:8088;
    location / {
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-Proto https;
        proxy_pass http://$sairo_upstream;
    }
}
CONF
if [[ "$scenario" =~ ^(large_real|large_run|large_stop)$ ]]; then
  export STORE_WORD=$(openssl rand -hex 24)
  mkdir -p "$WORK/store"
  docker run -d --name store --network host -e ROOT_ACCESS_KEY=synthetic -e ROOT_SECRET_KEY="$STORE_WORD" -e VGW_REGION=ap-northeast-2 -v "$WORK/store:/data" \
    versity/versitygw:v1.11.0@sha256:8319a530d08d537426e2f855bae5280709795dc73a3f0c347973ef915d6343c5 --port :9000 posix /data > /dev/null
  sed -i 's/^    listen 127\.0\.0\.1:8088;$/&\n    client_max_body_size 10m;\n    proxy_read_timeout 60s;\n    proxy_send_timeout 60s;/' /etc/nginx/sites-enabled/sairo.conf
  cat /etc/nginx/sites-enabled/sairo.conf
fi
install_compose "$released/deploy/docker-compose.prod.yml"
cut=$(grep -n '^if ! pull_migrate_image "${IMAGE_TAG}"; then$' "$booted" | cut -d: -f1)
{
  head -n $((cut - 1)) "$booted"
  cat <<'BOOT'
mv -f "${ENV_FILE}.next" "${ENV_FILE}"
mv -f "${OPS_ENV_FILE}.next" "${OPS_ENV_FILE}"
echo 132 > "${RUNTIME_SCHEMA_FLOOR_FILE}"
echo "${IMAGE_TAG}" > "${LAST_GOOD_FILE}"
echo "${IMAGE_TAG}" > "${VERIFIED_GOOD_FILE}"
touch "${CONSENT_RULE_MARKER}"
deploy_tag "${IMAGE_TAG}" "${OPS_ALT_SERVICE}"
deploy_tag "${IMAGE_TAG}" "${SLOT_ALT_SERVICE}"
OPS_ROUTE_PORT="${OPS_ALT_PORT}"
render_upstream_conf "${SLOT_ALT_PORT}" > "${NGINX_UPSTREAM_CONF}"
render_route_conf > "${NGINX_ROUTE_CONF}"
chmod 644 "${NGINX_UPSTREAM_CONF}" "${NGINX_ROUTE_CONF}"
nginx -t
systemctl restart nginx
operator_slot_ready "${OPS_ALT_PORT}"
member_slot_ready "${SLOT_ALT_PORT}"
BOOT
} > "$WORK/boot.sh"
bash "$WORK/boot.sh" "$A" > "$out/boot.log" 2>&1 || { tail -60 "$out/boot.log"; docker ps -a; docker logs --tail 60 sairo-api-alt-1 2>&1 || true; exit 1; }
running() { /usr/bin/docker ps --format '{{.Names}}' | grep sairo-api | sort | tr '\n' ' ' | sed 's/ $//'; }
expect "servers before" "$(running)" "sairo-api-alt-1 sairo-api-ops-alt-1"
bash "$here/traffic.sh" > "$out/traffic.log" 2>/dev/null &
traffic=$!
probe() {
  local path
  while :; do
    for path in /api/me /api/ops/me; do
      echo "$(/usr/bin/date +%s.%N) $path $(/usr/bin/curl -s -o /dev/null -w '%{http_code}' -m 5 "http://127.0.0.1:8088$path")"
    done
    sleep 0.1
  done
}
probe > "$out/probe.log" 2>/dev/null &
probing=$!
mark() { echo "$(/usr/bin/date +%s.%N) $*" >> "$out/marks.log"; }
routes() {
  local seen last=""
  while :; do
    seen="$(grep -ohE '127\.0\.0\.1:[0-9]+' /etc/nginx/conf.d/sairo-api-upstream.conf /etc/nginx/conf.d/sairo-api-route.conf 2>/dev/null | cut -d: -f2 | sort -u | tr '\n' ' ' || true)"
    [ "$seen" = "$last" ] || mark "route $seen"
    last=$seen
    sleep 0.2
  done
}
routes &
watcher=$!
/usr/bin/docker events --filter type=container --filter event=start --filter event=kill --filter event=die --format '{{.Time}} {{.Action}} {{.Actor.Attributes.name}}' > "$out/events.log" 2>/dev/null &
events=$!
people=""
save_logs() { local name; kill "$traffic" "$probing" "$watcher" "$events" $people 2>/dev/null || true; cp /var/log/nginx/access.log "$out/nginx-access.log" 2>/dev/null || true; cp /var/log/nginx/error.log "$out/nginx-error.log" 2>/dev/null || true; for name in $(/usr/bin/docker ps -a --format '{{.Names}}' | grep -E 'sairo-api|^pg$'); do /usr/bin/docker logs "$name" > "$out/$name.log" 2>&1 || true; done; }
trap save_logs EXIT
EXPECTED_PROBE=0
migrator() { docker exec -i -e PGPASSWORD="$MIGRATOR_WORD" pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U boundary_migrator -d live "$@"; }
work_now() {
  local hosts="" name
  for name in $(/usr/bin/docker ps --format '{{.Names}}' | grep sairo-api); do hosts="${hosts:+$hosts,}'$(/usr/bin/docker inspect -f '{{.Config.Hostname}}' "$name")'"; done
  (
    for name in sending_payments work_query; do eval "$(sed -n "/^${name}() {\$/,/^}\$/p" "$1")"; done
    work_query "$hosts"
  ) | migrator -f -
}
expect_work() {
  local seen waited=0
  while :; do
    seen=$(work_now "$2")
    [[ "$seen" =~ ^imports:0\;locks:[0-9]+\;charges:0$ ]] && break
    [ "$waited" -ge 180 ] && break
    sleep 3; waited=$((waited + 3))
  done
  echo "  work of every running server after ${waited}s: $seen"
  expect "$1: imports and charges" "$(sed 's/locks:[0-9]*;//' <<<"$seen")" "imports:0;charges:0"
  expect "$1: seeded job lock" "$(migrator -c "SELECT count(*) FROM public.shedlock WHERE name = 'switch-probe' AND lock_until > timezone('utc', now())")" "$EXPECTED_PROBE"
}
open_transactions() {
  local seen
  for _ in $(seq 15); do
    migrator -c "SELECT count(*) FILTER (WHERE a.usename NOT IN (current_user, 'rdsadmin')) || ' ' || count(*) FILTER (WHERE a.usename NOT IN (session_user, 'rdsadmin'))
      FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid WHERE l.locktype = 'virtualxid' AND l.granted AND a.datname = current_database()"
    sleep 1
  done | awk 'NR == 1 || $1 < c {c = $1} NR == 1 || $2 < s {s = $2} {all = all " " $1 "/" $2} END {print c, s > "/dev/stderr"; print "  open transactions by current_user/session_user:" all}' 2> "$out/opened.txt"
  seen=$(cat "$out/opened.txt")
  echo "  fewest by current_user and by session_user: $seen"
  expect "$1: own session counted by current_user, nothing by session_user" "$seen" "1 0"
}
apply() {
  local label=$1 script=$2 tag=$3 want=$4 status=0 started
  shift 4
  expect_work "before $label" "$script"
  started=$SECONDS
  mark "$label start"
  env "$@" bash "$script" "$tag" > "$out/$label.log" 2>&1 || status=$?
  mark "$label end, exit $status"
  echo "STEP $label exit $status after $((SECONDS - started))s"
  grep -E "ACTION REQUIRED|remain after|refusing|waiting for running|hold ended|returning to the recorded|routes every path back|last-good|never became|routes the operator|not finished|left running|Error" "$out/$label.log" | cut -c1-220 || true
  expect "exit code of $label" "$status" "$want"
  if [ "$status" != "$want" ]; then tail -40 "$out/$label.log" | cut -c1-300; fi
  if [ "$status" = 1 ] || [ "$status" = 3 ]; then expect_work "after $label" "$script"; open_transactions "after $label"; fi
}
ready() {
  local seen waited=0
  while :; do
    seen=0
    migrator -f - < "$here/running-work.sql" > "$out/ready.txt" 2> "$out/ready.err" || seen=failed
    [ "$seen" = failed ] || seen=$(python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import running_work; print(*running_work.judge({"Status": "Success", "ResponseCode": 0, "StandardOutputContent": open(sys.argv[2], encoding="utf-8").read()}, sys.argv[3]))' "$here" "$out/ready.txt" "$2")
    [ "$seen" = "0 통과" ] && break
    [ "$waited" -ge 180 ] && break
    sleep 5; waited=$((waited + 5))
  done
  sed 's/^/  /' "$out/ready.txt"
  expect "before $1: conditions read from the database after ${waited}s" "$seen" "0 통과"
}
setting() {
  local label=$1 want=$2 status=0
  shift 2
  bash "$here/unnamed_check.sh" "$@" > "$out/check.txt" 2>&1 || status=$?
  sed 's/^/  /' "$out/check.txt"
  expect "$label: setting check $1" "$status" "$want"
}
setting_pairs() {
  local label=$1 image name same status want
  for image in "$2" "$3"; do
    status=0
    bash "$here/unnamed_check.sh" absent "$image" > "$out/check.txt" 2>&1 || status=$?
    sed 's/^/  /' "$out/check.txt"
    want=$(
      for name in $before $after; do
        same=no
        [[ " $before " == *" $name "* ]] && [ "$image" = "$2" ] && same=yes
        [[ " $after " == *" $name "* ]] && [ "$image" = "$3" ] && same=yes
        printf '%s\n' "[setting] $name running=yes setting=absent image_as_expected=$same" \
          "[setting] $name readiness=200" "[setting] $name health with the database=UP"
      done
      echo "[setting] NOT CONFIRMED: member servers 2, operator servers 2, expected absent"
    )
    expect "$label, seen from ${image:0:8}: four servers, each without the setting, ready and with its own image" \
      "$(LC_ALL=C sort "$out/check.txt" | tr '\n' ';')" "$(LC_ALL=C sort <<<"$want" | tr '\n' ';')"
    expect "$label, seen from ${image:0:8}: two pairs are not reported as one" "$status" 5
  done
}
ended() {
  local name
  for name in "$@"; do
    expect "$name ended" "$(/usr/bin/docker inspect -f '{{.State.Status}} {{.State.OOMKilled}}' "$name")" "exited false"
  done
}
requests() {
  local wrong total seen="$out/traffic.log"
  if [ -s "$WORK/reboot.span" ]; then
    seen="$WORK/traffic.counted"
    awk -v from="$(cut -d' ' -f1 "$WORK/reboot.span")" -v to="$(cut -d' ' -f2 "$WORK/reboot.span")" '$1 < from || $1 > to' "$out/traffic.log" > "$seen"
  fi
  total=$(grep -c . "$seen" || true)
  wrong=$(grep -vc ' 401$' "$seen" || true)
  echo "  requests through nginx so far: $total, not answered as expected: $wrong"
  grep -v ' 401$' "$seen" | cut -d' ' -f2- | sort | uniq -c | head -5 || true
  expect "$1: requests not answered as expected" "$wrong" 0
  expect "$1: member requests not answered as expected" "$(grep ' /api/me ' "$seen" | grep -vc ' 401$' || true)" 0
}
serving() {
  local path ports
  ports="$(sed -n 's/^ *server 127\.0\.0\.1:\([0-9]*\) max_fails=0;$/\1/p' /etc/nginx/conf.d/sairo-api-upstream.conf) $(sed -n '/upstream sairo_ops/,/}/s/^ *server 127\.0\.0\.1:\([0-9]*\) max_fails=0;$/\1/p' /etc/nginx/conf.d/sairo-api-route.conf)"
  expect "$1: routed ports" "$ports" "$2"
  for path in /api/me /api/ops/me; do expect "$1: $path" "$(/usr/bin/curl -s -o /dev/null -w '%{http_code}' -m 15 "http://127.0.0.1:8088$path")" 401; done
}
before="sairo-api-1 sairo-api-ops-1" after="sairo-api-alt-1 sairo-api-ops-alt-1" all="sairo-api-1 sairo-api-alt-1 sairo-api-ops-1 sairo-api-ops-alt-1"

state() {
  local file
  echo "== files on the server $1"
  for file in "$server"/* "$server"/.[a-z]*; do
    [ -f "$file" ] || continue
    case "$file" in *tag|*verified|*schema|*pair|*required|*marker) echo "  ${file##*/}: $(head -c 120 "$file" | tr '\n' ' ')" ;; *) echo "  ${file##*/} $(wc -c < "$file") bytes" ;; esac
  done
  find "$server" -mindepth 1 -maxdepth 1 -type d | sed 's/^/  folder /'
  for file in /etc/nginx/conf.d/*.conf; do echo "  ${file##*/} $(sha256sum "$file" | cut -c1-12) $(grep -oE '127\.0\.0\.1:[0-9]+ max_fails=0|route-[0-9a-z-]+' "$file" | tr '\n' ' ')"; done
}
when_logged() { ( for _ in $(seq 6000); do grep -q "$2" "$out/$1.log" 2>/dev/null && break; sleep 0.1; done; "${@:3}" >/dev/null 2>&1; mark "${*:3}" ) & }
gate() { if ! python3 "$here/signed_in.py" gate "$out/signed.jsonl" "$1"; then echo "== result: stopped before the first switch, a real save was refused"; exit 1; fi; }
[[ ! "$scenario" =~ ^(fixed|next_back|large|large_back|large_real|large_run|large_stop|back|three|four)$ ]] || gate 9000001
apply original "$released/deploy/deploy.sh" "$A" 3 WORK_DRAIN_SECONDS=0
expect "servers after the released script" "$(running)" "$all"
/usr/bin/docker stop -t 60 $after > /dev/null
for turn in $(seq 0 20); do [ "$(running)" = "$before" ] && break; sleep 0.5; done
echo "  listed as stopped after $turn short waits"
expect "servers as they run today" "$(running)" "$before"
serving "as it runs today" "8080 8082"
setting "as it runs today" 0 absent "$A"
state "as it runs today"
install_compose "$here/deploy-c5d3b4d8-setting.compose.yml"
preview_one() {
  local file="$WORK/secrets/sairo_be_app-secrets.json"
  jq -c '. + {migrationPreviewSlots: 1}' "$file" > "$file.next" && mv "$file.next" "$file"
  expect "preview slots in the secret" "$(jq -c .migrationPreviewSlots "$file")" 1
}
options() {
  local name kind set taken wanted
  for name in $(running); do
    kind=member wanted=$2
    case "$name" in *-ops-*) kind=operator wanted="-Xmx384m -XX:+ExitOnOutOfMemoryError" ;; esac
    set=$(/usr/bin/docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$name" | sed -n 's/^JAVA_TOOL_OPTIONS=//p')
    taken=$(/usr/bin/docker logs "$name" 2>&1 | sed -n 's/^.*Picked up JAVA_TOOL_OPTIONS: //p' | tail -1)
    expect "java options given to the $kind $name, $1" "$set" "$wanted"
    expect "java options taken by the $kind $name, $1" "${taken%$'\r'}" "$wanted"
  done
}
plain="-Xmx640m -XX:+ExitOnOutOfMemoryError"
retrying="-Xmx${MEMBER_HEAP:-640}m -XX:+ExitOnOutOfMemoryError -XX:+UnlockDiagnosticVMOptions -XX:GCLockerRetryAllocationCount=1000"
memory() {
  while :; do
    echo "$(/usr/bin/date +%H:%M:%S) available=$(awk '/^MemAvailable:/ {print int($2 / 1024)}' /proc/meminfo) $(/usr/bin/docker stats --no-stream --format '{{.Name}}={{.MemUsage}}' 2>/dev/null | grep sairo-api | sed 's, / .*,,' | sort | tr '\n' ' ')"
    sleep 2
  done
}
previews() {
  local name seen=""
  for name in $(running); do
    seen+="$(/usr/bin/docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$name" | sed -n 's/^SAIRO_MIGRATION_PREVIEW_SLOTS=//p' | grep . || echo none) "
  done
  expect "preview slots of the running servers, $1" "$seen" "$2"
}
most=${LARGE_BYTES:-209715200} off="false false 52428800"
secret() { local file="$WORK/secrets/sairo_be_app-secrets.json"; jq -c "$@" "$file" > "$file.next" && mv "$file.next" "$file"; echo "  large files in the secret: $(jq -c '[.migrationPreviewSlots, .migrationSessionsEnabled, .importLargeUploadEnabled, .importLargeUploadMaxBytes]' "$file")"; }
large_on() { secret --argjson most "$most" '. + {migrationSessionsEnabled: true, importLargeUploadEnabled: true, importLargeUploadMaxBytes: $most}'; }
large_off() { secret 'del(.migrationSessionsEnabled, .importLargeUploadEnabled, .importLargeUploadMaxBytes)'; }
switches() {
  local label=$1 wanted=$2 name seen
  shift 2
  for name in "$@"; do
    seen=$(/usr/bin/docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$name" | awk -F= '{v[$1] = $2} END {print v["SAIRO_MIGRATION_SESSIONS_ENABLED"], v["SAIRO_IMPORT_LARGE_UPLOAD_ENABLED"], v["SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES"]}')
    expect "large file switches of $name, $label" "$seen" "$wanted"
  done
}
left() {
  local seen
  if [ -n "${3:-}" ]; then
    { echo "BEGIN;"; echo "$3"; sed -e '/^BEGIN/d' -e 's/^COMMIT;$/ROLLBACK;/' "$here/large-work.sql"; } | admin live -f - > "$out/left.txt" 2> "$out/left.err" || true
  else
    migrator -f - < "$here/large-work.sql" > "$out/left.txt" 2> "$out/left.err" || true
  fi
  sed 's/^/  /' "$out/left.txt" "$out/left.err"
  seen=$(python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import large_work; print(*large_work.judge({"Status": "Success", "ResponseCode": 0, "StandardOutputContent": open(sys.argv[2], encoding="utf-8").read()}))' "$here" "$out/left.txt")
  expect "$1: large_work" "$seen" "$2"
}
large_rows() {
  admin live <<'SQL'
INSERT INTO public.import_session (id, office_id, created_by_membership_id, name, created_at, updated_at) OVERRIDING SYSTEM VALUE VALUES (900001, 1, 1, '큰 파일', now(), now());
INSERT INTO public.import_upload (id, office_id, membership_id, session_id, target_type, file_name, file_size, file_sha256, part_bytes, part_count, status, total_rows, total_files, created_files, created_rows, created_at, updated_at) OVERRIDING SYSTEM VALUE VALUES
  (900001, 1, 1, 900001, 'PROPERTY', '올리는중.csv', 9000000, repeat('a', 64), 3145728, 3, 'UPLOADING', NULL, NULL, 0, 0, now(), now()),
  (900002, 1, 1, 900001, 'CUSTOMER', '큰.csv', 6000000, repeat('b', 64), 3145728, 2, 'COMPLETED', 30000, 2, 2, 30000, now(), now());
INSERT INTO public.import_upload_part (upload_id, part_no, object_key, part_sha256, created_at) VALUES (900001, 0, 'synthetic/part/0', repeat('c', 64), now());
INSERT INTO public.import_batch (id, office_id, uploaded_by_membership_id, source_system, target_type, file_object_key, file_name, row_count, status, session_id) VALUES
  (900001, 1, 1, '합성', 'CUSTOMER', 'synthetic/import/900001.csv', '큰-1.csv', 20000, 'UPLOADED', 900001),
  (900002, 1, 1, '합성', 'CUSTOMER', 'synthetic/import/900002.csv', '큰-2.csv', 10000, 'UPLOADED', 900001);
SQL
}
large_kept() {
  admin live -c "SELECT (SELECT count(*) || ':' || md5(string_agg(t::text, '|' ORDER BY id)) FROM public.import_session t WHERE id = 900001) || ' ' || (SELECT count(*) || ':' || md5(string_agg(t::text, '|' ORDER BY id)) FROM public.import_upload t WHERE session_id = 900001)
    || ' ' || (SELECT count(*) || ':' || md5(string_agg(t::text, '|' ORDER BY part_no)) FROM public.import_upload_part t WHERE upload_id = 900001) || ' ' || (SELECT count(*) || ':' || md5(string_agg(t::text, '|' ORDER BY id)) FROM public.import_batch t WHERE session_id = 900001)"
}
large_same() {
  expect "$1: rows of the large files" "$(large_kept)" "$kept"
  python3 "$here/large_files.py" look "$out/large-$2.json" "$1" "$3" > "$out/large-$2.txt" 2>&1 || echo "CHECK_FAIL large files, $1: not read" >> "$out/large-$2.txt"
  cat "$out/large-$2.txt"; take "$out/large-$2.txt"
}
real() {
  python3 "$here/large_real.py" "$@" > "$out/real-$1-${2##*/}.txt" 2>&1 || echo "  ended with $?" >> "$out/real-$1-${2##*/}.txt"
  cat "$out/real-$1-${2##*/}.txt"; take "$out/real-$1-${2##*/}.txt"
  grep -q '^CHECK_PASS' "$out/real-$1-${2##*/}.txt" && ! grep -q '^Traceback' "$out/real-$1-${2##*/}.txt" || fail "large files for real, $*: stopped before the end"
}
remaining() {
  local seen
  if [ -n "${3:-}" ]; then
    { echo "BEGIN;"; echo "$3"; sed -e '/^BEGIN TRANSACTION/d' -e 's/^COMMIT;$/ROLLBACK;/' "$here/import-left.sql"; } | admin live -f - > "$out/remaining.txt" 2> "$out/remaining.err" || true
  else
    migrator -f - < "$here/import-left.sql" > "$out/remaining.txt" 2> "$out/remaining.err" || true
  fi
  sed 's/^/  /' "$out/remaining.txt" "$out/remaining.err"
  seen=$(python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import import_left; print(*import_left.judge({"Status": "Success", "ResponseCode": 0, "StandardOutputContent": open(sys.argv[2], encoding="utf-8").read()}))' "$here" "$out/remaining.txt")
  echo "  import_left, $1: $seen"
  expect "$1: import_left" "${seen%% *}" "$2"
}
run_state() { admin live -c "SELECT (SELECT count(*) FROM public.import_row_result r JOIN public.import_batch b ON b.id = r.batch_id WHERE b.session_id = s.id) || ' ' || s.status || ' ' || s.run_position || ' ' || coalesce((SELECT string_agg(b.id || ':' || b.run_attempts || ':' || floor(extract(epoch FROM now() - b.run_heartbeat_at)), ',') FROM public.import_batch b WHERE b.session_id = s.id AND b.status = 'EXECUTING'), 'none') FROM public.import_session s ORDER BY s.id DESC LIMIT 1"; }
swap() {
  local label=$1 want=$2 status=0 started=$SECONDS
  mark "$label start"
  bash "$candidate/deploy/deploy.sh" "$N" > "$out/$label.log" 2>&1 || status=$?
  mark "$label end, exit $status"
  swapped=$status
  echo "STEP $label exit $status after $((SECONDS - started))s"
  grep -E "ACTION REQUIRED|remain after|refusing|waiting for running|not finished|left running|Error" "$out/$label.log" | cut -c1-220 || true
  expect "exit code of $label" "$status" "$want"
  [ "$status" = "$want" ] || tail -40 "$out/$label.log" | cut -c1-300
}
must() {
  expect "$1" "$2" "$3"
  [ "$2" = "$3" ] && return
  kill "$sampler" 2>/dev/null || true
  printf 'CHECK_FAIL %s\n' "${failures[@]}"
  echo "== result: ${#failures[@]} failed, stopped at: $1"
  exit 1
}
went_on() {
  local one two
  one=$(run_state); sleep 45; two=$(run_state)
  echo "  $1: $one -> $two"
  expect "$1: the import goes on" "$([ "${two%% *}" -gt "${one%% *}" ] && echo yes || echo no)" yes
  expect "$1: still the first run" "$(cut -d: -f2 <<<"$two")" 1
}
saved_rows() {
  expect "rows named $1 in the table $2, and different names" "$(admin live -c "SELECT count(*) || ' ' || count(DISTINCT name) FROM public.$2 WHERE office_id = 1 AND name LIKE '$1-%'")" "$3 $3"
}
visit() {
  python3 "$here/signed_in.py" visit "$out/signed.jsonl" "$1" > "$out/visit-$1.log" 2>&1 || fail "visit $1 did not finish"
  cat "$out/visit-$1.log"
  while read -r item; do failures+=("${item#CHECK_FAIL }"); done < <(grep '^CHECK_FAIL' "$out/visit-$1.log" || true)
}
if [[ "$scenario" =~ ^(fixed|next_back|large|large_back|back|three|four)$ ]]; then
  gate 9000002
  python3 "$here/signed_in.py" work "$out/signed.jsonl" "$out/signed.json" "$WORK/stop" > "$out/signed.log" 2>&1 &
  people=$!
  for _ in $(seq 60); do [ -e "$out/signed.json.ready" ] && break; kill -0 "$people" 2>/dev/null || break; sleep 1; done
  if [ ! -e "$out/signed.json.ready" ]; then fail "owner and staff login"; cat "$out/signed.log"; cat "$out/signed.jsonl"; exit 1; fi
  pass "owner and staff logged in once"
  mark "signed in"
  sleep 45
  visit original
  if [[ "$scenario" =~ ^(back|three|four)$ ]]; then python3 "$here/signed_in.py" money "$out/money-before.json"; fi
fi

now() { /usr/bin/date +%s.%N; }
routed() { sed -n "s/^ *server 127\.0\.0\.1:\([0-9]*\) max_fails=0;$/\1/p" /etc/nginx/conf.d/sairo-api-upstream.conf; }
named_member() { case "$1" in 8080) echo sairo-api-1 ;; *) echo sairo-api-alt-1 ;; esac; }
readiness() { /usr/bin/curl -s -o /dev/null -w '%{http_code}' -m 5 "http://127.0.0.1:$1/actuator/health/readiness" || true; }
member_answers() { [ "$(/usr/bin/curl -s -o /dev/null -w '%{http_code}' -m 5 http://127.0.0.1:8088/api/me)" = 401 ]; }
start_member() {
  local want=$1 label=$2 status=0 text
  text=$(bash "$here/start_member.sh" "$3" ${4:-} 2>&1) || status=$?
  sed 's/^/  /' <<<"$text"
  expect "$label: start_member.sh" "$status" "$want"
}
stop_member() {
  local how=$1 label=$2 name pid
  for _ in $(seq 9000); do grep -q "${3:-as last-good}" "$out/$label.log" 2>/dev/null && break; sleep 0.1; done
  name=$(named_member "$(routed)")
  if [ "$how" = process ]; then
    pid=$(/usr/bin/docker top "$name" -eo pid,comm | awk '$2 == "java" {print $1}')
    now > "$out/$label.killed"
    kill -9 $pid
  else
    pid=$(/usr/bin/docker kill "$name")
    now > "$out/$label.killed"
  fi
  mark "$how $name $pid killed"
}
died_after_record() {
  local how=$1 label=$2
  shift 2
  stop_member "$how" "$label" &
  apply "$label" "$@" 3
  echo "  the killed server is routed: $(named_member "$(routed)"), state $(/usr/bin/docker inspect -f '{{.State.Status}} restarts={{.RestartCount}} policy={{.HostConfig.RestartPolicy.Name}}' "$(named_member "$(routed)")")"
}
take() { while read -r item; do failures+=("${item#CHECK_FAIL }"); done < <(grep '^CHECK_FAIL' "$1" || true); }
either() {
  local label=$1 script=$2 tag=$3 status=0 started=$SECONDS
  expect_work "before $label" "$script"
  mark "$label start"
  bash "$script" "$tag" > "$out/$label.log" 2>&1 || status=$?
  mark "$label end, exit $status"
  echo "STEP $label exit $status after $((SECONDS - started))s"
  grep -E "ACTION REQUIRED|last-good|not finished|left running|Error|expected" "$out/$label.log" | cut -c1-220 || true
  expect "exit code of $label is 0 or 3" "$([[ "$status" =~ ^[03]$ ]] && echo yes || echo "$status")" yes
  finished=$status
}
cut_database() {
  local label=$1 name pid
  for _ in $(seq 9000); do grep -q "as last-good" "$out/$label.log" 2>/dev/null && break; sleep 0.1; done
  name=$(named_member "$(routed)")
  pid=$(/usr/bin/docker inspect -f '{{.State.Pid}}' "$name")
  if nsenter -t "$pid" -n iptables -I OUTPUT -p tcp --dport 5432 -j REJECT --reject-with tcp-reset 2> "$out/$label.cut"; then mark "$name lost its database"; else mark "$name could not be cut"; fi
  now > "$out/$label.killed"
  [ -z "${2:-}" ] || "$2"
}
watching() {
  python3 -u -c 'import sys; sys.path.insert(0, sys.argv[1]); import watch_member as w; w.BASE = "http://127.0.0.1:8088"; w.watch()' "$here" > "$out/watch.log" 2>&1 &
  people="$people $!"
}
saving() {
  rm -f "$WORK/save-stop" "$WORK/save-stop.ready"
  python3 "$here/signed_in.py" saver "$out/saves.jsonl" "$WORK/save-stop" > "$out/saver.log" 2>&1 &
  saver=$!
  people="$people $saver"
  for _ in $(seq 60); do [ -e "$WORK/save-stop.ready" ] && break; sleep 1; done
  expect "one owner is logged in before the switch" "$([ -e "$WORK/save-stop.ready" ] && echo yes || echo no)" yes
}
saves_of() {
  cp "$out/saves.jsonl" "$WORK/saves-now.jsonl"
  admin live -c "SELECT name FROM public.property WHERE name LIKE 'SV-%'" > "$out/saved-names.txt"
  python3 "$here/signed_in.py" saved "$WORK/saves-now.jsonl" "$out/saved-names.txt" "$1" "$2" "$3" "$(now)" > "$out/saved-$4.log" 2>&1 || echo "CHECK_FAIL $1: saves could not be compared" >> "$out/saved-$4.log"
  cat "$out/saved-$4.log"; take "$out/saved-$4.log"
}
end_saving() { touch "$WORK/save-stop"; wait "$saver" || true; cat "$out/saver.log"; take "$out/saver.log"; expect "the saver ended with its check" "$(grep -c '^CHECK_' "$out/saver.log" || true)" 1; }
told_since() { local seen; for _ in $(seq 1800); do seen=$(tail -n "+$(($1 + 1))" "$out/watch.log" | grep -m1 'start_member.py' || true); [ -n "$seen" ] && { now; return; }; sleep 0.2; done; echo none; }
hand() {
  local label=$1 from
  from=$(wc -l < "$out/watch.log")
  until [ -s "$out/$label.killed" ]; do sleep 0.1; done
  told_since "$from" > "$out/$label.told"
  now > "$out/$label.again"
  mark "start_member.sh for $label"
  if [ -n "${4:-}" ]; then
    start_member 1 "$label, a payment is being sent" "$3" > "$out/$label.hand" 2>&1
    expect "$label: refused for the payment only" "$(grep -c 'PAYING: 1 ' "$out/$label.hand" || true)" 1 >> "$out/$label.hand"
    while [ "$(admin live -c "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'sairo-payment-send-lock'")" != 0 ]; do sleep 1; done
  fi
  start_member "$2" "$label" "$3" >> "$out/$label.hand" 2>&1
  now > "$out/$label.done"
  mark "start_member.sh for $label ended"
}
handled() {
  cat "$out/$1.hand"; take "$out/$1.hand"
  echo "  the member was hurt, +$(python3 -c "a, b, c, d = [float(open(f'$out/$1.{n}').read()) for n in ('killed', 'told', 'again', 'done')]; print(round(b - a, 1), 's told by watch_member, tool ended +', round(d - a, 1), 's')")"
}
end_work() {
sleep 60
touch "$WORK/stop"
status=0
wait "${people%% *}" || status=$?
expect "signed-in work ended" "$status" 0
cat "$out/signed.log"
for kind in customer property; do
  admin live -c "SELECT json_build_object('kind', '$kind', 'id', id, 'name', name, 'memo', memo, 'version', version, 'created', extract(epoch FROM created_at)) FROM public.$kind WHERE name LIKE 'SW-%' ORDER BY id"
done > "$out/stored.jsonl"
awk '$2 != "start" || $3 ~ /sairo-api/ {print}' "$out/events.log" | grep sairo-api >> "$out/marks.log" || true
python3 "$here/signed_in.py" compare "$out/signed.jsonl" "$out/stored.jsonl" "$out/signed.json" "$out/marks.log" > "$out/compare.log" 2>&1 || fail "comparison did not finish"
cat "$out/compare.log"
while read -r item; do failures+=("${item#CHECK_FAIL }"); done < <(grep '^CHECK_FAIL' "$out/compare.log" || true)
}
identity() {
  local name
  for name in $before; do
    /usr/bin/docker inspect -f '{{.Name}} id={{.Id}} image={{.Image}} stop_timeout={{if .Config.StopTimeout}}{{.Config.StopTimeout}}{{else}}none{{end}} restart={{.HostConfig.RestartPolicy.Name}}' "$name"
  done > "$WORK/identity.$1"
  for name in $before; do /usr/bin/docker inspect -f '{{json .Config.Env}}' "$name" > "$WORK/environment.$1.$name"; done
  cut -c1-200 "$WORK/identity.$1" | sed 's/^/  /'
}
placed() {
  local file
  for file in "$server"/* "$server"/.[a-z]* "$server"/env/* /etc/nginx/conf.d/*.conf /etc/nginx/sites-enabled/*; do
    [ -f "$file" ] && echo "$file $(sha256sum "$file" | cut -c1-16)"
  done | sort > "$WORK/placed.$1"
  for file in "$server"/env/*.env; do sed -n 's/=.*//p' "$file" | sort > "$WORK/names.$1.${file##*/}"; cp -p "$file" "$WORK/values.$1.${file##*/}"; done
  echo "  marker $(/usr/bin/curl -s http://127.0.0.1:8099/route)"
}
left_over() {
  local file
  echo "== what differs on the server from before the setting"
  diff "$WORK/placed.before" "$WORK/placed.after" | sed -n 's/^[<>] \([^ ]*\) .*/\1/p' | sort -u | while read -r file; do
    if ! grep -q "^$file " "$WORK/placed.before"; then echo "  added $file"; elif ! grep -q "^$file " "$WORK/placed.after"; then echo "  gone $file"; else echo "  changed $file"; fi
  done || true
  for file in app.env ops.env; do
    echo "  $file, names with another value: $(diff "$WORK/values.before.$file" "$WORK/values.after.$file" | sed -n 's/^[<>] \([A-Za-z0-9_]*\)=.*/\1/p' | sort -u | tr '\n' ' ')"
  done
  for file in last-good-tag last-good-verified minimum-runtime-schema; do echo "  $file: $(head -c 60 "$server/$file" 2>/dev/null)"; done
}
spare() {
  local want=$1 label=$2 status=0 began=$SECONDS
  bash "$here/stop_spare.sh" "$3" > "$out/spare.txt" 2>&1 || status=$?
  sed 's/^/  /' "$out/spare.txt"
  echo "  $label took $((SECONDS - began))s"
  expect "$label: stop_spare.sh" "$status" "$want"
}
reboot() {
  local others name from to
  echo "== the docker service starts again"
  from=$(now)
  others=$(/usr/bin/docker ps --format '{{.Names}}' | grep -v '^sairo-api' | tr '\n' ' ')
  systemctl restart docker
  for name in $others; do /usr/bin/docker start "$name" > /dev/null; done
  /usr/bin/docker events --filter type=container --filter event=start --filter event=kill --filter event=die --format '{{.Time}} {{.Action}} {{.Actor.Attributes.name}}' >> "$out/events.log" 2>/dev/null &
  for _ in $(seq 240); do member_answers && [ "$(readiness 8080)" = 200 ] && [ "$(readiness 8082)" = 200 ] && break; sleep 1; done
  to=$(now)
  echo "  requests while every container was down: $(awk -v from="$from" -v to="$to" '$1 >= from && $1 <= to && $3 != 401' "$out/traffic.log" | wc -l) without 401 in $(awk -v from="$from" -v to="$to" 'BEGIN {printf "%.1f", to - from}')s"
  echo "$from $to" > "$WORK/reboot.span"
  expect "servers after the docker service started again" "$(running)" "$before"
  setting "after the docker service started again" 0 absent "$A"
  identity reboot
  expect "both servers are the same containers" "$(cmp -s "$WORK/identity.before" "$WORK/identity.reboot" && echo same || echo changed)" same
  for name in $before; do expect "$name: environment after the docker service started again" "$(cmp -s "$WORK/environment.before.$name" "$WORK/environment.reboot.$name" && echo same || echo changed)" same; done
}
resume_ready() {
  local seen waited=$SECONDS
  while :; do
  (
    q() { migrator -f -; }
    q < "$here/running-work.sql"
    eval "$(python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import running_work; print(running_work.after("m-resume"))' "$here")"
  ) > "$out/resume.txt" 2> "$out/resume.err" || true
  seen=$(python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import running_work; print(*running_work.judge({"Status": "Success", "ResponseCode": 0, "StandardOutputContent": open(sys.argv[2], encoding="utf-8").read()}, "m-resume"))' "$here" "$out/resume.txt")
  [ "${2%% *}" = 0 ] && [[ "$seen" =~ ^1\ 멈춤:\ W[0-9]+(,\ W[0-9]+)*$ ]] && [ "$((SECONDS - waited))" -lt 300 ] || break
  echo "  $seen, read again after 10s"
  sleep 10
  done
  grep -E '^(W7|W8|resume|file)' "$out/resume.txt" | sed 's/^/  /'; sed 's/^/  /' "$out/resume.err"
  if [ "${2%% *}" = 1 ] && [[ "$seen" =~ ^1\ 멈춤:\ ((W[0-9]+,\ )+) ]]; then
    echo "  also stopped by running work: ${BASH_REMATCH[1]}"
    seen="1 멈춤: ${seen#"${BASH_REMATCH[0]}"}"
  fi
  expect "$1: running_work m-resume" "$seen" "$2"
}
work_says() {
  local seen
  migrator -f - < "$here/running-work.sql" > "$out/says.txt" 2>&1 || true
  seen=$(python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import running_work; print(*running_work.judge({"Status": "Success", "ResponseCode": 0, "StandardOutputContent": open(sys.argv[2], encoding="utf-8").read()}, sys.argv[3]))' "$here" "$out/says.txt" "$2")
  if [ "${3%% *}" = 1 ] && [ "$seen" != "$3" ] && [[ "$seen" =~ ^1\ 멈춤:\ W[0-9]+(,\ W[0-9]+)*$ ]] && [[ "$seen," == *" ${3##* },"* ]]; then
    echo "  also stopped by running work: $seen"
    seen=$3
  fi
  expect "$1: running_work $2" "$seen" "$3"
}
outage() { python3 "$here/outage.py" "$out/probe.log" "$1" "$(cat "$out/$2.killed")" "${3:-0}" "$(now)"; }
recover() {
  local status=0 label=$1 tries=0 wait_for
  shift
  recover_started=$(now)
  while :; do
    tries=$((tries + 1)) status=0
    recover_sent=$(now)
    bash "$here/route_fix.sh" restore "$@" > "$out/$label.log" 2>&1 || status=$?
    echo "  restore $* try $tries exit $status"
    sed 's/^/    /' "$out/$label.log" | cut -c1-300
    wait_for=$(sed -n 's/.*Wait \([0-9]*\)s, then.*/\1/p' "$out/$label.log")
    [ "$status" = 1 ] && [ -n "$wait_for" ] && [ "$tries" -lt 4 ] || break
    sleep "$wait_for"
  done
  recovered=$status
}
case "$scenario" in route|later|next_back|large|large_real|back|three|four)
  cat > /etc/nginx/sites-enabled/sairo-tls.conf <<CONF
server {
    listen 127.0.0.1:443 ssl;
    server_name api.boundary.invalid;
    ssl_certificate $WORK/cert/server.crt;
    ssl_certificate_key $WORK/cert/server.key;
    location / {
        proxy_set_header Host \$host;
        proxy_set_header X-Forwarded-Proto https;
        proxy_pass http://\$sairo_upstream;
    }
}
CONF
  nginx -t 2>/dev/null && systemctl reload nginx
  sleep 3 ;;
esac
case "$scenario" in crash|settled|started|locked|crossed|resend|route|later|granted|lost|gone|back|three|four)
  expect "restart policy of the running servers" "$(for name in $before; do /usr/bin/docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' "$name"; done | sort -u)" unless-stopped ;;
esac

case "$scenario" in
  crash)
    died_after_record process crash "$fixed" "$A"
    waited=0
    until member_answers || [ "$waited" -ge 240 ]; do sleep 1; waited=$((waited + 1)); done
    sleep 5
    outage "new member process killed, nothing sent" crash
    expect "the member route answers again without a command" "$(member_answers && echo yes || echo no)" yes
    expect "servers after the restart" "$(running)" "$all"
    /usr/bin/docker inspect -f '  {{.Name}} {{.State.Status}} restarts={{.RestartCount}}' $after
    setting "after the restart" 0 original "$A"
    seen=$(readiness 8081)
    echo "  restarted member before sending again: readiness $seen"
    apply crash-again "$fixed" "$A" 0
    expect "the route went through the earlier pair only while the restarted member was not ready" "$(grep -c 'returning to the recorded pair' "$out/crash-again.log" || true)" "$([ "$seen" = 200 ] && echo 0 || echo 1)"
    expect "one member and one operator server after sending again" "$(running | tr ' ' '\n' | grep -cE '^sairo-api-(alt-)?1$') $(running | tr ' ' '\n' | grep -cE '^sairo-api-ops-(alt-)?1$')" "1 1"
    setting "after sending again" 0 again "$A"
    ;;
  settled)
    died_after_record process settled "$fixed" "$A"
    waited=0
    until [ "$(readiness 8081)" = 200 ] || [ "$waited" -ge 240 ]; do sleep 1; waited=$((waited + 1)); done
    expect "the restarted member is ready" "$(readiness 8081)" 200
    echo "  the restarted member was ready $(python3 -c "print(round($(now) - $(cat "$out/settled.killed"), 1))")s after it was killed"
    started=$(now)
    setting "after the restart" 0 original "$A"
    apply settled-again "$fixed" "$A" 0
    expect "the route did not go back to the earlier pair" "$(grep -c 'returning to the recorded pair' "$out/settled-again.log" || true)" 0
    outage "new member process killed, sent again when ready" settled "$started"
    expect "servers after sending again" "$(running)" "$before"
    setting "after sending again" 0 again "$A"
    ;;
  started|locked)
    keeper="$(/usr/bin/docker inspect -f '{{.Config.Hostname}}' sairo-api-1)"
    admin live -c "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by) VALUES ('switch-probe', timezone('utc', now()) + interval '2 hours', timezone('utc', now()), '$keeper')"
    EXPECTED_PROBE=1
    start_member 1 "every server runs" "$A"
    others() { /usr/bin/docker inspect -f '{{.Name}} {{.Id}} {{.State.StartedAt}}' sairo-api-1 sairo-api-ops-1 sairo-api-ops-alt-1; }
    if [ "$scenario" = started ]; then
      stop_member container started "waiting for running imports" &
      (
        until [ -s "$out/started.killed" ]; do sleep 0.1; done
        sleep 5
        others > "$out/others.before"
        {
          start_member 1 "another SHA" "$M"
          cp -p "$server/env/app.env" "$WORK/app.env.kept"
          echo "SAIRO_ADDED_FOR_THE_TEST=1" >> "$server/env/app.env"
          start_member 1 "another environment" "$A"
          cp -p "$WORK/app.env.kept" "$server/env/app.env"
          while [ "$(python3 -c "print($(now) - $(cat "$out/started.killed") < 20)")" = True ]; do sleep 0.2; done
          now > "$out/started.again"
          mark "start_member.sh"
          expect "lines about waiting before the tool, none about stopping" "$(grep -c 'waiting for running imports' "$out/started.log" || true) $(grep -c 'Container sairo-api-.* Stopp' "$out/started.log" || true)" "1 0"
          expect "job of the earlier member server still held" "$(admin live -c "SELECT count(*) FROM public.shedlock WHERE name = 'switch-probe' AND locked_by = '$keeper' AND lock_until > timezone('utc', now())")" 1
          start_member 0 "the exited member" "$A"
        } > "$out/start-member.log" 2>&1
        others > "$out/others.after"
        until [ "$(readiness 8081)" = 200 ]; do sleep 1; done
        mark "started member is ready"
        sleep 10
        admin live -c "DELETE FROM public.shedlock WHERE name = 'switch-probe'"
        mark "job of the earlier member server ended"
      ) &
      apply started "$fixed" "$A" 0
      EXPECTED_PROBE=0
      cat "$out/start-member.log"
      while read -r item; do failures+=("${item#CHECK_FAIL }"); done < <(grep '^CHECK_FAIL' "$out/start-member.log" || true)
      expect "checks of the tool while the member was down" "$(grep -c '^CHECK_PASS' "$out/start-member.log" || true)" 5
      expect "the other servers were not started again by the tool" "$(cmp -s "$out/others.before" "$out/others.after" && echo same || echo changed)" same
      outage "new member stopped while a job kept the script waiting" started "$(cat "$out/started.again")"
      expect "servers after the apply" "$(running)" "$after"
      setting "after the apply" 0 present "$A"
    else
      stop_member process locked "waiting for running imports" &
      apply locked "$fixed" "$A" 3
      outage "new member process killed while a job kept the script waiting" locked
      expect "the member was killed while the script waited for its earlier server" "$(sed -n '/waiting for running imports/,$p' "$out/locked.log" | grep -cE 'remain after [0-9]+s|ACTION REQUIRED: api is left running' || true)" 2
      expect "job of the earlier member server still held at the end" "$(admin live -c "SELECT count(*) FROM public.shedlock WHERE name = 'switch-probe' AND locked_by = '$keeper' AND lock_until > timezone('utc', now())")" 1
      expect "servers after the apply" "$(running)" "sairo-api-1 sairo-api-alt-1 sairo-api-ops-alt-1"
      admin live -c "DELETE FROM public.shedlock WHERE name = 'switch-probe'"
      EXPECTED_PROBE=0
    fi
    echo "  waiting and stopping in order:"
    grep -E "waiting for running|remain after|Container sairo-api-.* Stopp|left running" "$out/$scenario.log" | sed 's/^/    /'
    setting "after the apply" 0 original "$A"
    grep -E "killed|start_member|ready|job of| start$| end, " "$out/marks.log"
    apply sent-again "$fixed" "$A" 0
    setting "after sending again" 0 again "$A"
    ;;
  crossed)
    died_after_record container stopped "$fixed" "$A"
    apply stopped-again "$fixed" "$A" 0
    setting "after sending again" 0 again "$A"
    serving "after sending again" "8081 8082"
    sent=$(grep -c . "$out/traffic.log")
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    apply compatible "$candidate/deploy/deploy.sh" "$M" 0
    expect "servers after the compatible image" "$(running)" "sairo-api-1 sairo-api-ops-alt-1"
    serving "after the compatible image" "8080 8083"
    setting "compatible image" 0 absent "$M"
    ready next n
    apply next "$candidate/deploy/deploy.sh" "$N" 0
    expect "servers after the next image" "$(running)" "sairo-api-alt-1 sairo-api-ops-1"
    serving "after the next image" "8081 8082"
    setting "next image" 0 absent "$N"
    docker logs pg 2>&1 | grep -c 'cached plan must not change result type' > "$out/cached" || true
    expect "cached plan errors" "$(cat "$out/cached")" 0
    echo "  requests from the crossed pair to the end: $(tail -n +$((sent + 1)) "$out/traffic.log" | grep -c . || true)"
    expect "requests not answered as expected from the crossed pair on" "$(tail -n +$((sent + 1)) "$out/traffic.log" | grep -vc ' 401$' || true)" 0
    ;;
  resend)
    died_after_record container stopped "$fixed" "$A"
    started=$(now)
    setting "member is gone" 0 original "$A"
    migrator -f - < "$here/running-work.sql" > /dev/null
    echo "  reading the servers and the database took $(python3 -c "print(round($(now) - $started, 1))")s on the server"
    started=$(now)
    apply stopped-again "$fixed" "$A" 0
    outage "sending again" stopped "$started"
    expect "servers after sending again" "$(running)" "sairo-api-alt-1 sairo-api-ops-1"
    setting "after sending again" 0 again "$A"
    ;;
  route)
    died_after_record container stopped "$fixed" "$A"
    cp "$fixed" "$server/deploy.sh"
    bash "$here/route_fix.sh" check 2>&1 | sed 's/^/    /'
    recover restored 8080 8082 "$A" "$lock_end" "$A" none
    expect "exit code of the route tool" "$recovered" 0
    outage "route tool, from the first try" stopped "$recover_started"
    outage "route tool, from the accepted try" stopped "$recover_sent"
    serving "after the route tool" "8080 8082"
    setting "after the route tool" 0 original "$A"
    apply routed-again "$fixed" "$A" 0
    expect "servers after sending again" "$(running)" "$after"
    setting "after sending again" 0 again "$A"
    ;;
  later)
    apply setting "$fixed" "$A" 0
    serving "after the setting" "8081 8083"
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    died_after_record container compatible "$candidate/deploy/deploy.sh" "$M"
    expect "database version" "$(migrator -c "SELECT max(version::int) FROM public.flyway_schema_history WHERE success")" 169
    cp "$candidate/deploy/deploy.sh" "$server/deploy.sh"
    recover to-original 8081 8083 "$A" "$lock_end" "$M" "$A"
    expect "the route tool refuses the original image on the new database" "$recovered" 1
    ( for _ in $(seq 3000); do grep -q "returning to the recorded pair" "$out/compatible-again.log" 2>/dev/null && break; sleep 0.1; done
      sleep 3; python3 "$here/signed_in.py" visit "$out/signed.jsonl" compatible > "$out/visit-returned.log" 2>&1; mark "visit on the original servers ended" ) &
    visiting=$!
    started=$(now)
    apply compatible-again "$candidate/deploy/deploy.sh" "$M" 0
    outage "compatible image, sending again" compatible "$started"
    wait "$visiting" || true
    echo "  the original servers on the new database while the route was back:"
    cat "$out/visit-returned.log"
    while read -r item; do failures+=("${item#CHECK_FAIL }"); done < <(grep '^CHECK_FAIL' "$out/visit-returned.log" || true)
    grep " route \| visit " "$out/marks.log" | tail -8
    setting "compatible image" 0 absent "$M"
    member=$(routed) operator=$(sed -n '/upstream sairo_ops/,/}/s/^ *server 127\.0\.0\.1:\([0-9]*\) max_fails=0;$/\1/p' /etc/nginx/conf.d/sairo-api-route.conf)
    died_after_record container next "$candidate/deploy/deploy.sh" "$N"
    recover to-compatible "$member" "$operator" "$M" "$lock_end" "$N" "$M"
    expect "the route tool returns to the compatible image" "$recovered" 0
    outage "next image, route tool from the first try" next "$recover_started"
    outage "next image, route tool from the accepted try" next "$recover_sent"
    apply next-again "$candidate/deploy/deploy.sh" "$N" 0
    setting "next image" 0 absent "$N"
    ;;
  back|three|four)
    watching
    cp "$released/deploy/deploy.sh" "$server/deploy.sh"
    install_compose "$released/deploy/docker-compose.prod.yml"
    echo "== original servers before the setting"
    identity before
    placed before
    setting "original servers before the setting" 0 absent "$A"
    ready setting setting
    cp "$fixed" "$server/deploy.sh"
    install_compose "$here/deploy-c5d3b4d8-setting.compose.yml"
    if [ "$scenario" = back ]; then
      apply setting "$fixed" "$A" 0
      setting "after the setting" 0 present "$A"
      expect "servers after the setting" "$(running)" "$after"
      spare 1 "another SHA" "$M"
      spare 0 "nothing runs outside the route" "$A"
    else
      kept=sairo-api-ops-1
      [ "$scenario" = three ] || kept="$before"
      for name in $kept; do
        probe=switch-probe
        [ "$name" = sairo-api-ops-1 ] || probe=switch-probe-member
        host=$(/usr/bin/docker inspect -f '{{.Config.Hostname}}' "$name")
        admin live -c "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by) VALUES ('$probe', timezone('utc', now()) + interval '2 hours', timezone('utc', now()), '$host')"
      done
      EXPECTED_PROBE=1
      apply setting "$fixed" "$A" 3 WORK_DRAIN_SECONDS=60
      expect "servers after code 3" "$(running)" "$(printf '%s\n' $after $kept | sort | tr '\n' ' ' | sed 's/ $//')"
      serving "after code 3" "8081 8083"
      setting "after code 3" 5 present "$A"
      spare 1 "asked before the return" "$A"
      expect "servers after stop_spare was asked too early" "$(running)" "$(printf '%s\n' $after $kept | sort | tr '\n' ' ' | sed 's/ $//')"
    fi
    sleep 20
    now > "$out/back.killed"
    mark "return start"
    if [ "${PUBLISHED:-}" = next ]; then recover back 8080 8082 "$A" "$lock_end" "$N" "$A"; else recover back 8080 8082 "$A" "$lock_end" "$A" none; fi
    mark "return end"
    expect "the route tool put the original servers back" "$recovered" 0
    echo "  the route tool took $(python3 -c "print(round($(now) - $recover_started, 1), 'from the first try,', round($(now) - $recover_sent, 1), 'from the accepted try')")s"
    serving "after the return" "8080 8082"
    expect "servers after the return" "$(running)" "$all"
    setting "while the servers with the setting still run" 5 absent "$A"
    host=$(/usr/bin/docker inspect -f '{{.Config.Hostname}}' sairo-api-ops-alt-1)
    admin live -c "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by) VALUES ('spare-probe', timezone('utc', now()) + interval '2 hours', timezone('utc', now()), '$host')"
    ( sleep 40; admin live -c "DELETE FROM public.shedlock WHERE name = 'spare-probe'"; mark "job of the server outside the route ended" ) &
    mark "stop_spare start"
    spare 0 "stopping the two servers with the setting" "$A"
    mark "stop_spare end"
    expect "servers after stopping the others" "$(running)" "$before"
    setting "as before the setting" 0 absent "$A"
    options "original servers after the return" "$plain"
    echo "== original servers after the return"
    identity after
    placed after
    expect "container, image, stop timeout and restart policy of both servers" "$(cmp -s "$WORK/identity.before" "$WORK/identity.after" && echo same || echo changed)" same
    for name in $before; do
      expect "$name: names with another value than before" "$(python3 -c 'import json, sys; a, b = (dict(x.split("=", 1) for x in json.load(open(p))) for p in sys.argv[1:]); print(sorted(k for k in {*a, *b} if a.get(k) != b.get(k)) or "none", len(a) > 20)' "$WORK/environment.before.$name" "$WORK/environment.after.$name")" "none True"
    done
    left_over
    echo "  env files that hold the setting: $(grep -l 'prepareThreshold=0' "$server"/env/*.env | tr '\n' ' ')"
    python3 "$here/signed_in.py" money "$out/money-after.json"
    python3 "$here/signed_in.py" same_money "$out/money-before.json" "$out/money-after.json" > "$out/money.txt" 2>&1 || echo "CHECK_FAIL money answers could not be compared" >> "$out/money.txt"
    cat "$out/money.txt"; take "$out/money.txt"
    outage "the whole return" back
    end_work
    expect "alarms of watch_member" "$(grep -c '회원 장애' "$out/watch.log" || true)" 0
    requests "return"
    if [ "$scenario" = back ]; then reboot; else admin live -c "DELETE FROM public.shedlock WHERE name LIKE 'switch-probe%'"; EXPECTED_PROBE=0; fi
    if [ "$scenario" != back ]; then
      now > "$WORK/hurt"
      docker stop -t 5 sairo-api-1 > /dev/null
      start_member 0 "the returned member server had stopped" "$A"
      echo "$(cat "$WORK/hurt") $(now)" > "$WORK/reboot.span"
      echo "  stopped on purpose and back: $(cat "$WORK/reboot.span")"
      sleep 3
      serving "after the returned member was started again" "8080 8082"
      setting "after the returned member was started again" 0 absent "$A"
      expect "environment of the member that was started again" "$(/usr/bin/docker inspect -f '{{json .Config.Env}}' sairo-api-1 | cmp -s - "$WORK/environment.before.sairo-api-1" && echo same || echo changed)" same
    fi
    grep -E "return|stop_spare|route|job of" "$out/marks.log"
    echo "== the next official order from this state"
    start_member 1 "the original server is healthy" "$A" || true
    install_compose "$here/deploy-c5d3b4d8-setting.compose.yml"
    ready setting-next setting
    apply setting-next "$fixed" "$A" 0
    setting "the setting once more" 0 present "$A"
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    apply compatible "$candidate/deploy/deploy.sh" "$M" 0
    setting "compatible image" 0 absent "$M"
    options "compatible image" "$retrying"
    docker logs pg 2>&1 | grep -c 'cached plan must not change result type' > "$out/cached" || true
    expect "cached plan errors" "$(cat "$out/cached")" 0
    ;;
  granted)
    watching
    saving
    apply setting "$fixed" "$A" 0
    setting "after the setting" 0 present "$A"
    previews "with the setting" "none none "
    preview_one
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    resume_ready "before M" "1 멈춤: 이어 보낼 상태가 아님(W7, W8), 배포 스크립트의 이어 하기 조건, 서버의 기록이 V132에서 V169로 가던 같은 M이 아님"
    touch "$WORK/grants-stop"
    now > "$out/compatible.killed"
    apply compatible "$candidate/deploy/deploy.sh" "$M" 1
    grep -E "synthetic|split-apply|stop was not" "$out/compatible.log" | sed 's/^/  /' || true
    rm "$WORK/grants-stop"
    expect "database version, grants through" "$(migrator -c "SELECT max(version::int) || ' ' || substring(obj_description('public.flyway_schema_history'::regclass, 'pg_class') FROM '=([0-9]+)$') FROM public.flyway_schema_history WHERE success")" "169 132"
    expect "servers after the stop between migration and grants" "$(running)" "$after"
    serving "original servers on the new database" "8081 8083"
    setting "original servers on the new database" 0 present "$A"
    previews "original servers after the stop" "none none "
    visit compatible
    work_says "after the stop" m "1 멈춤: W8"
    resume_ready "after the stop" "0 통과. 같은 M을 그대로 다시 보낸다"
    cp -p "$server/pending-split-schema" "$WORK/pending.kept"
    sed -i "s/$M/$N/" "$server/pending-split-schema"
    resume_ready "another image is recorded" "1 멈춤: 서버의 기록이 V132에서 V169로 가던 같은 M이 아님"
    cp -p "$WORK/pending.kept" "$server/pending-split-schema"
    sleep 10
    apply compatible-again "$candidate/deploy/deploy.sh" "$M" 0
    grep -E "resuming" "$out/compatible-again.log" | sed 's/^/  /' || true
    expect "servers after sending M again" "$(running)" "$before"
    serving "compatible image" "8080 8082"
    setting "compatible image" 0 absent "$M"
    previews "compatible image" "1 1 "
    options "compatible image" "$retrying"
    resume_ready "after M" "1 멈춤: 이어 보낼 상태가 아님(W7, W8), 배포 스크립트의 이어 하기 조건, 서버의 기록이 V132에서 V169로 가던 같은 M이 아님"
    ready next n
    visit next
    saves_of "from the stop to M" "$(cat "$out/compatible.killed")" "$(cat "$out/compatible.killed")" granted
    end_saving
    expect "alarms of watch_member" "$(grep -c '회원 장애' "$out/watch.log" || true)" 0
    docker logs pg 2>&1 | grep -c 'cached plan must not change result type' > "$out/cached" || true
    expect "cached plan errors" "$(cat "$out/cached")" 0
    ;;
  lost)
    watching
    saving
    start_member 1 "both servers are healthy" "$A"
    expect "deployment scripts on the server" "$(find "$server" -maxdepth 1 -name deploy.sh | wc -l)" 0
    start_member 0 "check of two healthy servers" "$A" check
    cp "$released/deploy/deploy.sh" "$server/deploy.sh"
    start_member 0 "check with the released script on the server" "$A" check
    cp "$fixed" "$server/deploy.sh"
    cut_database lost &
    hand lost 0 "$A" &
    handed=$!
    either lost "$fixed" "$A"
    wait "$handed" || true
    handled lost
    expect "the earlier member server was stopped while the new one had no database" "$(/usr/bin/docker inspect -f '{{.State.Status}}' sairo-api-1)" exited
    grep -E "lost its|could not be cut|start_member|route| start$| end, " "$out/marks.log"; grep sairo-api "$out/events.log" | tail -12
    sleep 15
    saves_of "new member without its database" "$(cat "$out/lost.killed")" "$(cat "$out/lost.again")" lost
    grep -vE ' 401 200 $' "$out/watch.log" | sed 's/^/  /' || true
    if [ "$finished" = 0 ]; then setting "after the tool" 0 present "$A"; else setting "after the tool" 0 original "$A"; apply lost-again "$fixed" "$A" 0; setting "after sending again" 0 again "$A"; fi
    name=$(named_member "$(routed)")
    docker exec -e PGPASSWORD="$ADMIN_WORD" -e PGAPPNAME=sairo-payment-send-lock pg psql -X -qAt -h 127.0.0.1 -U boundary_admin -d live \
      -c "SELECT pg_advisory_lock_shared(734001)" -c "SELECT pg_sleep(150)" > /dev/null 2>&1 &
    hand hung 0 "$A" paying &
    handed=$!
    sleep 2
    now > "$out/hung.killed"
    kill -STOP $(/usr/bin/docker top "$name" -eo pid,comm | awk '$2 == "java" {print $1}')
    /usr/bin/docker top "$name" -eo pid,comm,stat | sed 's/^/  /'
    mark "$name does not answer any more"
    wait "$handed" || true
    handled hung
    pay() {
      local table
      for table in billing_charge_attempt refund_request system_job_run; do
        admin live -c "SET lock_timeout = '300ms'" -c "INSERT INTO public.$table SELECT * FROM public.$table WHERE false" 2>&1 || true
      done
    }
    revive() {
      for _ in $(seq 900); do [ "$(admin live -c "SELECT count(*) FROM pg_locks WHERE relation = 'public.billing_charge_attempt'::regclass AND mode = 'ShareRowExclusiveLock' AND granted")" = 0 ] || break; sleep 0.1; done
      pay > "$out/revived.pay"
      kill -CONT $1
      mark "$name goes on while the tool holds new payments back"
    }
    for _ in $(seq 120); do member_answers && [ "$(readiness "$(routed)")" = 200 ] && break; sleep 1; done
    stuck=$(/usr/bin/docker top "$name" -eo pid,comm | awk '$2 == "java" {print $1}')
    kept_since=$(/usr/bin/docker inspect -f '{{.State.StartedAt}}' "$name")
    while [ "$(($(/usr/bin/date +%s) - $(/usr/bin/date -d "$kept_since" +%s)))" -lt 130 ]; do sleep 2; done
    kill -STOP $stuck
    mark "$name does not answer again"
    revive "$stuck" &
    revived=$!
    start_member 1 "the member comes back just before the stop" "$A" > "$out/revived.hand" 2>&1
    wait "$revived" || true
    cat "$out/revived.hand"
    expect "it was seen healthy again" "$(grep -c "$name is healthy again with its database" "$out/revived.hand" || true)" 1
    expect "it was not stopped" "$(/usr/bin/docker inspect -f '{{.State.Status}} {{.State.StartedAt}}' "$name")" "running $kept_since"
    cat "$out/revived.pay"
    expect "payments, refunds and jobs could not begin while it was decided" "$(grep -c 'lock timeout' "$out/revived.pay" || true)" 3
    pay > "$out/revived.after"
    expect "they can begin once the tool has let go" "$(wc -c < "$out/revived.after") $(admin live -c "SELECT count(*) FROM pg_locks WHERE mode = 'ShareRowExclusiveLock' AND granted")" "0 0"
    sleep 15
    saves_of "routed member hangs" "$(cat "$out/hung.killed")" "$(cat "$out/hung.again")" hung
    tail -n 30 "$out/watch.log" | sed 's/^/  /'
    end_saving
    ;;
  gone)
    watching
    apply setting "$fixed" "$A" 0
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    saving
    ready compatible m
    cp "$candidate/deploy/deploy.sh" "$server/deploy.sh"
    never() { admin live -c "ALTER ROLE sairo_member_runtime NOLOGIN"; mark "the member account cannot log in"; }
    cut_database gone never &
    hand gone 3 "$M" &
    handed=$!
    either gone "$candidate/deploy/deploy.sh" "$M"
    setting "the member has no database" 5 absent "$M"
    wait "$handed" || true
    handled gone
    echo "  once more at once:"
    bash "$here/start_member.sh" "$M" 2>&1 | sed 's/^/    /' || true
    /usr/bin/docker inspect -f '  {{.Name}} {{.State.Status}} restarts={{.RestartCount}} exit={{.State.ExitCode}}' $all
    for name in /api/ops/me /actuator/health; do echo "  $name $(/usr/bin/curl -s -o /dev/null -w '%{http_code}' -m 15 "http://127.0.0.1:8088$name")"; done
    grep -E "lost its|could not be cut|cannot log|start_member|route| start$| end, " "$out/marks.log"; grep sairo-api "$out/events.log" | tail -20
    saves_of "the database does not come back" "$(cat "$out/gone.killed")" "$(cat "$out/gone.again")" gone
    now > "$out/gone.return"
    admin live -c "ALTER ROLE sairo_member_runtime LOGIN"
    mark "the member account can log in"
    for _ in $(seq 240); do member_answers && [ "$(readiness "$(routed)")" = 200 ] && break; sleep 1; done
    echo "  ready without a command $(python3 -c "print(round($(now) - $(cat "$out/gone.return"), 1))")s after the database took the member again"
    expect "the member is ready by itself after the database is back" "$(readiness "$(routed)")" 200
    sleep 15
    saves_of "until the database came back" "$(cat "$out/gone.killed")" "$(cat "$out/gone.return")" back
    grep -vE ' 401 200 $' "$out/watch.log" | sed 's/^/  /' | head -60 || true
    end_saving
    setting "after the database is back" "$([ "$(running | wc -w)" = 2 ] && echo 0 || echo 5)" absent "$M"
    ;;
  fixed)
    memory > "$out/memory.log" 2>/dev/null &
    sampler=$!
    options "before" "$plain"
    setting "before" 5 present "$A"
    ready setting setting
    apply setting "$fixed" "$A" 0
    expect "servers after" "$(running)" "$after"
    visit setting
    ended $before
    serving "after the setting" "8081 8083"
    setting "after" 0 present "$A"
    setting "after" 0 original "$A"
    expect "servers with the setting" "$(for name in $after; do /usr/bin/docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$name" | grep -c '^SPRING_DATASOURCE_URL=.*prepareThreshold=0'; done | tr '\n' ' ')" "1 1 "
    previews "with the setting" "none none "
    options "with the setting" "$plain"
    preview_one
    setting "after the value was added" 0 present "$A"
    state "before the compatible image"
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    apply compatible "$candidate/deploy/deploy.sh" "$M" 0
    expect "servers after the compatible image" "$(running)" "$before"
    visit compatible
    ended $after
    setting "compatible image" 0 absent "$M"
    previews "compatible image" "1 1 "
    options "compatible image" "$retrying"
    setting "compatible image" 5 present "$A"
    state "before the next image"
    ready next n
    apply next "$candidate/deploy/deploy.sh" "$N" 0
    expect "servers after the next image" "$(running)" "$after"
    visit next
    ended $before
    setting "next image" 0 absent "$N"
    previews "next image" "1 1 "
    options "next image" "$retrying"
    kill "$sampler" || true
    echo "  memory samples $(wc -l < "$out/memory.log"), least available: $(sort -t= -k2,2n "$out/memory.log" | head -1)"
    echo "  four servers at once: $(awk 'gsub(/sairo-api/,"&") == 4' "$out/memory.log" | sort -t= -k2,2n | head -1)"
    docker logs pg 2>&1 | grep -c 'cached plan must not change result type' > "$out/cached" || true
    expect "cached plan errors" "$(cat "$out/cached")" 0
    ;;
  next_back)
    install_compose "$here/deploy-c5d3b4d8-setting.compose.yml"
    ready setting setting
    apply setting "$fixed" "$A" 0
    visit setting
    preview_one
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    apply compatible "$candidate/deploy/deploy.sh" "$M" 0
    expect "servers after the compatible image" "$(running)" "$before"
    visit compatible
    ready next n
    apply next "$candidate/deploy/deploy.sh" "$N" 0
    expect "servers after the next image" "$(running)" "$after"
    visit next
    ended $before
    setting "next image" 0 absent "$N"
    cp "$candidate/deploy/deploy.sh" "$server/deploy.sh"
    sleep 20
    recover quick 8080 8082 "$M" "$lock_end" "$N" "$M"
    expect "the route tool returned to the compatible image" "$recovered" 0
    echo "  the route tool took $(python3 -c "print(round($(now) - $recover_started, 1), 'from the first try,', round($(now) - $recover_sent, 1), 'from the accepted try')")s"
    serving "after the quick return" "8080 8082"
    expect "servers after the quick return" "$(running)" "$all"
    setting_pairs "after the quick return" "$M" "$N"
    options "after the quick return" "$retrying"
    visit returned
    ready after-the-quick-return m
    apply to-compatible "$candidate/deploy/deploy.sh" "$M" 0
    expect "servers after the compatible image was sent again" "$(running)" "$after"
    ended $before
    serving "compatible image, sent again" "8081 8083"
    setting "compatible image, sent again" 0 absent "$M"
    options "compatible image, sent again" "$retrying"
    visit compatible-again
    ready next-again n
    apply next-again "$candidate/deploy/deploy.sh" "$N" 0
    expect "servers after the next image was sent again" "$(running)" "$before"
    visit next-again
    setting "next image again" 0 absent "$N"
    docker logs pg 2>&1 | grep -c 'cached plan must not change result type' > "$out/cached" || true
    expect "cached plan errors" "$(cat "$out/cached")" 0
    ;;
  large_real)
    memory > "$out/memory.log" 2>/dev/null &
    sampler=$!
    bucket=$(/usr/bin/docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' sairo-api-1 | sed -n 's/^SAIRO_STORAGE_BUCKET=//p')
    mkdir -p "$WORK/store/$bucket"
    echo synthetic > "$WORK/probe.txt"
    expect "the storage takes a signed file and refuses an unsigned one" "$(/usr/bin/curl -s -o "$out/store-put.txt" -w '%{http_code}' --aws-sigv4 aws:amz:ap-northeast-2:s3 --user "synthetic:$STORE_WORD" -T "$WORK/probe.txt" "http://127.0.0.1:9000/$bucket/probe.txt") $(/usr/bin/curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:9000/$bucket/probe.txt")" "200 403"
    head -c 600 "$out/store-put.txt"; docker logs store 2>&1 | tail -20
    docker system df -v | sed -n '/^Images/,/^Containers/p' | head -20
    real small released
    install_compose "$here/deploy-c5d3b4d8-setting.compose.yml"
    ready setting setting
    apply setting "$fixed" "$A" 0
    preview_one
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    apply compatible "$candidate/deploy/deploy.sh" "$M" 0
    ready next n
    apply next "$candidate/deploy/deploy.sh" "$N" 0
    large_on
    ready next-on n
    apply next-on "$candidate/deploy/deploy.sh" "$N" 0
    switches "large files on" "true true $most" $(running)
    real small next
    real whole csv
    saved_rows 큰고객 customer 12000
    real whole xlsx
    saved_rows 큰매물 property "${XLSX_ROWS:-12000}"
    left "after both files were saved" "0 남은 일이 없음"
    expect "parts left for finished uploads" "$(admin live -c "SELECT count(*) FROM public.import_upload_part")" 0
    real half "$WORK/half.json"
    cp "$candidate/deploy/deploy.sh" "$server/deploy.sh"
    sleep 20
    recover quick 8081 8083 "$N" "$lock_end" "$N" none
    expect "the route tool went back to the servers without large files" "$recovered" 0
    serving "after the quick return" "8081 8083"
    switches "routed after the quick return" "$off" $after
    real off "$WORK/half.json"
    ready on-again n
    apply on-again "$candidate/deploy/deploy.sh" "$N" 0
    switches "large files on again" "true true $most" $(running)
    real again "$WORK/half.json"
    saved_rows 이어고객 customer 6500
    echo "  kept in the storage: $(find "$WORK/store/$bucket" -type f | wc -l) files, $(du -sm "$WORK/store/$bucket" | cut -f1)MB; by folder: $(cd "$WORK/store/$bucket" && find . -type f | cut -d/ -f2-3 | sort | uniq -c | tr '\n' ' ')"
    docker logs store 2>&1 | grep -oE '(PUT|GET|DELETE|HEAD|POST) .*' | awk '{print $1}' | sort | uniq -c
    kill "$sampler" || true
    echo "  memory samples $(wc -l < "$out/memory.log"), least available: $(sort -t= -k2,2n "$out/memory.log" | head -1)"
    echo "  most memory of a member: $(grep -oE 'sairo-api(-alt)?-1=[0-9.]+[MG]iB' "$out/memory.log" | sed 's/.*=//' | sort -h | tail -1)"
    for name in $(running); do echo "  $name restarts $(/usr/bin/docker inspect -f '{{.RestartCount}}' "$name"), out of memory lines $(docker logs "$name" 2>&1 | grep -c OutOfMemory || true)"; done
    ;;
  large_run|large_stop)
    memory > "$out/memory.log" 2>/dev/null &
    sampler=$!
    mkdir -p "$WORK/store/$(/usr/bin/docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' sairo-api-alt-1 | sed -n 's/^SAIRO_STORAGE_BUCKET=//p')"
    remaining "on V132 with nothing running" 0
    remaining "on V132 with one marked as running" 1 "UPDATE public.import_batch SET status = 'EXECUTING', succeeded_count = NULL, failed_count = NULL, skipped_duplicate_count = NULL WHERE id = (SELECT min(id) FROM public.import_batch WHERE succeeded_count = 80 AND failed_count = 120);"
    expect "a row count is left on V132" "$(grep -cE '^G2 [^|]+\|[1-9]' "$out/remaining.txt" || true)" 1
    preview_one
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    apply compatible "$candidate/deploy/deploy.sh" "$M" 0
    large_on
    ready next-on n
    apply next-on "$candidate/deploy/deploy.sh" "$N" 0
    switches "large files on" "true true $most" $(running)
    old=$(named_member "$(routed)") first=$(running)
    real start "$WORK/long.json"
    must "the import was started" "$([ -s "$WORK/long.json" ] && run_state | cut -d' ' -f2)" RUNNING
    sleep 60
    remaining "while the import runs" 1
    echo "  state: $(run_state)"
    place=$(run_state | cut -d' ' -f3)
    swap during 3
    must "the swap with a running import ended with" "$swapped" 3
    new=$(named_member "$(routed)")
    expect "the route moved to the other member" "$([ "$new" != "$old" ] && echo yes || echo no)" yes
    expect "servers that run after the unfinished swap" "$(running | wc -w)" 4
    went_on "after the unfinished swap"
    expect "the new server took nothing over" "$(docker logs "$new" 2>&1 | grep -c IMPORT_RUN_RESUMED || true)" 0
    remaining "after the unfinished swap" 1
    if [ "$scenario" = large_run ]; then
      swap early 1
      must "the early resend ended with" "$swapped" 1
      expect "the route after the refused resend" "$(named_member "$(routed)")" "$new"
      expect "servers after the refused resend" "$(running | wc -w)" 4
      went_on "after the refused resend"
    fi
    echo "  before the old server ends: $(run_state)"
    expect "the group moved on to later files while the old server ran, from file $place" "$([ "$(run_state | cut -d' ' -f3)" -gt "$place" ] && echo yes || echo no)" yes
    must "servers and the route right before the old server is ended" "$(running | wc -w) $(named_member "$(routed)")" "4 $new"
    must "the server that is ended is not the routed one" "$([ "$old" != "$(named_member "$(routed)")" ] && echo yes || echo no)" yes
    began=$SECONDS
    if [ "$scenario" = large_run ]; then /usr/bin/docker kill "$old"; else /usr/bin/docker stop -t 150 "$old"; fi
    mark "$old ended by $scenario"
    echo "  the old server ended after $((SECONDS - began))s, exit $(/usr/bin/docker inspect -f '{{.State.ExitCode}}' "$old"): $(run_state)"
    began=$SECONDS
    for _ in $(seq 200); do docker logs "$new" 2>&1 | grep -q IMPORT_RUN_RESUMED && break; sleep 2; done
    echo "  taken over after $((SECONDS - began))s: $(run_state)"
    expect "the new server took it over" "$(docker logs "$new" 2>&1 | grep -c IMPORT_RUN_RESUMED || true)" 1
    expect "runs of the file that was taken over" "$(run_state | cut -d: -f2)" 2
    remaining "after the takeover" 1
    docker logs "$old" 2>&1 | grep -E "ERROR|WARN" | tail -15 | cut -c1-300 || true
    real end "$WORK/long.json"
    saved_rows 긴고객 customer "$LONG_ROWS"
    expect "rows with a result, different rows, not saved" "$(admin live -c "SELECT count(*) || ' ' || count(DISTINCT (r.batch_id, r.source_row_number)) || ' ' || count(*) FILTER (WHERE r.result <> 'SUCCEEDED') FROM public.import_row_result r JOIN public.import_batch b ON b.id = r.batch_id JOIN public.import_session s ON s.id = b.session_id")" "$LONG_ROWS $LONG_ROWS 0"
    remaining "at the end" 0
    left "at the end" "0 남은 일이 없음"
    ready last n
    apply last "$candidate/deploy/deploy.sh" "$N" 0
    expect "servers at the end" "$(running | wc -w)" 2
    kill "$sampler" || true
    echo "  least memory available: $(sort -t= -k2,2n "$out/memory.log" | head -1)"
    for name in $(running); do echo "  $name restarts $(/usr/bin/docker inspect -f '{{.RestartCount}}' "$name"), out of memory lines $(docker logs "$name" 2>&1 | grep -c OutOfMemory || true)"; done
    ;;
  large|large_back)
    memory > "$out/memory.log" 2>/dev/null &
    sampler=$!
    install_compose "$here/deploy-c5d3b4d8-setting.compose.yml"
    ready setting setting
    apply setting "$fixed" "$A" 0
    visit setting
    setting "after" 0 present "$A"
    options "with the setting" "$plain"
    preview_one
    install_compose "$candidate/deploy/docker-compose.prod.yml"
    ready compatible m
    apply compatible "$candidate/deploy/deploy.sh" "$M" 0
    visit compatible
    setting "compatible image" 0 absent "$M"
    options "compatible image" "$retrying"
    previews "compatible image" "1 1 "
    switches "compatible image" "$off" $(running)
    ready next n
    apply next "$candidate/deploy/deploy.sh" "$N" 0
    expect "servers after the next image" "$(running)" "$after"
    visit next
    ended $before
    setting "next image" 0 absent "$N"
    options "next image" "$retrying"
    previews "next image" "1 1 "
    switches "next image, large files off" "$off" $(running)
    left "before large files were ever on" "0 남은 일이 없음"
    large_on
    ready next-on n
    apply next-on "$candidate/deploy/deploy.sh" "$N" 0
    expect "servers after large files were turned on" "$(running)" "$before"
    ended $after
    setting "large files on" 0 absent "$N"
    options "large files on" "$retrying"
    previews "large files on" "1 1 "
    switches "large files on" "true true $most" $(running)
    large_rows
    kept=$(large_kept)
    echo "  rows of the large files: $kept"
    left "uploads that are not finished do not stop the order" "0 남은 일이 없음"
    left "a file is being divided" "1 남아 있음: L2" "UPDATE public.import_upload SET status = 'SPLITTING' WHERE id = 900001;"
    left "a group is running" "1 남아 있음: L3" "UPDATE public.import_session SET status = 'RUNNING', run_mode = 'EXECUTE', run_membership_id = 1, run_requested_at = now(), run_batch_ids = '{900001}', run_batch_versions = '{0}' WHERE id = 900001;"
    left "a batch is running" "1 남아 있음: L4" "UPDATE public.import_batch SET status = 'EXECUTING', executed_at = now(), cancellable_until = now() + interval '24 hours' WHERE id = 900001;"
    python3 "$here/large_files.py" look "$out/large-on.json" on "$most" > "$out/large-on.txt" 2>&1 || echo "CHECK_FAIL large files on: not read" >> "$out/large-on.txt"
    cat "$out/large-on.txt"; take "$out/large-on.txt"
    if [ "$scenario" = large ]; then
      cp "$candidate/deploy/deploy.sh" "$server/deploy.sh"
      sleep 20
      recover quick 8081 8083 "$N" "$lock_end" "$N" none
      expect "the route tool went back to the servers without large files" "$recovered" 0
      echo "  the route tool took $(python3 -c "print(round($(now) - $recover_started, 1), 'from the first try,', round($(now) - $recover_sent, 1), 'from the accepted try')")s"
      serving "after the quick return" "8081 8083"
      expect "servers after the quick return" "$(running)" "$all"
      switches "routed after the quick return" "$off" $after
      switches "outside the route after the quick return" "true true $most" $before
      large_same "after the quick return" quick off
      large_off
      left "after the quick return" "0 남은 일이 없음"
      apply next-off "$candidate/deploy/deploy.sh" "$N" 0
      expect "servers after large files were turned off" "$(running)" "$before"
      ended $after
      switches "large files off again" "$off" $(running)
      large_same "turned off" off off
      large_on
      ready on-again n
      apply on-again "$candidate/deploy/deploy.sh" "$N" 0
      switches "large files on again" "true true $most" $(running)
      large_same "turned on again" again "$most"
      python3 "$here/large_files.py" same "$out/large-on.json" "$out/large-again.json" "turned on again" > "$out/large-same.txt" 2>&1 || echo "CHECK_FAIL large files: not compared" >> "$out/large-same.txt"
      cat "$out/large-same.txt"; take "$out/large-same.txt"
    else
      large_off
      left "before the compatible image" "0 남은 일이 없음"
      ready back-to-compatible m
      apply back-to-compatible "$candidate/deploy/deploy.sh" "$M" 0
      expect "servers after the return to the compatible image" "$(running)" "$after"
      ended $before
      setting "returned to the compatible image" 0 absent "$M"
      options "returned to the compatible image" "$retrying"
      previews "returned to the compatible image" "1 1 "
      switches "returned to the compatible image" "$off" $(running)
      large_same "returned to the compatible image" compatible off
      ready next-again n
      apply next-again "$candidate/deploy/deploy.sh" "$N" 0
      switches "next image again" "$off" $(running)
      large_same "next image again" next-again off
    fi
    kill "$sampler" || true
    echo "  memory samples $(wc -l < "$out/memory.log"), least available: $(sort -t= -k2,2n "$out/memory.log" | head -1)"
    echo "  four servers at once: $(awk 'gsub(/sairo-api/,"&") == 4' "$out/memory.log" | sort -t= -k2,2n | head -1)"
    docker logs pg 2>&1 | grep -c 'cached plan must not change result type' > "$out/cached" || true
    expect "cached plan errors" "$(cat "$out/cached")" 0
    ;;
  busy)
    host=$(/usr/bin/docker inspect -f '{{.Config.Hostname}}' sairo-api-ops-1)
    admin live -c "INSERT INTO public.shedlock (name, lock_until, locked_at, locked_by) VALUES ('switch-probe', timezone('utc', now()) + interval '2 hours', timezone('utc', now()), '$host')"
    EXPECTED_PROBE=1
    apply busy "$fixed" "$A" 3 WORK_DRAIN_SECONDS=60
    expect "servers while a job runs" "$(running)" "sairo-api-alt-1 sairo-api-ops-1 sairo-api-ops-alt-1"
    setting "one earlier server runs" 5 present "$A"
    setting "one earlier server runs" 0 original "$A"
    apply still-busy "$fixed" "$A" 1 WORK_DRAIN_SECONDS=60
    expect "servers while the job still runs" "$(running)" "sairo-api-alt-1 sairo-api-ops-1 sairo-api-ops-alt-1"
    serving "after the refusal" "8081 8083"
    setting "one earlier server still runs" 0 original "$A"
    admin live -c "DELETE FROM public.shedlock WHERE name = 'switch-probe'"
    EXPECTED_PROBE=0
    apply quiet "$fixed" "$A" 0
    expect "servers after the job" "$(running)" "$before"
    setting "after the job" 0 again "$A"
    ;;
  failed)
    ( for _ in $(seq 3000); do /usr/bin/docker inspect -f '{{.State.Running}}' sairo-api-ops-alt-1 2>/dev/null | grep -q true && /usr/bin/docker pause sairo-api-ops-alt-1 >/dev/null 2>&1 && break; sleep 0.2; done ) &
    apply operator-not-ready "$fixed" "$A" 1 HEALTH_WAIT_SECONDS=60
    expect "servers after the operator failure" "$(running)" "$before"
    serving "after the operator failure" "8080 8082"
    python3 -m http.server 8081 --bind 127.0.0.1 >/dev/null 2>&1 &
    blocker=$!
    sleep 2
    apply member-not-started "$fixed" "$A" 1
    kill "$blocker"
    expect "servers after the member failure" "$(running)" "$before"
    serving "after the member failure" "8080 8082"
    setting "earlier pair" 0 absent "$A"
    apply retry "$fixed" "$A" 0
    expect "servers after the retry" "$(running)" "$after"
    setting "after the retry" 0 present "$A"
    ;;
  died)
    when_logged operator-died "serves the operator paths" /usr/bin/docker kill sairo-api-ops-alt-1
    apply operator-died "$fixed" "$A" 1
    expect "servers after the new operator died" "$(running)" "$before"
    serving "after the new operator died" "8080 8082"
    setting "earlier pair" 0 absent "$A"
    requests "operator died"
    when_logged member-died "as last-good" /usr/bin/docker kill sairo-api-alt-1
    apply member-died "$fixed" "$A" 3
    expect "servers after the new member died" "$(running)" "sairo-api-1 sairo-api-ops-1 sairo-api-ops-alt-1"
    setting "new member is gone" 5 present "$A"
    setting "new member is gone" 0 original "$A"
    apply repaired "$fixed" "$A" 0
    expect "servers after sending again" "$(running)" "sairo-api-alt-1 sairo-api-ops-1"
    setting "after sending again" 0 again "$A"
    serving "after sending again" "8081 8082"
    ;;
  cut)
    touch "$WORK/cut"
    apply cut "$fixed" "$A" 3
    expect "connections that held the job lock and were ended" "$(cat "$out/ended.txt")" t
    expect "line about the lost lock" "$(grep -c 'job hold ended before' "$out/cut.log")" 1
    expect "servers after the lost lock" "$(running)" "$after"
    setting "after the lost lock" 0 present "$A"
    setting "after the lost lock" 0 original "$A"
    apply cut-again "$fixed" "$A" 0
    expect "servers after sending again" "$(running)" "$before"
    setting "after sending again" 0 again "$A"
    ;;
  *) exit 2 ;;
esac
if [[ "$scenario" =~ ^(crash|settled|started|locked|crossed|resend|route|later|lost|gone)$ ]]; then
  { grep -v ' 401$' "$out/traffic.log" || true; } | cut -d' ' -f2- | sort | uniq -c
elif [ "$scenario" = died ]; then
  echo "  requests after the new member was killed, by answer:"
  cut -d' ' -f2- "$out/traffic.log" | sort | uniq -c
  awk '$3 != 401 {if (!f) f = $1; l = $1} END {print "  not answered as expected for " l - f "s"}' "$out/traffic.log"
else
  requests "$scenario"
fi
if [[ "$scenario" =~ ^(fixed|next_back|large|large_back)$ ]]; then end_work; fi
python3 "$here/member_503.py" "$scenario" "$out/probe.log"
echo "== result: ${#failures[@]} failed"
for item in ${failures[@]+"${failures[@]}"}; do echo "CHECK_FAIL $item"; done
[ "${#failures[@]}" -eq 0 ]
