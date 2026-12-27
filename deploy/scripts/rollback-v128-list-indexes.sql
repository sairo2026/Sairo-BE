-- Remove the three optional V128 list indexes using a dedicated psql session.
-- Run in a dedicated psql -X session with the builder's independently approved
-- expected_db, expected_cluster, expected_server_addr, and expected_run.
-- Use the list_index_run reported by the reviewed builder execution.
-- Use the separate runtime rollback procedure for APP and OPS.
\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';

SELECT :'expected_run' ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$' AS valid_run \gset
\if :valid_run
\else
  DO $$ BEGIN RAISE EXCEPTION 'Expected a builder run UUID'; END $$;
\endif
\ir lock-v128-list-indexes.sql
\ir preflight-v128-list-indexes.sql

-- Bind the OID check and name-based DROP in one short transaction. Fail without
-- waiting if the approved maintenance interval has not freed either table.
BEGIN;
LOCK TABLE public.property, public.contract IN ACCESS EXCLUSIVE MODE NOWAIT;
SET LOCAL statement_timeout = '5s';

CREATE TEMP TABLE expected_list_indexes (name text PRIMARY KEY, definition text NOT NULL);
INSERT INTO pg_temp.expected_list_indexes VALUES
  ('ix_property_office_name_active', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)'),
  ('ix_property_office_name_archived', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)'),
  ('ix_contract_active_office_count', 'ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)');

-- A builder marker must identify this run, this database object and this exact index object.
CREATE TEMP VIEW owned_list_indexes AS
SELECT e.name, e.definition, c.oid, i.indexrelid
FROM pg_temp.expected_list_indexes e
JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relname = e.name
LEFT JOIN pg_index i ON i.indexrelid = c.oid
JOIN pg_database d ON d.datname = current_database()
WHERE obj_description(c.oid, 'pg_class')
  = format('sairo.v128_list_index_build=%s,%s,%s', :'expected_run', d.oid, c.oid);

DO $$
BEGIN
  IF EXISTS (
    SELECT FROM pg_temp.owned_list_indexes
    WHERE pg_get_indexdef(indexrelid) IS DISTINCT FROM format('CREATE INDEX %I %s', name, definition)
  ) THEN
    RAISE EXCEPTION 'A builder-owned object has an unexpected list index definition';
  END IF;
END $$;

SELECT count(*) AS verified_targets FROM pg_temp.owned_list_indexes;
SELECT format('DROP INDEX public.%I', name)
FROM pg_temp.owned_list_indexes
ORDER BY name
\gexec

DO $$
BEGIN
  IF EXISTS (SELECT FROM pg_temp.owned_list_indexes) THEN
    RAISE EXCEPTION 'V128 list index rollback is incomplete';
  END IF;
END $$;
COMMIT;
SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
