#!/bin/bash
set -u
image=${1:-}
COMPOSE_DIR=/opt/sairo upstream=/etc/nginx/conf.d/sairo-api-upstream.conf changed=false
COMPOSE_FILE=$COMPOSE_DIR/docker-compose.prod.yml
end() { if [ "$changed" = true ]; then echo "[spare] STOPPED IN PART: $*"; exit 3; fi; echo "[spare] nothing was changed: $*"; exit 1; }
[[ "$image" =~ ^[0-9a-f]{40}$ ]] || end "give the full SHA that serves"
clock=$(TZ=Asia/Seoul date +%H%M)
[[ "$clock" =~ ^[0-9]{4}$ ]] && [ "$((10#$clock))" -lt 640 ] || end "only between 00:00 and 06:40 KST"
exec 9<"$COMPOSE_DIR/.sairo-deploy.lock" && flock -n 9 || end "a deployment is running"
seen() { timeout -k 1 10 docker inspect -f '{{.State.Status}} {{.Config.Image}} {{.Image}}' "$1" 2>/dev/null || echo unread; }
routed() {
    local marker running
    marker=$(grep -oE '"route-[0-9a-f]{12}-(8080|8081)-(8082|8083)-[0-9]+"' "$upstream" 2>/dev/null | tr -d '"')
    running=$(curl -s --noproxy '*' --max-time 3 http://127.0.0.1:8099/route 2>/dev/null)
    [ -n "$marker" ] && [ "$marker" = "$running" ] && echo "$marker"
}
code() { curl -s --noproxy '*' -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:$1$2" 2>/dev/null; }
serves() {
    [ "$(routed)" = "$route" ] || return 1
    for path in /actuator/health/readiness /actuator/health; do [ "$(code "$port" $path)" = 200 ] && [ "$(code "$ops" $path)" = 200 ] || return 1; done
    [ "$(code "$port" /api/me)" = 401 ] && [ "$(code "$ops" /api/ops/me)" = 401 ]
}
setting() {
    local values lines fits
    values=$(timeout -k 1 10 docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$1" 2>/dev/null) && grep -q '^DB_HOST=.' <<<"$values" || { echo unread; return; }
    lines=$(grep -c '^SPRING_DATASOURCE_URL=' <<<"$values")
    fits=$(grep -cE '^SPRING_DATASOURCE_URL=jdbc:postgresql://[^ ?]+\?([^ ]*&)?prepareThreshold=0(&[^ ]*)?$' <<<"$values")
    case "$lines$fits" in 00) echo absent ;; 11) echo present ;; *) echo unclear ;; esac
}
named() { case "$1" in 8080) echo api ;; 8081) echo api-alt ;; 8082) echo api-ops ;; *) echo api-ops-alt ;; esac; }
route=$(routed) || end "the running route could not be read or differs from its file"
IFS=- read -r _ short port ops _ <<<"$route"
[ "$short" = "${image:0:12}" ] || end "the route belongs to another image"
echo "[spare] route $route"
serves || end "the two routed servers are not healthy"
routed_image=$(seen "sairo-$(named "$port")-1")
[[ "$routed_image" =~ ^running\ ([^[:space:]]+/sairo-be):$image\ (sha256:[0-9a-f]{64})$ ]] || end "the routed member server has another image"
ECR_REPOSITORY_URI=${BASH_REMATCH[1]} IMAGE_TAG=$image
[ "$(seen "sairo-$(named "$ops")-1")" = "$routed_image" ] || end "the routed operator server has another image"
spares=""
for other in "$((16161 - port))" "$((16165 - ops))"; do
    now=$(seen "sairo-$(named "$other")-1")
    case "$now" in
        "$routed_image") spares="$spares $other" ;;
        exited\ *) echo "[spare] sairo-$(named "$other")-1 does not run" ;;
        *) end "sairo-$(named "$other")-1 is ${now%% *} or has another image" ;;
    esac
done
[ -n "$spares" ] || { echo "[spare] DONE: no server runs outside the route"; exit 0; }
for other in "$port" "$ops" $spares; do
    found=$(setting "sairo-$(named "$other")-1")
    echo "[spare] sairo-$(named "$other")-1 setting=$found"
    [[ "$found" =~ ^(absent|present)$ ]] || end "whether sairo-$(named "$other")-1 has the setting could not be read"
    case " $port $ops " in
        *" $other "*) [ "$found" = absent ] || end "the route is not on the original servers yet, put it back first" ;;
        *) [ "$found" = present ] || end "sairo-$(named "$other")-1 is an original server and is not stopped" ;;
    esac
done
for name in work_query sending_payments db_split_query stop_service wait_until_stopped slot_container stop_without_new_jobs established_connections old_nginx_workers; do
    body=$(sed -n "/^${name}() {\$/,/^}\$/p" "$COMPOSE_DIR/deploy.sh" 2>/dev/null) && [ -n "$body" ] || end "$name is missing from the deployed script"
    eval "$body"
done
DB_CHECK_IMAGE=$(sed -n 's/^DB_CHECK_IMAGE="\([a-z0-9][a-z0-9.:@-]*\)"$/\1/p' "$COMPOSE_DIR/deploy.sh")
[[ "$DB_CHECK_IMAGE" =~ ^postgres:[0-9.a-z-]+@sha256:[0-9a-f]{64}$ ]] || end "the database client image is missing from the deployed script"
PROC_DIR=/proc IDLE_WORK="imports:0;locks:0;charges:0" OPEN_TRANSACTION_SECONDS=3 STOP_COMMAND_SECONDS=160 STOP_CONFIRM_SECONDS=180 NGINX_UNCERTAIN=false
export AWS_DEFAULT_REGION=ap-northeast-2
app=$(timeout -k 1 30 aws secretsmanager get-secret-value --secret-id sairo/db/app --query SecretString --output text) \
    && mig=$(timeout -k 1 30 aws secretsmanager get-secret-value --secret-id sairo/db/migrator --query SecretString --output text) || end "no database account"
DB_HOST=$(jq -er .host <<<"$app") && DB_PORT=$(jq -er .port <<<"$app") && DB_NAME=$(jq -er .dbname <<<"$app") \
    && DB_MIGRATOR_USERNAME=$(jq -er .username <<<"$mig") && SPLIT_MIGRATOR_PASSWORD=$(jq -er .password <<<"$mig") || end "the database settings are incomplete"
unset app mig
port_can_stop() { serves && [ "$(old_nginx_workers)" = 0 ] && [ "$(established_connections "$1")" = 0 ]; }
for other in $spares; do
    service=$(named "$other") began=$SECONDS
    host=$(timeout -k 1 10 docker inspect -f '{{.Config.Hostname}}' "sairo-$service-1") && [[ "$host" =~ ^[A-Za-z0-9._-]+$ ]] || end "the host name of $service could not be read"
    while :; do
        outcome=0
        stop_without_new_jobs "$service" "'$host'" "$other" 2>&1 || outcome=$?
        [ "$outcome" = 1 ] || break
        [ "$((SECONDS - began))" -lt 300 ] || end "$service still has work or connections after $((SECONDS - began))s, it keeps running"
        sleep 5
    done
    changed=true
    [ "$outcome" = 0 ] && [[ "$(seen "sairo-$service-1")" == exited\ * ]] || end "$service was told to stop, the stop or its protection is not confirmed"
    echo "[spare] sairo-$service-1 stopped after $((SECONDS - began))s"
done
serves || end "the routed servers stopped answering"
echo "[spare] DONE: only the two routed servers run"
