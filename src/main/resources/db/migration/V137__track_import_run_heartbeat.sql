SET LOCAL lock_timeout = '3s';

ALTER TABLE public.import_batch
    ADD COLUMN run_heartbeat_at timestamptz,
    ADD COLUMN run_membership_id bigint,
    ADD COLUMN run_managing_membership_id bigint,
    ADD COLUMN run_mapping_version_id bigint,
    ADD COLUMN run_attempts integer;

CREATE INDEX ix_import_batch_executing ON public.import_batch (id) WHERE status = 'EXECUTING';
