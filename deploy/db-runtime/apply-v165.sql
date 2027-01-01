BEGIN;
REVOKE ALL ON TABLE public.contract_checklist_setting, public.contract_checklist_record
    FROM PUBLIC, sairo_member_runtime, sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.contract_checklist_setting TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.contract_checklist_record TO sairo_member_runtime;
GRANT SELECT ON TABLE public.contract_checklist_record TO sairo_operator_runtime;
COMMIT;
