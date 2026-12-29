SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '60s';

ALTER TABLE public.contract ADD COLUMN imported boolean;

CREATE INDEX ix_contract_previous ON public.contract (previous_contract_id)
    WHERE previous_contract_id IS NOT NULL;
CREATE INDEX ix_contract_duplicate_of ON public.contract (duplicate_of_contract_id)
    WHERE duplicate_of_contract_id IS NOT NULL;
CREATE INDEX ix_contract_followup_task_contract ON public.contract_followup_task (contract_id);
CREATE INDEX ix_contract_fee_contract ON public.contract_fee (contract_id);
