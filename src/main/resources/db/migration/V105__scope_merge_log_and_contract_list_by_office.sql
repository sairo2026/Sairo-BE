-- 고객 키워드 조회가 병합 묶음을 찾을 때 모든 사무소의 병합 이력을 읽고 고객 색인을 한 건씩 확인하지 않도록
-- 병합 이력에 대표 고객의 사무소를 두고 (대표 고객, 사무소) 외래키로 그 값을 지킨다. 병합된 고객의 사무소는
-- 제약하지 않는다. 이력이 어긋나도 조회가 사무소를 넘지 않는지 확인하는 기존 방어 경로를 그대로 둔다.
-- 사무소 값은 트리거가 대표 고객에서 채우므로 사무소를 모르는 이전 이미지의 기록도 그대로 들어간다.
-- 계약 목록과 총건수가 대형 사무소의 계약 전체를 읽고 정렬하지 않도록 사무소 최신순 색인을 둔다.
-- 외래키 추가는 커밋까지 고객 쓰기를 막으므로 가장 오래 걸리는 계약 색인을 먼저 만들고 외래키를 마지막에 둔다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE INDEX ix_contract_office_created_active
    ON public.contract (office_id, created_at DESC, id DESC)
    WHERE duplicate_excluded_at IS NULL;

ALTER TABLE public.customer_merge_log ADD COLUMN office_id bigint;

COMMENT ON COLUMN public.customer_merge_log.office_id IS
    '병합이 일어난 사무소. 대표 고객의 사무소이며 트리거가 채운다';

UPDATE public.customer_merge_log l
SET office_id = c.office_id
FROM public.customer c
WHERE c.id = l.primary_customer_id;

ALTER TABLE public.customer_merge_log ALTER COLUMN office_id SET NOT NULL;

CREATE FUNCTION public.sairo_customer_merge_log_office() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    SELECT c.office_id INTO NEW.office_id FROM public.customer c WHERE c.id = NEW.primary_customer_id;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_merge_log_office() FROM PUBLIC;

CREATE TRIGGER customer_merge_log_office
    BEFORE INSERT OR UPDATE OF primary_customer_id, office_id ON public.customer_merge_log
    FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_merge_log_office();

CREATE INDEX ix_customer_merge_log_office_primary
    ON public.customer_merge_log (office_id, primary_customer_id);

ALTER TABLE public.customer_merge_log
    ADD CONSTRAINT fk_customer_merge_log_primary_office
    FOREIGN KEY (primary_customer_id, office_id) REFERENCES public.customer (id, office_id)
    NOT VALID;
ALTER TABLE public.customer_merge_log VALIDATE CONSTRAINT fk_customer_merge_log_primary_office;
