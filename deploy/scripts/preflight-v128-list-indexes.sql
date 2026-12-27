-- Read-only checks for the optional list indexes on the V128 schema.
-- Use the approved independent database name, cluster system identifier and
-- server address. Use the already authorized migration owner over verified TLS.
-- The operator needs pg_control_system and visibility of other users' transactions.
\set ON_ERROR_STOP on
BEGIN READ ONLY;
SET LOCAL search_path = pg_catalog;
SET LOCAL statement_timeout = '5s';

SELECT current_database() = :'expected_db'
    AND NOT pg_is_in_recovery()
    AND current_setting('server_version_num')::int / 10000 = 17
    AND COALESCE(inet_server_addr() = :'expected_server_addr'::inet, false)
    AND EXISTS (SELECT FROM pg_control_system() WHERE system_identifier::text = :'expected_cluster')
    AS approved_server,
  current_setting('track_activities')::boolean
    AND (pg_has_role(current_user, 'pg_read_all_stats', 'USAGE')
         OR EXISTS (SELECT FROM pg_roles WHERE rolname = current_user AND rolsuper))
    AS activity_visible
\gset
\if :approved_server
\else
  DO $$ BEGIN RAISE EXCEPTION 'V128 list index approved database identity check failed'; END $$;
\endif
\if :activity_visible
\else
  DO $$ BEGIN RAISE EXCEPTION 'V128 list index preflight requires full transaction visibility'; END $$;
\endif

\ir verify-v128-list-index-schema.sql
\if :v128_list_schema
\else
  DO $$ BEGIN RAISE EXCEPTION 'V128 list index physical schema verification failed'; END $$;
\endif

WITH migration_state AS (
  SELECT
    COALESCE(max(CASE WHEN version ~ '^[0-9]+$' AND success THEN version::numeric END), 0) AS version,
    count(*) FILTER (WHERE NOT success) AS failed,
    count(*) FILTER (WHERE version IS NOT NULL AND version !~ '^[0-9]+$') AS unexpected,
    count(*) FILTER (WHERE CASE WHEN version ~ '^[0-9]+$' THEN version::numeric > 128 ELSE false END)
      AS later_versions
  FROM public.flyway_schema_history
), operations AS (
  SELECT
    (SELECT count(*) FROM public.import_batch WHERE status = 'EXECUTING') AS running_imports,
    (SELECT count(*) FROM pg_stat_progress_create_index WHERE datname = current_database()) AS index_builds,
    (SELECT count(*) FROM pg_stat_activity
     WHERE datname = current_database() AND pid <> pg_backend_pid()
       AND backend_type = 'client backend' AND (state = 'disabled' OR state IS NULL)) AS hidden_sessions,
    (SELECT count(*) FROM pg_stat_activity
     WHERE datname = current_database() AND pid <> pg_backend_pid()
       AND xact_start < clock_timestamp() - interval '30 seconds') AS long_transactions
)
SELECT
  migration_state.*,
  operations.*,
  version = 128 AND failed = 0 AND unexpected = 0 AND later_versions = 0
    AND running_imports = 0 AND index_builds = 0 AND hidden_sessions = 0 AND long_transactions = 0 AS ready
FROM migration_state CROSS JOIN operations
\gset preflight_

\echo approved_server=:approved_server activity_visible=:activity_visible v128_schema=:v128_list_schema
\echo flyway=:preflight_version failed=:preflight_failed unexpected=:preflight_unexpected later=:preflight_later_versions
\echo running_imports=:preflight_running_imports index_builds=:preflight_index_builds hidden_sessions=:preflight_hidden_sessions long_transactions=:preflight_long_transactions

SELECT c.relname AS name, i.indisvalid, i.indisready, pg_relation_size(c.oid) AS bytes,
       pg_get_indexdef(i.indexrelid) AS definition
FROM pg_class c
JOIN pg_index i ON i.indexrelid = c.oid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_property_office_name_active', 'ix_property_office_name_archived',
                    'ix_contract_active_office_count')
ORDER BY name;

\if :preflight_ready
\else
  DO $$ BEGIN RAISE EXCEPTION 'V128 list index preflight failed'; END $$;
\endif
COMMIT;
