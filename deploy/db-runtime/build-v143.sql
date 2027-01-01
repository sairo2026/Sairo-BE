\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.import_links_and_contracts.v143', 0));

DO $$
DECLARE
    misplaced text;
BEGIN
    SELECT string_agg(expected.name, ', ') INTO misplaced
    FROM (VALUES
            ('ix_import_record_link_batch', 'public.import_record_link'),
            ('ix_import_batch_executing', 'public.import_batch'),
            ('ix_import_batch_session', 'public.import_batch'),
            ('ix_contract_previous', 'public.contract'),
            ('ix_contract_duplicate_of', 'public.contract'),
            ('ix_contract_followup_task_contract', 'public.contract_followup_task'),
            ('ix_contract_fee_contract', 'public.contract_fee')
         ) expected(name, relation)
    WHERE to_regclass('public.' || expected.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || expected.name)
            AND i.indrelid = to_regclass(expected.relation));
    IF misplaced IS NOT NULL THEN
        RAISE EXCEPTION 'V143 index name belongs to another table: %', misplaced;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || expected.name
FROM (VALUES
            ('ix_import_record_link_batch', 'public.import_record_link'),
            ('ix_import_batch_executing', 'public.import_batch'),
            ('ix_import_batch_session', 'public.import_batch'),
            ('ix_contract_previous', 'public.contract'),
            ('ix_contract_duplicate_of', 'public.contract'),
            ('ix_contract_followup_task_contract', 'public.contract_followup_task'),
            ('ix_contract_fee_contract', 'public.contract_fee')
     ) expected(name, relation)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
               AND i.indrelid = to_regclass(expected.relation)
WHERE NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_import_record_link_batch ON public.import_record_link (batch_id, id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_import_batch_executing ON public.import_batch (id) WHERE status = 'EXECUTING';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_import_batch_session ON public.import_batch (session_id, id) WHERE session_id IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_previous ON public.contract (previous_contract_id) WHERE previous_contract_id IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_duplicate_of ON public.contract (duplicate_of_contract_id) WHERE duplicate_of_contract_id IS NOT NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_followup_task_contract ON public.contract_followup_task (contract_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_fee_contract ON public.contract_fee (contract_id);

SELECT pg_advisory_unlock(hashtextextended('sairo.import_links_and_contracts.v143', 0));
