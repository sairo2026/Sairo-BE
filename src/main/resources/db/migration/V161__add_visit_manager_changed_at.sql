SET LOCAL lock_timeout = '3s';

ALTER TABLE public.visit_coordination ADD COLUMN manager_changed_at timestamptz;
