SELECT 'conn', usename, pid, now() FROM pg_stat_activity WHERE datname=current_database() AND usename IN ('sairo_member_runtime','sairo_operator_runtime') ORDER BY 2,3;
SELECT 'end reached', now();
