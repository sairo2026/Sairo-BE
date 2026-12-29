\set VERBOSITY terse
\getenv member_verifier SAIRO_MEMBER_VERIFIER
\getenv operator_verifier SAIRO_OPERATOR_VERIFIER

BEGIN;

SELECT format('CREATE ROLE %I LOGIN NOINHERIT', role_name)
FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) AS role_name
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = role_name) \gexec

SELECT format(
    'ALTER ROLE sairo_member_runtime WITH LOGIN NOINHERIT NOCREATEDB NOCREATEROLE CONNECTION LIMIT 25 PASSWORD %L',
    :'member_verifier') \gexec

SELECT format(
    'ALTER ROLE sairo_operator_runtime WITH LOGIN NOINHERIT NOCREATEDB NOCREATEROLE CONNECTION LIMIT 10 PASSWORD %L',
    :'operator_verifier') \gexec

SELECT format('GRANT CONNECT ON DATABASE %I TO sairo_member_runtime, sairo_operator_runtime', current_database()) \gexec

DO $$
BEGIN
    IF (SELECT count(*) FROM pg_roles r
        WHERE r.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')
          AND r.rolcanlogin AND NOT r.rolsuper AND NOT r.rolcreatedb AND NOT r.rolcreaterole
          AND NOT r.rolreplication AND NOT r.rolbypassrls AND NOT r.rolinherit
          AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid)) <> 2 THEN
        RAISE EXCEPTION 'Runtime roles must be plain LOGIN roles without memberships or elevated attributes';
    END IF;
END;
$$;

COMMIT;
