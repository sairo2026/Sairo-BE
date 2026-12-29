SET LOCAL lock_timeout = '3s';

ALTER TABLE public.notification VALIDATE CONSTRAINT notification_notification_type_check;
