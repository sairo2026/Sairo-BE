-- Apply as the migration owner after Flyway records the trusted-device migration
-- (planned as V55). The filename suffix keeps this valid if it is renumbered before merge.
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history
        WHERE script = 'V' || version || '__operator_trusted_devices.sql' AND success
    ) THEN
        RAISE EXCEPTION 'The trusted-device migration must be installed before granting access';
    END IF;
END;
$$;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.operator_trusted_device, public.operator_trusted_refresh_token
TO sairo_operator_runtime;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM unnest(ARRAY[
            'public.operator_trusted_device'::regclass,
            'public.operator_trusted_refresh_token'::regclass
        ]) AS trusted(relation)
        WHERE has_any_column_privilege('sairo_member_runtime', trusted.relation, 'SELECT,INSERT,UPDATE,REFERENCES')
            OR has_table_privilege('sairo_member_runtime', trusted.relation, 'DELETE,TRUNCATE,TRIGGER,MAINTAIN')
            OR has_table_privilege('sairo_operator_runtime', trusted.relation, 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) THEN
        RAISE EXCEPTION 'Unexpected effective trusted-device privilege';
    END IF;
END;
$$;

COMMIT;
