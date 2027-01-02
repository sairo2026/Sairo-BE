set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
version=$1 migrations=$2 out=$3
mkdir -p "$out"
secret=$(openssl rand -hex 24)
echo "::add-mask::$secret"
image=postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193
docker run -d --name pg -e POSTGRES_PASSWORD="$secret" -e POSTGRES_DB=sairo "$image" > /dev/null
as() { docker exec -i -e PGPASSWORD="$secret" pg psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U "$1" -d sairo "${@:2}"; }
for _ in $(seq 60); do as postgres -c "SELECT 1" > /dev/null 2>&1 && break; sleep 1; done
as postgres -c "CREATE ROLE mig LOGIN NOINHERIT PASSWORD '$secret'" -c "ALTER DATABASE sairo OWNER TO mig" -c "CREATE EXTENSION pgcrypto"
for file in $(ls "$migrations" | sort -V); do
  number=${file#V}; number=${number%%__*}
  [ "$number" -le "$version" ] || break
  as mig -1 -f - < "$migrations/$file" > /dev/null || { echo "failed at $file"; exit 1; }
  last=$number
done
echo "database at V$last"
[ "$last" = "$version" ]

python3 -I - "$here/large-offices.sql" <<'P'
import re, sys
sql = open(sys.argv[1], encoding='utf-8').read()
assert not re.search(r'(?i)\b(insert|update|delete|drop|alter|create|grant|truncate|copy|nextval|setval)\b', sql)
P
ask() {
  { printf 'BEGIN READ ONLY;\nSET LOCAL TIME ZONE '"'Asia/Seoul'"';\n'; cat "$here/large-offices.sql"; printf '\nROLLBACK;\n'; } \
    | docker exec -i -e PGPASSWORD="$secret" -e PGOPTIONS='-c default_transaction_read_only=on -c statement_timeout=5000' pg \
      psql -X -qAt -v ON_ERROR_STOP=1 -h 127.0.0.1 -U mig -d sairo -f - > "$out/$1.txt"
  echo "== $1"; cat "$out/$1.txt"
  tail -1 "$out/$1.txt" | grep -qE '^end reached\|'
  diff <(sed '$d' "$out/$1.txt") - && echo "CHECK_PASS V$version $1"
}
batch() { as postgres -c "SET session_replication_role = replica" -c "INSERT INTO import_batch (id, office_id, uploaded_by_membership_id, source_system, target_type, file_object_key, file_name, row_count, status, executed_at) VALUES ($1, $2, 1, 'made', 'CUSTOMER', 'hidden-key', 'hidden-name.csv', $3, '$4', '2001-02-03 04:05:06+09')"; }

if [ "$version" = 132 ]; then
  ask empty <<< '없음(큰 파일 표가 아직 없음)'
  batch 1 900005 70 EXECUTING
  ask ordinary <<< '없음(큰 파일 표가 아직 없음)'
  exit 0
fi
ask empty <<< '없음'
batch 1 900005 70 EXECUTING
ask ordinary <<< '없음'
batch 2 900004 8000 EXECUTING
batch 3 900004 500 PREVIEW
batch 4 900004 9 COMPLETED
as postgres <<'SQL'
SET session_replication_role = replica;
INSERT INTO import_session (id, office_id, created_by_membership_id, status, run_mode, run_membership_id, run_requested_at, run_batch_ids, run_batch_versions, created_at, updated_at)
OVERRIDING SYSTEM VALUE VALUES
  (1, 900004, 1, 'RUNNING', 'EXECUTE', 1, '2001-02-03 04:00:00+09', '{2,3}', '{1,1}', now(), now()),
  (2, 900005, 1, 'RUNNING', 'EXECUTE', 1, '2001-02-03 04:00:00+09', '{1}', '{1}', now(), now()),
  (3, 900001, 1, 'IDLE', NULL, NULL, NULL, NULL, NULL, now(), now());
UPDATE import_batch SET session_id = CASE WHEN id = 1 THEN 2 ELSE 1 END;
INSERT INTO import_upload (office_id, membership_id, session_id, target_type, file_name, file_size, file_sha256, part_bytes, part_count, status, failure_code, total_rows, created_at, updated_at) VALUES
  (900001, 1, 3, 'CUSTOMER', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'UPLOADING', NULL, NULL, '2001-02-03 01:00:00+09', now()),
  (900001, 1, 3, 'PROPERTY', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'UPLOADING', NULL, NULL, '2001-02-02 15:30:00+00', now()),
  (900002, 1, 3, 'CUSTOMER', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'SPLITTING', NULL, 250000, '2001-02-03 02:00:00+09', now()),
  (900003, 1, 3, 'CUSTOMER', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'FAILED', 'SHEET_REQUIRED', NULL, '2001-02-03 03:00:00+09', now()),
  (900004, 1, 1, 'CUSTOMER', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'COMPLETED', NULL, 8509, '2001-02-03 03:30:00+09', now()),
  (900008, 1, 3, 'CUSTOMER', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'COMPLETED', NULL, 10, now(), now()),
  (900008, 1, 3, 'CUSTOMER', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'CANCELLED', NULL, 10, now(), now()),
  (900008, 1, 3, 'CUSTOMER', 'hidden-name.xlsx', 9, 'hidden-hash', 5, 2, 'FAILED', 'INTERNAL_ERROR', 10, now(), now());
SQL
if [ "$version" -ge 166 ]; then
  as postgres <<'SQL'
SET session_replication_role = replica;
INSERT INTO import_upload (kind, subject_id, user_id, office_id, file_name, file_size, file_sha256, part_bytes, part_count, status, created_at, updated_at) VALUES
  ('CONTRACT_DOCUMENT', 1, 1, 900006, 'hidden-name.pdf', 9, 'hidden-hash', 5, 2, 'UPLOADING', now(), now()),
  ('PROPERTY_PHOTO', 1, 1, 900007, 'hidden-name.jpg', 9, 'hidden-hash', 5, 2, 'UPLOADING', now(), now()),
  ('REGISTRATION_EVIDENCE', 1, 1, NULL, 'hidden-name.pdf', 9, 'hidden-hash', 5, 2, 'UPLOADING', now(), now());
SQL
fi
ask busy <<'X'
사무소 900001|큰 파일 올리는 중|2001-02-03 00:30:00|-
사무소 900001|큰 파일 올리는 중|2001-02-03 01:00:00|-
사무소 900002|큰 파일 나누는 중|2001-02-03 02:00:00|250000
사무소 900003|시트 고르기를 기다리는 중|2001-02-03 03:00:00|-
사무소 900004|큰 파일이 든 묶음 실행 중|2001-02-03 04:00:00|8500
사무소 900004|그 묶음의 가져오기 실행 중|2001-02-03 04:05:06|8000
X
if grep -q hidden "$out"/*.txt; then echo "a name or key was shown"; exit 1; fi
echo "CHECK_PASS V$version nothing but numbers, states and times"
