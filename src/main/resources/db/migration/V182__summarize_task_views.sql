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
        EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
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

CREATE TABLE public.task_view_control (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    state varchar(10) NOT NULL DEFAULT 'EMPTY'
        CHECK (state IN ('EMPTY', 'FILLING', 'READY', 'STALE')),
    changed_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO public.task_view_control DEFAULT VALUES;

CREATE TABLE public.task_view_fault (
    place varchar(10) NOT NULL CHECK (place IN ('ASSIGN', 'SOURCE', 'COUNT')),
    error_code varchar(5) NOT NULL,
    failed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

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

CREATE FUNCTION public.sairo_task_view_failed(p_place text, p_code text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    INSERT INTO public.task_view_fault (place, error_code)
    SELECT p_place, p_code WHERE NOT EXISTS (SELECT FROM public.task_view_fault);
    IF FOUND THEN
        RAISE WARNING 'task view write failed: place %, code %', p_place, p_code;
    END IF;
END;
$$;

CREATE FUNCTION public.sairo_task_view_assign() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    BEGIN
        NEW.view_kind := public.sairo_task_view_kind(
            NEW.office_id, NEW.id, NEW.assignee_membership_id, NEW.source_type);
    EXCEPTION WHEN OTHERS THEN
        NEW.view_kind := NULL;
        PERFORM public.sairo_task_view_failed('ASSIGN', SQLSTATE);
    END;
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
    PERFORM 1 FROM public.task_view_control WHERE state IN ('FILLING', 'READY') FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'task views are switched off';
    END IF;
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
    EXCEPTION WHEN OTHERS THEN
        PERFORM public.sairo_task_view_failed('SOURCE', SQLSTATE);
    END;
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
    BEGIN
        IF TG_OP = 'TRUNCATE' THEN
            DELETE FROM public.task_view_delta;
            DELETE FROM public.task_view_count;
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
        IF FOUND AND TG_OP <> 'TRUNCATE' THEN
            PERFORM public.sairo_task_view_compact(false);
        END IF;
    EXCEPTION WHEN OTHERS THEN
        PERFORM public.sairo_task_view_failed('COUNT', SQLSTATE);
    END;
    RETURN NULL;
END;
$$;

CREATE FUNCTION public.sairo_task_view_switch(p_enabled boolean) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    found_state text;
    next_state text := CASE WHEN p_enabled THEN 'FILLING' ELSE 'STALE' END;
    changes text[];
    change text;
    relations text[] := ARRAY['task', 'work_share', 'work_assignment_event'];
    lead_no integer := 1;
    try_no integer;
    deadline timestamptz := clock_timestamp() + interval '20 seconds';
BEGIN
    SELECT c.state INTO STRICT found_state FROM public.task_view_control c FOR UPDATE;
    IF p_enabled = (found_state IN ('FILLING', 'READY')) THEN
        RETURN found_state;
    ELSIF p_enabled AND found_state <> 'EMPTY' THEN
        RAISE EXCEPTION 'task views must be cleared before they are switched on';
    END IF;
    PERFORM set_config('lock_timeout', '2s', true);
    LOOP
        BEGIN
            try_no := lead_no;
            EXECUTE format('LOCK TABLE public.%I IN SHARE ROW EXCLUSIVE MODE', relations[lead_no]);
            FOR i IN 1..array_length(relations, 1) LOOP
                CONTINUE WHEN i = lead_no;
                try_no := i;
                EXECUTE format(
                    'LOCK TABLE public.%I IN SHARE ROW EXCLUSIVE MODE NOWAIT', relations[i]);
            END LOOP;
            EXIT;
        EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
            IF clock_timestamp() > deadline THEN
                RAISE;
            END IF;
            lead_no := try_no;
            PERFORM pg_sleep(0.1);
        END;
    END LOOP;
    SELECT array_agg(format('ALTER TABLE public.%I %s TRIGGER %I', r.relname,
                            CASE WHEN p_enabled THEN 'ENABLE' ELSE 'DISABLE' END, t.tgname)
                     ORDER BY r.relname, t.tgname) INTO changes
    FROM pg_trigger t
    JOIN pg_class r ON r.oid = t.tgrelid
    JOIN pg_proc p ON p.oid = t.tgfoid
    WHERE p.pronamespace = 'public'::regnamespace AND NOT t.tgisinternal
      AND p.proname IN ('sairo_task_view_assign', 'sairo_task_view_counted',
                        'sairo_task_view_source_changed');
    FOREACH change IN ARRAY changes LOOP
        EXECUTE change;
    END LOOP;
    UPDATE public.task_view_control SET state = next_state, changed_at = clock_timestamp();
    RETURN next_state;
END;
$$;

CREATE FUNCTION public.sairo_task_view_clear(p_after bigint, p_limit integer) RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    found_state text;
    tasks bigint[];
BEGIN
    SELECT c.state INTO STRICT found_state FROM public.task_view_control c FOR UPDATE;
    IF found_state <> 'STALE' THEN
        RETURN NULL;
    END IF;
    SELECT array_agg(stored.id ORDER BY stored.id) INTO tasks
    FROM (
        SELECT t.id FROM public.task t
        WHERE t.view_kind IS NOT NULL AND t.id > coalesce(p_after, 0)
        ORDER BY t.id LIMIT p_limit
    ) stored;
    IF tasks IS NOT NULL THEN
        PERFORM 1 FROM public.task WHERE id = ANY (tasks) ORDER BY id FOR NO KEY UPDATE;
        UPDATE public.task SET view_kind = NULL WHERE id = ANY (tasks);
        RETURN tasks[array_length(tasks, 1)];
    ELSIF EXISTS (SELECT FROM public.task WHERE view_kind IS NOT NULL) THEN
        RETURN 0;
    END IF;
    DELETE FROM public.task_view_delta;
    DELETE FROM public.task_view_count;
    DELETE FROM public.task_view_fault;
    UPDATE public.task_view_control SET state = 'EMPTY', changed_at = clock_timestamp();
    RETURN NULL;
END;
$$;

CREATE FUNCTION public.sairo_task_view_finish() RETURNS text
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    found_state text;
    started timestamptz;
BEGIN
    SELECT c.state, c.changed_at INTO STRICT found_state, started FROM public.task_view_control c;
    IF EXISTS (SELECT FROM public.task_view_fault) THEN
        RAISE EXCEPTION 'a task view write failed and the views must be switched off and on again';
    ELSIF found_state = 'READY' THEN
        RETURN found_state;
    ELSIF found_state <> 'FILLING' THEN
        RAISE EXCEPTION 'task views are switched off';
    END IF;
    IF (SELECT count(*) FROM pg_index i
        WHERE i.indisvalid AND i.indisready
          AND i.indexrelid IN (to_regclass('public.ix_task_office_view_due'),
                               to_regclass('public.ix_task_view_pending'))) <> 2 THEN
        RAISE EXCEPTION 'task view indexes are not ready';
    END IF;
    IF EXISTS (
        SELECT FROM public.task t
        WHERE t.view_kind IS DISTINCT FROM public.sairo_task_view_kind(
            t.office_id, t.id, t.assignee_membership_id, t.source_type)
    ) THEN
        RAISE EXCEPTION 'a task has a missing or wrong view';
    END IF;
    IF EXISTS (
        SELECT FROM (
            SELECT t.office_id, t.view_kind, t.status, t.source_type, t.assignee_membership_id,
                   1 AS n
            FROM public.task t
            UNION ALL
            SELECT c.office_id, c.view_kind, c.status, c.source_type, c.assignee_membership_id,
                   -c.task_count
            FROM public.task_view_count c
            UNION ALL
            SELECT d.office_id, d.view_kind, d.status, d.source_type, d.assignee_membership_id,
                   -d.task_delta
            FROM public.task_view_delta d
        ) x
        GROUP BY x.office_id, x.view_kind, x.status, x.source_type, x.assignee_membership_id
        HAVING sum(x.n) <> 0
    ) THEN
        RAISE EXCEPTION 'task view counts differ from the tasks';
    END IF;
    UPDATE public.task_view_control SET state = 'READY', changed_at = clock_timestamp()
    WHERE state = 'FILLING' AND changed_at = started;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'task views changed while they were checked';
    END IF;
    RETURN 'READY';
END;
$$;

REVOKE ALL ON FUNCTION public.sairo_task_view_kind(bigint, bigint, bigint, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_failed(text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_assign() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_sync(bigint[]) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_backfill(bigint, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_source_changed() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_compact(boolean) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_counted() FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_switch(boolean) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_clear(bigint, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.sairo_task_view_finish() FROM PUBLIC;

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

ALTER TABLE public.task
    DISABLE TRIGGER task_view_assign,
    DISABLE TRIGGER task_view_inserted,
    DISABLE TRIGGER task_view_updated,
    DISABLE TRIGGER task_view_deleted,
    DISABLE TRIGGER task_view_cleared;

ALTER TABLE public.work_share
    DISABLE TRIGGER work_share_task_view_inserted,
    DISABLE TRIGGER work_share_task_view_updated,
    DISABLE TRIGGER work_share_task_view_deleted;

ALTER TABLE public.work_assignment_event
    DISABLE TRIGGER work_assignment_event_task_view_inserted,
    DISABLE TRIGGER work_assignment_event_task_view_updated,
    DISABLE TRIGGER work_assignment_event_task_view_deleted;
