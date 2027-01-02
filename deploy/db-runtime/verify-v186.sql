-- split-migration: V186__add_quick_record_and_inquiry.sql
-- split-steps: apply
-- split-rollback: yes
SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '186')
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN '' ELSE '?' END
                        || CASE a.attidentity WHEN 'a' THEN ' identity' WHEN 'd' THEN ' identity by default' ELSE '' END
                        || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attnum)
           = ARRAY['office_id:bigint', 'data_source:character varying(100)', 'processing_basis:character varying(30)', 'data_purpose:character varying(200)', 'retention_months:integer', 'updated_by_membership_id:bigint', 'updated_at:timestamp with time zone', 'version:bigint default 1']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.office_customer_intake_default') AND a.attnum > 0 AND NOT a.attisdropped)
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN '' ELSE '?' END
                        || CASE a.attidentity WHEN 'a' THEN ' identity' WHEN 'd' THEN ' identity by default' ELSE '' END
                        || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attnum)
           = ARRAY['id:bigint identity', 'office_id:bigint', 'customer_id:bigint?', 'property_id:bigint?', 'created_by_membership_id:bigint', 'created_at:timestamp with time zone', 'completed_by_membership_id:bigint?', 'completed_at:timestamp with time zone?']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.quick_record') AND a.attnum > 0 AND NOT a.attisdropped)
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN '' ELSE '?' END
                        || CASE a.attidentity WHEN 'a' THEN ' identity' WHEN 'd' THEN ' identity by default' ELSE '' END
                        || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attnum)
           = ARRAY['id:bigint identity', 'office_id:bigint', 'customer_id:bigint', 'role:character varying(10)', 'title:character varying(100)?', 'demand_condition_id:bigint?', 'property_id:bigint?', 'status:character varying(12)', 'status_note:character varying(200)?', 'visit_method:character varying(20)?', 'status_changed_at:timestamp with time zone', 'created_by_membership_id:bigint', 'created_at:timestamp with time zone', 'updated_at:timestamp with time zone', 'version:bigint default 1']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.customer_inquiry') AND a.attnum > 0 AND NOT a.attisdropped)
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN '' ELSE '?' END
                        || CASE a.attidentity WHEN 'a' THEN ' identity' WHEN 'd' THEN ' identity by default' ELSE '' END
                        || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attnum)
           = ARRAY['id:bigint identity', 'inquiry_id:bigint', 'from_status:character varying(12)', 'to_status:character varying(12)', 'actor_membership_id:bigint', 'created_at:timestamp with time zone']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.customer_inquiry_event') AND a.attnum > 0 AND NOT a.attisdropped)
AND (SELECT array_agg(a.attname::text || ':' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN '' ELSE '?' END
                        || CASE a.attidentity WHEN 'a' THEN ' identity' WHEN 'd' THEN ' identity by default' ELSE '' END
                        || coalesce(' default ' || pg_get_expr(d.adbin, d.adrelid), '') ORDER BY a.attnum)
           = ARRAY['customer_id:bigint', 'office_id:bigint', 'windows:jsonb', 'note:character varying(100)?', 'updated_at:timestamp with time zone', 'version:bigint default 1']
     FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
     WHERE a.attrelid = to_regclass('public.customer_contact_hours') AND a.attnum > 0 AND NOT a.attisdropped)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('office_customer_intake_default', 'PRIMARY KEY (office_id)'),
        ('office_customer_intake_default', 'FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
        ('office_customer_intake_default', 'FOREIGN KEY (updated_by_membership_id, office_id) REFERENCES office_membership(id, office_id)'),
        ('office_customer_intake_default', 'CHECK (((processing_basis)::text = ANY ((ARRAY[''CONSENT''::character varying, ''CONTRACT_PERFORMANCE''::character varying, ''LEGAL_OBLIGATION''::character varying, ''LEGITIMATE_INTEREST''::character varying, ''OTHER_LAW''::character varying])::text[])))'),
        ('office_customer_intake_default', 'CHECK (((retention_months >= 1) AND (retention_months <= 120)))'),
        ('quick_record', 'PRIMARY KEY (id)'),
        ('quick_record', 'UNIQUE (customer_id)'),
        ('quick_record', 'UNIQUE (property_id)'),
        ('quick_record', 'FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
        ('quick_record', 'FOREIGN KEY (customer_id, office_id) REFERENCES customer(id, office_id) ON DELETE CASCADE'),
        ('quick_record', 'FOREIGN KEY (property_id, office_id) REFERENCES property(id, office_id) ON DELETE CASCADE'),
        ('quick_record', 'FOREIGN KEY (created_by_membership_id, office_id) REFERENCES office_membership(id, office_id)'),
        ('quick_record', 'FOREIGN KEY (completed_by_membership_id, office_id) REFERENCES office_membership(id, office_id)'),
        ('quick_record', 'CHECK ((num_nonnulls(customer_id, property_id) = 1))'),
        ('quick_record', 'CHECK (((completed_at IS NULL) = (completed_by_membership_id IS NULL)))'),
        ('customer_inquiry', 'PRIMARY KEY (id)'),
        ('customer_inquiry', 'FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
        ('customer_inquiry', 'FOREIGN KEY (customer_id, office_id) REFERENCES customer(id, office_id)'),
        ('customer_inquiry', 'FOREIGN KEY (demand_condition_id) REFERENCES customer_demand_condition(id) ON DELETE SET NULL'),
        ('customer_inquiry', 'FOREIGN KEY (property_id, office_id) REFERENCES property(id, office_id)'),
        ('customer_inquiry', 'FOREIGN KEY (created_by_membership_id, office_id) REFERENCES office_membership(id, office_id)'),
        ('customer_inquiry', 'CHECK (((role)::text = ANY ((ARRAY[''DEMAND''::character varying, ''OWNER''::character varying, ''OCCUPANT''::character varying])::text[])))'),
        ('customer_inquiry', 'CHECK (((status)::text = ANY ((ARRAY[''INQUIRY''::character varying, ''CONTACTED''::character varying, ''RECOMMENDED''::character varying, ''VISITED''::character varying, ''CONTRACTED''::character varying, ''ON_HOLD''::character varying, ''FAILED''::character varying])::text[])))'),
        ('customer_inquiry', 'CHECK (((visit_method)::text = ANY ((ARRAY[''CONTACT_FIRST''::character varying, ''OCCUPANT_PRESENT''::character varying, ''STAFF_ACCOMPANIED''::character varying, ''ANYTIME''::character varying])::text[])))'),
        ('customer_inquiry', 'CHECK ((((role)::text = ''DEMAND''::text) OR (demand_condition_id IS NULL)))'),
        ('customer_inquiry_event', 'PRIMARY KEY (id)'),
        ('customer_inquiry_event', 'FOREIGN KEY (inquiry_id) REFERENCES customer_inquiry(id) ON DELETE CASCADE'),
        ('customer_inquiry_event', 'FOREIGN KEY (actor_membership_id) REFERENCES office_membership(id)'),
        ('customer_contact_hours', 'PRIMARY KEY (customer_id)'),
        ('customer_contact_hours', 'FOREIGN KEY (office_id) REFERENCES office(id) ON DELETE CASCADE'),
        ('customer_contact_hours', 'FOREIGN KEY (customer_id, office_id) REFERENCES customer(id, office_id) ON DELETE CASCADE'),
        ('customer_contact_hours', 'CHECK ((jsonb_typeof(windows) = ''array''::text))')
    ) AS want(relation, definition)
    FULL JOIN (
        SELECT c.conrelid::regclass::text AS relation, regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\((''[^'']*''::character varying)\)::text', '\1', 'g'),
    'ANY \(ARRAY\[([^]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g') AS definition
        FROM pg_constraint c
        WHERE c.conrelid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours'))
          AND c.contype IN ('p', 'u', 'f', 'c', 'x') AND c.convalidated
    ) AS found USING (relation, definition)
    WHERE want.relation IS NULL OR found.relation IS NULL
)
AND NOT EXISTS (
    SELECT FROM pg_constraint c
    WHERE c.conrelid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours')) AND NOT c.convalidated
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'office_customer_intake_default', 'SELECT,INSERT', 'data_source,processing_basis,data_purpose,retention_months,updated_by_membership_id,updated_at,version'),
        ('sairo_member_runtime', 'quick_record', 'SELECT,INSERT', 'customer_id,completed_by_membership_id,completed_at'),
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
      AND c.oid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours'), to_regclass('public.quick_record_id_seq'), to_regclass('public.customer_inquiry_id_seq'), to_regclass('public.customer_inquiry_event_id_seq'))
)
AND NOT EXISTS (
    SELECT FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) AS acl
    WHERE (acl.grantee = 0 OR acl.is_grantable) AND a.attrelid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours'))
)
AND EXISTS (
    SELECT FROM pg_sequence s
    WHERE s.seqrelid = to_regclass('public.quick_record_id_seq') AND s.seqtypid = 'bigint'::regtype
      AND s.seqstart = 1 AND s.seqincrement = 1 AND s.seqmin = 1 AND s.seqmax = 9223372036854775807
      AND NOT s.seqcycle
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.quick_record_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.quick_record_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.quick_record_id_seq'), 'SELECT,UPDATE,USAGE')
AND EXISTS (
    SELECT FROM pg_sequence s
    WHERE s.seqrelid = to_regclass('public.customer_inquiry_id_seq') AND s.seqtypid = 'bigint'::regtype
      AND s.seqstart = 1 AND s.seqincrement = 1 AND s.seqmin = 1 AND s.seqmax = 9223372036854775807
      AND NOT s.seqcycle
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.customer_inquiry_id_seq'), 'SELECT,UPDATE,USAGE')
AND EXISTS (
    SELECT FROM pg_sequence s
    WHERE s.seqrelid = to_regclass('public.customer_inquiry_event_id_seq') AND s.seqtypid = 'bigint'::regtype
      AND s.seqstart = 1 AND s.seqincrement = 1 AND s.seqmin = 1 AND s.seqmax = 9223372036854775807
      AND NOT s.seqcycle
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_event_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.customer_inquiry_event_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.customer_inquiry_event_id_seq'), 'SELECT,UPDATE,USAGE')
AND NOT EXISTS (
    SELECT FROM pg_index i
    WHERE i.indrelid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours')) AND NOT (i.indisvalid AND i.indisready)
)
AND (SELECT array_agg(pg_get_indexdef(i.indexrelid) ORDER BY pg_get_indexdef(i.indexrelid) COLLATE "C") FROM pg_index i
     WHERE i.indrelid IN (to_regclass('public.office_customer_intake_default'), to_regclass('public.quick_record'), to_regclass('public.customer_inquiry'), to_regclass('public.customer_inquiry_event'), to_regclass('public.customer_contact_hours'))) = ARRAY[
    'CREATE INDEX ix_customer_inquiry_condition ON public.customer_inquiry USING btree (demand_condition_id) WHERE (demand_condition_id IS NOT NULL)',
    'CREATE INDEX ix_customer_inquiry_customer ON public.customer_inquiry USING btree (customer_id, updated_at DESC, id DESC)',
    'CREATE INDEX ix_customer_inquiry_event_inquiry ON public.customer_inquiry_event USING btree (inquiry_id, id DESC)',
    'CREATE INDEX ix_customer_inquiry_property ON public.customer_inquiry USING btree (property_id) WHERE (property_id IS NOT NULL)',
    'CREATE INDEX ix_quick_record_open ON public.quick_record USING btree (office_id, id DESC) INCLUDE (created_at) WHERE (completed_at IS NULL)',
    'CREATE UNIQUE INDEX customer_contact_hours_pkey ON public.customer_contact_hours USING btree (customer_id)',
    'CREATE UNIQUE INDEX customer_inquiry_event_pkey ON public.customer_inquiry_event USING btree (id)',
    'CREATE UNIQUE INDEX customer_inquiry_pkey ON public.customer_inquiry USING btree (id)',
    'CREATE UNIQUE INDEX office_customer_intake_default_pkey ON public.office_customer_intake_default USING btree (office_id)',
    'CREATE UNIQUE INDEX quick_record_customer_id_key ON public.quick_record USING btree (customer_id)',
    'CREATE UNIQUE INDEX quick_record_pkey ON public.quick_record USING btree (id)',
    'CREATE UNIQUE INDEX quick_record_property_id_key ON public.quick_record USING btree (property_id)'
];
