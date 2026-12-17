-- 이전 이미지로 복구할 때 쓰기를 멈춘 상태에서 실행한다. Flyway 이력은 별도 복구 절차에서 처리한다.
BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TRIGGER visit_coordination_status_count_insert ON public.visit_coordination;
DROP TRIGGER visit_coordination_status_count_update ON public.visit_coordination;
DROP TRIGGER visit_coordination_status_count_delete ON public.visit_coordination;
DROP TRIGGER visit_coordination_status_count_truncate ON public.visit_coordination;
DROP FUNCTION public.sairo_visit_coordination_truncated();
DROP FUNCTION public.sairo_visit_coordination_status_changed();
DROP FUNCTION public.sairo_apply_coordination_status_delta(bigint, bigint, varchar, bigint);
DROP TABLE public.visit_coordination_status_count;
DROP TRIGGER customer_role_to_merge_log ON public.customer;
DROP TRIGGER customer_merge_log_role ON public.customer_merge_log;
DROP FUNCTION public.sairo_customer_role_to_merge_log();
DROP FUNCTION public.sairo_customer_merge_log_role();
ALTER TABLE public.customer_merge_log
    DROP CONSTRAINT fk_customer_merge_log_member_office,
    DROP COLUMN merged_role_relation,
    DROP COLUMN merged_office_id;
DROP INDEX public.ix_customer_office_name_contact_key;
COMMIT;
