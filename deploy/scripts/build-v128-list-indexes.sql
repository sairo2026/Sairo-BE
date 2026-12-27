-- Run in a dedicated psql -X session after V128 with -v expected_db=... .
-- No transaction wrapper. Do not run during another migration or bulk import.
-- A failed concurrent build leaves an invalid index. Inspect it separately.
\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT current_database() = :'expected_db' AND NOT pg_is_in_recovery()
       AND current_setting('server_version_num')::int / 10000 = 17
       AND pg_try_advisory_lock(hashtextextended('sairo.office_list_indexes', 0)) AS target_ok \gset
\if :target_ok
\else
  DO $$ BEGIN RAISE EXCEPTION 'Check database, PostgreSQL version and migration lock'; END $$;
\endif
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE version = '128' AND success)
     OR EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success
                OR (version IS NOT NULL AND version::integer > 128)) THEN
    RAISE EXCEPTION 'Expected successful V128 migration history';
  END IF;
END $$;

CREATE TEMP TABLE expected_list_indexes (name text PRIMARY KEY, definition text NOT NULL);
INSERT INTO pg_temp.expected_list_indexes VALUES
  ('ix_property_office_name_active', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)'),
  ('ix_property_office_name_archived', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)'),
  ('ix_contract_active_office_count', 'ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)');

CREATE TEMP VIEW list_index_status AS
SELECT e.name, e.definition, c.oid,
       i.indisvalid AND i.indisready AND i.indislive
         AND pg_get_indexdef(i.indexrelid) = format('CREATE INDEX %I %s', e.name, e.definition) AS ok
FROM pg_temp.expected_list_indexes e
LEFT JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relname = e.name
LEFT JOIN pg_index i ON i.indexrelid = c.oid;

DO $$
BEGIN
  IF EXISTS (SELECT FROM pg_temp.list_index_status WHERE oid IS NOT NULL AND ok IS NOT TRUE) THEN
    RAISE EXCEPTION 'Existing list index is invalid or has an unexpected definition';
  END IF;
END $$;
SELECT format('CREATE INDEX CONCURRENTLY %I %s', name, definition)
FROM pg_temp.list_index_status WHERE oid IS NULL ORDER BY name
\gexec
DO $$
BEGIN
  IF (SELECT count(*) FROM pg_temp.list_index_status WHERE ok) <> 3 THEN
    RAISE EXCEPTION 'List index verification failed';
  END IF;
END $$;
SELECT name, pg_relation_size(oid) AS bytes, pg_get_indexdef(oid) FROM pg_temp.list_index_status ORDER BY name;
SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
