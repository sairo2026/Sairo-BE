-- V69는 기존 두 표에 컬럼만 더하므로 런타임에 새 권한을 부여하지 않고 기존 표 권한이 새 컬럼까지 덮는지만 확인한다.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '69'
    ) OR (
        SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'public'
          AND ((table_name = 'billing_flat_rate_contract'
                AND column_name IN ('refund_terms_ack_code', 'refund_terms_acknowledged_at'))
            OR (table_name = 'billing_flat_rate_paid_consent'
                AND column_name IN ('refund_terms_ack_code', 'refund_terms_acknowledged_at')))
    ) <> 4 THEN
        RAISE EXCEPTION 'V69 refund terms acknowledgement columns are missing';
    END IF;
    IF NOT has_column_privilege('sairo_member_runtime', 'public.billing_flat_rate_contract',
                                'refund_terms_ack_code', 'INSERT')
       OR NOT has_column_privilege('sairo_member_runtime', 'public.billing_flat_rate_paid_consent',
                                   'refund_terms_acknowledged_at', 'INSERT')
       OR has_column_privilege('sairo_member_runtime', 'public.billing_flat_rate_contract',
                               'refund_terms_ack_code', 'UPDATE')
       OR has_column_privilege('sairo_operator_runtime', 'public.billing_flat_rate_paid_consent',
                               'refund_terms_ack_code', 'UPDATE')
       OR has_column_privilege('sairo_operator_runtime', 'public.billing_flat_rate_contract',
                               'refund_terms_ack_code', 'INSERT') THEN
        RAISE EXCEPTION 'V69 refund terms acknowledgement columns have unexpected runtime privileges';
    END IF;
END;
$$;
