-- 역할이 없는 활성 고객만 색인에 넣어 넓은 검색어와 전화 검색의 원본 행 읽기를 줄인다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE INDEX ix_customer_active_without_role_search ON public.customer USING gin (
    (lower(name)) public.gin_trgm_ops,
    (lower(coalesce(phone, ''))) public.gin_trgm_ops,
    (public.customer_phone_digit_pairs(phone)),
    (public.customer_phone_digit_pairs(secondary_phone))
) WHERE NOT has_role_relation AND deleted_at IS NULL;
