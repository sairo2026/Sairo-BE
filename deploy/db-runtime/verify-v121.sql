SET search_path = pg_catalog, public;
-- 트리거 함수 본문은 md5로 대조한다. V121의 함수 본문을 바꾸면 이 파일의 md5 값도 함께 바꾼다.

SELECT COALESCE((
SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '121')
   AND NOT EXISTS (
        SELECT FROM (VALUES ('public.office_onsite_designation'),
                            ('public.office_registration_onsite_check'),
                            ('public.office_registration_onsite_approval')) AS tables(name)
        WHERE to_regclass(tables.name) IS NULL
           OR NOT has_table_privilege('sairo_operator_runtime', to_regclass(tables.name), 'SELECT')
           OR NOT has_table_privilege('sairo_operator_runtime', to_regclass(tables.name), 'INSERT')
           OR has_table_privilege('sairo_operator_runtime', to_regclass(tables.name),
                                  'DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR has_any_column_privilege('sairo_member_runtime', to_regclass(tables.name), 'SELECT,INSERT,UPDATE')
           OR has_table_privilege('sairo_member_runtime', to_regclass(tables.name),
                                  'DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR has_any_column_privilege('public', to_regclass(tables.name), 'SELECT,INSERT,UPDATE')
           OR has_any_column_privilege('sairo_operator_runtime', to_regclass(tables.name), 'REFERENCES')
           OR has_any_column_privilege('sairo_member_runtime', to_regclass(tables.name), 'REFERENCES')
           OR has_any_column_privilege('public', to_regclass(tables.name), 'REFERENCES'))
   AND NOT EXISTS (
        SELECT FROM (VALUES ('public.office_registration_onsite_check'),
                            ('public.office_registration_onsite_approval')) AS tables(name)
        WHERE has_any_column_privilege('sairo_operator_runtime', to_regclass(tables.name), 'UPDATE'))
   AND NOT COALESCE(has_table_privilege('sairo_operator_runtime',
                           to_regclass('public.office_onsite_designation'), 'UPDATE'), true)
   AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = to_regclass('public.office_onsite_designation')
          AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege('sairo_operator_runtime', a.attrelid, a.attnum, 'UPDATE')
              IS DISTINCT FROM (a.attname IN ('status', 'approved_by_operator_id', 'approved_at',
                  'expires_at', 'revoked_by_operator_id', 'revoked_at', 'revoke_reason',
                  'consumed_registration_id', 'consumed_at')))
   AND NOT EXISTS (
        SELECT FROM (VALUES ('public.office_onsite_designation_id_seq'),
                            ('public.office_registration_onsite_check_id_seq'),
                            ('public.office_registration_onsite_approval_id_seq')) AS sequences(name)
        WHERE to_regclass(sequences.name) IS NULL
           OR NOT has_sequence_privilege('sairo_operator_runtime', to_regclass(sequences.name), 'USAGE')
           OR has_sequence_privilege('sairo_operator_runtime', to_regclass(sequences.name), 'SELECT,UPDATE')
           OR has_sequence_privilege('sairo_member_runtime', to_regclass(sequences.name), 'USAGE,SELECT,UPDATE')
           OR has_sequence_privilege('public', to_regclass(sequences.name), 'USAGE,SELECT,UPDATE'))
   AND (SELECT count(*) = 54 FROM pg_catalog.pg_attribute a
        WHERE a.attrelid IN (to_regclass('public.office_onsite_designation'),
                             to_regclass('public.office_registration_onsite_check'),
                             to_regclass('public.office_registration_onsite_approval'))
          AND a.attnum > 0 AND NOT a.attisdropped)
   AND (SELECT count(*) = 54
        FROM (VALUES
        ('office_onsite_designation', 'id', 'bigint', 't', 'd'),
        ('office_onsite_designation', 'registration_id', 'bigint', 't', ''),
        ('office_onsite_designation', 'registration_authority', 'character varying(100)', 't', ''),
        ('office_onsite_designation', 'real_estate_license_number', 'character varying(30)', 't', ''),
        ('office_onsite_designation', 'business_registration_number', 'character varying(10)', 't', ''),
        ('office_onsite_designation', 'basis', 'character varying(20)', 't', ''),
        ('office_onsite_designation', 'reason_note', 'character varying(300)', 't', ''),
        ('office_onsite_designation', 'status', 'character varying(10)', 't', ''),
        ('office_onsite_designation', 'proposed_by_operator_id', 'bigint', 't', ''),
        ('office_onsite_designation', 'proposed_at', 'timestamp with time zone', 't', ''),
        ('office_onsite_designation', 'approved_by_operator_id', 'bigint', 'f', ''),
        ('office_onsite_designation', 'approved_at', 'timestamp with time zone', 'f', ''),
        ('office_onsite_designation', 'expires_at', 'timestamp with time zone', 'f', ''),
        ('office_onsite_designation', 'revoked_by_operator_id', 'bigint', 'f', ''),
        ('office_onsite_designation', 'revoked_at', 'timestamp with time zone', 'f', ''),
        ('office_onsite_designation', 'revoke_reason', 'character varying(300)', 'f', ''),
        ('office_onsite_designation', 'consumed_registration_id', 'bigint', 'f', ''),
        ('office_onsite_designation', 'consumed_at', 'timestamp with time zone', 'f', ''),
        ('office_registration_onsite_approval', 'id', 'bigint', 't', 'd'),
        ('office_registration_onsite_approval', 'registration_id', 'bigint', 't', ''),
        ('office_registration_onsite_approval', 'check_id', 'bigint', 't', ''),
        ('office_registration_onsite_approval', 'designation_id', 'bigint', 't', ''),
        ('office_registration_onsite_approval', 'office_id', 'bigint', 't', ''),
        ('office_registration_onsite_approval', 'recorded_by_operator_id', 'bigint', 't', ''),
        ('office_registration_onsite_approval', 'approved_by_operator_id', 'bigint', 't', ''),
        ('office_registration_onsite_approval', 'approved_at', 'timestamp with time zone', 't', ''),
        ('office_registration_onsite_approval', 'basis', 'character varying(20)', 't', ''),
        ('office_registration_onsite_approval', 'result', 'character varying(10)', 't', ''),
        ('office_registration_onsite_approval', 'license_number_verified', 'boolean', 't', ''),
        ('office_registration_onsite_approval', 'business_status_verified', 'boolean', 't', ''),
        ('office_registration_onsite_approval', 'representative_authority_verified', 'boolean', 't', ''),
        ('office_registration_onsite_approval', 'identity_verified', 'boolean', 't', ''),
        ('office_registration_onsite_approval', 'official_source_note', 'character varying(500)', 't', ''),
        ('office_registration_onsite_approval', 'memo', 'character varying(500)', 'f', ''),
        ('office_registration_onsite_check', 'id', 'bigint', 't', 'd'),
        ('office_registration_onsite_check', 'registration_id', 'bigint', 't', ''),
        ('office_registration_onsite_check', 'designation_id', 'bigint', 't', ''),
        ('office_registration_onsite_check', 'applicant_user_id', 'bigint', 't', ''),
        ('office_registration_onsite_check', 'recorded_by_operator_id', 'bigint', 't', ''),
        ('office_registration_onsite_check', 'recorded_at', 'timestamp with time zone', 't', ''),
        ('office_registration_onsite_check', 'basis', 'character varying(20)', 't', ''),
        ('office_registration_onsite_check', 'outcome', 'character varying(24)', 't', ''),
        ('office_registration_onsite_check', 'official_source_type', 'character varying(30)', 't', ''),
        ('office_registration_onsite_check', 'official_lookup_result', 'character varying(20)', 't', ''),
        ('office_registration_onsite_check', 'official_checked_at', 'timestamp with time zone', 't', ''),
        ('office_registration_onsite_check', 'business_status', 'character varying(12)', 't', ''),
        ('office_registration_onsite_check', 'license_number_verified', 'boolean', 't', ''),
        ('office_registration_onsite_check', 'business_status_verified', 'boolean', 't', ''),
        ('office_registration_onsite_check', 'representative_authority_verified', 'boolean', 't', ''),
        ('office_registration_onsite_check', 'identity_verified', 'boolean', 't', ''),
        ('office_registration_onsite_check', 'official_source_note', 'character varying(500)', 't', ''),
        ('office_registration_onsite_check', 'field_check_note', 'character varying(1000)', 't', ''),
        ('office_registration_onsite_check', 'memo', 'character varying(500)', 'f', ''),
        ('office_registration_onsite_check', 'facts_digest', 'character(64)', 't', '')
        ) AS expected(tbl, col, type_name, not_null, identity)
        JOIN pg_catalog.pg_attribute a
          ON a.attrelid = to_regclass('public.' || expected.tbl) AND a.attname = expected.col
         AND a.attnum > 0 AND NOT a.attisdropped
         AND format_type(a.atttypid, a.atttypmod) = expected.type_name
         AND a.attnotnull = expected.not_null::boolean
         AND a.attidentity = expected.identity::"char"
         AND NOT a.atthasdef AND a.attgenerated = '')
   AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) acl
        WHERE c.oid IN (to_regclass('public.office_onsite_designation'),
                        to_regclass('public.office_registration_onsite_check'),
                        to_regclass('public.office_registration_onsite_approval'),
                        to_regclass('public.office_onsite_designation_id_seq'),
                        to_regclass('public.office_registration_onsite_check_id_seq'),
                        to_regclass('public.office_registration_onsite_approval_id_seq'))
          AND acl.grantee <> c.relowner
          AND (acl.grantee <> 'sairo_operator_runtime'::regrole
               OR acl.is_grantable
               OR acl.privilege_type NOT IN ('SELECT', 'INSERT', 'USAGE')))
   AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        CROSS JOIN LATERAL pg_catalog.aclexplode(a.attacl) acl
        WHERE a.attrelid IN (to_regclass('public.office_onsite_designation'),
                             to_regclass('public.office_registration_onsite_check'),
                             to_regclass('public.office_registration_onsite_approval'))
          AND a.attacl IS NOT NULL
          AND (a.attrelid <> to_regclass('public.office_onsite_designation')
               OR acl.grantee <> 'sairo_operator_runtime'::regrole
               OR acl.is_grantable
               OR acl.privilege_type <> 'UPDATE'))
   AND (SELECT count(*) = 52 FROM pg_catalog.pg_constraint c
        WHERE c.contype NOT IN ('t', 'n')
          AND c.conrelid IN (to_regclass('public.office_onsite_designation'),
                             to_regclass('public.office_registration_onsite_check'),
                             to_regclass('public.office_registration_onsite_approval')))
   AND (SELECT count(*) = 52
        FROM (VALUES
        (to_regclass('public.office_onsite_designation'), 'c', 'ck_office_onsite_designation_approval_set',
         'CHECK ((((approved_by_operator_id IS NULL) = (approved_at IS NULL)) AND ((approved_by_operator_id IS NULL) = (expires_at IS NULL)) AND ((expires_at IS NULL) OR (expires_at > approved_at))))'),
        (to_regclass('public.office_onsite_designation'), 'c', 'ck_office_onsite_designation_consumed_registration',
         'CHECK (((consumed_registration_id IS NULL) OR (consumed_registration_id = registration_id)))'),
        (to_regclass('public.office_onsite_designation'), 'c', 'ck_office_onsite_designation_maker_checker',
         'CHECK (((approved_by_operator_id IS NULL) OR (approved_by_operator_id <> proposed_by_operator_id)))'),
        (to_regclass('public.office_onsite_designation'), 'c', 'ck_office_onsite_designation_status',
         'CHECK (((((status)::text = ''PROPOSED''::text) AND (approved_by_operator_id IS NULL) AND (revoked_by_operator_id IS NULL) AND (revoked_at IS NULL) AND (revoke_reason IS NULL) AND (consumed_registration_id IS NULL) AND (consumed_at IS NULL)) OR (((status)::text = ''APPROVED''::text) AND (approved_by_operator_id IS NOT NULL) AND (revoked_by_operator_id IS NULL) AND (revoked_at IS NULL) AND (revoke_reason IS NULL) AND (consumed_registration_id IS NULL) AND (consumed_at IS NULL)) OR (((status)::text = ''CONSUMED''::text) AND (approved_by_operator_id IS NOT NULL) AND (revoked_by_operator_id IS NULL) AND (revoked_at IS NULL) AND (revoke_reason IS NULL) AND (consumed_registration_id IS NOT NULL) AND (consumed_at IS NOT NULL)) OR (((status)::text = ''REVOKED''::text) AND (revoked_by_operator_id IS NOT NULL) AND (revoked_at IS NOT NULL) AND (revoke_reason IS NOT NULL) AND (consumed_registration_id IS NULL) AND (consumed_at IS NULL))))'),
        (to_regclass('public.office_onsite_designation'), 'c', NULL,
         'CHECK (((basis)::text = ''DIRECT_VISIT''::text))'),
        (to_regclass('public.office_onsite_designation'), 'c', NULL,
         'CHECK (((business_registration_number)::text ~ ''^[0-9]{10}$''::text))'),
        (to_regclass('public.office_onsite_designation'), 'c', NULL,
         'CHECK ((length(btrim((reason_note)::text)) >= 1))'),
        (to_regclass('public.office_onsite_designation'), 'c', NULL,
         'CHECK (((status)::text = ANY ((ARRAY[''PROPOSED''::character varying, ''APPROVED''::character varying, ''CONSUMED''::character varying, ''REVOKED''::character varying])::text[])))'),
        (to_regclass('public.office_onsite_designation'), 'f', NULL,
         'FOREIGN KEY (approved_by_operator_id) REFERENCES operator_account(id)'),
        (to_regclass('public.office_onsite_designation'), 'f', NULL,
         'FOREIGN KEY (consumed_registration_id) REFERENCES office_registration(id)'),
        (to_regclass('public.office_onsite_designation'), 'f', NULL,
         'FOREIGN KEY (proposed_by_operator_id) REFERENCES operator_account(id)'),
        (to_regclass('public.office_onsite_designation'), 'f', NULL,
         'FOREIGN KEY (registration_id) REFERENCES office_registration(id)'),
        (to_regclass('public.office_onsite_designation'), 'f', NULL,
         'FOREIGN KEY (revoked_by_operator_id) REFERENCES operator_account(id)'),
        (to_regclass('public.office_onsite_designation'), 'p', NULL,
         'PRIMARY KEY (id)'),
        (to_regclass('public.office_onsite_designation'), 'u', NULL,
         'UNIQUE (consumed_registration_id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', 'ck_office_onsite_approval_maker_checker',
         'CHECK ((approved_by_operator_id <> recorded_by_operator_id))'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', NULL,
         'CHECK (representative_authority_verified)'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', NULL,
         'CHECK (business_status_verified)'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', NULL,
         'CHECK (license_number_verified)'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', NULL,
         'CHECK (((basis)::text = ''ONSITE_VISIT''::text))'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', NULL,
         'CHECK (identity_verified)'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', NULL,
         'CHECK ((length(btrim((official_source_note)::text)) >= 1))'),
        (to_regclass('public.office_registration_onsite_approval'), 'c', NULL,
         'CHECK (((result)::text = ''APPROVED''::text))'),
        (to_regclass('public.office_registration_onsite_approval'), 'f', 'fk_office_onsite_approval_designation',
         'FOREIGN KEY (check_id, designation_id) REFERENCES office_registration_onsite_check(id, designation_id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'f', 'fk_office_onsite_approval_recorder',
         'FOREIGN KEY (check_id, recorded_by_operator_id) REFERENCES office_registration_onsite_check(id, recorded_by_operator_id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'f', 'fk_office_onsite_approval_registration',
         'FOREIGN KEY (check_id, registration_id) REFERENCES office_registration_onsite_check(id, registration_id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'f', NULL,
         'FOREIGN KEY (approved_by_operator_id) REFERENCES operator_account(id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'f', NULL,
         'FOREIGN KEY (designation_id) REFERENCES office_onsite_designation(id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'f', NULL,
         'FOREIGN KEY (office_id) REFERENCES office(id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'f', NULL,
         'FOREIGN KEY (registration_id) REFERENCES office_registration(id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'p', NULL,
         'PRIMARY KEY (id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'u', NULL,
         'UNIQUE (check_id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'u', NULL,
         'UNIQUE (designation_id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'u', NULL,
         'UNIQUE (office_id)'),
        (to_regclass('public.office_registration_onsite_approval'), 'u', NULL,
         'UNIQUE (registration_id)'),
        (to_regclass('public.office_registration_onsite_check'), 'c', 'ck_office_onsite_check_ready',
         'CHECK ((((outcome)::text <> ''READY''::text) OR (license_number_verified AND business_status_verified AND representative_authority_verified AND identity_verified AND ((official_lookup_result)::text = ''MATCHED''::text) AND ((business_status)::text = ''OPERATING''::text))))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK (((basis)::text = ''ONSITE_VISIT''::text))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK (((business_status)::text = ANY ((ARRAY[''OPERATING''::character varying, ''SUSPENDED''::character varying, ''CLOSED''::character varying, ''UNKNOWN''::character varying])::text[])))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK ((facts_digest ~ ''^[a-f0-9]{64}$''::text))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK ((length(btrim((field_check_note)::text)) >= 1))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK (((official_lookup_result)::text = ANY ((ARRAY[''MATCHED''::character varying, ''MISMATCH''::character varying, ''NOT_FOUND''::character varying, ''NOT_REFLECTED''::character varying, ''UNAVAILABLE''::character varying])::text[])))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK ((length(btrim((official_source_note)::text)) >= 1))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK (((official_source_type)::text = ANY ((ARRAY[''SEOUL_REAL_ESTATE_PORTAL''::character varying, ''NTS_BUSINESS_STATUS''::character varying, ''OTHER_OFFICIAL''::character varying])::text[])))'),
        (to_regclass('public.office_registration_onsite_check'), 'c', NULL,
         'CHECK (((outcome)::text = ANY ((ARRAY[''READY''::character varying, ''ON_HOLD''::character varying, ''SWITCHED_TO_EVIDENCE''::character varying])::text[])))'),
        (to_regclass('public.office_registration_onsite_check'), 'f', NULL,
         'FOREIGN KEY (applicant_user_id) REFERENCES app_user(id)'),
        (to_regclass('public.office_registration_onsite_check'), 'f', NULL,
         'FOREIGN KEY (designation_id) REFERENCES office_onsite_designation(id)'),
        (to_regclass('public.office_registration_onsite_check'), 'f', NULL,
         'FOREIGN KEY (recorded_by_operator_id) REFERENCES operator_account(id)'),
        (to_regclass('public.office_registration_onsite_check'), 'f', NULL,
         'FOREIGN KEY (registration_id) REFERENCES office_registration(id)'),
        (to_regclass('public.office_registration_onsite_check'), 'p', NULL,
         'PRIMARY KEY (id)'),
        (to_regclass('public.office_registration_onsite_check'), 'u', 'uq_office_onsite_check_designation',
         'UNIQUE (id, designation_id)'),
        (to_regclass('public.office_registration_onsite_check'), 'u', 'uq_office_onsite_check_recorder',
         'UNIQUE (id, recorded_by_operator_id)'),
        (to_regclass('public.office_registration_onsite_check'), 'u', 'uq_office_onsite_check_registration',
         'UNIQUE (id, registration_id)')
        ) AS expected(tbl, kind, name, definition)
        JOIN pg_catalog.pg_constraint c
          ON c.conrelid = expected.tbl AND c.contype = expected.kind::"char"
         AND c.convalidated AND NOT c.condeferrable
         AND regexp_replace(regexp_replace(pg_get_constraintdef(c.oid), '\(('||chr(39)||'[A-Z_]+'||chr(39)||'::character varying)\)::text', '\1', 'g'), 'ANY \(ARRAY\[([^\]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g') = expected.definition
         AND (expected.name IS NULL OR c.conname = expected.name))
   AND (SELECT count(*) = 5
        FROM (VALUES
        (to_regclass('public.office_onsite_designation'), 'office_onsite_designation_guard',
         'guard_office_onsite_designation', 31),
        (to_regclass('public.office_registration_onsite_check'),
         'office_registration_onsite_check_append_only', 'reject_office_onsite_record_mutation', 27),
        (to_regclass('public.office_registration_onsite_approval'),
         'office_registration_onsite_approval_append_only', 'reject_office_onsite_record_mutation', 27),
        (to_regclass('public.office_registration_onsite_approval'),
         'office_registration_onsite_approval_validate', 'validate_office_onsite_approval', 7),
        (to_regclass('public.office_registration_onsite_check'),
         'office_registration_onsite_check_validate', 'validate_office_onsite_check', 7)
        ) AS expected(tbl, name, function_name, trigger_type)
        JOIN pg_catalog.pg_trigger t
          ON t.tgrelid = expected.tbl AND t.tgname = expected.name
         AND t.tgfoid = to_regproc('public.' || expected.function_name)
         AND t.tgtype = expected.trigger_type AND t.tgenabled = 'O'
         AND NOT t.tgisinternal AND NOT t.tgdeferrable AND t.tgqual IS NULL
         AND t.tgnargs = 0 AND t.tgattr::text = '')
   AND (SELECT count(*) = 1 FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = to_regclass('public.office_registration_onsite_approval')
          AND t.tgname = 'office_registration_onsite_approval_consumed'
          AND t.tgfoid = to_regproc('public.verify_office_onsite_approval_consumed')
          AND t.tgtype = 5 AND t.tgenabled = 'O' AND NOT t.tgisinternal
          AND t.tgdeferrable AND t.tginitdeferred AND t.tgconstraint <> 0
          AND t.tgqual IS NULL AND t.tgnargs = 0 AND t.tgattr::text = '')
   AND (SELECT count(*) = 6 FROM pg_catalog.pg_trigger t
        WHERE NOT t.tgisinternal
          AND t.tgrelid IN (to_regclass('public.office_onsite_designation'),
                            to_regclass('public.office_registration_onsite_check'),
                            to_regclass('public.office_registration_onsite_approval')))
   AND (SELECT count(*) = 5
        FROM (VALUES
        ('guard_office_onsite_designation', 'd6ce82a1c7a8cea8eb04d3f9caabde42', 'trigger'),
        ('reject_office_onsite_record_mutation', 'e4133884df86054d33b80e3a66ec8196', 'trigger'),
        ('validate_office_onsite_approval', 'f9d867fbeb229320034e0492003f4434', 'trigger'),
        ('validate_office_onsite_check', 'ebba70c002513b5c3ce5d0fc328398ba', 'trigger'),
        ('verify_office_onsite_approval_consumed', 'e7695bda361b55d8356e69e2aebfd0e4', 'trigger')
        ) AS expected(name, source_md5, return_type)
        JOIN pg_catalog.pg_proc p
          ON p.pronamespace = 'public'::regnamespace AND p.proname = expected.name
         AND p.prolang = (SELECT oid FROM pg_catalog.pg_language WHERE lanname = 'plpgsql')
         AND p.prorettype = expected.return_type::regtype
         AND NOT p.prosecdef AND p.pronargs = 0
         AND p.proconfig IS NOT DISTINCT FROM ARRAY['search_path=pg_catalog, public']
         AND md5(p.prosrc) = expected.source_md5)
   AND (SELECT count(*) = 5 FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = 'public'::regnamespace
          AND p.proname IN ('guard_office_onsite_designation', 'reject_office_onsite_record_mutation',
                            'validate_office_onsite_approval', 'validate_office_onsite_check',
                            'verify_office_onsite_approval_consumed'))
   AND (SELECT count(*) = 2
        FROM (VALUES
        ('uq_office_onsite_designation_open', true,
         'CREATE UNIQUE INDEX uq_office_onsite_designation_open ON public.office_onsite_designation USING btree (registration_authority, real_estate_license_number) WHERE ((status)::text = ANY ((ARRAY[''PROPOSED''::character varying, ''APPROVED''::character varying])::text[]))'),
        ('ix_office_onsite_check_registration', false,
         'CREATE INDEX ix_office_onsite_check_registration ON public.office_registration_onsite_check USING btree (registration_id, id DESC)')
        ) AS expected(name, is_unique, definition)
        JOIN pg_catalog.pg_index i ON i.indexrelid = to_regclass('public.' || expected.name)
        WHERE i.indisvalid AND i.indisready AND i.indislive AND i.indisunique = expected.is_unique
          AND regexp_replace(regexp_replace(pg_get_indexdef(i.indexrelid), '\(('||chr(39)||'[A-Z_]+'||chr(39)||'::character varying)\)::text', '\1', 'g'), 'ANY \(ARRAY\[([^\]]*)\]\)', 'ANY ((ARRAY[\1])::text[])', 'g') = expected.definition)
), false);
