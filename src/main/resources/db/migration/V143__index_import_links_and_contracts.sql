SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    item record;
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS NOT DISTINCT FROM 'on' THEN
        RETURN;
    END IF;
    FOR item IN
        SELECT * FROM (VALUES
            ('ix_import_record_link_batch', 'import_record_link', '(batch_id, id)'),
            ('ix_import_batch_executing', 'import_batch', '(id) WHERE status = ''EXECUTING'''),
            ('ix_import_batch_session', 'import_batch', '(session_id, id) WHERE session_id IS NOT NULL'),
            ('ix_contract_previous', 'contract',
                '(previous_contract_id) WHERE previous_contract_id IS NOT NULL'),
            ('ix_contract_duplicate_of', 'contract',
                '(duplicate_of_contract_id) WHERE duplicate_of_contract_id IS NOT NULL'),
            ('ix_contract_followup_task_contract', 'contract_followup_task', '(contract_id)'),
            ('ix_contract_fee_contract', 'contract_fee', '(contract_id)')
        ) AS planned(name, relation, definition)
    LOOP
        IF to_regclass('public.' || item.name) IS NULL THEN
            EXECUTE format('CREATE INDEX %I ON public.%I %s', item.name, item.relation, item.definition);
        ELSIF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index
            WHERE indexrelid = to_regclass('public.' || item.name)
              AND indrelid = to_regclass('public.' || item.relation)
              AND indisvalid
        ) THEN
            RAISE EXCEPTION '% is invalid; rebuild it concurrently first', item.name;
        END IF;
    END LOOP;
END;
$$;
