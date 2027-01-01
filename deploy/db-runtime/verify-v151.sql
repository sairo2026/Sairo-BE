-- split-migration: V151__add_work_calendar_and_personal_views.sql
-- split-steps: apply build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '151')
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) ORDER BY attnum)
           = ARRAY['membership_id:bigint', 'office_id:bigint', 'target_type:character varying(10)', 'target_id:bigint', 'viewed_at:timestamp with time zone']
           AND bool_and(attnotnull)
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.recent_record') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) ORDER BY attnum)
           = ARRAY['id:bigint', 'office_id:bigint', 'membership_id:bigint', 'view_key:character varying(60)', 'value:jsonb', 'updated_at:timestamp with time zone', 'version:bigint']
           AND bool_and(attnotnull)
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.view_preference') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid IN (to_regclass('public.recent_record'), to_regclass('public.view_preference'))
      AND NOT convalidated
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'recent_record', 'SELECT,INSERT,DELETE', 'viewed_at'),
        ('sairo_member_runtime', 'view_preference', 'SELECT,INSERT,DELETE', 'value,updated_at,version'),
        ('sairo_operator_runtime', 'recent_record', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'view_preference', 'SELECT,DELETE', '')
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
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.recent_record'),
        to_regclass('public.view_preference'), to_regclass('public.view_preference_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.view_preference_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.view_preference_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.view_preference_id_seq'), 'SELECT,UPDATE,USAGE')
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_contract_office_signed_date', 'CREATE INDEX ix_contract_office_signed_date ON public.contract USING btree (office_id, signed_date) WHERE ((signed_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
        ('ix_contract_office_balance_due', 'CREATE INDEX ix_contract_office_balance_due ON public.contract USING btree (office_id, balance_due_date) WHERE ((balance_due_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
        ('ix_contract_office_lease_start', 'CREATE INDEX ix_contract_office_lease_start ON public.contract USING btree (office_id, lease_start_date) WHERE ((lease_start_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
        ('ix_contract_office_lease_end', 'CREATE INDEX ix_contract_office_lease_end ON public.contract USING btree (office_id, lease_end_date) WHERE ((lease_end_date IS NOT NULL) AND (duplicate_excluded_at IS NULL))'),
        ('ix_contract_payment_schedule_date', 'CREATE INDEX ix_contract_payment_schedule_date ON public.contract_payment_schedule USING btree (scheduled_date) INCLUDE (contract_id) WHERE (scheduled_date IS NOT NULL)'),
        ('ix_contract_fee_due', 'CREATE INDEX ix_contract_fee_due ON public.contract_fee USING btree (due_at) INCLUDE (contract_id) WHERE (due_at IS NOT NULL)'),
        ('ix_contract_fee_transaction_fee', 'CREATE INDEX ix_contract_fee_transaction_fee ON public.contract_fee_transaction USING btree (fee_id)'),
        ('ix_contract_payment_transaction_schedule', 'CREATE INDEX ix_contract_payment_transaction_schedule ON public.contract_payment_transaction USING btree (schedule_id)'),
        ('ix_visit_schedule_item_coordination', 'CREATE INDEX ix_visit_schedule_item_coordination ON public.visit_schedule_item USING btree (coordination_id, id)'),
        ('ix_customer_office_manager_updated', 'CREATE INDEX ix_customer_office_manager_updated ON public.customer USING btree (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
        ('ix_customer_office_manager_archived', 'CREATE INDEX ix_customer_office_manager_archived ON public.customer USING btree (office_id, managing_membership_id, updated_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)'),
        ('ix_recent_record_member_viewed', 'CREATE INDEX ix_recent_record_member_viewed ON public.recent_record USING btree (membership_id, viewed_at DESC)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
