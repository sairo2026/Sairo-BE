BEGIN;
REVOKE ALL ON TABLE public.push_delivery, public.app_user_push_preference,
    public.notification_feed_state, public.notification_event
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.push_delivery_id_seq FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.push_delivery TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.app_user_push_preference TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.notification_feed_state TO sairo_member_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.notification_event TO sairo_member_runtime;
GRANT SELECT (user_id), DELETE ON TABLE public.app_user_push_preference TO sairo_operator_runtime;
GRANT SELECT (session_hash) ON TABLE public.mobile_device TO sairo_operator_runtime;
COMMIT;
