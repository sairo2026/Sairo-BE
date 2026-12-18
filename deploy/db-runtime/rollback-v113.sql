BEGIN;
DROP TRIGGER property_active_count_clear ON public.property_exact_search_row;
DROP TRIGGER property_active_count_sync ON public.property_exact_search_row;
DROP FUNCTION public.sairo_property_active_count_sync();
DROP TABLE public.property_active_count;
COMMIT;
