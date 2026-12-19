-- CSV 미리보기에서 이름이 같은 고객을 읽기 전에 보조 연락처까지 정확히 좁힌다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_office_name_secondary_contact_key
            ON public.customer (
                office_id,
                (lower(regexp_replace(name, '\s+', '', 'g'))),
                (regexp_replace(coalesce(secondary_phone, ''), '\D', '', 'g')));
    END IF;
END;
$$;
