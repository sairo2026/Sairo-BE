\set ON_ERROR_STOP on
SET statement_timeout = '60s';
SET track_io_timing = on;

SELECT office_id FROM perf_seed_office WHERE kind = 'LARGE' \gset
\set property_keyword '%가상매물%'
\echo '매물 이름·주소·연락 관계의 동일 결과와 포함 색인 계획'

CREATE TEMP VIEW focused_property_contacts AS
SELECT DISTINCT oo.property_id
FROM (
    SELECT c.id FROM customer c
    WHERE c.office_id = :office_id AND lower(c.name) LIKE :'property_keyword'
    UNION
    SELECT l.primary_customer_id
    FROM customer c JOIN customer_merge_log l ON l.merged_customer_id = c.id
    WHERE c.office_id = :office_id AND lower(c.name) LIKE :'property_keyword'
) customers
JOIN property_owner_occupant oo ON oo.customer_id = customers.id AND oo.office_id = :office_id;

CREATE TEMP VIEW focused_property_original AS
SELECT count(*) AS exact_count FROM property p
WHERE p.office_id = :office_id AND p.deleted_at IS NULL AND (
    lower(p.name) LIKE :'property_keyword' OR lower(coalesce(p.address, '')) LIKE :'property_keyword'
    OR p.id = ANY(ARRAY(SELECT property_id FROM focused_property_contacts)));

EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM focused_property_original;

CREATE INDEX focused_property_count_cover ON property(office_id,id)
    INCLUDE(name,address) WHERE deleted_at IS NULL;
ANALYZE property;
SELECT pg_size_pretty(pg_relation_size('focused_property_count_cover')) AS property_index_bytes;

CREATE TEMP VIEW focused_property_ordered AS
SELECT count(*) AS exact_count
FROM (SELECT id, name, address FROM property WHERE office_id = :office_id AND deleted_at IS NULL
      ORDER BY id OFFSET 0) p
WHERE lower(p.name) LIKE :'property_keyword' OR lower(coalesce(p.address, '')) LIKE :'property_keyword'
    OR p.id = ANY(ARRAY(SELECT property_id FROM focused_property_contacts));

EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM focused_property_original;
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM focused_property_ordered;
BEGIN;
SET LOCAL enable_seqscan = off;
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM focused_property_original;
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM focused_property_ordered;
COMMIT;
SELECT original.exact_count AS original_count, ordered.exact_count AS ordered_count,
       original.exact_count = ordered.exact_count AS same_property_count
FROM focused_property_original original CROSS JOIN focused_property_ordered ordered \gset
\echo :original_count :ordered_count
\if :same_property_count
\echo '매물 건수 일치'
\else
\echo '매물 건수 불일치'
SELECT 1 / 0;
\endif

\echo '미리보기 관계 후보의 정렬 색인 대조'
CREATE TEMP VIEW focused_preview_names AS
SELECT '가상고객' || n AS name_key FROM generate_series(6500,6999) n;

CREATE TEMP VIEW focused_preview_original AS
SELECT matched.id, wanted.name_key,
       regexp_replace(coalesce(matched.phone,''),'\D','','g') AS phone,
       regexp_replace(coalesce(matched.secondary_phone,''),'\D','','g') AS secondary
FROM focused_preview_names wanted CROSS JOIN LATERAL (
    SELECT c.id,c.phone,c.secondary_phone FROM customer c
    WHERE c.office_id = :office_id AND c.deleted_at IS NULL
      AND lower(regexp_replace(c.name,'\s+','','g')) = wanted.name_key
      AND NOT EXISTS (SELECT FROM customer_merge_log l WHERE l.merged_customer_id=c.id)
    ORDER BY c.id + 0 LIMIT 4
) matched ORDER BY matched.id;

EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM focused_preview_original;
CREATE INDEX focused_customer_preview_cover
    ON customer(office_id,(lower(regexp_replace(name,'\s+','','g'))),id)
    INCLUDE(phone,secondary_phone) WHERE deleted_at IS NULL;
ANALYZE customer;
SELECT pg_size_pretty(pg_relation_size('focused_customer_preview_cover')) AS preview_index_bytes;

CREATE TEMP VIEW focused_preview_ordered AS
SELECT matched.id, wanted.name_key,
       regexp_replace(coalesce(matched.phone,''),'\D','','g') AS phone,
       regexp_replace(coalesce(matched.secondary_phone,''),'\D','','g') AS secondary
FROM focused_preview_names wanted CROSS JOIN LATERAL (
    SELECT c.id,c.phone,c.secondary_phone FROM customer c
    WHERE c.office_id = :office_id AND c.deleted_at IS NULL
      AND lower(regexp_replace(c.name,'\s+','','g')) = wanted.name_key
      AND NOT EXISTS (SELECT FROM customer_merge_log l WHERE l.merged_customer_id=c.id)
    ORDER BY c.id LIMIT 4
) matched ORDER BY matched.id;

EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM focused_preview_ordered;
SELECT (SELECT count(*) FROM focused_preview_original) AS original_rows,
       (SELECT count(*) FROM focused_preview_ordered) AS ordered_rows,
       (SELECT count(*) FROM (
           (SELECT * FROM focused_preview_original EXCEPT ALL SELECT * FROM focused_preview_ordered)
           UNION ALL
           (SELECT * FROM focused_preview_ordered EXCEPT ALL SELECT * FROM focused_preview_original)
       ) differences) AS row_differences \gset
\echo :original_rows :ordered_rows :row_differences
SELECT :row_differences = 0 AS same_preview_rows \gset
\if :same_preview_rows
\echo '미리보기 관계 후보 행 일치'
\else
SELECT 1 / 0;
\endif
