BEGIN;
REVOKE ALL ON TABLE public.recent_record, public.view_preference
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.view_preference_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE (viewed_at), DELETE ON TABLE public.recent_record TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE (value, updated_at, version), DELETE ON TABLE public.view_preference
    TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.view_preference_id_seq TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.recent_record, public.view_preference TO sairo_operator_runtime;
COMMIT;
