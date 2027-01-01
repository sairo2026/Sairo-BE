BEGIN;
REVOKE ALL ON TABLE public.office_record_scope, public.office_record_scope_member, public.office_record_scope_history
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.office_record_scope_history_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE (staff_scope, changed_by_membership_id, changed_at, version)
    ON TABLE public.office_record_scope TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE
    ON TABLE public.office_record_scope_member TO sairo_member_runtime;
GRANT SELECT, INSERT
    ON TABLE public.office_record_scope_history TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.office_record_scope_history_id_seq
    TO sairo_member_runtime;
GRANT SELECT, DELETE
    ON TABLE public.office_record_scope TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.office_record_scope_member TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.office_record_scope_history TO sairo_operator_runtime;
COMMIT;
