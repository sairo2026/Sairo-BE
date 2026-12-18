BEGIN;
DROP TRIGGER IF EXISTS customer_exact_search_sync ON public.customer;
DROP FUNCTION IF EXISTS public.sairo_customer_exact_search_sync();
DROP FUNCTION IF EXISTS public.sairo_exact_customer_phone_bits(text);
DROP TABLE IF EXISTS public.customer_exact_search_row;
COMMIT;
