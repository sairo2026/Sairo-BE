BEGIN;
REVOKE ALL ON TABLE public.work_delegation, public.work_delegation_item, public.open_task
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.work_delegation_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.work_delegation,
    public.work_delegation_item, public.open_task
    TO sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.work_delegation_id_seq
    TO sairo_member_runtime, sairo_operator_runtime;
COMMIT;
