SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '135'
) AND NOT EXISTS (
    SELECT FROM (VALUES
        ('public.property', 'building_name', 'character varying(100)')
    ) expected(relation, name, type)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = to_regclass(expected.relation) AND a.attname = expected.name
          AND NOT a.attisdropped AND NOT a.attnotnull
          AND format_type(a.atttypid, a.atttypmod) = expected.type
          AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'SELECT')
          AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'INSERT')
          AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'UPDATE')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'SELECT')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'INSERT')
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'UPDATE')
          AND NOT has_column_privilege('public', a.attrelid, a.attnum, 'SELECT,INSERT,UPDATE')
    )
);
