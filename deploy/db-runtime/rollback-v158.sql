-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V158 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.office_membership_invitation IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office_membership_invitation) THEN
        RAISE EXCEPTION 'V158 invitation data exists, preserve the schema';
    END IF;
END $$;

DROP TABLE public.office_membership_invitation RESTRICT;
COMMIT;
