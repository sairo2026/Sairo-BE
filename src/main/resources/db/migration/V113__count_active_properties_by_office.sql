-- 필터 없는 활성 매물 목록의 정확한 총건수. 수정·조회 요청을 막는 전체 색인 순회를 줄인다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE TABLE public.property_active_count (
    office_id bigint PRIMARY KEY REFERENCES public.office(id) ON DELETE CASCADE,
    active_count bigint NOT NULL CHECK (active_count >= 0)
);

LOCK TABLE public.property_exact_search_row IN SHARE ROW EXCLUSIVE MODE;

INSERT INTO public.property_active_count(office_id, active_count)
SELECT office_id, count(*)
FROM public.property_exact_search_row
GROUP BY office_id;

CREATE FUNCTION public.sairo_property_active_count_sync() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    old_office bigint;
    new_office bigint;
    change record;
    remaining bigint;
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        DELETE FROM public.property_active_count;
        RETURN NULL;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.office_id = NEW.office_id THEN
        RETURN NULL;
    END IF;
    IF TG_OP <> 'INSERT' THEN
        old_office := OLD.office_id;
    END IF;
    IF TG_OP <> 'DELETE' THEN
        new_office := NEW.office_id;
    END IF;

    FOR change IN
        SELECT d.office_id, d.delta
        FROM (VALUES (old_office, -1), (new_office, 1)) d(office_id, delta)
        WHERE d.office_id IS NOT NULL ORDER BY d.office_id
    LOOP
        IF change.delta > 0 THEN
            INSERT INTO public.property_active_count AS c(office_id, active_count)
            VALUES (change.office_id, change.delta)
            ON CONFLICT (office_id) DO UPDATE
                SET active_count = c.active_count + EXCLUDED.active_count;
        ELSE
            UPDATE public.property_active_count
            SET active_count = active_count + change.delta
            WHERE office_id = change.office_id
            RETURNING active_count INTO remaining;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'property_active_count is missing for office %', change.office_id;
            ELSIF remaining = 0 THEN
                DELETE FROM public.property_active_count
                WHERE office_id = change.office_id;
            END IF;
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_property_active_count_sync() FROM PUBLIC;

CREATE TRIGGER property_active_count_sync
    AFTER INSERT OR DELETE OR UPDATE OF office_id ON public.property_exact_search_row
    FOR EACH ROW EXECUTE FUNCTION public.sairo_property_active_count_sync();

CREATE TRIGGER property_active_count_clear
    AFTER TRUNCATE ON public.property_exact_search_row
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_property_active_count_sync();
