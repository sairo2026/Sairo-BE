-- V66·V67에는 신규 런타임 테이블 권한이 없다. 색인과 검색 함수 접근을 확인한다.
DO $$
BEGIN
    IF NOT EXISTS (
           SELECT FROM public.flyway_schema_history WHERE success AND version = '66')
       OR (
           SELECT count(*) FROM pg_catalog.pg_index
           WHERE indisvalid AND indexrelid IN (
               to_regclass('public.uq_property_custom_field_system_name'),
               to_regclass('public.uq_property_custom_field_office_name')
           )) <> 2 THEN
        RAISE EXCEPTION 'V66 field uniqueness indexes are missing or invalid';
    END IF;

    IF EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '67') THEN
        IF (
           SELECT count(*) FROM pg_catalog.pg_index
           WHERE indisvalid AND indexrelid IN (
               to_regclass('public.ix_customer_phone_digit_pairs'),
               to_regclass('public.ix_customer_secondary_phone_digit_pairs')
           )) <> 2
           OR NOT COALESCE(has_function_privilege(
               'sairo_member_runtime',
               to_regprocedure('public.customer_phone_digit_pairs(text)'), 'EXECUTE'), false)
        THEN
            RAISE EXCEPTION 'V67 search indexes or member execution grant are missing';
        END IF;
    END IF;
END;
$$;
