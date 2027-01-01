\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.contact_and_task_importance.v154', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_task_office_importance_todo', 'ix_task_office_recontact_todo')
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_office_importance_todo ON public.task (office_id, importance, due_date, due_time NULLS FIRST, id) WHERE status = 'TODO';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_office_recontact_todo ON public.task (office_id, due_date, due_time NULLS FIRST, id) WHERE task_kind = 'RECONTACT' AND status = 'TODO';

ALTER TABLE public.task VALIDATE CONSTRAINT task_task_kind_check;
ALTER TABLE public.task VALIDATE CONSTRAINT task_importance_check;
ALTER TABLE public.customer_consultation VALIDATE CONSTRAINT customer_consultation_contact_method_check;
ALTER TABLE public.customer_consultation_revision VALIDATE CONSTRAINT customer_consultation_revision_previous_contact_method_check;

SELECT pg_advisory_unlock(hashtextextended('sairo.contact_and_task_importance.v154', 0));
