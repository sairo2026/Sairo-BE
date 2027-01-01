-- Isolated reversal drill only. Flyway history and the coverage marker are left intact.
-- Also reverses the constraint check added by V160.
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '30s';
DO $$
BEGIN
    IF current_database() <> 'boundary_test' THEN
        RAISE EXCEPTION 'V159 reversal requires the isolated smoke database';
    END IF;
END $$;

LOCK TABLE public.office_co_owner, public.office_subprocessing_consent_event IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM public.office_co_owner)
        OR EXISTS (SELECT FROM public.office_subprocessing_consent_event WHERE recorded_role = 'CO_OWNER') THEN
        RAISE EXCEPTION 'V159 co-owner data exists, preserve the schema';
    END IF;
END $$;

CREATE OR REPLACE FUNCTION public.office_subprocessing_consent_event_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF current_setting('sairo.privacy_evidence_purge', true) IS DISTINCT FROM 'on' THEN
            RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'office subprocessing consent event is append-only';
        END IF;
        RETURN OLD;
    END IF;
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION USING ERRCODE = '55000', MESSAGE = 'office subprocessing consent event is immutable';
    END IF;
    IF NOT EXISTS (
        SELECT FROM office_membership m
         WHERE m.id = NEW.recorded_by_membership_id AND m.office_id = NEW.office_id
           AND m.user_id = NEW.recorded_by_user_id AND m.role = 'OWNER' AND m.status = 'APPROVED') THEN
        RAISE EXCEPTION USING ERRCODE = '23514',
            MESSAGE = 'office subprocessing consent must be recorded by an approved owner of the office';
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE public.office_subprocessing_consent_event
    DROP CONSTRAINT office_subprocessing_consent_event_recorded_role_check;
ALTER TABLE public.office_subprocessing_consent_event
    ADD CONSTRAINT office_subprocessing_consent_event_recorded_role_check CHECK (recorded_role = 'OWNER');
DROP FUNCTION public.office_co_owner_uninterrupted(bigint, timestamptz);
DROP INDEX public.ix_office_membership_status_history_membership;
DROP TABLE public.office_co_owner RESTRICT;
COMMIT;
