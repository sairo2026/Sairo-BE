-- 역할 OTHER 고객 조회가 병합된 고객마다 고객 행을 읽지 않도록 멤버의 사무소와 역할 관계 여부를 이력에 둔다.
-- 멤버의 사무소는 대표 고객의 사무소와 별개로 유지한다. 역할 변경은 같은 트랜잭션에서 이력에 반영한다.
-- 홈과 방문 조정 목록의 상태별 건수가 사무소의 방문 조정 전체를 세지 않도록 사무소·담당자·상태별 건수를
-- 표로 유지한다. 한 문장에서 바뀐 묶음의 잠금은 키 순서로 잡는다.
-- 고객 미리보기가 이름이 같은 기존 고객을 모두 읽고 연락처를 비교하지 않도록 이름 키와 연락처 숫자를 함께 색인한다.
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        CREATE INDEX ix_customer_office_name_contact_key
            ON public.customer (
                office_id,
                (lower(regexp_replace(name, '\s+', '', 'g'))),
                (regexp_replace(coalesce(phone, ''), '\D', '', 'g')),
                (regexp_replace(coalesce(secondary_phone, ''), '\D', '', 'g')));
    END IF;
END;
$$;

ALTER TABLE public.customer_merge_log
    ADD COLUMN merged_role_relation boolean NOT NULL DEFAULT true,
    ADD COLUMN merged_office_id bigint;

COMMENT ON COLUMN public.customer_merge_log.merged_role_relation IS
    '병합된 고객의 역할 관계 여부. 고객 행의 has_role_relation을 트리거가 옮긴다';
COMMENT ON COLUMN public.customer_merge_log.merged_office_id IS
    '병합된 고객의 사무소. 대표 사무소와 대조해 다른 사무소를 거치는 병합 이력을 조회에서 차단한다';

CREATE FUNCTION public.sairo_customer_merge_log_role() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    SELECT c.has_role_relation, c.office_id INTO NEW.merged_role_relation, NEW.merged_office_id
    FROM public.customer c WHERE c.id = NEW.merged_customer_id FOR SHARE;
    NEW.merged_role_relation := coalesce(NEW.merged_role_relation, true);
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_merge_log_role() FROM PUBLIC;

CREATE TRIGGER customer_merge_log_role
    BEFORE INSERT OR UPDATE OF merged_customer_id, merged_role_relation, merged_office_id ON public.customer_merge_log
    FOR EACH ROW EXECUTE FUNCTION public.sairo_customer_merge_log_role();

CREATE FUNCTION public.sairo_customer_role_to_merge_log() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    UPDATE public.customer_merge_log l
    SET merged_role_relation = NEW.has_role_relation
    WHERE l.merged_customer_id = NEW.id
      AND l.merged_role_relation IS DISTINCT FROM NEW.has_role_relation;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_customer_role_to_merge_log() FROM PUBLIC;

CREATE TRIGGER customer_role_to_merge_log
    AFTER UPDATE OF has_role_relation ON public.customer
    FOR EACH ROW WHEN (OLD.has_role_relation IS DISTINCT FROM NEW.has_role_relation)
    EXECUTE FUNCTION public.sairo_customer_role_to_merge_log();

UPDATE public.customer_merge_log l
SET merged_role_relation = c.has_role_relation, merged_office_id = c.office_id
FROM public.customer c
WHERE c.id = l.merged_customer_id;

ALTER TABLE public.customer_merge_log
    ALTER COLUMN merged_office_id SET NOT NULL,
    ADD CONSTRAINT fk_customer_merge_log_member_office
        FOREIGN KEY (merged_customer_id, merged_office_id) REFERENCES public.customer (id, office_id)
        ON UPDATE CASCADE;

CREATE TABLE public.visit_coordination_status_count (
    office_id             bigint      NOT NULL REFERENCES public.office (id) ON DELETE CASCADE,
    manager_membership_id bigint      NOT NULL,
    status                varchar(30) NOT NULL,
    coordination_count    bigint      NOT NULL CHECK (coordination_count > 0),
    PRIMARY KEY (office_id, manager_membership_id, status)
);

COMMENT ON TABLE public.visit_coordination_status_count IS
    '사무소·담당자·상태별 방문 조정 건수. visit_coordination 트리거가 유지하고 0건 묶음은 두지 않는다';

CREATE FUNCTION public.sairo_apply_coordination_status_delta(
    p_office bigint, p_manager bigint, p_status varchar, p_delta bigint) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    remaining bigint;
BEGIN
    IF p_delta > 0 THEN
        INSERT INTO public.visit_coordination_status_count AS s
            (office_id, manager_membership_id, status, coordination_count)
        VALUES (p_office, p_manager, p_status, p_delta)
        ON CONFLICT (office_id, manager_membership_id, status)
        DO UPDATE SET coordination_count = s.coordination_count + EXCLUDED.coordination_count;
        RETURN;
    END IF;
    SELECT s.coordination_count + p_delta INTO remaining
    FROM public.visit_coordination_status_count s
    WHERE s.office_id = p_office AND s.manager_membership_id = p_manager AND s.status = p_status
    FOR UPDATE;
    IF remaining IS NULL OR remaining < 0 THEN
        RAISE EXCEPTION 'visit_coordination_status_count % % % cannot drop by %',
            p_office, p_manager, p_status, -p_delta;
    ELSIF remaining = 0 THEN
        DELETE FROM public.visit_coordination_status_count s
        WHERE s.office_id = p_office AND s.manager_membership_id = p_manager AND s.status = p_status;
    ELSE
        UPDATE public.visit_coordination_status_count s
        SET coordination_count = remaining
        WHERE s.office_id = p_office AND s.manager_membership_id = p_manager AND s.status = p_status;
    END IF;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_apply_coordination_status_delta(bigint, bigint, varchar, bigint)
    FROM PUBLIC;

CREATE FUNCTION public.sairo_visit_coordination_status_changed() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    d record;
BEGIN
    IF TG_OP = 'INSERT' THEN
        FOR d IN
            SELECT n.office_id, n.manager_membership_id, n.status, count(*) AS delta
            FROM new_rows n GROUP BY 1, 2, 3 ORDER BY 1, 2, 3
        LOOP
            PERFORM public.sairo_apply_coordination_status_delta(
                d.office_id, d.manager_membership_id, d.status, d.delta);
        END LOOP;
    ELSIF TG_OP = 'DELETE' THEN
        FOR d IN
            SELECT o.office_id, o.manager_membership_id, o.status, -count(*) AS delta
            FROM old_rows o GROUP BY 1, 2, 3 ORDER BY 1, 2, 3
        LOOP
            PERFORM public.sairo_apply_coordination_status_delta(
                d.office_id, d.manager_membership_id, d.status, d.delta);
        END LOOP;
    ELSE
        FOR d IN
            SELECT x.office_id, x.manager_membership_id, x.status, sum(x.delta) AS delta
            FROM (
                SELECT n.office_id, n.manager_membership_id, n.status, 1 AS delta FROM new_rows n
                UNION ALL
                SELECT o.office_id, o.manager_membership_id, o.status, -1 FROM old_rows o
            ) x
            GROUP BY 1, 2, 3 HAVING sum(x.delta) <> 0 ORDER BY 1, 2, 3
        LOOP
            PERFORM public.sairo_apply_coordination_status_delta(
                d.office_id, d.manager_membership_id, d.status, d.delta);
        END LOOP;
    END IF;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_visit_coordination_status_changed() FROM PUBLIC;

CREATE FUNCTION public.sairo_visit_coordination_truncated() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    DELETE FROM public.visit_coordination_status_count;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_visit_coordination_truncated() FROM PUBLIC;

CREATE TRIGGER visit_coordination_status_count_insert
    AFTER INSERT ON public.visit_coordination
    REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_visit_coordination_status_changed();

CREATE TRIGGER visit_coordination_status_count_update
    AFTER UPDATE ON public.visit_coordination
    REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_visit_coordination_status_changed();

CREATE TRIGGER visit_coordination_status_count_delete
    AFTER DELETE ON public.visit_coordination
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_visit_coordination_status_changed();

CREATE TRIGGER visit_coordination_status_count_truncate
    AFTER TRUNCATE ON public.visit_coordination
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_visit_coordination_truncated();

INSERT INTO public.visit_coordination_status_count
    (office_id, manager_membership_id, status, coordination_count)
SELECT vc.office_id, vc.manager_membership_id, vc.status, count(*)
FROM public.visit_coordination vc
GROUP BY 1, 2, 3;
