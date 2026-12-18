-- 정규화한 연락처의 두 자리 조각을 고객당 한 번 보관한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

LOCK TABLE public.customer, public.customer_merge_log IN SHARE ROW EXCLUSIVE MODE;

CREATE FUNCTION public.sairo_customer_exact_phone_pairs(primary_phone text, secondary_phone text)
RETURNS smallint[]
LANGUAGE sql IMMUTABLE PARALLEL SAFE
SET search_path = pg_catalog, pg_temp
RETURN ARRAY(
    SELECT DISTINCT pair
    FROM unnest(public.customer_phone_digit_pairs(primary_phone) ||
                public.customer_phone_digit_pairs(secondary_phone)) AS pairs(pair)
    ORDER BY pair
);

REVOKE ALL ON FUNCTION public.sairo_customer_exact_phone_pairs(text, text) FROM PUBLIC;

ALTER TABLE public.customer_exact_search_row
    ADD COLUMN phone_pair_keys smallint[] NOT NULL DEFAULT '{}'::smallint[];

CREATE TABLE public.customer_exact_phone_pair (
    customer_id bigint NOT NULL,
    office_id bigint NOT NULL,
    pair smallint NOT NULL CHECK (pair BETWEEN 0 AND 99),
    archived boolean NOT NULL,
    merged_member boolean NOT NULL
);

UPDATE public.customer_exact_search_row r
SET phone_pair_keys = public.sairo_customer_exact_phone_pairs(c.phone, c.secondary_phone)
FROM public.customer c
WHERE c.id = r.id AND c.office_id = r.office_id
  AND (c.phone IS NOT NULL OR c.secondary_phone IS NOT NULL);

INSERT INTO public.customer_exact_phone_pair (customer_id, office_id, pair, archived, merged_member)
SELECT r.id, r.office_id, pair, r.archived, r.merged_member
FROM public.customer_exact_search_row r
CROSS JOIN LATERAL unnest(r.phone_pair_keys) AS pairs(pair);

ALTER TABLE public.customer_exact_phone_pair
    ADD PRIMARY KEY (customer_id, pair),
    ADD CONSTRAINT fk_customer_exact_phone_pair_source
        FOREIGN KEY (customer_id, office_id) REFERENCES public.customer(id, office_id)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    ADD CONSTRAINT fk_customer_exact_phone_pair_projection
        FOREIGN KEY (customer_id) REFERENCES public.customer_exact_search_row(id) ON DELETE CASCADE;

CREATE INDEX ix_customer_exact_phone_pair_active
    ON public.customer_exact_phone_pair (office_id, pair, customer_id)
    WHERE NOT archived AND NOT merged_member;

CREATE INDEX ix_customer_exact_phone_pair_merged
    ON public.customer_exact_phone_pair (office_id, pair, customer_id)
    WHERE merged_member;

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
        (id, office_id, archived, name_folded, phone_digit_bits, phone_pair_keys)
    VALUES (NEW.id, NEW.office_id, NEW.deleted_at IS NOT NULL, lower(NEW.name),
            public.sairo_exact_customer_phone_bits(coalesce(NEW.phone, '') || coalesce(NEW.secondary_phone, '')),
            public.sairo_customer_exact_phone_pairs(NEW.phone, NEW.secondary_phone))
    ON CONFLICT (id) DO UPDATE SET
        office_id = EXCLUDED.office_id,
        archived = EXCLUDED.archived,
        name_folded = EXCLUDED.name_folded,
        phone_digit_bits = EXCLUDED.phone_digit_bits,
        phone_pair_keys = EXCLUDED.phone_pair_keys
    WHERE (search_row.office_id, search_row.archived, search_row.name_folded,
           search_row.phone_digit_bits, search_row.phone_pair_keys)
          IS DISTINCT FROM (EXCLUDED.office_id, EXCLUDED.archived, EXCLUDED.name_folded,
                            EXCLUDED.phone_digit_bits, EXCLUDED.phone_pair_keys);
    RETURN NULL;
END;
$$;

CREATE FUNCTION public.sairo_customer_exact_phone_pair_sync() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF (OLD.office_id, OLD.archived, OLD.merged_member, OLD.phone_pair_keys)
           IS NOT DISTINCT FROM (NEW.office_id, NEW.archived, NEW.merged_member, NEW.phone_pair_keys) THEN
            RETURN NULL;
        END IF;
        IF OLD.phone_pair_keys IS DISTINCT FROM NEW.phone_pair_keys THEN
            DELETE FROM public.customer_exact_phone_pair
            WHERE customer_id = NEW.id AND pair <> ALL(NEW.phone_pair_keys);
        END IF;
    END IF;

    INSERT INTO public.customer_exact_phone_pair AS posting
        (customer_id, office_id, pair, archived, merged_member)
    SELECT NEW.id, NEW.office_id, pair, NEW.archived, NEW.merged_member
    FROM unnest(NEW.phone_pair_keys) AS pairs(pair)
    ON CONFLICT (customer_id, pair) DO UPDATE SET
        office_id = EXCLUDED.office_id,
        archived = EXCLUDED.archived,
        merged_member = EXCLUDED.merged_member
    WHERE (posting.office_id, posting.archived, posting.merged_member)
          IS DISTINCT FROM (EXCLUDED.office_id, EXCLUDED.archived, EXCLUDED.merged_member);
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_exact_phone_pair_sync() FROM PUBLIC;

CREATE TRIGGER customer_exact_phone_pair_sync
    AFTER INSERT OR UPDATE OF office_id, archived, merged_member, phone_pair_keys
    ON public.customer_exact_search_row
    FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_exact_phone_pair_sync();

ANALYZE public.customer_exact_search_row;
ANALYZE public.customer_exact_phone_pair;
