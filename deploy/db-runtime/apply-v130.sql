-- Internal admission is submitted by the member and reviewed by the operator.
BEGIN;
REVOKE ALL ON TABLE public.internal_test_office_application
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL ON SEQUENCE public.internal_test_office_application_id_seq
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT ON public.internal_test_office_application TO sairo_member_runtime;
GRANT UPDATE (submitted_at) ON public.internal_test_office_application TO sairo_member_runtime;
GRANT SELECT, INSERT ON public.internal_test_office_application TO sairo_operator_runtime;
GRANT UPDATE (reviewed_at, reviewed_by_operator_id, decision, office_id)
    ON public.internal_test_office_application TO sairo_operator_runtime;
GRANT USAGE ON SEQUENCE public.internal_test_office_application_id_seq TO sairo_operator_runtime;
COMMIT;
