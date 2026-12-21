-- 정확한 매물 검색은 이름·주소만 읽을 수 있게 하고 고객 미리보기 관계 후보는 이름마다 필요한 순서로 읽는다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

CREATE TABLE public.property_exact_search_row (
    id bigint NOT NULL,
    office_id bigint NOT NULL,
    name_folded text NOT NULL,
    address_folded text NOT NULL
);

CREATE FUNCTION public.sairo_property_exact_search_sync() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF OLD.id <> NEW.id OR NEW.deleted_at IS NOT NULL THEN
            DELETE FROM public.property_exact_search_row WHERE id = OLD.id;
        ELSIF (OLD.office_id, OLD.deleted_at IS NOT NULL, OLD.name, OLD.address)
              IS NOT DISTINCT FROM (NEW.office_id, NEW.deleted_at IS NOT NULL, NEW.name, NEW.address) THEN
            RETURN NULL;
        END IF;
    END IF;

    IF NEW.deleted_at IS NOT NULL THEN
        RETURN NULL;
    END IF;

    INSERT INTO public.property_exact_search_row (id, office_id, name_folded, address_folded)
    VALUES (NEW.id, NEW.office_id, lower(NEW.name), lower(coalesce(NEW.address, '')))
    ON CONFLICT (id) DO UPDATE SET
        office_id = EXCLUDED.office_id,
        name_folded = EXCLUDED.name_folded,
        address_folded = EXCLUDED.address_folded;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_property_exact_search_sync() FROM PUBLIC;

ALTER TABLE public.property_exact_search_row ADD PRIMARY KEY (id),
    ADD CONSTRAINT fk_property_exact_search_source
        FOREIGN KEY (id, office_id) REFERENCES public.property(id, office_id)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED;

CREATE INDEX ix_property_exact_search_scope
    ON public.property_exact_search_row (office_id, id);

CREATE TRIGGER property_exact_search_sync
    AFTER INSERT OR UPDATE OF id, office_id, deleted_at, name, address ON public.property
    FOR EACH ROW EXECUTE FUNCTION public.sairo_property_exact_search_sync();

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        INSERT INTO public.property_exact_search_row (id, office_id, name_folded, address_folded)
        SELECT p.id, p.office_id, lower(p.name), lower(coalesce(p.address, ''))
        FROM public.property p
        WHERE p.deleted_at IS NULL
        ORDER BY p.office_id, p.id;

        ANALYZE public.property_exact_search_row;
        CREATE INDEX ix_customer_office_active_name_id
            ON public.customer (office_id, (lower(regexp_replace(name, '\s+', '', 'g'))), id)
            INCLUDE (phone, secondary_phone) WHERE deleted_at IS NULL;
    END IF;
END;
$$;
