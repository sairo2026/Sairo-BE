BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM public.flyway_schema_history WHERE success AND version = '61'
    ) THEN
        RAISE EXCEPTION 'V61 must be installed before granting access';
    END IF;
END;
$$;

-- Member runtime: owner applies, consents and pays. The contract trigger records the claim and the
-- first payment records the benefit in the member transaction. Policy reads exclude the internal note.
GRANT SELECT (id, program_code, action, effective_at, application_starts_at, application_ends_at,
              first_payment_discount_percent, free_months_after_first_payment, eligible_plan_codes,
              capacity, first_payment_deadline_at, exclude_special_targets, public_visible,
              public_title, public_description, proposed_by_operator_id, approved_at)
ON TABLE public.billing_launch_paid_promotion_policy_revision TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.billing_launch_paid_promotion_claim TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.billing_launch_paid_promotion_benefit TO sairo_member_runtime;
-- Owner withdraws an unpaid contract; a direct first payment may record a benefit failure.
GRANT SELECT, INSERT ON TABLE public.billing_launch_paid_promotion_withdrawal TO sairo_member_runtime;
GRANT SELECT, INSERT ON TABLE public.billing_launch_paid_promotion_benefit_failure
TO sairo_member_runtime;

-- Operator runtime: policy and issuance control proposals/approvals, special target proposals
-- (issuance pause check), billing scheduler renewals and payment reconciliation (benefit record).
GRANT SELECT, INSERT, UPDATE ON TABLE public.billing_launch_paid_promotion_policy_revision
TO sairo_operator_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.billing_promotion_issuance_revision
TO sairo_operator_runtime;
GRANT SELECT ON TABLE public.billing_launch_paid_promotion_claim TO sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.billing_launch_paid_promotion_benefit TO sairo_operator_runtime;
-- Operator withdraws an unpaid contract with a note; the scheduler and reconciliation record
-- benefit failures and the reconciliation alert reads them.
GRANT SELECT, INSERT ON TABLE public.billing_launch_paid_promotion_withdrawal TO sairo_operator_runtime;
GRANT SELECT, INSERT ON TABLE public.billing_launch_paid_promotion_benefit_failure
TO sairo_operator_runtime;

DO $$
DECLARE
    sequence_name text;
    relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['public.billing_launch_paid_promotion_policy_revision',
                                    'public.billing_promotion_issuance_revision'] LOOP
        SELECT pg_get_serial_sequence(relation, 'id') INTO sequence_name;
        EXECUTE format('GRANT USAGE ON SEQUENCE %s TO sairo_operator_runtime', sequence_name);
    END LOOP;
    SELECT pg_get_serial_sequence('public.billing_launch_paid_promotion_benefit_failure', 'id')
      INTO sequence_name;
    EXECUTE format('GRANT USAGE ON SEQUENCE %s TO sairo_member_runtime, sairo_operator_runtime',
                   sequence_name);
END;
$$;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
        CROSS JOIN unnest(ARRAY[
            'public.billing_launch_paid_promotion_policy_revision'::regclass,
            'public.billing_promotion_issuance_revision'::regclass,
            'public.billing_launch_paid_promotion_claim'::regclass,
            'public.billing_launch_paid_promotion_benefit'::regclass,
            'public.billing_launch_paid_promotion_withdrawal'::regclass,
            'public.billing_launch_paid_promotion_benefit_failure'::regclass
        ]) AS created(relation)
        WHERE has_table_privilege(runtime.role_name, created.relation,
                'DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) OR EXISTS (
        SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
        CROSS JOIN unnest(ARRAY[
            'public.billing_launch_paid_promotion_withdrawal'::regclass,
            'public.billing_launch_paid_promotion_benefit_failure'::regclass
        ]) AS durable(relation)
        WHERE has_any_column_privilege(runtime.role_name, durable.relation, 'UPDATE')
    ) OR has_table_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_policy_revision', 'SELECT')
       OR has_column_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_policy_revision', 'internal_description', 'SELECT')
       OR has_column_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_policy_revision', 'evidence_reference', 'SELECT')
       OR has_any_column_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_policy_revision', 'INSERT,UPDATE')
       OR has_any_column_privilege('sairo_member_runtime',
            'public.billing_promotion_issuance_revision', 'SELECT,INSERT,UPDATE')
       OR has_any_column_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_claim', 'UPDATE')
       OR has_any_column_privilege('sairo_member_runtime',
            'public.billing_launch_paid_promotion_benefit', 'UPDATE')
       OR has_any_column_privilege('sairo_operator_runtime',
            'public.billing_launch_paid_promotion_claim', 'INSERT,UPDATE')
       OR has_any_column_privilege('sairo_operator_runtime',
            'public.billing_launch_paid_promotion_benefit', 'UPDATE') THEN
        RAISE EXCEPTION 'Unexpected effective privilege on V61 tables';
    END IF;
END;
$$;

COMMIT;
