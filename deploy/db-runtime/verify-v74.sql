-- V74는 terms_catalog에 행만 더하므로 런타임에 새 권한을 부여하지 않고 기존 표 권한으로 읽히는지만 확인한다.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '74'
    ) OR NOT EXISTS (
        SELECT FROM public.terms_catalog
        WHERE terms_code = 'PRIVACY' AND terms_version = '1.1.1'
          AND content_hash = '3422afb570e7775a61ef15977d444163e5c8ced1da773519f5e292dc4063c162'
    ) THEN
        RAISE EXCEPTION 'V74 privacy 1.1.1 terms catalog row is missing or has an unexpected hash';
    END IF;
    IF NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
       OR NOT has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
       OR has_any_column_privilege('sairo_member_runtime', 'public.terms_catalog', 'INSERT,UPDATE') THEN
        RAISE EXCEPTION 'V74 terms catalog has unexpected runtime privileges';
    END IF;
END;
$$;
