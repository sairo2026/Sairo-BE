-- After switching traffic and scheduling back to the original LEGACY runtime,
-- run as the migration owner, against the same database used by apply-v52.sql.
-- The credentials of the two split runtimes can then be disabled by the role administrator.
BEGIN;

DROP FUNCTION IF EXISTS public.sairo_lock_promotion_campaign(bigint);

DO $$
BEGIN
    IF to_regprocedure('public.ops_is_active_representative(bigint)') IS NOT NULL THEN
        REVOKE ALL ON FUNCTION public.ops_is_active_representative(bigint),
            public.ops_grant_representative(bigint, bigint, text),
            public.ops_revoke_representative(bigint, bigint, text)
        FROM sairo_member_runtime, sairo_operator_runtime;
    END IF;
END;
$$;

REVOKE SELECT (id, name) ON TABLE public.operator_account FROM sairo_member_runtime;
REVOKE SELECT (policy_version, registration_authority, real_estate_license_number, offer, approved_at)
ON TABLE public.billing_launch_promotion_target FROM sairo_member_runtime;
REVOKE SELECT (calendar_date, is_business_day) ON TABLE public.ops_business_calendar
FROM sairo_member_runtime;
REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA public
FROM sairo_member_runtime, sairo_operator_runtime;
REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public
FROM sairo_member_runtime, sairo_operator_runtime;
REVOKE USAGE ON SCHEMA public FROM sairo_member_runtime, sairo_operator_runtime;

COMMIT;
