SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '146')
AND to_regclass('public.work_edit_event') IS NOT NULL
AND to_regclass('public.work_edit_event_id_seq') IS NOT NULL
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) ORDER BY attnum)
           = ARRAY['id:bigint', 'office_id:bigint', 'target_type:character varying(10)',
                   'target_id:bigint', 'version:bigint', 'actor_membership_id:bigint',
                   'changed_fields:text[]', 'created_at:timestamp with time zone']
           AND bool_and(attnotnull)
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.work_edit_event') AND attnum > 0 AND NOT attisdropped)
AND EXISTS (SELECT FROM pg_index
            WHERE indexrelid = to_regclass('public.uq_work_edit_version')
              AND indrelid = to_regclass('public.work_edit_event')
              AND indisvalid AND indisready AND indisunique)
AND (SELECT count(*) = 3 FROM pg_constraint
     WHERE conrelid = to_regclass('public.work_edit_event') AND convalidated
       AND conname IN ('ck_work_edit_fields', 'uq_work_edit_version', 'fk_work_edit_actor'))
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['SELECT','INSERT']),
        ('sairo_operator_runtime', ARRAY['SELECT','DELETE'])
    ) AS want(role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.work_edit_event'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.work_edit_event'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed)) ELSE false END
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.work_edit_event'), to_regclass('public.work_edit_event_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_edit_event_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_edit_event_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.work_edit_event_id_seq'), 'SELECT,UPDATE,USAGE');
