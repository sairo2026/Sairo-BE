BEGIN;
LOCK TABLE public.customer, public.customer_merge_log IN SHARE ROW EXCLUSIVE MODE;
DROP TRIGGER IF EXISTS customer_exact_phone_pair_sync ON public.customer_exact_search_row;
DROP FUNCTION IF EXISTS public.sairo_customer_exact_phone_pair_sync();
DROP TABLE IF EXISTS public.customer_exact_phone_pair;
ALTER TABLE public.customer_exact_search_row DROP COLUMN IF EXISTS phone_pair_keys;

CREATE OR REPLACE FUNCTION public.sairo_customer_exact_search_sync() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.id <> NEW.id THEN
            DELETE FROM public.customer_exact_search_row WHERE id = OLD.id;
        ELSIF (OLD.office_id, OLD.deleted_at IS NOT NULL, OLD.name, OLD.phone, OLD.secondary_phone)
              IS NOT DISTINCT FROM
              (NEW.office_id, NEW.deleted_at IS NOT NULL, NEW.name, NEW.phone, NEW.secondary_phone) THEN
            RETURN NULL;
        END IF;
    END IF;

    INSERT INTO public.customer_exact_search_row AS search_row
        (id, office_id, archived, name_folded, phone_digit_bits)
    VALUES (NEW.id, NEW.office_id, NEW.deleted_at IS NOT NULL, lower(NEW.name),
            public.sairo_exact_customer_phone_bits(coalesce(NEW.phone, '') || coalesce(NEW.secondary_phone, '')))
    ON CONFLICT (id) DO UPDATE SET
        office_id = EXCLUDED.office_id,
        archived = EXCLUDED.archived,
        name_folded = EXCLUDED.name_folded,
        phone_digit_bits = EXCLUDED.phone_digit_bits
    WHERE (search_row.office_id, search_row.archived, search_row.name_folded, search_row.phone_digit_bits)
          IS DISTINCT FROM (EXCLUDED.office_id, EXCLUDED.archived, EXCLUDED.name_folded, EXCLUDED.phone_digit_bits);
    RETURN NULL;
END;
$$;

DROP FUNCTION IF EXISTS public.sairo_customer_exact_phone_pair_backfill(bigint, integer);
DROP FUNCTION IF EXISTS public.sairo_customer_exact_phone_pairs(text, text);
COMMIT;
