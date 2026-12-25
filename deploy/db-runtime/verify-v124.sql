SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '124'
) AND (
    SELECT count(*) = 2 FROM public.terms_catalog
    WHERE terms_version = '1.0' AND category = 'NOTICE' AND display_context = 'LINK_NOTICE'
      AND NOT required AND NOT reconsent_required AND effective_at <= CURRENT_TIMESTAMP
      AND ((terms_code = 'GUEST_LINK_CONSENT_CUSTOMER'
            AND document_url = '/legal/link-consent/customer'
            AND content_hash = 'd1bbfb95c13da1cad755d2efe2dd253ea9de57dd7ce1b749a566bd38cfb0a685')
        OR (terms_code = 'GUEST_LINK_CONSENT_APPROVER'
            AND document_url = '/legal/link-consent/approver'
            AND content_hash = '45e69ec392c856e1e2f450c351500f7cdc77f0fc74b8420105918090c1b865c7'))
) AND has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
  AND has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
  AND has_table_privilege('sairo_member_runtime', 'public.consent_guest_notice_ack', 'INSERT')
  AND NOT has_any_column_privilege('sairo_member_runtime', 'public.terms_catalog', 'INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'DELETE,TRUNCATE')
  AND NOT has_table_privilege('public', 'public.terms_catalog', 'SELECT');
