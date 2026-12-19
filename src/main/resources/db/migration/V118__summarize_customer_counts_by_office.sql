-- 사무소별 활성 고객 수와 관계 없는 활성 고객 수를 요약으로 유지한다.
-- OTHER 검색과 작은 사무소 판별이 20,001항목 탐침 대신 요약 몇 행을 읽는다.
-- 변동분은 추가 전용 행으로 쌓아 같은 사무소 쓰기끼리 행 잠금으로 기다리지 않게 하고,
-- 쓰기 문장 끝에서만 요약으로 합친다. 읽기 경로는 아무것도 바꾸지 않는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE TABLE public.customer_summary_count (
    office_id bigint PRIMARY KEY,
    active_count bigint NOT NULL,
    no_relation_count bigint NOT NULL
);

CREATE TABLE public.customer_summary_delta (
    office_id bigint NOT NULL,
    active_delta smallint NOT NULL CHECK (active_delta BETWEEN -1 AND 1),
    no_relation_delta smallint NOT NULL CHECK (no_relation_delta BETWEEN -1 AND 1)
) WITH (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 500,
        autovacuum_vacuum_insert_threshold = 500, autovacuum_vacuum_cost_delay = 0,
        autovacuum_analyze_threshold = 1000000);

CREATE TABLE public.customer_summary_state (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    valid boolean NOT NULL
);

LOCK TABLE public.customer IN SHARE ROW EXCLUSIVE MODE;

INSERT INTO public.customer_summary_count (office_id, active_count, no_relation_count)
SELECT office_id,
       count(*) FILTER (WHERE deleted_at IS NULL),
       count(*) FILTER (WHERE deleted_at IS NULL AND NOT has_role_relation)
FROM public.customer
GROUP BY office_id;

INSERT INTO public.customer_summary_state (valid) VALUES (true);

CREATE FUNCTION public.sairo_customer_summary_sync() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    old_active smallint := 0;
    old_none smallint := 0;
    new_active smallint := 0;
    new_none smallint := 0;
BEGIN
    IF TG_OP <> 'INSERT' AND OLD.deleted_at IS NULL THEN
        old_active := 1;
        old_none := (NOT OLD.has_role_relation)::int;
    END IF;
    IF TG_OP <> 'DELETE' AND NEW.deleted_at IS NULL THEN
        new_active := 1;
        new_none := (NOT NEW.has_role_relation)::int;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.office_id = NEW.office_id THEN
        IF old_active = new_active AND old_none = new_none THEN
            RETURN NULL;
        END IF;
        INSERT INTO public.customer_summary_delta (office_id, active_delta, no_relation_delta)
        VALUES (NEW.office_id, new_active - old_active, new_none - old_none);
        RETURN NULL;
    END IF;
    IF old_active = 1 THEN
        INSERT INTO public.customer_summary_delta (office_id, active_delta, no_relation_delta)
        VALUES (OLD.office_id, -old_active, -old_none);
    END IF;
    IF new_active = 1 THEN
        INSERT INTO public.customer_summary_delta (office_id, active_delta, no_relation_delta)
        VALUES (NEW.office_id, new_active, new_none);
    END IF;
    RETURN NULL;
END;
$$;

CREATE FUNCTION public.sairo_customer_summary_compact(force boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    bulk boolean;
BEGIN
    IF NOT force AND (
        SELECT count(*) FROM (SELECT 1 FROM public.customer_summary_delta LIMIT 2000) pending
    ) < 2000 THEN
        RETURN;
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('sairo.customer_summary_compact', 0)) THEN
        RETURN;
    END IF;
    bulk := (
        SELECT count(*) FROM (SELECT 1 FROM public.customer_summary_delta LIMIT 20000) pending
    ) >= 20000;
    IF bulk THEN
        -- 대량 반입은 죽은 행을 남기지 않도록 다른 세션이 표를 쓰지 않을 때만 비운다.
        BEGIN
            LOCK TABLE public.customer_summary_delta IN ACCESS EXCLUSIVE MODE NOWAIT;
            INSERT INTO public.customer_summary_count AS c
                (office_id, active_count, no_relation_count)
            SELECT office_id, sum(active_delta)::bigint, sum(no_relation_delta)::bigint
            FROM public.customer_summary_delta
            GROUP BY office_id
            ON CONFLICT (office_id) DO UPDATE
                SET active_count = c.active_count + EXCLUDED.active_count,
                    no_relation_count = c.no_relation_count + EXCLUDED.no_relation_count;
            TRUNCATE public.customer_summary_delta;
            RETURN;
        EXCEPTION WHEN lock_not_available THEN
            NULL;
        END;
    END IF;
    WITH consumed AS (
        DELETE FROM public.customer_summary_delta
        RETURNING office_id, active_delta, no_relation_delta
    ), merged AS (
        SELECT office_id, sum(active_delta)::bigint AS active_delta,
               sum(no_relation_delta)::bigint AS no_relation_delta
        FROM consumed
        GROUP BY office_id
    )
    INSERT INTO public.customer_summary_count AS c (office_id, active_count, no_relation_count)
    SELECT office_id, active_delta, no_relation_delta FROM merged
    ON CONFLICT (office_id) DO UPDATE
        SET active_count = c.active_count + EXCLUDED.active_count,
            no_relation_count = c.no_relation_count + EXCLUDED.no_relation_count;
END;
$$;

CREATE FUNCTION public.sairo_customer_summary_after_statement() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        DELETE FROM public.customer_summary_delta;
        DELETE FROM public.customer_summary_count;
        RETURN NULL;
    END IF;
    PERFORM public.sairo_customer_summary_compact(false);
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_summary_sync() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_customer_summary_compact(boolean) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_customer_summary_after_statement() FROM PUBLIC;

CREATE TRIGGER customer_summary_sync
    AFTER INSERT OR DELETE OR UPDATE OF office_id, deleted_at, has_role_relation ON public.customer
    FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_summary_sync();

CREATE TRIGGER customer_summary_compact
    AFTER INSERT OR DELETE OR UPDATE OF office_id, deleted_at, has_role_relation ON public.customer
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_customer_summary_after_statement();

CREATE TRIGGER customer_summary_clear
    AFTER TRUNCATE ON public.customer
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_customer_summary_after_statement();
