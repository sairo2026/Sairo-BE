BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '30s';
WITH hits AS (
  SELECT c.id, c.office_id, c.deleted_at, v.field,
         length(regexp_replace(v.value, '\D', '', 'g')) AS digits
  FROM customer c
  CROSS JOIN LATERAL (VALUES ('phone', c.phone), ('secondary_phone', c.secondary_phone)) AS v(field, value)
  WHERE btrim(v.value) ~ '^\(?1[016789]\)?[- ]*[0-9]{3,4}[- ]*[0-9]{4}$'
), marked AS (
  SELECT h.*, EXISTS (
    SELECT 1 FROM customer_merge_log m
    WHERE m.office_id = h.office_id AND m.merged_customer_id = h.id) AS merged
  FROM hits h
)
SELECT coalesce(field, 'any') AS field,
       count(DISTINCT id) AS customers,
       count(DISTINCT id) FILTER (WHERE deleted_at IS NULL AND NOT merged) AS in_use,
       count(DISTINCT id) FILTER (WHERE deleted_at IS NOT NULL AND NOT merged) AS archived,
       count(DISTINCT id) FILTER (WHERE merged) AS merged,
       count(DISTINCT id) FILTER (WHERE digits = 10) AS ten_digits,
       count(DISTINCT id) FILTER (WHERE digits = 9) AS nine_digits,
       count(DISTINCT office_id) AS offices
FROM marked
GROUP BY GROUPING SETS ((field), ())
ORDER BY field;
COMMIT;
