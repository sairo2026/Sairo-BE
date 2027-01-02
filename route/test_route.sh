#!/usr/bin/env bash
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
DEPLOY=${1:?path of the deploy.sh that is on the server}
ONLY=${2:-}
[ -s "$DEPLOY" ] || { echo "no deploy.sh at $DEPLOY" >&2; exit 2; }
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
export B=$W/b N=$(printf '1%.0s' {1..40}) O=$(printf '2%.0s' {1..40})
REAL_DATE=$(command -v date); export REAL_DATE
cat > "$W/stubs.sh" <<'X'
echo $$ > $B/pid
[ ! -d $B/bin ] || PATH=$B/bin:$PATH
port_name() { case $1 in 8080) who=sairo-api-1 ;; 8081) who=sairo-api-alt-1 ;; 8082) who=sairo-api-ops-1 ;; 8083) who=sairo-api-ops-alt-1 ;; esac; }
up() { local who; port_name "$1"; [ ! -f "$B/dead-$1" ] && [[ "$(<"$B/state-$who")" == running* ]]; }
become() { local now; now=$(<"$B/state-$2"); echo "$1 ${now#* }" > "$B/state-$2"; }
timeout() {
  local n p
  while [[ "$1" == -* ]]; do shift 2; done; shift
  if [ -f $B/slow ] && read -r n p < $B/slow && [[ "$*" == *$p* ]]; then
    if [ $n -gt 0 ]; then echo "$((n - 1)) $p" > $B/slow; else [ ! -f $B/slow-late ] || direct_run "$@"; return 124; fi
  fi
  direct_run "$@"
}
direct_run() { if [ "$1" = docker ]; then shift; real_docker "$@"; else "$@"; fi; }
emit() { if [[ "$1" == *~* ]]; then printf "${1//\~/\\0}.${#1}"; else printf '%s.%s' "$1" "${#1}"; fi; }
sleep() { :; }
pass() { if [ -f $B/pass-at-$1 ]; then SECONDS=$((SECONDS + $(<"$B/pass-at-$1"))); rm $B/pass-at-$1; fi; if [ -f $B/term-at-$1 ]; then rm $B/term-at-$1; kill -TERM $$; fi; }
sync() { pass sync; if [ -f $B/folder-at-sync ]; then rm $B/folder-at-sync; echo "$(<"$B/now")" > $B/changed-conf.d; fi; if [ -f $B/change-at-sync ]; then rm $B/change-at-sync; echo "$(<"$B/now")" > $B/changed-sairo-api-route.conf; fi; }
stat() {
  local name at status
  [ "$1 $3" = '-L %Y %Z' ] || { command stat "$@"; return; }
  name=${4##*/}
  pass stat
  command env | grep -qx LC_ALL=C || { echo "stat: another language"; return 1; }
  if [ -f "$B/stat-says-$name" ]; then
    read -r at status < "$B/stat-says-$name"
    if [ $at -gt 0 ]; then echo "$((at - 1)) $status" > "$B/stat-says-$name"; else echo "${status#* }" >&2; return ${status%% *}; fi
  fi
  [ -e "$4" ] || { command stat "$@"; return; }
  at=$(($(<"$B/now") - 1000)); [ ! -f "$B/changed-$name" ] || at=$(<"$B/changed-$name")
  if [ -f $B/only-renamed ]; then echo "$((at - 5000)) $at"; else echo "$at $((at - 5000))"; fi
}
rm() { local file; for file in "$@"; do if [[ "$file" == $B/nginx/conf.d/*.new* && -e "$file" ]]; then echo "$(<"$B/now")" > $B/changed-conf.d; fi; done; command rm "$@"; }
bash() { local n s; if [ -f $B/pass-at-group ] && read -r n s < $B/pass-at-group; then if [ $n -le 1 ]; then rm $B/pass-at-group; SECONDS=$((SECONDS + s)); else echo "$((n - 1)) $s" > $B/pass-at-group; fi; fi; command bash "$@"; }
load() {
  local f line
  rm -f $B/marker-turn $B/read-bad
  grep -q archive-grants $1/sairo-api-route.conf || : > $B/read-bad
  while IFS= read -r line; do if [[ "$line" =~ return\ 200\ \"(route-[0-9a-z-]*)\" ]]; then echo "${BASH_REMATCH[1]}" > $B/marker; fi; done < $1/sairo-api-upstream.conf
  for f in upstream route; do
    while IFS= read -r line; do if [[ "$line" =~ server\ 127\.0\.0\.1:([0-9]+)\ max_fails ]]; then echo "${BASH_REMATCH[1]}" > $B/loaded-$f; fi; done < $1/sairo-api-$f.conf
  done
}
flock() { echo flock >> $B/log; [ ! -f $B/busy ]; }
jq() { if [ "$1" = -se ]; then grep -q '"status":"UP"'; else echo x; fi; }
aws() { [ ! -f $B/aws-fails ] || return 1; echo '{}'; }
mv() {
  local to="${@: -1}" signal file nth
  if [ -f $B/mv-signal ] && read -r signal file < $B/mv-signal && [[ "$to" == *"$file" ]]; then
    rm $B/mv-signal; kill -$signal $$; [ $signal != KILL ] || return 1
  fi
  if [ -f $B/mv-at ]; then
    file=${to##*/sairo-api-}; file=${file%.conf}
    nth=$(($(cat "$B/moves-$file" 2>/dev/null || echo 0) + 1)); echo $nth > "$B/moves-$file"
    if [[ " $(<"$B/mv-at") " == *" $file:$nth "* ]]; then echo "$file:$nth" >> $B/moves-failed; return 1; fi
  fi
  if [[ "$to" == */sairo-api-route.conf && -f $B/pending ]]; then rm $B/pending; load $B/nginx/conf.d; fi
  if [ -f $B/mv-never ] && [[ "$to" == *"$(<"$B/mv-never")" ]]; then return 1; fi
  if [ -f $B/mv-fails ] && read -r file nth < $B/mv-fails && [[ "$to" == *"$file" ]]; then
    if [ "${nth:-1}" -le 1 ]; then rm $B/mv-fails; return 1; fi
    echo "$file $((nth - 1))" > $B/mv-fails
  fi
  command mv "$@" || return 1
  if [[ "$to" == $B/nginx/conf.d/* ]]; then echo "$(<"$B/now")" > "$B/changed-${to##*/}"; fi
}
date() { if [[ "$*" == *+%s && "$*" != *-d* ]]; then echo "$(<"$B/now")"; else command date "$@"; fi; }
nginx() {
  local f port nth
  pass nginx
  if [ -f $B/reject ]; then rm $B/reject; return 1; fi
  if [ -f $B/reject-at ]; then nth=$(<"$B/reject-at"); if [ "$nth" -le 1 ]; then rm $B/reject-at; return 1; else echo $((nth - 1)) > $B/reject-at; fi; fi
  if [ -f $B/dies-at-test ] && read -r port nth < $B/dies-at-test; then
    if [ "$nth" -le 1 ]; then : > "$B/dead-$port"; rm $B/dies-at-test; else echo "$port $((nth - 1))" > $B/dies-at-test; fi
  fi
  if [ -f $B/sick-at-test ]; then : > "$B/sick-$(<"$B/sick-at-test")"; rm $B/sick-at-test; fi
  if [ -f $B/cut-at-test ]; then : > "$B/cut-$(<"$B/cut-at-test")"; rm $B/cut-at-test; fi
  for f in upstream route; do [ "$(tail -n 1 $B/nginx/conf.d/sairo-api-$f.conf 2>/dev/null)" = '}' ] || return 1; done
}
systemctl() {
  local n
  case "$1" in
  reload) if [ -f $B/down ]; then echo reload >> $B/log; return 1; fi ;;&
  is-active) if [ -f $B/active-hangs ]; then echo inactive; return "$(<"$B/active-hangs")"; elif [ -f $B/down ]; then echo inactive; return 3; else echo active; fi ;;
  reload|start)
    echo "$1" >> $B/log
    if [ -f $B/reload-fails ]; then rm $B/reload-fails; return 1; fi
    if [ -f $B/reload-pending ]; then command mv $B/reload-pending $B/pending; return 0; fi
    if [ -f $B/reload-ignored ]; then
      n=$(<"$B/reload-ignored")
      if [ "${n:-1}" -le 1 ]; then rm $B/reload-ignored; return 0; fi
      echo $((n - 1)) > $B/reload-ignored
    fi
    if [ -f $B/reload-late ]; then command mv $B/reload-late $B/reads-left; rm -rf $B/read; cp -r $B/nginx/conf.d $B/read; kill -TERM $$; return 0; fi
    if [ -f $B/reload-slow ] && [ "$(wc -w < $B/reload-slow)" = 1 ]; then command mv $B/reload-slow $B/reads-left; rm -rf $B/read; cp -r $B/nginx/conf.d $B/read; return 0; fi
    if [ -f $B/reload-slow ]; then n=$(<$B/reload-slow); echo ${n#* } > $B/reload-slow; fi
    load $B/nginx/conf.d
    if [ -f $B/marker-later ]; then command mv $B/marker-later $B/marker-turn; fi
    if [ -f $B/marker-back ] && [ "$(grep -c ^reload $B/log)" = 2 ]; then command mv $B/marker-back $B/marker-turn; fi
    if [ -f $B/spoil-at ]; then n=$(<"$B/spoil-at"); if [ $n -le 1 ]; then rm $B/spoil-at; : > $B/spoil; else echo $((n - 1)) > $B/spoil-at; fi; fi
    if [ -f $B/spoil ]; then rm $B/spoil; echo '# x' >> $B/nginx/conf.d/sairo-api-route.conf; fi
    if [ -f $B/sick-at-reload ]; then : > "$B/sick-$(<"$B/sick-at-reload")"; rm $B/sick-at-reload; fi
    pass reload
    if [ -f $B/dies ]; then for n in $(<"$B/dies"); do : > "$B/dead-$n"; done; rm $B/dies; fi
    for n in 8080 8081 8082 8083; do if [ -f $B/later-$n ]; then command mv $B/later-$n $B/own-$n; fi; done

    if [ -f $B/term-at-load ]; then
      n=$(<"$B/term-at-load")
      if [ "${n:-1}" -le 1 ]; then rm $B/term-at-load; kill -TERM $$; else echo $((n - 1)) > $B/term-at-load; fi
    fi ;;
  esac
}
curl() {
  local all="$*" n=0 f p code
  case "$all" in *-sSI* | *8099/route*) ;; *) echo "$all" >> $B/asked ;; esac
  case "$all" in
  *-sSI*)
    if [ -f $B/skew ]; then n=$(<"$B/skew"); fi
    echo "Date: $(LC_ALL=C command date -u -d "@$(($(<"$B/now") + n))" '+%a, %d %b %Y %H:%M:%S GMT')" ;;
  *8099/route*)
    if [ -f $B/floor-later ]; then command mv $B/floor-later $B/sairo/minimum-runtime-schema; fi
    if [ -f $B/down ]; then return 7; fi
    if [ -f $B/reads-left ]; then n=$(<"$B/reads-left"); if [ $n -le 1 ]; then rm $B/reads-left; load $B/read; if [ -f $B/dies-with-read ]; then for n in $(<"$B/dies-with-read"); do : > "$B/dead-$n"; done; fi; else echo $((n - 1)) > $B/reads-left; fi; fi
    if [ -f $B/marker-turn ]; then
      read -r n code once < $B/marker-turn; f=${code//_/ }; f=${f//^/$'\n'}
      if [ $n -gt 0 ]; then echo "$((n - 1)) $code $once" > $B/marker-turn
      elif [ "$code" = stop ]; then : > $B/down; return 7
      elif [ -n "$once" ]; then rm $B/marker-turn; [ "$code" != none ] || return 7; emit "$f"; return 0
      elif [ "$code" = none ]; then return 7
      else emit "$f"; return 0; fi
    fi
    emit "$(<"$B/marker")" ;;
  *api.boundary.invalid*)
    if [ -f $B/down ]; then printf 000; return 7; fi
    if [ -f $B/mtls ]; then printf 400; return 0; fi
    f=upstream; if [[ "$all" == *api/ops* ]]; then f=route; fi
    if [ -s $B/codes-$f ]; then read -r code < $B/codes-$f; sed -i 1d $B/codes-$f; printf %s "$code"; return 0; fi
    if [ -f $B/hangs ] && ! up "$(<"$B/loaded-$f")"; then command sleep 5; printf 000; return 28; fi
    if up "$(<"$B/loaded-$f")"; then printf 401; else printf 502; fi
    [ ! -f $B/cut-through ] || return 28 ;;
  *)
    [[ "$all" =~ 127\.0\.0\.1:([0-9]+) ]]; p=${BASH_REMATCH[1]}; code=401
    if [[ "$all" == *actuator* ]]; then code=200; if [ -f $B/warming-$p ]; then code=503; fi; if [[ "$all" != *readiness* && -f $B/sick-$p ]]; then code=503; fi; fi
    if [[ "$all" == */api/* && -f $B/own-$p ]]; then code=$(<"$B/own-$p"); fi
    if [ -f $B/spoil-at-ask ] && read -r f n < $B/spoil-at-ask && [[ "$all" == *:$f/api/* ]]; then
      if [ $n -le 1 ]; then rm $B/spoil-at-ask; sed -i /archive-grants/d $B/nginx/conf.d/sairo-api-route.conf; else echo "$f $((n - 1))" > $B/spoil-at-ask; fi
    fi
    if [ -f $B/dies-at-ask ] && read -r f n < $B/dies-at-ask && [[ "$all" == *:$f/api/* ]]; then
      if [ $n -le 1 ]; then rm $B/dies-at-ask; : > $B/dead-$f; else echo "$f $((n - 1))" > $B/dies-at-ask; fi
    fi
    if [ -f $B/term-at-ask ] && [[ "$all" == *:8081/api/* ]]; then
      n=$(<"$B/term-at-ask"); if [ $n -le 1 ]; then rm $B/term-at-ask; kill -TERM $$; else echo $((n - 1)) > $B/term-at-ask; fi
    fi
    if [ -f $B/sick-at-ask ] && read -r f n < $B/sick-at-ask && [[ "$all" == *:$f/*readiness* ]]; then
      if [ $n -le 1 ]; then rm $B/sick-at-ask; code=503; else echo "$f $((n - 1))" > $B/sick-at-ask; fi
    fi
    if ! up $p; then code=000; if [ -f $B/hangs ]; then command sleep 5; fi; fi
    if [[ "$all" == *http_code* ]]; then printf %s $code; fi
    if [[ "$all" == *response_code* ]]; then f=UP; [ ! -f $B/says-$p ] || f=$(<"$B/says-$p"); printf '{"status":"%s"}\n%s' "$f" $code; fi
    [ ! -f $B/cut-$p ] || return 28
    [[ "$all" != *-fsS* ]] || [ $code = 200 ] ;;
  esac
}
build() { local n=$1$1; echo "sha256:${n:0:64}"; }
real_docker() {
  local c="${@: -1}" line n all="$*"
  case "$1" in
  start)
    echo "start $c" >> $B/log
    if [ -f $B/start-fails ]; then return 1; fi
    become running "$c"
    pass start
    [ ! -f $B/start-hangs ] ;;
  ps) c=${c#name=^/}; c=${c%$}; [ ! -f $B/ps-fails ] || return 1; if [ ! -f $B/absent-$c ] || [ -f $B/exists ]; then echo 0123456789ab; fi ;;
  stop) echo "stop $*" >> $B/log; become exited "$c" ;;
  image)
    if [[ "$all" == *'{{.Id}}'* ]]; then build "${c##*:}"; if [ -f $B/image-fails ] && [[ "$all" == *$(<"$B/image-fails")* ]]; then return 1; fi; return 0; fi
    case "$all" in
    *$O) n=$(<"$B/labels-old") ;;
    *) n=$(<"$B/labels-new") ;;
    esac
    case "$all" in
    *runtime-schema-through*) echo "${n%% *}" ;;
    *purchase-consent-rule*) echo reconsent-aware ;;
    *) echo "${n#* }" ;;
    esac
    if [ -f $B/image-fails ] && [[ "$all" == *$(<"$B/image-fails")* ]]; then return 1; fi ;;
  inspect)
    if [[ "$all" == *'{{.Image}}'* ]]; then [ ! -f "$B/build-fails" ] || return 1; if [ -f "$B/build-$c" ]; then echo "$(<"$B/build-$c")"; else n=$(<"$B/state-$c"); build "${n##*:}"; fi; return 0; fi
    if [[ "$all" != *State.Status* ]]; then n=$(<"$B/state-$c"); echo "${n##* }"; return 0; fi
    if [ -f $B/last-look ] && [ "$c" = sairo-api-ops-1 ] && grep -q ^reload $B/log; then
      if [ "$(<"$B/last-look")" = TERM ]; then kill -TERM $$; elif [[ "$(<"$B/last-look")" == dead-* ]]; then : > "$B/$(<"$B/last-look")"; else echo "0 $(<"$B/last-look")" > $B/marker-turn; fi
      rm $B/last-look
    fi
    if [ -f $B/absent-$c ]; then echo; return 1; fi
    echo "$(<"$B/state-$c")" ;;
  run)
    if [ -f $B/term-at-billing ]; then rm $B/term-at-billing; kill -TERM $$; fi
    while IFS= read -r line; do case "$line" in "SELECT 'billing-cycle:'"*) n=asked; echo "$(<"$B/billing")" ;; esac; done
    [ "${n:-}" = asked ] && [ -f $B/billing-exit ] || return 0
    n=$(<"$B/billing-exit"); echo $((n - 1)) > $B/billing-exit; [ "$n" -gt 0 ] ;;
  esac
}
X
{ sed -n '1,2p' "$HERE/route_fix.sh"; echo '. "$STUBS"'; sed -e 1,2d -e "s#^DIR=.*#DIR=$B/sairo#" -e "s#^CONF=.*#CONF=$B/nginx/conf.d#" -e "s#^LOCKS=.*#LOCKS=$B/locks#" -e "s#^HEALTH_ATTEMPTS=60#HEALTH_ATTEMPTS=5#" "$HERE/route_fix.sh"; } > "$W/tool.sh"
export STUBS=$W/stubs.sh
START=$("$REAL_DATE" -u -d '2027-01-09T17:30:00Z' +%s)
LOCK_END=$("$REAL_DATE" -u -d '2027-01-09T22:00:00Z' +%s)
conf() {
  ( eval "$(awk '/^render_(upstream|route)_conf\(\) \{$/ {on=1} on {print} on && /<<.?EOF/ {doc=1} on && /^EOF$/ {doc=0} on && !doc && /^}$/ {on=0}' "$DEPLOY")"
    IMAGE_TAG=$1 MAINTENANCE_PORT=8099 OPS_ROUTE_PORT=$3 NGINX_REVISION=4
    render_upstream_conf "$2" > "$B/nginx/conf.d/sairo-api-upstream.conf"; render_route_conf > "$B/nginx/conf.d/sairo-api-route.conf" )
}
new_files() { ( cd "$B/nginx/conf.d" && ls | grep -F .new || true ); }
fresh() {
  LEFT=""
  rm -rf "$B"; mkdir -p "$B/sairo" "$B/nginx/conf.d" "$B/nginx/sites-available" "$B/nginx/sites-enabled"
  sed -e "s/WORK_DRAIN_SECONDS:-390/WORK_DRAIN_SECONDS:-10/" -e 's/^ECR_REGISTRY=.*/ECR_REGISTRY="r.x"/' "$DEPLOY" > "$B/sairo/deploy.sh"; : > "$B/sairo/.sairo-deploy.lock"; : > "$B/locks"; : > "$B/log"
  echo "$N" | tee "$B/sairo/last-good-tag" > "$B/sairo/last-good-verified"
  echo 'proxy_pass http://$sairo_upstream;' > "$B/nginx/sites-available/api"; ln -s ../sites-available/api "$B/nginx/sites-enabled/api"
  echo "$START" > "$B/now"; echo billing-cycle:idle > "$B/billing"; echo 'imports:0;locks:0;charges:0' > "$B/work"
  echo 169 v1 | tee "$B/labels-old" > "$B/labels-new"; echo 169 > "$B/sairo/minimum-runtime-schema"
  for c in sairo-api-1 sairo-api-ops-1; do echo "running healthy r.x/sairo-be:$N" > "$B/state-$c"; done
  for c in sairo-api-alt-1 sairo-api-ops-alt-1; do echo "running healthy r.x/sairo-be:$O" > "$B/state-$c"; done
  conf "$N" 8080 8082; ( . "$STUBS"; systemctl reload ); : > "$B/log"
}
failed=0 count=0 index=0
bad() { echo "FAIL $title: $1"; sed 's/^/    /' "$B/out"; failed=$((failed + 1)); }
run() { timeout 400 bash "$W/tool.sh" "$@" > "$B/out" 2>&1; rc=$?; count=$((count + 1)); }
route() { [[ "$(cat "$B/marker")" == route-${1:0:12}-$2-$3-* ]] && [ "$(cat "$B/loaded-upstream") $(cat "$B/loaded-route")" = "$2 $3" ]; }
same_disk() { [ "$(sed -n 's/^ *return 200 "\(route-[0-9a-z-]*\)";$/\1/p' "$B/nginx/conf.d/sairo-api-upstream.conf")" = "$(cat "$B/marker")" ] && grep -q "127.0.0.1:$(cat "$B/loaded-route") " "$B/nginx/conf.d/sairo-api-route.conf"; }
# title, code, final route, text, log pattern (! = absent)
expect() {
  [ "$rc" = "$1" ] || bad "exit $rc, expected $1"
  route $2 || bad "route $(cat "$B/marker")"
  same_disk || bad "disk and running route differ"
  grep -q -- "$3" "$B/out" || bad "no message '$3'"
  [ "$(new_files)" = "$LEFT" ] || bad "new files: $(new_files)"
  return 0
}
case_() { title=$1; [ -z "$ONLY" ] || [[ "$title" == *"$ONLY"* ]] || return 1; index=$((index + 1)); [ -z "${PART:-}" ] || [ $((index % ${PART#*/})) = "${PART%/*}" ] || return 1; fresh; }
last_good() { [ "$(cat "$B/sairo/last-good-tag") $(cat "$B/sairo/last-good-verified")" = "$1 $1" ] || bad "last good"; }
logged() { grep -q -- "$1" "$B/log" || bad "no '$1' in the log"; }
unlogged() { ! grep -q -- "$1" "$B/log" || bad "unexpected '$1' in the log"; }
NEWR="$N 8080 8082" OLDR="$O 8081 8083"
untouched() { last_good "$N"; unlogged '^stop'; }
whole_disk() { for f in upstream route; do [ "$(tail -n 1 "$B/nginx/conf.d/sairo-api-$f.conf")" = '}' ] || bad "$f is cut"; done; }
loads() { [ "$(grep -cE '^(reload|start)$' "$B/log")" = "$1" ] || bad "nginx loaded $(grep -cE '^(reload|start)$' "$B/log") times, expected $1"; }
unseen() { [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'what nginx has read cannot be confirmed, do not reload or restart nginx' "$B/out" || bad "no warning"; whole_disk; loads $1; }
judged() { grep -q 'nginx and the marker answered' "$B/out" || bad "the marker did not change while the route was judged"; }
codes() { printf '%s\n' $1 > "$B/codes-upstream"; }
restore_old() { run restore 8081 8083 "$O" "${1:-$LOCK_END}" "$N" "$O"; }
disk_now() { sha256sum "$B"/nginx/conf.d/*.conf; }
later() { echo $(($(<"$B/now") + $1)) > "$B/now"; }
refused_early() {
  [ "$rc" = 1 ] || bad "exit $rc"; grep -q -- "$1" "$B/out" || bad "no message '$1'"; grep -q 'ended with 1' "$B/out" && grep -q 'do not reload or restart nginx' "$B/out" || bad "no warning"
  [ "$before" = "$(disk_now)" ] || bad "files changed"; [ "$(new_files)" = "$LEFT" ] || bad "new files: $(new_files)"
}
calm() {
  expect 1 "$1" "Wait $2s, then run check first"; ! grep -q 'do not reload or restart nginx' "$B/out" || bad "warned"
  [ "$before" = "$(disk_now)" ] || bad "files changed"
}
waits() { refused_early "Wait $1s, then run check first"; }
stopped() { sed -i s/running/exited/ "$B"/state-*alt-1; }
if case_ 'check changes nothing and takes no lock'; then
  before=$(cd "$B" && find sairo nginx -type f -exec sha256sum {} +); : > "$B/windows"; run check
  expect 0 "$NEWR" 'no deployment is running'; unlogged .; grep -q 'running route: yes' "$B/out" || bad consistency
  grep -q '8080 api: running healthy sairo-be:1' "$B/out" || bad "container state"; [ ! -s "$B/asked" ] || bad "the servers were asked"
  [ "$before" = "$(cd "$B" && find sairo nginx -type f -exec sha256sum {} +)" ] || bad "files changed"
  echo "3: FLOCK  ADVISORY  WRITE 77 103:01:$(stat -c %i "$B/sairo/.sairo-deploy.lock") 0 EOF" > "$B/locks"; rm -f "$B/asked"; run check
  grep -q 'is RUNNING' "$B/out" && grep -q 'marker: route-' "$B/out" && grep -q '8083 api-ops-alt: running' "$B/out" || bad "the running deployment was not seen"
  [ ! -s "$B/asked" ] || bad "the servers were asked during a deployment"
  rm "$B/locks"; run check; grep -q 'could not be read' "$B/out" || bad "unreadable locks"; [ ! -s "$B/asked" ] || bad "the servers were asked again"
  : > "$B/locks"; : > "$B/nginx/conf.d/sairo-api-route.conf"; run check; grep -q 'running route: NO' "$B/out" && grep -q REJECTED "$B/out" || bad "truncated file not seen"
fi
if case_ 'truncated files, same servers'; then : > "$B/nginx/conf.d/sairo-api-upstream.conf"; run restore 8080 8082 $N $LOCK_END $N none; expect 0 "$NEWR" 'NOT CONFIRMED'; untouched; fi
if case_ 'back to the running old servers'; then restore_old; expect 0 "$OLDR" 'last good is not changed'; untouched; unlogged '^start'; loads 1; grep -q 'sairo-api-1 is outside the route and still runs' "$B/out" || bad "no note on the others"; fi
if case_ 'back to stopped old servers'; then stopped; restore_old; expect 0 "$OLDR" serving; logged 'start sairo-api-ops-alt-1'; logged 'start sairo-api-alt-1'; untouched; fi
if case_ 'billing cycle still runs'; then stopped; echo billing-cycle:running:900 > "$B/billing"; restore_old; expect 1 "$NEWR" 'billing cycle has not ended'; unlogged '^start'; fi
if case_ 'billing cycle unreadable'; then stopped; : > "$B/billing"; restore_old; expect 1 "$NEWR" 'could not be checked'; unlogged '^start'; fi
if case_ 'started servers never warm up'; then stopped; touch "$B/warming-8081"; restore_old; expect 2 "$NEWR" "started by this run: sairo-api-alt-1 is now 'running"; grep -q "sairo-api-ops-alt-1 is now 'running" "$B/out" || bad "the other one is not named"; untouched; loads 0; fi
if case_ 'stopped server that still receives requests is not started'; then
  for server in sairo-api-1 sairo-api-ops-1; do fresh; sed -i s/running/exited/ "$B/state-$server"; run restore 8080 8082 $N $LOCK_END $N none; expect 1 "$NEWR" 'still receives requests'; unlogged '^start'; loads 0; done
fi
if case_ 'start fails'; then stopped; touch "$B/start-fails"; restore_old; expect 1 "$NEWR" "sairo-api-ops-alt-1 is now 'exited"; loads 0; fi
if case_ 'start reports a failure but the server runs'; then stopped; touch "$B/start-hangs"; restore_old; expect 2 "$NEWR" "sairo-api-ops-alt-1 is now 'running"; loads 0; fi
if case_ 'running server answers 401 but is not ready'; then touch "$B/warming-8083"; restore_old; expect 1 "$NEWR" 'are not ready'; loads 0; fi
for port in 8081 8083; do
  if case_ "server $port dies while the files are tested"; then echo "$port 1" > "$B/dies-at-test"; restore_old; expect 3 "$NEWR" 'do not answer, nginx was not reloaded'; untouched; loads 0; fi
  if case_ "server $port dies right after the change"; then echo $port > "$B/dies"; restore_old; expect 3 "$NEWR" 'in place and serve'; untouched; loads 2; fi
done
for port in 8080 8082; do
  if case_ "earlier server $port dies while the way back is tested"; then echo 8081 > "$B/dies"; echo "$port 2" > "$B/dies-at-test"; restore_old; expect 2 "$OLDR" 'do not answer, nginx was not reloaded'; whole_disk; untouched; loads 1; fi
done
for file in upstream route; do
  if case_ "replacing the $file file fails"; then echo "sairo-api-$file.conf" > "$B/mv-fails"; restore_old; expect 3 "$NEWR" 'in place and serve'; whole_disk; untouched; loads 0; fi
  if case_ "replacing the $file file fails over truncated files"; then : > "$B/nginx/conf.d/sairo-api-route.conf"; echo "sairo-api-$file.conf" > "$B/mv-fails"; restore_old; expect 3 "$NEWR" 'in place and serve'; whole_disk; loads 0; fi
  if case_ "replacing the $file file fails on the way back"; then echo 8081 > "$B/dies"; echo "sairo-api-$file.conf 2" > "$B/mv-fails"; restore_old; expect 2 "$OLDR" 'is not confirmed to serve'; whole_disk; untouched; loads 1; fi
done
if case_ 'nginx refuses the files'; then touch "$B/reject"; restore_old; expect 3 "$NEWR" 'refuses the files'; whole_disk; loads 0; fi
if case_ 'files refused while the earlier server is dead'; then touch "$B/dead-8080" "$B/reject"; restore_old; expect 2 "$NEWR" 'but are not confirmed to serve'; loads 0; fi
if case_ 'reload fails'; then touch "$B/reload-fails"; restore_old; unseen 1; route $NEWR || bad route; untouched; fi
if case_ 'marker stays'; then touch "$B/reload-ignored"; restore_old; unseen 1; route $NEWR || bad route; fi
if case_ 'marker stays on the way back'; then echo 8081 > "$B/dies"; echo 2 > "$B/reload-ignored"; restore_old; unseen 2; route $OLDR || bad route; fi
if case_ 'both pairs are dead after the change'; then touch "$B/dead-8080"; echo 8081 > "$B/dies"; restore_old; expect 2 "$OLDR" 'do not answer, nginx was not reloaded'; whole_disk; loads 1; fi
if case_ 'started, changed, died, returned'; then stopped; echo 8081 > "$B/dies"; restore_old; expect 2 "$NEWR" 'in place and serve'; grep -q "sairo-api-alt-1 is now" "$B/out" || bad "not named"; untouched; fi
if case_ 'nginx is down'; then touch "$B/down"; restore_old; [ "$rc" = 1 ] || bad "exit $rc"; grep -q 'a person starts nginx and runs check again' "$B/out" || bad text; same_disk || bad disk; unlogged .tart; loads 0; run check; grep -q 'complete pair: yes' "$B/out" && grep -q 'NOT active' "$B/out" || bad check; fi
if case_ 'nginx is down with a cut file'; then : > "$B/nginx/conf.d/sairo-api-route.conf"; touch "$B/down"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'do not reload or restart nginx' "$B/out" || bad text; unlogged .tart; loads 0; run check; grep -q 'complete pair: NO' "$B/out" || bad check; fi
if case_ 'interrupted just before the files are replaced'; then touch "$B/term-at-sync"; restore_old; expect 1 "$NEWR" 'ended with 1'; loads 0; fi
if case_ 'interrupted just after a start'; then stopped; touch "$B/term-at-start"; restore_old; expect 2 "$NEWR" "started by this run: sairo-api-ops-alt-1 is now 'running\|a start was tried by this run and not confirmed: sairo-api-ops-alt-1 is now 'running"; grep -q ^exited "$B/state-sairo-api-alt-1" || bad "went on"; loads 0; fi
if case_ 'signal just after the change is ignored'; then touch "$B/term-at-load"; restore_old; expect 0 "$OLDR" serving; whole_disk; loads 1; fi
if case_ 'signal just after the change, new server dead'; then touch "$B/term-at-load"; echo 8081 > "$B/dies"; restore_old; expect 3 "$NEWR" 'in place and serve'; whole_disk; loads 2; fi
if case_ 'signal while the new route is judged is ignored'; then echo 4 > "$B/term-at-ask"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'signal at the third bad answer'; then echo 5 > "$B/term-at-ask"; codes '502 502 502'; restore_old; expect 3 "$NEWR" 'in place and serve'; loads 2; fi
if case_ 'signal during the way back is ignored'; then echo 2 > "$B/term-at-load"; echo 8081 > "$B/dies"; restore_old; expect 3 "$NEWR" 'in place and serve'; loads 2; fi
if case_ 'signal just before the end is ignored'; then echo TERM > "$B/last-look"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'chosen servers hang after the change'; then touch "$B/hangs"; echo 8081 8083 > "$B/dies"; restore_old; expect 3 "$NEWR" 'in place and serve'; untouched; loads 2; fi
if case_ 'both pairs hang after the change'; then touch "$B/hangs"; echo 8080 8081 8082 8083 > "$B/dies"; restore_old; expect 2 "$OLDR" 'is not confirmed to serve'; loads 1; fi
if case_ 'chosen server answers 404 before the change'; then echo 404 > "$B/own-8083"; restore_old; expect 1 "$NEWR" 'are not ready'; loads 0; fi
for code in 404 503; do
  if case_ "chosen server itself answers $code after the change"; then echo $code > "$B/later-8083"; restore_old; if [ $code = 404 ]; then expect 2 "$OLDR" 'is not confirmed to serve'; loads 1; else expect 3 "$NEWR" 'in place and serve'; loads 2; fi; fi
  if case_ "earlier server itself answers $code on the way back"; then echo $code > "$B/own-8082"; echo 8081 > "$B/dies"; restore_old; expect 2 "$OLDR" 'do not answer, nginx was not reloaded'; loads 1; fi
done
if case_ 'new marker comes with read 10 and the new server is dead'; then echo 10 > "$B/reload-slow"; echo 8081 8083 > "$B/dies-with-read"; restore_old; expect 3 "$NEWR" 'in place and serve'; loads 2; fi
if case_ 'marker is silent while the new route is judged'; then echo '4 none' > "$B/marker-later"; restore_old; unseen 1; judged; fi
if case_ 'marker is silent once while the new route is judged'; then echo '4 none once' > "$B/marker-later"; restore_old; expect 2 "$OLDR" 'the last confirmed route is route-2'; unseen 1; judged; fi
if case_ 'another marker once at the second look'; then echo '5 route-333333333333-8081-8083-7 once' > "$B/marker-later"; restore_old; unseen 1; judged; fi
if case_ 'marker is silent once after three bad answers began'; then codes '502 502 502'; echo '5 none once' > "$B/marker-later"; restore_old; unseen 1; judged; fi
if case_ 'marker is silent once while the earlier route is judged'; then echo 8081 > "$B/dies"; echo '4 none once' > "$B/marker-back"; restore_old; unseen 2; judged; fi
if case_ 'another marker while the new route is judged'; then echo "4 route-333333333333-8081-8083-7" > "$B/marker-later"; restore_old; unseen 1; judged; fi
if case_ 'another marker instead of the new one'; then echo "0 route-333333333333-8081-8083-7" > "$B/marker-later"; restore_old; unseen 1; fi
if case_ 'another marker on the way back'; then echo 8081 > "$B/dies"; echo "0 route-333333333333-8081-8083-7" > "$B/marker-back"; restore_old; unseen 2; fi
if case_ 'nginx stops while the new route is judged'; then echo '4 stop' > "$B/marker-later"; restore_old; unseen 1; judged; fi
for last in none route-333333333333-8081-8083-7; do
  if case_ "marker $last just before the end"; then echo $last > "$B/last-look"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'what nginx has read cannot be confirmed, do not reload or restart nginx' "$B/out" || bad "no warning"; whole_disk; loads 1; fi
done
for port in 8083 8082; do
  if case_ "rule disappears just before the reload, port $port"; then
    if [ $port = 8083 ]; then echo 8083 2 > "$B/spoil-at-ask"; restore_old; expect 3 "$NEWR" 'changed after they were checked'; loads 0
    else echo 8082 1 > "$B/spoil-at-ask"; echo 8081 > "$B/dies"; restore_old; expect 2 "$OLDR" 'changed after they were checked'; grep -q 'is not confirmed to serve' "$B/out" || bad "no result"; loads 1; fi
    [ ! -f "$B/read-bad" ] || bad "nginx read the incomplete file"; grep -q archive-grants "$B/nginx/conf.d/sairo-api-route.conf" || bad "the rule is missing"
  fi
done
if case_ 'file changes while the new route is judged'; then echo 8083 3 > "$B/spoil-at-ask"; restore_old; expect 2 "$OLDR" 'what nginx has read cannot be confirmed, do not reload or restart nginx'; grep -q archive-grants "$B/nginx/conf.d/sairo-api-route.conf" || bad "the rule is missing"; loads 1; fi
if case_ 'file changes while nginx answers only 400'; then echo 8083 3 > "$B/spoil-at-ask"; touch "$B/mtls"; restore_old; expect 2 "$OLDR" 'what nginx has read cannot be confirmed, do not reload or restart nginx'; loads 1; fi
if case_ 'file changes while the earlier route is judged'; then echo 8082 2 > "$B/spoil-at-ask"; echo 8081 > "$B/dies"; restore_old; expect 2 "$NEWR" 'what nginx has read cannot be confirmed, do not reload or restart nginx'; loads 2; fi
if case_ 'one zero byte at the end of a file'; then
  printf '\0' >> "$B/nginx/conf.d/sairo-api-route.conf"; run check; grep -q 'complete pair: NO' "$B/out" || bad "not seen"
  echo sairo-api-upstream.conf > "$B/mv-fails"; restore_old; expect 3 "$NEWR" 'in place and serve'; [ "$(tail -c 2 "$B/nginx/conf.d/sairo-api-route.conf" | od -An -tx1 | tr -d ' ')" = 7d0a ] || bad "the zero byte was kept"; loads 0
fi
if case_ 'nginx runs but reports no marker from the start'; then echo '0 none' > "$B/marker-turn"; restore_old; expect 2 "$NEWR" 'nothing was changed'; loads 0; fi
if case_ 'file changes after the change'; then touch "$B/spoil"; restore_old; expect 2 "$OLDR" 'what nginx has read cannot be confirmed, do not reload or restart nginx'; ! grep -q '# x' "$B/nginx/conf.d/sairo-api-route.conf" || bad "kept"; loads 1; fi
if case_ 'file changes after the way back'; then echo 8081 > "$B/dies"; echo 2 > "$B/spoil-at"; restore_old; expect 2 "$NEWR" 'what nginx has read cannot be confirmed, do not reload or restart nginx'; ! grep -q '# x' "$B/nginx/conf.d/sairo-api-route.conf" || bad "kept"; loads 2; fi
if case_ 'one rule is missing from the route file'; then
  sed -i /archive-grants/d "$B/nginx/conf.d/sairo-api-route.conf"; run check; grep -q 'complete pair: NO' "$B/out" || bad "not seen"; [ ! -s "$B/asked" ] || bad "the servers were asked"
  echo sairo-api-upstream.conf > "$B/mv-fails"; restore_old; expect 3 "$NEWR" 'in place and serve'; grep -q archive-grants "$B/nginx/conf.d/sairo-api-route.conf" || bad "the incomplete file was kept"; loads 0
fi
if case_ 'billing query prints idle and then fails'; then stopped; echo 1 > "$B/billing-exit"; restore_old; expect 1 "$NEWR" 'could not be confirmed just before the start'; unlogged '^start'; fresh; stopped; echo 0 > "$B/billing-exit"; restore_old; expect 1 "$NEWR" 'billing cycle has not ended'; unlogged '^start'; fi
if case_ 'signal between the two files is ignored'; then echo 'TERM sairo-api-route.conf' > "$B/mv-signal"; restore_old; expect 0 "$OLDR" serving; whole_disk; loads 1; fi
if case_ 'killed between the two files'; then
  echo 'KILL sairo-api-route.conf' > "$B/mv-signal"; restore_old
  [ "$rc" = 137 ] || bad "exit $rc"; route $NEWR || bad "the running route moved"; loads 0
  run check; grep -q 'running route: NO' "$B/out" && grep -q 'accepted by nginx -t' "$B/out" || bad "mixed files not shown"
  LEFT=$(new_files); [[ "$LEFT" =~ ^sairo-api-route\.conf\.new-[A-Za-z0-9]{6}$ ]] || bad "left $LEFT"
  before=$(disk_now; sha256sum "$B"/nginx/conf.d/*.new-*); restore_old; [ "$rc" = 1 ] && grep -q 'Wait 121s, then run check first' "$B/out" && grep -q 'do not reload or restart nginx' "$B/out" || bad "did not wait"
  [ "$before" = "$(disk_now; sha256sum "$B"/nginx/conf.d/*.new-*)" ] && [ "$(new_files)" = "$LEFT" ] || bad "files changed"
  before=$(sha256sum "$B"/nginx/conf.d/*.new-*); later 121; restore_old; expect 0 "$OLDR" serving; [ "$before" = "$(sha256sum "$B"/nginx/conf.d/*.new-*)" ] || bad "the file of the killed run changed"; untouched
fi
if case_ 'killed between the two files, same route again'; then echo 'KILL sairo-api-route.conf' > "$B/mv-signal"; restore_old; LEFT=$(new_files); later 121; run restore 8080 8082 $N $LOCK_END $N none; expect 0 "$NEWR" serving; whole_disk; fi
for reads in 10 11; do
  if case_ "new marker comes with read $reads"; then
    echo $reads > "$B/reload-slow"; restore_old; untouched
    if [ $reads = 10 ]; then expect 0 "$OLDR" serving; loads 1
    else unseen 1; echo 1 > "$B/reads-left"; run check; expect 0 "$OLDR" 'name the running route: yes'; fi
  fi
  if case_ "new marker comes with read $reads on the way back"; then
    echo x $reads > "$B/reload-slow"; echo 8081 > "$B/dies"; restore_old; untouched
    if [ $reads = 10 ]; then expect 3 "$NEWR" 'in place and serve'; loads 2; else unseen 2; fi
  fi
done
if case_ 'new marker is interrupted by a signal'; then echo 5 > "$B/reload-late"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'one 502 and then only 404'; then codes '502 404 404 404'; restore_old; expect 2 "$OLDR" 'is not confirmed'; loads 1; fi
if case_ 'answers through nginx break off'; then touch "$B/cut-through"; restore_old; expect 2 "$OLDR" '401 000 000 route-'; loads 1; fi
if case_ 'answers of a chosen server break off'; then echo 8083 > "$B/cut-at-test"; restore_old; expect 3 "$NEWR" '200 200 401 000 000 000'; loads 0; fi
if case_ 'the first part of the route file is not written'; then
  mkdir "$B/bin"; printf '#!/bin/bash\n[ $# = 0 ] || exec %s "$@"\nread -r first; case "$first" in map*) exit 1 ;; esac; echo "$first"; exec %s\n' "$(command -v cat)" "$(command -v cat)" > "$B/bin/cat"; chmod +x "$B/bin/cat"
  restore_old; expect 2 "$NEWR" 'the running route cannot be written again'; loads 0
fi
if case_ 'route file without its first part'; then sed -i '1,/^}$/d' "$B/nginx/conf.d/sairo-api-route.conf"; run check; grep -q 'complete pair: NO' "$B/out" || bad "not seen"; touch "$B/warming-8083"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; fi
if case_ 'interrupted while waiting for the billing cycle'; then stopped; echo billing-cycle:running:900 > "$B/billing"; touch "$B/term-at-billing"; restore_old; expect 1 "$NEWR" 'ended with 1'; ! grep -q 'started by this run' "$B/out" || bad "names a server that was not started"; unlogged '^start'; fi
if case_ 'the files cannot be completed'; then : > "$B/nginx/conf.d/sairo-api-route.conf"; echo sairo-api-route.conf > "$B/mv-never"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'do not reload or restart nginx' "$B/out" || bad "no warning"; route $NEWR || bad route; loads 0; fi
if case_ 'chosen server loses its overall health while the files are tested'; then echo 8083 > "$B/sick-at-test"; restore_old; expect 3 "$NEWR" 'answered 200 200 401 503 200 401'; untouched; loads 0; fi
if case_ 'earlier server has lost its overall health'; then echo 8081 > "$B/dies"; echo 8080 > "$B/sick-at-reload"; restore_old; expect 2 "$OLDR" 'do not answer, nginx was not reloaded'; whole_disk; loads 1; fi
cut_file() { : > "$B/nginx/conf.d/sairo-api-route.conf"; }
unchanged() { [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'nothing was changed, but the files' "$B/out" && grep -q 'do not reload or restart nginx' "$B/out" || bad "no warning"; [ ! -s "$B/nginx/conf.d/sairo-api-route.conf" ] || bad "written"; loads 0; }
if case_ 'refused over a cut file, servers not ready'; then cut_file; touch "$B/warming-8083"; restore_old; unchanged; fi
if case_ 'refused over a cut file, shared lock ended'; then cut_file; restore_old $((START + 599)); unchanged; fi
if case_ 'time passes while the files are copied'; then echo 400 > "$B/pass-at-sync"; restore_old $((START + 1019)); expect 1 "$NEWR" 'less than 620s'; loads 0; fi
if case_ 'time passes while the files are copied over a cut file'; then cut_file; echo 400 > "$B/pass-at-sync"; restore_old $((START + 1019)); unchanged; fi
if case_ 'nginx never answers 401 on this server'; then touch "$B/mtls"; restore_old; expect 2 "$OLDR" '401 400 400 route-'; untouched; loads 1; fi
if case_ 'one 404 and then three clean answers'; then codes 404; restore_old; expect 0 "$OLDR" '401 404 401 route-'; [ "$(grep -c 'api.boundary.invalid' "$B/asked")" = 8 ] || bad "not three clean answers in a row"; fi
if case_ 'one 502 and then three clean answers'; then codes '401 502'; restore_old; expect 0 "$OLDR" '401 502 401 route-'; [ "$(grep -c 'api.boundary.invalid' "$B/asked")" = 10 ] || bad "not three clean answers in a row"; fi
if case_ '404 returns again and again'; then codes '404 401 401 404 401 401 404'; restore_old; expect 2 "$OLDR" 'is not confirmed'; loads 1; fi
if case_ '502 stays'; then codes '502 502 502'; restore_old; expect 3 "$NEWR" 'in place and serve'; loads 2; fi
if case_ '404 after the way back is no success'; then touch "$B/mtls"; echo 8081 > "$B/dies"; restore_old; expect 2 "$NEWR" 'but are not confirmed to serve'; loads 2; fi
if case_ 'a deployment runs'; then touch "$B/busy"; restore_old; expect 1 "$NEWR" 'deployment is running'; fi
if case_ 'wrong image'; then run restore 8081 8083 $N $LOCK_END $N none; expect 1 "$NEWR" 'not a running or stopped instance'; fi
if case_ 'function missing from deploy.sh'; then sed -i s/^wait_for_billing_cycle/x/ "$B/sairo/deploy.sh"; restore_old; expect 1 "$NEWR" 'is missing'; fi
at() { "$REAL_DATE" -u -d "$1" +%s; }
if case_ 'outside the window'; then at 2027-01-10T05:00:00Z > "$B/now"; restore_old $(at 2027-01-11T22:00:00Z); expect 1 "$NEWR" 'less than 720s'; fi
if case_ 'after the final end'; then at 2027-01-11T16:00:00Z > "$B/now"; restore_old $(at 2027-01-11T22:00:00Z); expect 1 "$NEWR" 'less than 720s'; fi
if case_ 'shared lock ended'; then restore_old $((START + 599)); expect 1 "$NEWR" 'less than 720s'; fi
if case_ 'lock too short to start servers'; then stopped; restore_old $((START + 1199)); expect 1 "$NEWR" 'not started again'; unlogged '^start'; fi
if case_ 'time passes before the change'; then stopped; echo 660 > "$B/pass-at-start"; restore_old $((START + 1380)); expect 2 "$NEWR" 'less than 1170s'; loads 0; fi
if case_ 'too little time for the change'; then echo 60 > "$B/skew"; restore_old $((START + 725)); expect 1 "$NEWR" 'less than 720s'; loads 0; fi
if case_ 'clocks differ too much'; then echo 62 > "$B/skew"; restore_old; expect 1 "$NEWR" 'less than 720s'; loads 0; fi
if case_ 'slower server clock does not lengthen the time'; then echo 60 > "$B/skew"; echo 50 > "$B/pass-at-sync"; restore_old $((START + 780)); expect 0 "$OLDR" serving; fresh; echo 60 > "$B/skew"; echo 110 > "$B/pass-at-sync"; restore_old $((START + 780)); expect 1 "$NEWR" 'less than 620s'; loads 0; fi
if case_ 'time passes before the reload'; then echo 200 > "$B/pass-at-nginx"; restore_old $((START + 740)); expect 3 "$NEWR" 'less than 550s'; whole_disk; loads 0; fi
if case_ 'time passes during the last comparison'; then echo 5 200 > "$B/pass-at-group"; restore_old $((START + 740)); [ ! -f "$B/pass-at-group" ] || bad "no comparison"; expect 3 "$NEWR" 'less than 550s'; whole_disk; loads 0; fi
if case_ 'time ends after the change'; then echo 8081 > "$B/dies"; echo 20000 > "$B/pass-at-reload"; restore_old; expect 3 "$NEWR" 'in place and serve'; loads 2; fi
for image in old new; do
  if case_ "$image image is below the schema of the database"; then
    echo 168 v1 > "$B/labels-$image"; if [ $image = old ]; then stopped; restore_old; else run restore 8080 8082 $N $LOCK_END $N none; fi
    expect 1 "$NEWR" 'is not allowed on this database'; unlogged '^start'; loads 0
  fi
done
if case_ 'image without the gate labels'; then echo 169 none > "$B/labels-old"; restore_old; expect 1 "$NEWR" 'is not allowed on this database'; loads 0; fi
if case_ 'no schema floor is recorded'; then rm "$B/sairo/minimum-runtime-schema"; echo 168 v1 > "$B/labels-old"; restore_old; expect 1 "$NEWR" 'is not recorded or cannot be read'; unlogged '^start'; loads 0; fi
if case_ 'no schema floor is recorded and the image would fit'; then rm "$B/sairo/minimum-runtime-schema"; stopped; restore_old; expect 1 "$NEWR" 'is not recorded or cannot be read'; unlogged '^start'; loads 0; fi
for server in sairo-api-alt-1 sairo-api-ops-alt-1; do
  if case_ "$server is another build under the same tag"; then stopped; echo "sha256:$(printf '9%.0s' {1..64})" > "$B/build-$server"; restore_old; expect 1 "$NEWR" "$server is not confirmed to run the same build"; unlogged '^start'; loads 0; fi
done
if case_ 'build of the chosen servers cannot be read'; then stopped; touch "$B/build-fails"; restore_old; expect 1 "$NEWR" 'is not confirmed to run the same build'; unlogged '^start'; loads 0; fi
for server in sairo-api-1 sairo-api-ops-1; do
  if case_ "earlier $server is another build under the same tag"; then echo "sha256:$(printf '9%.0s' {1..64})" > "$B/build-$server"; echo 8081 > "$B/dies"; restore_old; expect 2 "$OLDR" 'the earlier servers are not put back'; loads 1; fi
done
if case_ 'the released image before the change is below the schema'; then echo 168 v1 > "$B/labels-new"; echo 8081 > "$B/dies"; restore_old; expect 2 "$OLDR" 'the earlier servers are not put back'; loads 1; fi
if case_ 'files refused while the earlier image is below the schema'; then echo 168 v1 > "$B/labels-new"; touch "$B/reject"; restore_old; expect 3 "$NEWR" 'is not confirmed to fit this database'; whole_disk; loads 0; fi
if case_ 'files refused while the earlier image fits'; then touch "$B/reject"; restore_old; expect 3 "$NEWR" 'in place and serve'; ! grep -q 'is not confirmed to fit' "$B/out" || bad "warned"; loads 0; fi
if case_ 'route changes before the first start'; then stopped; echo "1 route-${O:0:12}-8081-8083-9" > "$B/marker-turn"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'the running route changed or cannot be read, sairo-api-ops-alt-1 was not started' "$B/out" || bad "no reason"; unlogged '^start'; loads 0; fi
if case_ 'route changes before the second start'; then stopped; echo "2 route-${O:0:12}-8081-8083-9" > "$B/marker-turn"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'the running route changed or cannot be read, sairo-api-alt-1 was not started' "$B/out" || bad "no reason"; logged 'start sairo-api-ops-alt-1'; unlogged 'start sairo-api-alt-1'; loads 0; fi
if case_ 'route cannot be read before the start'; then stopped; echo '1 none' > "$B/marker-turn"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'the running route changed or cannot be read' "$B/out" || bad "no reason"; unlogged '^start'; loads 0; fi
if case_ 'unreadable schema floor'; then echo x > "$B/sairo/minimum-runtime-schema"; restore_old; expect 1 "$NEWR" 'is not recorded or cannot be read'; loads 0; fi
for bytes in '1\0009\n' '169\000\n' '169\n\000' '\000169\n' '169\n\n' '169 \n' '0169\n' '169\r\n' '' '1\n' '16\n' '19\n' '1' '16'; do
  if case_ "damaged schema floor [$bytes]"; then printf "$bytes" > "$B/sairo/minimum-runtime-schema"; echo 132 v1 > "$B/labels-old"; stopped; restore_old; expect 1 "$NEWR" 'is not recorded or cannot be read'; unlogged '^start'; loads 0; fi
done
if case_ 'schema floor of the version before the first step'; then echo 132 > "$B/sairo/minimum-runtime-schema"; echo 132 v1 > "$B/labels-old"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'refused before the earlier files are kept'; then echo 168 v1 > "$B/labels-old"; restore_old; expect 1 "$NEWR" 'is not allowed on this database'; ! grep -q 'earlier files in' "$B/out" || bad "names files that were not kept"; loads 0; fi
if case_ 'refused after the earlier files are kept'; then touch "$B/warming-8083"; restore_old; expect 1 "$NEWR" 'are not ready'; kept=$(sed -n 's/.*, earlier files in //p' "$B/out"); [ -n "$kept" ] && [ -s "$kept/earlier/upstream" ] && [ -s "$kept/earlier/route" ] || bad "the kept files are not named"; loads 0; fi
if case_ 'schema floor without its line end'; then printf 169 > "$B/sairo/minimum-runtime-schema"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'the schema floor that was read first is used for the way back'; then echo 100 > "$B/floor-later"; echo 168 v1 > "$B/labels-new"; echo 8081 > "$B/dies"; restore_old; [ ! -f "$B/floor-later" ] || bad "not reached"; expect 2 "$OLDR" 'the earlier servers are not put back'; loads 1; fi
late_reload() { conf "$O" 8081 8083; cp -r "$B/nginx/conf.d" "$B/read"; echo $1 > "$B/reads-left"; }
if case_ 'a late reload ends just before the files are replaced'; then late_reload 2; before=$(disk_now); restore_old; expect 1 "$OLDR" 'the running route is no longer route-1.*the files were not replaced'; [ "$before" = "$(disk_now)" ] || bad "files changed"; untouched; loads 0; fi
for file in upstream route; do
  if case_ "a late reload ends after replacing the $file file fails"; then
    late_reload 3; before=$(disk_now); echo "sairo-api-$file.conf" > "$B/mv-fails"; restore_old; unseen 0; route $OLDR || bad route
    grep -q 'the running route is no longer route-1' "$B/out" || bad "no reason"; ! grep -q "route-${N:0:12}" "$B/nginx/conf.d/sairo-api-upstream.conf" || bad "the former files were written"
    [ $file = route ] || [ "$before" = "$(disk_now)" ] || bad "files changed"; [ "$(new_files)" = "$LEFT" ] || bad "new files: $(new_files)"
  fi
done
if case_ 'marker is silent once just before the files are replaced'; then echo '1 none once' > "$B/marker-turn"; before=$(disk_now); restore_old; expect 1 "$NEWR" 'cannot be read, the files were not replaced'; [ "$before" = "$(disk_now)" ] || bad "files changed"; loads 0; fi
if case_ 'marker stays silent just before the files are replaced'; then echo '1 none' > "$B/marker-turn"; before=$(disk_now); restore_old; expect 2 "$NEWR" 'nothing was changed, but the files'; [ "$before" = "$(disk_now)" ] || bad "files changed"; loads 0; fi
if case_ 'marker is silent once before the running pair is written again'; then : > "$B/nginx/conf.d/sairo-api-route.conf"; echo '2 none once' > "$B/marker-turn"; echo sairo-api-upstream.conf > "$B/mv-fails"; restore_old; [ ! -f "$B/marker-turn" ] || bad "not silent"; expect 3 "$NEWR" 'in place and serve'; whole_disk; loads 0; fi
mixed() { grep -q "route-${O:0:12}-8081-8083" "$B/nginx/conf.d/sairo-api-upstream.conf" && grep -q '127.0.0.1:8082 ' "$B/nginx/conf.d/sairo-api-route.conf" || bad "the files were replaced again"; }
half_fails() { echo sairo-api-route.conf > "$B/mv-fails"; echo "$1" > "$B/marker-turn"; restore_old; [ ! -f "$B/mv-fails" ] || bad "not reached"; }
if case_ 'marker is silent once after only the first file was replaced'; then half_fails '2 none once'; [ ! -f "$B/marker-turn" ] || bad "not silent"; expect 3 "$NEWR" 'in place and serve'; whole_disk; untouched; loads 0; fi
if case_ 'marker stays silent after only the first file was replaced'; then half_fails '2 none'; unseen 0; route $NEWR || bad route; mixed; fi
if case_ 'another marker once after only the first file was replaced'; then half_fails '2 route-333333333333-8081-8083-7 once'; unseen 0; route $NEWR || bad route; mixed; fi
if case_ 'marker is silent once after only the first file was replaced on the way back'; then
  echo 8081 > "$B/dies"; echo 'sairo-api-route.conf 2' > "$B/mv-fails"; echo '8 none once' > "$B/marker-later"; restore_old
  [ ! -f "$B/mv-fails" ] && [ ! -f "$B/marker-turn" ] || bad "not reached"; expect 2 "$OLDR" 'is not confirmed to serve'; whole_disk; untouched; loads 1
fi
if case_ 'earlier files fail once more after the new server died'; then
  echo '8083 1' > "$B/dies-at-test"; echo 'sairo-api-route.conf 2' > "$B/mv-fails"; restore_old
  [ ! -f "$B/mv-fails" ] || bad "not reached"; expect 3 "$NEWR" 'in place and serve'; whole_disk; untouched; loads 0
fi
if case_ 'marker is silent once after the new server died'; then
  echo '8083 1' > "$B/dies-at-test"; echo '2 none once' > "$B/marker-turn"; restore_old
  [ ! -f "$B/marker-turn" ] || bad "not silent"; expect 3 "$NEWR" 'in place and serve'; whole_disk; untouched; loads 0
fi
for way in there back; do
  for stop in half refused dead altered late; do
    for fault in 'marker once' 'marker at the last look' 'upstream once' 'upstream twice' 'upstream always' 'route once' 'route twice' 'route always' 'marker stays silent' 'another marker'; do
      [ "$way $stop" != 'back late' ] || continue
      if case_ "stopped on the way $way, $stop, then $fault"; then
        if [ $way = there ]; then move=1 reads=2 turn=marker-turn now=$NEWR pair=earlier; else move=2 reads=8 turn=marker-later now=$OLDR pair=next; echo 8081 > "$B/dies"; fi
        plan=""; lock=$LOCK_END; next=$((move + 1))
        case "$way $stop" in
          *half) plan="route:$move" ;;
          *refused) echo $move > "$B/reject-at" ;;
          'there dead') echo '8083 1' > "$B/dies-at-test" ;;
          'back dead') echo '8082 2' > "$B/dies-at-test" ;;
          'there altered') echo '8083 2' > "$B/spoil-at-ask" ;;
          'back altered') echo '8082 1' > "$B/spoil-at-ask" ;;
          *late) echo 200 > "$B/pass-at-nginx"; lock=$((START + 740)) ;;
        esac
        fixed=true
        case "$fault" in
          'marker once') echo "$reads none once" > "$B/$turn" ;;
          'marker at the last look') echo "$((reads + 1)) none once" > "$B/$turn" ;;
          'upstream once') plan="$plan upstream:$next" ;;
          'upstream twice') plan="$plan upstream:$next upstream:$((next + 1))" ;;
          'upstream always') plan="$plan upstream:$next upstream:$((next + 1)) upstream:$((next + 2))"; fixed=false ;;
          'route once') plan="$plan route:$next" ;;
          'route twice') plan="$plan route:$next route:$((next + 1))" ;;
          'route always') plan="$plan route:$next route:$((next + 1)) route:$((next + 2))"; fixed=false ;;
          'marker stays silent') echo "$reads none" > "$B/$turn"; fixed=false ;;
          'another marker') echo "$reads route-333333333333-8081-8083-7 once" > "$B/$turn"; fixed=false ;;
        esac
        echo "$plan" > "$B/mv-at"; restore_old $lock
        tried=$(wc -w <<<"$plan")
        case "$stop $fault" in 'half route twice' | 'half route always') tried=2 fixed=true ;; esac
        [ "$tried" = "$(cat "$B/moves-failed" 2>/dev/null | wc -l)" ] || bad "not every failure was reached"
        case "$fault" in *once | *look | another*) [ ! -f "$B/marker-turn" ] || bad "the marker was not asked" ;; esac
        for left in reject-at dies-at-test spoil-at-ask pass-at-nginx; do [ ! -f "$B/$left" ] || bad "$left was not reached"; done
        untouched; loads $((move - 1))
        if [ $fixed = true ]; then
          if [ $way = there ]; then expect 3 "$now" 'in place and serve'; else expect 2 "$now" 'is not confirmed to serve'; fi
          whole_disk; grep -q archive-grants "$B/nginx/conf.d/sairo-api-route.conf" || bad "the rule is missing"
          ! grep -q 'do not reload or restart nginx' "$B/out" || bad "warned"
          kept=$(sed -n 's/.*, earlier files in //p' "$B/out")
          for file in upstream route; do cmp "$kept/$pair/$file" "$B/nginx/conf.d/sairo-api-$file.conf" || bad "the $file file is not the one of the running route"; done
        else
          [ "$rc" = 2 ] || bad "exit $rc"; route $now || bad route
          grep -q 'what nginx has read cannot be confirmed, do not reload or restart nginx' "$B/out" || bad "no warning"
          [ "$(new_files)" = "$LEFT" ] || bad "new files: $(new_files)"
          case "$fault" in *always) run check; grep -q 'name the running route: NO' "$B/out" || bad "the other files were not there" ;; esac
        fi
      fi
    done
  done
done
for late in comes never; do
  if case_ "run again after a reload that was not confirmed and $late later"; then
    touch "$B/reload-pending" "$B/only-renamed"; restore_old; unseen 1; route $NEWR || bad route; before=$(disk_now)
    echo 'sairo-api-route.conf' > "$B/mv-fails"
    restore_old; waits 121; route $NEWR || bad route; later 120; stopped; restore_old; waits 1; unlogged '^start'; loads 1; sed -i s/exited/running/ "$B"/state-*alt-1
    if [ $late = comes ]; then rm "$B/pending"; ( . "$STUBS"; load "$B/nginx/conf.d" ); else rm "$B/pending"; fi
    rm "$B/mv-fails"; later 1; run check; [ $rc = 0 ] || bad "check $rc"; restore_old; expect 0 "$OLDR" serving; whole_disk; untouched; loads 2
  fi
done
if case_ 'files that were just changed and match the running route wait too'; then
  restore_old; expect 0 "$OLDR" serving; before=$(disk_now); run restore 8080 8082 $N $LOCK_END $N $O; calm "$OLDR" 121
  later 120; run restore 8080 8082 $N $LOCK_END $N $O; calm "$OLDR" 1; loads 1
  later 1; run restore 8080 8082 $N $LOCK_END $N $O; expect 0 "$NEWR" serving; loads 2
fi
for file in upstream route; do
  if case_ "a deployment put the former $file file back and its reload is still to come"; then
    cat "$B/now" > "$B/changed-sairo-api-$file.conf"; touch "$B/only-renamed" "$B/pending"; before=$(disk_now); restore_old; calm "$NEWR" 121; loads 0
    [ -f "$B/pending" ] || bad "a file was replaced"; rm "$B/pending"; ( . "$STUBS"; load "$B/nginx/conf.d" )
    later 121; restore_old; expect 0 "$OLDR" serving; whole_disk; loads 1
  fi
  for fault in '124' '1 error' '1 denied' '1 other' '2 absent'; do
    path=$B/nginx/conf.d/sairo-api-$file.conf
    case "$fault" in
      124) says=124 ;;
      '1 error') says="1 stat: cannot statx '$path': Input/output error" ;;
      '1 denied') says="1 stat: cannot statx '$path': Permission denied" ;;
      '1 other') says="1 stat: cannot statx '$path.other': No such file or directory" ;;
      '2 absent') says="2 stat: cannot statx '$path': No such file or directory" ;;
    esac
    if case_ "looking at the $file file ends with $fault"; then
      : > "$path"; cat "$B/now" > "$B/changed-sairo-api-$file.conf"; echo "0 $says" > "$B/stat-says-sairo-api-$file.conf"
      before=$(disk_now); restore_old; refused_early "sairo-api-$file.conf or the time of its last change cannot be read"; loads 0
    fi
    if case_ "looking at the $file file ends with $fault just before the first replacement"; then
      echo "1 $says" > "$B/stat-says-sairo-api-$file.conf"; before=$(disk_now); restore_old; expect 1 "$NEWR" "sairo-api-$file.conf or the time of its last change cannot be read"
      [ "$before" = "$(disk_now)" ] || bad "files changed"; grep -q 'could not be replaced' "$B/out" || bad "not reached"; loads 0
    fi
    if case_ "looking at the new $file file of a killed run ends with $fault"; then
      echo x > "$path.new"; echo "0 ${says//.conf/.conf.new}" > "$B/stat-says-sairo-api-$file.conf.new"; LEFT=sairo-api-$file.conf.new; stopped; restore_old
      expect 0 "$OLDR" serving; logged 'start sairo-api-ops-alt-1'; logged 'start sairo-api-alt-1'; whole_disk; loads 1
      [ "$(cat "$path.new")" = x ] || bad "the file of the killed run was touched"
    fi
    if case_ "check looks at the $file file and it ends with $fault"; then
      echo "0 $says" > "$B/stat-says-sairo-api-$file.conf"; run check; [ "$rc" = 0 ] && grep -q "sairo-api-$file.conf: could not be read" "$B/out" && ! grep -q MISSING "$B/out" || bad "shown as known"; loads 0
    fi
  done
  if case_ "a run was killed before the missing $file file was written"; then
    rm "$B/nginx/conf.d/sairo-api-$file.conf"; echo 'KILL sairo-api-upstream.conf' > "$B/mv-signal"; restore_old; [ "$rc" = 137 ] || bad "exit $rc"
    cat "$B/now" > "$B/changed-conf.d"; later 120; restore_old; [ "$rc" = 1 ] && grep -q 'Wait 1s, then' "$B/out" || bad "did not wait"
    LEFT=$(new_files); [ "$(wc -l <<<"$LEFT")" = 2 ] || bad "the files of the killed run were removed"; loads 0
    later 1; restore_old; expect 0 "$OLDR" serving; whole_disk; loads 1
  fi
  if case_ "only the new files of this run are removed, $file was there"; then
    LEFT=sairo-api-$file.conf.new; echo x > "$B/nginx/conf.d/$LEFT"; echo 400 > "$B/pass-at-sync"; restore_old $((START + 1019)); [ "$rc" = 1 ] && grep -q 'less than 620s' "$B/out" || bad "exit $rc"
    [ "$(new_files)" = "$LEFT" ] && [ "$(cat "$B/nginx/conf.d/$LEFT")" = x ] || bad "$(ls "$B"/nginx/conf.d)"; loads 0
  fi
done
for name in sairo-api-route.conf.new-AbCd12 .sairo-api-route.conf.AbCd12; do
if case_ "a file of a killed run would hold up the search for the sites, $name"; then
  case $name in .*) LEFT="" ;; *) LEFT=$name ;; esac
  echo 'proxy_pass http://$sairo_upstream;' > "$B/nginx/conf.d/$name"; mkdir "$B/bin"
  printf '#!/bin/bash\nif [ "$1" = -slE ] && %s "$@" | %s -q "AbCd12"; then exit 124; fi\nexec %s "$@"\n' "$(type -P grep)" "$(type -P grep)" "$(type -P grep)" > "$B/bin/grep"; chmod +x "$B/bin/grep"
  stopped; restore_old; expect 0 "$OLDR" serving; logged 'start sairo-api-alt-1'; loads 1
  rm "$B/nginx/sites-enabled/api"; later 121; run restore 8080 8082 $N $LOCK_END $N $O; expect 1 "$OLDR" 'no site uses the managed route'; loads 1
fi
done
for line in '# proxy_pass http://$sairo_upstream;' 'proxy_pass http://127.0.0.1:8080; # proxy_pass http://$sairo_upstream;' 'proxy_pass http://$sairo_upstream_old;'; do
  if case_ "a site that does not use the managed route, $line"; then echo "$line" > "$B/nginx/sites-available/api"; stopped; restore_old; expect 1 "$NEWR" 'no site uses the managed route'; unlogged '^start'; loads 0; fi
done
if case_ 'the site of the managed route is not enabled'; then
  cp "$B/nginx/sites-available/api" "$B/nginx/sites-available/api.bak"; echo 'proxy_pass http://127.0.0.1:8080;' > "$B/nginx/sites-available/api"; stopped; restore_old; expect 1 "$NEWR" 'no site uses the managed route'; unlogged '^start'; loads 0
fi
if case_ 'the site is a file in conf.d'; then rm "$B/nginx/sites-enabled/api"; mv "$B/nginx/sites-available/api" "$B/nginx/conf.d/site.conf"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'a site with more spaces in front of the managed route'; then printf 'location / {\n\t proxy_pass \t http://$sairo_upstream ;\n}\n' > "$B/nginx/sites-available/api"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'the closing braces cannot be counted in time during check'; then
  echo '0 grep -c' > "$B/slow"; run check; [ "$rc" = 0 ] && [ "$(grep -c 'closing braces unreadable, ports 80' "$B/out")" = 2 ] || bad "shown as known"
  rm "$B/slow"; : > "$B/nginx/conf.d/sairo-api-route.conf"; run check; grep -q 'sairo-api-route.conf: 0 bytes, closing braces 0, ports' "$B/out" || bad "no count"; loads 0
fi
if case_ 'a missing file is shown as missing by check'; then rm "$B/nginx/conf.d/sairo-api-route.conf"; run check; [ "$rc" = 0 ] && grep -q 'sairo-api-route.conf: MISSING' "$B/out" && ! grep -q 'conf: could not be read' "$B/out" || bad "not seen"; loads 0; fi
open_schema() { sed -i 's/^runtime_schema_allows() {$/&\n  return 0/' "$B/sairo/deploy.sh"; [ "$(grep -A1 '^runtime_schema_allows() {$' "$B/sairo/deploy.sh" | tail -n 1)" = '  return 0' ] || bad "not prepared"; }
if case_ 'the schema is compared by this tool, for the chosen image'; then open_schema; stopped; echo 132 v1 > "$B/labels-old"; restore_old; expect 1 "$NEWR" 'is not confirmed to serve a database of schema 169'; unlogged '^start'; loads 0; fi
if case_ 'the schema is compared by this tool, for the way back'; then open_schema; echo 168 v1 > "$B/labels-new"; echo 8081 > "$B/dies"; restore_old; expect 2 "$OLDR" 'the earlier servers are not put back'; loads 1; fi
if case_ 'interrupted while the last change of an old cut file is read'; then cut_file; touch "$B/term-at-stat"; restore_old; [ ! -f "$B/term-at-stat" ] || bad "not reached"; unchanged; fi
if case_ 'the folder of a missing file cannot be read'; then
  rm "$B/nginx/conf.d/sairo-api-route.conf"; echo "0 1 stat: cannot statx '$B/nginx/conf.d': No such file or directory" > "$B/stat-says-conf.d"; before=$(disk_now); restore_old; refused_early "nginx/conf.d or the time of its last change cannot be read"; loads 0
fi
if case_ 'words of the real stat'; then
  eval "$(awk '/^(quick|changed_at)\(\) \{/ {on=1} on {print} on && /\}$/ && (/^quick/ || /^}$/) {on=0}' "$HERE/route_fix.sh")"; : > "$B/out"
  LC_ALL=C command stat -L -c %Y "$B/none" > "$B/out" 2>&1; cat "$B/out"; stat --version | head -n 1
  status=0; changed_at "$B/none" > /dev/null || status=$?; [ $status = 1 ] || bad "a missing file gives $status"
  status=0; changed_at "$B/now/none" > /dev/null || status=$?; [ $status = 2 ] || bad "a file below a file gives $status"
  status=0; changed_at "$B/$(printf 'x%.0s' {1..300})" > /dev/null || status=$?; [ $status = 2 ] || bad "a name that is too long gives $status"
  [[ "$(changed_at "$B/now")" =~ ^[0-9]{10}$ ]] || bad "no time"; ln -s "$B/now/none" "$B/link"; status=0; changed_at "$B/link" > /dev/null || status=$?; [ $status = 2 ] || bad "a link that cannot be followed gives $status"
  unset -f quick changed_at; count=$((count + 1))
fi
if case_ 'deploy.sh stamps a file that it puts back'; then
  ( eval "$(awk '$0 == "install_nginx_file() {" {on=1} on {print} on && /^}$/ {exit}' "$DEPLOY")"
    echo x > "$B/former"; touch -d '2020-01-01' "$B/former"; from=$("$REAL_DATE" +%s); install_nginx_file "$B/former" "$B/nginx/conf.d/sairo-api-route.conf" || exit 1
    read -r written renamed < <(stat -c '%Y %Z' "$B/nginx/conf.d/sairo-api-route.conf"); [ "$written" -lt "$from" ] && [ "$renamed" -ge "$from" ] ); [ $? = 0 ] || { : > "$B/out"; bad "the time was not renewed"; }
  count=$((count + 1))
fi
for file in upstream route; do
  if case_ "the $file file was cut a moment ago"; then
    : > "$B/nginx/conf.d/sairo-api-$file.conf"; cat "$B/now" > "$B/changed-sairo-api-$file.conf"; before=$(disk_now); later 50; restore_old; waits 71; loads 0
    later 71; restore_old; expect 0 "$OLDR" serving; whole_disk; loads 1
  fi
  if case_ "the last change of the $file file is in the future"; then
    : > "$B/nginx/conf.d/sairo-api-route.conf"; echo $((START + 1)) > "$B/changed-sairo-api-$file.conf"; before=$(disk_now); restore_old; refused_early "sairo-api-$file.conf is in the future"; loads 0
  fi
  if case_ "the last change of the $file file cannot be read"; then
    : > "$B/nginx/conf.d/sairo-api-route.conf"; echo "0 0" > "$B/stat-says-sairo-api-$file.conf"; before=$(disk_now); restore_old; refused_early "sairo-api-$file.conf or the time of its last change cannot be read"; loads 0
  fi
  if case_ "the $file file is missing"; then
    rm "$B/nginx/conf.d/sairo-api-$file.conf"; cat "$B/now" > "$B/changed-conf.d"; before=$(disk_now); restore_old; waits 121; loads 0
    later 121; restore_old; expect 0 "$OLDR" serving; whole_disk; loads 1
  fi
done
if case_ 'both files are missing and the folder changes while the new ones are written'; then
  rm "$B"/nginx/conf.d/*.conf; touch "$B/folder-at-sync"; restore_old; [ ! -f "$B/folder-at-sync" ] || bad "not reached"; expect 0 "$OLDR" serving; whole_disk; loads 1
fi
if case_ 'a cut file changes again just before the first replacement'; then
  : > "$B/nginx/conf.d/sairo-api-route.conf"; touch "$B/change-at-sync"; before=$(disk_now); restore_old; waits 121; [ ! -f "$B/change-at-sync" ] || bad "not reached"; loads 0
fi
if case_ 'only the member server is stopped and the database secret cannot be read'; then
  echo "exited - r.x/sairo-be:$O" > "$B/state-sairo-api-alt-1"; touch "$B/aws-fails"; restore_old; expect 0 "$OLDR" serving; logged 'start sairo-api-alt-1'; untouched; loads 1
fi
if case_ 'the operator server is stopped and the database secret cannot be read'; then
  echo "exited - r.x/sairo-be:$O" > "$B/state-sairo-api-ops-alt-1"; touch "$B/aws-fails"; restore_old; expect 1 "$NEWR" 'no database address'; unlogged '^start'; loads 0
fi
if case_ 'schema floor breaks off while it is read'; then
  mkdir "$B/bin"; printf '#!/bin/bash\ncase "$*" in *minimum-runtime-schema*) echo 16; exit 1 ;; esac; exec %s "$@"\n' "$(command -v cat)" > "$B/bin/cat"; chmod +x "$B/bin/cat"
  echo 168 v1 > "$B/labels-old"; restore_old; expect 1 "$NEWR" 'is not recorded or cannot be read'; loads 0
fi
if case_ 'interrupted while a started server is asked'; then stopped; echo 1 > "$B/term-at-ask"; restore_old; expect 2 "$NEWR" "started by this run: sairo-api-alt-1 is now 'running"; loads 0; fi
if case_ 'compatibility check missing from deploy.sh'; then sed -i s/^split_rollback_allows/x/ "$B/sairo/deploy.sh"; restore_old; expect 1 "$NEWR" 'is missing'; loads 0; fi
if case_ 'state of nginx cannot be read and no marker'; then
  for status in 124 137 4; do
    fresh; echo '0 none' > "$B/marker-turn"; echo $status > "$B/active-hangs"; restore_old; [ "$rc" = 2 ] || bad "exit $rc"; grep -q 'do not reload or restart nginx' "$B/out" || bad "no warning"; loads 0
    run check; grep -q 'nginx process: could not be read' "$B/out" || bad "shown as known"
  done
fi
half() { conf "$N" $1 $2; ( . "$STUBS"; systemctl reload ); : > "$B/log"; }
if case_ 'half changed 8080-8083 to the old pair'; then half 8080 8083; restore_old; expect 0 "$OLDR" serving; untouched; loads 1; fi
if case_ 'half changed 8081-8082 to the old pair, 8083 stopped'; then half 8081 8082; sed -i s/running/exited/ "$B/state-sairo-api-ops-alt-1"; restore_old; expect 0 "$OLDR" serving; logged 'start sairo-api-ops-alt-1'; untouched; loads 1; fi
if case_ 'half changed 8081-8082 with a dead new operator'; then half 8081 8082; touch "$B/dead-8082"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'half changed 8081-8082, old operator dies'; then half 8081 8082; echo 8083 > "$B/dies"; restore_old; expect 3 "$N 8081 8082" 'in place and serve'; loads 2; fi
if case_ 'dead new servers to the stopped old pair'; then stopped; touch "$B/dead-8080" "$B/dead-8082"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
for before in none "$O" "$(printf '4%.0s' {1..40})"; do
  if case_ "half changed 8081-8082 to the new pair, 8080 dies, image before ${before:0:4}"; then
    half 8081 8082; echo 8080 > "$B/dies"; run restore 8080 8082 $N $LOCK_END $N $before
    if [ $before = $O ]; then expect 3 "$N 8081 8082" 'in place and serve'; loads 2; else expect 2 "$NEWR" 'the earlier servers are not put back'; loads 1; fi
  fi
done
if case_ 'half changed, 8080 dies, the earlier image is below the schema'; then half 8081 8082; echo 8080 > "$B/dies"; echo 168 v1 > "$B/labels-old"; run restore 8080 8082 $N $LOCK_END $N $O; expect 2 "$NEWR" 'the earlier servers are not put back'; loads 1; fi
if case_ 'the running route has the small number 3'; then
  conf "$O" 8081 8083; sed -i 's/-8081-8083-5"/-8081-8083-3"/' "$B/nginx/conf.d/sairo-api-upstream.conf"; ( . "$STUBS"; systemctl reload ); : > "$B/log"; [ "$(cat "$B/marker")" = "route-${O:0:12}-8081-8083-3" ] || bad "marker $(cat "$B/marker")"
  run check; grep -q 'running route: yes' "$B/out" || bad "the pair with the number 3 is not recognised"; : > "$B/nginx/conf.d/sairo-api-route.conf"
  echo 8080 > "$B/dies"; run restore 8080 8082 $N $LOCK_END $N $O; expect 3 "$OLDR" 'in place and serve'; loads 2; same=$(cat "$B/marker"); [ "${same##*-}" -gt 1000000000 ] || bad "marker $same"
  rm "$B/dead-8080"; later 121; run restore 8080 8082 $N $LOCK_END $N none; expect 0 "$NEWR" serving
fi
for extra in _more ^more '~' ^; do
  if case_ "marker with more text once while the new route is judged, $extra"; then echo "4 route-${O:0:12}-8081-8083-$START$extra once" > "$B/marker-later"; restore_old; expect 2 "$OLDR" '401 401 401 unreadable'; unseen 1; judged; fi
done
if case_ 'marker with more text from the start'; then echo "0 route-${N:0:12}-8080-8082-5_more" > "$B/marker-turn"; restore_old; expect 2 "$NEWR" 'the running route unreadable is not understood'; loads 0; fi
if case_ 'the files cannot be read in time after a refusal'; then echo 6 'cmp -s -' > "$B/slow"; touch "$B/warming-8083"; restore_old; expect 2 "$NEWR" 'nothing was changed, but the files'; loads 0; fi
if case_ 'the last good image cannot be read in time'; then echo 0 last-good-tag > "$B/slow"; restore_old; expect 0 "$OLDR" 'it stays unreadable'; loads 1; fi
if case_ 'state of a server outside the route cannot be read'; then echo 0 'State.Status*sairo-api-ops-1' > "$B/slow"; restore_old; expect 0 "$OLDR" 'sairo-api-ops-1 is outside the route and its state could not be read'; fi
if case_ 'state of a server outside the route is printed and then fails'; then sed -i s/running/exited/ "$B/state-sairo-api-ops-1"; touch "$B/slow-late"; echo 0 'State.Status*sairo-api-ops-1' > "$B/slow"; restore_old; expect 0 "$OLDR" 'sairo-api-ops-1 is outside the route and its state could not be read'; fi
if case_ 'a server outside the route does not exist'; then touch "$B/absent-sairo-api-ops-1"; restore_old; expect 0 "$OLDR" serving; ! grep -q 'sairo-api-ops-1 is outside' "$B/out" || bad "named"; run check; grep -q '8082 api-ops: missing' "$B/out" || bad "not shown as missing"; rm "$B/sairo/last-good-tag"; run check; grep -q 'last good: none, verified 1' "$B/out" || bad "missing last good"; fi
for why in exists ps-fails; do
  if case_ "a failed inspect is not taken as no server, $why"; then touch "$B/absent-sairo-api-ops-1" "$B/$why"; restore_old; expect 0 "$OLDR" 'sairo-api-ops-1 is outside the route and its state could not be read'; fi
done
if case_ 'state of a server that could not be started is printed and then fails'; then stopped; touch "$B/start-fails" "$B/slow-late"; echo 1 'State.Status*sairo-api-ops-alt-1' > "$B/slow"; restore_old; expect 2 "$NEWR" "sairo-api-ops-alt-1 is now 'unknown"; loads 0; fi
if case_ 'state of a chosen server cannot be read'; then echo 0 'State.Status*sairo-api-ops-alt-1' > "$B/slow"; restore_old; expect 1 "$NEWR" "sairo-api-ops-alt-1 is 'unknown"; loads 0; fi
if case_ 'complete files of another route'; then conf "$O" 8081 8083; run check; grep -q 'complete pair: yes' "$B/out" && grep -q 'running route: NO' "$B/out" || bad "not seen"; restore_old; expect 0 "$OLDR" serving; fi
if case_ 'the run itself is about to end'; then echo 2890 > "$B/pass-at-sync"; restore_old; expect 1 "$NEWR" 'less than 620s'; loads 0; fresh; echo 2780 > "$B/pass-at-sync"; restore_old; expect 0 "$OLDR" serving; loads 1; fi
if case_ 'the run itself is about to end just before the reload'; then echo 2960 > "$B/pass-at-nginx"; restore_old; expect 3 "$NEWR" 'less than 550s'; loads 0; fi
if case_ 'an earlier server comes from another repository'; then echo "running healthy q.y/sairo-be:$N" > "$B/state-sairo-api-1"; echo 8081 > "$B/dies"; restore_old; expect 2 "$OLDR" 'the earlier servers are not put back'; loads 1; fi
if case_ 'nginx -t does not end during check'; then echo 0 'nginx -t' > "$B/slow"; run check; expect 0 "$NEWR" 'could not be tested by nginx -t'; fi
if case_ 'marker with a zero byte from the start'; then echo "0 route-${N:0:12}-8080-8082-5~" > "$B/marker-turn"; restore_old; expect 2 "$NEWR" 'the running route unreadable is not understood'; loads 0; fi
for server in api-alt api-ops-alt; do
  if case_ "chosen server $server comes from another repository"; then echo "running healthy q.y/sairo-be:$O" > "$B/state-sairo-$server-1"; restore_old; expect 1 "$NEWR" "sairo-$server-1 does not have the image"; loads 0; fi
done
for port in 8081 8083; do
  if case_ "server $port dies after it was judged"; then echo dead-$port > "$B/last-look"; restore_old; expect 2 "$OLDR" 'the chosen servers stopped answering at the end'; untouched; loads 1; fi
done
if case_ 'server loses its readiness after it was judged'; then echo '8083 8' > "$B/sick-at-ask"; restore_old; [ ! -f "$B/sick-at-ask" ] || bad "not reached"; expect 2 "$OLDR" 'the chosen servers stopped answering at the end'; loads 1; fi
for port in 8080 8082; do
  if case_ "earlier server $port dies after it was judged"; then echo 8081 > "$B/dies"; echo "$port 5" > "$B/dies-at-ask"; restore_old; [ ! -f "$B/dies-at-ask" ] || bad "not reached"; expect 2 "$NEWR" 'the earlier servers or their route changed just before the end'; loads 2; fi
done
if case_ 'earlier server dies after it was judged, nothing was loaded'; then touch "$B/reject"; echo '8080 4' > "$B/dies-at-ask"; restore_old; [ ! -f "$B/dies-at-ask" ] || bad "not reached"; expect 2 "$NEWR" 'the earlier servers or their route changed just before the end'; loads 0; fi
for label in runtime-schema-through purchase-consent-rule launch-access-gate db-runtime-split; do
  if case_ "label $label is printed and then the query fails"; then echo $label > "$B/image-fails"; restore_old; expect 1 "$NEWR" 'is not allowed on this database'; loads 0; fi
done
if case_ 'labels cannot be read in time'; then echo 0 'index .Config.Labels' > "$B/slow"; touch "$B/slow-late"; restore_old; expect 1 "$NEWR" 'is not allowed on this database'; loads 0; fi
if case_ 'official build cannot be read in time'; then echo 0 '{{.Id}}' > "$B/slow"; touch "$B/slow-late"; restore_old; expect 1 "$NEWR" 'is not confirmed to run the same build'; loads 0; fi
if case_ 'label of the earlier image fails before the way back'; then half 8081 8082; echo 8080 > "$B/dies"; echo "db-runtime-split*$O" > "$B/image-fails"; run restore 8080 8082 $N $LOCK_END $N $O; expect 2 "$NEWR" 'the earlier servers are not put back'; loads 1; fi
if case_ 'released image and the image before it are required'; then run restore 8081 8083 "$O" "$LOCK_END"; expect 1 "$NEWR" 'are required'; loads 0; fi
for server in 8081 8083; do
  if case_ "server $server answers 200 but does not say UP"; then echo OUT_OF_SERVICE > "$B/says-$server"; restore_old; expect 1 "$NEWR" 'the chosen instances are not ready'; loads 0; fi
done
if case_ 'before the release, the route of the first step is written again'; then : > "$B/nginx/conf.d/sairo-api-route.conf"; run restore 8080 8082 $N $LOCK_END "$(printf '3%.0s' {1..40})" $N; expect 0 "$NEWR" 'NOT CONFIRMED'; whole_disk; loads 1; fi
if case_ 'after the first step, the image before it is refused'; then
  stopped; echo 132 v1 > "$B/labels-old"; third=$(printf '3%.0s' {1..40})
  run restore 8081 8083 $O $LOCK_END $third $N; expect 1 "$NEWR" 'is neither the released image nor the named image before it'; unlogged '^start'; loads 0
  run restore 8081 8083 $O $LOCK_END $third $O; expect 1 "$NEWR" 'is not allowed on this database'; unlogged '^start'; loads 0
fi
if case_ 'image before the release is not a full SHA'; then for before in 0 unread ${O:0:12}; do run restore 8081 8083 $O $LOCK_END $N $before; expect 1 "$NEWR" 'are required'; loads 0; done; fi
echo "$count runs, $failed failures"
[ "$failed" = 0 ]
