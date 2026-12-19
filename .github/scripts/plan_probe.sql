\set ON_ERROR_STOP off
\set QUIET on
\pset pager off
\timing off
\echo '#### 0. 환경'
SELECT version();
SELECT name, setting FROM pg_settings
WHERE name IN ('shared_buffers', 'effective_io_concurrency', 'random_page_cost', 'work_mem',
               'max_parallel_workers_per_gather', 'jit') ORDER BY name;
CREATE EXTENSION IF NOT EXISTS pgstattuple;
SELECT o AS probe_office FROM (
    SELECT office_id AS o FROM public.customer GROUP BY office_id ORDER BY count(*) DESC LIMIT 1) t \gset
SELECT :probe_office AS 가장_큰_사무소;
SELECT office_id, count(*) AS customers FROM public.customer GROUP BY office_id ORDER BY count(*) DESC LIMIT 4;

\echo '#### 1. 크기와 밀도'
SELECT c.relname, c.relkind, c.relpages, c.reltuples::bigint AS reltuples,
       pg_relation_size(c.oid) AS bytes,
       CASE WHEN c.relpages > 0 THEN round(c.reltuples::numeric / c.relpages, 1) END AS 행_또는_항목_블록당
FROM pg_class c
WHERE c.relname IN ('customer', 'customer_exact_search_row', 'customer_exact_phone_pair',
                    'ix_customer_without_role_relation', 'ix_customer_exact_search_scope',
                    'ix_customer_exact_visible_name_trgm', 'ix_customer_office_updated_active',
                    'ix_customer_office_visible_cover', 'ix_customer_exact_phone_pair_active')
ORDER BY c.relname;
SELECT 'ix_customer_without_role_relation' AS index_name, * FROM pgstatindex('public.ix_customer_without_role_relation');
SELECT 'ix_customer_exact_search_scope' AS index_name, * FROM pgstatindex('public.ix_customer_exact_search_scope');
SELECT 'customer' AS table_name, * FROM pgstattuple_approx('public.customer');
SELECT 'customer_exact_search_row' AS table_name, * FROM pgstattuple_approx('public.customer_exact_search_row');
SELECT count(*) AS 관계없는_활성_전체, count(*) FILTER (WHERE office_id = :probe_office) AS 큰_사무소
FROM public.customer WHERE NOT has_role_relation AND deleted_at IS NULL;
SELECT round(avg(pg_column_size(name)), 1) AS name_bytes, round(avg(pg_column_size(phone)), 1) AS phone_bytes,
       round(avg(pg_column_size(secondary_phone)), 1) AS secondary_bytes,
       round(avg(pg_column_size(c.*)), 1) AS customer_row_bytes
FROM public.customer c WHERE office_id = :probe_office;
SELECT round(avg(pg_column_size(r.*)), 1) AS exact_row_bytes FROM public.customer_exact_search_row r
WHERE office_id = :probe_office;
SELECT relallvisible, relpages FROM pg_class WHERE relname IN ('customer', 'customer_exact_search_row');

\echo '#### 2. 쿼리 1: 관계 없는 활성 고객 20,001개 탐침 (현행)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
SELECT count(*) FROM (SELECT 1 FROM public.customer c
    WHERE c.office_id = :probe_office AND NOT c.has_role_relation AND c.deleted_at IS NULL LIMIT 20001) without_relation;

\echo '#### 3. 쿼리 2: 한 자리 정확 건수 (현행)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
SELECT count(*) FROM public.customer_exact_search_row c
WHERE c.office_id = :probe_office AND c.archived = false AND NOT c.merged_member
  AND ((c.phone_digit_bits & 2) <> 0 OR c.name_folded LIKE '%가상고객 1%' ESCAPE '\');

\echo '#### 4. 후보 색인 생성'
\timing on
CREATE INDEX perf_customer_without_relation_probe ON public.customer (office_id, id)
    WHERE NOT has_role_relation AND deleted_at IS NULL;
CREATE INDEX perf_customer_exact_bits_probe ON public.customer_exact_search_row (office_id, archived, id)
    INCLUDE (name_folded, phone_digit_bits) WHERE NOT merged_member;
\timing off
VACUUM (ANALYZE) public.customer_exact_search_row;
ANALYZE public.customer;
SELECT c.relname, c.relpages, c.reltuples::bigint, pg_relation_size(c.oid) AS bytes
FROM pg_class c WHERE c.relname IN ('perf_customer_without_relation_probe', 'perf_customer_exact_bits_probe');
SELECT 'perf_customer_without_relation_probe' AS index_name, * FROM pgstatindex('public.perf_customer_without_relation_probe');
SELECT 'perf_customer_exact_bits_probe' AS index_name, * FROM pgstatindex('public.perf_customer_exact_bits_probe');

\echo '#### 5. 쿼리 1 후보: 같은 SQL, 얇은 부분 색인'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
SELECT count(*) FROM (SELECT 1 FROM public.customer c
    WHERE c.office_id = :probe_office AND NOT c.has_role_relation AND c.deleted_at IS NULL LIMIT 20001) without_relation;
\echo '#### 5b. 쿼리 1 후보: 기존 색인만 두고 순차·비트맵을 끈 현행 대조(값 확인용)'
BEGIN;
SET LOCAL enable_indexscan = off;
SET LOCAL enable_indexonlyscan = off;
SET LOCAL enable_bitmapscan = off;
SELECT count(*) AS 순차_스캔_건수 FROM public.customer c
WHERE c.office_id = :probe_office AND NOT c.has_role_relation AND c.deleted_at IS NULL;
COMMIT;
SELECT count(*) AS 후보_색인_건수 FROM public.customer c
WHERE c.office_id = :probe_office AND NOT c.has_role_relation AND c.deleted_at IS NULL;

\echo '#### 6. 쿼리 2 후보: 쿼리는 그대로, 이름·숫자 열을 담은 부분 색인 (옵티마이저 선택)'
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
SELECT count(*) FROM public.customer_exact_search_row c
WHERE c.office_id = :probe_office AND c.archived = false AND NOT c.merged_member
  AND ((c.phone_digit_bits & 2) <> 0 OR c.name_folded LIKE '%가상고객 1%' ESCAPE '\');
\echo '#### 6b. 쿼리 2 후보: 같은 쿼리를 색인 전용 스캔으로 강제한 블록 수 (옵티마이저가 고르지 않을 때의 한계 확인)'
BEGIN;
SET LOCAL enable_seqscan = off;
SET LOCAL enable_bitmapscan = off;
SET LOCAL max_parallel_workers_per_gather = 0;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
SELECT count(*) FROM public.customer_exact_search_row c
WHERE c.office_id = :probe_office AND c.archived = false AND NOT c.merged_member
  AND ((c.phone_digit_bits & 2) <> 0 OR c.name_folded LIKE '%가상고객 1%' ESCAPE '\');
COMMIT;

\echo '#### 7. 결과 일치 증명 (같은 쿼리를 순차 스캔과 색인 전용 스캔으로 각각 실행해 id 집합을 양방향 EXCEPT)'
CREATE TEMP TABLE probe_a (id bigint);
CREATE TEMP TABLE probe_b (id bigint);
DO $$
DECLARE
    office bigint;
    digit int;
    kw text;
    only_a bigint;
    only_b bigint;
    total_a bigint;
    total_b bigint;
    cases int := 0;
    bad int := 0;
    sql text := $q$
        SELECT c.id FROM public.customer_exact_search_row c
        WHERE c.office_id = $1 AND c.archived = false AND NOT c.merged_member
          AND ((c.phone_digit_bits & $2) <> 0 OR c.name_folded LIKE $3 ESCAPE '\')$q$;
BEGIN
    FOREACH kw IN ARRAY ARRAY['%가상고객 1%', '%1%', '%없는이름%'] LOOP
        FOR office IN SELECT DISTINCT office_id FROM public.customer_exact_search_row ORDER BY 1 LIMIT 4 LOOP
            FOR digit IN 0..9 LOOP
                PERFORM set_config('enable_seqscan', 'on', true);
                PERFORM set_config('enable_indexscan', 'off', true);
                PERFORM set_config('enable_indexonlyscan', 'off', true);
                PERFORM set_config('enable_bitmapscan', 'off', true);
                TRUNCATE probe_a;
                EXECUTE 'INSERT INTO probe_a ' || sql USING office, 1 << digit, kw;
                PERFORM set_config('enable_seqscan', 'off', true);
                PERFORM set_config('enable_indexonlyscan', 'on', true);
                TRUNCATE probe_b;
                EXECUTE 'INSERT INTO probe_b ' || sql USING office, 1 << digit, kw;
                SELECT count(*) INTO only_a FROM (SELECT id FROM probe_a EXCEPT SELECT id FROM probe_b) d;
                SELECT count(*) INTO only_b FROM (SELECT id FROM probe_b EXCEPT SELECT id FROM probe_a) d;
                SELECT count(*) INTO total_a FROM probe_a;
                SELECT count(*) INTO total_b FROM probe_b;
                cases := cases + 1;
                IF only_a <> 0 OR only_b <> 0 OR total_a <> total_b THEN
                    bad := bad + 1;
                    RAISE NOTICE '불일치 office=% digit=% kw=% 순차만=% 색인만=% 건수=%/%', office, digit, kw, only_a, only_b, total_a, total_b;
                END IF;
            END LOOP;
        END LOOP;
    END LOOP;
    PERFORM set_config('enable_seqscan', 'on', true);
    PERFORM set_config('enable_indexscan', 'on', true);
    PERFORM set_config('enable_bitmapscan', 'on', true);
    RAISE NOTICE '쿼리 2 일치 시험: 사례 % 건, 불일치 % 건', cases, bad;
END
$$;
DO $$
DECLARE
    office bigint;
    seq_count bigint;
    idx_count bigint;
    cases int := 0;
    bad int := 0;
BEGIN
    FOR office IN SELECT DISTINCT office_id FROM public.customer ORDER BY 1 LIMIT 60 LOOP
        SELECT count(*) INTO idx_count FROM (SELECT 1 FROM public.customer c
            WHERE c.office_id = office AND NOT c.has_role_relation AND c.deleted_at IS NULL LIMIT 20001) t;
        SELECT count(*) INTO seq_count FROM (SELECT 1 FROM public.customer c
            WHERE c.office_id + 0 = office AND NOT c.has_role_relation AND c.deleted_at IS NULL LIMIT 20001) t;
        cases := cases + 1;
        IF idx_count <> seq_count THEN
            bad := bad + 1;
            RAISE NOTICE '불일치 office=% 색인=% 순차=%', office, idx_count, seq_count;
        END IF;
    END LOOP;
    RAISE NOTICE '쿼리 1 일치 시험: 사무소 % 곳, 불일치 % 곳', cases, bad;
END
$$;

\echo '#### 8. 쓰기 비용: 큰 사무소 고객 1만 행 갱신 (롤백), 후보 색인 포함·제외'
\echo '-- 8a: 후보 색인 포함'
BEGIN;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
UPDATE public.customer SET updated_at = now()
WHERE id IN (SELECT id FROM public.customer WHERE office_id = :probe_office ORDER BY id LIMIT 10000);
ROLLBACK;
BEGIN;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
UPDATE public.customer SET updated_at = now()
WHERE id IN (SELECT id FROM public.customer WHERE office_id = :probe_office ORDER BY id LIMIT 10000);
ROLLBACK;
DROP INDEX public.perf_customer_without_relation_probe;
DROP INDEX public.perf_customer_exact_bits_probe;
\echo '-- 8b: 후보 색인 제외(현행)'
BEGIN;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
UPDATE public.customer SET updated_at = now()
WHERE id IN (SELECT id FROM public.customer WHERE office_id = :probe_office ORDER BY id LIMIT 10000);
ROLLBACK;
BEGIN;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF, SUMMARY ON)
UPDATE public.customer SET updated_at = now()
WHERE id IN (SELECT id FROM public.customer WHERE office_id = :probe_office ORDER BY id LIMIT 10000);
ROLLBACK;
\echo '#### 끝'
