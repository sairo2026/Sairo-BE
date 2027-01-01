SET LOCAL lock_timeout = '3s';

ALTER TABLE public.office_subprocessing_consent_event
    VALIDATE CONSTRAINT office_subprocessing_consent_event_recorded_role_check;
