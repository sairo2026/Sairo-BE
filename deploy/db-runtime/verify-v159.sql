-- split-migration: V159__add_office_co_owner.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V159__add_office_co_owner.sql'
)
AND to_regclass('public.office_co_owner') IS NOT NULL
AND to_regclass('public.office_co_owner_id_seq') IS NOT NULL
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || ':' || attnotnull ORDER BY attnum)
           = ARRAY['id:bigint:true', 'office_id:bigint:true', 'membership_id:bigint:true',
                   'status:character varying(10):true', 'can_manage_staff:boolean:true',
                   'can_manage_consent:boolean:true', 'granted_by_membership_id:bigint:true',
                   'granted_at:timestamp with time zone:true', 'suspended_at:timestamp with time zone:false',
                   'ended_at:timestamp with time zone:false', 'updated_at:timestamp with time zone:true',
                   'version:bigint:true']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.office_co_owner') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('uq_office_co_owner_live', 'office_co_owner', true),
        ('ix_office_co_owner_office_live', 'office_co_owner', false),
        ('ix_office_membership_status_history_membership', 'office_membership_status_history', false)
    ) AS want(name, rel, is_unique)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name)
          AND i.indrelid = to_regclass('public.' || want.rel)
          AND i.indisvalid AND i.indisready AND i.indisunique = want.is_unique)
)
AND (SELECT count(*) FILTER (WHERE contype = 'p') = 1
        AND count(*) FILTER (WHERE contype = 'f') = 2
        AND count(*) FILTER (WHERE contype = 'c') = 4
        AND bool_and(convalidated)
     FROM pg_constraint
     WHERE conrelid = to_regclass('public.office_co_owner') AND contype IN ('p', 'f', 'c'))
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE']),
        ('sairo_operator_runtime', ARRAY['SELECT','DELETE'])
    ) AS want(role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.office_co_owner'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.office_co_owner'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed)) ELSE false END
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.office_co_owner'),
                                       to_regclass('public.office_co_owner_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_co_owner_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_co_owner_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.office_co_owner_id_seq'), 'SELECT,UPDATE,USAGE')
AND EXISTS (
    SELECT FROM pg_proc p
    WHERE p.oid = to_regprocedure('public.office_co_owner_uninterrupted(bigint,timestamptz)')
      AND NOT p.prosecdef AND p.provolatile = 's'
      AND has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
      AND has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
)
AND EXISTS (
    SELECT FROM pg_proc p
    WHERE p.oid = to_regprocedure('public.office_subprocessing_consent_event_guard()')
      AND NOT p.prosecdef
      AND position('NEW.recorded_role = ''CO_OWNER''' in p.prosrc) > 0
      AND position('public.office_co_owner_uninterrupted' in p.prosrc) > 0
)
AND EXISTS (
    SELECT FROM pg_trigger t
    WHERE t.tgrelid = to_regclass('public.office_subprocessing_consent_event')
      AND t.tgname = 'trg_office_subprocessing_consent_event_guard' AND t.tgenabled IN ('O', 'A')
      AND t.tgfoid = to_regprocedure('public.office_subprocessing_consent_event_guard()')
)
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.office_subprocessing_consent_event') AND contype = 'c'
      AND conname = 'office_subprocessing_consent_event_recorded_role_check'
      AND position('CO_OWNER' in pg_get_constraintdef(oid)) > 0
);
