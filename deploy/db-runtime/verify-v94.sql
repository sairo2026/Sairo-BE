SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '94'
    ) AND EXISTS (
        SELECT FROM public.terms_catalog
        WHERE terms_code = 'TOS' AND terms_version = '1.2'
            AND document_url = '/legal/terms'
            AND content_hash = '1294ce55ce1d7573033db3637e05bf7dddaae58c09db3b23d1d4ef13a61f02b7'
            AND effective_at = TIMESTAMPTZ '2026-12-15 19:00:00+09'
            AND category = 'TERMS' AND display_context = 'SIGNUP' AND required
            AND NOT reconsent_required
            AND change_summary LIKE '회사의 개인정보 처리 위탁에 관한 책임과 별도 재위탁 동의 절차를 명확히 했습니다.%'
    ) AND EXISTS (
        SELECT FROM public.terms_catalog
        WHERE terms_code = 'TOS' AND terms_version = '1.1'
            AND content_hash = '2a9fae7a75eef01efdce8b33cc7a195fa74c92bc762c683472152ff480c5ef94'
    ) AND has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
      AND has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
      AND has_table_privilege('sairo_member_runtime', 'public.system_job_run', 'SELECT')
      AND has_table_privilege('sairo_operator_runtime', 'public.system_job_run', 'SELECT')
      AND NOT has_any_column_privilege('sairo_member_runtime', 'public.terms_catalog', 'INSERT,UPDATE')
      AND NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'DELETE,TRUNCATE')
      AND NOT has_table_privilege('public', 'public.terms_catalog', 'SELECT');
