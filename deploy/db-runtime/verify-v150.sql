-- split-migration: V150__add_contract_schedule_work_and_notice_timing.sql
-- split-steps: apply build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT (SELECT count(*) = 1 AND bool_and(success AND checksum IS NOT NULL
            AND script = 'V150__add_contract_schedule_work_and_notice_timing.sql')
        FROM public.flyway_schema_history WHERE version = '150')
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || ':' || attnotnull ORDER BY attnum)
            = ARRAY['office_id:bigint:true', 'notice_kind:character varying(20):true',
                    'lead_days:smallint[]:false', 'changed_at:timestamp with time zone:true',
                    'changed_by_membership_id:bigint:true']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.contract_notice_timing') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM pg_attribute
    WHERE attrelid = to_regclass('public.contract_notice_timing') AND attnum > 0 AND NOT attisdropped
      AND (atthasdef OR attidentity <> '' OR attgenerated <> '')
)
AND (SELECT array_agg(found.definition ORDER BY found.definition COLLATE "C")
            = (SELECT array_agg(definition ORDER BY definition COLLATE "C") FROM (VALUES
                ('PRIMARY KEY (office_id, notice_kind)'),
                ('FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
                ('FOREIGN KEY (changed_by_membership_id, office_id) REFERENCES office_membership(id, office_id)'),
                ('CHECK (((notice_kind)::text = ANY ((ARRAY[''LEASE_EXPIRY''::character varying, ''INTERIM''::character varying, ''BALANCE''::character varying, ''MOVE_IN''::character varying])::text[])))'),
                ('CHECK ((((notice_kind)::text <> ''LEASE_EXPIRY''::text) OR (lead_days IS NULL)))'),
                ('CHECK (((lead_days IS NULL) OR ((cardinality(lead_days) <= 6) AND (array_position(lead_days, NULL::smallint) IS NULL) AND (1 <= ALL (lead_days)) AND (90 >= ALL (lead_days)))))')
            ) AS want(definition))
     FROM (SELECT regexp_replace(regexp_replace(pg_get_constraintdef(oid), '\((''[^'']*''::character varying)\)::text', '\1', 'g'),
    'ANY \(ARRAY\[([^]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g') AS definition
           FROM pg_constraint
           WHERE conrelid = to_regclass('public.contract_notice_timing') AND contype <> 'n') AS found)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('task', 'auto_completed_at', 'timestamp with time zone'),
        ('contract_status_history', 'change_origin', 'character varying(10)')
    ) AS want(relation, name, type)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attname = want.name
          AND NOT a.attisdropped AND NOT a.attnotnull AND NOT a.atthasdef
          AND format_type(a.atttypid, a.atttypmod) = want.type)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('task', ARRAY['source_type', 'auto_completed_at'], ARRAY[
            'task_check CHECK ((((source_type)::text <> ''MANUAL''::text) = (source_id IS NOT NULL)))',
            'task_source_type_check CHECK (((source_type)::text = ANY ((ARRAY[''MANUAL''::character varying, ''VISIT''::character varying, ''CONTRACT_BALANCE''::character varying, ''CONTRACT_MATURITY''::character varying, ''CONTRACT_INTERIM''::character varying, ''CONTRACT_MOVE_IN''::character varying])::text[])))']),
        ('contract_status_history', ARRAY['change_origin'], ARRAY[
            'ck_contract_status_history_change_origin CHECK (((change_origin)::text = ''AUTO''::text))'])
    ) AS want(relation, columns, definitions)
    WHERE (SELECT array_agg(c.conname::text || ' ' || CASE WHEN c.conname = 'task_check' THEN pg_get_constraintdef(c.oid)
                                ELSE regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), ' NOT VALID$', ''), '\((''[^'']*''::character varying)\)::text', '\1', 'g'),
    'ANY \(ARRAY\[([^]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g') END
                            ORDER BY c.conname::text COLLATE "C")
           FROM pg_constraint c
           WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.contype <> 'n'
             AND EXISTS (SELECT FROM pg_attribute a
                         WHERE a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
                           AND a.attname::text = ANY (want.columns)))
          IS DISTINCT FROM want.definitions
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('contract_notice_timing', 'sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE']),
        ('contract_notice_timing', 'sairo_operator_runtime', ARRAY['SELECT','DELETE']),
        ('task', 'sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE','DELETE']),
        ('task', 'sairo_operator_runtime', ARRAY['SELECT','INSERT','UPDATE','DELETE']),
        ('contract_status_history', 'sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE','DELETE']),
        ('contract_status_history', 'sairo_operator_runtime', ARRAY['SELECT','INSERT','UPDATE','DELETE'])
    ) AS want(relation, role_name, allowed)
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
      AND c.oid IN (to_regclass('public.contract_notice_timing'), to_regclass('public.task'),
                    to_regclass('public.contract_status_history'))
)
AND NOT EXISTS (
    SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) AS acl
    WHERE acl.grantee = 0
      AND a.attrelid IN (to_regclass('public.contract_notice_timing'), to_regclass('public.task'),
                         to_regclass('public.contract_status_history'))
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_contract_payment_transaction_schedule', 'CREATE INDEX ix_contract_payment_transaction_schedule ON public.contract_payment_transaction USING btree (schedule_id)'),
        ('ix_task_source', 'CREATE INDEX ix_task_source ON public.task USING btree (source_id, source_type) WHERE (source_id IS NOT NULL)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready AND i.indislive
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
