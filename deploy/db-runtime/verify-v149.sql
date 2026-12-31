SET search_path = pg_catalog;

SELECT (SELECT count(*) = 1 AND bool_and(previous.success AND current_step.success
            AND previous.script = 'V148__index_active_contract_count.sql'
            AND current_step.script = 'V149__record_first_paid_service_period.sql'
            AND previous.checksum IS NOT NULL AND current_step.checksum IS NOT NULL
            AND previous.installed_rank < current_step.installed_rank)
        FROM public.flyway_schema_history previous
        CROSS JOIN public.flyway_schema_history current_step
        WHERE previous.version = '148' AND current_step.version = '149')
AND EXISTS (
    SELECT FROM pg_attribute a
    WHERE a.attrelid = to_regclass('public.billing_invoice') AND a.attname = 'service_period_end'
      AND a.attnum > 0 AND NOT a.attisdropped AND NOT a.attnotnull
      AND format_type(a.atttypid, a.atttypmod) = 'timestamp with time zone'
      AND NOT a.atthasdef AND NOT a.atthasmissing AND a.attgenerated = '' AND a.attidentity = ''
      AND coalesce(cardinality(a.attacl), 0) = 0
)
AND EXISTS (
    SELECT FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
    WHERE t.tgrelid = to_regclass('public.billing_invoice')
      AND t.tgname = 'billing_guard_first_paid_service_period'
      AND p.oid = to_regprocedure('public.billing_guard_first_paid_service_period()')
      AND NOT p.prosecdef AND p.prorettype = 'trigger'::regtype
      AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
      -- ROW (1) + BEFORE (2) + INSERT (4) + UPDATE (16), without a WHEN or column filter.
      AND t.tgtype = 23 AND t.tgqual IS NULL AND cardinality(t.tgattr) = 0 AND t.tgnargs = 0
      AND position('service_period_end' IN p.prosrc) > 0
      AND position('paid_at' IN p.prosrc) > 0
      AND position('Asia/Seoul' IN p.prosrc) > 0
      AND NOT EXISTS (
          SELECT FROM pg_trigger other
          WHERE other.tgrelid = t.tgrelid AND other.tgfoid = t.tgfoid AND other.oid <> t.oid)
)
-- Both roles inherit access to the new column from the V52 table grants.
AND NOT EXISTS (
    SELECT FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) AS roles(role_name)
    CROSS JOIN unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
                            'REFERENCES', 'TRIGGER', 'MAINTAIN']) AS rights(privilege)
    WHERE has_table_privilege(roles.role_name, to_regclass('public.billing_invoice'), rights.privilege)
          IS DISTINCT FROM (rights.privilege IN ('SELECT', 'INSERT', 'UPDATE', 'DELETE'))
)
AND NOT EXISTS (
    SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
    WHERE c.oid = to_regclass('public.billing_invoice') AND acl.grantee = 0
);
