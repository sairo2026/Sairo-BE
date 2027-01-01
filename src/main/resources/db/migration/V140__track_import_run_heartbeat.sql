SET LOCAL lock_timeout = '3s';

ALTER TABLE public.import_batch
    ADD COLUMN run_heartbeat_at timestamptz,
    ADD COLUMN run_membership_id bigint,
    ADD COLUMN run_managing_membership_id bigint,
    ADD COLUMN run_mapping_version_id bigint,
    ADD COLUMN run_attempts integer,
    ADD COLUMN run_generation timestamptz;
