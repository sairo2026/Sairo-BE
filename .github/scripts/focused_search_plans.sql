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
SELECT :query0 = :query1 AND :query0 = :query2 AND :query0 = :query3 AS equivalent \gset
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
