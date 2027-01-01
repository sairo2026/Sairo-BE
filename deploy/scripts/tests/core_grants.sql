SELECT r.role, t.name AS table_name, p.kind AS missing
  FROM (VALUES ('sairo_member_runtime'), ('sairo_operator_runtime')) r(role)
 CROSS JOIN (VALUES ('office'), ('office_membership'), ('app_user'), ('customer'), ('property'), ('contract'),
                    ('contract_party'), ('subscription'), ('billing_customer'), ('billing_invoice'),
                    ('billing_charge_attempt'), ('refund_request'), ('import_batch'), ('export_job'), ('task'),
                    ('notification'), ('visit_request'), ('visit_schedule_item'), ('shedlock'), ('system_job_run')) t(name)
 CROSS JOIN (VALUES ('SELECT'), ('INSERT'), ('UPDATE'), ('DELETE')) p(kind)
 WHERE has_table_privilege(r.role, format('public.%I', t.name), p.kind) IS NOT TRUE
 ORDER BY 1, 2, 3;
