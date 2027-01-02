#!/bin/bash
set -u
want=${1:-} image=${2:-}
[[ "$want" =~ ^(present|again|absent|original)$ && "$image" =~ ^[0-9a-f]{40}$ ]] || { echo "[setting] refused: present, again, absent or original, and a full SHA" >&2; exit 2; }
member=0 operator=0 bad=0 member_id="" operator_id="" expected=$want
[ "$want" = again ] && expected=present
setting_of() {
    local values lines fits
    values=$(timeout -k 1 10 docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$1") || return 1
    lines=$(grep -c '^SPRING_DATASOURCE_URL=' <<<"$values")
    fits=$(grep -cE '^SPRING_DATASOURCE_URL=jdbc:postgresql://[^ ?]+\?([^ ]*&)?prepareThreshold=0(&[^ ]*)?$' <<<"$values")
    case "$lines$fits" in 00) echo absent ;; 11) echo present ;; *) echo unclear ;; esac
}
port_of() { case "$1" in sairo-api-1) echo 8080 ;; sairo-api-alt-1) echo 8081 ;; sairo-api-ops-1) echo 8082 ;; *) echo 8083 ;; esac; }
other_of() {
    case "$1" in
        sairo-api-1) echo sairo-api-alt-1 ;; sairo-api-alt-1) echo sairo-api-1 ;;
        sairo-api-ops-1) echo sairo-api-ops-alt-1 ;; *) echo sairo-api-ops-1 ;;
    esac
}
health_of() {
    local seen
    seen=$(curl -s --noproxy '*' -w '\n%{http_code}' --max-time 8 "http://127.0.0.1:$(port_of "$1")/actuator/health" 2>/dev/null) || { echo none; return; }
    [[ "$seen" == *$'\n200' ]] && [ "$(jq -r '.status' <<<"${seen%$'\n200'}" 2>/dev/null)" = UP ] && { echo UP; return; }
    echo "${seen##*$'\n'}"
}
ids=$(timeout -k 1 20 docker ps -q --no-trunc) || { echo "[setting] docker could not be read"; exit 3; }
for id in $ids; do
    IFS='|' read -r name running < <(timeout -k 1 10 docker inspect -f '{{.Name}}|{{.Config.Image}}' "$id") || { echo "[setting] a container could not be read"; exit 3; }
    name=${name#/}
    [[ "$name" == *sairo-api* || "$running" == */sairo-be:* ]] || continue
    seen=$(setting_of "$id") || { echo "[setting] $name could not be read"; exit 3; }
    same=no
    [[ "$running" == *":$image" ]] && same=yes
    echo "[setting] $name running=yes setting=$seen image_as_expected=$same"
    [ "$same" = yes ] || bad=1
    [ "$want" = original ] || [ "$seen" = "$expected" ] || bad=1
    case "$name" in
        sairo-api-ops-1|sairo-api-ops-alt-1) operator=$((operator + 1)); operator_id=$name ;;
        sairo-api-1|sairo-api-alt-1) member=$((member + 1)); member_id=$name ;;
        *) echo "[setting] $name is not a known server"; bad=1 ;;
    esac
    if [ "$want" != original ] && [[ "$name" =~ ^sairo-api(-ops)?(-alt)?-1$ ]]; then
        code=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:$(port_of "$name")/actuator/health/readiness" 2>/dev/null) || code=none
        echo "[setting] $name readiness=${code:-none}"
        [ "$code" = 200 ] || bad=1
        whole=$(health_of "$name")
        echo "[setting] $name health with the database=${whole:-none}"
        [ "$whole" = UP ] || bad=1
    fi
done
differing() {
    local changed
    changed=$(jq -rn --slurpfile a <(timeout -k 1 10 docker inspect -f '{{json .Config.Env}}' "$1") --slurpfile b <(timeout -k 1 10 docker inspect -f '{{json .Config.Env}}' "$2") '
        def table: map(index("=") as $i | {k: .[:$i], v: .[$i + 1:]}) | group_by(.k) | map({key: .[0].k, value: map(.v)}) | from_entries;
        if ($a | length) != 1 or ($b | length) != 1 or ($a[0] | length) < 10 or ($b[0] | length) < 10 then error("unread") else . end
        | ($a[0] | table) as $x | ($b[0] | table) as $y
        | [($x + $y) | keys[] | select($x[.] != $y[.])] | if length == 0 then "none" else join(",") end' 2>/dev/null) || changed=unread
    [[ "$changed" =~ ^[A-Za-z0-9_.,-]{1,2000}$ ]] || changed=unread
    echo "$changed"
}
state_of() { timeout -k 1 10 docker inspect -f '{{.State.Running}} {{.Config.Image}}' "$1" 2>/dev/null | sed 's#[^ ]*/##'; }
compare() {
    local role=$1 now=$2 before changed
    before=$(other_of "$now")
    [ "$(state_of "$before")" = "false sairo-be:$image" ] \
        || { echo "[setting] $role earlier server $before is missing, runs or has another image"; bad=1; return; }
    changed=$(differing "$before" "$now")
    echo "[setting] $role names with another value than in $before: ${changed:0:300}"
    case "$want:$(setting_of "$before"):$changed" in present:absent:SPRING_DATASOURCE_URL|again:absent:SPRING_DATASOURCE_URL|again:present:none) ;; *) bad=1 ;; esac
}
compare_original() {
    local role=$1 one=$2 two first second changed
    two=$(other_of "$one")
    for name in "$one" "$two"; do
        [[ "$(state_of "$name")" =~ ^(true|false)\ sairo-be:$image$ ]] || { echo "[setting] $role server $name is missing or has another image"; bad=1; return; }
    done
    first=$(setting_of "$one") && second=$(setting_of "$two") || { echo "[setting] $role servers could not be read"; bad=1; return; }
    changed=$(differing "$one" "$two")
    echo "[setting] $role $one setting=$first running=$(state_of "$one" | cut -d' ' -f1), $two setting=$second running=$(state_of "$two" | cut -d' ' -f1), names with another value: ${changed:0:300}"
    case "$first:$second:$changed" in absent:present:SPRING_DATASOURCE_URL|present:absent:SPRING_DATASOURCE_URL|present:present:none) ;; *) bad=1 ;; esac
}
if [ "$want" = original ]; then
    compare_original member sairo-api-1
    compare_original operator sairo-api-ops-1
    if [ "$bad" = 0 ]; then echo "[setting] CONFIRMED: original, in both roles only the address differs between the original and the new server"; exit 0; fi
    echo "[setting] NOT CONFIRMED: the original servers were not matched, do not send again"
    exit 5
fi
if [ "$want" != absent ]; then
    if [ "$member" = 1 ]; then compare member "$member_id"; else bad=1; fi
    if [ "$operator" = 1 ]; then compare operator "$operator_id"; else bad=1; fi
fi
if [ "$bad" = 0 ] && [ "$member" = 1 ] && [ "$operator" = 1 ]; then echo "[setting] CONFIRMED: $expected in one member and one operator server of ${image:0:8}"; exit 0; fi
echo "[setting] NOT CONFIRMED: member servers $member, operator servers $operator, expected $expected"
exit 5
