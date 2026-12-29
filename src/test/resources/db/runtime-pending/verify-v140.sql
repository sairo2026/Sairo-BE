SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history WHERE success AND version = '140'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_import_record_link_batch', 'CREATE INDEX ix_import_record_link_batch ON public.import_record_link USING btree (batch_id, id)'),
        ('ix_import_batch_executing', 'CREATE INDEX ix_import_batch_executing ON public.import_batch USING btree (id) WHERE ((status)::text = ''EXECUTING''::text)'),
        ('ix_import_batch_session', 'CREATE INDEX ix_import_batch_session ON public.import_batch USING btree (session_id, id) WHERE (session_id IS NOT NULL)'),
        ('ix_contract_previous', 'CREATE INDEX ix_contract_previous ON public.contract USING btree (previous_contract_id) WHERE (previous_contract_id IS NOT NULL)'),
        ('ix_contract_duplicate_of', 'CREATE INDEX ix_contract_duplicate_of ON public.contract USING btree (duplicate_of_contract_id) WHERE (duplicate_of_contract_id IS NOT NULL)'),
        ('ix_contract_followup_task_contract', 'CREATE INDEX ix_contract_followup_task_contract ON public.contract_followup_task USING btree (contract_id)'),
        ('ix_contract_fee_contract', 'CREATE INDEX ix_contract_fee_contract ON public.contract_fee USING btree (contract_id)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
