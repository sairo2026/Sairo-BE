#!/bin/bash
set -u
image=${1:-} mode=${2:-start} fenced=""
dir=/opt/sairo upstream=/etc/nginx/conf.d/sairo-api-upstream.conf
release() {
    [ -n "$fenced" ] || return 0
    exec {to}>&- {from}<&-
    wait "$fenced" 2>/dev/null
    fenced=""
}
keep() { release; echo "[start] nothing was changed: $*"; exit 1; }
[[ "$mode" =~ ^(start|check)$ ]] || keep "only check can follow the SHA"
[[ "$image" =~ ^[0-9a-f]{40}$ ]] || keep "give the full SHA that is being applied"
clock=$(TZ=Asia/Seoul date +%H%M)
[[ "$clock" =~ ^[0-9]{4}$ ]] && [ "$((10#$clock))" -lt 652 ] || keep "only between 00:00 and 06:52 KST"
state() { timeout -k 1 10 docker inspect -f '{{.State.Status}}' "$1" 2>/dev/null || echo unread; }
images() { timeout -k 1 10 docker inspect -f '{{.Config.Image}} {{.Image}}' "$1" 2>/dev/null; }
routed() {
    local marker running
    marker=$(grep -oE '"route-[0-9a-f]{12}-(8080|8081)-(8082|8083)-[0-9]+"' "$upstream" 2>/dev/null | tr -d '"')
    running=$(curl -s --noproxy '*' --max-time 3 http://127.0.0.1:8099/route 2>/dev/null)
    [ -n "$marker" ] && [ "$marker" = "$running" ] && echo "$marker"
}
code() { curl -s --noproxy '*' -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:$1$2" 2>/dev/null; }
healthy() {
    local seen
    [ "$(code "$1" /actuator/health/readiness)" = 200 ] || return 1
    seen=$(curl -s --noproxy '*' -w '\n%{http_code}' --max-time 5 "http://127.0.0.1:$1/actuator/health" 2>/dev/null) || return 1
    [[ "$seen" == *$'\n200' ]] && [ "$(jq -r '.status' <<<"${seen%$'\n200'}" 2>/dev/null)" = UP ]
}
PAYING="SELECT (SELECT count(*) FROM pg_locks l JOIN pg_stat_activity s ON s.pid = l.pid
         WHERE l.locktype = 'advisory' AND l.granted AND l.mode = 'ShareLock' AND s.application_name = 'sairo-payment-send-lock'
           AND (s.state_change IS NULL OR s.state_change >= now() - interval '5 minutes'))
     + (SELECT count(*) FROM public.billing_charge_attempt a WHERE a.result = 'PROCESSING' AND a.attempted_at >= now() - interval '5 minutes')
     + (SELECT count(*) FROM public.refund_request f WHERE f.status = 'PROCESSING' AND f.pg_requested_at >= now() - interval '5 minutes')
     + (SELECT count(*) FROM public.system_job_run j WHERE j.job_name = 'import-support-payment' AND j.status = 'RUNNING' AND j.started_at >= now() - interval '5 minutes');"
DB_CHECK_IMAGE="postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193"
db_split_query() {
  local username="$1" password="$2"
  shift 2
  PGHOST="${DB_HOST}" PGPORT="${DB_PORT}" PGDATABASE="${DB_NAME}" PGUSER="${username}" PGPASSWORD="${password}" \
    PGSSLMODE=require PGCONNECT_TIMEOUT=10 \
    timeout -k 5s "${DB_QUERY_LIMIT_SECONDS:-90}s" docker run --rm -i \
      -e PGHOST -e PGPORT -e PGDATABASE -e PGUSER -e PGPASSWORD -e PGSSLMODE -e PGCONNECT_TIMEOUT \
      "${DB_CHECK_IMAGE}" psql -X -qAt -v ON_ERROR_STOP=1 "$@" -f -
}
account() {
    local app mig
    why="the image that reads the database is missing and could not be pulled"
    timeout -k 1 10 docker image inspect "$DB_CHECK_IMAGE" >/dev/null 2>&1 || timeout -k 5 90 docker pull -q "$DB_CHECK_IMAGE" >/dev/null 2>&1 || return 1
    why="the database account could not be read"
    app=$(AWS_DEFAULT_REGION=ap-northeast-2 timeout -k 1 20 aws secretsmanager get-secret-value --secret-id sairo/db/app --query SecretString --output text 2>/dev/null) \
        && mig=$(AWS_DEFAULT_REGION=ap-northeast-2 timeout -k 1 20 aws secretsmanager get-secret-value --secret-id sairo/db/migrator --query SecretString --output text 2>/dev/null) || return 1
    DB_HOST=$(jq -er .host <<<"$app") && DB_PORT=$(jq -er .port <<<"$app") && DB_NAME=$(jq -er .dbname <<<"$app") \
        && user=$(jq -er .username <<<"$mig") && word=$(jq -er .password <<<"$mig") || return 1
    why="the database did not answer"
}
began() { timeout -k 1 10 docker inspect -f '{{.State.StartedAt}}' "$1" 2>/dev/null; }
route=$(routed) || keep "the running route could not be read or differs from its file"
IFS=- read -r _ short port ops _ <<<"$route"
echo "[start] route $route"
[ "$short" = "${image:0:12}" ] || keep "the route belongs to another image"
case "$port" in 8080) service=api ;; *) service=api-alt ;; esac
case "$ops" in 8082) operator=sairo-api-ops-1 ;; *) operator=sairo-api-ops-alt-1 ;; esac
member=sairo-$service-1
now=$(state "$member")
echo "[start] $member is $now, $operator is $(state "$operator")"
[[ "$now" =~ ^(exited|running)$ ]] || keep "$member is $now, only an exited or a running server is handled"
[ "$(state "$operator")" = running ] || keep "the routed operator server does not run"
wanted=$(images "$member")
[[ "$wanted" =~ ^([^[:space:]]+/sairo-be):$image\ sha256:[0-9a-f]{64}$ ]] || keep "$member has another image"
repository=${BASH_REMATCH[1]}
[ "$wanted" = "$(images "$operator")" ] || keep "the two routed servers have different images"
differing=$(jq -rn --arg service "$service" \
    --slurpfile made <(timeout -k 1 10 docker inspect -f '{{json .Config.Env}}' "$member") \
    --slurpfile base <(timeout -k 1 10 docker image inspect -f '{{json .Config.Env}}' "${wanted#* }") \
    --slurpfile file <(IMAGE_TAG="$image" ECR_REPOSITORY_URI="$repository" timeout -k 2 20 docker compose -f "$dir/docker-compose.prod.yml" --project-directory "$dir" config --format json "$service" 2>/dev/null) '
    def table: map(index("=") as $i | {key: .[:$i], value: .[$i + 1:]}) | from_entries;
    ($file[0].services[$service].environment | map_values(tostring | gsub("\\$\\$"; "$"))) as $now
    | if ($made[0] | length) < 10 or ($now | length) < 10 then error("unread") else . end
    | ($made[0] | table) as $x | (($base[0] // [] | table) + $now) as $y
    | [($x + $y) | keys[] | select($x[.] != $y[.]) | if . == "SPRING_DATASOURCE_URL" and $x[.] == null and $y[.] == "jdbc:postgresql://\($x.DB_HOST):\($x.DB_PORT)/\($x.DB_NAME)?sslmode=require&logServerErrorDetail=false&prepareThreshold=0" then "prepareThreshold" else . end] | if length == 0 then "none" else join(",") end' 2>/dev/null) || differing=unread
[[ "$differing" =~ ^[A-Za-z0-9_.,-]{1,2000}$ ]] || differing=unread
echo "[start] names with another value than the files being applied: ${differing:0:300}"
[ "$differing" != prepareThreshold ] || echo "[start] $member is from before the setting and keeps its own environment"
[[ "$differing" =~ ^(none|prepareThreshold)$ ]] || keep "the environment of $member is not the one being applied"
since=$(began "$member")
if [ "$mode" = check ]; then
    seen="not healthy"; healthy "$port" && seen=healthy
    other="not healthy"; healthy "$ops" && other=healthy
    account && paying=$(DB_QUERY_LIMIT_SECONDS=20 db_split_query "$user" "$word" 2>/dev/null <<<"$PAYING") && [[ "$paying" =~ ^[0-9]+$ ]] || keep "whether a payment is being sent could not be read, $why"
    echo "[start] CHECKED: $member is $now and $seen, $operator is $other, payments being sent $paying. check cannot stop or start a server"
    exit 0
fi
[ "$mode" = start ] || exit 4
hold() {
    coproc FENCE { DB_QUERY_LIMIT_SECONDS=150 db_split_query "$user" "$word" 2>/dev/null; }
    fenced=$FENCE_PID
    exec {from}<&"${FENCE[0]}" {to}>&"${FENCE[1]}"
    eval "exec ${FENCE[1]}>&-"
    { echo "BEGIN; SET LOCAL idle_in_transaction_session_timeout = '120s'; SET LOCAL statement_timeout = '15s'; LOCK TABLE public.billing_charge_attempt, public.refund_request, public.system_job_run IN SHARE ROW EXCLUSIVE MODE NOWAIT; $PAYING" >&"$to"; } 2>/dev/null
    read -r -t 25 paying <&"$from" || paying=unread
}
if [ "$now" = running ]; then
    from=$(date -d "$since" +%s 2>/dev/null) && [ "$from" -gt 1700000000 ] || keep "the start time of $member could not be read"
    watched=$SECONDS tries=0
    while :; do
        if healthy "$port"; then keep "$member is healthy with its database, seen after $((SECONDS - watched))s"; fi
        healthy "$ops" || keep "the operator server is not healthy either, the database or redis may be down and a restart does not repair that"
        tries=$((tries + 1))
        [ "$((SECONDS - watched))" -ge 20 ] && [ "$tries" -ge 4 ] && [ "$(($(/usr/bin/date +%s) - from))" -ge 120 ] && break
        sleep 3
    done
    echo "[start] $member was not healthy in $tries readings over $((SECONDS - watched))s, the operator server was in all of them"
    account || keep "whether a payment is being sent could not be read, $why"
    trap '' PIPE
    asked=$SECONDS
    while :; do
        hold
        [[ "$paying" =~ ^[0-9]+$ ]] && break
        release
        [ "$((SECONDS - asked))" -lt 30 ] || break
        sleep 3
    done
    [[ "$paying" =~ ^[0-9]+$ ]] || keep "new payments could not be held back, run this again"
    [ "$paying" = 0 ] || keep "PAYING: $paying payments or refunds are being sent, run this again until none is left"
fi
[ "$(routed)" = "$route" ] && [ "$(state "$member")" = "$now" ] && [ "$(began "$member")" = "$since" ] || keep "the route or $member changed while it was read"
if [ "$now" = running ]; then
    healthy "$ops" || keep "the operator server is not healthy any more, the database or redis may be down"
    { echo "SELECT 'held';" >&"$to"; } 2>/dev/null
    read -r -t 10 held <&"$from" && [ "$held" = held ] || keep "new payments are not held back any more, run this again"
    if healthy "$port"; then keep "$member is healthy again with its database"; fi
    stopping=$SECONDS held=""
    timeout -k 5 40 docker stop -t 10 "$member" >/dev/null 2>&1
    [ "$(state "$member")" = exited ] || { echo "[start] $member was told to stop and is $(state "$member")"; exit 3; }
    { echo "SELECT 'held';" >&"$to"; } 2>/dev/null
    read -r -t 10 held <&"$from" || held=""
    release
    echo "[start] $member stopped after $((SECONDS - stopping))s with code $(docker inspect -f '{{.State.ExitCode}}' "$member" 2>/dev/null), new payments were held back until then: $([ "$held" = held ] && echo yes || echo "NOT CONFIRMED, read the payments")"
fi
started=$SECONDS answered=""
timeout -k 2 20 docker start "$member" >/dev/null 2>&1 || { echo "[start] $member could not be started, it is $(state "$member")"; exit 3; }
echo "[start] $member was started"
while [ "$((SECONDS - started))" -lt 120 ]; do
    if [ "$(code "$port" /api/me)" = 401 ]; then
        [ -n "$answered" ] || { answered=$((SECONDS - started)); echo "[start] $member answers after ${answered}s, waiting until it is ready with its database"; }
        if healthy "$port"; then echo "[start] READY: $member after $((SECONDS - started))s"; exit 0; fi
    fi
    sleep 1
done
echo "[start] NOT READY: $member is $(state "$member") after 120s, answered=${answered:-no}, restarts $(docker inspect -f '{{.RestartCount}}' "$member" 2>/dev/null)"
exit 3
