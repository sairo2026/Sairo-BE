-- split-migration: V161__add_office_business_contact_phone.sql
-- split-steps: none
-- split-rollback: yes
-- office keeps its V52 table grants, so the new column needs no grant.
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V161__add_office_business_contact_phone.sql'
)
AND EXISTS (
    SELECT FROM pg_attribute
    WHERE attrelid = to_regclass('public.office') AND attname = 'business_contact_phone'
      AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
      AND format_type(atttypid, atttypmod) = 'character varying(30)'
)
AND has_column_privilege('sairo_member_runtime', 'public.office', 'business_contact_phone', 'SELECT')
AND has_column_privilege('sairo_member_runtime', 'public.office', 'business_contact_phone', 'UPDATE')
AND has_column_privilege('sairo_operator_runtime', 'public.office', 'business_contact_phone', 'SELECT')
AND NOT has_column_privilege('public', 'public.office', 'business_contact_phone', 'SELECT,UPDATE')
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.notification') AND contype = 'c'
      AND conname = 'notification_notification_type_check' AND convalidated
      AND position('MEMBERSHIP_RESULT' in pg_get_constraintdef(oid)) > 0
);
