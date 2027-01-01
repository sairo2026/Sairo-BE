-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V156 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.office_record_scope, public.office_record_scope_member, public.office_record_scope_history IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office_record_scope)
        OR EXISTS (SELECT FROM public.office_record_scope_member)
        OR EXISTS (SELECT FROM public.office_record_scope_history) THEN
        RAISE EXCEPTION 'V156 records exist, preserve the schema';
    END IF;
END $$;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.work_share WHERE can_edit) THEN
        RAISE EXCEPTION 'V156 edit shares exist, preserve the schema';
    END IF;
END $$;
ALTER TABLE public.work_share DROP COLUMN can_edit;
DROP TABLE public.office_record_scope, public.office_record_scope_member, public.office_record_scope_history;
COMMIT;
