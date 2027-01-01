-- split-migration: V161__add_office_business_contact_phone.sql
-- split-steps: build
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (
    SELECT FROM public.flyway_schema_history
    WHERE success AND script = 'V161__add_office_business_contact_phone.sql'
)
AND EXISTS (
    SELECT FROM pg_attribute
    WHERE attrelid = to_regclass('public.office') AND attname = 'business_contact_phone'
      AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef
      AND attidentity = '' AND attgenerated = '' AND attacl IS NULL
      AND format_type(atttypid, atttypmod) = 'character varying(30)'
)
AND NOT EXISTS (
    SELECT FROM (VALUES
            ('ix_task_related_property', 'public.task', 'CREATE INDEX ix_task_related_property ON public.task USING btree (related_property_id) WHERE (related_property_id IS NOT NULL)'),
            ('ix_visit_contact_record_office_property', 'public.visit_contact_record', 'CREATE INDEX ix_visit_contact_record_office_property ON public.visit_contact_record USING btree (office_id, property_id) WHERE (property_id IS NOT NULL)'),
            ('ix_contract_property', 'public.contract', 'CREATE INDEX ix_contract_property ON public.contract USING btree (property_id)'),
            ('ix_customer_property_interest_property', 'public.customer_property_interest', 'CREATE INDEX ix_customer_property_interest_property ON public.customer_property_interest USING btree (property_id)'),
            ('ix_property_access_approval_property', 'public.property_access_approval', 'CREATE INDEX ix_property_access_approval_property ON public.property_access_approval USING btree (property_id)'),
            ('ix_visit_property_apply_grant_property', 'public.visit_property_apply_grant', 'CREATE INDEX ix_visit_property_apply_grant_property ON public.visit_property_apply_grant USING btree (property_id)')
    ) AS want(name, relation, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name)
          AND i.indrelid = to_regclass(want.relation)
          AND i.indisvalid AND i.indisready AND i.indislive
          AND pg_get_indexdef(i.indexrelid) = want.definition)
)
AND NOT EXISTS (
    SELECT FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
    WHERE c.conrelid = to_regclass('public.office') AND a.attname = 'business_contact_phone'
)
AND NOT EXISTS (
    SELECT FROM pg_index i
    JOIN pg_depend d ON d.classid = 'pg_class'::regclass AND d.objid = i.indexrelid
      AND d.refclassid = 'pg_class'::regclass AND d.refobjid = i.indrelid
    JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = d.refobjsubid
    WHERE i.indrelid = to_regclass('public.office') AND a.attname = 'business_contact_phone'
)
AND NOT EXISTS (
    SELECT FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS runtime(role_name)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(runtime.role_name, to_regclass('public.office'), privilege)
              IS DISTINCT FROM (privilege IN ('SELECT','INSERT','UPDATE','DELETE'))
       OR has_table_privilege(runtime.role_name, to_regclass('public.office'), privilege || ' WITH GRANT OPTION')
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE c.oid = to_regclass('public.office') AND acl.grantee = 0
)
AND EXISTS (
    SELECT FROM pg_constraint
    WHERE conrelid = to_regclass('public.notification') AND contype = 'c'
      AND conname = 'notification_notification_type_check' AND convalidated
      AND position('MEMBERSHIP_RESULT' in pg_get_constraintdef(oid)) > 0
);
