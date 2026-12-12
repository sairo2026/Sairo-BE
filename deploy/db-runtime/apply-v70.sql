-- V70 전액 환불 종료 기록과 내부 시험 사무소 분류. 이력 표라서 런타임에는 읽기와 추가만 허용한다.
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '70'
    ) THEN
        RAISE EXCEPTION 'V70 must be installed before granting refund closure access';
    END IF;
END;
$$;

GRANT SELECT ON public.billing_launch_paid_promotion_refund_closure TO sairo_member_runtime;
GRANT SELECT, INSERT ON public.billing_launch_paid_promotion_refund_closure TO sairo_operator_runtime;
GRANT SELECT, INSERT ON public.billing_internal_test_office_event TO sairo_operator_runtime;
GRANT SELECT, INSERT ON public.billing_internal_test_annotation TO sairo_operator_runtime;

DO $$
DECLARE
    sequence_name text;
    relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['public.billing_internal_test_office_event',
                                    'public.billing_internal_test_annotation'] LOOP
        SELECT pg_get_serial_sequence(relation, 'id') INTO sequence_name;
        EXECUTE format('GRANT USAGE ON SEQUENCE %s TO sairo_operator_runtime', sequence_name);
    END LOOP;
END;
$$;

DO $$
BEGIN
    IF NOT has_table_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_refund_closure', 'SELECT')
       OR has_table_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_refund_closure',
            'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
       OR has_table_privilege('sairo_member_runtime', 'public.billing_internal_test_office_event',
            'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
       OR has_table_privilege('sairo_member_runtime', 'public.billing_internal_test_annotation',
            'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN') THEN
        RAISE EXCEPTION 'Unexpected member runtime privilege on V70 tables';
    END IF;
    IF EXISTS (
        SELECT FROM unnest(ARRAY[
            'public.billing_launch_paid_promotion_refund_closure'::regclass,
            'public.billing_internal_test_office_event'::regclass,
            'public.billing_internal_test_annotation'::regclass]) AS target(relation)
        WHERE NOT has_table_privilege('sairo_operator_runtime', target.relation, 'SELECT')
           OR NOT has_table_privilege('sairo_operator_runtime', target.relation, 'INSERT')
           OR has_table_privilege('sairo_operator_runtime', target.relation,
                'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR has_any_column_privilege('sairo_operator_runtime', target.relation, 'UPDATE')
    ) THEN
        RAISE EXCEPTION 'Unexpected operator runtime privilege on V70 tables';
    END IF;
END;
$$;

COMMIT;
