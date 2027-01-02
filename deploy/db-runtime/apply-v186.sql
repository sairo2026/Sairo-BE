BEGIN;
REVOKE ALL ON TABLE public.office_customer_intake_default, public.quick_record, public.customer_inquiry, public.customer_inquiry_event, public.customer_contact_hours
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.quick_record_id_seq, public.customer_inquiry_id_seq, public.customer_inquiry_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE (data_source, processing_basis, data_purpose, retention_months, updated_by_membership_id, updated_at, version)
    ON TABLE public.office_customer_intake_default TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE (customer_id, completed_by_membership_id, completed_at)
    ON TABLE public.quick_record TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE (title, demand_condition_id, property_id, status, status_note, visit_method, status_changed_at, updated_at, version)
    ON TABLE public.customer_inquiry TO sairo_member_runtime;
GRANT SELECT, INSERT
    ON TABLE public.customer_inquiry_event TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE (windows, note, updated_at, version)
    ON TABLE public.customer_contact_hours TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.quick_record_id_seq, public.customer_inquiry_id_seq, public.customer_inquiry_event_id_seq
    TO sairo_member_runtime;
GRANT SELECT, DELETE
    ON TABLE public.office_customer_intake_default TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.quick_record TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.customer_inquiry TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.customer_inquiry_event TO sairo_operator_runtime;
GRANT SELECT, DELETE
    ON TABLE public.customer_contact_hours TO sairo_operator_runtime;
COMMIT;
