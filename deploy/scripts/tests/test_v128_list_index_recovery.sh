#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
image='postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17431e191f3b72252193'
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
docker exec "$container" createdb -U postgres "$db"
for script in build preflight rollback; do
  docker cp "$root/deploy/scripts/$script-v128-list-indexes.sql" "$container:/tmp/"
done

query() {
  docker exec -i "$container" psql -X -qAt -U postgres -d "$db" -v ON_ERROR_STOP=1 "$@"
}

script() {
  query -v "expected_db=$2" -f "/tmp/$1-v128-list-indexes.sql" >/dev/null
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
CREATE TABLE flyway_schema_history (version text, success boolean);
INSERT INTO flyway_schema_history VALUES ('128', true);
INSERT INTO property VALUES (1, 1, 'fixture', null);
INSERT INTO contract VALUES (1, 1, null);
SQL

expect_rejected "V128 list index preflight failed" preflight wrong_database
script preflight "$db"
script build "$db"
script build "$db"
[[ "$(index_count)" == 3 ]]
expect_rejected "Check database, PostgreSQL version and list index lock" rollback wrong_database
[[ "$(index_count)" == 3 ]]

query -c "INSERT INTO import_batch VALUES ('EXECUTING')"
expect_rejected "V128 list index preflight failed" rollback "$db"
[[ "$(index_count)" == 3 ]]
query -c "DELETE FROM import_batch WHERE status = 'EXECUTING'"

query -c "INSERT INTO flyway_schema_history VALUES ('129', true)"
expect_rejected "V128 list index preflight failed" rollback "$db"
[[ "$(index_count)" == 3 ]]
query -c "DELETE FROM flyway_schema_history WHERE version = '129'"

query -c 'DROP INDEX ix_property_office_name_active'
query -c 'CREATE INDEX ix_property_office_name_active ON property (name)'
expect_rejected "An existing object has an unexpected list index definition" rollback "$db"
[[ "$(index_count)" == 3 ]]
query -c 'DROP INDEX ix_property_office_name_active'
script build "$db"

# A stopped rollback may already have removed one index.
query -c 'DROP INDEX ix_property_office_name_archived'
script rollback "$db"
script rollback "$db"
[[ "$(index_count)" == 0 ]]
[[ "$(query -c 'SELECT (SELECT count(*) FROM property) + (SELECT count(*) FROM contract)')" == 2 ]]
echo 'V128 list index recovery verified on synthetic PostgreSQL'
