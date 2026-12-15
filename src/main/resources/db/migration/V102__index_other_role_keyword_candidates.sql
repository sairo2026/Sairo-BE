-- 역할 OTHER 키워드 조회가 키워드 후보 전체를 읽은 뒤 관계 여부로 버리지 않도록, 관계 없는
-- 미삭제 고객만 담은 키워드 색인을 둔다. 조회 조건(has_role_relation IS NOT TRUE, deleted_at IS NULL)이
-- 색인 조건과 같아 계획기가 이 색인들의 BitmapOr를 쓸 수 있다. 관계가 있는 고객이 대부분이라 색인 크기와
-- 쓰기 비용은 관계 없는 고객 수에 비례한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE INDEX ix_customer_other_name_trgm
    ON public.customer USING gin ((lower(name)) gin_trgm_ops)
    WHERE has_role_relation IS NOT TRUE AND deleted_at IS NULL;

CREATE INDEX ix_customer_other_phone_trgm
    ON public.customer USING gin ((lower(coalesce(phone, ''))) gin_trgm_ops)
    WHERE has_role_relation IS NOT TRUE AND deleted_at IS NULL;

CREATE INDEX ix_customer_other_phone_digit_pairs
    ON public.customer USING gin (public.customer_phone_digit_pairs(phone))
    WHERE has_role_relation IS NOT TRUE AND deleted_at IS NULL;

CREATE INDEX ix_customer_other_secondary_phone_digit_pairs
    ON public.customer USING gin (public.customer_phone_digit_pairs(secondary_phone))
    WHERE has_role_relation IS NOT TRUE AND deleted_at IS NULL;

COMMENT ON INDEX public.ix_customer_other_name_trgm IS '역할 OTHER 키워드 조회의 이름 부분 일치 후보를 관계 없는 미삭제 고객으로 좁힌다';
COMMENT ON INDEX public.ix_customer_other_phone_trgm IS '역할 OTHER 키워드 조회의 연락처 문자 부분 일치 후보를 관계 없는 미삭제 고객으로 좁힌다';
COMMENT ON INDEX public.ix_customer_other_phone_digit_pairs IS '역할 OTHER 키워드 조회의 연락처 두 자리 숫자 후보를 관계 없는 미삭제 고객으로 좁힌다';
COMMENT ON INDEX public.ix_customer_other_secondary_phone_digit_pairs IS '역할 OTHER 키워드 조회의 보조 연락처 두 자리 숫자 후보를 관계 없는 미삭제 고객으로 좁힌다';
