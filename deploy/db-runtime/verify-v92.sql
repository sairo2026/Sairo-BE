SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '92'
    ) AND EXISTS (
        SELECT FROM public.terms_catalog
        WHERE terms_code = 'REFUND_POLICY' AND terms_version = '1.1'
            AND document_url = '/legal/refund-policy'
            AND content_hash = '76a55240d3c5d86a86793b43d3c8a99e6b464ddbe0cfa4592cd0a514412a83f3'
            AND effective_at = TIMESTAMPTZ '2026-11-23 00:00:00+09'
            AND category = 'NOTICE' AND display_context = 'PURCHASE'
            AND NOT required AND NOT reconsent_required
    ) AND has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
      AND has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
      AND NOT has_any_column_privilege('sairo_member_runtime', 'public.terms_catalog', 'INSERT,UPDATE')
      AND NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'DELETE,TRUNCATE')
      AND NOT has_table_privilege('public', 'public.terms_catalog', 'SELECT');
