BEGIN;

SELECT format('REVOKE CREATE, TEMPORARY ON DATABASE %I FROM PUBLIC', current_database()) \gexec

REVOKE CREATE ON SCHEMA public FROM PUBLIC;

DO $$
BEGIN
    IF has_database_privilege('public', current_database(), 'CREATE,TEMP')
        OR has_schema_privilege('public', 'public', 'CREATE') THEN
        RAISE EXCEPTION 'PUBLIC still holds database CREATE/TEMP or schema public CREATE; run as the database owner';
    END IF;
END;
$$;

COMMIT;
