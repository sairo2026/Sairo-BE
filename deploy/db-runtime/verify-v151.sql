-- split-migration: V151__add_work_calendar_and_personal_views.sql
-- split-steps: apply build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '151')
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN '' ELSE '?' END
                        || CASE a.attidentity WHEN 'a' THEN ' identity' WHEN 'd' THEN ' identity by default' ELSE '' END
                        || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attnum)
           = ARRAY['membership_id:bigint', 'office_id:bigint', 'target_type:character varying(10)', 'target_id:bigint', 'viewed_at:timestamp with time zone']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.recent_record') AND a.attnum > 0 AND NOT a.attisdropped)
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN '' ELSE '?' END
                        || CASE a.attidentity WHEN 'a' THEN ' identity' WHEN 'd' THEN ' identity by default' ELSE '' END
                        || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attnum)
           = ARRAY['id:bigint identity', 'office_id:bigint', 'membership_id:bigint', 'view_key:character varying(60)', 'value:jsonb', 'updated_at:timestamp with time zone', 'version:bigint default 1']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.view_preference') AND a.attnum > 0 AND NOT a.attisdropped)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('recent_record', 'FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
        ('recent_record', 'CHECK (((target_type)::text = ANY ((ARRAY[''CUSTOMER''::character varying, ''PROPERTY''::character varying, ''CONTRACT''::character varying, ''VISIT''::character varying])::text[])))'),
        ('recent_record', 'PRIMARY KEY (membership_id, target_type, target_id)'),
        ('recent_record', 'FOREIGN KEY (membership_id, office_id) REFERENCES office_membership(id, office_id)'),
        ('view_preference', 'PRIMARY KEY (id)'),
        ('view_preference', 'FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
        ('view_preference', 'CHECK ((pg_column_size(value) <= 65536))'),
        ('view_preference', 'UNIQUE (membership_id, view_key)'),
        ('view_preference', 'FOREIGN KEY (membership_id, office_id) REFERENCES office_membership(id, office_id)')
    ) AS want(relation, definition)
    FULL JOIN (
        SELECT c.conrelid::regclass::text AS relation, regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\((''[^'']*''::character varying)\)::text', '\1', 'g'),
    'ANY \(ARRAY\[([^]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g') AS definition
        FROM pg_constraint c
        WHERE c.conrelid IN (to_regclass('public.recent_record'), to_regclass('public.view_preference'))
          AND c.contype IN ('p', 'u', 'f', 'c', 'x') AND c.convalidated
    ) AS found USING (relation, definition)
    WHERE want.relation IS NULL OR found.relation IS NULL
)
AND NOT EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid IN (to_regclass('public.recent_record'), to_regclass('public.view_preference')) AND NOT c.convalidated
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'recent_record', 'SELECT,INSERT,DELETE', 'viewed_at'),
        ('sairo_member_runtime', 'view_preference', 'SELECT,INSERT,DELETE', 'value,updated_at,version'),
        ('sairo_operator_runtime', 'recent_record', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'view_preference', 'SELECT,DELETE', '')
    ) AS want(role_name, relation, allowed, update_columns)
    WHERE EXISTS (
        SELECT FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN']) AS privilege
        WHERE has_table_privilege(want.role_name, 'public.' || want.relation, privilege)
              IS DISTINCT FROM (privilege = ANY (string_to_array(want.allowed, ','))))
       OR EXISTS (
        SELECT FROM pg_attribute a
        CROSS JOIN unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'REFERENCES']) AS privilege
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege(want.role_name, a.attrelid, a.attnum, privilege)
              IS DISTINCT FROM (privilege = ANY (string_to_array(want.allowed, ','))
                  OR (privilege = 'UPDATE' AND a.attname = ANY (string_to_array(want.update_columns, ',')))))
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE (acl.grantee = 0 OR (acl.is_grantable AND acl.grantee <> c.relowner))
      AND c.oid IN (to_regclass('public.recent_record'), to_regclass('public.view_preference'), to_regclass('public.view_preference_id_seq'))
)
AND NOT EXISTS (
    SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) AS acl
    WHERE (acl.grantee = 0 OR acl.is_grantable) AND a.attrelid IN (to_regclass('public.recent_record'), to_regclass('public.view_preference'))
)
AND EXISTS (
    SELECT FROM pg_sequence s
    WHERE s.seqrelid = to_regclass('public.view_preference_id_seq') AND s.seqtypid = 'bigint'::regtype
      AND s.seqstart = 1 AND s.seqincrement = 1 AND s.seqmin = 1 AND s.seqmax = 9223372036854775807
      AND NOT s.seqcycle
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.view_preference_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.view_preference_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.view_preference_id_seq'), 'SELECT,UPDATE,USAGE')
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('public.sairo_recent_record_cleanup()', 'BEGIN DELETE FROM public.recent_record r USING old_rows o WHERE r.target_type = TG_ARGV[0] AND r.target_id = o.id AND r.office_id = o.office_id; RETURN NULL; END;'),
        ('public.sairo_recent_record_merge_cleanup()', 'BEGIN DELETE FROM public.recent_record r USING new_rows n WHERE r.target_type = ''CUSTOMER'' AND r.target_id = n.merged_customer_id AND r.office_id = n.office_id; RETURN NULL; END;')
    ) AS want(name, body)
    WHERE NOT EXISTS (
        SELECT FROM pg_proc p
        WHERE p.oid = to_regprocedure(want.name) AND p.prosecdef AND p.provolatile = 'v' AND p.proacl IS NOT NULL
          AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
          AND btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g')) = want.body
          AND NOT EXISTS (SELECT FROM aclexplode(p.proacl) AS acl WHERE acl.grantee = 0)
          AND NOT has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')
          AND NOT has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')
          AND has_schema_privilege(p.proowner, 'public', 'USAGE')
          AND has_table_privilege(p.proowner, to_regclass('public.recent_record'), 'SELECT')
          AND has_table_privilege(p.proowner, to_regclass('public.recent_record'), 'DELETE'))
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('CREATE TRIGGER customer_recent_record_cleanup AFTER DELETE ON public.customer REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION sairo_recent_record_cleanup(''CUSTOMER'')'),
        ('CREATE TRIGGER property_recent_record_cleanup AFTER DELETE ON public.property REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION sairo_recent_record_cleanup(''PROPERTY'')'),
        ('CREATE TRIGGER contract_recent_record_cleanup AFTER DELETE ON public.contract REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION sairo_recent_record_cleanup(''CONTRACT'')'),
        ('CREATE TRIGGER visit_coordination_recent_record_cleanup AFTER DELETE ON public.visit_coordination REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION sairo_recent_record_cleanup(''VISIT'')'),
        ('CREATE TRIGGER customer_merge_log_recent_record_cleanup AFTER INSERT ON public.customer_merge_log REFERENCING NEW TABLE AS new_rows FOR EACH STATEMENT EXECUTE FUNCTION sairo_recent_record_merge_cleanup()')
    ) AS want(definition)
    FULL JOIN (
        SELECT pg_get_triggerdef(t.oid) AS definition, t.tgenabled FROM pg_trigger t
        WHERE t.tgfoid IN (to_regprocedure('public.sairo_recent_record_cleanup()'), to_regprocedure('public.sairo_recent_record_merge_cleanup()'))
    ) AS have ON have.definition = want.definition
    WHERE want.definition IS NULL OR have.definition IS NULL OR have.tgenabled <> 'O'
)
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
        ('ix_customer_office_manager_created', 'CREATE INDEX ix_customer_office_manager_created ON public.customer USING btree (office_id, managing_membership_id, created_at DESC, id DESC) WHERE (deleted_at IS NULL)'),
        ('ix_customer_office_manager_created_archived', 'CREATE INDEX ix_customer_office_manager_created_archived ON public.customer USING btree (office_id, managing_membership_id, created_at DESC, id DESC) WHERE (deleted_at IS NOT NULL)'),
        ('ix_visit_schedule_item_office_start_scheduled', 'CREATE INDEX ix_visit_schedule_item_office_start_scheduled ON public.visit_schedule_item USING btree (office_id, scheduled_start_at, id) INCLUDE (coordination_id) WHERE ((result)::text = ''SCHEDULED''::text)'),
        ('ix_visit_request_office_pending', 'CREATE INDEX ix_visit_request_office_pending ON public.visit_request USING btree (applicant_office_id, submitted_at, id) WHERE ((status)::text = ''PENDING''::text)'),
        ('ix_visit_coordination_manager_status', 'CREATE INDEX ix_visit_coordination_manager_status ON public.visit_coordination USING btree (office_id, manager_membership_id, status, created_at, id)'),
        ('ix_recent_record_target', 'CREATE INDEX ix_recent_record_target ON public.recent_record USING btree (target_type, target_id)'),
        ('ix_recent_record_member_viewed', 'CREATE INDEX ix_recent_record_member_viewed ON public.recent_record USING btree (membership_id, viewed_at DESC)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
)
AND (SELECT array_agg(pg_get_indexdef(i.indexrelid) ORDER BY pg_get_indexdef(i.indexrelid) COLLATE "C") FROM pg_index i
     WHERE i.indrelid IN (to_regclass('public.recent_record'), to_regclass('public.view_preference'))) = ARRAY[
    'CREATE INDEX ix_recent_record_member_viewed ON public.recent_record USING btree (membership_id, viewed_at DESC)',
    'CREATE INDEX ix_recent_record_target ON public.recent_record USING btree (target_type, target_id)',
    'CREATE UNIQUE INDEX recent_record_pkey ON public.recent_record USING btree (membership_id, target_type, target_id)',
    'CREATE UNIQUE INDEX view_preference_membership_id_view_key_key ON public.view_preference USING btree (membership_id, view_key)',
    'CREATE UNIQUE INDEX view_preference_pkey ON public.view_preference USING btree (id)'
];
