#!/usr/bin/env bash
set -euo pipefail
MODE=${1:-check} MEMBER=${2:-} OPS=${3:-} TAG=${4:-} LOCK_UNTIL=${5:-} RELEASE=${6:-} PREVIOUS=${7:-}
[[ "$MODE" =~ ^(check|restore)$ ]] || exit 1
export AWS_DEFAULT_REGION=ap-northeast-2
DIR=/opt/sairo
CONF=/etc/nginx/conf.d
LOCKS=/proc/locks
UPSTREAM=$CONF/sairo-api-upstream.conf
ROUTE=$CONF/sairo-api-route.conf
LOCK=$DIR/.sairo-deploy.lock
FINAL_END=1798927200
say() { echo "[route] $*"; }
quick() { timeout -k 1 2 "$@"; }
refuse() { echo "[route] refused: $1" >&2; exit; }
answer() {
    local code
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:$1$2") || code=000
    echo "$code"
}
through() {
    local code
    code=$(curl -sk -o /dev/null -w '%{http_code}' --max-time 5 --resolve api.sairo.agency:443:127.0.0.1 "https://api.sairo.agency$1") || code=000
    echo "$code"
}
nginx_state() {
    local text status=0
    text=$(timeout -k 1 10 systemctl is-active nginx 2>/dev/null) || status=$?
    case "$status:$text" in
        0:active) echo running ;;
        3:inactive | 3:failed) echo stopped ;;
        *) echo unknown ;;
    esac
}
marker() {
    local text status=0
    { text=$(curl -fsS --max-time 2 -w '.%{size_download}' http://127.0.0.1:8099/route) || status=$?; } 2>/dev/null
    if [ "$status" != 0 ]; then
        echo none
    elif [[ "$text" =~ ^(route-[0-9a-z-]+)\.([0-9]+)$ ]] && [ "${#BASH_REMATCH[1]}" = "${BASH_REMATCH[2]}" ]; then
        echo "${BASH_REMATCH[1]}"
    else
        echo unreadable
    fi
}
steady_marker() {
    local seen try
    for try in {1..5}; do
        seen=$(marker)
        case "$seen" in none | unreadable) ;; *) break ;; esac
        [ "$try" = 5 ] || sleep 1
    done
    echo "$seen"
}
docker() {
    local text
    [ "${1:-} ${2:-}" = "image inspect" ] || { command docker "$@"; return; }
    text=$(timeout -k 1 10 docker "$@" 2>/dev/null) || return 1
    echo "$text"
}
container_of() {
    case "$1" in 8080) echo sairo-api-1 ;; 8081) echo sairo-api-alt-1 ;; 8082) echo sairo-api-ops-1 ;; 8083) echo sairo-api-ops-alt-1 ;; esac
}
state() {
    local text image status=0
    text=$(timeout -k 1 10 docker inspect -f '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}} {{.Config.Image}}' "$1" 2>/dev/null) || status=$?
    image=${text##* }
    if [ "$status" = 0 ]; then
        echo "${text% *} ${image##*/}"
    elif [ "$status" = 1 ] && text=$(timeout -k 1 10 docker ps -aq --filter "name=^/$1\$" 2>/dev/null) && [ -z "$text" ]; then
        echo missing
    else
        echo unknown
    fi
}
named() {
    local text
    text=$(quick sed -n 's/^ *return 200 "\(route-[0-9a-z-]*\)";$/\1/p' "$1" 2>/dev/null) || text=unreadable
    echo "$text"
}
ports() {
    local text
    text=$(quick sed -n 's/^ *server 127\.0\.0\.1:\([0-9]*\) max_fails.*/\1/p' "$1" 2>/dev/null) || text=unreadable
    echo "${text//$'\n'/ }"
}
noted() {
    local text status=0
    text=$(quick env cat "$1" 2>/dev/null) || { quick test -e "$1" || status=$?; if [ "$status" = 1 ]; then text=none; else text=unreadable; fi; }
    echo "$text"
}
import() {
    local name body
    for name in "$@"; do
        body=$(quick awk -v head="$name() {" '$0 == head {on=1} on {print} on && /<<.?EOF/ {doc=1} on && /^EOF$/ {doc=0} on && !doc && /^}$/ {exit}' "$DIR/deploy.sh") && [ -n "$body" ] \
            || { echo "[route] $name is missing from the deployed script" >&2; return 1; }
        eval "$body"
    done
}
value() {
    local name found
    for name in "$@"; do
        found=$(quick sed -n "s/^$name=\"\{0,1\}\(\${$name:-\)\{0,1\}\([0-9][0-9]*\)}\{0,1\}\"\{0,1\}\$/\2/p" "$DIR/deploy.sh") && [[ "$found" =~ ^[0-9]+$ ]] \
            || { echo "[route] $name is missing from the deployed script" >&2; return 1; }
        printf -v "$name" %s "$found"
    done
}
word() {
    local name found
    for name in "$@"; do
        found=$(quick sed -n "s/^$name=\"\([a-z0-9][a-z0-9.:@-]*\)\"\$/\1/p" "$DIR/deploy.sh") && [ -n "$found" ] && [ "$found" = "${found%%$'\n'*}" ] \
            || { echo "[route] $name is missing from the deployed script" >&2; return 1; }
        printf -v "$name" %s "$found"
    done
}
floor_of() {
    local text
    { text=$(quick env cat "$1"); } 2>/dev/null && [[ "$text" =~ ^(132|169)$ ]] || return 1
    quick cmp -s - "$1" <<<"$text" || printf %s "$text" | quick cmp -s - "$1" || return 1
    echo "$text"
}
cat() { quick env cat "$@" || { cat_failed=true; return 1; }; }
rendered() {
    local IMAGE_TAG=$2 OPS_ROUTE_PORT=$4 NGINX_REVISION=$((10#$5 - 1)) cat_failed=false
    if [ "$1" = upstream ]; then render_upstream_conf "$3" ""; else render_route_conf ""; fi && [ "$cat_failed" = false ]
}
is_rendered() {
    local file=$1
    shift
    rendered "$@" | quick cmp -s - "$file"
}
whole() {
    [[ "$3" =~ ^route-([0-9a-f]{12})-(808[01])-(808[23])-([0-9]+)$ ]] || return 1
    set -- "$1" "$2" "${BASH_REMATCH[@]:1}"
    is_rendered "$1" upstream "${@:3}" && is_rendered "$2" route "${@:3}"
} 2>/dev/null
disk_matches() { whole "$UPSTREAM" "$ROUTE" "$1"; }
import render_upstream_conf render_route_conf && value MAINTENANCE_PORT || say "the files on disk cannot be compared"
if [ "$MODE" = check ]; then
    seen=$(marker)
    inode=$(quick stat -c %i "$LOCK" 2>/dev/null) || inode=""
    if [ -z "$inode" ] || ! held=$(quick awk -v inode="$inode" '$2 == "FLOCK" {split($6, at, ":"); if (at[3] == inode) found = 1} END {print found + 0}' "$LOCKS"); then
        say "whether a deployment is running could not be read"
    elif [ "$held" = 1 ]; then
        say "a deployment is RUNNING, do not restore"
    else
        say "no deployment is running"
    fi
    say "running nginx marker: $seen"
    case "$(nginx_state)" in
        running) say "nginx process: active" ;;
        stopped) say "nginx process: NOT active" ;;
        *) say "nginx process: could not be read" ;;
    esac
    tested=0
    timeout -k 1 20 nginx -t >/dev/null 2>&1 || tested=$?
    case "$tested" in
        0) say "files on disk: accepted by nginx -t" ;;
        124 | 137) say "files on disk: could not be tested by nginx -t" ;;
        *) say "files on disk: REJECTED by nginx -t" ;;
    esac
    for file in "$UPSTREAM" "$ROUTE"; do
        if [ -f "$file" ]; then
            say "$(basename "$file"): $(quick wc -c < "$file" || echo unreadable) bytes, closing braces $(quick grep -c '^}' "$file" || true), ports $(ports "$file")"
        else
            say "$(basename "$file"): MISSING"
        fi
    done
    if disk_matches "$(named "$UPSTREAM")"; then say "files on disk are a complete pair: yes"; else say "files on disk are a complete pair: NO"; fi
    if disk_matches "$seen"; then say "files on disk name the running route: yes"; else say "files on disk name the running route: NO"; fi
    say "last good: $(noted "$DIR/last-good-tag"), verified $(noted "$DIR/last-good-verified")"
    for pair in "8080 api" "8081 api-alt" "8082 api-ops" "8083 api-ops-alt"; do
        read -r port service <<<"$pair"
        say "$port $service: $(state "sairo-$service-1")"
    done
    exit 0
fi
read_clocks() {
    local header remote now clock end
    header=$(curl -sSI --max-time 5 https://sts.ap-northeast-2.amazonaws.com/ | tr -d '\r' | sed -n 's/^[Dd][Aa][Tt][Ee]:[ ]*//p') || return 1
    [ -n "$header" ] && remote=$(date -u -d "$header" +%s) && now=$(date -u +%s) || return 1
    [ $((remote > now ? remote - now : now - remote)) -le 60 ] || return 1
    route_ends=3500
    for clock in "$now" "$remote"; do
        for end in $((clock + 25200 - (clock + 32400) % 86400)) "$FINAL_END" "$LOCK_UNTIL"; do
            if [ $((SECONDS + end - clock)) -lt "$route_ends" ]; then route_ends=$((SECONDS + end - clock)); fi
        done
    done
}
left() { [ $((route_ends - SECONDS)) -ge "$1" ]; }
write_pair() {
    rendered upstream "${@:2}" > "$1/upstream" && rendered route "${@:2}" > "$1/route" \
        && whole "$1/upstream" "$1/route" "route-${2:0:12}-$3-$4-$5"
}
changed_at() {
    local text status=0
    text=$(LC_ALL=C quick stat -L -c '%Y %Z' "$1" 2>&1) || status=$?
    if [ "$status" = 0 ] && [[ "$text" =~ ^([0-9]{1,10})\ ([0-9]{1,10})$ ]]; then
        echo $((BASH_REMATCH[1] > BASH_REMATCH[2] ? BASH_REMATCH[1] : BASH_REMATCH[2]))
    elif [ "$status" = 1 ] && { [ "$text" = "stat: cannot statx '$1': No such file or directory" ] || [ "$text" = "stat: cannot stat '$1': No such file or directory" ]; }; then
        return 1
    else
        return 2
    fi
}
too_recent() { route_recent=true; echo "[route] $1" >&2; return 1; }
quiet_disk() {
    local file at now status rest=0
    now=$(date -u +%s) || now=0
    for file in "$UPSTREAM" "$ROUTE"; do
        status=0
        at=$(changed_at "$file") || status=$?
        if [ "$status" = 1 ]; then
            [[ "$route_gone " != *" $file "* ]] || continue
            route_gone="$route_gone $file" file=$CONF status=0
            at=$(changed_at "$file") || status=$?
        fi
        [ "$status" = 0 ] || too_recent "$file or the time of its last change cannot be read, run check and let a person decide" || return 1
        [ "$at" -le "$now" ] || too_recent "the last change of $file is in the future, run check and let a person decide" || return 1
        if [ $((at + 121 - now)) -gt "$rest" ]; then rest=$((at + 121 - now)); fi
    done
    [ "$rest" = 0 ] || too_recent "the files on disk changed less than 121s ago, nginx may still read them. Wait ${rest}s, then run check first"
}
same_pair() { quick bash -c 'cmp -s "$1/upstream" "$2" && cmp -s "$1/route" "$3"' compare "$@"; }
on_disk() { same_pair "$1" "$UPSTREAM" "$ROUTE"; }
install_pair() {
    local seen file status
    if [ "$route_exit_code" = 1 ]; then
        for file in "$UPSTREAM.new" "$ROUTE.new"; do
            status=0
            changed_at "$file" >/dev/null || status=$?
            case "$status" in 0) ;; 1) route_new+=("$file") ;; *) return 1 ;; esac
        done
    fi
    timeout -k 1 5 bash -c 'cp "$1/upstream" "$2" && cp "$1/route" "$3" && chmod 644 "$2" "$3"' copy "$1" "$UPSTREAM.new" "$ROUTE.new" \
        && timeout -k 1 10 sync "$UPSTREAM.new" "$ROUTE.new" && same_pair "$1" "$UPSTREAM.new" "$ROUTE.new" || return 1
    if [ "$route_open" = true ]; then seen=$(steady_marker); else seen=$(marker); fi
    [ "$seen" = "$route_running" ] || { echo "[route] the running route is no longer $route_running or cannot be read, the files were not replaced" >&2; return 2; }
    if [ "$route_exit_code" = 1 ]; then
        quiet_disk || return 1
        left 620 || { echo "[route] less than 620s left, the files were not replaced" >&2; return 1; }
        trap '' INT TERM HUP
        route_exit_code=2 route_new=("$UPSTREAM.new" "$ROUTE.new")
    fi
    route_open=true
    quick mv -f "$UPSTREAM.new" "$UPSTREAM" && quick mv -f "$ROUTE.new" "$ROUTE" && on_disk "$1" || return 1
}
put_back() {
    local tries=0 status
    if [ "$route_loaded" = true ]; then route_open=stuck; return 1; fi
    route_open=true
    until on_disk "$route_pair"; do
        tries=$((tries + 1)) status=0
        if [ "$tries" -le 3 ]; then install_pair "$route_pair" || status=$?; else status=2; fi
        if [ "$status" = 2 ]; then
            route_open=stuck
            echo "[route] the files of $route_running could not be put back" >&2
            return 1
        fi
    done
    if [ "$(steady_marker)" != "$route_running" ]; then route_open=stuck; return 1; fi
    route_open=false route_confirmed=true
}
direct() {
    echo "1 $(answer "$1" /actuator/health)" &
    echo "2 $(answer "$1" /actuator/health/readiness)" &
    echo "3 $(answer "$1" /api/me)" &
    echo "4 $(answer "$2" /actuator/health)" &
    echo "5 $(answer "$2" /actuator/health/readiness)" &
    echo "6 $(answer "$2" /api/ops/me)" &
}
sample() {
    direct "$1" "$2"
    echo "7 $(through /api/me)" &
    echo "8 $(through /api/ops/me)" &
    echo "9 $(marker)" &
}
together() { { "$@"; wait; } | sort | cut -d' ' -f2- | tr '\n' ' '; }
alive() {
    local seen
    seen=$(together direct "$1" "$2")
    [ "$seen" = "200 200 401 200 200 401 " ] || { echo "[route] ports $1 and $2 answered $seen, 200 200 401 200 200 401 expected" >&2; return 1; }
}
agreed() { [ "$(marker)" = "$route_running" ] && on_disk "$route_pair"; }
settle() {
    route_confirmed=false
    if agreed; then route_confirmed=true route_open=false; return 0; fi
    put_back || true
    route_confirmed=false
    return 1
}
change_to() {
    local same=0
    route_confirmed=false route_loaded=false
    install_pair "$1" || { echo "[route] the files could not be replaced" >&2; return 1; }
    timeout -k 1 20 nginx -t >/dev/null 2>&1 || { echo "[route] nginx refuses the files on disk, it was not reloaded" >&2; return 1; }
    alive "$3" "$4" || { echo "[route] the servers of $2 do not answer, nginx was not reloaded" >&2; return 1; }
    on_disk "$1" || { echo "[route] the files on disk changed after they were checked, nginx was not reloaded" >&2; return 1; }
    [ "$route_running" != "$route_before" ] || left 550 || { echo "[route] less than 550s left, nginx was not reloaded" >&2; return 1; }
    route_loaded=true
    timeout -k 1 30 systemctl reload nginx || echo "[route] the reload command failed" >&2
    for _ in {1..12}; do
        if [ "$(marker)" = "$2" ]; then same=$((same + 1)); else same=0; fi
        if [ "$same" = 3 ]; then
            route_running=$2 route_pair=$1 route_loaded=false
            settle
            return
        fi
        sleep 1
    done
    echo "[route] nginx does not report $2, it may still change to it" >&2
    return 1
}
serves() {
    local until=$((SECONDS + 45)) good=0 bad=0 odd=0 seen told
    while :; do
        seen=$(together sample "$2" "$3")
        if [ "$seen" = "200 200 401 200 200 401 401 401 $1 " ]; then
            good=$((good + 1))
        else
            good=0
            echo "[route] ports $2 and $3, nginx and the marker answered $seen, 200 200 401 200 200 401 401 401 $1 expected" >&2
            told=${seen% }
            if [ "${told##* }" != "$1" ]; then
                route_confirmed=false
                return 2
            elif [ "$(wc -w <<<"$seen")" = 9 ] && { [[ "$seen" =~ ^([0-9]+\ ){0,5}(000|5[0-9][0-9])\  ]] || [[ "$seen" =~ \ 5[0-9][0-9]\  ]]; }; then
                bad=$((bad + 1))
            else
                odd=$((odd + 1))
            fi
        fi
        [ "$good" -lt 3 ] || return 0
        [ "$bad" -lt 3 ] || return 1
        if [ "$odd" -ge 3 ] || [ "$SECONDS" -ge "$until" ]; then return 2; fi
        sleep 2
    done
}
same_build() {
    local built kept
    built=$(timeout -k 1 10 docker inspect -f '{{.Image}}' "$1") && kept=$(timeout -k 1 10 docker image inspect -f '{{.Id}}' "$ECR_REPOSITORY_URI:$2") \
        && [[ "$built" =~ ^sha256:[0-9a-f]{64}$ ]] && [ "$built" = "$kept" ]
}
may_return() {
    local container image tag
    for container in "$(container_of "$route_before_member")" "$(container_of "$route_before_ops")"; do
        image=$(timeout -k 1 10 docker inspect -f '{{.Config.Image}}' "$container") || return 1
        tag=${image##*:}
        [ "$tag" = "$RELEASE" ] || [ "$tag" = "$PREVIOUS" ] || return 1
        [ "$image" = "$ECR_REPOSITORY_URI:$tag" ] && same_build "$container" "$tag" && split_rollback_allows "$tag" || return 1
    done
}
earlier_serves() {
    local verdict=0
    serves "$route_running" "$route_before_member" "$route_before_ops" || verdict=$?
    if [ "$verdict" = 0 ]; then
        say "the earlier servers are in place and serve as $route_running"
        [ "$route_can_return" = true ] || echo "[route] ACTION REQUIRED: the image of the earlier servers is not confirmed to fit this database, they serve only because nothing else was put in place" >&2
        route_exit_code=3
    elif [ "$route_confirmed" = true ] && settle; then
        echo "[route] ACTION REQUIRED: the earlier servers are in place as $route_running but are not confirmed to serve" >&2
    fi
}
sound() {
    local seen
    seen=$(marker)
    if [ "$seen" = none ] && [ "$(nginx_state)" = stopped ]; then seen=$(named "$UPSTREAM"); fi
    disk_matches "$seen"
}
close() {
    trap '' INT TERM HUP
    trap - EXIT
    set +e
    local container seen how changed=$route_exit_code
    if [ "$route_exit_code" = 1 ] && ! sound; then
        [ "$route_recent" = true ] || route_exit_code=2
        echo "[route] ACTION REQUIRED: nothing was changed, but the files on disk are not the complete pair of the running route, do not reload or restart nginx" >&2
    fi
    if [ "$route_exit_code" != 0 ]; then
        if [ "$route_open" = true ]; then put_back; fi
        for container in $route_tried; do
            seen=$(state "$container")
            how="a start was tried by this run and not confirmed"
            case " $route_woken " in *" $container "*) how="started by this run" ;; esac
            echo "[route] $how: $container is now '$seen'" >&2
            case "$seen" in "exited "*) ;; *) route_exit_code=2 ;; esac
        done
        if [ "${#route_new[@]}" != 0 ]; then quick rm -f "${route_new[@]}"; fi
        if [ "$route_exit_code" = 3 ] && ! { alive "$route_before_member" "$route_before_ops" && settle; }; then
            route_exit_code=2
            echo "[route] ACTION REQUIRED: the earlier servers or their route changed just before the end" >&2
        fi
        if [ "$changed" != 1 ] && [ "$route_confirmed" != true ]; then
            route_exit_code=2
            echo "[route] ACTION REQUIRED: what nginx has read cannot be confirmed, do not reload or restart nginx" >&2
        fi
        echo "[route] ended with $route_exit_code (1 nothing changed, 3 the earlier state is back, 2 a person is needed)${route_kept:+, earlier files in $route_kept}" >&2
    fi
    exit "$route_exit_code"
}
route_exit_code=1 route_confirmed=false route_loaded=false route_open=false route_recent=false route_gone="" route_new=() route_saved="" route_kept="" route_tried="" route_woken="" route_running="" route_pair=""
trap close EXIT
trap close INT TERM HUP
[[ "$MEMBER" =~ ^(8080|8081)$ && "$OPS" =~ ^(8082|8083)$ && "$TAG" =~ ^[0-9a-f]{40}$ && "$LOCK_UNTIL" =~ ^[0-9]{10}$ \
    && "$RELEASE" =~ ^[0-9a-f]{40}$ && "$PREVIOUS" =~ ^([0-9a-f]{40}|none)$ ]] \
    || refuse "member port, operator port, image tag, the end of the shared lock, the released image and the image before it are required"
[ "$TAG" = "$RELEASE" ] || [ "$TAG" = "$PREVIOUS" ] || refuse "$TAG is neither the released image nor the named image before it"
exec 9<"$LOCK" || refuse "the deployment lock cannot be opened"
flock -n 9 || refuse "a deployment is running"
read_clocks && left 720 || refuse "less than 720s left in the change window or the shared lock"
import split_rollback_allows runtime_schema_allows runtime_schema_through consent_rule_allows image_has_consent_rule \
    launch_gate_allows db_split_allows wait_for_healthy check_slot_health probe_slot member_slot_ready operator_slot_ready \
    db_split_query longer_wait billing_cycle_state wait_for_billing_cycle \
    && word ECR_REGISTRY CONSENT_RULE_LABEL CONSENT_RULE_VALUE LAUNCH_GATE_LABEL LAUNCH_GATE_VALUE DB_SPLIT_LABEL DB_SPLIT_VALUE DB_CHECK_IMAGE \
    && value CONSENT_RULE_IN_FORCE_EPOCH BILLING_CYCLE_WAIT_SECONDS WAIT_QUERY_LIMIT_SECONDS HEALTH_INTERVAL_SECONDS HEALTH_STABLE_PASSES MAINTENANCE_PORT \
    || refuse "the deployed script does not have what this tool needs"
HEALTH_WAIT_SECONDS=180
HEALTH_ATTEMPTS=60
CONSENT_RULE_MARKER=$DIR/consent-rule-required
DEPLOY_NOW_EPOCH=$(date -u +%s) ALLOW_PRE_CONSENT_RULE_IMAGE=false SPLIT_FLOW=split FIRST_SPLIT=false
ECR_REPOSITORY_URI=$ECR_REGISTRY/sairo-be IMAGE_TAG="" TARGET_SCHEMA=""
route_member=$(container_of "$MEMBER") route_ops=$(container_of "$OPS")
route_to_start=""
for container in "$route_ops" "$route_member"; do
    seen=$(state "$container")
    case "$seen" in
        "running "*" sairo-be:$TAG") ;;
        "exited "*" sairo-be:$TAG") route_to_start="$route_to_start $container" ;;
        *) refuse "$container is '$seen', not a running or stopped instance of $TAG" ;;
    esac
    image=$(timeout -k 1 10 docker inspect -f '{{.Config.Image}}' "$container") && [ "$image" = "$ECR_REPOSITORY_URI:$TAG" ] \
        || refuse "$container does not have the image $TAG of the official repository"
    same_build "$container" "$TAG" || refuse "$container is not confirmed to run the same build as the official image $TAG"
done
route_floor=$(floor_of "$DIR/minimum-runtime-schema") || refuse "the schema this database needs is not recorded or cannot be read"
route_saved=$(quick mktemp -d "$DIR/route-fix.XXXXXX") && quick mkdir "$route_saved/next" "$route_saved/earlier" "$route_saved/return" || refuse "no place for the earlier files"
RUNTIME_SCHEMA_FLOOR_FILE=$route_saved/floor
printf '%s\n' "$route_floor" > "$RUNTIME_SCHEMA_FLOOR_FILE" && [ "$(floor_of "$RUNTIME_SCHEMA_FLOOR_FILE")" = "$route_floor" ] || refuse "the schema this database needs could not be kept for this run"
split_rollback_allows "$TAG" || refuse "the image $TAG is not allowed on this database"
route_sites=$(timeout -k 1 10 grep -rlE 'proxy_pass[[:space:]]+http://[$]sairo_upstream' "${CONF%/conf.d}" | grep -vxF -e "$UPSTREAM" -e "$ROUTE" || true)
[ -n "$route_sites" ] || refuse "no site uses the managed route"

route_before=$(marker)
[ "$route_before" != none ] || refuse "nginx is not running or does not report its route. Run check: only if the files are a complete pair and accepted by nginx -t, a person starts nginx and runs check again"
[[ "$route_before" =~ ^route-([0-9a-f]{12})-(808[01])-(808[23])-([0-9]+)$ ]] || refuse "the running route $route_before is not understood"
route_before_tag=${BASH_REMATCH[1]} route_before_member=${BASH_REMATCH[2]} route_before_ops=${BASH_REMATCH[3]} route_before_revision=${BASH_REMATCH[4]} route_running=$route_before route_pair=$route_saved/earlier
quiet_disk || refuse "nothing was changed"
route_revision=$(date -u +%s)
route_wanted=route-${TAG:0:12}-$MEMBER-$OPS-$route_revision
route_returned=route-$route_before_tag-$route_before_member-$route_before_ops-$((route_revision + 1))
if disk_matches "$route_before"; then
    quick cp -p "$UPSTREAM" "$route_saved/earlier/upstream" && quick cp -p "$ROUTE" "$route_saved/earlier/route" && on_disk "$route_saved/earlier" || refuse "the files on disk could not be kept"
else
    write_pair "$route_saved/earlier" "$route_before_tag" "$route_before_member" "$route_before_ops" "$route_before_revision" || refuse "the running route cannot be written again"
fi
route_kept=$route_saved
write_pair "$route_saved/return" "$route_before_tag" "$route_before_member" "$route_before_ops" "$((route_revision + 1))" || refuse "the files for the way back are incomplete"
write_pair "$route_saved/next" "$TAG" "$MEMBER" "$OPS" "$route_revision" || refuse "the new files are incomplete"
if may_return; then route_can_return=true; else route_can_return=false; fi
for container in $route_to_start; do
    if { [ "$container" = "$route_member" ] && [ "$MEMBER" = "$route_before_member" ]; } || { [ "$container" = "$route_ops" ] && [ "$OPS" = "$route_before_ops" ]; }; then
        refuse "$container is stopped but still receives requests from nginx, starting it would send them before it is ready"
    fi
done
if [ -n "$route_to_start" ]; then
    left 1320 || refuse "less than 1320s left, a stopped instance is not started again"
    if [[ "$route_to_start " == *" $route_ops "* ]]; then
        app=$(timeout -k 1 30 aws secretsmanager get-secret-value --secret-id sairo/db/app --query SecretString --output text) || refuse "no database address"
        mig=$(timeout -k 1 30 aws secretsmanager get-secret-value --secret-id sairo/db/migrator --query SecretString --output text) || refuse "no database account"
        DB_HOST=$(jq -er .host <<<"$app") && DB_PORT=$(jq -er .port <<<"$app") && DB_NAME=$(jq -er .dbname <<<"$app") \
            && DB_MIGRATOR_USERNAME=$(jq -er .username <<<"$mig") && SPLIT_MIGRATOR_PASSWORD=$(jq -er .password <<<"$mig") || refuse "the database settings are incomplete"
        unset app mig
    fi
    for container in $route_to_start; do
        if [ "$container" = "$route_ops" ]; then wait_for_billing_cycle || refuse "the running billing cycle has not ended"; fi
        left 1170 || refuse "less than 1170s left, $container is not started again"
        if [ "$container" = "$route_ops" ]; then
            route_cycle=$(billing_cycle_state) && [ "$route_cycle" = billing-cycle:idle ] || refuse "the end of the billing cycle could not be confirmed just before the start"
        fi
        [ "$(marker)" = "$route_before" ] || refuse "the running route changed or cannot be read, $container was not started"
        left 1170 || refuse "less than 1170s left, $container is not started again"
        say "starting $container again"
        route_tried="$route_tried $container"
        timeout -k 1 60 docker start "$container" >/dev/null || refuse "$container could not be started"
        route_woken="$route_woken $container"
    done
fi
member_slot_ready "$MEMBER" && operator_slot_ready "$OPS" || refuse "the chosen instances are not ready, the route was not changed"
left 670 || refuse "less than 670s left, the route was not changed"
if ! change_to "$route_saved/next" "$route_wanted" "$MEMBER" "$OPS"; then
    if [ "$route_exit_code" != 1 ] && [ "$route_running" = "$route_before" ] && put_back; then earlier_serves; fi
    refuse "the route was not changed as asked"
fi
verdict=0
serves "$route_wanted" "$MEMBER" "$OPS" || verdict=$?
if [ "$verdict" = 1 ] && [ "$route_can_return" != true ]; then
    echo "[route] the earlier servers are not put back: both must be known to run the released image or the one named with --rollback-sha, and the database must allow it" >&2
    settle || true
elif [ "$verdict" = 1 ]; then
    say "putting the earlier servers of $route_before back, once"
    if change_to "$route_saved/return" "$route_returned" "$route_before_member" "$route_before_ops"; then earlier_serves; elif [ "$route_running" = "$route_wanted" ]; then put_back || true; fi
elif [ "$verdict" = 2 ] && [ "$route_confirmed" = true ]; then
    settle || true
fi
if [ "$verdict" != 0 ]; then
    if [ "$route_confirmed" = true ]; then route_known="the running route is now"; else route_known="the last confirmed route is"; fi
    refuse "$route_wanted is not confirmed to serve, $route_known $route_running"
fi
say "last good is not changed here, it stays $(noted "$DIR/last-good-tag") until the next official deployment"
for container in sairo-api-1 sairo-api-alt-1 sairo-api-ops-1 sairo-api-ops-alt-1; do
    if [ "$container" = "$route_member" ] || [ "$container" = "$route_ops" ]; then continue; fi
    case "$(state "$container")" in
        "exited "* | missing) ;;
        unknown) say "$container is outside the route and its state could not be read" ;;
        *) say "$container is outside the route and still runs" ;;
    esac
done
say "serving $route_wanted on this server, NOT CONFIRMED before this run ends with 0 and the check from outside passes, earlier files in $route_saved"
alive "$MEMBER" "$OPS" || { settle || true; refuse "the chosen servers stopped answering at the end, the new route stays"; }
settle || refuse "the files on disk or the running marker changed after the last check"
route_exit_code=0
