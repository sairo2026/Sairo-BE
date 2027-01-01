\ir verify-property-name.sql

-- This copy is never the seed, the measured database, or a release trial.
DO $$
BEGIN
    IF current_database() <> 'perf_read_template'
        OR (SELECT max(version::int) FROM public.flyway_schema_history WHERE success)
            IS DISTINCT FROM 145
        OR EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success)
    THEN
        RAISE EXCEPTION 'Expected the disposable V145 read template';
    END IF;
END $$;

SET statement_timeout = '10min';
SET lock_timeout = '3s';
\timing on

CREATE INDEX CONCURRENTLY ix_contract_active_office_count
    ON public.contract (office_id) WHERE duplicate_excluded_at IS NULL;

\if :{?contract_only}
\else
\set contract_only false
\endif
\if :contract_only
\echo 'Contract count comparison only'
\else
CREATE INDEX CONCURRENTLY ix_visit_home_scheduled_scope
    ON public.visit_coordination (office_id, id)
    INCLUDE (customer_id, manager_membership_id) WHERE status <> 'CANCELLED';
CREATE INDEX CONCURRENTLY ix_property_home_scope
    ON public.property (office_id, id) INCLUDE (name, address);
CREATE INDEX CONCURRENTLY ix_property_current_party_cover
    ON public.property_owner_occupant (property_id, role, start_date)
    INCLUDE (id, office_id, customer_id, end_date);
CREATE INDEX CONCURRENTLY ix_customer_party_name_cover
    ON public.customer (id, office_id) INCLUDE (name);
CREATE INDEX CONCURRENTLY ix_customer_preview_name_cover
    ON public.customer (office_id, lower(regexp_replace(name, '\s+', '', 'g')), id)
    INCLUDE (phone, secondary_phone, name) WHERE deleted_at IS NULL;

\endif

SELECT c.relname, pg_relation_size(c.oid) AS bytes, pg_get_indexdef(c.oid) AS definition
FROM pg_class c JOIN pg_index i ON i.indexrelid = c.oid
WHERE c.relnamespace = 'public'::regnamespace AND c.relname IN (
    'ix_contract_active_office_count', 'ix_visit_home_scheduled_scope',
    'ix_property_home_scope', 'ix_customer_preview_name_cover',
    'ix_property_current_party_cover', 'ix_customer_party_name_cover')
ORDER BY c.relname COLLATE "C";
