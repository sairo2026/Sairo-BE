-- split-migration: V171__add_property_activation.sql
-- split-steps: apply
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '171')
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod)
                      || CASE WHEN attnotnull THEN '' ELSE ':null' END
                      || CASE WHEN atthasdef THEN ':default' ELSE '' END
                      || CASE WHEN attidentity = '' THEN '' ELSE ':identity-' || attidentity::text END ORDER BY attnum)
           = ARRAY['id:bigint:identity-a', 'office_id:bigint', 'kind:character varying(10)',
                   'status:character varying(10)', 'scope:character varying(20)', 'session_id:bigint:null',
                   'batch_id:bigint:null', 'filter:jsonb:null', 'source_activation_id:bigint:null',
                   'managing_membership_id:bigint:null', 'after_import:boolean:default', 'files_listed:boolean:default',
                   'created_by_membership_id:bigint', 'total_count:integer:null', 'after_target_id:bigint:default',
                   'succeeded_count:integer:default', 'unchanged_count:integer:default', 'failed_count:integer:default',
                   'reason_counts:jsonb:default', 'stop_reason:character varying(40):null', 'waiting_since:timestamp with time zone:null',
                   'created_at:timestamp with time zone', 'started_at:timestamp with time zone:null', 'finished_at:timestamp with time zone:null',
                   'updated_at:timestamp with time zone']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.property_activation') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod)
                      || CASE WHEN attnotnull THEN '' ELSE ':null' END
                      || CASE WHEN atthasdef THEN ':default' ELSE '' END
                      || CASE WHEN attidentity = '' THEN '' ELSE ':identity-' || attidentity::text END ORDER BY attnum)
           = ARRAY['activation_id:bigint', 'batch_id:bigint', 'status:character varying(10)',
                   'total_count:integer:default', 'after_target_id:bigint:default', 'succeeded_count:integer:default',
                   'unchanged_count:integer:default', 'failed_count:integer:default', 'reason_counts:jsonb:default']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.property_activation_file') AND attnum > 0 AND NOT attisdropped)
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod)
                      || CASE WHEN attnotnull THEN '' ELSE ':null' END
                      || CASE WHEN atthasdef THEN ':default' ELSE '' END
                      || CASE WHEN attidentity = '' THEN '' ELSE ':identity-' || attidentity::text END ORDER BY attnum)
           = ARRAY['activation_id:bigint:null', 'reason_counts:jsonb:null']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.bulk_job') AND attnum > 0 AND NOT attisdropped
       AND attname IN ('activation_id', 'reason_counts'))
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod)
                      || CASE WHEN attnotnull THEN '' ELSE ':null' END
                      || CASE WHEN atthasdef THEN ':default' ELSE '' END
                      || CASE WHEN attidentity = '' THEN '' ELSE ':identity-' || attidentity::text END ORDER BY attnum)
           = ARRAY['address:text:null', 'duplicate_override_reason:text:null', 'import_link_id:bigint:null',
                   'undo_result:character varying(10):null',
                   'undo_reason:character varying(60):null']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.bulk_job_item') AND attnum > 0 AND NOT attisdropped
       AND attname IN ('address', 'duplicate_override_reason', 'import_link_id', 'undo_result', 'undo_reason'))
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('ix_property_activation_office', $d$CREATE INDEX ix_property_activation_office ON public.property_activation USING btree (office_id, id DESC)$d$),
        ('ix_property_activation_active', $d$CREATE INDEX ix_property_activation_active ON public.property_activation USING btree (updated_at, id) WHERE (finished_at IS NULL)$d$),
        ('ix_property_activation_finished', $d$CREATE INDEX ix_property_activation_finished ON public.property_activation USING btree (finished_at, id) WHERE (finished_at IS NOT NULL)$d$),
        ('uq_property_activation_session', $d$CREATE UNIQUE INDEX uq_property_activation_session ON public.property_activation USING btree (session_id) WHERE ((finished_at IS NULL) AND ((kind)::text = 'ACTIVATE'::text) AND (session_id IS NOT NULL))$d$),
        ('uq_property_activation_batch', $d$CREATE UNIQUE INDEX uq_property_activation_batch ON public.property_activation USING btree (batch_id) WHERE ((finished_at IS NULL) AND ((kind)::text = 'ACTIVATE'::text) AND (batch_id IS NOT NULL))$d$),
        ('uq_property_activation_source', $d$CREATE UNIQUE INDEX uq_property_activation_source ON public.property_activation USING btree (source_activation_id) WHERE ((finished_at IS NULL) AND (source_activation_id IS NOT NULL))$d$),
        ('ix_property_activation_file_batch', $d$CREATE INDEX ix_property_activation_file_batch ON public.property_activation_file USING btree (batch_id)$d$),
        ('ix_bulk_job_activation', $d$CREATE INDEX ix_bulk_job_activation ON public.bulk_job USING btree (activation_id, id) WHERE (activation_id IS NOT NULL)$d$)
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('property_activation', $d$PRIMARY KEY (id)$d$),
        ('property_activation', $d$CHECK (((kind)::text = ANY (ARRAY['ACTIVATE'::character varying, 'UNDO'::character varying])))$d$),
        ('property_activation', $d$CHECK (((status)::text = ANY (ARRAY['WAITING'::character varying, 'RUNNING'::character varying, 'COMPLETED'::character varying, 'STOPPED'::character varying, 'CANCELLED'::character varying])))$d$),
        ('property_activation', $d$CHECK (((scope)::text = ANY (ARRAY['IMPORT_SESSION'::character varying, 'IMPORT_BATCH'::character varying, 'FILTER'::character varying, 'ITEMS'::character varying])))$d$),
        ('property_activation', $d$CHECK ((total_count >= 0))$d$),
        ('property_activation', $d$CHECK (((status)::text = ANY (ARRAY['WAITING'::character varying, 'RUNNING'::character varying])) = (finished_at IS NULL))$d$),
        ('property_activation', $d$FOREIGN KEY (office_id) REFERENCES office(id)$d$),
        ('property_activation', $d$FOREIGN KEY (session_id) REFERENCES import_session(id) ON DELETE SET NULL$d$),
        ('property_activation', $d$FOREIGN KEY (batch_id) REFERENCES import_batch(id) ON DELETE SET NULL$d$),
        ('property_activation', $d$FOREIGN KEY (source_activation_id) REFERENCES property_activation(id) ON DELETE SET NULL$d$),
        ('property_activation', $d$FOREIGN KEY (managing_membership_id, office_id) REFERENCES office_membership(id, office_id)$d$),
        ('property_activation', $d$FOREIGN KEY (created_by_membership_id, office_id) REFERENCES office_membership(id, office_id)$d$),
        ('property_activation_file', $d$PRIMARY KEY (activation_id, batch_id)$d$),
        ('property_activation_file', $d$CHECK (((status)::text = ANY (ARRAY['PENDING'::character varying, 'RUNNING'::character varying, 'COMPLETED'::character varying, 'SKIPPED'::character varying])))$d$),
        ('property_activation_file', $d$CHECK ((total_count >= 0))$d$),
        ('property_activation_file', $d$FOREIGN KEY (activation_id) REFERENCES property_activation(id) ON DELETE CASCADE$d$),
        ('property_activation_file', $d$FOREIGN KEY (batch_id) REFERENCES import_batch(id) ON DELETE CASCADE$d$),
        ('bulk_job', $d$FOREIGN KEY (activation_id) REFERENCES property_activation(id)$d$)
    ) AS want(relation, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.convalidated
          AND regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\s+', ' ', 'g'),
                  '\(\(ARRAY\[([^]]*)\]\)::text\[\]\)', '(ARRAY[\1])', 'g'),
                  '\((''[^'']*''::character varying)\)::text', '\1', 'g') = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', 'property_activation', 'SELECT,INSERT,UPDATE', ''),
        ('sairo_operator_runtime', 'property_activation', 'SELECT,DELETE', 'updated_at'),
        ('sairo_member_runtime', 'property_activation_file', 'SELECT,INSERT,UPDATE', ''),
        ('sairo_operator_runtime', 'property_activation_file', '', '')
    ) AS want(role_name, relation, allowed, update_columns)
    WHERE EXISTS (
        SELECT FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) AS privilege
        WHERE has_table_privilege(want.role_name, to_regclass('public.' || want.relation), privilege)
              IS DISTINCT FROM (privilege = ANY (string_to_array(want.allowed, ','))))
       OR ('UPDATE' <> ALL (string_to_array(want.allowed, ',')) AND EXISTS (
        SELECT FROM pg_attribute a
        WHERE a.attrelid = to_regclass('public.' || want.relation) AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege(want.role_name, a.attrelid, a.attnum, 'UPDATE')
              IS DISTINCT FROM (a.attname = ANY (string_to_array(want.update_columns, ',')))))
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.property_activation'),
        to_regclass('public.property_activation_file'), to_regclass('public.property_activation_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.property_activation_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.property_activation_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.property_activation_id_seq'), 'SELECT,UPDATE,USAGE');
