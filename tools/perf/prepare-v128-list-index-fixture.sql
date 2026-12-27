-- Apply the real V128 grant script only after checking this disposable test target.
\ir require-property-fixture.sql
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_member_runtime') THEN
    CREATE ROLE sairo_member_runtime NOLOGIN;
  END IF;
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'sairo_operator_runtime') THEN
    CREATE ROLE sairo_operator_runtime NOLOGIN;
  END IF;
END $$;
