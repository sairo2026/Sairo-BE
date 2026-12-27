#!/usr/bin/env bash
set -Eeuo pipefail
trap 'echo "PostgreSQL fixture failed at line $LINENO" >&2' ERR
root=$(cd "$(dirname "$0")/../../.." && pwd)
image='postgres:17.10@sha256:7958605b474b3d264a969cb3a123d6aa00ad1e1fe9da8a69984dabb704d93317'
container=$(docker run -d --rm --network none -e POSTGRES_HOST_AUTH_METHOD=trust "$image")
trap 'docker stop "$container" >/dev/null 2>&1 || true' EXIT

ready=false
for _ in {1..30}; do
  if docker exec "$container" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then
    ready=true
    break
  fi
  sleep 1
done
[[ "$ready" == true ]]

db=v128_list_indexes_fixture
canonical="$root/deploy/db-runtime/verify-v128.sql"
captured="$root/deploy/scripts/verify-v128-list-index-schema.sql"
diff -u <(sed '1,2d' "$canonical") <(sed '1,2d; /^\\gset$/d; s/ AS v128_list_schema$/;/' "$captured")
docker exec "$container" createdb -U postgres "$db"
for source in "$root"/deploy/scripts/*v128*sql "$canonical" \
             "$root/deploy/db-runtime/apply-v128.sql" \
             "$root/src/main/resources/db/migration/V128__create_mobile_device.sql"; do
  docker cp "$source" "$container:/tmp/"
done

query() {
  docker exec -i "$container" psql -X -qAt -h 127.0.0.1 -U postgres -d "$db" -v ON_ERROR_STOP=1 "$@"
}

cluster="$(query -c 'SELECT system_identifier FROM pg_control_system()')"

script() {
  local mode=$1
  shift
  query -v "expected_db=$db" -v "expected_cluster=$cluster" -v expected_server_addr=127.0.0.1 \
    "$@" -f "/tmp/$mode-v128-list-indexes.sql"
}

expect_rejected() {
  local message=$1 output
  shift
  if output=$(script "$@" 2>&1); then
    echo "Unexpected success: $*" >&2
    exit 1
  fi
  if [[ "$output" != *"$message"* ]]; then
    printf 'Unexpected fixture failure: %s\n' "$output" >&2
    exit 1
  fi
}

index_count() {
  query -c "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' AND
       indexname IN ('ix_property_office_name_active', 'ix_property_office_name_archived',
                     'ix_contract_active_office_count')"
}

query <<'SQL'
CREATE TABLE property (id bigint PRIMARY KEY, office_id bigint, name text, deleted_at timestamptz);
CREATE TABLE contract (id bigint PRIMARY KEY, office_id bigint, duplicate_excluded_at timestamptz);
CREATE TABLE import_batch (status text);
CREATE TABLE app_user (id bigint PRIMARY KEY);
CREATE TABLE office (id bigint PRIMARY KEY);
CREATE TABLE flyway_schema_history (version text, success boolean);
CREATE ROLE sairo_member_runtime NOLOGIN;
CREATE ROLE sairo_operator_runtime NOLOGIN;
CREATE ROLE fixture_observer LOGIN;
GRANT EXECUTE ON FUNCTION pg_control_system() TO fixture_observer;
INSERT INTO flyway_schema_history VALUES ('128', true);
INSERT INTO property VALUES (1, 1, 'fixture', null);
INSERT INTO contract VALUES (1, 1, null);
SQL
query -1 -f /tmp/V128__create_mobile_device.sql
query -f /tmp/apply-v128.sql
[[ "$(query -f /tmp/verify-v128.sql)" == t ]]

expect_rejected "approved database identity check failed" preflight -v expected_db=wrong_database
expect_rejected "approved database identity check failed" build -v expected_cluster=1
expect_rejected "approved database identity check failed" build -v expected_server_addr=127.0.0.2
expect_rejected "requires full transaction visibility" preflight -U fixture_observer
script preflight >/dev/null
query -c 'DROP INDEX ix_mobile_device_user'
expect_rejected "physical schema verification failed" build
query -c 'CREATE INDEX ix_mobile_device_user ON mobile_device (user_id)'

# An exact index present before this run retains its identity and description.
query <<'SQL'
CREATE INDEX ix_property_office_name_archived
  ON property (office_id, name, id DESC) WHERE deleted_at IS NOT NULL;
COMMENT ON INDEX ix_property_office_name_archived IS 'fixture prior index';
SQL
prior_oid="$(query -c "SELECT 'public.ix_property_office_name_archived'::regclass::oid")"
build_output="$(script build)"
run="$(sed -n 's/^list_index_run=//p' <<<"$build_output")"
second_output="$(script build)"
second_run="$(sed -n 's/^list_index_run=//p' <<<"$second_output")"
[[ -n "$run" && -n "$second_run" && "$run" != "$second_run" ]]
[[ "$(index_count)" == 3 ]]
expect_rejected "approved database identity check failed" rollback -v "expected_run=$run" -v expected_cluster=1
expect_rejected "Expected a builder run UUID" rollback -v expected_run=invalid
script rollback -v "expected_run=$second_run" >/dev/null
[[ "$(index_count)" == 3 ]]

query -c "INSERT INTO import_batch VALUES ('EXECUTING')"
expect_rejected "V128 list index preflight failed" build
expect_rejected "V128 list index preflight failed" rollback -v "expected_run=$run"
[[ "$(index_count)" == 3 ]]
query -c "DELETE FROM import_batch WHERE status = 'EXECUTING'"

query -c "INSERT INTO flyway_schema_history VALUES ('129', true)"
expect_rejected "V128 list index preflight failed" rollback -v "expected_run=$run"
[[ "$(index_count)" == 3 ]]
query -c "DELETE FROM flyway_schema_history WHERE version = '129'"

# A second session can rename indexes while the owning table is locked. A
# snapshot alone must never let the replacement become a committed target.
query -c 'CREATE INDEX fixture_spare_active ON property (office_id, name, id DESC) WHERE deleted_at IS NULL'
owned_oid="$(query -c "SELECT 'public.ix_property_office_name_active'::regclass::oid")"
spare_oid="$(query -c "SELECT 'public.fixture_spare_active'::regclass::oid")"
rollback_source="$root/deploy/scripts/rollback-v128-list-indexes.sql"
sed -e "1i SET application_name = 'fixture_swap_target';" \
    -e '/^-- Pin each candidate index/i SELECT pg_sleep(4);' "$rollback_source" |
  docker exec -i "$container" sh -c 'cat > /tmp/rollback-fixture-swap-v128-list-indexes.sql'
swap_output=$(mktemp)
script rollback-fixture-swap -v "expected_run=$run" >"$swap_output" 2>&1 &
swap_target=$!
swap_ready=false
for _ in {1..25}; do
  if [[ "$(query -c "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'fixture_swap_target' AND wait_event = 'PgSleep'")" == 1 ]]; then
    swap_ready=true
    break
  fi
  sleep 0.1
done
[[ "$swap_ready" == true ]]
query -1 <<'SQL'
SET LOCAL statement_timeout = '1500ms';
ALTER INDEX ix_property_office_name_active RENAME TO fixture_displaced_active;
ALTER INDEX fixture_spare_active RENAME TO ix_property_office_name_active;
SQL
if wait "$swap_target"; then
  echo 'Rollback unexpectedly accepted a changed index identity' >&2
  exit 1
fi
grep -F 'List index identity changed before the rollback lock was acquired' "$swap_output"
rm -f "$swap_output"
[[ "$(query -c "SELECT 'public.ix_property_office_name_active'::regclass::oid")" == "$spare_oid" ]]
[[ "$(query -c "SELECT 'public.fixture_displaced_active'::regclass::oid")" == "$owned_oid" ]]
[[ "$(index_count)" == 3 ]]
query -1 <<'SQL'
ALTER INDEX ix_property_office_name_active RENAME TO fixture_spare_active;
ALTER INDEX fixture_displaced_active RENAME TO ix_property_office_name_active;
DROP INDEX fixture_spare_active;
SQL

# Exceed the transaction limit without exceeding any one statement limit.
sed '/^-- Verify the locked objects/i SELECT pg_sleep(3);\nSELECT pg_sleep(3);\nSELECT pg_sleep(3);' \
  "$rollback_source" |
  docker exec -i "$container" sh -c 'cat > /tmp/rollback-fixture-timeout-v128-list-indexes.sql'
expect_rejected "transaction timeout" rollback-fixture-timeout -v "expected_run=$run"
[[ "$(query -c "SELECT 'public.ix_property_office_name_active'::regclass::oid")" == "$owned_oid" ]]
[[ "$(index_count)" == 3 ]]
echo 'Rollback transaction timeout preserved the original names and OIDs'

# Recreating an identical definition and copying the old comment does not recover
# that object's old identity or make it a rollback target.
prior_marker="$(query -c "SELECT obj_description('public.ix_property_office_name_active'::regclass, 'pg_class')")"
[[ "$prior_marker" == sairo.v128_list_index_build="$run",* ]]
query -v "old_marker=$prior_marker" <<'SQL'
DROP INDEX ix_property_office_name_active;
CREATE INDEX ix_property_office_name_active
  ON property (office_id, name, id DESC) WHERE deleted_at IS NULL;
COMMENT ON INDEX ix_property_office_name_active IS :'old_marker';
SQL

wait_for_activity() {
  local marker=$1
  for _ in {1..25}; do
    if [[ "$(query -c "SELECT count(*) FROM pg_stat_activity WHERE application_name = '$marker' AND xact_start IS NOT NULL")" == 1 ]]; then
      return
    fi
    sleep 1
  done
  return 1
}

stop_activity() {
  local marker=$1 pid=$2
  query -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = '$marker'" >/dev/null
  wait "$pid" || true
}

query -c "SET application_name = 'fixture_runtime_lock'; SELECT pg_advisory_lock(hashtextextended('sairo.property_address_detail_search.v126', 0)); SELECT pg_sleep(120)" >/dev/null 2>&1 &
holder=$!
wait_for_activity fixture_runtime_lock
expect_rejected "Database runtime migration lock is held" build
expect_rejected "Database runtime migration lock is held" rollback -v "expected_run=$run"
stop_activity fixture_runtime_lock "$holder"

query -c "SET application_name = 'fixture_table_lock'; BEGIN; LOCK TABLE property IN ACCESS SHARE MODE; SELECT pg_sleep(120)" >/dev/null 2>&1 &
holder=$!
wait_for_activity fixture_table_lock
expect_rejected "could not obtain lock" rollback -v "expected_run=$run"
stop_activity fixture_table_lock "$holder"

query -c "SET application_name = 'fixture_hidden'" -c 'SET track_activities = off' \
  -c 'SELECT pg_sleep(120)' >/dev/null 2>&1 &
holder=$!
hidden_ready=false
for _ in {1..25}; do
  if [[ "$(query -c "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'fixture_hidden' AND state = 'disabled'")" == 1 ]]; then
    hidden_ready=true
    break
  fi
  sleep 1
done
[[ "$hidden_ready" == true ]]
expect_rejected "hidden_sessions=1" build
expect_rejected "hidden_sessions=1" rollback -v "expected_run=$run"
stop_activity fixture_hidden "$holder"
echo 'Both operations stopped when another client disabled activity tracking'

query -U fixture_observer -c "SET application_name = 'fixture_cross_user'; BEGIN; SELECT pg_sleep(120)" >/dev/null 2>&1 &
holder=$!
wait_for_activity fixture_cross_user
sleep 31
expect_rejected "long_transactions=1" build
expect_rejected "long_transactions=1" rollback -v "expected_run=$run"
stop_activity fixture_cross_user "$holder"

script rollback -v "expected_run=$run" >/dev/null
script rollback -v "expected_run=$run" >/dev/null
[[ "$(index_count)" == 2 ]]
[[ "$(query -c "SELECT 'public.ix_property_office_name_archived'::regclass::oid")" == "$prior_oid" ]]
[[ "$(query -c "SELECT obj_description('public.ix_property_office_name_archived'::regclass, 'pg_class')")" == 'fixture prior index' ]]
[[ "$(query -c "SELECT obj_description('public.ix_property_office_name_active'::regclass, 'pg_class')")" == "$prior_marker" ]]

query -c 'DROP INDEX ix_property_office_name_active, ix_property_office_name_archived'
fresh_output="$(script build)"
fresh_run="$(sed -n 's/^list_index_run=//p' <<<"$fresh_output")"
[[ "$(index_count)" == 3 ]]
script rollback -v "expected_run=$fresh_run" >/dev/null
[[ "$(index_count)" == 0 ]]
[[ "$(query -c 'SELECT (SELECT count(*) FROM property) + (SELECT count(*) FROM contract)')" == 2 ]]
echo 'V128 list index recovery verified on synthetic PostgreSQL'
