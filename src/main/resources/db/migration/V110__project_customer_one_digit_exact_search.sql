-- 한 자리 전화 검색에는 숫자의 포함 여부만 필요하다. 병합된 원본을 검색할 때도 같은 스냅샷을 읽는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE TABLE public.customer_exact_search_row (
    id bigint NOT NULL,
    office_id bigint NOT NULL,
    archived boolean NOT NULL,
    name_folded text NOT NULL,
    phone_digit_bits smallint NOT NULL CHECK (phone_digit_bits BETWEEN 0 AND 1023)
);

CREATE FUNCTION public.sairo_exact_customer_phone_bits(numbers text) RETURNS smallint
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
SET search_path = pg_catalog, pg_temp
RETURN (
    (strpos(numbers, '0') > 0)::integer
  | ((strpos(numbers, '1') > 0)::integer << 1)
  | ((strpos(numbers, '2') > 0)::integer << 2)
  | ((strpos(numbers, '3') > 0)::integer << 3)
  | ((strpos(numbers, '4') > 0)::integer << 4)
  | ((strpos(numbers, '5') > 0)::integer << 5)
  | ((strpos(numbers, '6') > 0)::integer << 6)
  | ((strpos(numbers, '7') > 0)::integer << 7)
  | ((strpos(numbers, '8') > 0)::integer << 8)
  | ((strpos(numbers, '9') > 0)::integer << 9)
)::smallint;

CREATE FUNCTION public.sairo_customer_exact_search_sync() RETURNS trigger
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

REVOKE ALL ON FUNCTION public.sairo_exact_customer_phone_bits(text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_customer_exact_search_sync() FROM PUBLIC;

ALTER TABLE public.customer_exact_search_row ADD PRIMARY KEY (id),
    ADD CONSTRAINT fk_customer_exact_search_source
        FOREIGN KEY (id, office_id) REFERENCES public.customer(id, office_id)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED;

CREATE INDEX ix_customer_exact_search_scope ON public.customer_exact_search_row (office_id, archived, id);

CREATE TRIGGER customer_exact_search_sync
    AFTER INSERT OR UPDATE OF id, office_id, deleted_at, name, phone, secondary_phone ON public.customer
    FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_exact_search_sync();

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        INSERT INTO public.customer_exact_search_row (id, office_id, archived, name_folded, phone_digit_bits)
        SELECT c.id, c.office_id, c.deleted_at IS NOT NULL, lower(c.name),
               public.sairo_exact_customer_phone_bits(coalesce(c.phone, '') || coalesce(c.secondary_phone, ''))
        FROM public.customer c
        ORDER BY c.office_id, c.id;

        ANALYZE public.customer_exact_search_row;
    END IF;
END;
$$;
