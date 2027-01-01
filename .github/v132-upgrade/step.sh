#!/usr/bin/env bash
set -uo pipefail
source_script=$1 IMAGE_TAG=$2 TARGET_SCHEMA=$3 DB_NAME=$4
ECR_REPOSITORY_URI=sairo-be
SPLIT_FLOW=${REHEARSAL_FLOW:-split}
SAIRO_SSM_RUNTIME_SCHEMA_GUARD=1
MIGRATION_LIMIT_SECONDS=1200
HEALTH_WAIT_SECONDS=180
COMPOSE_DIR="$WORK/server"
COMPOSE_FILE="$COMPOSE_DIR/docker-compose.prod.yml"
RUNTIME_SCHEMA_FLOOR_FILE="$COMPOSE_DIR/minimum-runtime-schema"
PENDING_SPLIT_SCHEMA_FILE="$COMPOSE_DIR/pending-split-schema"
DB_HOST=172.17.0.1 DB_PORT=5432
DB_MIGRATOR_USERNAME=boundary_migrator
SPLIT_MIGRATOR_PASSWORD=isolated-migrator
DB_CHECK_IMAGE=$(sed -n 's/^DB_CHECK_IMAGE="\(.*\)"$/\1/p' "$source_script")
printf 'DB_HOST=%s\nDB_PORT=%s\nDB_NAME=%s\nDB_MIGRATOR_USERNAME=%s\nDB_MIGRATOR_PASSWORD=%s\nJAVA_TOOL_OPTIONS=-Xmx384m\n' \
  "$DB_HOST" "$DB_PORT" "$DB_NAME" "$DB_MIGRATOR_USERNAME" "$SPLIT_MIGRATOR_PASSWORD" > "$COMPOSE_DIR/env/migrate.env"
require_change_window() { return 0; }
parts="$WORK/parts-$$.sh"
{
  sed -n '/^DB_SPLIT_COVERAGE_SQL=/,/^)$/p' "$source_script"
  for name in db_split_query db_split_coverage reviewed_resume_number db_split_can_resume_v115 run_migration; do
    sed -n "/^${name}() {/,/^}/p" "$source_script"
  done
  sed -n '/^run_reviewed_split() (/,/^)/p' "$source_script"
} > "$parts"
source "$parts"
for name in db_split_query db_split_coverage reviewed_resume_number db_split_can_resume_v115 run_migration run_reviewed_split; do
  declare -F "$name" >/dev/null || { echo "missing $name" >&2; exit 90; }
done
if [ "${5:-}" = "fresh" ]; then
  run_migration "$IMAGE_TAG" && run_reviewed_split apply && db_split_coverage
  exit $?
fi
resume="$WORK/resume-$$.sh"
main="$WORK/main-$$.sh"
sed -n '/^  if ! db_split_coverage quiet; then/,/^  fi$/p' "$source_script" > "$resume"
{ sed -n '/^if ! run_migration /,/^  rm -f -- "${PENDING_SPLIT_SCHEMA_FILE}"/p' "$source_script"; echo fi; } > "$main"
grep -q 'RESUME_V115_GRANTS=true' "$resume" && grep -q 'run_reviewed_split apply' "$main" || exit 91
current=$(db_split_query "$DB_MIGRATOR_USERNAME" "$SPLIT_MIGRATOR_PASSWORD" \
  <<<"SELECT max(version::int) FROM public.flyway_schema_history WHERE success") || exit 92
SCHEMA_RISES=false
[ "$TARGET_SCHEMA" -gt "$current" ] && SCHEMA_RISES=true
RESUME_V115_GRANTS=false
source "$resume"
echo "[rehearsal] current=$current target=$TARGET_SCHEMA rises=$SCHEMA_RISES resume=$RESUME_V115_GRANTS"
if [ "$current" -lt "$TARGET_SCHEMA" ] && [ "$RESUME_V115_GRANTS" = false ]; then
  printf '%s %s %s\n' "$current" "$TARGET_SCHEMA" "$IMAGE_TAG" > "$PENDING_SPLIT_SCHEMA_FILE"
  printf '%s\n' "$TARGET_SCHEMA" > "$RUNTIME_SCHEMA_FLOOR_FILE"
fi
source "$main"
echo "[rehearsal] database step finished"
