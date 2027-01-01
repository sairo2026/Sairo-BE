-- split-migration: V158__add_office_membership_invitation.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V158__add_office_membership_invitation.sql'
)
AND EXISTS (
    SELECT FROM pg_class
    WHERE oid = to_regclass('public.office_membership_invitation') AND relkind = 'r' AND relpersistence = 'p'
      AND NOT relrowsecurity AND NOT relforcerowsecurity
)
AND to_regclass('public.office_membership_invitation_id_seq') IS NOT NULL
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod) || ':' || a.attnotnull
                      || ':' || coalesce(pg_get_expr(d.adbin, d.adrelid), '') || ':' || a.attidentity::text
                      || a.attgenerated::text ORDER BY a.attnum)
           = ARRAY['id:bigint:true::d',
                   'office_id:bigint:true::',
                   'email:character varying(254):true::',
                   'role:character varying(10):true::',
                   'generic_staff:boolean:true::',
                   'invited_by_membership_id:bigint:true::',
                   'membership_id:bigint:false::',
                   'generation:integer:true:1:',
                   'requested_at:timestamp with time zone:true::',
                   'expires_at:timestamp with time zone:true::',
                   'next_attempt_at:timestamp with time zone:true::',
                   'attempts:integer:true:0:',
                   'processed_at:timestamp with time zone:false::',
                   'cancelled_at:timestamp with time zone:false::']
        AND bool_and(a.attacl IS NULL)
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.office_membership_invitation') AND a.attnum > 0 AND NOT a.attisdropped)
AND (SELECT array_agg(pg_get_constraintdef(oid) ORDER BY pg_get_constraintdef(oid) COLLATE "C")
           = ARRAY['CHECK (((email)::text = lower((email)::text)))',
                   'CHECK (((role)::text = ANY ((ARRAY[''AGENT''::character varying, ''DEPUTY''::character varying])::text[])))',
                   'FOREIGN KEY (invited_by_membership_id, office_id) REFERENCES office_membership(id, office_id)',
                   'FOREIGN KEY (membership_id, office_id) REFERENCES office_membership(id, office_id)',
                   'FOREIGN KEY (office_id) REFERENCES office(id)',
                   'PRIMARY KEY (id)',
                   'UNIQUE (office_id, email)']
     FROM pg_constraint
     WHERE conrelid = to_regclass('public.office_membership_invitation') AND contype <> 'n')
AND (SELECT array_agg(pg_get_indexdef(i.indexrelid) ORDER BY pg_get_indexdef(i.indexrelid) COLLATE "C")
           = ARRAY['CREATE INDEX ix_office_membership_invitation_due ON public.office_membership_invitation USING btree (next_attempt_at) WHERE ((processed_at IS NULL) AND (cancelled_at IS NULL))',
                   'CREATE INDEX ix_office_membership_invitation_membership ON public.office_membership_invitation USING btree (membership_id) WHERE (membership_id IS NOT NULL)',
                   'CREATE INDEX ix_office_membership_invitation_office ON public.office_membership_invitation USING btree (office_id, requested_at DESC, id DESC)']
        AND bool_and(i.indisvalid AND i.indisready)
     FROM pg_index i
     WHERE i.indrelid = to_regclass('public.office_membership_invitation')
       AND NOT EXISTS (SELECT FROM pg_constraint c WHERE c.conindid = i.indexrelid AND c.conrelid = i.indrelid))
AND NOT EXISTS (
    SELECT FROM pg_trigger WHERE tgrelid = to_regclass('public.office_membership_invitation') AND NOT tgisinternal
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE','DELETE']),
        ('sairo_operator_runtime', ARRAY['SELECT','UPDATE','DELETE'])
    ) AS want(role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.office_membership_invitation'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR has_table_privilege(want.role_name, to_regclass('public.office_membership_invitation'), privilege || ' WITH GRANT OPTION')
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.office_membership_invitation'),
                                       to_regclass('public.office_membership_invitation_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_membership_invitation_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_membership_invitation_id_seq'), 'USAGE WITH GRANT OPTION')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.office_membership_invitation_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.office_membership_invitation_id_seq'), 'SELECT,UPDATE,USAGE');
