BEGIN;
REVOKE ALL ON TABLE public.office_customer_intake_default, public.quick_record,
    public.recent_record, public.view_preference, public.work_delegation,
    public.work_delegation_item, public.open_task, public.customer_inquiry,
    public.customer_inquiry_event, public.customer_contact_hours, public.office_record_scope,
    public.office_record_scope_member, public.office_record_scope_history,
    public.record_change_event
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.quick_record_id_seq, public.view_preference_id_seq,
    public.work_delegation_id_seq, public.customer_inquiry_id_seq,
    public.customer_inquiry_event_id_seq, public.office_record_scope_history_id_seq,
    public.record_change_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.office_customer_intake_default,
    public.quick_record, public.recent_record, public.view_preference, public.work_delegation,
    public.work_delegation_item, public.open_task, public.customer_inquiry,
    public.customer_contact_hours
    TO sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.customer_inquiry_event
    TO sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.quick_record_id_seq, public.view_preference_id_seq,
    public.work_delegation_id_seq, public.customer_inquiry_id_seq,
    public.customer_inquiry_event_id_seq
    TO sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT, UPDATE ON TABLE public.office_record_scope TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.office_record_scope_member TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.office_record_scope_history TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.office_record_scope_history_id_seq TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.office_record_scope, public.office_record_scope_member,
    public.office_record_scope_history TO sairo_operator_runtime;

GRANT SELECT, INSERT ON TABLE public.record_change_event TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.record_change_event_id_seq TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.record_change_event TO sairo_operator_runtime;
COMMIT;
