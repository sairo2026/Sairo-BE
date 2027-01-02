\set ON_ERROR_STOP on
SET search_path = pg_catalog;
SET lock_timeout = '3s';
SET statement_timeout = '5min';
SELECT public.sairo_task_view_switch(false);
DROP INDEX CONCURRENTLY IF EXISTS public.ix_task_office_view_due;
DROP INDEX CONCURRENTLY IF EXISTS public.ix_task_view_pending;
