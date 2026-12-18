-- 필터 없는 활성 매물 목록의 정확한 총건수. 수정·조회 요청을 막는 전체 색인 순회를 줄인다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE TABLE public.property_active_count (
    office_id bigint NOT NULL REFERENCES public.office(id) ON DELETE CASCADE,
    bucket smallint NOT NULL CHECK (bucket BETWEEN 0 AND 15),
    active_count bigint NOT NULL CHECK (active_count >= 0),
    PRIMARY KEY (office_id, bucket)
);

LOCK TABLE public.property_exact_search_row IN SHARE ROW EXCLUSIVE MODE;

INSERT INTO public.property_active_count(office_id, bucket, active_count)
SELECT office_id, (id & 15)::smallint, count(*)
FROM public.property_exact_search_row
GROUP BY 1, 2;

CREATE FUNCTION public.sairo_property_active_count_sync() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    old_office bigint;
    new_office bigint;
    old_bucket smallint;
    new_bucket smallint;
    change record;
    remaining bigint;
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        DELETE FROM public.property_active_count;
        RETURN NULL;
    END IF;
    IF TG_OP = 'UPDATE' AND (OLD.id, OLD.office_id) IS NOT DISTINCT FROM (NEW.id, NEW.office_id) THEN
        RETURN NULL;
    END IF;
    IF TG_OP <> 'INSERT' THEN
        old_office := OLD.office_id;
        old_bucket := (OLD.id & 15)::smallint;
    END IF;
    IF TG_OP <> 'DELETE' THEN
        new_office := NEW.office_id;
        new_bucket := (NEW.id & 15)::smallint;
    END IF;

    FOR change IN
        SELECT d.office_id, d.bucket, sum(d.delta) AS delta
        FROM (VALUES (old_office, old_bucket, -1), (new_office, new_bucket, 1)) d(office_id, bucket, delta)
        WHERE d.office_id IS NOT NULL
        GROUP BY d.office_id, d.bucket HAVING sum(d.delta) <> 0
        ORDER BY d.office_id, d.bucket
    LOOP
        IF change.delta > 0 THEN
            INSERT INTO public.property_active_count AS c(office_id, bucket, active_count)
            VALUES (change.office_id, change.bucket, change.delta)
            ON CONFLICT (office_id, bucket) DO UPDATE
                SET active_count = c.active_count + EXCLUDED.active_count;
        ELSE
            UPDATE public.property_active_count
            SET active_count = active_count + change.delta
            WHERE office_id = change.office_id AND bucket = change.bucket
            RETURNING active_count INTO remaining;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'property_active_count is missing for office %, bucket %',
                    change.office_id, change.bucket;
            ELSIF remaining = 0 THEN
                DELETE FROM public.property_active_count
                WHERE office_id = change.office_id AND bucket = change.bucket;
            END IF;
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_property_active_count_sync() FROM PUBLIC;

CREATE TRIGGER property_active_count_sync
    AFTER INSERT OR DELETE OR UPDATE OF id, office_id ON public.property_exact_search_row
    FOR EACH ROW EXECUTE FUNCTION public.sairo_property_active_count_sync();

CREATE TRIGGER property_active_count_clear
    AFTER TRUNCATE ON public.property_exact_search_row
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_property_active_count_sync();
