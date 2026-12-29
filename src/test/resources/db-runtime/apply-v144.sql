BEGIN;
REVOKE ALL ON TABLE public.office_customer_intake_default, public.quick_record,
    public.customer_inquiry, public.customer_inquiry_event, public.customer_contact_hours
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.quick_record_id_seq, public.customer_inquiry_id_seq,
    public.customer_inquiry_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.office_customer_intake_default,
    public.quick_record, public.customer_inquiry, public.customer_contact_hours
    TO sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.customer_inquiry_event
    TO sairo_member_runtime, sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.quick_record_id_seq, public.customer_inquiry_id_seq,
    public.customer_inquiry_event_id_seq
    TO sairo_member_runtime, sairo_operator_runtime;
COMMIT;
