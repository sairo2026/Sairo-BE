-- 고객에게 희망조건이나 소유·점유 관계가 하나라도 있는지를 고객 행에 둔다. 역할 OTHER 조회가
-- 관계 표 전체와 반조인하지 않고 부분 색인으로 대상 고객만 읽는다. 관계 행이 바뀌면 트리거가
-- 같은 트랜잭션에서 해당 고객의 값을 다시 계산한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

-- 관계가 있는 고객이 대부분이라 기존 행은 열 추가 기본값 true로 두고(행을 다시 쓰지 않음), 관계가 없는
-- 고객만 false로 고친 뒤 새 행의 기본값을 false로 바꾼다. 표 전체를 다시 쓰면 죽은 행과 가시성 지도
-- 초기화로 배포 직후 모든 고객 조회가 느려진다.
ALTER TABLE public.customer
    ADD COLUMN has_role_relation boolean NOT NULL DEFAULT true;

COMMENT ON COLUMN public.customer.has_role_relation IS
    '희망조건 또는 소유·점유 관계 존재 여부. 관계 표 트리거가 유지한다';

UPDATE public.customer c
SET has_role_relation = false
WHERE NOT EXISTS (SELECT FROM public.customer_demand_condition d WHERE d.customer_id = c.id)
  AND NOT EXISTS (SELECT FROM public.property_owner_occupant o WHERE o.customer_id = c.id);

ALTER TABLE public.customer ALTER COLUMN has_role_relation SET DEFAULT false;

-- 같은 고객의 관계를 두 트랜잭션이 동시에 바꿔도 값이 어긋나지 않도록 고객 행을 먼저 잠그고,
-- 잠금을 얻은 뒤의 다음 문장에서 관계를 다시 센다.
CREATE FUNCTION public.sairo_sync_customer_role_relation(p_customer bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    PERFORM 1 FROM public.customer WHERE id = p_customer FOR NO KEY UPDATE;
    UPDATE public.customer c
    SET has_role_relation = r.related
    FROM (
        SELECT EXISTS (
                   SELECT FROM public.customer_demand_condition d WHERE d.customer_id = p_customer)
               OR EXISTS (
                   SELECT FROM public.property_owner_occupant o WHERE o.customer_id = p_customer)
               AS related
    ) r
    WHERE c.id = p_customer AND c.has_role_relation IS DISTINCT FROM r.related;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_sync_customer_role_relation(bigint) FROM PUBLIC;

CREATE FUNCTION public.sairo_customer_role_relation_changed() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        PERFORM public.sairo_sync_customer_role_relation(OLD.customer_id);
    END IF;
    IF TG_OP = 'INSERT' OR (TG_OP = 'UPDATE' AND NEW.customer_id IS DISTINCT FROM OLD.customer_id) THEN
        PERFORM public.sairo_sync_customer_role_relation(NEW.customer_id);
    END IF;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_role_relation_changed() FROM PUBLIC;

CREATE TRIGGER customer_demand_condition_role_relation
AFTER INSERT OR DELETE OR UPDATE OF customer_id ON public.customer_demand_condition
FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_role_relation_changed();

CREATE TRIGGER property_owner_occupant_role_relation
AFTER INSERT OR DELETE OR UPDATE OF customer_id ON public.property_owner_occupant
FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_role_relation_changed();

CREATE INDEX ix_customer_without_role_relation
    ON public.customer (office_id, updated_at DESC, id DESC)
    WHERE NOT has_role_relation AND deleted_at IS NULL;

ANALYZE public.customer;
