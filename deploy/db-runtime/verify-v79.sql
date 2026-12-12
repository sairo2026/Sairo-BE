-- V79는 terms_catalog에 행만 더하므로 런타임에 새 권한을 부여하지 않고 기존 표 권한으로 읽히는지만 확인한다.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '79'
    ) OR NOT EXISTS (
        SELECT FROM public.terms_catalog
        WHERE terms_code = 'PRIVACY' AND terms_version = '1.1.2'
          AND content_hash = 'd487034ab5325a256672c7f1f54c47eae20c3b59f47f904e25d1940bc283535b'
          AND effective_at = TIMESTAMPTZ '2026-12-12 07:28:20.479+00'
    ) THEN
        RAISE EXCEPTION 'V79 privacy 1.1.2 hash or publication time does not match';
    END IF;
    IF NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
       OR NOT has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
       OR has_any_column_privilege('sairo_member_runtime', 'public.terms_catalog', 'INSERT,UPDATE') THEN
        RAISE EXCEPTION 'V79 terms catalog has unexpected runtime privileges';
    END IF;
END;
$$;
