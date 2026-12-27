-- Remove the three optional V128 list indexes using a dedicated psql session.
-- psql -X -v expected_db=... -f deploy/scripts/rollback-v128-list-indexes.sql
-- Use the separate runtime rollback procedure for APP and OPS.
\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';

SELECT current_database() = :'expected_db' AND NOT pg_is_in_recovery()
       AND current_setting('server_version_num')::int / 10000 = 17
       AND pg_try_advisory_lock(hashtextextended('sairo.office_list_indexes', 0)) AS target_ok \gset
\if :target_ok
\else
  DO $$ BEGIN RAISE EXCEPTION 'Check database, PostgreSQL version and list index lock'; END $$;
\endif
\ir preflight-v128-list-indexes.sql

CREATE TEMP TABLE expected_list_indexes (name text PRIMARY KEY, definition text NOT NULL);
INSERT INTO pg_temp.expected_list_indexes VALUES
  ('ix_property_office_name_active', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)'),
  ('ix_property_office_name_archived', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)'),
  ('ix_contract_active_office_count', 'ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)');

DO $$
BEGIN
  IF EXISTS (
    SELECT term.name
    FROM pg_temp.expected_list_indexes term
    JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relname = term.name
    LEFT JOIN pg_index i ON i.indexrelid = c.oid
    WHERE pg_get_indexdef(i.indexrelid) IS DISTINCT FROM format('CREATE INDEX %I %s', term.name, term.definition)
  ) THEN
    RAISE EXCEPTION 'An existing object has an unexpected list index definition';
  END IF;
END $$;

-- Remove exact definitions even if a previous concurrent build left one invalid.
SELECT format('DROP INDEX CONCURRENTLY IF EXISTS public.%I', term.name)
FROM pg_temp.expected_list_indexes term
JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relname = term.name
ORDER BY term.name
\gexec

DO $$
BEGIN
  IF EXISTS (
    SELECT FROM pg_temp.expected_list_indexes term
    JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relname = term.name
  ) THEN
    RAISE EXCEPTION 'V128 list index rollback is incomplete';
  END IF;
END $$;
SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
