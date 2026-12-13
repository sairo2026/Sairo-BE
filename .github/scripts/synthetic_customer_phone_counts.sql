DO $$
BEGIN
  IF current_database() !~ '^sairo_trial_[0-9]+$' THEN
    RAISE EXCEPTION 'The phone count experiment requires an isolated trial database';
  END IF;
END;
$$;

CREATE TABLE perf_customer_phone_digit_count (
  office_id bigint NOT NULL,
  archived boolean NOT NULL,
  bucket smallint NOT NULL,
  digit smallint NOT NULL,
  total bigint NOT NULL,
  PRIMARY KEY (office_id, archived, bucket, digit)
);

INSERT INTO perf_customer_phone_digit_count
SELECT c.office_id, c.deleted_at IS NOT NULL, (c.id % 32)::smallint, d.digit, count(*)
FROM customer c
CROSS JOIN generate_series(0, 9) AS d(digit)
WHERE strpos(concat(c.name, c.phone, c.secondary_phone), d.digit::text) > 0
GROUP BY c.office_id, c.deleted_at IS NOT NULL, (c.id % 32)::smallint, d.digit;

CREATE FUNCTION perf_refresh_customer_phone_digit_count() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    INSERT INTO perf_customer_phone_digit_count AS histogram
    SELECT c.office_id, c.deleted_at IS NOT NULL, (c.id % 32)::smallint, d.digit, count(*)
    FROM next_customers c
    CROSS JOIN generate_series(0, 9) AS d(digit)
    WHERE strpos(concat(c.name, c.phone, c.secondary_phone), d.digit::text) > 0
    GROUP BY c.office_id, c.deleted_at IS NOT NULL, (c.id % 32)::smallint, d.digit
    ORDER BY 1, 2, 3, 4
    ON CONFLICT (office_id, archived, bucket, digit) DO UPDATE
      SET total = histogram.total + excluded.total;

  ELSIF TG_OP = 'DELETE' THEN
    INSERT INTO perf_customer_phone_digit_count AS histogram
    SELECT c.office_id, c.deleted_at IS NOT NULL, (c.id % 32)::smallint, d.digit, -count(*)
    FROM previous_customers c
    CROSS JOIN generate_series(0, 9) AS d(digit)
    WHERE strpos(concat(c.name, c.phone, c.secondary_phone), d.digit::text) > 0
    GROUP BY c.office_id, c.deleted_at IS NOT NULL, (c.id % 32)::smallint, d.digit
    ORDER BY 1, 2, 3, 4
    ON CONFLICT (office_id, archived, bucket, digit) DO UPDATE
      SET total = histogram.total + excluded.total;

  ELSE
    -- Transition tables require an unqualified UPDATE trigger. Skip rows that cannot change a count.
    WITH changed AS (
      SELECT old_row.office_id AS previous_office, old_row.deleted_at IS NOT NULL AS previous_archived,
             (old_row.id % 32)::smallint AS previous_bucket,
             concat(old_row.name, old_row.phone, old_row.secondary_phone) AS previous_values,
             new_row.office_id AS next_office, new_row.deleted_at IS NOT NULL AS next_archived,
             (new_row.id % 32)::smallint AS next_bucket,
             concat(new_row.name, new_row.phone, new_row.secondary_phone) AS next_values
      FROM previous_customers old_row
      FULL JOIN next_customers new_row USING (id)
      WHERE (old_row.office_id, old_row.deleted_at IS NOT NULL, old_row.name,
             old_row.phone, old_row.secondary_phone)
        IS DISTINCT FROM
            (new_row.office_id, new_row.deleted_at IS NOT NULL, new_row.name,
             new_row.phone, new_row.secondary_phone)
    ), changes(office_id, archived, bucket, searchable_values, delta) AS (
      SELECT previous_office, previous_archived, previous_bucket, previous_values, -1 FROM changed
      WHERE previous_office IS NOT NULL
      UNION ALL
      SELECT next_office, next_archived, next_bucket, next_values, 1 FROM changed
      WHERE next_office IS NOT NULL
    )
    INSERT INTO perf_customer_phone_digit_count AS histogram
    SELECT c.office_id, c.archived, c.bucket, d.digit, sum(c.delta)
    FROM changes c
    CROSS JOIN generate_series(0, 9) AS d(digit)
    WHERE strpos(c.searchable_values, d.digit::text) > 0
    GROUP BY c.office_id, c.archived, c.bucket, d.digit
    HAVING sum(c.delta) <> 0
    ORDER BY 1, 2, 3, 4
    ON CONFLICT (office_id, archived, bucket, digit) DO UPDATE
      SET total = histogram.total + excluded.total;
  END IF;
  RETURN NULL;
END;
$$;

CREATE TRIGGER perf_customer_phone_digit_count_insert
AFTER INSERT ON customer
REFERENCING NEW TABLE AS next_customers
FOR EACH STATEMENT
EXECUTE FUNCTION perf_refresh_customer_phone_digit_count();

CREATE TRIGGER perf_customer_phone_digit_count_delete
AFTER DELETE ON customer
REFERENCING OLD TABLE AS previous_customers
FOR EACH STATEMENT
EXECUTE FUNCTION perf_refresh_customer_phone_digit_count();

CREATE TRIGGER perf_customer_phone_digit_count_update
AFTER UPDATE ON customer
REFERENCING OLD TABLE AS previous_customers NEW TABLE AS next_customers
FOR EACH STATEMENT
EXECUTE FUNCTION perf_refresh_customer_phone_digit_count();

ANALYZE perf_customer_phone_digit_count;
