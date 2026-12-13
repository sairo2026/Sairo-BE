SELECT EXISTS (
        SELECT FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'property'
            AND column_name = 'common_area_sqm' AND data_type = 'numeric'
            AND numeric_precision = 12 AND numeric_scale = 2
            AND is_nullable = 'YES' AND column_default IS NULL
    ) AND (
        SELECT count(*) = 2 AND bool_and(
            has_column_privilege(r.oid, 'public.property', 'common_area_sqm', 'SELECT')
            AND has_column_privilege(r.oid, 'public.property', 'common_area_sqm', 'INSERT')
            AND has_column_privilege(r.oid, 'public.property', 'common_area_sqm', 'UPDATE')
        ) FROM pg_roles r
        WHERE r.rolname IN ('sairo_member_runtime', 'sairo_operator_runtime')
    ) AND NOT has_column_privilege('public', 'public.property', 'common_area_sqm', 'SELECT');
