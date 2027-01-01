-- split-migration: V157__add_login_link_time_and_signup_privacy_version.sql
-- split-steps: none
-- split-rollback: yes
-- app_user keeps its V52 table grants, so the new columns need no grant.
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V157__add_login_link_time_and_signup_privacy_version.sql'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('email_linked_at', 'timestamp with time zone'),
        ('kakao_linked_at', 'timestamp with time zone'),
        ('signup_privacy_version', 'character varying(20)')
    ) AS want(name, type)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.app_user') AND a.attname = want.name
          AND NOT a.attisdropped AND NOT a.attnotnull AND NOT a.atthasdef
          AND format_type(a.atttypid, a.atttypmod) = want.type)
)
AND NOT EXISTS (
    SELECT FROM (VALUES ('email_linked_at'), ('kakao_linked_at'), ('signup_privacy_version')) AS want(name)
    CROSS JOIN (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS runtime(role_name)
    WHERE NOT has_column_privilege(runtime.role_name, 'public.app_user', want.name, 'SELECT')
       OR NOT has_column_privilege(runtime.role_name, 'public.app_user', want.name, 'UPDATE')
       OR has_column_privilege('public', 'public.app_user', want.name, 'SELECT,UPDATE')
)
AND EXISTS (
    SELECT FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
    WHERE t.tgrelid = to_regclass('public.app_user')
      AND t.tgname = 'clear_stale_login_link_time' AND t.tgenabled IN ('O', 'A')
      AND p.oid = to_regprocedure('public.sairo_clear_stale_login_link_time()')
      AND NOT p.prosecdef AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND position('UPDATE OF email, password_hash, kakao_provider_key, kakao_unlinked_at'
                   in pg_get_triggerdef(t.oid)) > 0
);
