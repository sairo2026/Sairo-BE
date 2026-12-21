-- V119를 되돌린다. 색인 다섯 개를 지우고 V118의 합산·문장 뒤 함수를 되돌린다. V118 상태는 유지되며 V118까지만 아는 앱이 그대로 동작한다.
-- V118도 되돌리려면 이 파일을 먼저 실행한 뒤 rollback-v118.sql을 실행한다(역순). 순서가 바뀌면 안 된다.
-- 실행 뒤 flyway_schema_history의 119 행을 별도 절차로 지운다. 지우지 않으면 deploy.sh가 V118 이미지를 'exceeds the target runtime coverage'로 거부하고,
-- 새 이미지를 다시 배포해도 V119가 이미 적용된 것으로 보여 다시 적용되지 않은 채 색인이 없는 상태로 남는다.
-- 순서: 하한 파일(minimum-runtime-schema)이 이미지의 적용 범위보다 높으면 deploy.sh가 이력 검사보다 먼저 'cannot serve the database runtime schema required by this deployment'로 V118 이미지를 거부한다.
-- 이 SQL은 minimum-runtime-schema 하한 파일과 sairo-split-grants-through 표지를 바꾸지 않는다. 이전 이미지를 배포하려면 하한 파일을 사람이 낮추고,
-- 이력을 지운 뒤 split-apply.sh apply로 표지를 다시 맞춰야 한다(deploy.sh 코드 대조, 운영에서 시험된 적 없음).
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
