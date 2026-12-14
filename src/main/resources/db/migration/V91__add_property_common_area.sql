SET LOCAL lock_timeout = '5s';

ALTER TABLE public.property
    ADD COLUMN common_area_sqm NUMERIC(12,2),
    ADD CONSTRAINT ck_property_common_area_sqm_nonnegative
        CHECK (common_area_sqm >= 0) NOT VALID;

COMMENT ON COLUMN public.property.common_area_sqm IS
    '직접 확인하여 입력한 공용면적(㎡). 면적 미확인 시 NULL을 유지한다.';
