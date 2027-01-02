BEGIN;
REVOKE ALL ON TABLE public.task_view_control, public.task_view_count, public.task_view_delta
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON TABLE public.task_view_control, public.task_view_count, public.task_view_delta
    TO sairo_member_runtime;
COMMIT;
