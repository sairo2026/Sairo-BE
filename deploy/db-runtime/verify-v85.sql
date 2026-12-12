-- V85는 기존 두 표에 컬럼만 더하므로 런타임에 새 권한을 부여하지 않고 기존 표 권한이 새 컬럼까지 덮는지와 동의 기록 트리거가 새 문구 버전을 허용하는지만 확인한다.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '85'
    ) OR (
        SELECT count(*) FROM information_schema.columns
        WHERE table_schema = 'public'
          AND table_name IN ('billing_flat_rate_contract', 'billing_flat_rate_paid_consent')
          AND column_name IN ('primary_ack_code', 'primary_acknowledged_at')
    ) <> 4 THEN
        RAISE EXCEPTION 'V85 check acknowledgement columns are missing';
    END IF;
    IF NOT has_column_privilege('sairo_member_runtime', 'public.billing_flat_rate_contract',
                                'primary_ack_code', 'INSERT')
       OR NOT has_column_privilege('sairo_member_runtime', 'public.billing_flat_rate_paid_consent',
                                   'primary_acknowledged_at', 'INSERT')
       OR has_column_privilege('sairo_member_runtime', 'public.billing_flat_rate_contract',
                               'primary_ack_code', 'UPDATE')
       OR has_column_privilege('sairo_operator_runtime', 'public.billing_flat_rate_paid_consent',
                               'primary_ack_code', 'UPDATE')
       OR has_column_privilege('sairo_operator_runtime', 'public.billing_flat_rate_contract',
                               'primary_ack_code', 'INSERT') THEN
        RAISE EXCEPTION 'V85 check acknowledgement columns have unexpected runtime privileges';
    END IF;
    IF (
        SELECT count(*) FROM pg_constraint
        WHERE conname IN ('ck_billing_flat_rate_contract_check_pair',
                          'ck_billing_flat_rate_paid_consent_check_pair',
                          'ck_billing_flat_rate_contract_primary_ack',
                          'ck_billing_flat_rate_paid_consent_primary_ack')
    ) <> 4 THEN
        RAISE EXCEPTION 'V85 check acknowledgement constraints are missing';
    END IF;
    IF position('LAUNCH_PAID_PROMOTION_CONSENT_V2' IN pg_get_functiondef(
           'public.billing_guard_flat_rate_paid_consent()'::regprocedure)) = 0
       OR position('LAUNCH_PAID_PROMOTION_CONSENT_V2' IN pg_get_constraintdef((
           SELECT oid FROM pg_constraint
            WHERE conname = 'ck_billing_flat_rate_paid_consent_statement_version'))) = 0 THEN
        RAISE EXCEPTION 'V85 first purchase consent V2 version is not accepted by the guard';
    END IF;
END;
$$;
