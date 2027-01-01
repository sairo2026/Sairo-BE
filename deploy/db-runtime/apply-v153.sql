BEGIN;
REVOKE ALL ON TABLE public.work_delegation, public.work_delegation_item, public.open_task
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.work_delegation_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE (status, total_count, remaining_count, closed_at), DELETE
    ON TABLE public.work_delegation TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE (event_id, closed_at)
    ON TABLE public.work_delegation_item TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE (opened_by_membership_id, opened_at, claimed_by_membership_id, claimed_at), DELETE
    ON TABLE public.open_task TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.work_delegation_id_seq
    TO sairo_member_runtime;
GRANT SELECT, DELETE
    ON TABLE public.work_delegation TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.work_delegation_item TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.open_task TO sairo_operator_runtime;
COMMIT;
