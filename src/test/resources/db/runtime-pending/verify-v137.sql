SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '137'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('import_batch', 'run_heartbeat_at', 'timestamp with time zone', false),
        ('import_batch', 'run_membership_id', 'bigint', false),
        ('import_batch', 'run_managing_membership_id', 'bigint', false),
        ('import_batch', 'run_mapping_version_id', 'bigint', false),
        ('import_batch', 'run_attempts', 'integer', false),
        ('import_batch', 'run_generation', 'timestamp with time zone', false)
    ) AS want(relation, name, type, required)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND format_type(a.atttypid, a.atttypmod) = want.type
          AND a.attnotnull = want.required)
);
