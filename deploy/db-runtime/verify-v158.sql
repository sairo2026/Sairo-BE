-- split-migration: V158__add_office_membership_invitation.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V158__add_office_membership_invitation.sql'
)
AND to_regclass('public.office_membership_invitation') IS NOT NULL
AND to_regclass('public.office_membership_invitation_id_seq') IS NOT NULL
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || ':' || attnotnull ORDER BY attnum)
           = ARRAY['id:bigint:true', 'office_id:bigint:true', 'email:character varying(254):true',
                   'role:character varying(10):true', 'generic_staff:boolean:true',
                   'invited_by_membership_id:bigint:true', 'membership_id:bigint:false',
                   'generation:integer:true', 'requested_at:timestamp with time zone:true',
                   'expires_at:timestamp with time zone:true',
                   'next_attempt_at:timestamp with time zone:true', 'attempts:integer:true',
                   'processed_at:timestamp with time zone:false',
                   'cancelled_at:timestamp with time zone:false']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.office_membership_invitation') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_office_membership_invitation_office'),
        ('ix_office_membership_invitation_membership'),
        ('ix_office_membership_invitation_due')
    ) AS want(name)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name)
          AND i.indrelid = to_regclass('public.office_membership_invitation')
          AND i.indisvalid AND i.indisready)
)
AND (SELECT count(*) FILTER (WHERE contype = 'p') = 1
        AND count(*) FILTER (WHERE contype = 'u') = 1
        AND count(*) FILTER (WHERE contype = 'f') = 3
        AND count(*) FILTER (WHERE contype = 'c') = 2
        AND bool_and(convalidated)
     FROM pg_constraint
     WHERE conrelid = to_regclass('public.office_membership_invitation') AND contype IN ('p', 'u', 'f', 'c'))
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE','DELETE']),
        ('sairo_operator_runtime', ARRAY['SELECT','UPDATE','DELETE'])
    ) AS want(role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.office_membership_invitation'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.office_membership_invitation'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed)) ELSE false END
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.office_membership_invitation'),
                                       to_regclass('public.office_membership_invitation_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_membership_invitation_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_membership_invitation_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.office_membership_invitation_id_seq'), 'SELECT,UPDATE,USAGE');
