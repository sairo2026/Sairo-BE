set -euo pipefail
MODE=${1:-} PORT=${2:-} TAG=${3:-}
DIR=${SAIRO_DEPLOY_DIR:-/opt/sairo}
DEPLOYED=$DIR/deploy.sh
stop_here() { echo "[leftover] 끄지 않음: $1" >&2; exit 1; }
[[ "$MODE" =~ ^(read|stop)$ && "$TAG" =~ ^[0-9a-f]{40}$ ]] || stop_here "read 또는 stop, 포트, 다시 적용할 이미지의 전체 SHA가 필요함"
case "$PORT" in 8080) SERVICE=api ;; 8081) SERVICE=api-alt ;; 8082) SERVICE=api-ops ;; 8083) SERVICE=api-ops-alt ;; *) stop_here "포트는 8080~8083" ;; esac
export AWS_DEFAULT_REGION=ap-northeast-2
exec 9>"$DIR/.sairo-deploy.lock"
flock -n 9 || stop_here "배포가 실행 중"
for name in AWS_REGION ECR_REGISTRY ECR_REPOSITORY_URI COMPOSE_DIR COMPOSE_FILE CHANGE_WINDOW_RULE CHANGE_WINDOW_CLOCK_URL PROC_DIR \
    CLOCK_AHEAD_SECONDS CONFIRMED_CLOCK CONFIRMED_AT MAINTENANCE_PORT NGINX_DIR NGINX_UPSTREAM_CONF NGINX_ROUTE_CONF DRAIN_SECONDS DRAIN_MAX_SECONDS \
    WORK_DRAIN_SECONDS REQUEST_SETTLE_SECONDS OPEN_TRANSACTION_SECONDS STOP_COMMAND_SECONDS STOP_CONFIRM_SECONDS WAIT_QUERY_LIMIT_SECONDS \
    OLD_WORKER_MAX_SECONDS IDLE_WORK NGINX_UNCERTAIN DB_CHECK_IMAGE STOPPED_UNPROTECTED; do
    line=$(grep -m1 "^$name=" "$DEPLOYED") || stop_here "배포된 deploy.sh에 $name 이 없음"
    eval "$line"
done
for name in change_window_now host_uptime require_change_window nginx_route_marker nginx_current_port nginx_open_port route_serves_without \
    check_slot_health probe_slot established_connections old_nginx_workers drain_connections port_can_stop sending_payments work_query longer_wait \
    running_work db_split_query compose_run slot_container container_image wait_until_stopped stop_without_new_jobs drain_work_and_stop retire_service stop_service; do
    body=$(sed -n "/^$name() {\$/,/^}/p" "$DEPLOYED")
    [ -n "$body" ] || stop_here "배포된 deploy.sh에 $name 이 없음"
    eval "$body"
done
IMAGE_TAG=$TAG ROUTE_BROKEN=true
marker=$(nginx_route_marker)
running=$(curl -s --max-time 3 "http://127.0.0.1:$MAINTENANCE_PORT/route") || running=none
member=$(nginx_open_port sairo_api "$NGINX_UPSTREAM_CONF") operator=$(nginx_open_port sairo_ops "$NGINX_ROUTE_CONF")
echo "[leftover] nginx가 쓰는 경로 $running, 설정 파일 $marker, 회원 $member, 운영 $operator"
[ -n "$marker" ] && [ "$running" = "$marker" ] || stop_here "nginx가 쓰는 경로와 설정 파일이 다름"
[[ "$member" =~ ^808[01]$ && "$operator" =~ ^808[23]$ ]] || stop_here "경로의 포트를 읽지 못함"
if [ "$PORT" = "$member" ] || [ "$PORT" = "$operator" ]; then stop_here "$PORT 는 경로가 가리키는 서버"; fi
for name in api api-alt api-ops api-ops-alt; do
    id=$(slot_container "$name") || stop_here "$name 상태를 읽지 못함"
    if [ -n "$id" ]; then echo "[leftover] $name 떠 있음 $(container_image "$id" | sed 's/ .*//; s/.*://')"; else echo "[leftover] $name 없음 또는 꺼짐"; fi
done
container=$(slot_container "$SERVICE") || stop_here "$SERVICE 상태를 읽지 못함"
[[ "$container" =~ ^[A-Za-z0-9_-]+$ ]] || stop_here "$SERVICE 는 떠 있는 컨테이너가 하나가 아님"
image=$(container_image "$container") || stop_here "$SERVICE 이미지를 읽지 못함"
[ "${image%% *}" != "$ECR_REPOSITORY_URI:$TAG" ] || stop_here "$SERVICE 는 다시 적용할 이미지와 같음. 그대로 다시 적용하면 deploy.sh가 처리함"
host=$(docker inspect --format '{{.Config.Hostname}}' "$container") || stop_here "$SERVICE 이름을 읽지 못함"
[[ "$host" =~ ^[A-Za-z0-9._-]+$ ]] || stop_here "$SERVICE 이름이 이상함"
app=$(timeout -k 1 30 aws secretsmanager get-secret-value --secret-id sairo/db/app --query SecretString --output text) || stop_here "DB 주소를 읽지 못함"
mig=$(timeout -k 1 30 aws secretsmanager get-secret-value --secret-id sairo/db/migrator --query SecretString --output text) || stop_here "DB 계정을 읽지 못함"
DB_HOST=$(jq -er .host <<<"$app") DB_PORT=$(jq -er .port <<<"$app") DB_NAME=$(jq -er .dbname <<<"$app")
DB_MIGRATOR_USERNAME=$(jq -er .username <<<"$mig") SPLIT_MIGRATOR_PASSWORD=$(jq -er .password <<<"$mig")
unset app mig
work=$(running_work "'$host'") || stop_here "진행 중인 일을 읽지 못함"
connections=$(established_connections "$PORT") || stop_here "열린 연결을 읽지 못함"
echo "[leftover] $SERVICE 의 일 $work (모두 0이어야 함), 열린 연결 $connections, 이전 nginx 작업자 $(old_nginx_workers)"
[ "$MODE" = stop ] || { echo "[leftover] 읽기만 했고 바꾼 것 없음"; exit 0; }
outcome=0
retire_service "$PORT" "$SERVICE" || outcome=$?
left=$(slot_container "$SERVICE") || left=unknown
echo "[leftover] 결과 $outcome, 떠 있는 컨테이너 '${left}', 마지막 상태 $(docker inspect --format '{{.State.Status}} 종료 코드 {{.State.ExitCode}} {{.State.FinishedAt}}' "$container" || echo 읽지 못함)"
[ "$outcome" = 0 ] && [ -n "$left" ] && outcome=3
exit "$outcome"
