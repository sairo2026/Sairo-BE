-- split-migration: V189__add_work_handover_and_open_task.sql
-- split-steps: apply build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '189')
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['id:bigint', 'office_id:bigint', 'from_membership_id:bigint', 'from_role:character varying(10)', 'to_membership_id:bigint', 'return_on:date', 'status:character varying(10)', 'total_count:integer', 'remaining_count:integer', 'returned_count:integer', 'next_return_at:timestamp with time zone?', 'return_attempts:smallint', 'stop_reason:character varying(20)?', 'created_by_membership_id:bigint', 'created_at:timestamp with time zone', 'closed_at:timestamp with time zone?']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.work_delegation') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['delegation_id:bigint', 'target_type:character varying(10)', 'target_id:bigint', 'event_id:bigint', 'closed_at:timestamp with time zone?']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.work_delegation_item') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['task_id:bigint', 'office_id:bigint', 'opened_by_membership_id:bigint', 'opened_at:timestamp with time zone', 'claimed_by_membership_id:bigint?', 'claimed_at:timestamp with time zone?', 'last_event_id:bigint']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.open_task') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM pg_constraint WHERE conrelid IN (to_regclass('public.work_delegation'), to_regclass('public.work_delegation_item'), to_regclass('public.open_task')) AND NOT convalidated
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'work_delegation', 'SELECT,INSERT,DELETE', 'return_on,status,total_count,remaining_count,returned_count,next_return_at,return_attempts,stop_reason,closed_at'),
        ('sairo_member_runtime', 'work_delegation_item', 'SELECT,INSERT', 'event_id,closed_at'),
        ('sairo_member_runtime', 'open_task', 'SELECT,INSERT,DELETE', 'opened_by_membership_id,opened_at,claimed_by_membership_id,claimed_at,last_event_id'),
        ('sairo_operator_runtime', 'work_delegation', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'work_delegation_item', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'open_task', 'SELECT,DELETE', '')
    ) AS want(role_name, relation, allowed, update_columns)
    WHERE EXISTS (
        SELECT FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) AS privilege
        WHERE has_table_privilege(want.role_name, 'public.' || want.relation, privilege)
              IS DISTINCT FROM (privilege = ANY (string_to_array(want.allowed, ','))))
       OR EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege(want.role_name, a.attrelid, a.attnum, 'UPDATE')
              IS DISTINCT FROM (a.attname = ANY (string_to_array(want.update_columns, ','))))
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.work_delegation'), to_regclass('public.work_delegation_item'), to_regclass('public.open_task'), to_regclass('public.work_delegation_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_delegation_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_delegation_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.work_delegation_id_seq'), 'SELECT,UPDATE,USAGE')
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.work_assignment_event')
      AND conname = 'work_assignment_event_target_type_check'
      AND convalidated AND pg_get_constraintdef(oid) LIKE '%CONTRACT%' AND pg_get_constraintdef(oid) LIKE '%VISIT%'
)
AND (SELECT count(*) FROM pg_constraint
     WHERE contype = 'f' AND confdeltype = 'c'
       AND conrelid IN (to_regclass('public.work_delegation'), to_regclass('public.work_delegation_item'), to_regclass('public.open_task'))) = 9
AND NOT EXISTS (
    SELECT FROM pg_trigger
    WHERE NOT tgisinternal
      AND tgrelid IN (to_regclass('public.work_delegation'), to_regclass('public.work_delegation_item'), to_regclass('public.open_task'))
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_work_delegation_office_status', 'CREATE INDEX ix_work_delegation_office_status ON public.work_delegation USING btree (office_id, status, id DESC)'),
        ('ix_work_delegation_due', 'CREATE INDEX ix_work_delegation_due ON public.work_delegation USING btree (next_return_at, id) WHERE (next_return_at IS NOT NULL)'),
        ('ix_work_delegation_item_open', 'CREATE INDEX ix_work_delegation_item_open ON public.work_delegation_item USING btree (delegation_id, target_type, target_id) WHERE (closed_at IS NULL)'),
        ('ix_open_task_office_waiting', 'CREATE INDEX ix_open_task_office_waiting ON public.open_task USING btree (office_id, task_id DESC) WHERE (claimed_by_membership_id IS NULL)'),
        ('ix_contract_office_manager_open', 'CREATE INDEX ix_contract_office_manager_open ON public.contract USING btree (office_id, managing_membership_id, id DESC) WHERE ((contract_status)::text = ANY ((ARRAY[''DRAFT''::character varying, ''SIGNED''::character varying])::text[]))'),
        ('ix_property_office_manager_updated', 'CREATE INDEX ix_property_office_manager_updated ON public.property USING btree (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE (deleted_at IS NULL)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
