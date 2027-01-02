SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

DO $$
DECLARE
    relations text[] := ARRAY['task', 'work_share', 'work_assignment_event'];
    lead_no integer := 1;
    try_no integer;
    deadline timestamptz := clock_timestamp() + interval '20 seconds';
BEGIN
    LOOP
        BEGIN
            try_no := lead_no;
            EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE', relations[lead_no]);
            FOR i IN 1..array_length(relations, 1) LOOP
                CONTINUE WHEN i = lead_no;
                try_no := i;
                EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT', relations[i]);
            END LOOP;
            EXIT;
        EXCEPTION WHEN lock_not_available THEN
            IF clock_timestamp() > deadline THEN
                RAISE;
            END IF;
            lead_no := try_no;
            PERFORM pg_sleep(0.1);
        END;
    END LOOP;
END;
$$;

ALTER TABLE public.task
    ADD COLUMN view_kind varchar(12),
    ADD CONSTRAINT task_view_kind_check
        CHECK (view_kind IN ('PERSONAL', 'ASSIGNED', 'SHARED', 'SHARED_AUTO')) NOT VALID;

CREATE TABLE public.task_view_count (
    office_id bigint NOT NULL,
    view_kind varchar(12) NOT NULL,
    status varchar(10) NOT NULL,
    source_type varchar(20) NOT NULL,
    assignee_membership_id bigint NOT NULL,
    task_count bigint NOT NULL,
    PRIMARY KEY (office_id, view_kind, status, source_type, assignee_membership_id)
);

CREATE TABLE public.task_view_delta (
    office_id bigint NOT NULL,
    view_kind varchar(12) NOT NULL,
    status varchar(10) NOT NULL,
    source_type varchar(20) NOT NULL,
    assignee_membership_id bigint NOT NULL,
    task_delta bigint NOT NULL
) WITH (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 500,
        autovacuum_vacuum_insert_threshold = 500, autovacuum_vacuum_cost_delay = 0,
        autovacuum_analyze_threshold = 1000000);

CREATE FUNCTION public.sairo_task_view_kind(
    p_office bigint, p_task bigint, p_assignee bigint, p_source text) RETURNS text
LANGUAGE sql STABLE
SET search_path = pg_catalog, pg_temp
AS $$
    SELECT CASE
        WHEN EXISTS (
            SELECT FROM public.work_share s
            WHERE s.office_id = p_office AND s.target_type = 'TASK' AND s.target_id = p_task)
            THEN CASE WHEN p_source = 'MANUAL' THEN 'SHARED' ELSE 'SHARED_AUTO' END
        WHEN (
            SELECT e.to_membership_id = p_assignee AND e.actor_membership_id <> p_assignee
            FROM public.work_assignment_event e
            WHERE e.office_id = p_office AND e.target_type = 'TASK' AND e.target_id = p_task
              AND e.action IN ('ASSIGN', 'HANDOVER', 'RECALL', 'CLAIM')
            ORDER BY e.id DESC LIMIT 1) IS TRUE
            THEN 'ASSIGNED'
        ELSE 'PERSONAL'
    END
$$;

CREATE FUNCTION public.sairo_task_view_assign() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    NEW.view_kind := public.sairo_task_view_kind(
        NEW.office_id, NEW.id, NEW.assignee_membership_id, NEW.source_type);
    RETURN NEW;
END;
$$;

CREATE FUNCTION public.sairo_task_view_sync(p_tasks bigint[]) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    PERFORM 1 FROM public.task WHERE id = ANY (p_tasks) ORDER BY id FOR NO KEY UPDATE;
    UPDATE public.task t
    SET view_kind = k.view_kind
    FROM (
        SELECT c.id, public.sairo_task_view_kind(
                   c.office_id, c.id, c.assignee_membership_id, c.source_type) AS view_kind
        FROM public.task c WHERE c.id = ANY (p_tasks)
    ) k
    WHERE t.id = k.id AND t.view_kind IS DISTINCT FROM k.view_kind;
END;
$$;

CREATE FUNCTION public.sairo_task_view_backfill(p_after bigint, p_limit integer) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    tasks bigint[];
BEGIN
    SELECT array_agg(pending.id ORDER BY pending.id) INTO tasks
    FROM (
        SELECT t.id FROM public.task t
        WHERE t.view_kind IS NULL AND t.id > coalesce(p_after, 0)
        ORDER BY t.id LIMIT p_limit
    ) pending;
    IF tasks IS NULL THEN
        RETURN NULL;
    END IF;
    PERFORM public.sairo_task_view_sync(tasks);
    RETURN tasks[array_length(tasks, 1)];
END;
$$;

CREATE FUNCTION public.sairo_task_view_source_changed() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    tasks bigint[];
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT array_agg(DISTINCT n.target_id) INTO tasks
        FROM new_rows n WHERE n.target_type = 'TASK';
    ELSIF TG_OP = 'DELETE' THEN
        SELECT array_agg(DISTINCT o.target_id) INTO tasks
        FROM old_rows o WHERE o.target_type = 'TASK';
    ELSE
        SELECT array_agg(DISTINCT c.target_id) INTO tasks
        FROM (
            SELECT n.target_type, n.target_id FROM new_rows n
            UNION ALL
            SELECT o.target_type, o.target_id FROM old_rows o
        ) c WHERE c.target_type = 'TASK';
    END IF;
    IF tasks IS NOT NULL THEN
        PERFORM public.sairo_task_view_sync(tasks);
    END IF;
    RETURN NULL;
END;
$$;

CREATE FUNCTION public.sairo_task_view_compact(force boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF NOT force AND (
        current_setting('transaction_isolation') <> 'read committed'
        OR (SELECT count(*) FROM (SELECT FROM public.task_view_delta LIMIT 500) pending) < 500
    ) THEN
        RETURN;
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('sairo.task_view_compact', 0)) THEN
        RETURN;
    END IF;
    WITH consumed AS (
        DELETE FROM public.task_view_delta
        WHERE ctid = ANY (ARRAY(
            SELECT d.ctid FROM public.task_view_delta d
            LIMIT (CASE WHEN force THEN NULL ELSE 10000 END)))
        RETURNING office_id, view_kind, status, source_type, assignee_membership_id, task_delta
    ), merged AS (
        SELECT office_id, view_kind, status, source_type, assignee_membership_id,
               sum(task_delta)::bigint AS task_delta
        FROM consumed
        GROUP BY office_id, view_kind, status, source_type, assignee_membership_id
    )
    INSERT INTO public.task_view_count AS c
        (office_id, view_kind, status, source_type, assignee_membership_id, task_count)
    SELECT office_id, view_kind, status, source_type, assignee_membership_id, task_delta
    FROM merged WHERE task_delta <> 0
    ON CONFLICT (office_id, view_kind, status, source_type, assignee_membership_id) DO UPDATE
        SET task_count = c.task_count + EXCLUDED.task_count;
    DELETE FROM public.task_view_count WHERE task_count = 0;
END;
$$;

CREATE FUNCTION public.sairo_task_view_counted() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        DELETE FROM public.task_view_delta;
        DELETE FROM public.task_view_count;
        RETURN NULL;
    ELSIF TG_OP = 'INSERT' THEN
        INSERT INTO public.task_view_delta
            (office_id, view_kind, status, source_type, assignee_membership_id, task_delta)
        SELECT n.office_id, n.view_kind, n.status, n.source_type, n.assignee_membership_id, count(*)
        FROM new_rows n WHERE n.view_kind IS NOT NULL
        GROUP BY 1, 2, 3, 4, 5;
    ELSIF TG_OP = 'DELETE' THEN
        INSERT INTO public.task_view_delta
            (office_id, view_kind, status, source_type, assignee_membership_id, task_delta)
        SELECT o.office_id, o.view_kind, o.status, o.source_type, o.assignee_membership_id, -count(*)
        FROM old_rows o WHERE o.view_kind IS NOT NULL
        GROUP BY 1, 2, 3, 4, 5;
    ELSE
        INSERT INTO public.task_view_delta
            (office_id, view_kind, status, source_type, assignee_membership_id, task_delta)
        SELECT c.office_id, c.view_kind, c.status, c.source_type, c.assignee_membership_id,
               sum(c.change)
        FROM (
            SELECT n.office_id, n.view_kind, n.status, n.source_type, n.assignee_membership_id,
                   1 AS change
            FROM new_rows n
            UNION ALL
            SELECT o.office_id, o.view_kind, o.status, o.source_type, o.assignee_membership_id, -1
            FROM old_rows o
        ) c WHERE c.view_kind IS NOT NULL
        GROUP BY 1, 2, 3, 4, 5 HAVING sum(c.change) <> 0;
    END IF;
    IF FOUND THEN
        PERFORM public.sairo_task_view_compact(false);
    END IF;
    RETURN NULL;
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_task_view_kind(bigint, bigint, bigint, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_assign() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_sync(bigint[]) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_backfill(bigint, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_source_changed() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_compact(boolean) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_counted() FROM PUBLIC;

CREATE TRIGGER task_view_assign
    BEFORE INSERT OR UPDATE OF office_id, assignee_membership_id, source_type ON public.task
    FOR EACH ROW EXECUTE FUNCTION public.sairo_task_view_assign();

CREATE TRIGGER task_view_inserted
    AFTER INSERT ON public.task REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_counted();
CREATE TRIGGER task_view_updated
    AFTER UPDATE ON public.task REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_counted();
CREATE TRIGGER task_view_deleted
    AFTER DELETE ON public.task REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_counted();
CREATE TRIGGER task_view_cleared
    AFTER TRUNCATE ON public.task
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_counted();

CREATE TRIGGER work_share_task_view_inserted
    AFTER INSERT ON public.work_share REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_source_changed();
CREATE TRIGGER work_share_task_view_updated
    AFTER UPDATE ON public.work_share REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_source_changed();
CREATE TRIGGER work_share_task_view_deleted
    AFTER DELETE ON public.work_share REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_source_changed();

CREATE TRIGGER work_assignment_event_task_view_inserted
    AFTER INSERT ON public.work_assignment_event REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_source_changed();
CREATE TRIGGER work_assignment_event_task_view_updated
    AFTER UPDATE ON public.work_assignment_event
    REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_source_changed();
CREATE TRIGGER work_assignment_event_task_view_deleted
    AFTER DELETE ON public.work_assignment_event REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT EXECUTE FUNCTION public.sairo_task_view_source_changed();

DO $$
BEGIN
    IF current_setting('sairo.defer_customer_phone_pair_backfill', true) IS DISTINCT FROM 'on' THEN
        PERFORM public.sairo_task_view_backfill(NULL, NULL);
        IF to_regclass('public.ix_task_office_view_due') IS NULL THEN
            CREATE INDEX ix_task_office_view_due
                ON public.task (office_id, view_kind, status, due_date, due_time, id)
                INCLUDE (assignee_membership_id, source_type);
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_office_view_due'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_office_view_due index is not valid';
        END IF;
        IF to_regclass('public.ix_task_view_pending') IS NULL THEN
            CREATE INDEX ix_task_view_pending ON public.task (office_id) WHERE view_kind IS NULL;
        ELSIF NOT EXISTS (
            SELECT 1 FROM pg_index
            WHERE indexrelid = 'public.ix_task_view_pending'::regclass
              AND indrelid = 'public.task'::regclass
              AND indisvalid
        ) THEN
            RAISE EXCEPTION 'ix_task_view_pending index is not valid';
        END IF;
        ALTER TABLE public.task VALIDATE CONSTRAINT task_view_kind_check;
    END IF;
END;
$$;
