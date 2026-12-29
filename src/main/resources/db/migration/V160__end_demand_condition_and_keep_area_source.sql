SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';

ALTER TABLE public.customer_demand_condition
    ADD COLUMN ended_at timestamp with time zone,
    ADD COLUMN end_reason character varying(20),
    ADD COLUMN ended_by_membership_id bigint,
    ADD COLUMN deleted_at timestamp with time zone,
    ADD COLUMN deleted_by_membership_id bigint,
    ADD CONSTRAINT ck_customer_demand_condition_end CHECK (
        (ended_at IS NULL) = (end_reason IS NULL)
        AND (end_reason IS NULL OR end_reason IN ('CONTRACTED', 'FAILED', 'OTHER')));

COMMENT ON COLUMN public.customer_demand_condition.ended_at IS '희망 조건을 끝낸 시각. 진행 중이면 NULL이다.';
COMMENT ON COLUMN public.customer_demand_condition.end_reason IS '끝낸 이유: CONTRACTED 계약 완료, FAILED 성사 안 됨, OTHER 그 밖';
COMMENT ON COLUMN public.customer_demand_condition.ended_by_membership_id IS '끝낸 구성원 번호';
COMMENT ON COLUMN public.customer_demand_condition.deleted_at IS '삭제한 시각. 이력과 추천 제외 기록을 지키려고 행은 남긴다.';
COMMENT ON COLUMN public.customer_demand_condition.deleted_by_membership_id IS '삭제한 구성원 번호';

CREATE OR REPLACE FUNCTION public.sairo_sync_customer_role_relation(p_customer bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    PERFORM 1 FROM public.customer WHERE id = p_customer FOR NO KEY UPDATE;
    UPDATE public.customer c
    SET has_role_relation = r.related
    FROM (
        SELECT EXISTS (
                   SELECT FROM public.customer_demand_condition d
                   WHERE d.customer_id = p_customer AND d.deleted_at IS NULL)
               OR EXISTS (
                   SELECT FROM public.property_owner_occupant o WHERE o.customer_id = p_customer)
               AS related
    ) r
    WHERE c.id = p_customer AND c.has_role_relation IS DISTINCT FROM r.related;
END;
$$;

CREATE FUNCTION public.sairo_demand_condition_deleted_changed() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    PERFORM public.sairo_sync_customer_role_relation(NEW.customer_id);
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_demand_condition_deleted_changed() FROM PUBLIC;

CREATE TRIGGER customer_demand_condition_deleted_role_relation
AFTER UPDATE OF deleted_at ON public.customer_demand_condition
FOR EACH ROW WHEN (OLD.deleted_at IS DISTINCT FROM NEW.deleted_at)
EXECUTE FUNCTION public.sairo_demand_condition_deleted_changed();

ALTER TABLE public.property
    ADD COLUMN area_source character varying(20),
    ADD COLUMN area_source_date date,
    ADD CONSTRAINT ck_property_area_source CHECK (
        (area_source IS NULL OR area_source IN ('OFFICIAL', 'MANUAL'))
        AND (area_source_date IS NULL OR area_source IS NOT DISTINCT FROM 'OFFICIAL'));

COMMENT ON COLUMN public.property.area_source IS '면적 출처: OFFICIAL 건축물대장, MANUAL 직접 입력. 모르면 NULL이다.';
COMMENT ON COLUMN public.property.area_source_date IS '건축물대장 자료의 기준일. 출처가 OFFICIAL일 때만 있다.';

DO $$
DECLARE
    existing oid;
    expected text := 'CREATE INDEX ix_property_offer_property_status'
        || ' ON public.property_offer USING btree (property_id, status)';
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        existing := to_regclass('public.ix_property_offer_property_status');
        IF existing IS NULL THEN
            EXECUTE expected;
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index i
            WHERE i.indexrelid = existing
              AND i.indrelid = 'public.property_offer'::regclass
              AND i.indisvalid AND i.indisready
              AND pg_get_indexdef(i.indexrelid) = expected
        ) THEN
            RAISE EXCEPTION 'ix_property_offer_property_status is invalid or unexpected';
        END IF;
    END IF;
END;
$$;
