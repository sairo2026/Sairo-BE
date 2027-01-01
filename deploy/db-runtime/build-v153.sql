\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.work_handover_and_open_task.v153', 0));

SELECT 'DROP INDEX CONCURRENTLY public.' || c.relname
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relnamespace = 'public'::regnamespace
  AND c.relname IN ('ix_contract_office_manager_open', 'ix_property_office_manager_updated')
  AND NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_office_manager_open ON public.contract (office_id, managing_membership_id, id DESC) WHERE contract_status IN ('DRAFT', 'SIGNED');
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_property_office_manager_updated ON public.property (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL;

ALTER TABLE public.work_assignment_event VALIDATE CONSTRAINT work_assignment_event_target_type_check;

SELECT pg_advisory_unlock(hashtextextended('sairo.work_handover_and_open_task.v153', 0));
