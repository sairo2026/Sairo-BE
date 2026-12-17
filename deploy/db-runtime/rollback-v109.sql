BEGIN;
SET LOCAL lock_timeout = '3s';
DROP TRIGGER property_exact_search_sync ON public.property;
DROP FUNCTION public.sairo_property_exact_search_sync();
DROP TABLE public.property_exact_search_row;
DROP INDEX public.ix_customer_office_active_name_id;
COMMIT;
