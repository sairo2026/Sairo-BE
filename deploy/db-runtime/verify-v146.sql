SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '146')
AND to_regclass('public.work_edit_event') IS NOT NULL
AND to_regclass('public.work_edit_event_id_seq') IS NOT NULL
AND (SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod) ORDER BY attnum)
           = ARRAY['id:bigint', 'office_id:bigint', 'target_type:character varying(10)',
                   'target_id:bigint', 'version:bigint', 'actor_membership_id:bigint',
                   'changed_fields:text[]', 'created_at:timestamp with time zone']
           AND bool_and(attnotnull)
     FROM pg_attribute
     WHERE attrelid = to_regclass('public.work_edit_event') AND attnum > 0 AND NOT attisdropped)
AND EXISTS (SELECT FROM pg_index
            WHERE indexrelid = to_regclass('public.uq_work_edit_version')
              AND indrelid = to_regclass('public.work_edit_event')
              AND indisvalid AND indisready AND indisunique)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('work_edit_event', 'work_edit_event_target_type_check', $d$CHECK (((target_type)::text = ANY (ARRAY['CUSTOMER'::character varying, 'PROPERTY'::character varying])))$d$),
        ('work_edit_event', 'work_edit_event_target_id_check', $d$CHECK ((target_id > 0))$d$),
        ('work_edit_event', 'work_edit_event_version_check', $d$CHECK ((version > 0))$d$),
        ('work_edit_event', 'work_edit_event_office_id_fkey', $d$FOREIGN KEY (office_id) REFERENCES office(id)$d$),
        ('work_edit_event', 'fk_work_edit_actor', $d$FOREIGN KEY (actor_membership_id, office_id) REFERENCES office_membership(id, office_id)$d$),
        ('work_edit_event', 'uq_work_edit_version', $d$UNIQUE (office_id, target_type, target_id, version)$d$),
        ('work_edit_event', 'ck_work_edit_fields', $d$CHECK (((array_ndims(changed_fields) = 1) AND ((cardinality(changed_fields) >= 1) AND (cardinality(changed_fields) <= 23)) AND (array_position(changed_fields, NULL::text) IS NULL) AND (changed_fields <@ CASE target_type WHEN 'CUSTOMER'::text THEN ARRAY['name'::text, 'managingMembershipId'::text, 'phone'::text, 'secondaryPhone'::text, 'email'::text, 'memo'::text, 'dataSource'::text, 'dataPurpose'::text, 'retentionUntil'::text, 'processingBasis'::text] WHEN 'PROPERTY'::text THEN ARRAY['name'::text, 'address'::text, 'addressDetail'::text, 'buildingName'::text, 'managingMembershipId'::text, 'exclusiveAreaSqm'::text, 'commonAreaSqm'::text, 'supplyAreaSqm'::text, 'landAreaSqm'::text, 'grossFloorAreaSqm'::text, 'areaSource'::text, 'areaSourceDate'::text, 'moveInDate'::text, 'moveInNegotiable'::text, 'maintenanceFeeAmount'::text, 'maintenanceFeeItems'::text, 'occupancyStatus'::text, 'description'::text, 'memo'::text, 'referenceLeaseEndDate'::text, 'referenceLeaseEndSource'::text, 'duplicateOverrideReason'::text, 'registrationStage'::text] ELSE NULL::text[] END)))$d$)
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
        ('sairo_member_runtime', ARRAY['SELECT','INSERT']),
        ('sairo_operator_runtime', ARRAY['SELECT','DELETE'])
    ) AS want(role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.work_edit_event'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.work_edit_event'), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed)) ELSE false END
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0 AND c.oid IN (to_regclass('public.work_edit_event'), to_regclass('public.work_edit_event_id_seq'))
)
AND has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_edit_event_id_seq'), 'USAGE')
AND NOT has_sequence_privilege('sairo_member_runtime', to_regclass('public.work_edit_event_id_seq'), 'SELECT,UPDATE')
AND NOT has_sequence_privilege('sairo_operator_runtime', to_regclass('public.work_edit_event_id_seq'), 'SELECT,UPDATE,USAGE');
