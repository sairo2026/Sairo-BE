CREATE OR REPLACE FUNCTION public.sairo_task_view_assign() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    NEW.view_kind := public.sairo_task_view_kind(
        NEW.office_id, NEW.id, NEW.assignee_membership_id, NEW.source_type);
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION public.sairo_task_view_source_changed() RETURNS trigger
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

CREATE OR REPLACE FUNCTION public.sairo_task_view_counted() RETURNS trigger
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
