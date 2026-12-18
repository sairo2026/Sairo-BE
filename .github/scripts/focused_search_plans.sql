
SET statement_timeout='90s';
SET track_io_timing=on;
\timing
CREATE TEMP TABLE contact_input(ordinal integer, name_key text, phone_digits text);

\set scope 2


\echo 대상 사무소 2
TRUNCATE contact_input;
INSERT INTO contact_input
SELECT i, '가상고객'||g, CASE WHEN i%5=0 THEN '000'||lpad((g/10000)::text,4,'0')||
       lpad((g%10000)::text,4,'0') ELSE '0005000'||lpad((g%10000)::text,4,'0') END
FROM generate_series(1,500) i
CROSS JOIN LATERAL (SELECT 1+((i*37+1234)% 9800) AS g) measured;

\echo 기존 두 번 읽기
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS) WITH RECURSIVE keys AS MATERIALIZED (
                SELECT DISTINCT name_key, phone_digits
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                ORDER BY name_key, phone_digits
            ), hit AS MATERIALIZED (
                SELECT p.id FROM keys k JOIN customer p ON p.office_id = :scope
                 AND lower(regexp_replace(p.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(p.phone, ''), '\D', '', 'g') = k.phone_digits
                UNION
                SELECT s.id FROM keys k JOIN customer s ON s.office_id = :scope
                 AND lower(regexp_replace(s.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(s.secondary_phone, ''), '\D', '', 'g') = k.phone_digits
            ), matched AS MATERIALIZED (
                SELECT c.id, lower(regexp_replace(c.name, '\s+', '', 'g')) AS name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM hit JOIN customer c ON c.id = hit.id
                WHERE c.office_id = :scope
                  AND lower(regexp_replace(c.name, '\s+', '', 'g')) IN (SELECT name_key FROM contact_input)
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
\echo 이름별 한 번 읽기
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS) WITH RECURSIVE keys_by_name AS MATERIALIZED (
                SELECT name_key, array_agg(DISTINCT phone_digits) AS phones
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                WHERE name_key = ANY(CAST(ARRAY(SELECT name_key FROM contact_input) AS text[]))
                GROUP BY name_key
                ORDER BY name_key
            ), matched AS MATERIALIZED (
                SELECT c.id, k.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM keys_by_name k
                JOIN customer c ON c.office_id = :scope
                 AND lower(regexp_replace(c.name, '\s+', '', 'g')) = k.name_key
                 AND (regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') = ANY(k.phones)
                   OR regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') = ANY(k.phones))
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
CREATE TEMP TABLE old_contact(id,name_key,primary_digits,secondary_digits,archived) AS WITH RECURSIVE keys AS MATERIALIZED (
                SELECT DISTINCT name_key, phone_digits
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                ORDER BY name_key, phone_digits
            ), hit AS MATERIALIZED (
                SELECT p.id FROM keys k JOIN customer p ON p.office_id = :scope
                 AND lower(regexp_replace(p.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(p.phone, ''), '\D', '', 'g') = k.phone_digits
                UNION
                SELECT s.id FROM keys k JOIN customer s ON s.office_id = :scope
                 AND lower(regexp_replace(s.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(s.secondary_phone, ''), '\D', '', 'g') = k.phone_digits
            ), matched AS MATERIALIZED (
                SELECT c.id, lower(regexp_replace(c.name, '\s+', '', 'g')) AS name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM hit JOIN customer c ON c.id = hit.id
                WHERE c.office_id = :scope
                  AND lower(regexp_replace(c.name, '\s+', '', 'g')) IN (SELECT name_key FROM contact_input)
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
CREATE TEMP TABLE new_contact(id,name_key,primary_digits,secondary_digits,archived) AS WITH RECURSIVE keys_by_name AS MATERIALIZED (
                SELECT name_key, array_agg(DISTINCT phone_digits) AS phones
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                WHERE name_key = ANY(CAST(ARRAY(SELECT name_key FROM contact_input) AS text[]))
                GROUP BY name_key
                ORDER BY name_key
            ), matched AS MATERIALIZED (
                SELECT c.id, k.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM keys_by_name k
                JOIN customer c ON c.office_id = :scope
                 AND lower(regexp_replace(c.name, '\s+', '', 'g')) = k.name_key
                 AND (regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') = ANY(k.phones)
                   OR regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') = ANY(k.phones))
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;

SELECT count(*) AS actual,
 NOT EXISTS ((TABLE old_contact EXCEPT ALL TABLE new_contact)
 UNION ALL (TABLE new_contact EXCEPT ALL TABLE old_contact)) AS same
FROM old_contact \gset
\echo 전화 후보 수 :actual 값 동등 :same
\if :same
\else
SELECT 1/0;
\endif
DROP TABLE old_contact,new_contact;

\set scope 1


\echo 대상 사무소 1
TRUNCATE contact_input;
INSERT INTO contact_input
SELECT i, '가상고객'||g, CASE WHEN i%5=0 THEN '000'||lpad((g/10000)::text,4,'0')||
       lpad((g%10000)::text,4,'0') ELSE '0005000'||lpad((g%10000)::text,4,'0') END
FROM generate_series(1,500) i
CROSS JOIN LATERAL (SELECT 1+((i*37+1234)% 20000) AS g) measured;

\echo 기존 두 번 읽기
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS) WITH RECURSIVE keys AS MATERIALIZED (
                SELECT DISTINCT name_key, phone_digits
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                ORDER BY name_key, phone_digits
            ), hit AS MATERIALIZED (
                SELECT p.id FROM keys k JOIN customer p ON p.office_id = :scope
                 AND lower(regexp_replace(p.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(p.phone, ''), '\D', '', 'g') = k.phone_digits
                UNION
                SELECT s.id FROM keys k JOIN customer s ON s.office_id = :scope
                 AND lower(regexp_replace(s.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(s.secondary_phone, ''), '\D', '', 'g') = k.phone_digits
            ), matched AS MATERIALIZED (
                SELECT c.id, lower(regexp_replace(c.name, '\s+', '', 'g')) AS name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM hit JOIN customer c ON c.id = hit.id
                WHERE c.office_id = :scope
                  AND lower(regexp_replace(c.name, '\s+', '', 'g')) IN (SELECT name_key FROM contact_input)
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
\echo 이름별 한 번 읽기
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS) WITH RECURSIVE keys_by_name AS MATERIALIZED (
                SELECT name_key, array_agg(DISTINCT phone_digits) AS phones
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                WHERE name_key = ANY(CAST(ARRAY(SELECT name_key FROM contact_input) AS text[]))
                GROUP BY name_key
                ORDER BY name_key
            ), matched AS MATERIALIZED (
                SELECT c.id, k.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM keys_by_name k
                JOIN customer c ON c.office_id = :scope
                 AND lower(regexp_replace(c.name, '\s+', '', 'g')) = k.name_key
                 AND (regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') = ANY(k.phones)
                   OR regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') = ANY(k.phones))
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
CREATE TEMP TABLE old_contact(id,name_key,primary_digits,secondary_digits,archived) AS WITH RECURSIVE keys AS MATERIALIZED (
                SELECT DISTINCT name_key, phone_digits
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                ORDER BY name_key, phone_digits
            ), hit AS MATERIALIZED (
                SELECT p.id FROM keys k JOIN customer p ON p.office_id = :scope
                 AND lower(regexp_replace(p.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(p.phone, ''), '\D', '', 'g') = k.phone_digits
                UNION
                SELECT s.id FROM keys k JOIN customer s ON s.office_id = :scope
                 AND lower(regexp_replace(s.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(s.secondary_phone, ''), '\D', '', 'g') = k.phone_digits
            ), matched AS MATERIALIZED (
                SELECT c.id, lower(regexp_replace(c.name, '\s+', '', 'g')) AS name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM hit JOIN customer c ON c.id = hit.id
                WHERE c.office_id = :scope
                  AND lower(regexp_replace(c.name, '\s+', '', 'g')) IN (SELECT name_key FROM contact_input)
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
CREATE TEMP TABLE new_contact(id,name_key,primary_digits,secondary_digits,archived) AS WITH RECURSIVE keys_by_name AS MATERIALIZED (
                SELECT name_key, array_agg(DISTINCT phone_digits) AS phones
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                WHERE name_key = ANY(CAST(ARRAY(SELECT name_key FROM contact_input) AS text[]))
                GROUP BY name_key
                ORDER BY name_key
            ), matched AS MATERIALIZED (
                SELECT c.id, k.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM keys_by_name k
                JOIN customer c ON c.office_id = :scope
                 AND lower(regexp_replace(c.name, '\s+', '', 'g')) = k.name_key
                 AND (regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') = ANY(k.phones)
                   OR regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') = ANY(k.phones))
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;

SELECT count(*) AS actual,
 NOT EXISTS ((TABLE old_contact EXCEPT ALL TABLE new_contact)
 UNION ALL (TABLE new_contact EXCEPT ALL TABLE old_contact)) AS same
FROM old_contact \gset
\echo 전화 후보 수 :actual 값 동등 :same
\if :same
\else
SELECT 1/0;
\endif
DROP TABLE old_contact,new_contact;

\set scope 3


\echo 대상 사무소 3
TRUNCATE contact_input;
INSERT INTO contact_input
SELECT i, '가상고객'||g, CASE WHEN i%5=0 THEN '000'||lpad((g/10000)::text,4,'0')||
       lpad((g%10000)::text,4,'0') ELSE '0005000'||lpad((g%10000)::text,4,'0') END
FROM generate_series(1,500) i
CROSS JOIN LATERAL (SELECT 1+((i*37+1234)% 9800) AS g) measured;

\echo 기존 두 번 읽기
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS) WITH RECURSIVE keys AS MATERIALIZED (
                SELECT DISTINCT name_key, phone_digits
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                ORDER BY name_key, phone_digits
            ), hit AS MATERIALIZED (
                SELECT p.id FROM keys k JOIN customer p ON p.office_id = :scope
                 AND lower(regexp_replace(p.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(p.phone, ''), '\D', '', 'g') = k.phone_digits
                UNION
                SELECT s.id FROM keys k JOIN customer s ON s.office_id = :scope
                 AND lower(regexp_replace(s.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(s.secondary_phone, ''), '\D', '', 'g') = k.phone_digits
            ), matched AS MATERIALIZED (
                SELECT c.id, lower(regexp_replace(c.name, '\s+', '', 'g')) AS name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM hit JOIN customer c ON c.id = hit.id
                WHERE c.office_id = :scope
                  AND lower(regexp_replace(c.name, '\s+', '', 'g')) IN (SELECT name_key FROM contact_input)
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
\echo 이름별 한 번 읽기
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS) WITH RECURSIVE keys_by_name AS MATERIALIZED (
                SELECT name_key, array_agg(DISTINCT phone_digits) AS phones
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                WHERE name_key = ANY(CAST(ARRAY(SELECT name_key FROM contact_input) AS text[]))
                GROUP BY name_key
                ORDER BY name_key
            ), matched AS MATERIALIZED (
                SELECT c.id, k.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM keys_by_name k
                JOIN customer c ON c.office_id = :scope
                 AND lower(regexp_replace(c.name, '\s+', '', 'g')) = k.name_key
                 AND (regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') = ANY(k.phones)
                   OR regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') = ANY(k.phones))
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
CREATE TEMP TABLE old_contact(id,name_key,primary_digits,secondary_digits,archived) AS WITH RECURSIVE keys AS MATERIALIZED (
                SELECT DISTINCT name_key, phone_digits
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                ORDER BY name_key, phone_digits
            ), hit AS MATERIALIZED (
                SELECT p.id FROM keys k JOIN customer p ON p.office_id = :scope
                 AND lower(regexp_replace(p.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(p.phone, ''), '\D', '', 'g') = k.phone_digits
                UNION
                SELECT s.id FROM keys k JOIN customer s ON s.office_id = :scope
                 AND lower(regexp_replace(s.name, '\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(s.secondary_phone, ''), '\D', '', 'g') = k.phone_digits
            ), matched AS MATERIALIZED (
                SELECT c.id, lower(regexp_replace(c.name, '\s+', '', 'g')) AS name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM hit JOIN customer c ON c.id = hit.id
                WHERE c.office_id = :scope
                  AND lower(regexp_replace(c.name, '\s+', '', 'g')) IN (SELECT name_key FROM contact_input)
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;
CREATE TEMP TABLE new_contact(id,name_key,primary_digits,secondary_digits,archived) AS WITH RECURSIVE keys_by_name AS MATERIALIZED (
                SELECT name_key, array_agg(DISTINCT phone_digits) AS phones
                FROM unnest(CAST(ARRAY(SELECT name_key FROM contact_input ORDER BY ordinal) AS text[]), CAST(ARRAY(SELECT phone_digits FROM contact_input ORDER BY ordinal) AS text[]))
                     AS k(name_key, phone_digits)
                WHERE name_key = ANY(CAST(ARRAY(SELECT name_key FROM contact_input) AS text[]))
                GROUP BY name_key
                ORDER BY name_key
            ), matched AS MATERIALIZED (
                SELECT c.id, k.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM keys_by_name k
                JOIN customer c ON c.office_id = :scope
                 AND lower(regexp_replace(c.name, '\s+', '', 'g')) = k.name_key
                 AND (regexp_replace(coalesce(c.phone, ''), '\D', '', 'g') = ANY(k.phones)
                   OR regexp_replace(coalesce(c.secondary_phone, ''), '\D', '', 'g') = ANY(k.phones))
            ), up(start_id, current_id) AS (
                SELECT m.id, l.primary_customer_id
                FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                WHERE l.office_id = :scope
                UNION
                SELECT up.start_id, l.primary_customer_id
                FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                WHERE l.office_id = :scope
            ), roots AS (
                SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :scope
                WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
            )
            SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                   coalesce(r.archived, m.archived)
            FROM matched m LEFT JOIN roots r ON r.start_id = m.id
            ORDER BY m.id;

SELECT count(*) AS actual,
 NOT EXISTS ((TABLE old_contact EXCEPT ALL TABLE new_contact)
 UNION ALL (TABLE new_contact EXCEPT ALL TABLE old_contact)) AS same
FROM old_contact \gset
\echo 전화 후보 수 :actual 값 동등 :same
\if :same
\else
SELECT 1/0;
\endif
DROP TABLE old_contact,new_contact;


CREATE UNLOGGED TABLE proof_property_tail AS
SELECT g AS id, CASE WHEN g<=1000000 THEN 1 ELSE 2 END AS office_id,
       '가상매물 ' || CASE WHEN g<=1000000 THEN 1 ELSE 2 END || '-' ||
       CASE WHEN g<=1000000 THEN g ELSE g-1000000 END AS name_folded,
       '가상주소 ' || ((g+1)/2) AS address_folded
FROM generate_series(1,1100000) g WHERE g%33<>0 ORDER BY g;
CREATE INDEX proof_property_scope ON proof_property_tail(office_id,id);
CREATE INDEX proof_property_name ON proof_property_tail USING gin(name_folded gin_trgm_ops);
CREATE INDEX proof_property_address ON proof_property_tail USING gin(address_folded gin_trgm_ops);
VACUUM ANALYZE proof_property_tail;
WITH samples AS (
 (SELECT 0 AS side,name_folded,address_folded FROM proof_property_tail
  WHERE office_id BETWEEN 1 AND 1 ORDER BY office_id,id LIMIT 128)
 UNION ALL
 (SELECT 1 AS side,name_folded,address_folded FROM proof_property_tail
  WHERE office_id BETWEEN 1 AND 1 ORDER BY office_id DESC,id DESC LIMIT 128)
)
SELECT count(*) FILTER (WHERE side=0) AS head_hits,
       count(*) FILTER (WHERE side=1) AS tail_hits,
       count(*)>=64 AS old_scan_selected,
       count(*) FILTER (WHERE side=0)>=32 AND count(*) FILTER (WHERE side=1)>=32 AS new_scan_selected
FROM samples WHERE name_folded LIKE '%-9999%' OR address_folded LIKE '%-9999%';

\echo 희소 매물 순차 계획
SET enable_bitmapscan=off;
SET enable_indexscan=off;
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS)
SELECT count(*) FROM proof_property_tail WHERE office_id=1 AND
  (name_folded LIKE '%-9999%' OR address_folded LIKE '%-9999%');
RESET enable_indexscan;
RESET enable_bitmapscan;
\echo 희소 매물 기존 색인 계획
EXPLAIN (ANALYZE,BUFFERS,TIMING OFF,SETTINGS)
SELECT count(*) FROM proof_property_tail WHERE office_id=1 AND
  (name_folded LIKE '%-9999%' OR address_folded LIKE '%-9999%');
SELECT count(*) AS hits, count(*)=105 AS same FROM proof_property_tail WHERE office_id=1 AND
  (name_folded LIKE '%-9999%' OR address_folded LIKE '%-9999%') \gset
\echo 희소 매물 실제 일치 :hits
\if :same
\else
SELECT 1/0;
\endif
