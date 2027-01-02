-- split-migration: V187__add_staff_visit_coordination_and_direct_record.sql
-- split-steps: apply build
-- split-rollback: yes

SET search_path = pg_catalog, public;

SELECT EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '187')
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('visit_staff_availability', ARRAY['id:bigint:identity-d', 'office_id:bigint', 'coordination_id:bigint', 'contact_method:character varying(10)', 'heard_at:timestamp with time zone', 'recorded_by_membership_id:bigint', 'recorded_at:timestamp with time zone']),
        ('visit_staff_availability_slot', ARRAY['id:bigint:identity-d', 'availability_id:bigint', 'starts_at:timestamp with time zone', 'ends_at:timestamp with time zone']),
        ('visit_coordination_companion', ARRAY['coordination_id:bigint', 'office_id:bigint', 'customer_id:bigint', 'added_by_membership_id:bigint', 'added_at:timestamp with time zone']),
        ('visit_coordination_staff_event', ARRAY['id:bigint:identity-d', 'office_id:bigint', 'coordination_id:bigint', 'event_type:character varying(30)', 'candidate_property_id:bigint:null', 'reason_code:character varying(30):null', 'actor_membership_id:bigint', 'created_at:timestamp with time zone'])
    ) AS want(relation, columns)
    WHERE want.columns IS DISTINCT FROM (
        SELECT array_agg(attname::text || ':' || format_type(atttypid, atttypmod)
                         || CASE WHEN attnotnull THEN '' ELSE ':null' END
                         || CASE WHEN atthasdef THEN ':default' ELSE '' END
                         || CASE WHEN attidentity = '' THEN '' ELSE ':identity-' || attidentity::text END ORDER BY attnum)
        FROM pg_attribute
        WHERE attrelid = to_regclass('public.' || want.relation) AND attnum > 0 AND NOT attisdropped)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('visit_candidate_property', 'skipped_at', 'timestamp with time zone'),
        ('visit_candidate_property', 'skip_reason_code', 'character varying(30)'),
        ('visit_contact_record', 'visit_request_id', 'bigint'),
        ('visit_contact_record', 'customer_consent_method', 'character varying(10)'),
        ('visit_contact_record', 'customer_consented_at', 'timestamp with time zone'),
        ('visit_contact_record', 'overridden_rules', 'character varying(120)'),
        ('visit_customer_link', 'response_key_hash', 'character varying(64)'),
        ('visit_coordination', 'record_origin', 'character varying(20)')
    ) AS want(relation, name, type)
    WHERE NOT EXISTS (
        SELECT FROM pg_attribute
        WHERE attrelid = to_regclass('public.' || want.relation) AND attname = want.name
          AND NOT attisdropped AND NOT attnotnull AND NOT atthasdef AND attgenerated = '' AND attacl IS NULL
          AND format_type(atttypid, atttypmod) = want.type)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('visit_coordination', 'ck_visit_coordination_deferred_customer', 'CHECKcustomer_idISNOTNULLORstatus=ANYARRAY[''TIME_COLLECTING'',''CANCELLED'']ORrecord_originISNOTNULL'),
        ('visit_coordination', 'ck_visit_coordination_record_origin', 'CHECKrecord_originISNULLORrecord_origin=''STAFF_DIRECT''ANDstatus=ANYARRAY[''VISIT_COMPLETED'',''VISIT_INCOMPLETE'']'),
        ('visit_candidate_property', 'visit_candidate_property_skip_check', 'CHECKskipped_atISNULL=skip_reason_codeISNULLANDskip_reason_codeISNULLORskip_reason_code=ANYARRAY[''CUSTOMER_DECLINED'',''APPROVER_UNAVAILABLE'',''PROPERTY_UNAVAILABLE'',''OTHER'']'),
        ('visit_contact_record', 'visit_contact_record_visit_request_id_fkey', 'FOREIGNKEYvisit_request_idREFERENCESvisit_requestid'),
        ('visit_contact_record', 'visit_contact_record_customer_consent_check', 'CHECKcustomer_consent_methodISNULL=customer_consented_atISNULLANDcustomer_consent_methodISNULLORcustomer_consent_method=ANYARRAY[''PHONE'',''IN_PERSON'',''MESSAGE'']'),
        ('visit_contact_record', 'visit_contact_record_confirmed_consent_check', 'CHECKvisit_request_idISNULLORapprover_consent_methodISNOTNULL'),
        ('visit_staff_availability', NULL, 'PRIMARYKEYid'),
        ('visit_staff_availability', NULL, 'CHECKcontact_method=ANYARRAY[''PHONE'',''IN_PERSON'',''MESSAGE'']'),
        ('visit_staff_availability', NULL, 'FOREIGNKEYcoordination_id,office_idREFERENCESvisit_coordinationid,office_idONDELETECASCADE'),
        ('visit_staff_availability', NULL, 'FOREIGNKEYrecorded_by_membership_id,office_idREFERENCESoffice_membershipid,office_id'),
        ('visit_staff_availability_slot', NULL, 'PRIMARYKEYid'),
        ('visit_staff_availability_slot', NULL, 'CHECKends_at>starts_at'),
        ('visit_staff_availability_slot', NULL, 'FOREIGNKEYavailability_idREFERENCESvisit_staff_availabilityidONDELETECASCADE'),
        ('visit_coordination_companion', NULL, 'PRIMARYKEYcoordination_id,customer_id'),
        ('visit_coordination_companion', NULL, 'FOREIGNKEYcoordination_id,office_idREFERENCESvisit_coordinationid,office_idONDELETECASCADE'),
        ('visit_coordination_companion', NULL, 'FOREIGNKEYcustomer_id,office_idREFERENCEScustomerid,office_idONDELETECASCADE'),
        ('visit_coordination_companion', NULL, 'FOREIGNKEYadded_by_membership_id,office_idREFERENCESoffice_membershipid,office_id'),
        ('visit_coordination_staff_event', NULL, 'PRIMARYKEYid'),
        ('visit_coordination_staff_event', NULL, 'CHECKevent_type=ANYARRAY[''CANDIDATE_SKIPPED'',''CANDIDATE_RESTORED'',''COMPANION_ADDED'',''COMPANION_REMOVED'']'),
        ('visit_coordination_staff_event', NULL, 'FOREIGNKEYcoordination_id,office_idREFERENCESvisit_coordinationid,office_idONDELETECASCADE'),
        ('visit_coordination_staff_event', NULL, 'FOREIGNKEYactor_membership_id,office_idREFERENCESoffice_membershipid,office_id')
    ) AS want(relation, name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_constraint c
        WHERE c.conrelid = to_regclass('public.' || want.relation) AND c.convalidated
          AND (want.name IS NULL OR c.conname = want.name)
          AND regexp_replace(regexp_replace(pg_get_constraintdef(c.oid),
                  '::(character varying|text)(\[\])?', '', 'g'), '[()\s]', '', 'g') = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('uq_visit_contact_record_request', 'CREATE UNIQUE INDEX uq_visit_contact_record_request ON public.visit_contact_record USING btree (visit_request_id) WHERE (visit_request_id IS NOT NULL)'),
        ('idx_visit_staff_availability_coordination', 'CREATE INDEX idx_visit_staff_availability_coordination ON public.visit_staff_availability USING btree (coordination_id, heard_at DESC, id DESC)'),
        ('idx_visit_staff_availability_slot_parent', 'CREATE INDEX idx_visit_staff_availability_slot_parent ON public.visit_staff_availability_slot USING btree (availability_id, starts_at)'),
        ('idx_visit_coordination_companion_customer', 'CREATE INDEX idx_visit_coordination_companion_customer ON public.visit_coordination_companion USING btree (customer_id, coordination_id)'),
        ('idx_visit_coordination_staff_event_coordination', 'CREATE INDEX idx_visit_coordination_staff_event_coordination ON public.visit_coordination_staff_event USING btree (coordination_id, id DESC)')
    ) AS want(name, definition)
    WHERE NOT EXISTS (
        SELECT FROM pg_index i
        WHERE i.indexrelid = to_regclass('public.' || want.name) AND i.indisvalid AND i.indisready
          AND pg_get_indexdef(i.indexrelid) = want.definition)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('sairo_guard_visit_customer_attachment', 'customer_id', '404b4dcbb0e69d7b5bc3e40b8f8d1af9'),
        ('sairo_guard_visit_record_origin', 'record_origin', '4d86f282f0b5ba059285c0e1e01da6df')
    ) AS want(name, watched, body)
    WHERE NOT EXISTS (
        SELECT FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
        WHERE t.tgrelid = to_regclass('public.visit_coordination') AND t.tgname = want.name
          AND p.oid = to_regprocedure('public.' || want.name || '()')
          AND NOT p.prosecdef AND NOT has_function_privilege('public', p.oid, 'EXECUTE')
          AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']
          AND t.tgenabled IN ('O', 'A') AND t.tgtype = 19 AND t.tgqual IS NOT NULL
          AND (SELECT array_agg(a.attname::text) FROM pg_attribute a
               WHERE a.attrelid = t.tgrelid AND a.attnum = ANY (t.tgattr)) = ARRAY[want.watched]
          AND md5(btrim(regexp_replace(p.prosrc, '\s+', ' ', 'g'))) = want.body)
)
AND NOT EXISTS (
    SELECT FROM (VALUES
        ('visit_staff_availability', 'sairo_member_runtime', ARRAY['SELECT','INSERT']),
        ('visit_staff_availability_slot', 'sairo_member_runtime', ARRAY['SELECT','INSERT']),
        ('visit_coordination_companion', 'sairo_member_runtime', ARRAY['SELECT','INSERT','DELETE']),
        ('visit_coordination_staff_event', 'sairo_member_runtime', ARRAY['INSERT']),
        ('visit_staff_availability', 'sairo_operator_runtime', ARRAY[]::text[]),
        ('visit_staff_availability_slot', 'sairo_operator_runtime', ARRAY[]::text[]),
        ('visit_coordination_companion', 'sairo_operator_runtime', ARRAY[]::text[]),
        ('visit_coordination_staff_event', 'sairo_operator_runtime', ARRAY[]::text[])
    ) AS want(relation, role_name, allowed)
    CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN']) AS privilege
    WHERE has_table_privilege(want.role_name, to_regclass('public.' || want.relation), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed))
       OR CASE WHEN privilege IN ('SELECT','INSERT','UPDATE','REFERENCES') THEN
              has_any_column_privilege(want.role_name, to_regclass('public.' || want.relation), privilege)
              IS DISTINCT FROM (privilege = ANY (want.allowed)) ELSE false END
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE acl.grantee = 0
      AND c.oid IN (to_regclass('public.visit_staff_availability'), to_regclass('public.visit_staff_availability_slot'),
                    to_regclass('public.visit_coordination_companion'), to_regclass('public.visit_coordination_staff_event'),
                    to_regclass('public.visit_staff_availability_id_seq'), to_regclass('public.visit_staff_availability_slot_id_seq'),
                    to_regclass('public.visit_coordination_staff_event_id_seq'))
)
AND NOT EXISTS (
    SELECT FROM unnest(ARRAY['visit_staff_availability_id_seq', 'visit_staff_availability_slot_id_seq',
                             'visit_coordination_staff_event_id_seq']) AS sequence_name
    CROSS JOIN unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) AS role_name
    WHERE has_sequence_privilege(role_name, to_regclass('public.' || sequence_name), 'SELECT,UPDATE,USAGE')
);
