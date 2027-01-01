\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.contact_and_task_importance.v154', 0));

DO $$
DECLARE
    unexpected text;
BEGIN
    SELECT string_agg(want.name, ', ') INTO unexpected
    FROM (VALUES
            ('ix_task_office_marked_todo', 'CREATE INDEX ix_task_office_marked_todo ON public.task USING btree (office_id, importance, due_date, due_time, id) WHERE (((status)::text = ''TODO''::text) AND (importance <> 2))'),
            ('ix_task_office_recontact_todo', 'CREATE INDEX ix_task_office_recontact_todo ON public.task USING btree (office_id, due_date, due_time NULLS FIRST, id) WHERE (((task_kind)::text = ''RECONTACT''::text) AND ((status)::text = ''TODO''::text))'),
            ('ix_task_assignee_marked_todo', 'CREATE INDEX ix_task_assignee_marked_todo ON public.task USING btree (assignee_membership_id, due_date, due_time NULLS FIRST, id) WHERE (((status)::text = ''TODO''::text) AND ((importance = 1) OR ((task_kind)::text = ''RECONTACT''::text)))'),
            ('ix_task_office_high_todo', 'CREATE INDEX ix_task_office_high_todo ON public.task USING btree (office_id, due_date, due_time NULLS FIRST, id) WHERE (((status)::text = ''TODO''::text) AND (importance = 1))'),
            ('ix_task_assignee_todo', 'CREATE INDEX ix_task_assignee_todo ON public.task USING btree (assignee_membership_id, importance, due_date, due_time, id) WHERE ((status)::text = ''TODO''::text)'),
            ('ix_task_customer_recontact_todo', 'CREATE INDEX ix_task_customer_recontact_todo ON public.task USING btree (related_customer_id, due_date) WHERE (((task_kind)::text = ''RECONTACT''::text) AND ((status)::text = ''TODO''::text))'),
            ('ix_work_share_office_task', 'CREATE INDEX ix_work_share_office_task ON public.work_share USING btree (office_id, target_id) WHERE ((target_type)::text = ''TASK''::text)')
         ) want(name, definition)
    WHERE to_regclass('public.' || want.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || want.name)
            AND pg_get_indexdef(i.indexrelid) = want.definition);
    IF unexpected IS NOT NULL THEN
        RAISE EXCEPTION 'V154 index name belongs to another index: %', unexpected;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || want.name
FROM (VALUES
            ('ix_task_office_marked_todo', 'CREATE INDEX ix_task_office_marked_todo ON public.task USING btree (office_id, importance, due_date, due_time, id) WHERE (((status)::text = ''TODO''::text) AND (importance <> 2))'),
            ('ix_task_office_recontact_todo', 'CREATE INDEX ix_task_office_recontact_todo ON public.task USING btree (office_id, due_date, due_time NULLS FIRST, id) WHERE (((task_kind)::text = ''RECONTACT''::text) AND ((status)::text = ''TODO''::text))'),
            ('ix_task_assignee_marked_todo', 'CREATE INDEX ix_task_assignee_marked_todo ON public.task USING btree (assignee_membership_id, due_date, due_time NULLS FIRST, id) WHERE (((status)::text = ''TODO''::text) AND ((importance = 1) OR ((task_kind)::text = ''RECONTACT''::text)))'),
            ('ix_task_office_high_todo', 'CREATE INDEX ix_task_office_high_todo ON public.task USING btree (office_id, due_date, due_time NULLS FIRST, id) WHERE (((status)::text = ''TODO''::text) AND (importance = 1))'),
            ('ix_task_assignee_todo', 'CREATE INDEX ix_task_assignee_todo ON public.task USING btree (assignee_membership_id, importance, due_date, due_time, id) WHERE ((status)::text = ''TODO''::text)'),
            ('ix_task_customer_recontact_todo', 'CREATE INDEX ix_task_customer_recontact_todo ON public.task USING btree (related_customer_id, due_date) WHERE (((task_kind)::text = ''RECONTACT''::text) AND ((status)::text = ''TODO''::text))'),
            ('ix_work_share_office_task', 'CREATE INDEX ix_work_share_office_task ON public.work_share USING btree (office_id, target_id) WHERE ((target_type)::text = ''TASK''::text)')
     ) want(name, definition)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
               AND pg_get_indexdef(i.indexrelid) = want.definition
WHERE NOT i.indisvalid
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
