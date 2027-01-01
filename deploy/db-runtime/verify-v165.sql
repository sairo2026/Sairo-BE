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
    SELECT FROM pg_attribute
    WHERE attrelid IN (to_regclass('public.contract_checklist_setting'), to_regclass('public.contract_checklist_record'))
      AND attnum > 0 AND NOT attisdropped AND (atthasdef OR attidentity <> '' OR attgenerated <> '')
)
AND (SELECT array_agg(definition ORDER BY definition COLLATE "C")
     FROM (SELECT relation || ' ' || pg_get_constraintdef(c.oid) AS definition
           FROM unnest(ARRAY['contract_checklist_setting', 'contract_checklist_record']) AS relation
           JOIN pg_constraint c ON c.conrelid = to_regclass('public.' || relation)
           WHERE c.contype <> 'n') AS found)
    = (SELECT array_agg(definition ORDER BY definition COLLATE "C") FROM (VALUES
        ('contract_checklist_setting PRIMARY KEY (office_id, item_kind)'),
        ('contract_checklist_setting FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
        ('contract_checklist_setting FOREIGN KEY (changed_by_membership_id, office_id) REFERENCES office_membership(id, office_id)'),
        ('contract_checklist_setting CHECK (((item_kind)::text = ANY ((ARRAY[''MOVE_OUT''::character varying, ''UTILITY_SETTLEMENT''::character varying, ''REPORT_FILING''::character varying])::text[])))'),
        ('contract_checklist_record PRIMARY KEY (contract_id, item_kind, version)'),
        ('contract_checklist_record FOREIGN KEY (contract_id, office_id) REFERENCES contract(id, office_id) ON DELETE CASCADE'),
        ('contract_checklist_record FOREIGN KEY (recorded_by_membership_id, office_id) REFERENCES office_membership(id, office_id)'),
        ('contract_checklist_record CHECK (((item_kind)::text = ANY ((ARRAY[''MOVE_OUT''::character varying, ''UTILITY_SETTLEMENT''::character varying, ''REPORT_FILING''::character varying])::text[])))'),
        ('contract_checklist_record CHECK ((version > 1))'),
        ('contract_checklist_record CHECK (((status)::text = ANY ((ARRAY[''OPEN''::character varying, ''DONE''::character varying, ''NOT_APPLICABLE''::character varying])::text[])))')
    ) AS want(definition))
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
              IS DISTINCT FROM (privilege = ANY (want.allowed))
              OR has_any_column_privilege(want.role_name, to_regclass('public.' || want.relation),
                                          privilege || ' WITH GRANT OPTION') IS DISTINCT FROM false
              ELSE false END
       OR has_table_privilege(want.role_name, to_regclass('public.' || want.relation),
                              privilege || ' WITH GRANT OPTION') IS DISTINCT FROM false
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0
      AND c.oid IN (to_regclass('public.contract_checklist_setting'), to_regclass('public.contract_checklist_record'))
)
AND NOT EXISTS (
    SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) AS acl
    WHERE acl.grantee = 0
      AND a.attrelid IN (to_regclass('public.contract_checklist_setting'), to_regclass('public.contract_checklist_record'))
)
AND EXISTS (
    SELECT FROM pg_index i
    WHERE i.indexrelid = to_regclass('public.ix_contract_list_manager_created')
      AND i.indisvalid AND i.indisready AND i.indislive
      AND pg_get_indexdef(i.indexrelid) = 'CREATE INDEX ix_contract_list_manager_created ON public.contract USING btree (office_id, managing_membership_id, created_at DESC, id DESC)'
);
