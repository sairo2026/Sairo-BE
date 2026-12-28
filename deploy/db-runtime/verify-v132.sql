SELECT
    has_table_privilege('sairo_member_runtime', 'public.import_permission_event', 'SELECT')
    AND has_table_privilege('sairo_member_runtime', 'public.import_permission_event', 'INSERT')
    AND NOT has_table_privilege('sairo_member_runtime', 'public.import_permission_event', 'UPDATE,DELETE,TRUNCATE')
    AND NOT has_table_privilege('sairo_operator_runtime', 'public.import_permission_event', 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE')
    AND has_sequence_privilege('sairo_member_runtime', 'public.import_permission_event_id_seq', 'USAGE')
    AND NOT has_sequence_privilege('sairo_operator_runtime', 'public.import_permission_event_id_seq', 'USAGE')
    ;
