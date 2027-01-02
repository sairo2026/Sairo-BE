#!/usr/bin/env bash
set -euo pipefail
MODE=${1:-status} OLD=${2:-}
[[ "$MODE" =~ ^(on|off|status|retired)$ ]] || { echo "[hold] usage: on | off | status | retired <full image SHA>" >&2; exit 1; }
DIR=/opt/sairo
NGINX=/etc/nginx
PROC=/proc
DOMAIN=api.sairo.agency
PORT=8098
MARKER_PORT=8099
WORKER_WAIT=240
CONF=$NGINX/conf.d
HOLD=$CONF/sairo-hold.conf
NEXT=$CONF/.sairo-hold.next
UPSTREAM=$CONF/sairo-api-upstream.conf
ROUTE=$CONF/sairo-api-route.conf
LOCK=$DIR/.sairo-deploy.lock
KEEP=$DIR/nginx-hold
BLOCKED=("POST /api/exports" "POST /api/import-batches" "POST /api/import-batches/0/execute" "POST /api/import-batches/0/retry-failed"
    "POST /api/ops/import-support-requests/0/execute" "POST /api/return-grants/0/export" "POST /api/archive-grants/0/documents/export")
OPEN=("GET /api/me" "GET /api/ops/me" "GET /api/import-batches" "GET /api/exports/0")
changing=no
say() { echo "[hold] $*"; }
refuse() { echo "[hold] refused, nothing was changed: $1" >&2; exit 1; }
clock() { date -u +%s; }
window() { [ $((($(clock) + 32400) % 86400)) -lt "$1" ]; }
nginx_test() { timeout -k 1 20 nginx -t >/dev/null 2>&1; }
nginx_reload() { if command -v systemctl >/dev/null 2>&1; then timeout -k 5 30 systemctl reload nginx; else timeout -k 5 30 nginx -s reload; fi; }
route_map() { sed -n '/^map "\$request_method:\$uri" \$sairo_upstream {$/,/^}$/p' "$ROUTE"; }
render() {
    local map
    map=$(route_map) && [ "$(head -n 1 <<<"$map")" = 'map "$request_method:$uri" $sairo_upstream {' ] && [ "$(tail -n 1 <<<"$map")" = '}' ] \
        && [ "$(grep -c '^map ' <<<"$map")" = 1 ] && grep -qE '^ *default +sairo_api;$' <<<"$map" || return 1
    cat <<EOF
# Temporary, added and removed by hold.sh.
server {
    listen 127.0.0.1:$PORT;
    server_name _;
    access_log off;
    client_max_body_size 0;
    default_type application/json;
    add_header Retry-After 60 always;
    add_header Cache-Control "no-store" always;
    add_header X-Sairo-Hold "$1" always;
EOF
    cat <<'EOF'
    return 503 '{"code":"SERVICE_UNAVAILABLE","message":"서버를 업데이트하는 중이라 가져오기와 내보내기를 잠시 멈췄습니다. 몇 분 뒤 다시 시도해 주세요.","traceId":"$sairo_hold_trace","retryable":true,"retryAfterSeconds":60}';
}
map $request_id $sairo_hold_trace {
    "~^(?<hold_a>.{8})(?<hold_b>.{4})(?<hold_c>.{4})(?<hold_d>.{4})(?<hold_e>.{12})$"  "$hold_a-$hold_b-$hold_c-$hold_d-$hold_e";
    default  "$request_id";
}
EOF
    cat <<EOF
upstream sairo_hold {
    server 127.0.0.1:$PORT max_fails=0;
}
EOF
    head -n 1 <<<"$map"
    cat <<'EOF'
    "~^(?:POST|PUT|PATCH|DELETE):/api/import-batches(?:[;/]|$)"  sairo_hold;
    "~^POST:/api/exports(?:[;/]|$)"  sairo_hold;
    "~^POST:/api/ops/import-support-requests/[^/]+/execute(?:[;/]|$)"  sairo_hold;
    "~^POST:/api/return-grants/[^/]+/export(?:[;/]|$)"  sairo_hold;
    "~^POST:/api/archive-grants/[^/]+/documents/export(?:[;/]|$)"  sairo_hold;
EOF
    tail -n +2 <<<"$map"
}
written() { sed -n 's/^ *add_header X-Sairo-Hold "\(hold-[0-9]\{10\}\)" always;$/\1/p' "$HOLD" 2>/dev/null || true; }
complete() {
    local mark
    mark=$(written) && [ -n "$mark" ] && render "$mark" | cmp -s - "$HOLD"
}
loaded() {
    curl -s -o /dev/null -D - --max-time 3 "http://127.0.0.1:$PORT/" 2>/dev/null | tr -d '\r' | sed -n 's/^[Xx]-[Ss]airo-[Hh]old: *//p' || true
}
ask() {
    local text
    text=$(curl -sk -o /dev/null -D - --max-time 5 --resolve "$DOMAIN:443:127.0.0.1" -X "${1%% *}" -H 'Content-Length: 0' "https://$DOMAIN${1#* }" 2>/dev/null | tr -d '\r' \
        | awk 'NR == 1 {code = $2} tolower($1) == "x-sairo-hold:" {mark = $2} END {print (code == "" ? "000" : code), mark}') || true
    echo "${text% }"
}
each_is() {
    local want=$1 path seen
    shift
    for path in "$@"; do
        seen=$(ask "$path")
        case "$want" in
            closed) [[ "$seen" =~ ^(401|403)$ ]] || { told="$path answered $seen"; return 1; } ;;
            open) [ "$seen" = 401 ] || { told="$path answered $seen, 401 expected"; return 1; } ;;
            *) [ "$seen" = "503 $want" ] || { told="$path answered $seen, 503 $want expected"; return 1; } ;;
        esac
    done
}
held() { each_is "$1" "${BLOCKED[@]}" && each_is open "${OPEN[@]}"; }
free() { [ -z "$(loaded)" ] || { told="nginx still runs a hold"; return 1; }; each_is closed "${BLOCKED[@]}" && each_is open "${OPEN[@]}"; }
steady() {
    local good=0 try
    for try in {1..20}; do
        if "$@"; then good=$((good + 1)); else good=0; fi
        [ "$good" -lt 3 ] || return 0
        sleep 1
    done
    echo "[hold] $told" >&2
    return 1
}
route_matches() {
    local disk running
    disk=$(sed -n 's/^ *return 200 "\(route-[0-9a-z-]*\)";$/\1/p' "$UPSTREAM" 2>/dev/null) || return 1
    running=$(curl -fsS --max-time 3 "http://127.0.0.1:$MARKER_PORT/route" 2>/dev/null) || return 1
    [ -n "$disk" ] && [ "$disk" = "$running" ]
}
old_workers() {
    local all
    all=$(grep -las '^nginx: ' "$PROC"/[0-9]*/cmdline 2>/dev/null) || true
    [ -n "$all" ] || { echo unread; return; }
    { grep -las '^nginx: worker process is shutting down' $all 2>/dev/null || true; } | wc -l | tr -d ' '
}
sums() { find "$NGINX" -type f ! -path '*/ssl/*' ! -name '*.pem' ! -name '*.key' -exec sha256sum {} + | sort -k 2; }
lock() {
    [ -f "$LOCK" ] || refuse "$LOCK is missing"
    exec 9<>"$LOCK"
    flock -n 9 || refuse "a deployment is running"
}
ready() {
    route_matches || refuse "the route files on disk are not the running route, use the route tool first"
    render hold-0000000000 >/dev/null || refuse "the routing rules could not be read from $ROUTE"
}
undo() {
    local code=$?
    trap - EXIT INT TERM HUP
    rm -f "$NEXT"
    [ "$changing" = yes ] || exit "$code"
    echo "[hold] the hold could not be confirmed, removing it" >&2
    rm -f "$HOLD"
    if nginx_test && nginx_reload && steady free; then
        echo "[hold] the hold is removed and the earlier configuration serves" >&2
        exit 3
    fi
    echo "[hold] ACTION REQUIRED: the hold file is removed but nginx is not confirmed, run status" >&2
    exit 2
}
turn_on() {
    local mark stamp waited=0 left
    window 21600 || refuse "turning it on is allowed from 00:00 to 06:00 KST"
    lock
    ready
    mark=$(written)
    if complete && [ "$(loaded)" = "$mark" ] && steady held "$mark"; then
        say "already on since $mark"
        trap undo EXIT
        trap 'exit 1' INT TERM HUP
        changing=yes
    else
        [ -z "$(loaded)" ] || refuse "nginx already runs a hold that is not the file on disk, turn it off first"
        if [ -e "$HOLD" ]; then say "removing a hold file that nginx does not run"; fi
        rm -f "$HOLD" "$NEXT"
        nginx_test || refuse "nginx -t rejects the current files"
        [ -z "$(ss -ltnH "sport = :$PORT")" ] || refuse "port $PORT is in use"
        steady free || refuse "the routes do not answer 401 before the change"
        [ "$(old_workers)" != unread ] || refuse "the nginx workers could not be read"
        stamp=$(clock) mark=hold-$stamp
        umask 077
        mkdir -p "$KEEP"
        tar -czf "$KEEP/$stamp.tar.gz" --exclude=ssl --exclude='*.pem' --exclude='*.key' -C "${NGINX%/*}" "${NGINX##*/}" && sums > "$KEEP/$stamp.sums" || refuse "the backup could not be written"
        render "$mark" > "$NEXT" && chmod 644 "$NEXT" && sync "$NEXT"
        trap undo EXIT
        trap 'exit 1' INT TERM HUP
        changing=yes
        mv -f "$NEXT" "$HOLD"
        nginx_test || { echo "[hold] nginx -t rejects the hold" >&2; exit 3; }
        nginx_reload || { echo "[hold] the reload failed" >&2; exit 3; }
        steady held "$mark" || exit 3
        complete || { echo "[hold] the hold file changed meanwhile" >&2; exit 3; }
        say "backup: $KEEP/$stamp.tar.gz"
    fi
    while :; do
        left=$(old_workers)
        [ "$left" != 0 ] || break
        if [ "$waited" -ge "$WORKER_WAIT" ]; then
            echo "[hold] $left nginx workers of before still pass on earlier requests after ${WORKER_WAIT}s, giving up. Do not start the release" >&2
            exit 3
        fi
        sleep 2
        waited=$((waited + 2))
    done
    changing=no
    trap - EXIT INT TERM HUP
    say "ON and complete ($mark): imports and exports answer 503, no earlier nginx worker is left. Turn it off before 07:00 KST"
}
turn_off() {
    local mark stamp now changed
    window 25200 || refuse "turning it off is allowed from 00:00 to 07:00 KST"
    lock
    route_matches || refuse "the route files on disk are not the running route, use the route tool first"
    mark=$(written) stamp=${mark#hold-}
    rm -f "$NEXT"
    if [ ! -e "$HOLD" ] && steady free; then
        say "already off"
        return
    fi
    mkdir -p "$KEEP"
    if [ -e "$HOLD" ]; then mv -f "$HOLD" "$KEEP/removed.conf"; fi
    if ! nginx_test; then
        echo "[hold] ACTION REQUIRED: the hold file is removed but nginx -t rejects the other files, nginx was not reloaded and still blocks" >&2
        exit 2
    fi
    nginx_reload || echo "[hold] the reload command failed" >&2
    steady free || { echo "[hold] ACTION REQUIRED: the hold file is removed but the routes are not confirmed, run off again" >&2; exit 2; }
    say "OFF: imports and exports are served again"
    if [ -n "$stamp" ] && [ -f "$KEEP/$stamp.sums" ]; then
        now=$(sums)
        changed=$(diff "$KEEP/$stamp.sums" - <<<"$now" | sed -n 's/^[<>] [0-9a-f]*  //p' | sort -u) || true
        if [ -z "$changed" ]; then say "every nginx file is byte for byte the one of before"; else say "files that differ from before (a release rewrites the two sairo-api files):" $changed; fi
    fi
}
show() {
    local mark run file=absent code=0 left
    mark=$(written) run=$(loaded) left=$(old_workers)
    if [ -e "$HOLD" ]; then if complete; then file=complete; else file=BROKEN; fi; fi
    say "file: $file ${mark:-}"
    say "running: ${run:-none}"
    say "nginx workers of an earlier configuration: $left"
    if route_matches; then say "route files name the running route: yes"; else say "route files name the running route: NO"; fi
    if nginx_test; then say "files on disk: accepted by nginx -t"; else say "files on disk: REJECTED by nginx -t"; code=11; fi
    if [ -n "$run" ]; then say "on for $((($(clock) - ${run#hold-}) / 60)) minutes"; fi
    if [ "$file" = absent ] && [ -z "$run" ]; then
        if [ "$code" = 0 ] && free; then say "STATE: OFF"; return; fi
    elif [ "$file" = complete ] && [ "$run" = "$mark" ] && [ "$left" = 0 ] && [ "$code" = 0 ] && held "$mark"; then
        say "STATE: ON, imports and exports are blocked"
        exit 10
    fi
    say "STATE: NOT CLEAR, neither on nor off is confirmed. $told"
    exit 11
}
retired() {
    local ids id name state image bad=0 running=0
    [[ "$OLD" =~ ^[0-9a-f]{40}$ ]] || refuse "give the full SHA of the old image"
    ids=$(timeout -k 1 20 docker ps -aq --no-trunc) || refuse "docker could not be read"
    for id in $ids; do
        IFS='|' read -r name state image < <(timeout -k 1 10 docker inspect -f '{{.Name}}|{{.State.Status}}|{{.Config.Image}}' "$id") || { say "$id could not be read"; bad=1; continue; }
        name=${name#/}
        if [[ "$name" == sairo-* ]] || [[ "$image" == *":$OLD"* ]]; then say "$name $state ${image##*/}"; fi
        case "$state" in exited | dead | created) continue ;; esac
        if [[ "$image" == *":$OLD"* ]]; then
            bad=1
        elif [[ "$name" == sairo-api* ]]; then
            if [[ "$image" =~ :[0-9a-f]{40}$ ]]; then running=$((running + 1)); else say "the image of $name cannot be judged"; bad=1; fi
        fi
    done
    if [ "$bad" = 0 ] && [ "$running" -ge 2 ]; then say "RETIRED: no container of ${OLD:0:8} runs, $running newer servers run"; return; fi
    say "NOT RETIRED: do not turn the hold off as a success"
    exit 5
}
told=""
case "$MODE" in on) turn_on ;; off) turn_off ;; status) show ;; retired) retired ;; esac
