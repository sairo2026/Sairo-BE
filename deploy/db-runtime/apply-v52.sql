-- Run in the isolated V52 database as the schema/migration owner.
-- The two LOGIN roles are provisioned separately with no memberships, ownership or elevated
-- attributes. The database owner must remove PUBLIC database CREATE/TEMP and schema CREATE
-- before applying this policy. In an isolated PG17 database, PUBLIC TEMP is granted by default.
-- Existing app and Flyway grants are deliberately outside this policy.
BEGIN;

DO $$
DECLARE
    runtime_role text;
BEGIN
    FOREACH runtime_role IN ARRAY ARRAY['sairo_member_runtime', 'sairo_operator_runtime'] LOOP
        IF NOT EXISTS (
            SELECT FROM pg_roles r
            WHERE r.rolname = runtime_role AND r.rolcanlogin AND NOT r.rolsuper
                AND NOT r.rolcreatedb AND NOT r.rolcreaterole AND NOT r.rolreplication
                AND NOT r.rolbypassrls
                AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid)
        ) OR has_database_privilege(runtime_role, current_database(), 'CREATE,TEMP')
          OR has_schema_privilege(runtime_role, 'public', 'CREATE') THEN
            RAISE EXCEPTION 'Runtime role prerequisites failed: %', runtime_role;
        END IF;
    END LOOP;
END;
$$;

GRANT USAGE ON SCHEMA public TO sairo_member_runtime, sairo_operator_runtime;

-- Shared workflows use one transaction, including registration, promotion and quote approval,
-- V52 cross-table trigger checks, rights requests/retention, support and billing.
-- Explicit V52 inventory. Future objects need a reviewed grant before runtime use.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.app_user,
    public.app_user_notification_preference,
    public.approver_auth_event,
    public.approver_condition_bulk_batch,
    public.approver_condition_bulk_item,
    public.approver_profile,
    public.approver_profile_approval,
    public.archive_grant,
    public.billing_charge_attempt,
    public.billing_customer,
    public.billing_flat_rate_quote,
    public.billing_invoice,
    public.billing_launch_promotion_enrollment,
    public.billing_launch_trial_entitlement,
    public.billing_office_seat_fence,
    public.billing_office_seat_term,
    public.billing_pending_key_deletion,
    public.billing_reconciliation_entry,
    public.billing_retired_key,
    public.billing_seat_plan,
    public.billing_start_customer_agreement,
    public.consent_guest_notice_ack,
    public.consent_notice_delivery,
    public.contract,
    public.contract_document,
    public.contract_fee,
    public.contract_fee_revision,
    public.contract_fee_transaction,
    public.contract_followup_task,
    public.contract_party,
    public.contract_payment_schedule,
    public.contract_payment_transaction,
    public.contract_revision,
    public.contract_status_history,
    public.customer,
    public.customer_consultation,
    public.customer_consultation_revision,
    public.customer_demand_condition,
    public.customer_demand_region,
    public.customer_merge_log,
    public.customer_property_interest,
    public.customer_visit_preference,
    public.deletion_pending_object,
    public.deletion_queue,
    public.employment_roster,
    public.enterprise_lead,
    public.enterprise_lead_status_history,
    public.enterprise_quote,
    public.entity_lifecycle_event,
    public.export_job,
    public.idempotency_record,
    public.import_batch,
    public.import_mapping_item,
    public.import_mapping_version,
    public.import_record_link,
    public.import_row_result,
    public.import_support_request,
    public.incident_log,
    public.legal_guest_privacy_intake,
    public.legal_kakao_unlink_event,
    public.legal_public_link_access_log,
    public.login_history,
    public.monthly_memo,
    public.monthly_settlement,
    public.notification,
    public.notification_delivery,
    public.office,
    public.office_change_request,
    public.office_export_table_policy,
    public.office_membership,
    public.office_membership_status_history,
    public.office_owner_transfer,
    public.office_registration,
    public.office_registration_evidence,
    public.office_registration_revision,
    public.office_registration_status_history,
    public.pricing_change_notice,
    public.privacy_request,
    public.privacy_request_event,
    public.promotion_grant,
    public.promotion_period,
    public.property,
    public.property_access_approval,
    public.property_access_time_slot,
    public.property_category,
    public.property_custom_field_definition,
    public.property_field_value,
    public.property_offer,
    public.property_owner_occupant,
    public.property_photo,
    public.rate_limit_counter,
    public.refund_request,
    public.return_grant,
    public.shedlock,
    public.subscription,
    public.subscription_cancellation,
    public.subscription_purchase_consent,
    public.support_inquiry,
    public.support_inquiry_attachment,
    public.support_inquiry_message,
    public.system_job_run,
    public.task,
    public.tax_document,
    public.tax_invoice_recipient,
    public.terms_agreement,
    public.trial_event,
    public.visit_approver_condition,
    public.visit_approver_condition_date_rule,
    public.visit_approver_condition_window,
    public.visit_approver_link,
    public.visit_approver_property_link,
    public.visit_approver_time_slot,
    public.visit_assistant_notice_log,
    public.visit_candidate_property,
    public.visit_confirmation_delivery,
    public.visit_coordination,
    public.visit_coordination_status_history,
    public.visit_customer_link,
    public.visit_customer_time_slot,
    public.visit_preferred_broker,
    public.visit_property_apply_grant,
    public.visit_property_apply_grant_event,
    public.visit_request,
    public.visit_request_notice,
    public.visit_request_revalidation,
    public.visit_request_selection,
    public.visit_request_status_history,
    public.visit_review,
    public.visit_review_dispute,
    public.visit_schedule_item,
    public.visit_schedule_item_result_history,
    public.visit_selection_trust_snapshot
TO sairo_member_runtime, sairo_operator_runtime;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.email_verification_token,
    public.password_reset_token
TO sairo_member_runtime;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.billing_launch_promotion_target,
    public.integration_config,
    public.legal_authority_request,
    public.legal_provider_contract_copy,
    public.office_registration_review_check,
    public.operator_account,
    public.operator_invitation,
    public.operator_invitation_role,
    public.operator_role_assignment,
    public.ops_approval_request,
    public.ops_business_calendar,
    public.ops_raw_access_grant,
    public.privacy_incident
TO sairo_operator_runtime;

-- Catalog and policy writes are confined to the operator runtime and its scheduled tasks.
REVOKE INSERT, UPDATE, DELETE ON TABLE
    public.billing_flat_rate_price_version,
    public.company_service_info,
    public.legal_retention_rule,
    public.member_emergency_suspension,
    public.platform_announcement,
    public.policy_document,
    public.price_schedule,
    public.promotion_campaign,
    public.terms_catalog
FROM sairo_member_runtime;
REVOKE INSERT, UPDATE, DELETE ON TABLE public.billing_flat_rate_price_version
FROM sairo_operator_runtime;

GRANT SELECT ON TABLE
    public.billing_flat_rate_price_version,
    public.company_service_info,
    public.legal_retention_rule,
    public.member_emergency_suspension,
    public.platform_announcement,
    public.policy_document,
    public.price_schedule,
    public.promotion_campaign,
    public.terms_catalog
TO sairo_member_runtime, sairo_operator_runtime;

GRANT INSERT, UPDATE ON TABLE
    public.company_service_info,
    public.legal_retention_rule,
    public.member_emergency_suspension,
    public.platform_announcement,
    public.policy_document,
    public.price_schedule,
    public.promotion_campaign,
    public.terms_catalog
TO sairo_operator_runtime;

-- The operator runtime appends and expires audit rows according to retention rules.
REVOKE UPDATE ON TABLE public.ops_audit_log FROM sairo_operator_runtime;
GRANT SELECT, INSERT, DELETE ON TABLE public.ops_audit_log TO sairo_operator_runtime;

-- Preserve the row lock used by trial and coupon redemption without table write privileges.
CREATE OR REPLACE FUNCTION public.sairo_lock_promotion_campaign(promotion_id bigint)
RETURNS boolean
LANGUAGE sql
SECURITY DEFINER
SET search_path = pg_catalog
AS $$
    SELECT EXISTS (SELECT FROM public.promotion_campaign WHERE id = promotion_id FOR UPDATE);
$$;
REVOKE ALL ON FUNCTION public.sairo_lock_promotion_campaign(bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.sairo_lock_promotion_campaign(bigint) TO sairo_member_runtime;

-- Display names, business days and V51 promotion eligibility only.
GRANT SELECT (id, name) ON TABLE public.operator_account TO sairo_member_runtime;
GRANT SELECT (policy_version, registration_authority, real_estate_license_number, offer, approved_at)
ON TABLE public.billing_launch_promotion_target TO sairo_member_runtime;
GRANT SELECT (calendar_date, is_business_day) ON TABLE public.ops_business_calendar TO sairo_member_runtime;

-- Grant only nextval/currval on public sequences owned by writable tables.
-- Do not grant setval, and leave future sequences and any unowned sequences ungranted.
REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public
FROM sairo_member_runtime, sairo_operator_runtime;

DO $$
DECLARE
    seq record;
    runtime_role text;
BEGIN
    FOR seq IN
        SELECT s.relname AS sequence_name, t.oid AS table_oid
        FROM pg_class s
        JOIN pg_depend d ON d.classid = 'pg_class'::regclass AND d.objid = s.oid
            AND d.refclassid = 'pg_class'::regclass AND d.deptype IN ('a', 'i')
        JOIN pg_class t ON t.oid = d.refobjid
        WHERE s.relkind = 'S' AND s.relnamespace = 'public'::regnamespace
            AND t.relnamespace = 'public'::regnamespace
    LOOP
        FOREACH runtime_role IN ARRAY ARRAY['sairo_member_runtime', 'sairo_operator_runtime'] LOOP
            IF has_table_privilege(runtime_role, seq.table_oid, 'INSERT') THEN
                EXECUTE format('GRANT USAGE ON SEQUENCE public.%I TO %I', seq.sequence_name, runtime_role);
            END IF;
        END LOOP;
    END LOOP;
END;
$$;

-- Reject permissions supplied indirectly by existing PUBLIC or role ACLs.
DO $$
BEGIN
    IF EXISTS (
        SELECT FROM unnest(ARRAY['sairo_member_runtime', 'sairo_operator_runtime']) runtime(role_name)
        CROSS JOIN pg_class t
        WHERE t.relnamespace = 'public'::regnamespace AND t.relkind IN ('r', 'p', 'v', 'm', 'f')
          AND (has_table_privilege(runtime.role_name, t.oid, 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
            OR (t.relname = 'flyway_schema_history'
                AND (has_any_column_privilege(runtime.role_name, t.oid, 'SELECT,INSERT,UPDATE')
                    OR has_table_privilege(runtime.role_name, t.oid, 'DELETE'))))
    ) OR EXISTS (
        SELECT FROM unnest(ARRAY[
            'integration_config', 'legal_authority_request', 'legal_provider_contract_copy',
            'office_registration_review_check', 'operator_invitation', 'operator_invitation_role',
            'operator_role_assignment', 'ops_approval_request', 'ops_audit_log',
            'ops_raw_access_grant', 'privacy_incident'
        ]) t(name)
        WHERE has_any_column_privilege('sairo_member_runtime', format('public.%I', t.name), 'SELECT,INSERT,UPDATE')
           OR has_table_privilege('sairo_member_runtime', format('public.%I', t.name), 'DELETE')
    ) OR EXISTS (
        SELECT FROM unnest(ARRAY['email_verification_token', 'password_reset_token']) t(name)
        WHERE has_any_column_privilege('sairo_operator_runtime', format('public.%I', t.name), 'SELECT,INSERT,UPDATE')
           OR has_table_privilege('sairo_operator_runtime', format('public.%I', t.name), 'DELETE')
    ) OR EXISTS (
        SELECT FROM unnest(ARRAY[
            'billing_flat_rate_price_version', 'company_service_info', 'legal_retention_rule',
            'member_emergency_suspension', 'platform_announcement', 'policy_document',
            'price_schedule', 'promotion_campaign', 'terms_catalog'
        ]) t(name)
        WHERE has_any_column_privilege('sairo_member_runtime', format('public.%I', t.name), 'INSERT,UPDATE')
           OR has_table_privilege('sairo_member_runtime', format('public.%I', t.name), 'DELETE')
    ) OR has_any_column_privilege('sairo_operator_runtime', 'public.ops_audit_log', 'UPDATE')
       OR EXISTS (
        SELECT FROM (VALUES
            ('public.operator_account'::regclass, ARRAY['id', 'name']),
            ('public.ops_business_calendar'::regclass, ARRAY['calendar_date', 'is_business_day']),
            ('public.billing_launch_promotion_target'::regclass,
                ARRAY['policy_version', 'registration_authority', 'real_estate_license_number', 'offer', 'approved_at'])
        ) AS selected(relation, columns)
        JOIN pg_attribute a ON a.attrelid = selected.relation AND a.attnum > 0 AND NOT a.attisdropped
        WHERE has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'INSERT,UPDATE')
            OR (NOT (a.attname = ANY(selected.columns))
                AND has_column_privilege('sairo_member_runtime', a.attrelid, a.attnum, 'SELECT'))
           OR has_table_privilege('sairo_member_runtime', selected.relation, 'DELETE')
    ) THEN
        RAISE EXCEPTION 'Unexpected effective privilege in split runtime policy';
    END IF;
END;
$$;

COMMIT;
