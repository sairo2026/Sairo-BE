BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V154 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.task, public.customer_consultation, public.customer_consultation_revision IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.task WHERE task_kind IS NOT NULL OR importance <> 2)
        OR EXISTS (SELECT FROM public.customer_consultation WHERE contact_method IS NOT NULL)
        OR EXISTS (SELECT FROM public.customer_consultation_revision WHERE previous_contact_method IS NOT NULL) THEN
        RAISE EXCEPTION 'V154 records exist, preserve the schema';
    END IF;
END $$;
DROP TRIGGER customer_consultation_revision_contact_method ON public.customer_consultation_revision;
DROP FUNCTION public.sairo_consultation_revision_contact_method();
DROP INDEX IF EXISTS public.ix_task_office_marked_todo;
DROP INDEX IF EXISTS public.ix_task_office_recontact_todo;
DROP INDEX IF EXISTS public.ix_task_assignee_marked_todo;
DROP INDEX IF EXISTS public.ix_task_office_high_todo;
DROP INDEX IF EXISTS public.ix_task_assignee_todo;
DROP INDEX IF EXISTS public.ix_task_customer_recontact_todo;
DROP INDEX IF EXISTS public.ix_work_share_office_task;
ALTER TABLE public.task DROP COLUMN task_kind, DROP COLUMN importance;
ALTER TABLE public.customer_consultation DROP COLUMN contact_method;
ALTER TABLE public.customer_consultation_revision DROP COLUMN previous_contact_method;
COMMIT;
