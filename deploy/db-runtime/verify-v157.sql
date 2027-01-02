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
          AND a.attidentity = '' AND a.attgenerated = '' AND a.attacl IS NULL
          AND format_type(a.atttypid, a.atttypmod) = want.type)
)
AND NOT EXISTS (
    SELECT FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
    WHERE c.conrelid = to_regclass('public.app_user')
      AND a.attname IN ('email_linked_at', 'kakao_linked_at', 'signup_privacy_version')
)
AND NOT EXISTS (
    SELECT FROM pg_index i
    JOIN pg_depend d ON d.classid = 'pg_class'::regclass AND d.objid = i.indexrelid
      AND d.refclassid = 'pg_class'::regclass AND d.refobjid = i.indrelid
    JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = d.refobjsubid
    WHERE i.indrelid = to_regclass('public.app_user')
      AND a.attname IN ('email_linked_at', 'kakao_linked_at', 'signup_privacy_version')
)
AND NOT EXISTS (
    SELECT FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS runtime(role_name)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(runtime.role_name, to_regclass('public.app_user'), privilege)
              IS DISTINCT FROM (privilege IN ('SELECT','INSERT','UPDATE','DELETE'))
       OR has_table_privilege(runtime.role_name, to_regclass('public.app_user'), privilege || ' WITH GRANT OPTION')
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE c.oid = to_regclass('public.app_user') AND acl.grantee = 0
)
AND (SELECT count(*) = 1 FROM pg_trigger t
     WHERE t.tgrelid = to_regclass('public.app_user')
       AND t.tgfoid = to_regprocedure('public.sairo_clear_stale_login_link_time()'))
AND EXISTS (
    SELECT FROM pg_trigger t
    JOIN pg_proc p ON p.oid = t.tgfoid
    JOIN pg_language l ON l.oid = p.prolang
    WHERE t.tgrelid = to_regclass('public.app_user')
      AND t.tgname = 'clear_stale_login_link_time' AND t.tgenabled = 'O'
      AND replace(pg_get_triggerdef(t.oid), 'EXECUTE FUNCTION public.', 'EXECUTE FUNCTION ')
          = 'CREATE TRIGGER clear_stale_login_link_time'
            || ' BEFORE UPDATE OF email, password_hash, kakao_provider_key, kakao_unlinked_at'
            || ' ON public.app_user FOR EACH ROW'
            || ' WHEN (((old.email_linked_at IS NOT NULL) OR (old.kakao_linked_at IS NOT NULL)))'
            || ' EXECUTE FUNCTION sairo_clear_stale_login_link_time()'
      AND p.oid = to_regprocedure('public.sairo_clear_stale_login_link_time()')
      AND l.lanname = 'plpgsql' AND NOT p.prosecdef
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
      AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))
          = 'BEGIN IF NEW.email_linked_at IS NOT DISTINCT FROM OLD.email_linked_at'
            || ' AND (NEW.email IS NOT NULL AND NEW.password_hash IS NOT NULL)'
            || ' <> (OLD.email IS NOT NULL AND OLD.password_hash IS NOT NULL) THEN'
            || ' NEW.email_linked_at := NULL; END IF;'
            || ' IF NEW.kakao_linked_at IS NOT DISTINCT FROM OLD.kakao_linked_at'
            || ' AND (NEW.kakao_provider_key IS DISTINCT FROM OLD.kakao_provider_key'
            || ' OR (NEW.kakao_unlinked_at IS NULL) <> (OLD.kakao_unlinked_at IS NULL)) THEN'
            || ' NEW.kakao_linked_at := NULL; END IF; RETURN NEW; END;'
      AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
);
