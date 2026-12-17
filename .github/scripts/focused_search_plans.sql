SET statement_timeout = '45s';
SET track_io_timing = on;
SELECT current_setting('shared_buffers'), current_setting('effective_cache_size'),
       current_setting('max_parallel_workers_per_gather'), count(*) FROM customer;
CREATE UNLOGGED TABLE focused_customer_search AS
SELECT id, office_id, deleted_at, has_role_relation, lower(name) AS name, lower(phone) AS phone,
       secondary_phone
FROM customer
ORDER BY office_id, id;
ALTER TABLE focused_customer_search ADD PRIMARY KEY (id);
CREATE INDEX focused_customer_search_scope
    ON focused_customer_search (office_id,id) WHERE deleted_at IS NULL;
VACUUM ANALYZE focused_customer_search;
SELECT pg_size_pretty(pg_relation_size('focused_customer_search')) AS projected_heap,
       pg_size_pretty(pg_relation_size('customer')) AS original_heap;
CREATE UNLOGGED TABLE focused_customer_merged AS
SELECT c.* FROM focused_customer_search c JOIN (
    SELECT primary_customer_id AS id FROM customer_merge_log
    UNION SELECT merged_customer_id FROM customer_merge_log
) related USING (id);
ALTER TABLE focused_customer_merged ADD PRIMARY KEY (id);
VACUUM ANALYZE focused_customer_merged;
\timing

CREATE UNLOGGED TABLE focused_customer_one_digit AS
SELECT id, office_id, deleted_at, has_role_relation, lower(name) AS name,
       strpos(coalesce(phone, ''), '1') > 0 OR strpos(coalesce(secondary_phone, ''), '1') > 0 AS digit_hit
FROM customer ORDER BY office_id, id;
ALTER TABLE focused_customer_one_digit ADD PRIMARY KEY (id);
CREATE INDEX focused_customer_one_digit_scope
    ON focused_customer_one_digit (office_id,id) WHERE deleted_at IS NULL;
VACUUM ANALYZE focused_customer_one_digit;
SELECT pg_size_pretty(pg_relation_size('focused_customer_one_digit')) AS masked_heap;

\echo 한 자리 넓은 이름·전화 기존
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN customer member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN customer m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (strpos(coalesce(m.phone, ''), '1') > 0 OR strpos(coalesce(m.secondary_phone, ''), '1') > 0 OR lower(m.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits);
SELECT (WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN customer member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN customer m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (strpos(coalesce(m.phone, ''), '1') > 0 OR strpos(coalesce(m.secondary_phone, ''), '1') > 0 OR lower(m.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits)) AS query0 \gset
\echo :query0
\echo 한 자리 넓은 이름·전화 좁은 행
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN focused_customer_search member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_search m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (strpos(coalesce(m.phone, ''), '1') > 0 OR strpos(coalesce(m.secondary_phone, ''), '1') > 0 OR lower(m.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits);
SELECT (WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN focused_customer_search member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_search m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (strpos(coalesce(m.phone, ''), '1') > 0 OR strpos(coalesce(m.secondary_phone, ''), '1') > 0 OR lower(m.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits)) AS query1 \gset
\echo :query1
\echo 한 자리 넓은 이름·전화 병합 행 분리
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN focused_customer_search member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_merged m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (strpos(coalesce(m.phone, ''), '1') > 0 OR strpos(coalesce(m.secondary_phone, ''), '1') > 0 OR lower(m.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits);
SELECT (WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN focused_customer_search member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_merged m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (strpos(coalesce(m.phone, ''), '1') > 0 OR strpos(coalesce(m.secondary_phone, ''), '1') > 0 OR lower(m.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (strpos(coalesce(c.phone, ''), '1') > 0 OR strpos(coalesce(c.secondary_phone, ''), '1') > 0 OR lower(c.name) LIKE '%가상고객 1%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits)) AS query2 \gset
\echo :query2
\echo 한 자리 넓은 이름·전화 전화 숫자 포함 여부와 이름
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN focused_customer_one_digit member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_one_digit m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (m.digit_hit OR m.name LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_one_digit c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (c.digit_hit OR c.name LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_one_digit c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (c.digit_hit OR c.name LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits);
SELECT (WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id, l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id = l.primary_customer_id) UNION ALL SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON l.primary_customer_id = cl.member_id JOIN focused_customer_one_digit member ON member.id = l.merged_customer_id AND member.office_id = '1') , member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_one_digit m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (m.digit_hit OR m.name LIKE '%가상고객 1%' ESCAPE '\') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_one_digit c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (c.digit_hit OR c.name LIKE '%가상고객 1%' ESCAPE '\')) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_one_digit c WHERE c.office_id = '1' AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND c.deleted_at IS NULL AND (c.digit_hit OR c.name LIKE '%가상고객 1%' ESCAPE '\') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node))) merged_hits)) AS query3 \gset
\echo :query3
\echo 한 자리 넓은 이름·전화 병합 일치 한 번 확인
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE matched_members AS MATERIALIZED (
    SELECT l.primary_customer_id, l.office_id, matching_member.deleted_at
    FROM customer_merge_log l
    CROSS JOIN LATERAL (
        SELECT m.deleted_at FROM focused_customer_one_digit m
        WHERE m.id = l.merged_customer_id AND m.office_id = l.merged_office_id AND (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
        OFFSET 0
    ) matching_member
    WHERE l.merged_office_id = 1
), member_up(node) AS (
    SELECT primary_customer_id FROM matched_members WHERE office_id = 1
    UNION
    SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l
    ON l.merged_customer_id = u.node AND l.office_id = 1
)
SELECT (SELECT count(*) FROM focused_customer_one_digit
        WHERE office_id = 1 AND deleted_at IS NULL AND (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\'))
     - (SELECT count(*) FROM matched_members WHERE deleted_at IS NULL)
     + (SELECT count(*) FROM (
            SELECT node FROM member_up u
            WHERE NOT EXISTS (SELECT FROM customer_merge_log l WHERE l.merged_customer_id = u.node)
        ) roots CROSS JOIN LATERAL (
            SELECT 1 FROM focused_customer_one_digit
            WHERE id = roots.node AND office_id = 1 AND deleted_at IS NULL AND NOT (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
            OFFSET 0
        ) matching_root);
SELECT (WITH RECURSIVE matched_members AS MATERIALIZED (
    SELECT l.primary_customer_id, l.office_id, matching_member.deleted_at
    FROM customer_merge_log l
    CROSS JOIN LATERAL (
        SELECT m.deleted_at FROM focused_customer_one_digit m
        WHERE m.id = l.merged_customer_id AND m.office_id = l.merged_office_id AND (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
        OFFSET 0
    ) matching_member
    WHERE l.merged_office_id = 1
), member_up(node) AS (
    SELECT primary_customer_id FROM matched_members WHERE office_id = 1
    UNION
    SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l
    ON l.merged_customer_id = u.node AND l.office_id = 1
)
SELECT (SELECT count(*) FROM focused_customer_one_digit
        WHERE office_id = 1 AND deleted_at IS NULL AND (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\'))
     - (SELECT count(*) FROM matched_members WHERE deleted_at IS NULL)
     + (SELECT count(*) FROM (
            SELECT node FROM member_up u
            WHERE NOT EXISTS (SELECT FROM customer_merge_log l WHERE l.merged_customer_id = u.node)
        ) roots CROSS JOIN LATERAL (
            SELECT 1 FROM focused_customer_one_digit
            WHERE id = roots.node AND office_id = 1 AND deleted_at IS NULL AND NOT (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
            OFFSET 0
        ) matching_root)) AS query4 \gset
\echo :query4
\echo 한 자리 넓은 이름·전화 검색 자료 한 번 읽어 직접 건수와 시작 멤버 확인
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE matched AS MATERIALIZED (
    SELECT count(*) FILTER (WHERE c.deleted_at IS NULL AND l.merged_customer_id IS NULL) AS direct_total,
           array_agg(l.primary_customer_id) FILTER (WHERE l.office_id = 1) AS parent_ids
    FROM focused_customer_one_digit c
    LEFT JOIN customer_merge_log l ON l.merged_customer_id = c.id AND l.merged_office_id = c.office_id
    WHERE c.office_id = 1 AND (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
), member_up(node) AS (
    SELECT unnest(parent_ids) FROM matched
    UNION
    SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l
    ON l.merged_customer_id = u.node AND l.office_id = 1
)
SELECT (SELECT direct_total FROM matched)
     + (SELECT count(*) FROM (
            SELECT node FROM member_up u
            WHERE NOT EXISTS (SELECT FROM customer_merge_log l WHERE l.merged_customer_id = u.node)
        ) roots CROSS JOIN LATERAL (
            SELECT 1 FROM focused_customer_one_digit
            WHERE id = roots.node AND office_id = 1 AND deleted_at IS NULL AND NOT (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
            OFFSET 0
        ) matching_root);
SELECT (WITH RECURSIVE matched AS MATERIALIZED (
    SELECT count(*) FILTER (WHERE c.deleted_at IS NULL AND l.merged_customer_id IS NULL) AS direct_total,
           array_agg(l.primary_customer_id) FILTER (WHERE l.office_id = 1) AS parent_ids
    FROM focused_customer_one_digit c
    LEFT JOIN customer_merge_log l ON l.merged_customer_id = c.id AND l.merged_office_id = c.office_id
    WHERE c.office_id = 1 AND (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
), member_up(node) AS (
    SELECT unnest(parent_ids) FROM matched
    UNION
    SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l
    ON l.merged_customer_id = u.node AND l.office_id = 1
)
SELECT (SELECT direct_total FROM matched)
     + (SELECT count(*) FROM (
            SELECT node FROM member_up u
            WHERE NOT EXISTS (SELECT FROM customer_merge_log l WHERE l.merged_customer_id = u.node)
        ) roots CROSS JOIN LATERAL (
            SELECT 1 FROM focused_customer_one_digit
            WHERE id = roots.node AND office_id = 1 AND deleted_at IS NULL AND NOT (digit_hit OR name LIKE '%가상고객 1%' ESCAPE '\')
            OFFSET 0
        ) matching_root)) AS query5 \gset
\echo :query5
SELECT :query0 = :query1 AND :query0 = :query2 AND :query0 = :query3 AND :query0 = :query4 AND :query0 = :query5 AS equivalent \gset
\if :equivalent
\echo 정확 건수 동등
\else
SELECT 1 / 0;
\endif
\echo 두 자리 전화 기존
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN customer m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits);
SELECT (WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN customer m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits)) AS query0 \gset
\echo :query0
\echo 두 자리 전화 좁은 행
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_search m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits);
SELECT (WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_search m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits)) AS query1 \gset
\echo :query1
\echo 두 자리 전화 병합 행 분리
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_merged m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits);
SELECT (WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_merged m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits)) AS query2 \gset
\echo :query2
SELECT :query0 = :query1 AND :query0 = :query2 AS equivalent \gset
\if :equivalent
\echo 정확 건수 동등
\else
SELECT 1 / 0;
\endif
\echo 희소 이름·전화 기존
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN customer m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(m.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits);
SELECT (WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN customer m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(m.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM customer c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits)) AS query0 \gset
\echo :query0
\echo 희소 이름·전화 좁은 행
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_search m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(m.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits);
SELECT (WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_search m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(m.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits)) AS query1 \gset
\echo :query1
\echo 희소 이름·전화 병합 행 분리
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_merged m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(m.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits);
SELECT (WITH RECURSIVE role_ancestors(customer_id) AS (
	  SELECT l.primary_customer_id
	  FROM customer_merge_log l
	  WHERE l.office_id = '1' AND l.merged_office_id = '1' AND l.merged_role_relation
	  UNION
	  SELECT l.primary_customer_id FROM role_ancestors a
	  JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
	    AND l.office_id = '1'
	), merged_role_roots AS MATERIALIZED (
	  SELECT a.customer_id AS root_id FROM role_ancestors a
	  WHERE NOT EXISTS (
	    SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
	  )
	), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
	, member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l JOIN focused_customer_merged m ON m.id = l.merged_customer_id WHERE l.office_id = '1' AND l.merged_office_id = '1' AND (lower(m.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(m.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') UNION SELECT l.primary_customer_id FROM member_up u JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = '1') SELECT (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') AND NOT c.has_role_relation AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) direct_hits) + (SELECT count(*) FROM (SELECT c.id FROM focused_customer_search c WHERE c.office_id = '1' AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids) AND c.deleted_at IS NULL AND (lower(c.name) LIKE '%가상고객 19999%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 19999%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*9\D*9\D*9\D*9' OR coalesce(c.secondary_phone, '') ~ '1\D*9\D*9\D*9\D*9') IS NOT TRUE AND c.id IN (SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log x WHERE x.merged_customer_id = u.node)) AND c.has_role_relation IS NOT TRUE AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)) merged_hits)) AS query2 \gset
\echo :query2
SELECT :query0 = :query1 AND :query0 = :query2 AS equivalent \gset
\if :equivalent
\echo 정확 건수 동등
\else
SELECT 1 / 0;
\endif
CREATE TEMP VIEW prefix_old AS WITH RECURSIVE prefix AS MATERIALIZED (SELECT c.id, c.updated_at, c.name, c.phone, c.secondary_phone FROM customer c WHERE c.office_id = 2 AND c.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) ORDER BY c.updated_at DESC, c.id DESC LIMIT 2000), prefix_closure(root_id, member_id) AS (SELECT p.id, p.id FROM prefix p UNION ALL SELECT pc.root_id, l.merged_customer_id FROM prefix_closure pc JOIN customer_merge_log l ON l.primary_customer_id = pc.member_id WHERE (SELECT member.office_id FROM customer member WHERE member.id = l.merged_customer_id) = 2), matched AS MATERIALIZED (SELECT c.id, c.updated_at FROM prefix c WHERE (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') OR c.id IN (SELECT pc.root_id FROM prefix_closure pc WHERE pc.member_id <> pc.root_id AND (SELECT (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') FROM customer m WHERE m.id = pc.member_id AND m.office_id = 2))) SELECT (SELECT count(*) FROM prefix) AS scanned, (SELECT count(*) FROM matched) AS found, ARRAY(SELECT c.id FROM matched c ORDER BY c.updated_at DESC, c.id DESC LIMIT 26 OFFSET 0) AS ids;
CREATE TEMP VIEW prefix_new AS WITH RECURSIVE prefix AS MATERIALIZED (SELECT c.id, c.updated_at, c.name, c.phone, c.secondary_phone FROM customer c WHERE c.office_id = 2 AND c.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) ORDER BY c.updated_at DESC, c.id DESC LIMIT 2000), prefix_closure(root_id, member_id) AS (SELECT p.id, p.id FROM prefix p UNION ALL SELECT pc.root_id, l.merged_customer_id FROM prefix_closure pc JOIN customer_merge_log l ON l.primary_customer_id = pc.member_id WHERE l.merged_office_id = 2), matched AS MATERIALIZED (SELECT c.id, c.updated_at FROM prefix c WHERE (lower(c.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(c.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(c.phone, '') ~ '1\D*2' OR coalesce(c.secondary_phone, '') ~ '1\D*2') OR c.id IN (SELECT pc.root_id FROM prefix_closure pc WHERE pc.member_id <> pc.root_id AND (SELECT (lower(m.name) LIKE '%가상고객 12%' ESCAPE '\' OR lower(coalesce(m.phone, '')) LIKE '%가상고객 12%' ESCAPE '\' OR coalesce(m.phone, '') ~ '1\D*2' OR coalesce(m.secondary_phone, '') ~ '1\D*2') FROM customer m WHERE m.id = pc.member_id AND m.office_id = 2))) SELECT (SELECT count(*) FROM prefix) AS scanned, (SELECT count(*) FROM matched) AS found, ARRAY(SELECT c.id FROM matched c ORDER BY c.updated_at DESC, c.id DESC LIMIT 26 OFFSET 0) AS ids;
\echo 중형 앞부분 기존
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM prefix_old;
\echo 중형 앞부분 병합 이력 사무소 사용
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS) SELECT * FROM prefix_new;
SELECT (a.scanned, a.found, a.ids) = (b.scanned, b.found, b.ids) AS same_prefix FROM prefix_old a CROSS JOIN prefix_new b \gset
\if :same_prefix
\echo 중형 앞부분 건수와 ID 순서 동등
\else
SELECT 1 / 0;
\endif

CREATE UNLOGGED TABLE focused_property_search AS
SELECT id, office_id, lower(name) AS name_folded, lower(coalesce(address, '')) AS address_folded
FROM property WHERE deleted_at IS NULL
ORDER BY office_id, id;
ALTER TABLE focused_property_search ADD PRIMARY KEY (id);
CREATE INDEX focused_property_scope ON focused_property_search (office_id, id);
ANALYZE focused_property_search;

\echo 매물 사무소 뒤쪽 표본 기존
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS)
SELECT id, name_folded, address_folded FROM focused_property_search
WHERE office_id = 1 ORDER BY id DESC LIMIT 128;

\echo 매물 사무소 뒤쪽 표본 복합 범위
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS)
SELECT id, name_folded, address_folded FROM focused_property_search
WHERE office_id BETWEEN 1 AND 1 ORDER BY office_id DESC, id DESC LIMIT 128;

SELECT ARRAY(SELECT id FROM focused_property_search WHERE office_id = 1 ORDER BY id DESC LIMIT 128)
    = ARRAY(SELECT id FROM focused_property_search WHERE office_id BETWEEN 1 AND 1
            ORDER BY office_id DESC, id DESC LIMIT 128) AS same_property_sample \gset
\if :same_property_sample
\echo 매물 표본 ID 행과 순서 동등
\else
SELECT 1 / 0;
\endif

\echo 무필터 GET 매물 원본 정확 건수
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS)
SELECT count(*) FROM property WHERE office_id = 1 AND deleted_at IS NULL;
\echo 무필터 GET 매물 사본 정확 건수
EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SETTINGS)
SELECT count(*) FROM focused_property_search WHERE office_id = 1;
SELECT (SELECT count(*) FROM property WHERE office_id = 1 AND deleted_at IS NULL)
     = (SELECT count(*) FROM focused_property_search WHERE office_id = 1) AS same_property_total \gset
\if :same_property_total
\echo 무필터 매물 정확 건수 동등
\else
SELECT 1 / 0;
\endif
