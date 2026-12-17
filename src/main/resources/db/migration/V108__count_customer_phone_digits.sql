-- 한 자리 전화 검색의 정확 건수를 위해 사무소·보관 상태·고객 번호의 하위 6비트별로 합계를 유지한다.
-- 원본 이름과 전화번호는 이 표에 보관하지 않는다. 병합과 이름 조건은 조회에서 같은 스냅샷으로 보정한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '3min';

CREATE TABLE public.customer_phone_digit_count (
    office_id bigint NOT NULL REFERENCES public.office (id) ON DELETE CASCADE,
    archived boolean NOT NULL,
    shard smallint NOT NULL CHECK (shard BETWEEN 0 AND 63),
    digit_counts bigint[] NOT NULL CHECK (
        array_lower(digit_counts, 1) = 1 AND cardinality(digit_counts) = 10
        AND array_position(digit_counts, NULL) IS NULL AND 0 <= ALL(digit_counts)),
    PRIMARY KEY (office_id, archived, shard)
);

-- 여러 문장이 서로 다른 순서로 고객을 바꿔도 공유 합계는 커밋 직전에 한 순서로 갱신한다.
CREATE TABLE public.customer_phone_digit_pending (
    transaction_id xid8 NOT NULL,
    office_id bigint NOT NULL,
    archived boolean NOT NULL,
    shard smallint NOT NULL,
    delta bigint[] NOT NULL,
    PRIMARY KEY (transaction_id, office_id, archived, shard)
);

CREATE VIEW public.customer_phone_digit_transaction_delta AS
SELECT office_id, archived, shard, delta
FROM public.customer_phone_digit_pending
WHERE transaction_id = pg_current_xact_id_if_assigned();

CREATE FUNCTION public.sairo_customer_add_phone_digit_counts(
    p_office bigint, p_archived boolean, p_shard smallint, p_delta bigint[]) RETURNS void
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF p_delta = array_fill(0::bigint, ARRAY[10]) THEN
        RETURN;
    END IF;

    INSERT INTO public.customer_phone_digit_count
        (office_id, archived, shard, digit_counts)
    VALUES (p_office, p_archived, p_shard, array_fill(0::bigint, ARRAY[10]))
    ON CONFLICT (office_id, archived, shard) DO NOTHING;

    UPDATE public.customer_phone_digit_count AS counts
    SET digit_counts = ARRAY(
        SELECT counts.digit_counts[position] + p_delta[position]
        FROM generate_subscripts(p_delta, 1) AS positions(position)
        ORDER BY position
    )
    WHERE counts.office_id = p_office AND counts.archived = p_archived AND counts.shard = p_shard;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_add_phone_digit_counts(bigint, boolean, smallint, bigint[])
    FROM PUBLIC;

CREATE FUNCTION public.sairo_customer_flush_phone_digit_counts() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    pending record;
BEGIN
    FOR pending IN
        WITH consumed AS (
            DELETE FROM public.customer_phone_digit_pending
            WHERE transaction_id = NEW.transaction_id
            RETURNING office_id, archived, shard, delta
        )
        SELECT c.* FROM consumed c JOIN public.office o ON o.id = c.office_id
        ORDER BY c.office_id, c.archived, c.shard
    LOOP
        PERFORM public.sairo_customer_add_phone_digit_counts(
            pending.office_id, pending.archived, pending.shard, pending.delta);
    END LOOP;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_flush_phone_digit_counts() FROM PUBLIC;

CREATE CONSTRAINT TRIGGER customer_phone_digit_count_flush
    AFTER INSERT ON public.customer_phone_digit_pending DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_flush_phone_digit_counts();

CREATE FUNCTION public.sairo_customer_sync_phone_digit_counts() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    source_query constant text :=
        'SELECT id, office_id, deleted_at IS NOT NULL AS archived,
                coalesce(phone, '''') || coalesce(secondary_phone, '''') AS numbers
         FROM ';
    previous_rows text := source_query || 'old_customer_rows';
    current_rows text := source_query || 'new_customer_rows';
    changes text;
    counted record;
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        DELETE FROM public.customer_phone_digit_pending
        WHERE transaction_id = pg_current_xact_id_if_assigned();
        DELETE FROM public.customer_phone_digit_count;
        RETURN NULL;
    END IF;

    IF TG_OP = 'INSERT' THEN
        changes := 'SELECT current_rows.*, 1 AS delta FROM (' || current_rows || ') current_rows';
    ELSIF TG_OP = 'DELETE' THEN
        changes := 'SELECT previous_rows.*, -1 AS delta FROM (' || previous_rows || ') previous_rows';
    ELSE
        IF NOT EXISTS (
            SELECT 1 FROM new_customer_rows n FULL JOIN old_customer_rows o USING (id)
            WHERE (n.office_id, n.deleted_at IS NOT NULL, n.phone, n.secondary_phone)
                  IS DISTINCT FROM (o.office_id, o.deleted_at IS NOT NULL, o.phone, o.secondary_phone)
        ) THEN
            RETURN NULL;
        END IF;
        changes := 'SELECT additions.*, 1 AS delta FROM (' || current_rows || ' EXCEPT ALL '
                   || previous_rows || ') additions UNION ALL SELECT removals.*, -1 AS delta FROM ('
                   || previous_rows || ' EXCEPT ALL ' || current_rows || ') removals';
    END IF;

    FOR counted IN EXECUTE
        'SELECT office_id, archived, (id & 63)::smallint AS shard, ARRAY[
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''0'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''1'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''2'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''3'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''4'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''5'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''6'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''7'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''8'') > 0), 0),
             coalesce(sum(delta) FILTER (WHERE strpos(numbers, ''9'') > 0), 0)
         ] AS digits FROM (' || changes || ') changed GROUP BY 1, 2, 3 ORDER BY 1, 2, 3'
    LOOP
        IF counted.digits <> array_fill(0::bigint, ARRAY[10]) THEN
            INSERT INTO public.customer_phone_digit_pending AS pending
                (transaction_id, office_id, archived, shard, delta)
            VALUES (pg_current_xact_id(), counted.office_id, counted.archived, counted.shard, counted.digits)
            ON CONFLICT (transaction_id, office_id, archived, shard) DO UPDATE
            SET delta = ARRAY(
                SELECT pending.delta[position] + EXCLUDED.delta[position]
                FROM generate_subscripts(EXCLUDED.delta, 1) AS positions(position)
                ORDER BY position
            );
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_sync_phone_digit_counts() FROM PUBLIC;

CREATE TRIGGER customer_phone_digit_count_insert
    AFTER INSERT ON public.customer REFERENCING NEW TABLE AS new_customer_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_customer_sync_phone_digit_counts();

CREATE TRIGGER customer_phone_digit_count_update
    AFTER UPDATE ON public.customer REFERENCING OLD TABLE AS old_customer_rows NEW TABLE AS new_customer_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_customer_sync_phone_digit_counts();

CREATE TRIGGER customer_phone_digit_count_delete
    AFTER DELETE ON public.customer REFERENCING OLD TABLE AS old_customer_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_customer_sync_phone_digit_counts();

CREATE TRIGGER customer_phone_digit_count_truncate
    AFTER TRUNCATE ON public.customer
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_customer_sync_phone_digit_counts();

INSERT INTO public.customer_phone_digit_count (office_id, archived, shard, digit_counts)
SELECT office_id, archived, shard,
       ARRAY[
           count(*) FILTER (WHERE strpos(numbers, '0') > 0),
           count(*) FILTER (WHERE strpos(numbers, '1') > 0),
           count(*) FILTER (WHERE strpos(numbers, '2') > 0),
           count(*) FILTER (WHERE strpos(numbers, '3') > 0),
           count(*) FILTER (WHERE strpos(numbers, '4') > 0),
           count(*) FILTER (WHERE strpos(numbers, '5') > 0),
           count(*) FILTER (WHERE strpos(numbers, '6') > 0),
           count(*) FILTER (WHERE strpos(numbers, '7') > 0),
           count(*) FILTER (WHERE strpos(numbers, '8') > 0),
           count(*) FILTER (WHERE strpos(numbers, '9') > 0)
       ]
FROM (
    SELECT c.office_id, c.deleted_at IS NOT NULL AS archived, (c.id & 63)::smallint AS shard,
           coalesce(c.phone, '') || coalesce(c.secondary_phone, '') AS numbers
    FROM public.customer c
) customers
GROUP BY office_id, archived, shard;
