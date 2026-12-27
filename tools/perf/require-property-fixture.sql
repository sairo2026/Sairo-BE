\set ON_ERROR_STOP on
\if :{?isolated_perf}
\else
\set isolated_perf 0
\endif
SELECT :'isolated_perf' = '1'
    AND current_database() ~ '^(sairo|sairo_trial_[0-9]+|perf_[a-z0-9_]+)$' AS isolated_target
\gset
\if :isolated_target
\else
DO $$ BEGIN RAISE EXCEPTION 'Use -v isolated_perf=1 on an isolated performance database'; END $$;
\endif

SET search_path = pg_catalog, public;

DO $$
BEGIN
    IF to_regclass('public.perf_seed_office') IS NULL THEN
        RAISE EXCEPTION 'Missing synthetic fixture';
    END IF;
    IF NOT EXISTS (SELECT FROM public.perf_seed_office WHERE kind = 'LARGE')
       OR EXISTS (
           SELECT FROM public.office o
           FULL JOIN public.perf_seed_office s ON s.office_id = o.id
           WHERE o.id IS NULL OR s.office_id IS NULL
              OR coalesce(o.real_estate_license_number, '') !~ '^PERF-[0-9]+$'
       ) THEN
        RAISE EXCEPTION 'Expected only seeded performance offices';
    END IF;
END;
$$;
