-- Run in a dedicated psql -X session after V128 with the independently approved
-- expected_db, expected_cluster, and expected_server_addr variables.
-- No transaction wrapper. Do not run during another migration or bulk import.
-- A failed concurrent build leaves an invalid index. Inspect it separately.
\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '10min';
\ir lock-v128-list-indexes.sql
\ir preflight-v128-list-indexes.sql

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
SELECT gen_random_uuid()::text AS list_index_run, oid::text AS list_index_database
FROM pg_database WHERE datname = current_database()
\gset

-- Build under run-specific names so a competing name can never be tagged as our build.
CREATE TEMP TABLE staged_list_indexes AS
SELECT name, definition, 'sairo_lix_' || replace(:'list_index_run', '-', '')
       || '_' || row_number() OVER (ORDER BY name)::text AS staged_name, NULL::oid AS staged_oid
FROM pg_temp.list_index_status WHERE oid IS NULL;
SELECT format('CREATE INDEX CONCURRENTLY %I %s', staged_name, definition)
FROM pg_temp.staged_list_indexes ORDER BY name
\gexec

-- Publish the checked objects and mark ownership in the same short transaction.
-- An interrupted build can leave an unmarked run-specific object for inspection.
SET transaction_timeout = '8s';
SET idle_in_transaction_session_timeout = '5s';
BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL statement_timeout = '5s';
SET LOCAL lock_timeout = '1s';
LOCK TABLE public.property, public.contract IN SHARE UPDATE EXCLUSIVE MODE NOWAIT;
UPDATE pg_temp.staged_list_indexes s SET staged_oid = c.oid
FROM pg_class c
WHERE c.relnamespace = 'public'::regnamespace AND c.relname = s.staged_name;
DO $$
BEGIN
  IF EXISTS (
    SELECT FROM pg_temp.staged_list_indexes s
    LEFT JOIN pg_index i ON i.indexrelid = s.staged_oid
    WHERE i.indisvalid IS NOT TRUE OR i.indisready IS NOT TRUE OR i.indislive IS NOT TRUE
       OR pg_get_indexdef(i.indexrelid) IS DISTINCT FROM format('CREATE INDEX %I %s', s.staged_name, s.definition)
  ) THEN
    RAISE EXCEPTION 'A staged list index is missing, invalid or has an unexpected definition';
  END IF;
END $$;
SELECT format('ALTER INDEX public.%I RENAME TO %I', staged_name, name)
FROM pg_temp.staged_list_indexes ORDER BY name
\gexec

DO $$
BEGIN
  IF (SELECT count(*) FROM pg_temp.list_index_status WHERE ok) <> 3
     OR EXISTS (
       SELECT FROM pg_temp.staged_list_indexes s
       LEFT JOIN pg_temp.list_index_status i USING (name)
       WHERE i.oid IS DISTINCT FROM s.staged_oid
     ) THEN
    RAISE EXCEPTION 'List index verification failed';
  END IF;
END $$;

SELECT format(
  'COMMENT ON INDEX public.%I IS %L',
  index_state.name,
  format('sairo.v128_list_index_build=%s,%s,%s', :'list_index_run', :'list_index_database', index_state.oid))
FROM pg_temp.list_index_status index_state
JOIN pg_temp.staged_list_indexes staged USING (name)
ORDER BY index_state.name
\gexec
COMMIT;
\echo list_index_run=:list_index_run
SELECT name, oid AS index_oid, pg_relation_size(oid) AS bytes, pg_get_indexdef(oid)
FROM pg_temp.list_index_status ORDER BY name;
SELECT pg_advisory_unlock(hashtextextended('sairo.office_list_indexes', 0));
SELECT pg_advisory_unlock(hashtextextended('sairo.property_address_detail_search.v126', 0));
