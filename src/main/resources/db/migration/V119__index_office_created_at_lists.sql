-- 고객·매물 목록의 등록일 정렬은 사무소 단위로 정렬 색인을 따라 첫 쪽과 깊은 쪽을 짧게 읽는다.
-- 활성 행과 보관 행을 각각 부분 색인으로 두고, 오름차순은 같은 색인을 거꾸로 읽으며 증분 정렬로 처리한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_office_created_active
            ON public.customer (office_id, created_at DESC, id DESC)
            WHERE deleted_at IS NULL;
        CREATE INDEX ix_customer_office_created_archived
            ON public.customer (office_id, created_at DESC, id DESC)
            WHERE deleted_at IS NOT NULL;
        CREATE INDEX ix_property_office_created_active
            ON public.property (office_id, created_at DESC, id DESC)
            WHERE deleted_at IS NULL;
        CREATE INDEX ix_property_office_created_archived
            ON public.property (office_id, created_at DESC, id DESC)
            WHERE deleted_at IS NOT NULL;
    END IF;
END;
$$;

-- 고객 키워드 목록의 정렬 앞부분 예산 걷기는 활성 고객을 수정 시각 순으로 읽는다.
-- 이름·전화를 색인에 함께 담아 걷는 동안 표를 읽지 않게 한다. 아래 블록만 다른 번호로 옮겨도 된다.
-- [색인 블록 시작]
DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_office_updated_cover
            ON public.customer (office_id, updated_at DESC, id DESC)
            INCLUDE (name, phone, secondary_phone)
            WHERE deleted_at IS NULL;
    END IF;
END;
$$;
-- [색인 블록 끝]

-- 고객 요약 합산은 다른 표의 행 트리거가 일으킨 내부 고객 갱신에서는 건너뛰고 최상위 고객 문장에서만 한다.
-- 한 트랜잭션에서 관계 행을 대량으로 쌓을 때 내부 갱신마다 쌓인 변동분을 세어 도는 이차 비용을 없앤다.
-- 합산은 최적화일 뿐이고 읽기는 요약과 변동분을 함께 더하므로 합산이 미뤄져도 값은 같다.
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
    IF pg_trigger_depth() > 1 THEN
        RETURN NULL;
    END IF;
    PERFORM public.sairo_customer_summary_compact(false);
    RETURN NULL;
END;
$$;

-- 평상시 합산은 한 번에 최대 10,000행만 소비해 미뤄진 변동분이 쌓여 있어도 한 요청이 오래 붙들리지 않게 한다.
-- 강제 합산(force)은 전부 소비한다.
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
        WHERE ctid = ANY (ARRAY(
            SELECT d.ctid FROM public.customer_summary_delta d
            LIMIT (CASE WHEN force THEN NULL ELSE 10000 END)))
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
