-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V167 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.demand_match_exclusion IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.demand_match_exclusion) THEN
        RAISE EXCEPTION 'V167 exclusion history exists, preserve the schema';
    END IF;
END $$;
DROP TABLE public.demand_match_exclusion;
COMMIT;
