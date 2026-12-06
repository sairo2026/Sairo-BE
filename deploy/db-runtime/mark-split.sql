SELECT format('COMMENT ON TABLE public.flyway_schema_history IS %L', 'sairo-split-grants-through=' || applied.version)
FROM (
    SELECT max(version::int) AS version FROM public.flyway_schema_history
    WHERE success AND version ~ '^[0-9]+$'
) AS applied
WHERE applied.version <= :covered \gexec
