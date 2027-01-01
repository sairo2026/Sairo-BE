-- split-migration: V165__add_contract_checklist_and_manager_list_index.sql
-- split-steps: apply build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT (SELECT count(*) = 1 AND bool_and(success AND checksum IS NOT NULL
            AND script = 'V165__add_contract_checklist_and_manager_list_index.sql')
        FROM public.flyway_schema_history WHERE version = '165')
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || ':' || attnotnull ORDER BY attnum)
            = ARRAY['office_id:bigint:true', 'item_kind:character varying(20):true', 'active:boolean:true',
                    'changed_at:timestamp with time zone:true', 'changed_by_membership_id:bigint:true']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.contract_checklist_setting') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || ':' || attnotnull ORDER BY attnum)
            = ARRAY['contract_id:bigint:true', 'item_kind:character varying(20):true', 'version:bigint:true',
                    'office_id:bigint:true', 'status:character varying(20):true',
                    'recorded_at:timestamp with time zone:true', 'recorded_by_membership_id:bigint:true']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.contract_checklist_record') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM (VALUES ('contract_checklist_setting', 1), ('contract_checklist_record', 3)) AS want(relation, checks)
    WHERE (SELECT count(*) FILTER (WHERE contype = 'p') = 1 AND count(*) FILTER (WHERE contype = 'f') = 2
                  AND count(*) FILTER (WHERE contype = 'c') = want.checks AND bool_and(convalidated)
           FROM pg_constraint
           WHERE conrelid = to_regclass('public.' || want.relation) AND contype IN ('p', 'f', 'c')) IS DISTINCT FROM true
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'contract_checklist_setting', ARRAY['SELECT','INSERT','UPDATE']),
        ('sairo_member_runtime', 'contract_checklist_record', ARRAY['SELECT','INSERT']),
        ('sairo_operator_runtime', 'contract_checklist_setting', ARRAY[]::text[]),
        ('sairo_operator_runtime', 'contract_checklist_record', ARRAY['SELECT'])
    ) AS want(role_name, relation, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.' || want.relation), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.' || want.relation), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed)) ELSE false END
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0
      AND c.oid IN (to_regclass('public.contract_checklist_setting'), to_regclass('public.contract_checklist_record'))
)
AND EXISTS (
    SELECT FROM pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_contract_list_manager_created')
      AND i.indisvalid AND i.indisready AND i.indislive
      AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_contract_list_manager_created ON public.contract USING btree (office_id, managing_membership_id, created_at DESC, id DESC)'
);
