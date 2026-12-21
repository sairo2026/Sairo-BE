SELECT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '121')
   AND NOT EXISTS (
        SELECT FROM (VALUES ('public.office_onsite_designation'),
                            ('public.office_registration_onsite_check'),
                            ('public.office_registration_onsite_approval')) AS tables(name)
        WHERE to_regclass(tables.name) IS NULL
           OR NOT has_table_privilege('sairo_operator_runtime', tables.name, 'SELECT')
           OR NOT has_table_privilege('sairo_operator_runtime', tables.name, 'INSERT')
           OR has_table_privilege('sairo_operator_runtime', tables.name,
                                  'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR has_any_column_privilege('sairo_member_runtime', tables.name, 'SELECT,INSERT,UPDATE')
           OR has_table_privilege('sairo_member_runtime', tables.name,
                                  'DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR has_any_column_privilege('public', tables.name, 'SELECT,INSERT,UPDATE'))
   AND NOT EXISTS (
        SELECT FROM (VALUES ('public.office_registration_onsite_check'),
                            ('public.office_registration_onsite_approval')) AS tables(name)
        WHERE has_any_column_privilege('sairo_operator_runtime', tables.name, 'UPDATE'))
   AND has_column_privilege('sairo_operator_runtime', 'public.office_onsite_designation', 'status', 'UPDATE')
   AND has_column_privilege('sairo_operator_runtime', 'public.office_onsite_designation', 'consumed_registration_id', 'UPDATE')
   AND NOT has_column_privilege('sairo_operator_runtime', 'public.office_onsite_designation', 'registration_authority', 'UPDATE')
   AND NOT has_column_privilege('sairo_operator_runtime', 'public.office_onsite_designation', 'real_estate_license_number', 'UPDATE')
   AND NOT has_column_privilege('sairo_operator_runtime', 'public.office_onsite_designation', 'proposed_by_operator_id', 'UPDATE')
   AND NOT EXISTS (
        SELECT FROM (VALUES ('public.office_onsite_designation_id_seq'),
                            ('public.office_registration_onsite_check_id_seq'),
                            ('public.office_registration_onsite_approval_id_seq')) AS sequences(name)
        WHERE to_regclass(sequences.name) IS NULL
           OR NOT has_sequence_privilege('sairo_operator_runtime', sequences.name, 'USAGE')
           OR has_sequence_privilege('sairo_operator_runtime', sequences.name, 'UPDATE')
           OR has_sequence_privilege('sairo_member_runtime', sequences.name, 'USAGE,SELECT,UPDATE')
           OR has_sequence_privilege('public', sequences.name, 'USAGE,SELECT,UPDATE'))
   AND (SELECT count(*) = 3 FROM pg_trigger t
        WHERE NOT t.tgisinternal AND t.tgenabled = 'O'
          AND t.tgname IN ('office_onsite_designation_guard',
                           'office_registration_onsite_check_append_only',
                           'office_registration_onsite_approval_append_only'))
   AND (SELECT count(*) = 2 FROM pg_constraint c
        WHERE c.contype = 'c'
          AND c.conname IN ('ck_office_onsite_designation_maker_checker',
                            'ck_office_onsite_approval_maker_checker'));
