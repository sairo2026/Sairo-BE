-- 직접 일치 건수에는 사무소의 병합 원본만 제외하고, 대표로 올리는 행은 작은 색인에서 따로 읽는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

-- 병합 트랜잭션과 동일하게 고객 쓰기 뒤에 병합 이력 쓰기를 잠근다.
LOCK TABLE public.customer, public.customer_merge_log IN SHARE ROW EXCLUSIVE MODE;

ALTER TABLE public.customer_exact_search_row
    ADD COLUMN merged_member boolean NOT NULL DEFAULT false;

UPDATE public.customer_exact_search_row c
SET merged_member = true
FROM public.customer_merge_log l
WHERE l.merged_customer_id = c.id AND l.merged_office_id = c.office_id;

CREATE INDEX ix_customer_exact_merged_scope
    ON public.customer_exact_search_row (office_id, id)
    INCLUDE (phone_digit_bits, name_folded)
    WHERE merged_member;

CREATE FUNCTION public.sairo_customer_exact_merge_member_sync() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        UPDATE public.customer_exact_search_row SET merged_member = false WHERE merged_member;
        RETURN NULL;
    END IF;
    IF TG_OP = 'DELETE' OR (TG_OP = 'UPDATE' AND OLD.merged_customer_id <> NEW.merged_customer_id) THEN
        UPDATE public.customer_exact_search_row
        SET merged_member = false
        WHERE id = OLD.merged_customer_id AND merged_member
          AND NOT EXISTS (
              SELECT 1 FROM public.customer_merge_log WHERE merged_customer_id = OLD.merged_customer_id);
    END IF;
    IF TG_OP <> 'DELETE' THEN
        UPDATE public.customer_exact_search_row
        SET merged_member = true WHERE id = NEW.merged_customer_id AND NOT merged_member;
    END IF;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_exact_merge_member_sync() FROM PUBLIC;

CREATE TRIGGER customer_exact_merge_member_sync
    AFTER INSERT OR DELETE OR UPDATE OF merged_customer_id ON public.customer_merge_log
    FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_exact_merge_member_sync();

CREATE TRIGGER customer_exact_merge_member_clear
    AFTER TRUNCATE ON public.customer_merge_log
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_customer_exact_merge_member_sync();

ANALYZE public.customer_exact_search_row;
