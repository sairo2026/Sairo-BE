-- Apply as the migration owner after Flyway records V54 through V56, and after apply-v52.sql.
-- V56 only adds columns to tables whose privileges are already granted by apply-v52.sql.
BEGIN;

DO $$
BEGIN
    IF (SELECT count(*) FROM public.flyway_schema_history
        WHERE success AND version IN ('54', '55', '56')) <> 3 THEN
        RAISE EXCEPTION 'V54 through V56 must be installed before granting access';
    END IF;
END;
$$;

GRANT SELECT, INSERT ON TABLE public.billing_flat_rate_contract TO sairo_member_runtime;
GRANT SELECT ON TABLE public.billing_flat_rate_contract TO sairo_operator_runtime;

GRANT SELECT ON TABLE public.billing_launch_promotion_policy_revision TO sairo_member_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.billing_launch_promotion_policy_revision
TO sairo_operator_runtime;

DO $$
DECLARE
    sequence_name text;
BEGIN
    SELECT pg_get_serial_sequence('public.billing_launch_promotion_policy_revision', 'id')
    INTO sequence_name;
    EXECUTE format('GRANT USAGE ON SEQUENCE %s TO sairo_operator_runtime', sequence_name);
END;
$$;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
        CROSS JOIN unnest(ARRAY[
            'public.billing_flat_rate_contract'::regclass,
            'public.billing_launch_promotion_policy_revision'::regclass
        ]) AS created(relation)
        WHERE has_table_privilege(runtime.role_name, created.relation,
                'DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) OR has_any_column_privilege('sairo_member_runtime',
            'public.billing_launch_promotion_policy_revision', 'INSERT,UPDATE')
       OR has_any_column_privilege('sairo_operator_runtime',
            'public.billing_flat_rate_contract', 'INSERT,UPDATE')
       OR has_any_column_privilege('sairo_member_runtime',
            'public.billing_flat_rate_contract', 'UPDATE') THEN
        RAISE EXCEPTION 'Unexpected effective privilege on V54 through V56 tables';
    END IF;
END;
$$;

COMMIT;
