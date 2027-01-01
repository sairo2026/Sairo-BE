-- split-migration: V152__add_quick_record_and_inquiry.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '152')
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['office_id:bigint', 'data_source:character varying(100)', 'processing_basis:character varying(30)', 'data_purpose:character varying(200)', 'retention_months:integer', 'updated_by_membership_id:bigint', 'updated_at:timestamp with time zone', 'version:bigint']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.office_customer_intake_default') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['id:bigint', 'office_id:bigint', 'customer_id:bigint?', 'property_id:bigint?', 'created_by_membership_id:bigint', 'created_at:timestamp with time zone', 'completed_by_membership_id:bigint?', 'completed_at:timestamp with time zone?']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.quick_record') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['id:bigint', 'office_id:bigint', 'customer_id:bigint', 'role:character varying(10)', 'title:character varying(100)?', 'demand_condition_id:bigint?', 'property_id:bigint?', 'status:character varying(12)', 'status_note:character varying(200)?', 'visit_method:character varying(20)?', 'status_changed_at:timestamp with time zone', 'created_by_membership_id:bigint', 'created_at:timestamp with time zone', 'updated_at:timestamp with time zone', 'version:bigint']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.customer_inquiry') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['id:bigint', 'inquiry_id:bigint', 'from_status:character varying(12)', 'to_status:character varying(12)', 'actor_membership_id:bigint', 'created_at:timestamp with time zone']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.customer_inquiry_event') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) || CASE WHEN attnotnull THEN '' ELSE '?' END ORDER BY attnum)
           = ARRAY['customer_id:bigint', 'office_id:bigint', 'windows:jsonb', 'note:character varying(100)?', 'updated_at:timestamp with time zone', 'version:bigint']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.customer_contact_hours') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM pg_constraint WHERE conrelid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours')) AND NOT convalidated
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'office_customer_intake_default', 'SELECT,INSERT', 'data_source,processing_basis,data_purpose,retention_months,updated_by_membership_id,updated_at,version'),
        ('sairo_member_runtime', 'quick_record', 'SELECT,INSERT', 'completed_by_membership_id,completed_at'),
        ('sairo_member_runtime', 'customer_inquiry', 'SELECT,INSERT', 'title,demand_condition_id,property_id,status,status_note,visit_method,status_changed_at,updated_at,version'),
        ('sairo_member_runtime', 'customer_inquiry_event', 'SELECT,INSERT', ''),
        ('sairo_member_runtime', 'customer_contact_hours', 'SELECT,INSERT', 'windows,note,updated_at,version'),
        ('sairo_operator_runtime', 'office_customer_intake_default', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'quick_record', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'customer_inquiry', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'customer_inquiry_event', 'SELECT,DELETE', ''),
        ('sairo_operator_runtime', 'customer_contact_hours', 'SELECT,DELETE', '')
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
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours'), to_regclass('public.quick_record_id_seq'), to_regclass('public.customer_inquiry_id_seq'), to_regclass('public.customer_inquiry_event_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.quick_record_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.quick_record_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.quick_record_id_seq'), 'SELECT,UPDATE,USAGE')
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.customer_inquiry_id_seq'), 'SELECT,UPDATE,USAGE')
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_event_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_event_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.customer_inquiry_event_id_seq'), 'SELECT,UPDATE,USAGE')
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_quick_record_open', 'CREATE INDEX ix_quick_record_open ON public.quick_record USING btree (office_id, id DESC) INCLUDE (created_at) WHERE (completed_at IS NULL)'),
        ('ix_customer_inquiry_customer', 'CREATE INDEX ix_customer_inquiry_customer ON public.customer_inquiry USING btree (customer_id, updated_at DESC, id DESC)'),
        ('ix_customer_inquiry_condition', 'CREATE INDEX ix_customer_inquiry_condition ON public.customer_inquiry USING btree (demand_condition_id) WHERE (demand_condition_id IS NOT NULL)'),
        ('ix_customer_inquiry_property', 'CREATE INDEX ix_customer_inquiry_property ON public.customer_inquiry USING btree (property_id) WHERE (property_id IS NOT NULL)'),
        ('ix_customer_inquiry_event_inquiry', 'CREATE INDEX ix_customer_inquiry_event_inquiry ON public.customer_inquiry_event USING btree (inquiry_id, id DESC)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
);
