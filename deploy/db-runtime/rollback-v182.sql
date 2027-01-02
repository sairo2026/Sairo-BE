-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V182 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.task, public.work_share, public.work_assignment_event IN ACCESS EXCLUSIVE MODE;
DROP TRIGGER task_view_assign ON public.task;
DROP TRIGGER task_view_inserted ON public.task;
DROP TRIGGER task_view_updated ON public.task;
DROP TRIGGER task_view_deleted ON public.task;
DROP TRIGGER task_view_cleared ON public.task;
DROP TRIGGER work_share_task_view_inserted ON public.work_share;
DROP TRIGGER work_share_task_view_updated ON public.work_share;
DROP TRIGGER work_share_task_view_deleted ON public.work_share;
DROP TRIGGER work_assignment_event_task_view_inserted ON public.work_assignment_event;
DROP TRIGGER work_assignment_event_task_view_updated ON public.work_assignment_event;
DROP TRIGGER work_assignment_event_task_view_deleted ON public.work_assignment_event;
DROP FUNCTION public.sairo_task_view_finish();
DROP FUNCTION public.sairo_task_view_clear(bigint, integer);
DROP FUNCTION public.sairo_task_view_switch(boolean);
DROP FUNCTION public.sairo_task_view_counted();
DROP FUNCTION public.sairo_task_view_compact(boolean);
DROP FUNCTION public.sairo_task_view_source_changed();
DROP FUNCTION public.sairo_task_view_backfill(bigint, integer);
DROP FUNCTION public.sairo_task_view_sync(bigint[]);
DROP FUNCTION public.sairo_task_view_assign();
DROP FUNCTION public.sairo_task_view_failed(text, text);
DROP FUNCTION public.sairo_task_view_kind(bigint, bigint, bigint, text);
DROP INDEX IF EXISTS public.ix_task_office_view_due;
DROP INDEX IF EXISTS public.ix_task_view_pending;
DROP TABLE public.task_view_control;
DROP TABLE public.task_view_fault;
DROP TABLE public.task_view_delta;
DROP TABLE public.task_view_count;
ALTER TABLE public.task DROP COLUMN view_kind;
COMMIT;
