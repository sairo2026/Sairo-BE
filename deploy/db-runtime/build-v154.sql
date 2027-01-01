\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.contact_and_task_importance.v154', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_task_office_marked_todo', 'ix_task_office_recontact_todo', 'ix_task_assignee_marked_todo', 'ix_task_office_high_todo', 'ix_task_assignee_todo', 'ix_task_customer_recontact_todo', 'ix_work_share_office_task')
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_office_marked_todo ON public.task (office_id, importance, due_date, due_time, id) WHERE status = 'TODO' AND importance <> 2;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_office_recontact_todo ON public.task (office_id, due_date, due_time NULLS FIRST, id) WHERE task_kind = 'RECONTACT' AND status = 'TODO';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_assignee_marked_todo ON public.task (assignee_membership_id, due_date, due_time NULLS FIRST, id) WHERE status = 'TODO' AND (importance = 1 OR task_kind = 'RECONTACT');
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_office_high_todo ON public.task (office_id, due_date, due_time NULLS FIRST, id) WHERE status = 'TODO' AND importance = 1;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_assignee_todo ON public.task (assignee_membership_id, importance, due_date, due_time, id) WHERE status = 'TODO';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_customer_recontact_todo ON public.task (related_customer_id, due_date) WHERE task_kind = 'RECONTACT' AND status = 'TODO';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_work_share_office_task ON public.work_share (office_id, target_id) WHERE target_type = 'TASK';

ALTER TABLE public.task VALIDATE CONSTRAINT task_task_kind_check;
ALTER TABLE public.task VALIDATE CONSTRAINT task_importance_check;
ALTER TABLE public.customer_consultation VALIDATE CONSTRAINT customer_consultation_contact_method_check;
ALTER TABLE public.customer_consultation_revision VALIDATE CONSTRAINT customer_consultation_revision_previous_contact_method_check;

SELECT pg_advisory_unlock(hashtextextended('sairo.contact_and_task_importance.v154', 0));
