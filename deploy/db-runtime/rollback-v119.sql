-- V119를 되돌린다. 색인 다섯 개를 지우고 V118의 합산·문장 뒤 함수를 되돌린다. V118 상태는 유지되며 V118까지만 아는 앱이 그대로 동작한다.
-- V118도 되돌리려면 이 파일을 먼저 실행한 뒤 rollback-v118.sql을 실행한다(역순). 순서가 바뀌면 안 된다.
-- 실행 뒤 Flyway 기록의 119 행은 별도 절차로 정리하며, 정리하지 않으면 이전 버전 앱의 Flyway 검증이 이력 불일치로 기동을 거부할 수 있다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP INDEX IF EXISTS public.ix_customer_office_created_active;
DROP INDEX IF EXISTS public.ix_customer_office_created_archived;
DROP INDEX IF EXISTS public.ix_property_office_created_active;
DROP INDEX IF EXISTS public.ix_property_office_created_archived;
DROP INDEX IF EXISTS public.ix_customer_office_updated_cover;

CREATE OR REPLACE FUNCTION public.sairo_customer_summary_compact(force boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NOT force AND (
        SELECT count(*) FROM (SELECT 1 FROM public.customer_summary_delta LIMIT 2000) pending
    ) < 2000 THEN
        RETURN;
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('sairo.customer_summary_compact', 0)) THEN
        RETURN;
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

CREATE OR REPLACE FUNCTION public.sairo_customer_summary_after_statement() RETURNS trigger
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

COMMIT;
