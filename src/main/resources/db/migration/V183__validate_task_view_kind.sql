SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10min';

ALTER TABLE public.task VALIDATE CONSTRAINT task_view_kind_check;
