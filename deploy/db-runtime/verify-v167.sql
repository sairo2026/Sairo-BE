-- split-migration: V167__add_demand_match_exclusion.sql
-- split-steps: apply
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '167')
AND to_regclass('public.demand_match_exclusion') IS NOT NULL
AND to_regclass('public.demand_match_exclusion_id_seq') IS NOT NULL
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod)
                      || CASE WHEN attnotnull THEN '' ELSE ':null' END
                      || CASE WHEN atthasdef THEN ':default' ELSE '' END
                      || CASE WHEN attidentity = '' THEN '' ELSE ':identity-' || attidentity::text END ORDER BY attnum)
           = ARRAY['id:bigint:identity-d', 'office_id:bigint', 'demand_condition_id:bigint', 'property_id:bigint',
                   'reason:character varying(20):null', 'excluded_at:timestamp with time zone',
                   'excluded_by_membership_id:bigint', 'restored_at:timestamp with time zone:null',
                   'restored_by_membership_id:bigint:null']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.demand_match_exclusion') AND attnum > 0 AND NOT attisdropped)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('uq_demand_match_exclusion_active', 'CREATE UNIQUE INDEX uq_demand_match_exclusion_active ON public.demand_match_exclusion USING btree (demand_condition_id, property_id) WHERE (restored_at IS NULL)'),
        ('ix_demand_match_exclusion_condition', 'CREATE INDEX ix_demand_match_exclusion_condition ON public.demand_match_exclusion USING btree (demand_condition_id, id DESC)'),
        ('ix_demand_match_exclusion_property', 'CREATE INDEX ix_demand_match_exclusion_property ON public.demand_match_exclusion USING btree (property_id)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('demand_match_exclusion', 'demand_match_exclusion_pkey', $d$PRIMARY KEY (id)$d$),
        ('demand_match_exclusion', 'demand_match_exclusion_reason_check', $d$CHECK (((reason)::text = ANY (ARRAY['CUSTOMER_DECLINED'::character varying, 'CONDITION_MISMATCH'::character varying, 'ALREADY_SHOWN'::character varying, 'DUPLICATE'::character varying, 'OTHER'::character varying])))$d$),
        ('demand_match_exclusion', 'demand_match_exclusion_check', $d$CHECK (((restored_at IS NULL) = (restored_by_membership_id IS NULL)))$d$)
    ) AS want(relation, name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.conname = want.name
          AND c.convalidated
          AND regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\s+', ' ', 'g'),
                  '\(\(ARRAY\[([^]]*)\]\)::text\[\]\)', '(ARRAY[\1])', 'g'),
                  '\((''[^'']*''::character varying)\)::text', '\1', 'g') = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ($d$FOREIGN KEY (demand_condition_id) REFERENCES customer_demand_condition(id) ON DELETE CASCADE$d$),
        ($d$FOREIGN KEY (property_id, office_id) REFERENCES property(id, office_id) ON DELETE CASCADE$d$),
        ($d$FOREIGN KEY (excluded_by_membership_id, office_id) REFERENCES office_membership(id, office_id)$d$),
        ($d$FOREIGN KEY (restored_by_membership_id, office_id) REFERENCES office_membership(id, office_id)$d$)
    ) AS want(definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.demand_match_exclusion') AND c.contype = 'f' AND c.convalidated
          AND pg_get_constraintdef(c.oid) = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_member_runtime', ARRAY['SELECT','INSERT'], ARRAY['SELECT','INSERT','UPDATE']),
        ('sairo_operator_runtime', ARRAY[]::text[], ARRAY[]::text[])
    ) AS want(role_name, allowed, allowed_columns)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.demand_match_exclusion'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.demand_match_exclusion'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed_columns)) ELSE false END
)
AND (SELECT array_agg(attname::text ORDER BY attnum) = ARRAY['restored_at', 'restored_by_membership_id']
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.demand_match_exclusion') AND attnum > 0 AND NOT attisdropped
       AND has_column_privilege('sairo_member_runtime', attrelid, attnum, 'UPDATE'))
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.demand_match_exclusion'), to_regclass('public.demand_match_exclusion_id_seq'))
)
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.demand_match_exclusion_id_seq'), 'SELECT,UPDATE,USAGE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.demand_match_exclusion_id_seq'), 'SELECT,UPDATE,USAGE');
