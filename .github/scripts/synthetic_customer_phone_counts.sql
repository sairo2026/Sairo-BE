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
DECLARE
  old_customer customer;
  new_customer customer;
BEGIN
  IF TG_OP <> 'INSERT' THEN
    old_customer := OLD;
  END IF;
  IF TG_OP <> 'DELETE' THEN
    new_customer := NEW;
  END IF;

  INSERT INTO perf_customer_phone_digit_count
  SELECT before_after.office_id, before_after.archived, before_after.bucket,
         d.digit, sum(before_after.delta)
  FROM (VALUES
    (old_customer.office_id, old_customer.deleted_at IS NOT NULL, (old_customer.id % 32)::smallint,
     concat(old_customer.name, old_customer.phone, old_customer.secondary_phone), -1),
    (new_customer.office_id, new_customer.deleted_at IS NOT NULL, (new_customer.id % 32)::smallint,
     concat(new_customer.name, new_customer.phone, new_customer.secondary_phone), 1)
  ) AS before_after(office_id, archived, bucket, searchable_values, delta)
  CROSS JOIN generate_series(0, 9) AS d(digit)
  WHERE before_after.office_id IS NOT NULL
    AND strpos(before_after.searchable_values, d.digit::text) > 0
  GROUP BY before_after.office_id, before_after.archived, before_after.bucket, d.digit
  HAVING sum(before_after.delta) <> 0
  ORDER BY before_after.office_id, before_after.archived, before_after.bucket, d.digit
  ON CONFLICT (office_id, archived, bucket, digit) DO UPDATE
    SET total = perf_customer_phone_digit_count.total + excluded.total;
  RETURN NULL;
END;
$$;

CREATE TRIGGER perf_customer_phone_digit_count_change
AFTER INSERT OR DELETE OR UPDATE OF name, phone, secondary_phone, deleted_at, office_id
ON customer FOR EACH ROW
EXECUTE FUNCTION perf_refresh_customer_phone_digit_count();

ANALYZE perf_customer_phone_digit_count;
