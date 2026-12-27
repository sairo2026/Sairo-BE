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

-- Limit the entire lock interval, including pauses between psql commands.
-- Fail without waiting if the maintenance interval has not freed either table.
SET transaction_timeout = '8s';
SET idle_in_transaction_session_timeout = '5s';
BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL statement_timeout = '5s';
SET LOCAL lock_timeout = '1s';
LOCK TABLE public.property, public.contract IN ACCESS EXCLUSIVE MODE NOWAIT;

CREATE TEMP TABLE expected_list_indexes (name text PRIMARY KEY, definition text NOT NULL);
INSERT INTO pg_temp.expected_list_indexes VALUES
  ('ix_property_office_name_active', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NULL)'),
  ('ix_property_office_name_archived', 'ON public.property USING btree (office_id, name, id DESC) WHERE (deleted_at IS NOT NULL)'),
  ('ix_contract_active_office_count', 'ON public.contract USING btree (office_id) WHERE (duplicate_excluded_at IS NULL)');

-- Snapshot only objects marked by the named builder run, on this database.
SELECT replace(gen_random_uuid()::text, '-', '') AS rollback_suffix \gset
CREATE TEMP TABLE owned_list_indexes ON COMMIT DROP AS
SELECT e.name, e.definition, c.oid, obj_description(c.oid, 'pg_class') AS marker,
       'sairo_lir_' || :'rollback_suffix' || '_' || row_number() OVER (ORDER BY e.name)::text AS held_name
FROM pg_temp.expected_list_indexes e
JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relname = e.name
JOIN pg_database d ON d.datname = current_database()
WHERE obj_description(c.oid, 'pg_class')
  = format('sairo.v128_list_index_build=%s,%s,%s', :'expected_run', d.oid, c.oid);

DO $$
BEGIN
  IF EXISTS (
    SELECT FROM pg_temp.owned_list_indexes
    WHERE pg_get_indexdef(oid) IS DISTINCT FROM format('CREATE INDEX %I %s', name, definition)
  ) THEN
    RAISE EXCEPTION 'A builder-owned object has an unexpected list index definition';
  END IF;
END $$;

-- Pin each candidate index before checking the name-to-OID mapping again.
-- PostgreSQL holds the renamed index lock until the transaction ends.
SELECT format('ALTER INDEX public.%I RENAME TO %I', name, held_name)
FROM pg_temp.owned_list_indexes ORDER BY name
\gexec

-- Verify the locked objects before dropping any staged name.
DO $$
BEGIN
  IF EXISTS (
    SELECT
    FROM pg_temp.owned_list_indexes o
    LEFT JOIN pg_class c ON c.relnamespace = 'public'::regnamespace AND c.relname = o.held_name
    WHERE c.oid IS DISTINCT FROM o.oid
       OR obj_description(c.oid, 'pg_class') IS DISTINCT FROM o.marker
       OR pg_get_indexdef(c.oid) IS DISTINCT FROM format('CREATE INDEX %I %s', o.held_name, o.definition)
  ) THEN
    RAISE EXCEPTION 'List index identity changed before the rollback lock was acquired';
  END IF;
END $$;

SELECT count(*) AS verified_targets FROM pg_temp.owned_list_indexes;
SELECT format('DROP INDEX public.%I', held_name)
FROM pg_temp.owned_list_indexes
ORDER BY name
\gexec

DO $$
BEGIN
  IF EXISTS (SELECT FROM pg_temp.owned_list_indexes o JOIN pg_class c ON c.oid = o.oid) THEN
    RAISE EXCEPTION 'V128 list index rollback is incomplete';
  END IF;
END $$;
COMMIT;
SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
