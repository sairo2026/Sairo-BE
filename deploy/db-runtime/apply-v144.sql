BEGIN;
REVOKE ALL ON TABLE
    public.export_schedule
FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.export_schedule TO sairo_member_runtime;
GRANT SELECT, UPDATE, DELETE ON TABLE public.export_schedule TO sairo_operator_runtime;
COMMIT;
