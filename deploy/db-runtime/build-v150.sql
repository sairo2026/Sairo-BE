\set ON_ERROR_STOP on
SET lock_timeout = '3s';
SET statement_timeout = '10min';
SELECT pg_advisory_lock(hashtextextended('sairo.contract_schedule.v150', 0));

DO $$
DECLARE
    unexpected text;
BEGIN
    SELECT string_agg(want.name, ', ') INTO unexpected
    FROM (VALUES
            ('ix_contract_payment_transaction_schedule', 'CREATE INDEX ix_contract_payment_transaction_schedule ON public.contract_payment_transaction USING btree (schedule_id)'),
            ('ix_task_source', 'CREATE INDEX ix_task_source ON public.task USING btree (source_id, source_type) WHERE (source_id IS NOT NULL)')
         ) want(name, definition)
    WHERE to_regclass('public.' || want.name) IS NOT NULL
      AND NOT EXISTS (
          SELECT FROM pg_index i
          WHERE i.indexrelid = to_regclass('public.' || want.name)
            AND pg_get_indexdef(i.indexrelid) = want.definition);
    IF unexpected IS NOT NULL THEN
        RAISE EXCEPTION 'V150 index name belongs to another index: %', unexpected;
    END IF;
END;
$$;

SELECT 'DROP INDEX CONCURRENTLY public.' || want.name
FROM (VALUES
            ('ix_contract_payment_transaction_schedule', 'CREATE INDEX ix_contract_payment_transaction_schedule ON public.contract_payment_transaction USING btree (schedule_id)'),
            ('ix_task_source', 'CREATE INDEX ix_task_source ON public.task USING btree (source_id, source_type) WHERE (source_id IS NOT NULL)')
     ) want(name, definition)
JOIN pg_index i ON i.indexrelid = to_regclass('public.' || want.name)
               AND pg_get_indexdef(i.indexrelid) = want.definition
WHERE NOT i.indisvalid
\gexec

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_contract_payment_transaction_schedule ON public.contract_payment_transaction (schedule_id);
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_task_source ON public.task (source_id, source_type) WHERE source_id IS NOT NULL;

SELECT pg_advisory_unlock(hashtextextended('sairo.contract_schedule.v150', 0));
