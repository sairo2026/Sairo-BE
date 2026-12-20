SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '93'
    ) AND EXISTS (
        SELECT FROM public.terms_catalog AS current_notice
        JOIN public.terms_catalog AS prior_notice USING (terms_code)
        WHERE current_notice.terms_code = 'PRIVACY' AND current_notice.terms_version = '1.1.3'
            AND current_notice.document_url = '/legal/privacy'
            AND current_notice.content_hash = 'a8eb291d187a2edfd11110aa650c558bc89f79ee15ab0d899b8de2dd74bc3175'
            AND current_notice.category = 'NOTICE' AND current_notice.display_context = 'SIGNUP'
            AND NOT current_notice.required AND NOT current_notice.reconsent_required
            AND current_notice.effective_at <= CURRENT_TIMESTAMP
            AND prior_notice.terms_version = '1.1.2'
            AND prior_notice.content_hash = 'd487034ab5325a256672c7f1f54c47eae20c3b59f47f904e25d1940bc283535b'
            AND prior_notice.effective_at < current_notice.effective_at
    ) AND has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
      AND has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
      AND has_table_privilege('sairo_member_runtime', 'public.system_job_run', 'SELECT')
      AND has_table_privilege('sairo_operator_runtime', 'public.system_job_run', 'SELECT')
      AND NOT has_any_column_privilege('sairo_member_runtime', 'public.terms_catalog', 'INSERT,UPDATE')
      AND NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'DELETE,TRUNCATE')
      AND NOT has_table_privilege('public', 'public.terms_catalog', 'SELECT');
