SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '124'
) AND (
    SELECT count(*) = 4 FROM public.terms_catalog t
    JOIN (VALUES
        ('GUEST_LINK_CONSENT_CUSTOMER', '1.0', '/legal/link-consent/customer', 'edcee8229218fa31a5ec467e25221fcc3788e0273d04d5d0b30cb0a30336d734'),
        ('GUEST_LINK_CONSENT_APPROVER', '1.0', '/legal/link-consent/approver', '70aa3fecc09f3284aecdc51d9a13843d91624a092449f72158b44044ea782f74'),
        ('GUEST_LINK_NOTICE_CUSTOMER', '1.1', '/legal/link-notice/customer', '1e3f9990f0299cc67d14c4b5e9c3acdc948267caee1eec8ec2655433af01b850'),
        ('GUEST_LINK_NOTICE_APPROVER', '1.1', '/legal/link-notice/approver', '10fd213a95e4d61999e791d20f5b1569dfd145ac7f5bbb36bacd2ce3d047d7b5')
    ) AS v(code, version, url, hash)
      ON t.terms_code = v.code AND t.terms_version = v.version
     AND t.document_url = v.url AND t.content_hash = v.hash
    WHERE t.category = 'NOTICE' AND t.display_context = 'LINK_NOTICE'
      AND NOT t.required AND NOT t.reconsent_required AND t.effective_at <= CURRENT_TIMESTAMP
) AND has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'SELECT')
  AND has_table_privilege('sairo_operator_runtime', 'public.terms_catalog', 'SELECT')
  AND has_table_privilege('sairo_member_runtime', 'public.consent_guest_notice_ack', 'INSERT')
  AND NOT has_any_column_privilege('sairo_member_runtime', 'public.terms_catalog', 'INSERT,UPDATE')
  AND NOT has_table_privilege('sairo_member_runtime', 'public.terms_catalog', 'DELETE,TRUNCATE')
  AND NOT has_table_privilege('public', 'public.terms_catalog', 'SELECT');
