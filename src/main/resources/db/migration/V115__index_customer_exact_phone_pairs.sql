-- 정규화한 연락처의 두 자리 조각을 고객당 한 번 보관한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

LOCK TABLE public.customer, public.customer_merge_log IN SHARE ROW EXCLUSIVE MODE;

CREATE FUNCTION public.sairo_customer_exact_phone_pairs(primary_phone text, secondary_phone text)
RETURNS smallint[]
LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    numbers text;
    last_digit integer;
    digit integer;
    pair integer;
    seen bit(100) := repeat('0', 100)::bit(100);
    pairs smallint[] := '{}'::smallint[];
BEGIN
    FOREACH numbers IN ARRAY ARRAY[primary_phone, secondary_phone] LOOP
        IF numbers IS NULL THEN
            CONTINUE;
        END IF;
        numbers := regexp_replace(numbers, '\D', '', 'g');
        last_digit := -1;
        FOR position IN 1..length(numbers) LOOP
            digit := ascii(substr(numbers, position, 1)) - ascii('0');
            IF last_digit BETWEEN 0 AND 9 AND digit BETWEEN 0 AND 9 THEN
                pair := last_digit * 10 + digit;
                IF get_bit(seen, pair) = 0 THEN
                    seen := set_bit(seen, pair, 1);
                    pairs := array_append(pairs, pair::smallint);
                END IF;
            END IF;
            last_digit := digit;
        END LOOP;
    END LOOP;
    RETURN pairs;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_exact_phone_pairs(text, text) FROM PUBLIC;

ALTER TABLE public.customer_exact_search_row
    ADD COLUMN phone_pair_keys smallint[];

CREATE TABLE public.customer_exact_phone_pair (
    customer_id bigint NOT NULL,
    office_id bigint NOT NULL,
    pair smallint NOT NULL CHECK (pair BETWEEN 0 AND 99),
    archived boolean NOT NULL,
    merged_member boolean NOT NULL
);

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
        IF OLD.phone_pair_keys IS NOT NULL AND OLD.phone_pair_keys IS DISTINCT FROM NEW.phone_pair_keys THEN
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

-- 고객 행을 먼저 잠근 뒤 최신 연락처만 읽는다. 배치 동안 병합 표시는 기존 투영 트리거가 관리한다.
CREATE FUNCTION public.sairo_customer_exact_phone_pair_backfill(after_id bigint, batch_size integer)
RETURNS bigint
LANGUAGE sql VOLATILE
SET search_path = pg_catalog, pg_temp
AS $$
    WITH batch AS MATERIALIZED (
        SELECT c.id, c.phone, c.secondary_phone
        FROM public.customer c
        JOIN public.customer_exact_search_row r ON r.id = c.id AND r.office_id = c.office_id
        WHERE c.id >= coalesce(after_id, '-9223372036854775808'::bigint)
          AND c.id IS DISTINCT FROM after_id
          AND r.phone_pair_keys IS NULL
        ORDER BY c.id
        LIMIT batch_size
        FOR NO KEY UPDATE OF c
    ), updated AS (
        UPDATE public.customer_exact_search_row r
        SET phone_pair_keys = public.sairo_customer_exact_phone_pairs(b.phone, b.secondary_phone)
        FROM batch b
        WHERE r.id = b.id AND r.phone_pair_keys IS NULL
    )
    SELECT max(id) FROM batch;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_exact_phone_pair_backfill(bigint, integer) FROM PUBLIC;

-- 일반 Flyway 실행은 백필을 끝낸다. 운영 분리 런처는 커밋 후 각 배치로 나눠 적용한다.
DO $$
DECLARE
    cursor_id bigint;
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        LOOP
            cursor_id := public.sairo_customer_exact_phone_pair_backfill(cursor_id, 1000);
            EXIT WHEN cursor_id IS NULL;
        END LOOP;
    END IF;
END;
$$;

ANALYZE public.customer_exact_phone_pair;
