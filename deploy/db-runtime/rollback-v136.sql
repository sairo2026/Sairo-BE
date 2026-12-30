-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V136 reversal requires the isolated smoke database';
    END IF;
END $$;

DROP INDEX public.ix_property_office_name_active;
DROP INDEX public.ix_property_office_name_archived;
DROP INDEX public.ix_property_office_building_key;
COMMIT;
