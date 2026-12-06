BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '57'
    ) THEN
        RAISE EXCEPTION 'V57 must be installed before granting access';
    END IF;
END;
$$;

GRANT SELECT, INSERT ON TABLE public.billing_flat_rate_paid_consent TO sairo_member_runtime;
GRANT SELECT ON TABLE public.billing_flat_rate_paid_consent TO sairo_operator_runtime;

DO $$
BEGIN
    IF EXISTS (SELECT FROM public.flyway_schema_history WHERE success AND version = '58') THEN
        REVOKE SELECT ON TABLE public.billing_launch_promotion_policy_revision
            FROM sairo_member_runtime;
        GRANT SELECT (id, action, effective_at, joined_from, joined_through, free_months,
                      proposed_by_operator_id, approved_at, public_title, public_description,
                      capacity)
            ON TABLE public.billing_launch_promotion_policy_revision TO sairo_member_runtime;
        IF has_column_privilege('sairo_member_runtime',
               'public.billing_launch_promotion_policy_revision', 'internal_description', 'SELECT') THEN
            RAISE EXCEPTION 'Member runtime must not read the internal promotion description';
        END IF;
    END IF;
END;
$$;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
        WHERE has_table_privilege(runtime.role_name, 'public.billing_flat_rate_paid_consent',
                'DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) OR has_any_column_privilege('sairo_member_runtime',
            'public.billing_flat_rate_paid_consent', 'UPDATE')
       OR has_any_column_privilege('sairo_operator_runtime',
            'public.billing_flat_rate_paid_consent', 'INSERT,UPDATE') THEN
        RAISE EXCEPTION 'Unexpected effective privilege on V57 tables';
    END IF;
END;
$$;

COMMIT;
