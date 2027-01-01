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
AND (SELECT count(*) FILTER (WHERE contype = 'p') = 1 AND count(*) FILTER (WHERE contype = 'f') = 2
            AND count(*) FILTER (WHERE contype = 'c') = 3 AND bool_and(convalidated)
     FROM pg_constraint
     WHERE conrelid = to_regclass('public.contract_notice_timing') AND contype IN ('p', 'f', 'c'))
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
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.task') AND conname = 'task_source_type_check' AND contype = 'c'
      AND position('CONTRACT_INTERIM' IN pg_get_constraintdef(oid)) > 0
      AND position('CONTRACT_MOVE_IN' IN pg_get_constraintdef(oid)) > 0
)
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.contract_status_history')
      AND conname = 'ck_contract_status_history_change_origin' AND contype = 'c'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['SELECT','INSERT','UPDATE']),
        ('sairo_operator_runtime', ARRAY['SELECT'])
    ) AS want(role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.contract_notice_timing'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.contract_notice_timing'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed)) ELSE false END
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid = to_regclass('public.contract_notice_timing')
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
