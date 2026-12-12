-- V73은 notification_delivery에 컬럼만 더하므로 런타임에 새 권한을 부여하지 않고 기존 표 권한이 새 컬럼까지 덮는지만 확인한다.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '73'
    ) OR (
        SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'notification_delivery'
          AND column_name IN ('event_code', 'email_subject', 'email_body')
    ) <> 3 THEN
        RAISE EXCEPTION 'V73 notification delivery email content columns are missing';
    END IF;
    IF NOT has_column_privilege('sairo_member_runtime', 'public.notification_delivery',
                                'email_subject', 'INSERT')
       OR NOT has_column_privilege('sairo_member_runtime', 'public.notification_delivery',
                                   'email_body', 'SELECT')
       OR NOT has_column_privilege('sairo_operator_runtime', 'public.notification_delivery',
                                   'event_code', 'INSERT')
       OR NOT has_column_privilege('sairo_operator_runtime', 'public.notification_delivery',
                                   'email_body', 'SELECT') THEN
        RAISE EXCEPTION 'V73 notification delivery email content columns have unexpected runtime privileges';
    END IF;
END;
$$;
