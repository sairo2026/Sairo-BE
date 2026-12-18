BEGIN;
DROP TRIGGER customer_exact_merge_member_clear ON public.customer_merge_log;
DROP TRIGGER customer_exact_merge_member_sync ON public.customer_merge_log;
DROP FUNCTION public.sairo_customer_exact_merge_member_sync();
DROP INDEX public.ix_customer_exact_merged_scope;
ALTER TABLE public.customer_exact_search_row DROP COLUMN merged_member;
COMMIT;
