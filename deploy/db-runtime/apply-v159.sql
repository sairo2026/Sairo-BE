BEGIN;
REVOKE ALL ON TABLE public.office_co_owner FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.office_co_owner_id_seq FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.office_co_owner TO sairo_member_runtime;
GRANT USAGE ON SEQUENCE public.office_co_owner_id_seq TO sairo_member_runtime;
GRANT SELECT, DELETE ON TABLE public.office_co_owner TO sairo_operator_runtime;
REVOKE ALL ON FUNCTION public.office_co_owner_uninterrupted(bigint, timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.office_co_owner_uninterrupted(bigint, timestamptz)
TO sairo_member_runtime, sairo_operator_runtime;
COMMIT;
