-- split-migration: V160__validate_office_co_owner_consent_role.sql
-- split-steps: none
-- split-rollback: none
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V160__validate_office_co_owner_consent_role.sql'
)
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.office_subprocessing_consent_event') AND contype = 'c'
      AND conname = 'office_subprocessing_consent_event_recorded_role_check' AND convalidated
      AND pg_get_constraintdef(oid)
          = 'CHECK (((recorded_role)::text = ANY ((ARRAY[''OWNER''::character varying, ''CO_OWNER''::character varying])::text[])))'
);
