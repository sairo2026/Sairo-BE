BEGIN;
REVOKE ALL ON TABLE public.visit_staff_availability, public.visit_staff_availability_slot,
    public.visit_coordination_companion, public.visit_coordination_staff_event
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.visit_staff_availability_id_seq, public.visit_staff_availability_slot_id_seq,
    public.visit_coordination_staff_event_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.visit_staff_availability, public.visit_staff_availability_slot
    TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.visit_coordination_companion TO sairo_member_runtime;
GRANT INSERT ON TABLE public.visit_coordination_staff_event TO sairo_member_runtime;
COMMIT;
