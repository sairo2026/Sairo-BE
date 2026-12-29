\set VERBOSITY terse
SELECT :'mode' = 'check' AS check_only \gset

BEGIN;
\if :check_only
SET TRANSACTION READ ONLY;
\endif
SET LOCAL statement_timeout = '10s';
SET LOCAL lock_timeout = '3s';

SELECT set_config('limits.mode', :'mode', true),
       set_config('limits.expected_db', :'expected_db', true),
       set_config('limits.expected_cluster', :'expected_cluster', true),
       set_config('limits.not_after', :'not_after', true) \g /dev/null

DO $$
DECLARE
    mode constant text := current_setting('limits.mode');
    expected_cluster constant text := current_setting('limits.expected_cluster');
    old_limits constant integer[] := ARRAY[25, 10];
    new_limits constant integer[] := ARRAY[35, 25];
    spare_connections constant integer := 20;
    limits_query constant text := $query$
        SELECT ARRAY[(SELECT rolconnlimit FROM pg_roles WHERE rolname = 'sairo_member_runtime'),
                     (SELECT rolconnlimit FROM pg_roles WHERE rolname = 'sairo_operator_runtime')]
    $query$;
    plain_query constant text := $query$
        SELECT count(*) = 2 FROM pg_roles r
        WHERE r.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')
          AND r.rolcanlogin AND NOT r.rolinherit AND NOT r.rolsuper AND NOT r.rolcreatedb
          AND NOT r.rolcreaterole AND NOT r.rolreplication AND NOT r.rolbypassrls
          AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid)
    $query$;
    from_limits integer[];
    to_limits integer[];
    current_limits integer[];
    plain boolean;
    others integer;
    reserved integer;
    busy text;
BEGIN
    IF mode NOT IN ('check', 'apply', 'rollback') THEN
        RAISE EXCEPTION 'connection limits: unknown mode';
    END IF;
    IF current_setting('server_version_num')::integer / 10000 <> 17 THEN
        RAISE EXCEPTION 'connection limits: PostgreSQL 17 is required';
    END IF;
    IF current_database() <> current_setting('limits.expected_db')
       OR to_regclass('public.flyway_schema_history') IS NULL THEN
        RAISE EXCEPTION 'connection limits: unexpected database';
    END IF;
    IF (mode <> 'check' OR expected_cluster <> '')
       AND (SELECT system_identifier::text FROM pg_control_system()) <> expected_cluster THEN
        RAISE EXCEPTION 'connection limits: unexpected database server';
    END IF;
    EXECUTE plain_query INTO plain;
    IF NOT plain THEN
        RAISE EXCEPTION 'connection limits: runtime roles are missing or are not plain login roles';
    END IF;
    EXECUTE limits_query INTO current_limits;
    IF current_limits <> old_limits AND current_limits <> new_limits THEN
        RAISE EXCEPTION 'connection limits: unexpected current limits %', current_limits;
    END IF;
    IF mode = 'check' THEN
        PERFORM set_config('limits.result',
            CASE WHEN current_limits = new_limits THEN 'raised' ELSE 'original' END, true);
        RETURN;
    END IF;

    from_limits := CASE mode WHEN 'apply' THEN old_limits ELSE new_limits END;
    to_limits := CASE mode WHEN 'apply' THEN new_limits ELSE old_limits END;
    IF NOT (SELECT bool_and(u.rolsuper OR (u.rolcreaterole
                    AND pg_has_role(u.oid, target.oid, 'MEMBER WITH ADMIN OPTION')))
            FROM pg_roles u, pg_roles target
            WHERE u.rolname = current_user
              AND target.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')) THEN
        RAISE EXCEPTION 'connection limits: this account cannot alter the runtime roles';
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('sairo-connection-limits', 0)) THEN
        RAISE EXCEPTION 'connection limits: another change is running';
    END IF;

    EXECUTE 'ALTER ROLE sairo_member_runtime NOINHERIT';
    EXECUTE 'ALTER ROLE sairo_operator_runtime NOINHERIT';
    EXECUTE limits_query INTO current_limits;
    IF current_limits <> to_limits THEN
        IF current_limits <> from_limits THEN
            RAISE EXCEPTION 'connection limits: unexpected current limits %', current_limits;
        END IF;
        IF mode = 'apply' THEN
            SELECT count(*) INTO others FROM pg_stat_activity
            WHERE COALESCE(backend_type, 'client backend') = 'client backend' AND pid <> pg_backend_pid()
              AND usename NOT IN ('sairo_member_runtime', 'sairo_operator_runtime');
            reserved := current_setting('superuser_reserved_connections')::integer
                + current_setting('reserved_connections')::integer
                + COALESCE(current_setting('rds.rds_superuser_reserved_connections', true), '0')::integer;
            IF to_limits[1] + to_limits[2] + others + spare_connections
               > current_setting('max_connections')::integer - reserved THEN
                RAISE EXCEPTION 'connection limits: the server has no room for the new limits';
            END IF;
        ELSE
            SELECT string_agg(usename || ' ' || connections, ', ' ORDER BY usename) INTO busy
            FROM (SELECT usename, count(*) AS connections FROM pg_stat_activity
                  WHERE usename IN ('sairo_member_runtime', 'sairo_operator_runtime')
                  GROUP BY usename) used
            WHERE connections > CASE usename WHEN 'sairo_member_runtime' THEN to_limits[1] ELSE to_limits[2] END;
            IF busy IS NOT NULL THEN
                RAISE EXCEPTION 'connection limits: more connections are open than the old limit allows (%)', busy;
            END IF;
        END IF;
        EXECUTE format('ALTER ROLE sairo_member_runtime CONNECTION LIMIT %s', to_limits[1]);
        EXECUTE format('ALTER ROLE sairo_operator_runtime CONNECTION LIMIT %s', to_limits[2]);
        PERFORM set_config('limits.result', 'changed', true);
    ELSE
        PERFORM set_config('limits.result', 'unchanged', true);
    END IF;

    EXECUTE limits_query INTO current_limits;
    EXECUTE plain_query INTO plain;
    IF current_limits <> to_limits OR NOT plain THEN
        RAISE EXCEPTION 'connection limits: the result differs from the request';
    END IF;
    IF clock_timestamp() >= to_timestamp(current_setting('limits.not_after')::bigint) THEN
        RAISE EXCEPTION 'connection limits: the permitted time has passed';
    END IF;
END;
$$;

SELECT 'result=' || current_setting('limits.result');
SELECT 'limits=' || string_agg(rolname || ':' || rolconnlimit, ',' ORDER BY rolname)
FROM pg_roles WHERE rolname IN ('sairo_member_runtime', 'sairo_operator_runtime');
SELECT 'database=' || current_database();
SELECT 'cluster=' || system_identifier FROM pg_control_system();
SELECT 'account=' || current_user;
SELECT 'alterable_by=' || COALESCE(string_agg(u.rolname, ',' ORDER BY u.rolname), 'none')
FROM pg_roles u
WHERE u.rolsuper OR (u.rolcreaterole AND (
    SELECT bool_and(pg_has_role(u.oid, target.oid, 'MEMBER WITH ADMIN OPTION')) FROM pg_roles target
    WHERE target.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')));
SELECT 'max_connections=' || current_setting('max_connections');
SELECT 'open_connections=' || COALESCE(string_agg(owner || ':' || connections, ',' ORDER BY owner), 'none')
FROM (SELECT CASE WHEN usename IN ('sairo_member_runtime', 'sairo_operator_runtime')
                  THEN usename::text ELSE 'others' END AS owner, count(*) AS connections
      FROM pg_stat_activity
      WHERE usename IS NOT NULL AND COALESCE(backend_type, 'client backend') = 'client backend'
        AND pid <> pg_backend_pid()
      GROUP BY 1) used;
COMMIT;
